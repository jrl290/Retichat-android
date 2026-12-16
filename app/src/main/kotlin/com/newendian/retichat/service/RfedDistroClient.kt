package com.newendian.retichat.service

import android.content.Context
import android.util.Log
import com.newendian.retichat.RetichatApp
import com.newendian.retichat.bridge.LxmfFields
import com.newendian.retichat.bridge.RetichatBridge
import com.newendian.retichat.data.repository.DeliveryPolicy
import com.newendian.retichat.service.DistroCodec.toHex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.newendian.retichat.names.NameField
import com.newendian.retichat.names.Signature
import org.json.JSONArray
import org.json.JSONObject

/**
 * The device's conversation with RFed about its distro (RFed SPEC §17),
 * mirroring Retichat-js app.js `_registerDistro`, `_publishDistroAnnounce`,
 * `_unregisterDistro`, `_pullDistroMessages` and `_handleDistroBlob`.
 *
 * Android talks to the split-aspect destinations the node still serves
 * (`rfed.distro.register` carries /rfed/distro/register, /rfed/distro/announce
 * and /rfed/pull; `rfed.distro.unregister` carries /rfed/distro/unregister),
 * over the same AppLink machinery the channel and notify clients use.
 *
 * No retry loops (DESIGN_PRINCIPLES §3): a failed registration is re-tried
 * once when the destination's AppLink next becomes ACTIVE, the same shape as
 * RfedNotifyRegistrar.
 */
object RfedDistroClient {
    private const val TAG = "Distro"
    private const val PULL_ROUNDS_MAX = 8
    /** destHash is null only for a set RFed node identity hash that is not 32 hex characters (an unset one is the default). */
    private const val NO_NODE = "the RFed node identity hash set here is not 32 hex characters"
    // Its launches pull and handle distro blobs (register's pull): what escapes
    // one is logged, never the process's end (RemoteInput.kt).
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + logEscapedExceptions(TAG))

    data class Status(
        val registered: Boolean = false,
        val announced: Boolean = false,
        val lastError: String? = null,
        val lastPullCount: Int = 0,
    )

    /** A distro private key another device sent us (LXMF field 0x0D). */
    data class TransferOffer(val fromHashHex: String, val privateKeyHex: String)

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status
    private val _pendingTransfer = MutableStateFlow<TransferOffer?>(null)
    /** Shown by the UI as an "import this distro identity?" prompt. */
    val pendingTransfer: StateFlow<TransferOffer?> = _pendingTransfer

    /**
     * One group arrival at a time (GROUPS-DISTRO-DESIGN.md §6.1, §6.5): a
     * group sync, a group message and the replay of what was held for a group
     * are judged in turn, so a replay never interleaves with a live copy.
     */
    private val groupLock = Mutex()

    /** The nodes a registration is on its way to (home, the backup): one at a time at each. */
    private val registerInFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile private var registeredForHandle: Long = 0L

    /** The stack went down: the next start registers again (the node may differ). */
    fun onStackStopped() {
        registeredForHandle = 0L
        _status.value = Status()
    }

    /**
     * After a generate or an import: enrol this device under the loaded
     * Distro at the node in use (home, or the backup while it is activated),
     * once per Distro and stack run, when the node's hello did not list it
     * (§5.1); the backup follows in step (§7.1). At a start the hello decides
     * ([atHello]), so nothing goes before the node's hello is in. No-op
     * without a Distro.
     */
    fun registerIfNeeded(context: Context) {
        val distro = DistroManager.identityHandle
        if (distro == 0L) return
        if (registeredForHandle == distro) return
        val node = rfedNode(context) ?: return
        if (RfedLink.hello(node) == null) {
            Log.i(TAG, "registration waits for the home node's hello")
            return
        }
        scope.launch { register(context, atHello = false) }
    }

    /**
     * What the hello of home or of the backup says of the Distro (§3.2, list
     * 2), brought in step: registered there, or registered now; its announce
     * handed in when the node holds none, or a day or more after the last
     * (§5.2); a registration under a Distro this device no longer holds
     * removed. The backup holds the Distro as home does (§7.1). The pull is
     * RfedHello's, after this. True when every request was accepted.
     */
    suspend fun atHello(context: Context, node: String, listed: Map<String, Boolean>, unregister: List<String>): Boolean {
        val at = RfedLink.normal(node)
        if (!RfedBackup.holdsLists(context, at)) return true
        var ok = true
        for (distroHex in unregister) {
            val gone = unregisterAddress(context, distroHex, at)
            ok = gone && ok
            Log.i(TAG, "${at.take(8)} listed a registration under ${distroHex.take(8)}, not held here: ${if (gone) "removed" else "not removed"}")
        }
        val distro = DistroManager.identityHandle
        val mine = DistroManager.deliveryHashHex?.lowercase()
        if (distro == 0L || mine == null) return ok
        val holdsAnnounce = listed[mine] ?: return register(context, atHello = true, node = at) && ok
        // The Distro's status on screen is the node in use's.
        val inUse = at == RfedBackup.nodeInUse(context)
        if (inUse) {
            registeredForHandle = distro
            _status.value = _status.value.copy(registered = true, lastError = null)
        }
        val dayGone = System.currentTimeMillis() - UserPreferences.getDistroAnnouncedAt(context, at) >= 24 * 3600 * 1000L
        if (!holdsAnnounce || dayGone) {
            ok = announceWithoutWaiting(context, at, distro) && ok
        } else if (inUse) {
            _status.value = _status.value.copy(announced = true)
        }
        return ok
    }

    /**
     * Register this device under the loaded Distro, then hand the node the
     * Distro's announce; after an import or a new Distro, then pull. At a
     * hello the pull is RfedHello's.
     *
     * RFed-spec-next RFed.md §5.1: `/distro/register` [the Distro's public key,
     * its signature over this device's public key]; the link's identity is the
     * device. The announce (§5.2) is what makes the address resolvable and
     * marks it a Distro: the node only ever learns the Distro's public key.
     * At [node], home or the backup (§7.1); by default the node in use.
     */
    suspend fun register(context: Context, atHello: Boolean = false, node: String? = null): Boolean = withContext(Dispatchers.IO) {
        val distro = DistroManager.identityHandle
        val device = StackRuntime.identityHandle
        if (distro == 0L || device == 0L) return@withContext false
        val at = node?.let { RfedLink.normal(it) } ?: rfedNode(context) ?: return@withContext fail(NO_NODE)
        val inUse = at == RfedBackup.nodeInUse(context)
        if (!registerInFlight.add(at)) return@withContext inUse && registeredForHandle == distro
        try {
            val app = context.applicationContext as? RetichatApp ?: return@withContext fail(NO_NODE)
            val devicePublicKey = RetichatBridge.identityPublicKey(device)
                ?: return@withContext fail("register payload: no device key")
            val payload = RfedProtocol.distroRegister(distro, devicePublicKey)
                ?: return@withContext fail("register payload: ${RetichatBridge.lastError()}")
            val resp = RfedLink.request(app, at, "/distro/register", payload)
            val (ok, reason) = RfedProtocol.accepted("/distro/register", resp)
            if (!ok) {
                // A refusal, or no answer, waits for the next hello: sending
                // again at once would be a retry loop.
                if (!inUse) {
                    Log.w(TAG, "registration at ${at.take(8)}: ${reason ?: "no answer"}")
                    return@withContext false
                }
                return@withContext fail("registration: ${reason ?: "no answer"}")
            }
            if (inUse) {
                registeredForHandle = distro
                _status.value = _status.value.copy(registered = true, lastError = null)
            }
            Log.i(TAG, "registered device with RFed at ${at.take(8)} (distro=${DistroManager.deliveryHashHex})")
            val announced = announceWithoutWaiting(context, at, distro)
            if (!atHello) {
                // Whatever waits for a Distro just adopted: the announce's answer
                // is the readiness event (DESIGN_PRINCIPLES.md §5, §7).
                pull(context)
                // The backup registers it too (§7.1; plan §7, "In step").
                (context.applicationContext as? RetichatApp)?.let { RfedBackup.registrationsChanged(it, "the Distro registered") }
            }
            announced
        } finally {
            registerInFlight.remove(at)
        }
    }

    /**
     * The Announce Display Name changed: hand RFed a new pre-signed distro
     * announce carrying it (DISPLAY_NAMES.md §2.2). Nothing to do without a
     * registered distro; registration publishes the current name itself.
     */
    fun republishAnnounce(context: Context) {
        val distro = DistroManager.identityHandle
        if (distro == 0L || registeredForHandle != distro) return
        scope.launch {
            val node = rfedNode(context) ?: return@launch
            publishAnnounce(context, node, distro)
            // Its app_data changed: the backup is handed it too (§5.2, §7.1).
            (context.applicationContext as? RetichatApp)?.let { RfedBackup.distroAnnounceChanged(it) }
        }
    }

    /** §5.2: a new announce of the Distro Address handed to [node]. True when accepted. */
    private suspend fun publishAnnounce(context: Context, node: String, distro: Long): Boolean {
        // §5.2: a new announce of the Distro Address, made here; its app_data
        // is today's [announce_name | nil, nil, [0xD0]]: the distro is
        // anonymous unless the user filled in the public Announce Display Name.
        val announceName = UserPreferences.getAnnounceDisplayName(context)
        val appData = RfedProtocol.distroAppData(announceName)
        val payload = appData?.let { RfedProtocol.distroAnnounce(distro, it, null) } ?: run {
            Log.w(TAG, "announce payload: ${RetichatBridge.lastError()}")
            return false
        }
        if (DistroManager.identityHandle != distro) {
            Log.i(TAG, "announce dropped: the Distro changed while its network stamp was made")
            return false
        }
        val app = context.applicationContext as? RetichatApp ?: return false
        val resp = RfedLink.request(app, node, "/distro/announce", payload)
        val (ok, reason) = RfedProtocol.accepted("/distro/announce", resp)
        // The Distro's status on screen is the node in use's.
        val inUse = RfedLink.normal(node) == RfedBackup.nodeInUse(context)
        if (ok) {
            if (inUse) _status.value = _status.value.copy(announced = true)
            UserPreferences.setDistroAnnouncedAt(context, RfedLink.normal(node), System.currentTimeMillis())
            Log.i(TAG, "RFed accepted the Distro's announce at ${node.take(8)}")
        } else {
            // No answer (offline, the link not up inside its 5 s) is said as no
            // answer, a refusal with what came back. Until 2026-10-10 both read
            // "RFed refused the pre-signed announce (resp=null bytes)".
            val said = "Distro announce at ${node.take(8)}: ${reason ?: "no answer"}"
            if (inUse) _status.value = _status.value.copy(announced = false, lastError = said)
            Log.w(TAG, said)
        }
        return ok
    }

    /**
     * [publishAnnounce] for a caller with more to do, such as the pulls after a hello. The
     * Distro's first announce waits seconds for its network stamp, so then it goes by itself,
     * to the backup node too, and this is false: not handed in yet.
     */
    private suspend fun announceWithoutWaiting(context: Context, node: String, distro: Long): Boolean {
        if (!RfedProtocol.distroAnnounceWaits(distro)) return publishAnnounce(context, node, distro)
        if (RfedLink.normal(node) == RfedBackup.nodeInUse(context)) republishAnnounce(context)
        return false
    }

    /** Tell RFed this device no longer holds the distro (before forgetting it): `/distro/unregister` [Distro Address] (§5.1). */
    suspend fun unregister(context: Context): Boolean = withContext(Dispatchers.IO) {
        val distro = DistroManager.identityHandle
        val device = StackRuntime.identityHandle
        if (distro == 0L || device == 0L) return@withContext false
        val address = DistroManager.deliveryHashHex ?: return@withContext false
        val ok = unregisterAddress(context, address)
        registeredForHandle = 0L
        _status.value = Status()
        // The backup removes it once the Distro is forgotten here (DistroManager.forget).
        ok
    }

    /** `/distro/unregister` [Distro Address] at [node], by default the node in use (§5.1). */
    private suspend fun unregisterAddress(context: Context, distroHex: String, node: String? = null): Boolean {
        val at = node ?: rfedNode(context) ?: return false
        val app = context.applicationContext as? RetichatApp ?: return false
        val payload = RfedProtocol.request(mapOf("path" to "/distro/unregister", "distro" to distroHex.lowercase())) ?: return false
        val resp = RfedLink.request(app, at, "/distro/unregister", payload)
        return RfedProtocol.accepted("/distro/unregister", resp).first
    }

    /**
     * Drain fan-out copies RFed held for this device while it was unreachable,
     * up to [PULL_ROUNDS_MAX] pages. A pull whose last round still reported
     * more pending says so as a WARNING ([DistroPullRounds]); the rest waits
     * for the next pull, which is the next event (a wake, the stream's open,
     * the app coming to the foreground), never a timer. Returns the blobs it
     * handled; [pullOutcome] says how it ended. At [node] (a hello's run, the
     * backup on the way back home, a node given up, §7.3), by default the
     * node in use.
     */
    suspend fun pull(context: Context, node: String? = null): Int = pullOutcome(context, node).blobs

    /**
     * How one pull ended: the blobs it handled, why it stopped short of RFed's
     * last answer (null when every round it ran was answered: said in the log
     * already), and whether RFed still had more when the round cap stopped it.
     */
    class PullOutcome(val blobs: Int, val unfinished: String?, val morePending: Boolean = false)

    /**
     * One pull at a time, in the order they are asked for (DESIGN_PRINCIPLES
     * §5). RFed drains each page as it serves it, so two pulls at once split the
     * queue between them: a hello's pull (RfedHello) could come back
     * empty and let the persisted channels be re-subscribed while a wake's pull
     * still held a sibling's leave, the gap this closes. Each pull is bounded by
     * its rounds' own 5 s budgets, so the next one always gets its turn.
     */
    private val pullLock = Mutex()

    /** [pull], with how it ended. Never throws for a round that got no answer. */
    suspend fun pullOutcome(context: Context, at: String? = null): PullOutcome = withContext(Dispatchers.IO) {
        // A Settings restart stops the stack under a round still waiting: its
        // round then gets no answer, which is that restart's doing, not a
        // failure (the truth rule; Retichat-js says the same of reconnect()).
        // Read when the pull is asked for, before it waits its turn: a stop
        // while it waited on pullLock is a stop under this pull too.
        val stops = StackRuntime.stops
        if (DistroManager.identityHandle == 0L) return@withContext PullOutcome(0, "no distro held")
        val node = at?.let { RfedLink.normal(it) } ?: rfedNode(context) ?: run {
            Log.w(TAG, "pull: $NO_NODE")
            return@withContext PullOutcome(0, NO_NODE)
        }
        val app = context.applicationContext as? RetichatApp ?: return@withContext PullOutcome(0, NO_NODE)
        pullLock.withLock {
            var drained = 0
            var unfinished: String? = null
            var lastMore = false
            val total = RfedLink.holding(node) { DistroPullRounds.drain(PULL_ROUNDS_MAX, warn = { Log.w(TAG, it) }) {
                // A round that cannot go is never sent, and never said as RFed's
                // silence: with no router, appLinkSend returns null at once.
                DistroPullRounds.unsent(
                    stoppedSince = StackRuntime.stops != stops,
                    stackUp = ConnectionStateManager.isRegistered,
                )?.let {
                    unfinished = it
                    return@drain null
                }
                // §5.4: `/distro/pull`, answered [true, [message, ...], more]:
                // every Distro's at once, each message from its Distro Address.
                val request = RfedProtocol.request(mapOf("path" to "/distro/pull")) ?: return@drain null
                val resp = RfedLink.request(app, node, "/distro/pull", request)
                if (resp == null) {
                    unfinished = DistroPullRounds.noAnswer(stoppedSince = StackRuntime.stops != stops)
                    return@drain null
                }
                val (messages, more) = RfedProtocol.page("/distro/pull", resp) ?: run {
                    unfinished = "rfed refused the pull: ${RfedProtocol.accepted("/distro/pull", resp).second ?: "unreadable"}"
                    return@drain null
                }
                val pairs = messages.map { it.copyOfRange(0, minOf(16, it.size)) to it }
                // RFed drained this page as it served it: a blob that throws is
                // dropped, and the rest of the page is still handled (PullPage).
                PullPage.handleEach(pairs, { _, blob -> handleBlob(context, blob) }) { id, e ->
                    Log.w(TAG, "pull: blob $id unreadable, dropped", e)
                }
                drained += pairs.size
                lastMore = more
                _status.value = _status.value.copy(lastPullCount = drained)
                DistroPullRounds.Page(pairs.size, more)
            } }
            // "drained" only when RFed's last page said nothing more was queued:
            // until 2026-10-10 a pull its round cap stopped said "drained" too.
            when {
                unfinished != null -> Log.w(TAG, "pull stopped after $total blob(s): $unfinished")
                lastMore -> Log.w(TAG, "pull stopped at its round cap after $total blob(s); RFed has more")
                else -> {
                    Log.i(TAG, "pull drained $total blob(s)")
                    // Drained: what this device took at its offline address and RFed did
                    // not bring goes now (RFed SPEC §17.15, after the pull).
                    DistroOutboxRuntime.pulled()
                }
            }
            PullOutcome(total, unfinished, morePending = unfinished == null && lastMore)
        }
    }

    /**
     * One fanned-out copy, without the rfed.delivery prefix: `dest(16) |
     * encrypted`. Decrypt with the distro key, dedupe on source+timestamp,
     * then hand it to the repository as an inbound DM, or, when it is a
     * sibling's §17.11 sent-copy, as an outgoing message in the recipient's chat.
     * True when this device now holds it (taken, or already seen); false when
     * it was refused or dropped. That is rfed.link's `/lxmf/delivery` answer,
     * the delivery proof (RFed-spec Link.md).
     */
    suspend fun handleBlob(context: Context, blob: ByteArray): Boolean {
        val distro = DistroManager.identityHandle
        if (distro == 0L) return false
        val o = JSONObject(unwrap(distro, blob) ?: return false)
        // RFed brought it: a copy of it this device took at its offline address
        // is owed to RFed no more (RFed SPEC §17.15).
        o.optString("hash", "").takeIf { it.length == 64 }?.let(DistroOutboxRuntime::brought)
        return handleUnwrapped(context, blob, o)
    }

    /**
     * A copy that came to this device's offline address (RFed SPEC §17.15), its
     * stamp already checked against the RFed node's cost: opened and kept as a
     * blob from RFed is ([handleBlob]), then owed to RFed as it came, so the
     * distro's other devices get it, unless this device already held it. True
     * when the device holds it afterwards, newly or already: the packet's
     * proof, or the request's `held`.
     */
    suspend fun takeDirect(context: Context, sealed: ByteArray, stamp: ByteArray): Boolean {
        val (state, distro) = DistroManager.signing() ?: return false
        val o = JSONObject(unwrap(distro, sealed) ?: return false)
        val msgHash = o.optString("hash", "")
        val heldBefore = o.has("source_hash") && o.has("timestamp") &&
            UserPreferences.hasDistroSeen(context, DistroCodec.seenKey(o.getString("source_hash"), o.getDouble("timestamp")))
        val held = handleUnwrapped(context, sealed, o)
        when {
            !held -> Log.i(TAG, "a message received direct was not kept (§17.15)")
            heldBefore -> Log.i(TAG, "a message received direct was held already (§17.15): nothing more is owed for it")
            msgHash.length != 64 -> Log.w(TAG, "a message received direct has no LXMF hash: kept, and not copied to the distro's other devices (§17.15)")
            else -> DistroOutboxRuntime.oweDirect(context, state, distro, msgHash, sealed, stamp)
        }
        return held
    }

    /** [blob] opened with the distro key [distro]: the unwrap's JSON, or null (said) when it is refused, rejected or another distro's. */
    private fun unwrap(distro: Long, blob: ByteArray): String? =
        when (val unwrapped = DistroUnwrapOutcome.of(RetichatBridge.distroUnwrap(distro, blob)) { RetichatBridge.lastError() }) {
            // RFed SPEC §17.14 "Repeated keys": refused whole, as Python LXMF refuses it.
            // LXMF-rust logged its one line; nothing is stored, marked as seen or applied.
            DistroUnwrapOutcome.Refused -> null
            is DistroUnwrapOutcome.Rejected -> {
                Log.w(TAG, "blob rejected: ${unwrapped.error}")
                null
            }
            DistroUnwrapOutcome.OtherDistro -> {
                Log.i(TAG, "blob for a different distro — ignored")
                null
            }
            is DistroUnwrapOutcome.Message -> unwrapped.json
        }

    /** [handleBlob] once [blob] is opened as [o]. */
    private suspend fun handleUnwrapped(context: Context, blob: ByteArray, o: JSONObject): Boolean {
        val srcHex = o.getString("source_hash")
        val timestamp = o.getDouble("timestamp")
        val content = o.optString("content", "")
        val title = o.optString("title", "")
        val transferKey = o.optString("distro_transfer_key", "").takeIf { it.isNotEmpty() && !o.isNull("distro_transfer_key") }
        val isNotification = o.optBoolean("is_delivery_notification", false)
        // RFed SPEC §17.11 sent-copy marker (lxmf_rust::distro::DistroMessage
        // sent_to / sent_by). org.json's optString turns null into "null", so
        // read null explicitly; an empty sent_by is still a marker.
        val sentTo = if (o.isNull("sent_to")) null else o.optString("sent_to")
        val sentBy = if (o.isNull("sent_by")) null else o.optString("sent_by")
        // DISPLAY_NAMES.md §5.2: the sender's 0xD1 and how far its signature
        // checked out; the repository decides whether to accept the name.
        val nameField = NameField.fromState(
            o.optInt("display_name_state", 0),
            if (o.isNull("display_name")) null else o.optString("display_name"),
        )
        val unverifiedReason = Signature.reason(
            o.optBoolean("signature_validated", false),
            if (o.isNull("unverified_reason")) null else o.optInt("unverified_reason", Signature.INVALID),
        )
        // The message's LXMF fields map (attachments and all), base64 msgpack
        // or null. opt, not optString: optString turns JSON null into "null".
        // Unreadable fields cost the attachments, never the message.
        val fieldsValue = o.opt("fields")
        val fieldsRaw = DistroCodec.fieldsBytes(fieldsValue)
        if (fieldsRaw == null && fieldsValue != null && fieldsValue != JSONObject.NULL) {
            Log.w(TAG, "unreadable fields from ${srcHex.take(8)} — delivering without attachments")
        }

        // RFed SPEC §17.12: a channel membership message from another device of this
        // distro. Read before the generic fan-out dedupe and before the delivery-
        // notification test below, which C also passes: it carries an empty 0x0C and
        // no content so that clients older than §17.12 drop it. It is judged on its
        // own repeat key: every C has source D and empty content, so the generic
        // key (source and timestamp) would drop the second of two siblings' Cs made
        // in the same instant, and the devices would end in different states.
        val channelSync = DistroChannelSync.read(fieldsRaw)
        if (channelSync != null) {
            handleChannelSync(context, srcHex, timestamp, channelSync, o.optBoolean("signature_validated", false))
            return true
        }

        // GROUPS-DISTRO-DESIGN.md §6.1: a group sync (0xFB rfed.distro.group,
        // §17.14), then a group message (a GROUP_ID entry, of any form), each on
        // its own repeat key, the LXMF hash (§6.2), before the source-and-
        // timestamp key below: two messages of one source in one second would
        // otherwise drop the second, and a held message's replay would be taken
        // for its own repeat. The key is recorded only for what is kept.
        val groupKeys = DistroGroupKeys.read { k -> if (o.has(k)) jsonValue(o.opt(k)) else null }
        when (val route = DistroGroupSync.route(groupKeys.groupSync, groupKeys.hasGroupId, groupKeys.groupId)) {
            is DistroGroupSync.Route.Sync -> {
                handleGroupSync(context, blob, groupKeys, route.read, srcHex, o.optBoolean("signature_validated", false))
                return true
            }
            is DistroGroupSync.Route.Message -> {
                handleGroupMessage(context, blob, groupKeys, route.groupId, srcHex, content, timestamp, fieldsRaw, nameField, unverifiedReason)
                return true
            }
            DistroGroupSync.Route.BadGroupId -> {
                Log.w(TAG, "group message from ${srcHex.take(8)} with an unusable group id DROPPED (§6.1)")
                return false
            }
            DistroGroupSync.Route.Other -> Unit
        }

        val key = DistroCodec.seenKey(srcHex, timestamp)
        if (!UserPreferences.markDistroSeen(context, key)) {
            Log.i(TAG, "duplicate fan-out copy from ${srcHex.take(8)} — skipped")
            return true
        }
        if (transferKey != null) {
            offerTransfer(srcHex, transferKey)
            return true
        }
        if (isNotification) return true
        val app = context.applicationContext as? RetichatApp ?: return false
        // A message a sibling device sent as the distro (RFed SPEC §17.11
        // receiver rules; the iOS counterpart is RfedDistroClient.swift).
        // Checked after the seen-mark so our own echo is still recorded.
        when (val copy = DistroCodec.classifySentCopy(
            sourceHex = srcHex,
            ownDistroHex = DistroManager.deliveryHashHex,
            ownDeviceHex = StackRuntime.selfDestHash.toHex(),
            sentTo = sentTo,
            sentBy = sentBy,
        )) {
            DistroCodec.SentCopy.NotACopy -> Unit
            DistroCodec.SentCopy.OwnEcho -> return true
            DistroCodec.SentCopy.Foreign -> {
                Log.w(TAG, "sent-copy marker from ${srcHex.take(8)}, not our distro — ignored")
                return false
            }
            is DistroCodec.SentCopy.Malformed -> {
                Log.w(TAG, "sent-copy with unusable recipient '${copy.sentTo}' — dropped")
                return false
            }
            is DistroCodec.SentCopy.Store -> {
                // A known sibling is learned from a copy D signed (§9.1).
                if (o.optBoolean("signature_validated", false)) {
                    DistroManager.deliveryHashHex?.let { d ->
                        app.repository.learnSibling(d, DistroGroupSync.siblingOf(sentBy, StackRuntime.selfDestHash.toHex()), "a sent copy (§17.11)")
                    }
                }
                // Its fields: M's hash (key 12) and, for a reaction, M's 0x40 (REACTIONS-DESIGN.md §5.2).
                app.repository.onDistroSentCopy(copy.recipientHex, title, content, timestamp, fieldsRaw)
                return true
            }
        }
        // A Distro control message no branch above took (a channel join or leave
        // without its 0xFC, a transfer without its key, a kind a later build adds)
        // is no message: dropped with a line, as the web drops it. Until 2026-10-24
        // it went on as a DM from its sender.
        DeliveryPolicy.distroControlType(LxmfFields.decode(fieldsRaw))?.let { type ->
            Log.i(TAG, "Distro control message $type from ${srcHex.take(8)} is no kind this build acts on — dropped, not a message")
            return false
        }
        val srcHash = DistroCodec.hexToBytes(srcHex) ?: return false
        // The unwrap's hash: M's LXMF hash, kept beside the derived id (REACTIONS-DESIGN.md §5.1).
        app.repository.onDistroMessageReceived(srcHash, title, content, timestamp, fieldsRaw, nameField, unverifiedReason, groupKeys.hash)
        return true
    }

    /**
     * §17.12 "Receiving": rules 1 and 2 first (the unwrapped source is D, and its
     * LXMF signature is D's: the source hash is plaintext inside the encrypted
     * body and D's key is announced, so anyone can claim source D), then the
     * rest in [RfedChannelClient.handleDistroChannelSync]. A repeat (the live
     * fan-out and a pull, or two uploads of one C) is applied once. A dropped C
     * is not recorded as seen, so a later copy is judged again.
     */
    private suspend fun handleChannelSync(
        context: Context,
        srcHex: String,
        timestamp: Double,
        marker: DistroChannelSync.Marker,
        signatureValidated: Boolean,
    ) {
        val app = context.applicationContext as? RetichatApp ?: return
        val key = DistroChannelSync.repeatKey(srcHex, timestamp, marker)
        if (!UserPreferences.markDistroSeen(context, key)) {
            Log.i(TAG, "duplicate membership message from ${srcHex.take(8)} — skipped")
            return
        }
        val ownDistro = DistroManager.deliveryHashHex
        val fromDistro = ownDistro != null && srcHex == ownDistro
        val held = app.rfedChannelClient.handleDistroChannelSync(marker, fromDistro, fromDistro && signatureValidated)
        if (!held) UserPreferences.forgetDistroSeen(context, key)
        // A known sibling is learned from a membership message D signed and this device kept (§9.1).
        if (held && signatureValidated && ownDistro != null && srcHex == ownDistro) {
            app.repository.learnSibling(ownDistro, DistroGroupSync.siblingOf(marker.byHex, StackRuntime.selfDestHash.toHex()), "a membership message (§17.12)")
        }
    }

    /**
     * §17.14 "Receiving", rule 0 here (a G whose `gsync:` key is recorded is
     * skipped), rules 1-5 and the apply table in the repository. Its key is
     * recorded only when G is applied, an own echo, or nothing to do; a G held
     * (a `post` for a group not joined here) or dropped is not, so a later copy,
     * or its replay, is judged again.
     */
    private suspend fun handleGroupSync(
        context: Context,
        blob: ByteArray,
        groupKeys: DistroGroupKeys,
        read: GroupSyncRead,
        srcHex: String,
        signatureValidated: Boolean,
    ) {
        val app = context.applicationContext as? RetichatApp ?: return
        val hash = groupKeys.hash ?: run {
            Log.w(TAG, "group sync from ${srcHex.take(8)} DROPPED: the unwrap gave no message hash (§17.14)")
            return
        }
        val key = DistroGroupSync.seenKey(hash)
        groupLock.withLock {
            val outcome = DistroGroupSync.throughRule0(key, seenRecord(context)) {
                app.repository.onDistroGroupSync(blob, hash, srcHex, signatureValidated, read) { groupId ->
                    replayHeldArrivals(context, groupId)
                }
            }
            if (outcome == null) Log.i(TAG, "group sync ${hash.take(12)} seen already — skipped (§17.14 rule 0)")
        }
    }

    /**
     * A group message through the distro (§6.1 step 2): skipped when its `grp:`
     * key is recorded; otherwise judged as on the direct path, and its key
     * recorded only when it is kept (never held or dropped, §6.2).
     */
    private suspend fun handleGroupMessage(
        context: Context,
        blob: ByteArray,
        groupKeys: DistroGroupKeys,
        groupId: String,
        srcHex: String,
        content: String,
        timestamp: Double,
        fieldsRaw: ByteArray?,
        nameField: NameField,
        unverifiedReason: Int,
    ) {
        val app = context.applicationContext as? RetichatApp ?: return
        val hash = groupKeys.hash ?: run {
            Log.w(TAG, "group message for ${groupId.take(8)} from ${srcHex.take(8)} DROPPED: the unwrap gave no message hash (§6.2)")
            return
        }
        val key = DistroGroupSync.messageSeenKey(hash)
        groupLock.withLock {
            val outcome = DistroGroupSync.throughRule0(key, seenRecord(context)) {
                app.repository.onDistroGroupMessage(
                    blob, groupKeys, groupId, srcHex, content, timestamp, fieldsRaw, nameField, unverifiedReason,
                )
            }
            if (outcome == null) Log.i(TAG, "group message ${hash.take(12)} seen already — skipped (§6.2)")
        }
    }

    /** Rule 0's record on this device: the distro-seen list in UserPreferences. */
    private fun seenRecord(context: Context): DistroGroupSync.SeenRecord = object : DistroGroupSync.SeenRecord {
        override fun has(key: String): Boolean = UserPreferences.hasDistroSeen(context, key)
        override fun mark(key: String) {
            UserPreferences.markDistroSeen(context, key)
        }
    }

    /**
     * Group [groupId] is joined here now: what was held for it (§6.5) is fed to
     * the distro path again, in arrival order, each judged as a new arrival.
     * Launched, never awaited: the caller may hold [groupLock]. Ordering, not a
     * retry: each blob is fed once, and held again only by the same rules.
     */
    fun replayHeldArrivals(context: Context, groupId: String) {
        val app = context.applicationContext as? RetichatApp ?: return
        scope.launch {
            val blobs = app.repository.takeHeldArrivals(groupId)
            for (blob in blobs) handleBlob(context, blob)
        }
    }

    /** An unwrap JSON value as plain Kotlin: null, String, Boolean, Number, List, Map (for [DistroGroupKeys.read]). */
    private fun jsonValue(v: Any?): Any? = when (v) {
        null, JSONObject.NULL -> null
        is JSONObject -> v.keys().asSequence().associateWith { jsonValue(v.opt(it)) }
        is JSONArray -> (0 until v.length()).map { jsonValue(v.opt(it)) }
        else -> v
    }

    /** Another device offered us a distro key (field 0x0D or a distro blob). */
    fun offerTransfer(fromHashHex: String, privateKeyHex: String) {
        if (DistroCodec.parsePrivateKey(privateKeyHex) == null) {
            Log.w(TAG, "transfer from ${fromHashHex.take(8)} carried an invalid key — ignored")
            return
        }
        Log.i(TAG, "distro identity offered by ${fromHashHex.take(8)}")
        _pendingTransfer.value = TransferOffer(fromHashHex, privateKeyHex)
    }

    /** Accept (import + register) or decline the pending transfer. */
    fun resolveTransfer(context: Context, accept: Boolean) {
        val offer = _pendingTransfer.value ?: return
        _pendingTransfer.value = null
        if (!accept) return
        if (DistroManager.importText(context, offer.privateKeyHex)) {
            registeredForHandle = 0L
            registerIfNeeded(context)
        }
    }

    /**
     * Send our distro key to another of our devices, as the web client's
     * `_sendDistroViaLxmf` does: an LXMF message signed by the DEVICE
     * identity with the key in field 0x0D. Direct first, propagation copy if
     * the direct send is not accepted.
     */
    suspend fun sendIdentityTo(context: Context, deviceHashHex: String): Boolean = withContext(Dispatchers.IO) {
        val keyHex = DistroManager.exportHex() ?: return@withContext false
        val dest = DistroCodec.hexToBytes(deviceHashHex.trim().lowercase()) ?: return@withContext false
        if (dest.size != 16) return@withContext false
        val router = StackRuntime.routerHandle
        val device = StackRuntime.identityHandle
        val selfHash = StackRuntime.selfDestHash
        if (router == 0L || device == 0L || selfHash.isEmpty()) return@withContext false
        RetichatBridge.appLinkOpen(router, dest, "lxmf", "delivery")
        for (method in listOf(RetichatBridge.DeliveryMethod.DIRECT, RetichatBridge.DeliveryMethod.PROPAGATED)) {
            val h = RetichatBridge.messageCreate(
                destHash = dest, srcHash = selfHash,
                content = "Distro identity transfer", title = "Distro Identity",
                method = method, identityHandle = device,
            )
            if (h == 0L) { Log.w(TAG, "transfer: messageCreate failed: ${RetichatBridge.lastError()}"); continue }
            RetichatBridge.messageAddFieldString(h, LxmfFields.FIELD_CUSTOM_TYPE, LxmfFields.DISTRO_TRANSFER_TYPE)
            RetichatBridge.messageAddFieldString(h, LxmfFields.FIELD_CUSTOM_DATA, keyHex)
            val sent = RetichatBridge.messageSendViaAppLinks(h)
            if (sent) {
                Log.i(TAG, "distro identity sent to ${deviceHashHex.take(8)} ($method)")
                return@withContext true
            }
            RetichatBridge.messageDestroy(h)
        }
        false
    }

    /** The node in use's identity hash (home, or the backup while it is activated, §7.3), lowercased, or null when there is none. */
    private fun rfedNode(context: Context): String? =
        RfedBackup.nodeInUse(context).takeIf { RfedLink.destHash(it) != null }

    private fun fail(reason: String): Boolean {
        Log.w(TAG, "registration: $reason")
        _status.value = _status.value.copy(registered = false, lastError = reason)
        return false
    }
}

/**
 * The rounds of one distro pull (`/rfed/pull`, RFed SPEC §17): each [round]
 * handles one page and says how many blobs it carried and whether RFed reported
 * more pending, or null when the round failed (it says why). At most
 * [drain]'s `maxRounds` pages per pull. With the distro sync proof (SPEC
 * §17.13) RFed lets up to 63 un-woken sync entries queue ahead of a woken
 * message (DISTRO-SYNC-PROOF-DESIGN.md §6.3, §7), so a pull that stops at its
 * round cap with more still pending is incomplete, and is said as a WARNING;
 * the rest waits for the next pull, an event, never a timer.
 */
internal object DistroPullRounds {
    class Page(val blobs: Int, val more: Boolean)

    /**
     * A round with no answer, said as it happened: the stack stopped under it (a
     * Settings restart, StackRuntime.restart, closes its link), or RFed did not
     * answer. Until 2026-10-10 both read "pull: request failed".
     */
    fun noAnswer(stoppedSince: Boolean): String =
        if (stoppedSince) "cancelled: the stack was stopped (StackRuntime.restart) while the round waited for RFed"
        else "no answer from RFed (no link inside 5 s, or the request went unanswered)"

    /**
     * Why a round is not sent, or null when it can go. A stop since the pull
     * was asked for (it may have waited its turn behind another pull) cancels
     * it: the restarted stack's start pulls on its own. With no stack running
     * (ConnectionStateManager has no router) appLinkSend returns null at once:
     * until 2026-10-10 that read "no answer from RFed", with nothing sent.
     */
    fun unsent(stoppedSince: Boolean, stackUp: Boolean): String? = when {
        stoppedSince -> "cancelled: the stack was stopped (StackRuntime.restart) before the round was sent"
        !stackUp -> "the stack is not running: no request was sent"
        else -> null
    }

    suspend fun drain(maxRounds: Int, warn: (String) -> Unit, round: suspend () -> Page?): Int {
        var total = 0
        for (n in 1..maxRounds) {
            val page = round() ?: return total
            total += page.blobs
            if (!page.more) return total
        }
        warn("distro pull: more pending after $maxRounds rounds ($total blobs); the rest waits for the next pull")
        return total
    }
}
