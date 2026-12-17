package com.newendian.retichat.service

import android.content.Context
import android.util.Log
import com.newendian.retichat.RetichatApp
import com.newendian.retichat.bridge.InterfaceOnlineCallback
import com.newendian.retichat.bridge.PropagationLinkCallback
import com.newendian.retichat.bridge.PropagationUploadCallback
import com.newendian.retichat.bridge.RetichatBridge
import com.newendian.retichat.data.repository.DistroHolding
import com.newendian.retichat.data.repository.Reactions
import com.newendian.retichat.service.DistroCodec.toHex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * What this device owes its distro, on Android: the [DistroOutbox] wired to Room
 * ([RoomOutboxStore]), to the propagation link and uploads in the JNI crate
 * ([RetichatBridge.propagationUpload] and its link events), to the stack's start
 * and stop, and to the distro the device holds ([DistroManager]). RFed SPEC
 * §17.12 "On the sending device", §17.11, "The phones' outbox".
 *
 * Everything the outbox decides runs on one thread (`distro-outbox`), so each
 * event, a proof, a loss or a link coming up, runs to completion before the
 * next, as the web's single thread gives it. The JNI calls its events from Rust
 * threads, which only hand them over. Building an upload (its stamp) runs on
 * the IO dispatcher.
 *
 * It never starts the propagation link: the link is the one the router holds
 * for the propagation node ([PropagationSync] and the send paths set the node
 * and open it), and what is owed waits for that link to come up. With an RFed
 * node that announces protocol version 2 that link is the node's rfed.link
 * ([RfedPropagationCarrier]; RFed-spec/Link.md, "LXMF propagation on
 * rfed.link"): an upload goes as a `/propagation/upload` request, its answer
 * `true` is the proof, and the link events followed are rfed.link's. A loss
 * there never tears the link down: it carries every other RFed request.
 *
 * The link comes up in two ways (James, 2026-10-03), and both are events the
 * stack tells, never read by polling (DESIGN_PRINCIPLES §1 and §3): a new link's
 * establishment (AppLinks' ACTIVE, [DistroOutbox.onLinkEstablished]), and a STALE
 * link's recovery because the node is heard on it again (AppLinks' RECOVERED,
 * [DistroOutbox.onLinkRecovered]). The reference's `Link.__receive` makes a STALE
 * link ACTIVE again and tells no one; Reticulum-rust's `link_recovered` callback
 * (an API extension, PARITY-AUDIT-1.5.2.md A34) tells AppLinks, which reports
 * RECOVERED with the link's id, for the link it still holds. Until that was wired
 * (2026-10-06) what was owed when a STALE link recovered waited for the next
 * establishment (about 35 s on staging). A held STALE link that is replaced by a
 * new one, or that times out and is re-opened, is an establishment as before; the
 * outbox itself runs a recovery only while that link is still the propagation
 * link ([DistroOutbox.onLinkRecovered]).
 *
 * A third event sends only what never left the device (James, 2026-10-06,
 * DESIGN_PRINCIPLES §3, what a device owes its distro): a Reticulum interface
 * coming online ([DistroOutbox.onInterfaceOnline]). An upload whose packet could
 * not be queued on the link is no failure, and a short drop leaves the
 * propagation link up, so no coming-up follows; Transport's own up-edge
 * (`Transport::set_interface_online` false to true, the edge AppLinks re-attempts
 * its links on, told by [RetichatBridge.interfaceOnlineRegister]) is the event.
 * It is never Android's "network available", which says only that the system
 * has a network: the interface answers it, and its up-edge, if it does, is this.
 * A Resource upload whose first advertisement no interface could carry is told
 * as never left too ([PropagationUploadCallback.onNeverLeft]: the stack
 * cancelled it and kept the link), and each upload carries the [UpEdgeMark]
 * taken just before it was handed over ([RetichatBridge.interfaceUpEdges]).
 *
 * The distro sync proof (RFed SPEC §17.13; DISTRO-SYNC-PROOF-DESIGN.md §5,
 * §7): each message owed is sealed once, right after it is packed, with the
 * same distro handle that signed it ([RetichatBridge.distroSeal]), and kept
 * with the entry in the write that owes it. The port builds a sealed entry
 * from those bytes ([SyncProofGate]): a Distro Sync message on the RFed
 * node's rfed.link (RFed-spec-next RFed.md §5.5), else LXMF's two-element
 * envelope, to any node. The signature is kept with the entry but no upload
 * sends it (APPS-NEW-PROTOCOL-PLAN.md §3).
 */
object DistroOutboxRuntime {
    private const val TAG = "DistroOutbox"

    private val serial = Executors.newSingleThreadExecutor { r -> Thread(r, "distro-outbox").apply { isDaemon = true } }
        .asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + serial)

    private val _lastError = MutableStateFlow<String?>(null)

    /** The last thing the outbox said as an error (an upload not proved, a write refused), for a screen that shows it. */
    val lastError: StateFlow<String?> = _lastError

    private val boxLock = Mutex()
    @Volatile private var box: DistroOutbox? = null
    @Volatile private var port: JniPropagationPort? = null
    @Volatile private var linkEventsRegistered = false
    @Volatile private var interfaceEventsRegistered = false
    private var distroWatch = false

    private object AndroidLog : OutboxLog {
        override fun info(message: String) { Log.i(TAG, message) }
        override fun warn(message: String) { Log.w(TAG, message) }
        override fun error(message: String) { Log.e(TAG, message); _lastError.value = message }
    }

    /** What the device holds of a distro: its holding, never the loaded state alone ([DistroOutbox]'s `holding`). */
    private fun holding(): DistroHolding = DistroManager.holding.value

    /** The outbox, made and loaded from storage on first use. */
    private suspend fun outbox(context: Context): DistroOutbox = boxLock.withLock {
        box?.let { return@withLock it }
        val app = context.applicationContext as RetichatApp
        val jni = JniPropagationPort(app, scope)
        val created = DistroOutbox(RoomOutboxStore(app.database.distroOutboxDao(), AndroidLog), jni, ::holding, AndroidLog, scope)
        withContext(serial) { created.start() }
        port = jni
        box = created
        if (!distroWatch) {
            distroWatch = true
            // Every change of the distro held (forgotten, generated, imported, a stored key the core
            // rejected), and once at load: the membership messages owed to a distro no longer held
            // are dropped (James, 2026-10-03), and none while it is held and not loaded.
            scope.launch { DistroManager.holding.collect { created.onDistroChanged() } }
        }
        created
    }

    /**
     * The stack is up (called from its bootstrap, once the router exists): load
     * what a previous run left owed and listen for the propagation link. The
     * link's coming-up (a new link's establishment) is what uploads it. A
     * propagation link that is already ACTIVE when this runs came up before it
     * listened, and is that link's coming-up all the same.
     */
    suspend fun start(context: Context) {
        val outbox = outbox(context)
        withContext(serial) { outbox.start() }
        if (!linkEventsRegistered) {
            if (RetichatBridge.propagationLinkEventsRegister(linkCallback)) linkEventsRegistered = true
            else Log.e(TAG, "link events not registered: ${RetichatBridge.lastError()}")
        }
        if (!interfaceEventsRegistered) {
            if (RetichatBridge.interfaceOnlineRegister(interfaceCallback)) interfaceEventsRegistered = true
            else Log.e(TAG, "interface events not registered: ${RetichatBridge.lastError()}")
        }
        val held = port?.held()
        if (held != null && held.active) {
            scope.launch { outbox.onLinkEstablished(held.id) }
            fetchFromSetNode()
        }
    }

    /**
     * The link to the propagation node came up. One set in Settings is asked
     * now what it holds for this device: no hello says it, as the RFed node's
     * does ([RfedHello]). The iOS app has the same (ChatRepository.swift,
     * propagationLinkCameUp).
     */
    private fun fetchFromSetNode() {
        val app = RetichatApp.appInstance ?: return
        if (!PropagationSync.hasOverride(app)) return
        Log.i(TAG, "the link to the propagation node is up: fetching what it holds")
        scope.launch { PropagationSync.runOnce(app) }
    }

    /**
     * The stack is stopping: no proof can come for an upload still open, so
     * each is decided not proved, and nothing is sent. The stack's shutdown
     * drops the link callbacks; the next [start] registers them again.
     */
    fun stop() {
        linkEventsRegistered = false
        interfaceEventsRegistered = false
        if (RetichatBridge.isLoaded) RetichatBridge.interfaceOnlineUnregister()
        val outbox = box ?: return
        scope.launch { outbox.onStop() }
    }

    /**
     * The propagation's link changed ([RfedPropagationCarrier]: to the RFed
     * node's rfed.link, or back): a link already up is its coming-up, as at
     * [start].
     */
    fun linkChanged() {
        val outbox = box ?: return
        val held = port?.held() ?: return
        if (held.active) scope.launch { outbox.onLinkEstablished(held.id) }
    }

    private val linkCallback = object : PropagationLinkCallback {
        override fun onLink(destHash: ByteArray, status: Int, linkId: ByteArray?) {
            val node = port?.linkDest() ?: return
            if (!destHash.contentEquals(node)) return
            val id = linkId?.takeIf { it.isNotEmpty() }?.toHex()
            Log.d(TAG, "propagation link status=$status link=${id?.take(8)}")
            // A new propagation link's establishment is its ACTIVE event, carrying the link.
            if (status == RetichatBridge.AppLinkStatus.ACTIVE && id != null) {
                val outbox = box ?: return
                scope.launch { outbox.onLinkEstablished(id) }
                fetchFromSetNode()
            }
            // A STALE propagation link that heard the node again is up again: its RECOVERED event.
            if (status == RetichatBridge.AppLinkStatus.RECOVERED && id != null) {
                val outbox = box ?: return
                scope.launch { outbox.onLinkRecovered(id) }
            }
        }
    }

    /** A Reticulum interface came online (Transport's up-edge): what never left the device goes, if the propagation link is up. */
    private val interfaceCallback = object : InterfaceOnlineCallback {
        override fun onInterfaceOnline(name: String) {
            val outbox = box ?: return
            scope.launch { outbox.onInterfaceOnline(name) }
        }
    }

    // ---- What the user's actions owe ----

    /**
     * The user joined or left [channelName] on this device ([op] "join" or
     * "leave", at [atMs] from [DistroChannelSync.stampLocal]): with a distro,
     * owe it the membership message C (RFed SPEC §17.12 "Who sends it"). The
     * message is packed and signed by the distro once, here, and kept until the
     * node proves it. A later action on the channel replaces it. Nothing here
     * waits for the network: the upload is made on its own coroutine. Never throws.
     */
    suspend fun oweChannelSync(context: Context, op: String, channelName: String, channelHashHex: String, atMs: Long) {
        try {
            val (distro, signer) = DistroManager.signing() ?: return
            val deviceHex = StackRuntime.selfDestHash.toHex()
            if (!DistroCodec.isHex32(deviceHex)) {
                Log.w(TAG, "the $op of #$channelName not sent to the distro: this device's address is not known (§17.12)")
                return
            }
            val label = "the $op of #$channelName (§17.12)"
            val packed = pack(distro, signer, label) { handle ->
                RetichatBridge.messageSetDistroChannelSync(handle, op, channelName, atMs, deviceHex)
            } ?: return
            val entry = OwedEntry(
                id = DistroChannelSync.entryId(channelHashHex), kind = OwedKind.CHANNEL,
                distro = distro.deliveryHashHex, distroKey = distro.publicKeyHex,
                msgHash = packed.hash, packed = packed.bytes, label = label, op = op, name = channelName, atMs = atMs,
                sealed = packed.sealed?.sealed, syncSig = packed.sealed?.syncSig,
            )
            val outbox = outbox(context)
            withContext(serial) { outbox.owe(entry) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "The $op of #$channelName was not sent to the distro (§17.12): ${e.message}")
            _lastError.value = "The $op of #$channelName was not sent to the distro: ${e.message}"
        }
    }

    /**
     * The §17.11 sent-copy of a message M this device just sent as the distro to
     * [recipient]: the same text, from D to D, with the recipient (0xFC) and
     * this device's address (0xFD), packed and signed once and owed until the
     * node proves it. REACTIONS-DESIGN.md §5.2: it also carries M's LXMF hash
     * [sentHash] (key 12) when known, and M's field 0x40 when M is a
     * [reaction], so the other devices of D can find M, or apply the reaction.
     * Never throws.
     */
    suspend fun oweSentCopy(
        context: Context,
        recipient: ByteArray,
        title: String,
        content: String,
        sentHash: String? = null,
        reaction: Reactions.Outgoing? = null,
    ) {
        try {
            val (distro, signer) = DistroManager.signing() ?: return
            val recipientHex = recipient.toHex()
            val deviceHex = StackRuntime.selfDestHash.toHex()
            if (!DistroCodec.isHex32(deviceHex)) {
                Log.w(TAG, "sent-copy: this device's address is not known — no copy for ${recipientHex.take(8)}")
                return
            }
            val label = "the sent-copy for ${recipientHex.take(8)} (§17.11)"
            val packed = pack(distro, signer, label, title = title, content = content) { handle ->
                GroupFields.setSentCopy(GroupFields.Message(handle), recipientHex, deviceHex, sentHash, reaction) { to, c ->
                    RetichatBridge.messageSetReaction(handle, to, c)
                }
            } ?: return
            val entry = OwedEntry(
                id = "sent:${packed.hash}", kind = OwedKind.SENT,
                distro = distro.deliveryHashHex, distroKey = distro.publicKeyHex,
                msgHash = packed.hash, packed = packed.bytes, label = label, toHex = recipientHex,
                sealed = packed.sealed?.sealed, syncSig = packed.sealed?.syncSig,
            )
            val outbox = outbox(context)
            withContext(serial) { outbox.owe(entry) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "The sent-copy for ${recipient.toHex().take(8)} was not sent to the distro (§17.11): ${e.message}")
            _lastError.value = "A sent message was not copied to the distro: ${e.message}"
        }
    }

    /**
     * The group sync G of a user action in a D-group (RFed SPEC §17.14;
     * GROUPS-DISTRO-DESIGN.md §10.5-§10.6): from D to D, empty title and
     * content, its fields written by the shared layer from [sync]'s JSON,
     * packed and signed by D once, sealed, and owed until the node proves it.
     * Owed only as the distro [distroHex] the group's own address names, and
     * only while this device holds it loaded: a group whose D this device no
     * longer holds owes nothing (§8.7). Each G is its own entry, kept when the
     * device gives D up. Never throws; returns whether it was owed.
     */
    suspend fun oweGroupSync(context: Context, distroHex: String, sync: GroupSync): Boolean {
        val label = sync.label
        try {
            val (distro, signer) = DistroManager.signing() ?: run {
                Log.w(TAG, "$label not owed: no distro is loaded (§8.7)")
                return false
            }
            if (distro.deliveryHashHex != distroHex) {
                Log.w(TAG, "$label not owed: the group's own address ${distroHex.take(8)} is not the distro held now (${distro.deliveryHashHex.take(8)}, §8.7)")
                return false
            }
            val deviceHex = StackRuntime.selfDestHash.toHex()
            if (!DistroCodec.isHex32(deviceHex)) {
                Log.w(TAG, "$label not owed: this device's address is not known")
                return false
            }
            val packed = pack(distro, signer, label) { handle ->
                RetichatBridge.messageSetDistroGroupSync(handle, sync.toJson(), distroHex, deviceHex)
            } ?: return false
            val entry = OwedEntry(
                id = DistroGroupSync.entryId(packed.hash), kind = OwedKind.GROUP,
                distro = distro.deliveryHashHex, distroKey = distro.publicKeyHex,
                msgHash = packed.hash, packed = packed.bytes, label = label,
                op = sync.op, name = sync.groupId, atMs = sync.atMs,
                sealed = packed.sealed?.sealed, syncSig = packed.sealed?.syncSig,
            )
            val outbox = outbox(context)
            withContext(serial) { outbox.owe(entry) }
            return true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "$label was not owed to the distro: ${e.message}")
            _lastError.value = "A group action was not copied to your other devices: ${e.message}"
            return false
        }
    }

    /**
     * A message this device took at its offline address (RFed SPEC §17.15):
     * [sealed], the sender's sealed message to [distro], and the sender's
     * [stamp], with its LXMF hash [msgHash] as the unwrap read it. It is owed
     * to RFed as a sent-copy is (DESIGN_PRINCIPLES §3; James, 2026-11-17: "like
     * sent copies"): signed for the Distro Sync proof once, now, with [signer],
     * the distro handle that opened it, then kept until the node proves it and
     * uploaded as it came, after the pull at the next coming-up unless that
     * pull brings it. Never throws.
     */
    suspend fun oweDirect(
        context: Context,
        distro: DistroManager.DistroState,
        signer: Long,
        msgHash: String,
        sealed: ByteArray,
        stamp: ByteArray,
    ) {
        val label = "the message ${msgHash.take(8)} received direct (§17.15)"
        try {
            val sig = withContext(Dispatchers.IO) { RetichatBridge.distroDirectSign(signer, sealed) }
            if (sig == null) {
                Log.e(TAG, "$label was not owed to the distro: no Distro Sync proof could be made (${RetichatBridge.lastError()})")
                _lastError.value = "A message received directly was not copied to your other devices: ${RetichatBridge.lastError()}"
                return
            }
            val entry = OwedEntry(
                id = "direct:$msgHash", kind = OwedKind.DIRECT,
                distro = distro.deliveryHashHex, distroKey = distro.publicKeyHex,
                msgHash = msgHash, packed = ByteArray(0), label = label,
                sealed = sealed, syncSig = sig, stamp = stamp,
            )
            val outbox = outbox(context)
            withContext(serial) { outbox.owe(entry) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "$label was not owed to the distro: ${e.message}")
            _lastError.value = "A message received directly was not copied to your other devices: ${e.message}"
        }
    }

    /**
     * RFed brought the message [msgHash], in a pull or a live delivery: a
     * message received direct with that hash is owed no more (§17.15). Told on
     * the outbox's thread in the order the messages came, so a pull's messages
     * are all told before [pulled] runs.
     */
    fun brought(msgHash: String) {
        val outbox = box ?: return
        scope.launch { outbox.onBrought(msgHash) }
    }

    /**
     * A pull of the distro finished with every round answered: the messages
     * received direct that it did not bring go now (§17.15, [DistroOutbox.onPulled]).
     */
    fun pulled() {
        val outbox = box ?: return
        scope.launch { outbox.onPulled() }
    }

    /** A message packed once ([bytes], its hash [hash] in hex) and, unless that failed, sealed for the sync proof. */
    private class Packed(val bytes: ByteArray, val hash: String, val sealed: RetichatBridge.DistroSealed?)

    /**
     * Make a message from the distro to the distro (its key, the identity
     * [signer], signs it), set its fields with [fields], pack and sign it once, and return its
     * LXMF bytes and message hash (hex). Null, said, when any step fails. The
     * message is made DIRECT only so that packing needs no destination: it is
     * never sent from here; only the bytes it packs to are kept.
     *
     * Then it is sealed for the distro sync proof (RFed SPEC §17.13;
     * DISTRO-SYNC-PROOF-DESIGN.md §5.1) by the same [signer]: encrypted to the
     * distro once and signed by it, the bytes every upload of [label] carries.
     * Local work, here off the main thread where the packing runs. A seal that
     * fails is said as an error and the message is still owed, without it: it
     * is built the legacy way and wakes the distro's devices once.
     */
    private suspend fun pack(
        distro: DistroManager.DistroState,
        signer: Long,
        label: String,
        title: String = "",
        content: String = "",
        fields: (Long) -> Boolean,
    ): Packed? = withContext(Dispatchers.IO) {
        val distroHash = DistroCodec.hexToBytes(distro.deliveryHashHex) ?: return@withContext null
        val handle = RetichatBridge.messageCreate(
            destHash = distroHash, srcHash = distroHash, content = content, title = title,
            method = RetichatBridge.DeliveryMethod.DIRECT, identityHandle = signer,
        )
        if (handle == 0L) {
            Log.e(TAG, "messageCreate failed: ${RetichatBridge.lastError()}")
            return@withContext null
        }
        try {
            if (!fields(handle)) {
                Log.e(TAG, "setting the fields failed: ${RetichatBridge.lastError()}")
                return@withContext null
            }
            val packed = RetichatBridge.messagePack(handle)
            val hash = RetichatBridge.messageGetHash(handle)?.toHex()
            if (packed == null || hash == null) {
                Log.e(TAG, "packing failed: ${RetichatBridge.lastError()}")
                return@withContext null
            }
            val sealed = RetichatBridge.distroSeal(signer, packed)
            if (sealed == null) {
                Log.e(TAG, "$label could not be sealed for the distro sync proof (§17.13): ${RetichatBridge.lastError()} — " +
                    "it is owed without the proof, and wakes the distro's devices once")
            }
            Packed(packed, hash, sealed)
        } finally {
            RetichatBridge.messageDestroy(handle)
        }
    }

    // ---- The JNI side of the outbox's port ----

    /** [PropagationPort] over the JNI crate: the link AppLinks holds for the propagation node, and uploads on it. */
    private class JniPropagationPort(private val context: Context, private val scope: CoroutineScope) : PropagationPort {
        /**
         * The propagation node: the one every send path and the sync set on the
         * router ([PropagationSync.resolvePropagationOverride]: the Settings
         * override, else the RFed node's own lxmf.propagation). Null when none is known.
         */
        fun node(): ByteArray? {
            if (!RetichatBridge.isLoaded) return null
            val hex = PropagationSync.resolvePropagationOverride(context) ?: return null
            return DistroCodec.hexToBytes(hex.trim().lowercase())?.takeIf { it.size == 16 }
        }

        /**
         * The RFed node whose rfed.link carries the uploads: when the propagation
         * node is its own lxmf.propagation and it announces protocol version 2
         * ([RfedPropagationCarrier]). Null: they go on the link to lxmf.propagation.
         */
        fun rfedCarrier(): String? {
            val node = node() ?: return null
            if (!RfedPropagationCarrier.carries(node)) return null
            // The node in use: home, or the backup while it is activated (RFed.md §7.3).
            return RfedBackup.nodeInUse(context).takeIf { it.length == 32 }
        }

        /** The destination whose link the uploads go on, and whose link events the outbox follows. */
        fun linkDest(): ByteArray? = rfedCarrier()?.let { RfedLink.destHash(it) } ?: node()

        override fun held(): HeldLink? {
            val dest = linkDest() ?: return null
            val link = RetichatBridge.propagationLink(dest) ?: return null
            return HeldLink(link.id, link.active)
        }

        /**
         * A sealed entry is built from its stored bytes ([SyncProofGate]), with
         * no proof for any node; a legacy entry (owed before the proof, or not
         * sealed) the way it always was.
         */
        override suspend fun build(entry: OwedEntry): ByteArray = withContext(Dispatchers.IO) {
            val node = node() ?: throw IllegalStateException("no propagation node is configured")
            val key = DistroCodec.hexToBytes(entry.distroKey) ?: throw IllegalStateException("the distro's key is not hex")
            val how = SyncProofGate.buildFor(entry)
            // On the RFed node's link a sealed entry is a Distro Sync message
            // (RFed-spec-next RFed.md §5.5): the mark, the message as LXMF would
            // upload it (its Distro Address, then its encrypted part: the
            // sealed bytes), and LXMF's stamp over both, at what the node's
            // lxmf.propagation announce asks less its flexibility (§8). The
            // node hands it to the Distro's other devices and wakes none of them.
            val sealed = entry.sealed
            val rfed = rfedCarrier()
            if (rfed != null && how is SyncProofGate.Build.Sealed && sealed != null) {
                val asks = RfedProtocol.node(rfed)?.lxmfAsks
                    ?: throw IllegalStateException("LXMF's terms at the RFed node are not heard yet")
                return@withContext RfedProtocol.distroSync(sealed, maxOf(0, asks))
                    ?: throw IllegalStateException("the Distro Sync message was not made: ${RetichatBridge.lastError()}")
            }
            val built = if (entry.kind == OwedKind.DIRECT) {
                // A message received direct (§17.15) goes as it came: the sender's sealed message and
                // stamp, which a new one replaces only when the node's cost has risen above it.
                val sealed = entry.sealed ?: throw IllegalStateException("a message received direct is kept with its sealed bytes")
                val stamp = entry.stamp ?: throw IllegalStateException("a message received direct is kept with the sender's stamp")
                // Its sync signature is kept with it too, though no upload sends it any more.
                if (entry.syncSig == null) throw IllegalStateException("a message received direct is kept with its sync signature")
                RetichatBridge.propagationBuildDirectUpload(key, sealed, stamp, node)
            } else when (how) {
                SyncProofGate.Build.Legacy -> RetichatBridge.propagationBuildUpload(key, entry.packed, node)
                SyncProofGate.Build.Sealed -> RetichatBridge.propagationBuildSealedUpload(key, entry.sealed!!, node)
            }
            built ?: throw IllegalStateException(RetichatBridge.lastError() ?: "the upload could not be built")
        }

        /** app-links' UpEdgeMark over the JNI: Transport's up-edge count now, asked again later. */
        override fun upEdgeMark(): UpEdgeMark {
            if (!RetichatBridge.isLoaded) return UpEdgeMark { false }
            val at = RetichatBridge.interfaceUpEdges()
            return UpEdgeMark { RetichatBridge.interfaceUpEdges() != at }
        }

        override fun upload(upload: ByteArray, sink: UploadSink): UploadLeft? {
            rfedCarrier()?.let { rfed -> return uploadOnRfedLink(rfed, upload, sink) }
            val node = node() ?: return null
            val decided = AtomicBoolean(false)
            val callback = object : PropagationUploadCallback {
                override fun onProved() { decided.set(true); scope.launch { sink.proved() } }
                override fun onLost() { decided.set(true); scope.launch { sink.lost() } }
                // No teardown came with it: the link is kept (James, 2026-10-06 and 2026-10-10).
                override fun onNeverLeft() { decided.set(true); scope.launch { sink.neverLeft() } }
            }
            val started = RetichatBridge.propagationUpload(node, upload, callback)
            if (started == null) {
                // Said as a line, not a warning: nothing was sent, which is no failure (James, 2026-10-06);
                // the outbox says what becomes of it.
                Log.i(TAG, "upload did not leave: ${RetichatBridge.lastError()}")
                return null
            }
            if (!started.resource) {
                // DESIGN_PRINCIPLES §1: the node proves a packet it holds at once. At 5 s with no proof
                // the violation is logged; it decides nothing (the proof, or the packet's loss, does).
                scope.launch {
                    delay(DistroOutbox.PROOF_LIVE_MS + 1)
                    if (!decided.get()) {
                        // NEVER REMOVE EVER — see DESIGN_PRINCIPLES.md §1
                        Log.e(TAG, "§1 VIOLATION: the propagation node has not proved an upload within " +
                            "${DistroOutbox.PROOF_LIVE_MS / 1000} s; its proof, or the packet's loss, decides it")
                    }
                }
            }
            return UploadLeft(started.linkId, started.resource)
        }

        /**
         * [upload] as a request on [rfed]'s rfed.link, which must be ACTIVE
         * (RFed-spec-next RFed.md §3.3): a Distro Sync message as `/distro/sync`
         * (§5.5), anything else as LXMF's upload, `/propagation/upload` (§8).
         * The node answers once it has checked and stored it: `[true]` is the
         * proof; a refusal or no answer is a loss, and the link is kept. Over the
         * link MDU the request goes as a Resource, as RNS carries any request.
         */
        private fun uploadOnRfedLink(rfed: String, upload: ByteArray, sink: UploadSink): UploadLeft? {
            val dest = RfedLink.destHash(rfed) ?: return null
            val link = RetichatBridge.propagationLink(dest)?.takeIf { it.active } ?: run {
                // Said as a line: nothing was sent, which is no failure (as for the link to lxmf.propagation).
                Log.i(TAG, "upload did not leave: rfed.link is not up")
                return null
            }
            val app = context.applicationContext as RetichatApp
            val sync = isDistroSync(upload)
            val path = if (sync) "/distro/sync" else "/propagation/upload"
            val payload = if (sync) upload else app.rfedChannelClient.msgpackBin(upload)
            scope.launch {
                val answer = RfedLink.request(app, rfed, path, payload)
                val (ok, reason) = RfedProtocol.accepted(path, answer)
                if (ok) {
                    sink.proved()
                } else {
                    Log.w(TAG, "$path on rfed.link not proved: ${reason ?: "no answer"}")
                    sink.lost()
                }
            }
            return UploadLeft(link.id, payload.size > RFED_LINK_MDU)
        }

        /** Whether [data], the data of a request, is a Distro Sync message: a bin that starts with `rfed.distro.sync` (§5.5). */
        private fun isDistroSync(data: ByteArray): Boolean {
            val header = when (data.firstOrNull()?.toInt()?.and(0xff)) {
                0xc4 -> 2
                0xc5 -> 3
                0xc6 -> 5
                else -> return false
            }
            if (data.size < header + 16) return false
            return data.copyOfRange(header, header + 16).contentEquals("rfed.distro.sync".toByteArray())
        }
    }

    /** RNS's link MDU: a request larger than this goes as a Resource. */
    private const val RFED_LINK_MDU = 431
}
