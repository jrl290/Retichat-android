package com.newendian.retichat.service

import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.newendian.retichat.RetichatApp
import com.newendian.retichat.bridge.AppLinkInboundRequestCallback
import com.newendian.retichat.bridge.RetichatBridge
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * `rfed.link`: one held link to each RFed node this device uses, carrying
 * every RFed operation both ways (RFed-spec-next `RFed.md` §3). Once the link
 * is up it identifies as this device and says `/hello` (§3.1, §3.2), and
 * app-links reports it ACTIVE only once the node accepts that hello: every
 * request after it is this device's at the node. The device's requests go as
 * requests on their path (`/channel/subscribe`, `/channel/publish`,
 * `/distro/pull`, ...). The node's pushes come back on the same link as
 * requests to `/channel/delivery` (a post) and `/lxmf/delivery` (an LXMF
 * message for this device or for its Distro); the taker's yes is the proof of
 * delivery, and app-links answers it in the standard's form (§3.4). The
 * router's LXMF propagation goes on the link too ([RfedPropagationCarrier]),
 * so this device holds no second link to the node's `lxmf.propagation` (§8).
 *
 * The hello's answer lists what the node holds for the device (§3.2); what
 * follows it is [RfedHello]'s. The hello a node's links say is
 * [RfedBackup.helloAt]'s: active where this device is served, silent at its
 * backup node until the backup is activated (§7.1).
 *
 * This app uses only nodes that announce version 3 (§11.1). A node chosen in
 * Settings that announces an old version gives way to the default node, and
 * the user is told (James, 2026-11-24: "Use the default"); a channel on an
 * old-version node moves to this device's node (RfedChannelClient). The iOS
 * app has the same (RfedLink.swift).
 *
 * Over a slow route the device holds no link ([holdsNoLink], James
 * 2026-11-05: "for LoRa/Slow connections we can't maintain a link to
 * RFed"): RFed wakes its own wake address instead of pushing (MeshWake), the
 * link opens for requests only, and it closes once none waits.
 */
object RfedLink {

    private const val TAG = "RfedLink"

    /** The node's pushes (§3.4). */
    const val PUSH_CHANNEL_DELIVERY = "/channel/delivery"
    const val PUSH_LXMF = "/lxmf/delivery"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + logEscapedExceptions(TAG))

    /** Runs of requests ([holding]) under way on each node: hex → how many. */
    private val runs = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** Nodes whose rfed.link this stack has set up: hex → identity handle it was set up with. */
    private val setUp = mutableMapOf<String, Long>()

    /** Others that follow a node's link status (the registrations owed on it): node → owner → handler. */
    private val statusListeners = mutableMapOf<String, MutableMap<String, (Int) -> Unit>>()

    /** Each node's answer to the last hello it accepted (§3.2). */
    private val hellos = java.util.concurrent.ConcurrentHashMap<String, JSONObject>()

    /** Whether this stack's connection to the home node has been judged (§6.5): at each start, by the round trip of its first link there. */
    private val connectionJudged = java.util.concurrent.atomic.AtomicBoolean(false)

    /** The nodes found in this process to announce an old version (§11.1). */
    private val oldNodes = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** The hello each node's next link says, as set at app-links ([applyHello]). */
    private val helloSet = java.util.concurrent.ConcurrentHashMap<String, BackupRules.Hello>()

    /**
     * A node's answer to a hello, with the hello it answers: each hello set
     * at app-links has its own answer callback ([applyHello]), so an answer
     * says which hello, active or silent, the node took (RFed.md §3.2, §7.1).
     */
    internal class Heard(val answer: JSONObject, val said: BackupRules.Hello)

    /**
     * What waits on the outcome of a hello on a node's link (RfedHello.say):
     * the node's answer, read, with the hello it answers ([answer]; null when
     * the link could not be made or ended before the answer), the end of the
     * run an accepted answer starts ([ran]), and the link's end ([ended]).
     * [endsBefore] is the link's count of ends when it was registered, so an
     * end told before it decides nothing for it.
     */
    internal class HelloWait(val endsBefore: Long) {
        val answer = CompletableDeferred<Heard?>()
        val ran = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<Unit>()
    }

    private val helloWaits = mutableMapOf<String, MutableList<HelloWait>>()

    /** A request unanswered on home's link links home again, once ([HomeRelink], [unanswered]). */
    private val relink = HomeRelink()

    /**
     * Held while a relink looks for a hello waiting at home and closes the
     * link ([unanswered]), and while a hello's wait counts the link's ends
     * ([expectHello]): the relink's close is wholly before a wait or after it,
     * so it never ends one unanswered, which RfedBackup would take for home
     * down (RFed.md §7.3).
     */
    private val relinkGate = Any()

    /**
     * Follow [nodeHex]'s rfed.link status as [owner] (one handler per owner,
     * replaced on a repeat); null removes it. ConnectionStateManager keeps one
     * status handler per destination, and on rfed.link that one is this object's.
     */
    fun setStatusListener(nodeHex: String, owner: String, handler: ((Int) -> Unit)?) {
        synchronized(statusListeners) {
            val forNode = statusListeners.getOrPut(nodeHex.lowercase()) { mutableMapOf() }
            if (handler != null) forNode[owner] = handler else forNode.remove(owner)
        }
    }

    fun normal(nodeHex: String): String = nodeHex.trim().lowercase()

    /** The `rfed.link` destination hash of [nodeHex]. */
    fun destHash(nodeHex: String): ByteArray? =
        RfedChannelClient.rfedDestHash(normal(nodeHex), "rfed", listOf("link"))
            ?.let { FcmTokenRegistrar.hexToBytes(it) }

    /** Whether [nodeHex]'s announce is held and is not version 3's (§11.1); a node not heard yet is not taken for old. */
    fun announcesOldVersion(nodeHex: String): Boolean {
        val node = RfedProtocol.node(normal(nodeHex)) ?: return false
        return node.heard && !node.usable
    }

    /** Whether [nodeHex]'s rfed.link is ACTIVE now. */
    fun isActive(nodeHex: String): Boolean =
        destHash(nodeHex)?.let { ConnectionStateManager.appLinkStatus(it) } == RetichatBridge.AppLinkStatus.ACTIVE

    /** The answer to [nodeHex]'s last accepted hello, if any this stack. */
    fun hello(nodeHex: String): JSONObject? = hellos[normal(nodeHex)]

    /**
     * Set up the link to [nodeHex] (once per node and identity) and start
     * opening it. Returns its destination hash, or null with no identity, a
     * bad node hash, or a node of an old version.
     */
    suspend fun ensure(app: RetichatApp, nodeHex: String): ByteArray? {
        val node = normal(nodeHex)
        val dest = destHash(node) ?: return null
        if (announcesOldVersion(node)) {
            oldVersion(app, node)
            return null
        }
        val identityHandle = StackRuntime.identityHandle
        if (identityHandle == 0L) return null
        val setup = setUpOnce(setUp, node, identityHandle) {
            RetichatBridge.appLinkSetOutboundSetup(
                identityHandle,
                dest,
                listOf(PUSH_CHANNEL_DELIVERY, PUSH_LXMF),
                object : AppLinkInboundRequestCallback {
                    override fun onRequest(path: String, data: ByteArray): Boolean = onPush(app, node, path, data)
                },
            )
        }
        if (setup is Setup.Failed) {
            // Opened without its setup, the link would not identify and would
            // say no hello (the node refuses every request): it is not opened,
            // and the next request tries the setup again.
            val why = setup.error?.toString() ?: RetichatBridge.lastError()
            Log.e(TAG, "rfed.link setup failed for ${node.take(8)}, link not opened: $why", setup.error)
            return null
        }
        // §3.1: the hello on each new link, after its identify: active where
        // this device is served, silent at its backup until the backup is
        // activated (§7.1, RfedBackup.helloAt). Not opened without it: the
        // node would refuse every request.
        if (!applyHello(app, node, dest)) {
            Log.e(TAG, "rfed.link hello not set for ${node.take(8)}, link not opened: ${RetichatBridge.lastError()}")
            return null
        }
        if (setup == Setup.Fresh) {
            RfedPropagationCarrier.sync(app, node)
            ConnectionStateManager.setAppLinkStatusHandler(dest) { status ->
                // The link's end decides the hellos that wait on it (RfedHello.say).
                if (status == RetichatBridge.AppLinkStatus.DISCONNECTED || status == RetichatBridge.AppLinkStatus.NONE) {
                    linkEnded(node, dest)
                }
                val listeners = synchronized(statusListeners) { statusListeners[node]?.values?.toList().orEmpty() }
                listeners.forEach { runCatching { it(status) } }
                if (status != RetichatBridge.AppLinkStatus.ACTIVE) return@setAppLinkStatusHandler
                scope.launch { onActive(app, node) }
            }
        }
        if (ConnectionStateManager.appLinkStatus(dest) != RetichatBridge.AppLinkStatus.ACTIVE) {
            ConnectionStateManager.primeAppLink(dest, "rfed", "link")
        }
        return dest
    }

    /**
     * Set the hello the next link to [node] says after its identify (§3.1,
     * §3.2), as [RfedBackup.helloAt] gives it: `active` or silent, `since`
     * only with the hello that activates the backup, or none on a link that
     * says `/forget` in its place (§3.1 rule 5). Set again only when it
     * changes; a link already up keeps the hello it said ([sayAgain]).
     */
    private fun applyHello(app: RetichatApp, node: String, dest: ByteArray): Boolean {
        val wanted = RfedBackup.helloAt(app, node)
        if (helloSet[node] == wanted) return true
        val set = if (wanted.none) {
            RfedProtocol.clearHello(dest)
        } else {
            RfedProtocol.setHello(dest, active = wanted.active, since = wanted.since) { json -> heardHello(app, node, json, wanted) }
        }
        if (set) helloSet[node] = wanted
        return set
    }

    /**
     * The hello said again on the link held to [nodeHex], as [RfedBackup.helloAt]
     * gives it now: a silent hello on an up link, or the active one that
     * activates the backup (§3.2, §10). False when it did not go (no active
     * link held).
     */
    fun sayAgain(app: RetichatApp, nodeHex: String): Boolean {
        val node = normal(nodeHex)
        val dest = destHash(node) ?: return false
        if (!applyHello(app, node, dest)) return false
        return RfedProtocol.helloAgain(dest)
    }

    /** Wait on the outcome of the next hello on [nodeHex]'s link (RfedHello.say); null for a bad node hash. */
    internal fun expectHello(nodeHex: String): HelloWait? {
        val node = normal(nodeHex)
        val dest = destHash(node) ?: return null
        // Counted under the gate: a relink's close ([unanswered]) is an end
        // before this wait or none of its own.
        return synchronized(relinkGate) {
            val wait = HelloWait(ConnectionStateManager.appLinkEndCount(dest))
            synchronized(helloWaits) { helloWaits.getOrPut(node) { mutableListOf() }.add(wait) }
            wait
        }
    }

    /** Whether a hello said at [node] waits for its answer (RfedHello.say). */
    private fun helloUnanswered(node: String): Boolean =
        synchronized(helloWaits) { helloWaits[node].orEmpty().any { !it.answer.isCompleted } }

    /** [wait] is done with. */
    internal fun stopExpecting(nodeHex: String, wait: HelloWait) {
        val node = normal(nodeHex)
        synchronized(helloWaits) {
            val list = helloWaits[node] ?: return
            list.remove(wait)
            if (list.isEmpty()) helloWaits.remove(node)
        }
    }

    /** [node]'s link ended (DISCONNECTED or NONE): what waited on it from before decides now; a hello not answered was not. */
    private fun linkEnded(node: String, dest: ByteArray) {
        val ends = ConnectionStateManager.appLinkEndCount(dest)
        val over = synchronized(helloWaits) {
            val list = helloWaits[node] ?: return
            val gone = list.filter { it.endsBefore < ends }
            list.removeAll(gone)
            if (list.isEmpty()) helloWaits.remove(node)
            gone
        }
        for (wait in over) {
            wait.answer.complete(null)
            wait.ran.complete(Unit)
            wait.ended.complete(Unit)
        }
    }

    /** Close the link to [nodeHex] (§7.3: the in-step run, the way back): nothing re-opens it until a request or a hello is asked of it. */
    fun close(nodeHex: String) {
        destHash(normal(nodeHex))?.let { ConnectionStateManager.closeAppLink(it) }
    }

    /** A node given up (RfedBackup.giveUp): its link closed and its hello cleared, so that nothing of this device's is said there again. */
    fun drop(nodeHex: String) {
        val node = normal(nodeHex)
        val dest = destHash(node) ?: return
        ConnectionStateManager.closeAppLink(dest)
        if (RfedProtocol.clearHello(dest)) helloSet[node] = BackupRules.Hello.NONE
        hellos.remove(node)
    }

    /** What [setUpOnce] did. */
    internal sealed interface Setup {
        /** Set up before, with this identity. */
        data object Held : Setup

        /** Set up now. */
        data object Fresh : Setup

        /** Refused ([error] null) or threw: not marked, so the next try runs [setUpOnce]'s setup again. */
        data class Failed(val error: Throwable?) : Setup
    }

    /**
     * Run [setup] for [node] once per [identityHandle], marked in [marks]
     * first so a concurrent ensure does not run it twice. A false return or
     * a throw undoes the mark: on 10-19 a stale native library threw
     * UnsatisfiedLinkError, the node stayed marked, and every later ensure
     * opened the link without its setup.
     */
    internal fun setUpOnce(marks: MutableMap<String, Long>, node: String, identityHandle: Long, setup: () -> Boolean): Setup {
        val fresh = synchronized(marks) {
            if (marks[node] == identityHandle) false else { marks[node] = identityHandle; true }
        }
        if (!fresh) return Setup.Held
        val error = try {
            if (setup()) return Setup.Fresh
            null
        } catch (e: Throwable) {
            e
        }
        synchronized(marks) { if (marks[node] == identityHandle) marks.remove(node) }
        return Setup.Failed(error)
    }

    /**
     * A request on [nodeHex]'s rfed.link. Returns the answer's bytes, or null
     * when the link or the request failed, or no answer came, inside the 5 s
     * budget. No answer on home's link links home again, once ([unanswered]).
     */
    suspend fun request(app: RetichatApp, nodeHex: String, path: String, payload: ByteArray): ByteArray? {
        val dest = ensure(app, nodeHex) ?: return null
        val reply = ConnectionStateManager.appLinkRequest(dest, "rfed", "link", path, payload)
        val answer = (reply as? ConnectionStateManager.AppLinkReply.Answered)?.bytes
        // An answer is hearing from the node: for home, the `since` of a switch over (§7.3).
        if (answer != null) RfedBackup.heard(app, nodeHex)
        // An answer ends a relink's mark; no answer on home's link links home again, once (HomeRelink).
        afterReply(app, normal(nodeHex), dest, path, reply)
        closeIfIdle(nodeHex, dest)
        return answer
    }

    /**
     * What a request's [reply] means for [node]'s link ([HomeRelink]): an
     * answer ends the mark a relink gave the link it opened (the hello's
     * answer comes to [heardHello], never here, so it ends none); no answer
     * within the request's own timeout is [unanswered]. A failure is handled
     * as before.
     */
    private suspend fun afterReply(app: RetichatApp, node: String, dest: ByteArray, path: String, reply: ConnectionStateManager.AppLinkReply) {
        when (reply) {
            is ConnectionStateManager.AppLinkReply.Answered -> if (relink.answered(node, reply.generation)) {
                Log.i(TAG, "${node.take(8)}: $path answered on the link opened after a request went unanswered: " +
                    "a request unanswered there links home again")
            }
            // Its close is a call into the stack: not on the caller's thread.
            is ConnectionStateManager.AppLinkReply.Unanswered ->
                withContext(Dispatchers.IO) { unanswered(app, node, dest, path, reply.generation) }
            ConnectionStateManager.AppLinkReply.Failed -> Unit
        }
    }

    /**
     * [path], sent on [node]'s link of generation [sentOn], got no answer
     * within its own timeout ([HomeRelink]; James, 2026-11-30: "Yes, fix
     * them"). On home's link, while home is the node in use, the link is
     * closed and home linked again, once, on this event: the next link says
     * its hello as every new one does, and nothing is sent again. The look for
     * a hello waiting there and the close are one step under [relinkGate], so
     * this close never ends a hello's wait unanswered: what a hello's outcome
     * means for the backup (RfedBackup, RFed.md §7.3) stays its own link's.
     */
    private suspend fun unanswered(app: RetichatApp, node: String, dest: ByteArray, path: String, sentOn: Long) {
        val home = RfedBackup.home(app)
        val homeInUse = RfedBackup.nodeInUse(app) == home
        val decision = synchronized(relinkGate) {
            relink.unanswered(
                node = node,
                home = home,
                homeInUse = homeInUse,
                sentOn = sentOn,
                current = ConnectionStateManager.appLinkEndCount(dest),
                up = ConnectionStateManager.appLinkStatus(dest) == RetichatBridge.AppLinkStatus.ACTIVE,
                helloWaits = helloUnanswered(node),
            ).also {
                if (it == HomeRelink.Decision.RELINK) {
                    // Its end (NONE) is counted as the close returns: the link opened next is the marked one.
                    ConnectionStateManager.closeAppLink(dest)
                    relink.relinked(node, ConnectionStateManager.appLinkEndCount(dest))
                }
            }
        }
        val what = "${node.take(8)}: $path got no answer within its timeout"
        when (decision) {
            HomeRelink.Decision.RELINK -> {
                Log.w(TAG, "$what on home's link: the link is closed and home linked again, once; the request is not sent again")
                ensure(app, node)
            }
            HomeRelink.Decision.NOT_HOME -> Log.i(TAG, "$what; not home's link: handled as before")
            HomeRelink.Decision.BACKUP_SERVES -> Log.i(TAG, "$what on home's link while the backup serves: handled as before")
            HomeRelink.Decision.RELINKING -> Log.i(TAG, "$what on the link already closed for one unanswered before it: home is linked again once")
            HomeRelink.Decision.GONE -> Log.i(TAG, "$what on a link that has ended since: nothing to close")
            HomeRelink.Decision.MARKED -> Log.w(TAG, "$what on the link opened after one went unanswered: " +
                "not linked again (handled as before) until a request there is answered")
            HomeRelink.Decision.HELLO_WAITS -> Log.i(TAG, "$what while a hello said there waits for its answer: " +
                "that answer decides (§7.3); the link is not closed under it")
        }
    }

    /**
     * The cost of a post at [nodeHex] (§4.2): a VIP's own, from the node's
     * last hello, else the cost its announce gives (§2); null when neither is
     * known, or the node asks none.
     */
    fun postCost(nodeHex: String): Int? {
        val node = normal(nodeHex)
        hellos[node]?.let { if (!it.isNull("vip_cost") && it.has("vip_cost")) return it.optInt("vip_cost") }
        return RfedProtocol.node(node)?.cost
    }

    /** Ask the network for [nodeHex]'s announce: a post refused `stamp_invalid` may have met a changed cost (§4.2). */
    fun askForAnnounce(nodeHex: String) {
        destHash(nodeHex)?.let { RetichatBridge.transportRequestPath(it) }
    }

    /**
     * Whether this device holds no link to [nodeHex]: its route was measured
     * slow (ConnectionStateManager.slowRouteSend) and it hosts its own wake
     * address (RfedNotifyRegistrar), so RFed wakes it when something waits.
     * Then nothing opens the link just to be pushed to.
     */
    fun holdsNoLink(nodeHex: String): Boolean {
        val dest = destHash(nodeHex) ?: return false
        return RetichatBridge.appLinkRouteSpeed(dest) == RetichatBridge.RouteSpeed.SLOW &&
            RfedNotifyRegistrar.hostsMeshRelay
    }

    /**
     * Run [block], a run of requests to [nodeHexes] sent one after another,
     * holding each node's link from one request to the next: a link this
     * device doesn't hold ([holdsNoLink]) closes when the run ends, not
     * between its requests (staging, 2026-11-05: closed after each channel
     * pull, every pull opened a link of its own over LoRa).
     */
    suspend fun <T> holding(nodeHexes: Collection<String>, block: suspend () -> T): T {
        val nodes = nodeHexes.map { normal(it) }.toSet()
        nodes.forEach { runs.merge(it, 1, Int::plus) }
        try {
            return block()
        } finally {
            for (node in nodes) {
                runs.computeIfPresent(node) { _, n -> if (n <= 1) null else n - 1 }
                destHash(node)?.let { closeIfIdle(node, it) }
            }
        }
    }

    suspend fun <T> holding(nodeHex: String, block: suspend () -> T): T = holding(listOf(nodeHex), block)

    /**
     * After a request or a run: a link this device doesn't hold closes once
     * no run holds it and no other request waits its turn on it.
     */
    private fun closeIfIdle(nodeHex: String, dest: ByteArray) {
        if (!holdsNoLink(nodeHex) || runs.containsKey(normal(nodeHex)) ||
            !ConnectionStateManager.slowRouteIdle(dest) ||
            ConnectionStateManager.appLinkStatus(dest) == RetichatBridge.AppLinkStatus.NONE
        ) return
        Log.i(TAG, "${nodeHex.take(8)}: slow route, no request waiting: link closed; RFed wakes this device")
        ConnectionStateManager.closeAppLink(dest)
    }

    /** The stack stopped: the next stack sets every link up again with its own identity, and no hello waited on is answered. */
    fun reset() {
        synchronized(setUp) { setUp.clear() }
        synchronized(statusListeners) { statusListeners.clear() }
        hellos.clear()
        helloSet.clear()
        val waits = synchronized(helloWaits) { helloWaits.values.flatten().also { helloWaits.clear() } }
        for (wait in waits) {
            wait.answer.complete(null)
            wait.ran.complete(Unit)
            wait.ended.complete(Unit)
        }
        connectionJudged.set(false)
        relink.reset()
    }

    /** A fresh link is ACTIVE (its hello accepted): the carrier, and the posts that waited for a link. */
    private fun onActive(app: RetichatApp, node: String) {
        judgeConnection(app, node)
        RfedPropagationCarrier.sync(app, node)
        app.rfedChannelClient.onRfedLinkActive()
    }

    /**
     * §6.5: the first link of this start to the home node says whether the
     * connection is a low data rate one, by the round trip Reticulum measured
     * as it came up (app-links' route speed, over 1 s slow). Then the device
     * hosts its wake address, as with a mesh radio, and its relay with no
     * bridge goes to the node. The 1 s only sorts: nothing waits on it. The
     * iOS app has the same (RfedLink.swift).
     */
    private fun judgeConnection(app: RetichatApp, node: String) {
        if (node != RfedBackup.nodeInUse(app)) return
        val dest = destHash(node) ?: return
        if (!connectionJudged.compareAndSet(false, true)) return
        val slow = RetichatBridge.appLinkRouteSpeed(dest) == RetichatBridge.RouteSpeed.SLOW
        Log.i(TAG, "${node.take(8)}: " +
            if (slow) "a low data rate connection (round trip over 1 s): this device hosts its wake address" else "a fast connection")
        if (slow) StackRuntime.hostWake(app)
    }

    /**
     * The node's answer to a hello on its link (§3.2), on a thread of the
     * stack's, with the hello it answers ([said]). What it means for the
     * backup is decided first ([RfedBackup.onHello]), then what waits on it is
     * told, then the run ([helloAnswered]).
     */
    private fun heardHello(app: RetichatApp, node: String, json: String, said: BackupRules.Hello) {
        val answer = runCatching { JSONObject(json) }.getOrNull()
            ?: JSONObject().put("ok", false).put("reason", "unreadable")
        RfedBackup.onHello(app, node, answer, said)
        val waits = synchronized(helloWaits) { helloWaits[node].orEmpty().filter { !it.answer.isCompleted } }
        waits.forEach { it.answer.complete(Heard(answer, said)) }
        scope.launch { helloAnswered(app, node, answer, waits, said) }
    }

    /** The node's answer to the hello (§3.2). One not accepted closed the link (app-links). */
    private suspend fun helloAnswered(app: RetichatApp, node: String, answer: JSONObject, waits: List<HelloWait>, said: BackupRules.Hello) {
        if (!answer.optBoolean("ok")) {
            hellos.remove(node)
            waits.forEach { it.ran.complete(Unit) }
            Log.i(TAG, "${node.take(8)}: hello not accepted (${answer.optString("reason", "an unreadable answer")})")
            if (announcesOldVersion(node)) oldVersion(app, node)
            return
        }
        hellos[node] = answer
        RfedHello.take(app, node, answer, waits.map { it.ran }, said)
    }

    /**
     * [node] announces an old version, which this app does not use (§11.1):
     * its link is closed, and a channel there moves to this device's node. The
     * node chosen in Settings gives way to the default, the user is told, and
     * the service starts again on the default (James, 2026-11-24: "Use the
     * default").
     */
    private suspend fun oldVersion(app: RetichatApp, node: String) {
        if (!oldNodes.add(node)) return
        val version = RfedProtocol.node(node)?.version
        Log.i(TAG, "${node.take(8)} announces version ${version ?: "unknown"}: an old-version node, not used (§11.1)")
        destHash(node)?.let { dest ->
            if (synchronized(setUp) { setUp.containsKey(node) }) ConnectionStateManager.closeAppLink(dest)
        }
        val chosen = UserPreferences.getRfedNodeIdentityHash(app)
        if (chosen == node && node != UserPreferences.DEFAULT_RFED_NODE_IDENTITY_HASH) {
            UserPreferences.setRfedNodeIdentityHash(app, "")
            Log.i(TAG, "the chosen node ${node.take(8)} is of an old version: the default node " +
                "${UserPreferences.DEFAULT_RFED_NODE_IDENTITY_HASH.take(8)} is used")
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(app, "Your RFed node runs an older version, so Retichat now uses its default node", Toast.LENGTH_LONG).show()
            }
            scope.launch { StackRuntime.restart(app) }
            return
        }
        app.rfedChannelClient.moveChannels(offOldNode = node)
    }

    /**
     * A push from [node]. True only when this device now holds the item;
     * false is a refusal, `[false, "failed"]` on the link (§3.4). Runs on a
     * link worker thread, which waits for the answer. A push is hearing from
     * the node (§7.3).
     */
    private fun onPush(app: RetichatApp, node: String, path: String, data: ByteArray): Boolean = try {
        RfedBackup.heard(app, node)
        when (path) {
            PUSH_CHANNEL_DELIVERY -> {
                // [channel, post]: handed on as today's blob, channel then post.
                val push = RfedProtocol.readPush(path, data)
                val channel = push?.optString("channel")?.let { RfedProtocol.bytes(it) }
                val post = push?.optString("post")?.let { RfedProtocol.bytes(it) }
                if (channel == null || channel.size != 16 || post == null) {
                    Log.w(TAG, "$path: not [channel, post] (${data.size} bytes): refused")
                    false
                } else {
                    runBlocking(Dispatchers.IO) { app.rfedChannelClient.dispatchInboundBlob(channel + post) }
                }
            }
            PUSH_LXMF -> runBlocking(Dispatchers.IO) { PropagationStream.onLinkPush(app, data) }
            else -> false
        }
    } catch (e: Exception) {
        Log.e(TAG, "push on $path failed", e)
        false
    }
}
