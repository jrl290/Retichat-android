package com.newendian.retichat.service

import android.content.Context
import android.util.Log
import com.newendian.retichat.RetichatApp
import com.newendian.retichat.bridge.AnnounceCallback
import com.newendian.retichat.bridge.MessageCallback
import com.newendian.retichat.bridge.MessageStateCallback
import com.newendian.retichat.bridge.RetichatBridge
import com.newendian.retichat.data.model.toHex
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Owner of the Reticulum + LXMF + RFed-delivery handles.
 *
 * Replaces the old [ReticulumService]/[PersistentConnectionService] pair.
 * The stack is brought up the first time a caller [acquire]s and lives for
 * the life of the process (D7, 2026-09-25). Coming back on screen does not
 * re-initialize it: a shutdown resets announce history (Reticulum-rust
 * ffi.rs), so every start after one re-announced every destination on every
 * interface. Only a Settings [restart], a user action, stops it. In the
 * background the cached-apps freezer stops its threads where the device has
 * the freezer on; not every device at minSdk 31 does, and there a cached
 * process keeps its interfaces up until it dies (the 30 s grace shutdown
 * used to stop them).
 *
 * Holders are counted, each acquire given back by exactly one release; the
 * count says who is using the stack and a release nobody took is logged. It
 * never stops the stack:
 *   - the app while it is on screen → [ForegroundHold] on ProcessLifecycleOwner
 *   - [WakeWorker]                  → for one wake
 *   - a send or FCM token refresh that finds the stack down → [holding]
 *
 * No foreground service, no persistent notification.
 */
object StackRuntime {

    private const val TAG = "StackRuntime"

    private val refCount = AtomicInteger(0)
    private val initLock = Mutex()

    /** Blocks waiters on the very first acquire until the stack is ready. */
    @Volatile private var readyDeferred: CompletableDeferred<Boolean>? = null

    @Volatile var identityHandle: Long = 0L
        private set
    @Volatile var routerHandle: Long = 0L
        private set
    @Volatile var destHandle: Long = 0L
        private set
    @Volatile var selfDestHash: ByteArray = ByteArray(0)
        private set

    @Volatile var isReady: Boolean = false
        private set

    /**
     * How many times the stack has been stopped in this process ([restart]).
     * A request that saw no answer reads it to tell the stop's doing from a
     * failure (RfedDistroClient.pullOutcome), and a start's re-subscription
     * reads it to know its stack was stopped under it
     * (RfedChannelClient.scheduleResubscribeOnRfedChannelActive).
     */
    @Volatile var stops: Long = 0L
        private set

    /**
     * Take a hold and start the stack if it is not running. Suspends until
     * it is ready. The hold is counted first, before anything can suspend or
     * throw, so a caller owes the release from the moment it calls this; use
     * [holding], which pays it on every path.
     */
    suspend fun acquire(context: Context): Boolean {
        countAcquire()
        return start(context)
    }

    /**
     * [acquire] for a lifecycle callback, which cannot suspend: the hold is
     * counted on the caller's thread before this returns, so the matching
     * [release] can never run first (§5). The start runs on the app scope.
     */
    fun acquireFromCallback(context: Context) {
        countAcquire()
        val app = context.applicationContext as RetichatApp
        app.applicationScope.launch { start(app) }
    }

    /** Hold the stack for [block], told whether it is ready; released once on every path. */
    suspend fun <T> holding(context: Context, block: suspend (ready: Boolean) -> T): T =
        holdingStack({ acquire(context) }, ::release, block)

    private fun countAcquire() {
        val newCount = refCount.incrementAndGet()
        Log.d(TAG, "acquire: refCount=$newCount")
    }

    private suspend fun start(context: Context): Boolean {
        val ready = startIfNeeded(context.applicationContext)
        if (ready) {
            (context.applicationContext as? RetichatApp)?.onStackReadyWhileForeground()
        }
        return ready
    }

    /**
     * Give a hold back. The stack stays up at zero (D7): no holder's release,
     * a WakeWorker's included, can stop it under a visible Activity.
     */
    fun release() {
        val before = refCount.getAndUpdate { if (it > 0) it - 1 else 0 }
        if (before == 0) {
            // A holder released twice, or released a hold it never took.
            Log.e(TAG, "release: refCount=0 — a release with no hold to give back")
            return
        }
        Log.d(TAG, "release: refCount=${before - 1}")
    }

    /** A bootstrap is running: its ready signal (onStackReady) will come. */
    val isStarting: Boolean
        get() = readyDeferred?.isCompleted == false

    /**
     * Wait for the start for a send [what] that was just queued because the
     * start had not finished: a DM, a group post or a channel post, which all
     * wait the same way (James, 2026-10-11). [flush] sends that queue. The
     * ready signal sends it when a start finishes (onStackReady), and the
     * network's return does when it comes back; this covers the rest. No timer
     * and no retry (DESIGN_PRINCIPLES §5): each step waits for a signal.
     */
    suspend fun waitForStart(context: Context, what: String, flush: suspend () -> Unit) {
        // The ready signal may have flushed the queue between the caller's
        // check and its write: look again now that the row is queued, or it
        // waits for the next trigger.
        if (isReady) flush()
        if (!NetworkMonitor.isOnline.value) {
            Log.i(TAG, "$what: offline — queued for later")
            return
        }
        // A bootstrap already running flushes the queue when it finishes.
        if (isStarting) {
            Log.i(TAG, "$what: stack starting — queued until it is ready")
            return
        }
        Log.i(TAG, "$what: stack not ready — queued, acquiring")
        // Held only while it starts and the queue goes out: the stack then
        // stays up (D7). Until 2026-09-25 this hold was never given back.
        holding(context) { ready ->
            if (!ready) {
                Log.e(TAG, "$what: acquire failed — stays queued")
                return@holding
            }
            // A stack that was already up sends no ready signal.
            if (isReady) flush()
        }
    }

    /** Wait up to [timeoutMs] for the stack to be fully ready: on the start's own signal, not a poll. */
    suspend fun awaitReady(timeoutMs: Long = 30_000L): Boolean {
        if (isReady) return true
        val d = readyDeferred ?: return false
        return kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { d.await() } ?: false
    }

    // ---- Internal bootstrap (idempotent) ----

    private suspend fun startIfNeeded(context: Context): Boolean {
        initLock.withLock {
            if (isReady && identityHandle != 0L && routerHandle != 0L) return true

            val app = (context.applicationContext as RetichatApp)
            val deferred = CompletableDeferred<Boolean>()
            readyDeferred = deferred

            val ok = try {
                bootstrap(app)
            } catch (t: Throwable) {
                Log.e(TAG, "Bootstrap threw", t)
                false
            }
            isReady = ok
            deferred.complete(ok)
            // Initialization has finished: messages queued while it ran go
            // out now, after the message-state callback and
            // ConnectionStateManager are registered (§5): DMs and group posts,
            // then channel posts (James, 2026-10-11).
            if (ok) {
                app.repository.onStackReady()
                app.rfedChannelClient.onStackReady()
                // The hellos answered while the start ran are brought in step now (RfedHello).
                RfedHello.onStackReady(app)
            }
            return ok
        }
    }

    private suspend fun bootstrap(app: RetichatApp): Boolean {
        DebugStartDelay.hold(app)
        if (!RetichatBridge.isLoaded) {
            app.updateServiceState(error = "Native library not loaded")
            Log.w(TAG, "Native library not loaded")
            return false
        }

        val configDir = File(app.filesDir, "reticulum").also { it.mkdirs() }

        // Read enabled interfaces; if none are configured, inject the same
        // three invisible fallback backbones that iOS uses: the first three
        // to answer a test of all of them at once (DefaultEndpointManager).
        // They are picked once per start, so with D7 once per process: a set
        // padded while offline, or a backbone that dies later, stays until a
        // Settings restart or process death.
        var interfaces = app.database.interfaceConfigDao().enabledInterfaces()
        val useDefault = interfaces.isEmpty() && UserPreferences.isDefaultTcpEnabled(app)
        val defaultBackbones =
            if (useDefault) DefaultEndpointManager.selectFallbackEndpoints(app) else emptyList()
        if (useDefault) {
            Log.i(
                TAG,
                "No interfaces configured — default backbones " +
                    defaultBackbones.joinToString { "${it.first}:${it.second}" },
            )
            interfaces = DefaultEndpointManager.fallbackInterfaceConfigs(defaultBackbones)
        }
        DefaultEndpointManager.setInUse(defaultBackbones)
        // The built-in AutoInterface (Settings' Local network switch, off by
        // default). Wi-Fi passes it the multicast it finds peers by only
        // while the lock is held, so the lock is taken before the stack
        // starts and kept until it stops.
        val autoInterface = UserPreferences.isAutoInterfaceEnabled(app)
        if (autoInterface) LocalNetwork.acquire(app)
        writeReticulumConfig(configDir, interfaces, autoInterface)

        if (!RetichatBridge.init(configDir.absolutePath)) {
            val err = RetichatBridge.lastError() ?: "unknown"
            if (err.contains("already", ignoreCase = true)) {
                Log.i(TAG, "Reticulum already initialised — continuing")
            } else {
                app.updateServiceState(error = "Init failed: $err")
                Log.e(TAG, "Init failed: $err")
                LocalNetwork.release()
                return false
            }
        }

        // Identity
        val idFile = File(app.filesDir, "identity")
        identityHandle = if (idFile.exists()) {
            RetichatBridge.identityFromFile(idFile.absolutePath)
        } else {
            val h = RetichatBridge.identityCreate()
            if (h != 0L) RetichatBridge.identityToFile(h, idFile.absolutePath)
            h
        }
        if (identityHandle == 0L) {
            app.updateServiceState(error = "Identity failed: ${RetichatBridge.lastError()}")
            return false
        }

        // LXMRouter
        val storagePath = File(app.filesDir, "lxmf_storage").also { it.mkdirs() }
        routerHandle = RetichatBridge.routerCreate(identityHandle, storagePath.absolutePath)
        if (routerHandle == 0L) {
            app.updateServiceState(error = "Router failed: ${RetichatBridge.lastError()}")
            return false
        }

        // DISPLAY_NAMES.md: the Message Display Name goes in 0xD1 of messages
        // (the router's name ledger); the Announce Display Name is public and
        // must be set before the first announce (the publish below).
        destHandle = RetichatBridge.routerRegisterDelivery(
            routerHandle, identityHandle, UserPreferences.getMessageDisplayName(app),
        )
        if (!RetichatBridge.routerSetAnnounceDisplayName(routerHandle, UserPreferences.getAnnounceDisplayName(app))) {
            Log.e(TAG, "announce display name not set: ${RetichatBridge.lastError()}")
        }

        selfDestHash = RetichatBridge.destinationHash(identityHandle, "lxmf", "delivery")
            ?: ByteArray(0)

        // The distro identity, if this device holds one, is the identity the app
        // sends from — load it before anything can send. Queued messages go out
        // once bootstrap has finished (ChatRepository.onStackReady), and the
        // flush picks its source with DistroManager.sendingIdentity: a distro
        // loaded later let a queued message go out from the device address
        // with no RFed SPEC §17.11 sent-copy. Loaded before repo.configure(),
        // the first thing to hand out the router. It needs only identity
        // handles (native library, above), not the router or the network.
        runCatching { DistroManager.init(app) }
            .onFailure { Log.e(TAG, "DistroManager.init failed", it) }

        // Wire up repository
        val repo = app.repository
        repo.configure(selfDestHash, routerHandle, identityHandle)

        // The router's stranger filter off: the app applies the privacy filter
        // (DeliveryPolicy), before the delivery callback can fire.
        repo.primeCoreDeliveryPrivacy()
        // Contacts' announces carry their announce names (DISPLAY_NAMES.md §5.1).
        repo.watchContactAnnounces()

        RetichatBridge.routerSetDeliveryCallback(routerHandle, object : MessageCallback {
            override fun onMessage(
                hash: ByteArray, srcHash: ByteArray, destHash: ByteArray,
                title: String, content: String, timestamp: Double, signatureValid: Boolean,
                unverifiedReason: Int, fieldsRaw: ByteArray, senderKey: ByteArray?, packed: ByteArray?,
            ) {
                repo.onMessageReceived(
                    hash, srcHash, destHash, title, content, timestamp, signatureValid,
                    unverifiedReason, fieldsRaw, senderKey, packed,
                )
            }
        })

        RetichatBridge.routerSetAnnounceCallback(routerHandle, object : AnnounceCallback {
            override fun onAnnounce(destHash: ByteArray, displayName: String?) {
                repo.onAnnounceReceived(destHash, displayName)
            }
        })

        RetichatBridge.routerSetMessageStateCallback(routerHandle, object : MessageStateCallback {
            override fun onState(hash: ByteArray, state: Int) {
                repo.onMessageState(hash, state)
            }
        })

        if (UserPreferences.isDropAnnouncesEnabled(app)) {
            RetichatBridge.setDropAnnounces(true)
        }

        if (selfDestHash.isNotEmpty()) {
            // Hand the delivery destination off to Transport's auto-announce
            // daemon: it will announce immediately, on every interface
            // false→true online transition, and every 65 minutes thereafter,
            // each held per interface to one announce per 65 minutes. A TCP
            // connection that was gone for ten minutes is announced on at once
            // when it returns.
            // Replaces the old "announce once at startup + hope" pattern.
            // Over an hour, since Reticulum counts an announce sooner than that
            // against the address, and after five of those RNS 1.6 makes no
            // path from the next ones.
            if (!RetichatBridge.transportPublishDestination(selfDestHash, 65.0 * 60.0)) {
                Log.e(TAG, "delivery destination not published: ${RetichatBridge.lastError()}")
            }
        }

        // The device holds no rfed.delivery inbox of its own any more
        // (RFed-spec-next RFed.md, Appendix A: everything is fetched over
        // the link).

        // Hand the router to ConnectionStateManager so it can register the
        // APP_LINK status callback, the network-change trigger, and pre-open
        // the rfed.channel link.  MUST happen before any async work that
        // calls ConnectionStateManager.appLinkSend (e.g. the persisted
        // channel re-subscribe below) — otherwise routerHandle==0 and the
        // first wave of sends fail with "APP_LINK not ACTIVE".
        ConnectionStateManager.register(app, routerHandle)
        // The alias, before the hellos are brought in step: the relays they
        // are compared with are under it (§6.1).
        RfedNotifyRegistrar.loadAlias(app)

        // What this device owes its distro (RFed SPEC §17.12, §17.11): load what a previous run
        // left owed and listen for the propagation link, whose coming-up uploads it. The link is
        // the router's, opened by the sync and the send paths: this never starts it.
        runCatching { DistroOutboxRuntime.start(app) }
            .onFailure { Log.e(TAG, "DistroOutboxRuntime.start failed", it) }
        // Offline use of the distro address (RFed SPEC §17.15): listen to the link to RFed and to
        // what comes to the offline address. It holds and announces nothing until the device is offline.
        runCatching { DistroOffline.start(app) }
            .onFailure { Log.e(TAG, "DistroOffline.start failed", it) }

        // The home node's link: its hello makes it this device's link there,
        // and LXMF messages are pushed on it (§3.2, §3.4); without it RFed
        // can reach a running app only by FCM push. When it cannot be made,
        // the backup node takes over (§7.3, RfedBackup).
        runCatching { PropagationStream.start(app, routerHandle, identityHandle, selfDestHash) }
            .onFailure { Log.e(TAG, "PropagationStream.start failed", it) }
        runCatching { RfedBackup.atStart(app) }
            .onFailure { Log.e(TAG, "RfedBackup.atStart failed", it) }

        // The links to the nodes of the persisted channels: each one's hello
        // brings the node and this device in step, the Distro's queue first
        // (RfedHello; DESIGN_PRINCIPLES §5). Nothing is sent per channel.
        // A stop under it (restart) ends this start instead.
        val stopsAtStart = stops
        val stopped = { stops != stopsAtStart }
        app.applicationScope.launch(Dispatchers.IO) {
            // // NEVER REMOVE EVER — see DESIGN_PRINCIPLES.md §1
            runCatching { app.rfedChannelClient.scheduleResubscribeOnRfedChannelActive(superseded = stopped) }
                .onFailure { Log.e(TAG, "scheduleResubscribeOnRfedChannelActive failed", it) }
        }

        val hashHex = selfDestHash.joinToString("") { "%02x".format(it) }
        app.updateServiceState(
            isInitialized = true,
            identityHashHex = hashHex,
        )
        // Settings' count is what is online, told now and at every interface
        // up- and down-edge (L83, 2026-10-18). It was the enabled rows counted
        // here once, so it said 0 with RTNode Bluetooth up and kept a dropped
        // backbone.
        if (!RetichatBridge.onlineInterfaceCountRegister { count, peers ->
                app.updateInterfaceCount(count, peers)
                // The same edge decides whether the device is offline (RFed SPEC §17.15).
                DistroOffline.onInterfaceEdge()
            }) {
            Log.e(TAG, "onlineInterfaceCountRegister failed: ${RetichatBridge.lastError()}")
        }

        // The old-version node this device used, told once to forget it
        // (RFed-spec-next RFed.md §11.4), before the switch to the default can
        // clear the node chosen in Settings.
        if (identityHandle != 0L) RfedNotifyRegistrar.tellOldNodeOnce(app, identityHandle)
        // The push token at the bridge, in the new form once its old-form
        // removal is proved (§6.4, §11.4). The relays at the node, and the
        // Distro's registration, follow the home node's hello (RfedHello).
        try {
            FcmTokenRegistrar.registerIfNeeded(app, selfDestHash)
        } catch (t: Throwable) {
            Log.e(TAG, "FcmTokenRegistrar.registerIfNeeded failed", t)
        }
        if (identityHandle != 0L) {
            // This device's own wake address, with a Bluetooth radio configured:
            // hosted after the delivery destination is published and before
            // Bluetooth starts, so the RTNode's up-edge announces it too (MeshWake).
            runCatching { setUpMeshWake(app, withChannels = false) }
                .onFailure { Log.e(MeshWake.TAG, "setUpMeshWake failed", it) }
        }

        // Bluetooth to any RTNode in range, after the delivery destination is
        // published and ConnectionStateManager registered: an RTNode's
        // interface comes up the moment its link settles, and that up-edge is
        // when Transport announces the published destination on it and
        // app-links re-attempts its held links (DESIGN_PRINCIPLES §5). Off
        // unless the user turned it on in Settings, which is where the
        // Bluetooth permission is asked for.
        if (UserPreferences.isRtnodeBluetoothEnabled(app)) {
            runCatching { RTNodeBluetooth.start(app, configDir.absolutePath) }
                .onFailure { Log.e(TAG, "RTNodeBluetooth.start failed", it) }
        }

        Log.i(TAG, "StackRuntime ready — dest=$hashHex, ${interfaces.size} interface(s)")
        return true
    }

    private fun shutdownNow(app: RetichatApp) {
        Log.i(TAG, "Shutting down stack (refCount=${refCount.get()})")
        // First: a request this stop leaves without an answer reads it (stops).
        stops++
        isReady = false
        readyDeferred = null
        // The next start registers the distro again (the node may have changed).
        RfedDistroClient.onStackStopped()
        // No proof can come for an upload still open: each is decided not proved, and nothing is sent.
        DistroOutboxRuntime.stop()
        DistroOffline.stop()

        ConnectionStateManager.unregister()
        runCatching { RetichatBridge.onlineInterfaceCountUnregister() }

        // Bluetooth first among the stack's parts: its RTNode interfaces
        // leave Transport before the stack shuts down (no-op if never started).
        runCatching { RTNodeBluetooth.stop() }
            .onFailure { Log.e(TAG, "RTNodeBluetooth.stop failed", it) }
        // The device's own wake address goes with the stack; the next start
        // loads the alias and hosts it again (MeshWake).
        RfedNotifyRegistrar.onStackStopped()
        FcmTokenRegistrar.onStackStopped()

        app.repository.configure(ByteArray(0), 0L, 0L)

        PropagationStream.stop()
        RfedLink.reset()
        RfedBackup.onStackStopped()

        if (selfDestHash.isNotEmpty()) {
            runCatching { RetichatBridge.transportUnpublishDestination(selfDestHash) }
        }

        if (routerHandle != 0L) {
            runCatching { RetichatBridge.routerDestroy(routerHandle) }
            routerHandle = 0L
        }
        if (identityHandle != 0L) {
            runCatching { RetichatBridge.identityDestroy(identityHandle) }
            identityHandle = 0L
        }
        destHandle = 0L
        selfDestHash = ByteArray(0)
        runCatching { RetichatBridge.shutdown() }
        LocalNetwork.release()
        app.updateServiceState()
    }

    /**
     * Settings' Apply, when a change is one the stack reads only at bootstrap
     * (the RFed node, Default TCP, Local network, the custom interfaces): tear
     * the stack down and bring it straight back up so it takes effect. Until
     * 2026-10-19 a Restart button did this, and the Local network switch on
     * its own. Holders keep their references
     * (the app on screen still owns one), so the count is untouched. The only
     * stop in the process's life (D7).
     *
     * Until 2026-09-24 the button called forceShutdown (removed 2026-09-25),
     * which zeroed the count and waited for some later acquire() to
     * re-bootstrap; with the app already in the foreground nothing acquired
     * again and the status stayed "Not started".
     */
    suspend fun restart(context: Context): Boolean {
        val app = context.applicationContext as RetichatApp
        initLock.withLock { shutdownNow(app) }
        return startIfNeeded(app)
    }

    /**
     * Settings' Apply changed only the Nearby RTNode switch: bring Bluetooth
     * in line with the preference now, with no restart. Always off the main thread: start
     * reads and writes the Bluetooth identity and starts the engine over JNI,
     * and stop blocks until the engine lets go of its interfaces.
     *
     * On (the switch turns on only once the permissions are granted) starts
     * it exactly as bootstrap does, and only on a ready stack: isReady is set
     * after bootstrap has published the delivery destination and registered
     * ConnectionStateManager, so the RTNode interface's up-edge still finds
     * the destination to announce and the held links to re-attempt
     * (DESIGN_PRINCIPLES §5). With the stack not ready there is nothing to
     * start here: the bootstrap that will make it ready reads the preference,
     * now true, and starts it. RTNodeBluetooth.start is called directly: with
     * the switch off at stack start it never ran, so nothing is waiting on
     * the grant. Off stops it.
     *
     * Serialised with bootstrap, shutdown and restart by initLock, and the
     * preference is read under the lock, so two quick Applies end in the
     * last one's state.
     *
     * The switch is also what decides, with no RNode saved, whether this
     * device hosts its own relay (MeshWake), so on a ready stack it is
     * brought in line here as well: hosted before Bluetooth starts (the
     * RTNode's up-edge announces it), unregistered after Bluetooth stops.
     */
    suspend fun applyRtnodeBluetoothSetting(context: Context) {
        val app = context.applicationContext as RetichatApp
        withContext(Dispatchers.IO) {
            initLock.withLock {
                if (!UserPreferences.isRtnodeBluetoothEnabled(app)) {
                    runCatching { RTNodeBluetooth.stop() }
                        .onFailure { Log.e(TAG, "RTNodeBluetooth.stop failed", it) }
                    if (isReady) {
                        runCatching { setUpMeshWake(app, withChannels = true) }
                            .onFailure { Log.e(MeshWake.TAG, "setUpMeshWake failed", it) }
                    }
                } else if (isReady) {
                    runCatching { setUpMeshWake(app, withChannels = true) }
                        .onFailure { Log.e(MeshWake.TAG, "setUpMeshWake failed", it) }
                    val configDir = File(app.filesDir, "reticulum")
                    runCatching { RTNodeBluetooth.start(app, configDir.absolutePath) }
                        .onFailure { Log.e(TAG, "RTNodeBluetooth.start failed", it) }
                } else {
                    Log.i(TAG, "Nearby RTNode on; the stack is not up: its next bootstrap starts Bluetooth")
                }
            }
        }
    }

    // ── Mesh wake (MeshWake.kt) ───────────────────────────────────────

    /**
     * The type a saved RNode's interface row would have (Reticulum's config
     * name). Settings offers only TCP Client on Android today, so in practice
     * the Nearby RTNode switch alone decides.
     */
    private const val RNODE_INTERFACE_TYPE = "RNodeInterface"

    /**
     * RFed-spec-next RFed.md §6.5: with a mesh radio set up, this device hosts
     * its wake address under its alias and registers a relay with no bridge
     * ([RfedNotifyRegistrar.hostWake]); with none it hosts none, and the home
     * node's hello removes the relay it still lists. Port of `setUpMeshWake`
     * in Retichat-ios ChatRepository.swift. Called under initLock, with the
     * stack's identity and the alias loaded.
     */
    @Suppress("UNUSED_PARAMETER")
    private suspend fun setUpMeshWake(app: RetichatApp, withChannels: Boolean) {
        val wanted = MeshWake.wanted(
            savedRNode = app.database.interfaceConfigDao().enabledInterfaces().any { it.type == RNODE_INTERFACE_TYPE },
            rtnodeSwitchOn = UserPreferences.isRtnodeBluetoothEnabled(app),
        )
        if (!wanted) return
        hostWake(app)
    }

    /** Host this device's wake address (§6.5): with a mesh radio set up, or on a low data rate connection (RfedLink). */
    fun hostWake(app: RetichatApp) {
        RfedNotifyRegistrar.hostWake(app) { opened -> onMeshWake(app, opened) }
    }

    /**
     * A wake RFed sent to this device's own wake address over the mesh
     * (MeshWake), opened with the alias, on a Transport thread. A wake that
     * names no node of this device's, its home or its backup (§6.3, §7.3), is
     * ignored, as is a channel wake for a channel not joined here; any other
     * collects what RFed holds, as the hello of the node it names lists it
     * ([RfedCollect]). One line in the log for each.
     */
    private fun onMeshWake(app: RetichatApp, opened: String) {
        val wake = MeshWake.parse(opened)
        val channelHash = wake?.channel
        val named = wake?.let { RfedBackup.nodeNamed(app, it.node) }
        when {
            wake == null -> Log.i(MeshWake.TAG, "Mesh wake: not one this alias opens, ignored")
            named == null -> Log.i(MeshWake.TAG, "Mesh wake naming another node, ignored")
            channelHash == null -> {
                val message = wake.message?.toHex()?.take(16) ?: "-"
                Log.i(MeshWake.TAG, "Mesh wake from RFed for message $message: collecting")
                RfedCollect.request(app, "a wake for message $message", node = named)
            }
            else -> app.applicationScope.launch(Dispatchers.IO) {
                val channelHex = channelHash.toHex()
                val channel = app.database.channelDao().activeChannels()
                    .firstOrNull { it.id.equals(channelHex, ignoreCase = true) }
                if (channel == null) {
                    Log.i(MeshWake.TAG, "Mesh wake from RFed for channel ${channelHex.take(8)}, not joined here: ignored")
                    return@launch
                }
                Log.i(MeshWake.TAG, "Mesh wake from RFed for channel '${channel.channelName}': collecting")
                RfedCollect.request(app, "a wake for channel '${channel.channelName}'", node = named)
            }
        }
    }
}

/**
 * Debug builds only: the staging probe's way to act while the start has not
 * finished (test-harnesses probe_phone_group_distro, section 12: James's
 * start-up rulings of 2026-10-11). When files/debug_start_delay_ms holds a
 * number of milliseconds (1 to 30000), [StackRuntime]'s bootstrap waits that
 * long before it does anything, so for that time the start is unfinished: a
 * group or channel post waits as a DM does, and the group acts are greyed. A
 * build that is not debuggable never reads the file, and nothing in the app
 * writes it: the probe writes it with run-as, and removes it.
 */
internal object DebugStartDelay {
    const val FILE = "debug_start_delay_ms"

    /** The delay [text] asks for, in a debuggable build only; null for none. */
    fun millis(debuggable: Boolean, text: String?): Long? {
        if (!debuggable) return null
        return text?.trim()?.toLongOrNull()?.takeIf { it in 1..30_000 }
    }

    suspend fun hold(context: Context) {
        val debuggable = (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!debuggable) return
        val file = File(context.filesDir, FILE)
        val ms = millis(true, runCatching { if (file.exists()) file.readText() else null }.getOrNull()) ?: return
        Log.i("StackRuntime", "debug start delay: the start waits $ms ms (files/$FILE, a debuggable build only)")
        delay(ms)
    }
}
