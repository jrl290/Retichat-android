package com.newendian.retichat.service

import android.util.Log
import com.newendian.retichat.RetichatApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * What follows a hello the node accepted (RFed-spec-next `RFed.md` §3.2). The
 * answer lists the device's channels, Distro registrations and relays at the
 * node, and what waits there for it. The device compares those lists with
 * its own and sends only the differences, then pulls what waits that it still
 * wants. Nothing else is said at a start: this takes the place of the
 * per-channel re-subscription, the push re-registration and the stream opens.
 *
 * In James's order (2026-11-05: "distro and propagation should be first"):
 * the Distro first, its registration and its queue, so that a sibling's join
 * or leave of a channel is applied before any channel is subscribed again
 * (DESIGN_PRINCIPLES §5); then the relays; then LXMF; then the channels,
 * their differences reckoned after the Distro's queue. One run at a time on a
 * node, holding its link from one request to the next ([RfedLink.holding]); a
 * hello accepted during a run is run after it. Over a slow route only the
 * channels with push on are pulled: the others wait until they are opened.
 *
 * A run waits until the stack is ready ([onStackReady]): the registrations it
 * compares with are the stack's. The iOS app has the same (RfedHello.swift).
 */
object RfedHello {

    private const val TAG = "RfedHello"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + logEscapedExceptions(TAG))

    private val lock = Any()
    private val running = mutableSetOf<String>()
    private val waiting = mutableMapOf<String, JSONObject>()
    private val runEnded = mutableMapOf<String, MutableList<CompletableDeferred<Unit>>>()

    /** Take [answer], the accepted hello of [node]: run it now, or after the run under way. */
    fun take(app: RetichatApp, node: String, answer: JSONObject) {
        val start = synchronized(lock) {
            if (!StackRuntime.isReady || node in running) {
                waiting[node] = answer
                false
            } else {
                running.add(node)
                true
            }
        }
        if (!start) {
            if (!StackRuntime.isReady) Log.i(TAG, "${node.take(8)}: the hello's answer waits for the stack")
            return
        }
        scope.launch {
            var next: JSONObject? = answer
            var finished = false
            try {
                while (next != null) {
                    val hello = next
                    try {
                        RfedLink.holding(node) { run(app, node, hello) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        // Said, and the node is not left marked as running: a
                        // run that died there would park every later hello and
                        // hold every collection (a JNI error, as on 10-19, is
                        // an Error). The next hello brings the node in step.
                        Log.e(TAG, "${node.take(8)}: the hello's run ended on an error, the rest of it not done: $e", e)
                    }
                    next = synchronized(lock) {
                        val more = waiting.remove(node)
                        if (more == null) running.remove(node)
                        more
                    }
                }
                finished = true
            } finally {
                if (!finished) synchronized(lock) {
                    running.remove(node)
                    waiting.remove(node)
                }
                val ended = synchronized(lock) { runEnded.remove(node).orEmpty() }
                ended.forEach { it.complete(Unit) }
            }
        }
    }

    /** The stack is ready: the answers that waited for it run now. */
    fun onStackReady(app: RetichatApp) {
        val parked = synchronized(lock) { waiting.keys.filter { it !in running }.associateWith { waiting.remove(it)!! } }
        parked.forEach { (node, answer) -> take(app, node, answer) }
    }

    /**
     * Say the hello to [nodeHex] again on its link, or open one (whose hello
     * is said on it), and return once the run its answer starts has ended, or
     * the link closed first: how a device holding no link collects what RFed
     * holds (RfedCollect, on a wake).
     */
    suspend fun collect(app: RetichatApp, nodeHex: String) {
        val node = RfedLink.normal(nodeHex)
        val dest = RfedLink.destHash(node) ?: return
        val ended = CompletableDeferred<Unit>()
        val busy = synchronized(lock) {
            runEnded.getOrPut(node) { mutableListOf() }.add(ended)
            node in running
        }
        RfedLink.setStatusListener(node, "collect") { status ->
            if (status != com.newendian.retichat.bridge.RetichatBridge.AppLinkStatus.NONE) return@setStatusListener
            val idle = synchronized(lock) { node !in running }
            if (idle) done(node)
        }
        when {
            // The run under way may have pulled before this was asked: the
            // hello again brings what came since.
            busy -> RfedProtocol.helloAgain(dest)
            RfedLink.isActive(node) -> if (!RfedProtocol.helloAgain(dest)) done(node)
            RfedLink.ensure(app, node) == null -> done(node)
        }
        ended.await()
    }

    private fun done(node: String) {
        RfedLink.setStatusListener(node, "collect", null)
        val ended = synchronized(lock) { runEnded.remove(node).orEmpty() }
        ended.forEach { it.complete(Unit) }
    }

    // ── One run ──

    private suspend fun run(app: RetichatApp, node: String, hello: JSONObject) {
        val home = node == RfedLink.normal(UserPreferences.getEffectiveRfedNodeIdentityHash(app))
        val first = after(app, node, home, hello) ?: return
        val slow = RfedLink.holdsNoLink(node)
        Log.i(TAG, "${node.take(8)}${if (home) " (home)" else ""}: ${first.summary}")

        // 1. The Distro: its registration and announce (§5.1, §5.2), then its
        //    queue (§5.4), before any channel.
        val listed = mutableMapOf<String, Boolean>()
        val distros = hello.optJSONArray("distros") ?: JSONArray()
        for (i in 0 until distros.length()) {
            val row = distros.optJSONArray(i) ?: continue
            listed[row.optString(0).lowercase()] = row.optBoolean(1)
        }
        RfedDistroClient.atHello(app, node, listed, first.unregisterDistros)
        if (first.pullDistros) {
            val pulled = RfedDistroClient.pull(app)
            Log.i(TAG, "${node.take(8)}: $pulled Distro message(s) pulled")
        }

        // 2. The relays (§6.2).
        RfedNotifyRegistrar.atHello(app, node, first.registerRelays, first.unregisterRelays)

        // 3. LXMF, held for the Device Address at the home node (§8).
        if (home && first.fetchLxmf) PropagationSync.runOnce(app)

        // 4. The channels, reckoned now: the Distro's queue may have changed them.
        val now = after(app, node, home, hello) ?: return
        for (channel in now.unsubscribe) app.rfedChannelClient.unsubscribeListed(channel, node)
        for ((channel, _) in now.subscribe) app.rfedChannelClient.subscribeListed(channel, node)
        for (channel in now.pullChannels) {
            if (slow && !UserPreferences.isChannelPushEnabled(app, channel)) continue
            app.rfedChannelClient.pullListed(channel)
        }
    }

    /** The differences between this device's registrations at [node] and the hello's lists (app-links rfed_app::after_hello). */
    private suspend fun after(app: RetichatApp, node: String, home: Boolean, hello: JSONObject): After? {
        val own = JSONObject()
            .put("channels", app.rfedChannelClient.registrations(node))
            .put("distros", JSONArray().apply { if (home) DistroManager.deliveryHashHex?.let { put(it.lowercase()) } })
            .put("relays", if (home) RfedNotifyRegistrar.relays(app) else JSONArray())
        val differences = RfedProtocol.afterHello(own, hello) ?: run {
            Log.w(TAG, "${node.take(8)}: the differences could not be reckoned")
            return null
        }
        return After(differences)
    }

    /** What a device sends after a hello, as app-links reckons it. */
    class After(private val o: JSONObject) {
        private fun strings(key: String): List<String> {
            val a = o.optJSONArray(key) ?: return emptyList()
            return (0 until a.length()).map { a.optString(it) }
        }

        private fun relays(key: String): List<Pair<String, String?>> {
            val a = o.optJSONArray(key) ?: return emptyList()
            return (0 until a.length()).mapNotNull { i ->
                val row = a.optJSONArray(i) ?: return@mapNotNull null
                row.optString(0) to (if (row.isNull(1)) null else row.optString(1))
            }
        }

        val subscribe: List<Pair<String, Boolean>> = (o.optJSONArray("subscribe") ?: JSONArray()).let { a ->
            (0 until a.length()).mapNotNull { i -> a.optJSONArray(i)?.let { it.optString(0) to it.optBoolean(1) } }
        }
        val unsubscribe = strings("unsubscribe")
        val registerDistros = strings("register_distros")
        val unregisterDistros = strings("unregister_distros")
        val announceDistros = strings("announce_distros")
        val registerRelays = relays("register_relays")
        val unregisterRelays = relays("unregister_relays")
        val pullChannels = strings("pull_channels")
        val pullDistros = o.optBoolean("pull_distros")
        val fetchLxmf = o.optBoolean("fetch_lxmf")

        val summary: String
            get() = "subscribe ${subscribe.size}, unsubscribe ${unsubscribe.size}, Distro register ${registerDistros.size}" +
                "/unregister ${unregisterDistros.size}/announce ${announceDistros.size}, relays +${registerRelays.size}" +
                "/-${unregisterRelays.size}, pull ${pullChannels.size} channel(s)${if (pullDistros) ", the Distros" else ""}" +
                (if (fetchLxmf) ", LXMF" else "")
    }
}
