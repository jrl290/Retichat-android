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
 * What a run does follows the node's role (§7, [RfedBackup.roleAt]): at home
 * and at the backup in use, all of it; at the backup kept in step, the
 * differences and nothing pulled; at the backup on the way back home and at a
 * node given up, what waits pulled, and at a node given up `/forget` after
 * it. Home and the backup hold the same lists (§7.1).
 *
 * A run waits until the stack is ready ([onStackReady]): the registrations it
 * compares with are the stack's. The iOS app has the same (RfedHello.swift).
 */
object RfedHello {

    private const val TAG = "RfedHello"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + logEscapedExceptions(TAG))

    /** An accepted answer waiting for its run, the hello it answers (null: not known), and what waits for that run's end. */
    private class Pending(val answer: JSONObject, val ran: MutableList<CompletableDeferred<Unit>>, val said: BackupRules.Hello?)

    private val lock = Any()
    private val running = mutableSetOf<String>()
    private val waiting = mutableMapOf<String, Pending>()

    /**
     * Take [answer], the accepted hello of [node]: run it now, or after the
     * run under way. [said] is the hello it answers, active or silent (what
     * the run does at the backup depends on it). [ran] are told when its run
     * has ended; a later answer that takes a parked one's place takes its
     * [ran] too.
     */
    internal fun take(
        app: RetichatApp,
        node: String,
        answer: JSONObject,
        ran: List<CompletableDeferred<Unit>> = emptyList(),
        said: BackupRules.Hello? = null,
    ) {
        val start = synchronized(lock) {
            if (!StackRuntime.isReady || node in running) {
                val parked = waiting[node]
                waiting[node] = Pending(answer, (parked?.ran.orEmpty() + ran).toMutableList(), said)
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
            var next: Pending? = Pending(answer, ran.toMutableList(), said)
            var finished = false
            try {
                while (next != null) {
                    val pending = next
                    try {
                        RfedLink.holding(node) { run(app, node, pending.answer, pending.said) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        // Said, and the node is not left marked as running: a
                        // run that died there would park every later hello and
                        // hold every collection (a JNI error, as on 10-19, is
                        // an Error). The next hello brings the node in step.
                        Log.e(TAG, "${node.take(8)}: the hello's run ended on an error, the rest of it not done: $e", e)
                    } finally {
                        pending.ran.forEach { it.complete(Unit) }
                    }
                    next = synchronized(lock) {
                        val more = waiting.remove(node)
                        if (more == null) running.remove(node)
                        more
                    }
                }
                finished = true
            } finally {
                if (!finished) {
                    val parked = synchronized(lock) {
                        running.remove(node)
                        waiting.remove(node)
                    }
                    parked?.ran?.forEach { it.complete(Unit) }
                }
            }
        }
    }

    /** The stack is ready: the answers that waited for it run now. */
    fun onStackReady(app: RetichatApp) {
        val parked = synchronized(lock) { waiting.keys.filter { it !in running }.associateWith { waiting.remove(it)!! } }
        parked.forEach { (node, pending) -> take(app, node, pending.answer, pending.ran, pending.said) }
    }

    /** What came of a hello [say] said. */
    internal sealed interface Said {
        /** Accepted, and the run its answer started has ended; [said]: the hello the node took, active or silent. */
        data class Ran(val said: BackupRules.Hello) : Said

        /** Refused with [reason]: an answer, so the node is up (plan §7, "Over"); its link is closed. */
        data class Refused(val reason: String) : Said

        /** The link could not be made: it never came up, or closed before the hello was answered. */
        data object NotMade : Said

        /** Not tried: a bad node hash, no identity, a node of an old version, or its setup failed. */
        data object Unusable : Said
    }

    /**
     * Say the hello at [nodeHex], again on its link or on a link opened for
     * it, with the hello [RfedBackup.helloAt] gives, and return what came of
     * it: once the run its answer starts has ended, or once the link closed
     * after a refusal, so that the next link to the node can be opened. How a
     * start or a wake links home, the backup's switch over and back, the
     * in-step run, and a node given up are told what happened (§3.2, §7.3).
     * Decided by the link's own events: no deadline of ours
     * (DESIGN_PRINCIPLES §1).
     */
    internal suspend fun say(app: RetichatApp, nodeHex: String): Said {
        val node = RfedLink.normal(nodeHex)
        val wait = RfedLink.expectHello(node) ?: return Said.Unusable
        try {
            // The run under way may have pulled before this was asked: the
            // hello again brings what came since. A link not up is opened,
            // and says the hello after its identify.
            val going = when {
                RfedLink.isActive(node) -> RfedLink.sayAgain(app, node)
                else -> RfedLink.ensure(app, node) != null
            }
            if (!going) return Said.Unusable
            val heard = wait.answer.await()
            val answer = heard?.answer
            val reason = answer?.optString("reason", "unreadable")
            return when (BackupRules.outcomeOf(answered = answer != null, ok = answer?.optBoolean("ok") == true, reason = reason)) {
                BackupRules.Outcome.NOT_MADE -> Said.NotMade
                BackupRules.Outcome.REFUSED -> {
                    // app-links closes the link of a refused hello: its close comes first.
                    wait.ended.await()
                    Said.Refused(reason ?: "unreadable")
                }
                BackupRules.Outcome.ACCEPTED -> {
                    wait.ran.await()
                    Said.Ran(heard!!.said)
                }
            }
        } finally {
            RfedLink.stopExpecting(node, wait)
        }
    }

    // ── One run ──

    private suspend fun run(app: RetichatApp, node: String, hello: JSONObject, said: BackupRules.Hello?) {
        val role = RfedBackup.roleAt(app, node, said)
        if (role == BackupRules.Role.SUPERSEDED) {
            // An active hello the backup took after home answered: the way
            // back's silent hello comes after it, on a link of its own, and
            // pulls what waits (RfedBackup.back). Nothing is done for it.
            Log.i(TAG, "${node.take(8)}${role.said}: an active hello taken after home answered; the silent hello follows")
            return
        }
        if (role == BackupRules.Role.BACK || role == BackupRules.Role.GIVING_UP) {
            pullWhatWaits(app, node, role, hello)
            return
        }
        val first = after(app, node, role, hello) ?: return
        val slow = RfedLink.holdsNoLink(node)
        // §7 (plan, "In step"): at the backup kept in step, the differences and nothing pulled.
        val pulls = role != BackupRules.Role.IN_STEP
        Log.i(TAG, "${node.take(8)}${role.said}: ${first.summary}")
        var ok = true

        // 1. The Distro: its registration and announce (§5.1, §5.2), then its
        //    queue (§5.4), before any channel.
        ok = RfedDistroClient.atHello(app, node, listedDistros(hello), first.unregisterDistros) && ok
        if (pulls && first.pullDistros) {
            val pulled = RfedDistroClient.pull(app, node)
            Log.i(TAG, "${node.take(8)}: $pulled Distro message(s) pulled")
        }

        // 2. The relays (§6.2), the same at home and at the backup.
        ok = RfedNotifyRegistrar.atHello(app, node, first.registerRelays, first.unregisterRelays) && ok

        // 3. LXMF, held for the Device Address at the node in use (§8),
        //    fetched on its link through the router's carrier. With no
        //    carrier there yet (LXMF's terms not heard: a backup just
        //    activated) the fetch is owed, and the carrier's being set there,
        //    on its lxmf.propagation announce, runs it. A propagation node set
        //    in Settings is fetched from at once, as it needs no carrier.
        if (pulls && first.fetchLxmf && node == RfedBackup.nodeInUse(app)) {
            if (PropagationSync.hasOverride(app) || RfedPropagationCarrier.sync(app, node) != null) {
                PropagationSync.runOnce(app)
            } else {
                RfedPropagationCarrier.oweFetch(app, node)
            }
        }

        // 4. The channels, reckoned now: the Distro's queue may have changed them.
        val now = after(app, node, role, hello) ?: return
        for (channel in now.unsubscribe) ok = app.rfedChannelClient.unsubscribeListed(channel, node) && ok
        for ((channel, _) in now.subscribe) ok = app.rfedChannelClient.subscribeListed(channel, node) && ok
        if (pulls) {
            for (channel in now.pullChannels) {
                if (slow && !UserPreferences.isChannelPushEnabled(app, channel)) continue
                app.rfedChannelClient.pullListed(channel, node)
            }
        }

        // 5. The backup (§7): what it holds now; after home's run, brought in step when due.
        when (role) {
            BackupRules.Role.HOME -> RfedBackup.inStep(app, "after the run that follows a hello at home")
            BackupRules.Role.IN_STEP -> RfedBackup.inStepRan(app, node, now.lists, ok)
            BackupRules.Role.IN_USE -> RfedBackup.brought(app, node, now.lists, ok)
            else -> Unit
        }
    }

    /**
     * §7.3: at the backup on the way back home (a silent hello it took), and
     * at a node given up, what its hello lists as waiting (list 4) is pulled,
     * for every channel this device has and its Distro; at a node given up
     * `/forget` follows (§3.6). Nothing else is sent there. The way back is
     * recorded by the hello that started it (RfedBackup.back), not here.
     */
    private suspend fun pullWhatWaits(app: RetichatApp, node: String, role: BackupRules.Role, hello: JSONObject) {
        val differences = RfedProtocol.afterHello(RfedBackup.everything(app), hello)
        val waits = differences?.let { After(it, "") }
        if (waits == null) {
            Log.w(TAG, "${node.take(8)}${role.said}: what waits could not be reckoned")
        } else {
            Log.i(TAG, "${node.take(8)}${role.said}: pull ${waits.pullChannels.size} channel(s)" +
                if (waits.pullDistros) ", the Distros" else "")
            if (waits.pullDistros) RfedDistroClient.pull(app, node)
            for (channel in waits.pullChannels) app.rfedChannelClient.pullListed(channel, node)
        }
        if (role == BackupRules.Role.GIVING_UP) RfedBackup.forget(app, node)
    }

    private fun listedDistros(hello: JSONObject): Map<String, Boolean> {
        val listed = mutableMapOf<String, Boolean>()
        val distros = hello.optJSONArray("distros") ?: JSONArray()
        for (i in 0 until distros.length()) {
            val row = distros.optJSONArray(i) ?: continue
            listed[row.optString(0).lowercase()] = row.optBoolean(1)
        }
        return listed
    }

    /**
     * The differences between this device's registrations at [node] and the
     * hello's lists (app-links rfed_app::after_hello). Home and the backup
     * hold this device's lists ([RfedBackup.ownLists]); any other node only
     * the channels this device has there.
     */
    private suspend fun after(app: RetichatApp, node: String, role: BackupRules.Role, hello: JSONObject): After? {
        val own = if (role.holdsLists) {
            RfedBackup.ownLists(app)
        } else {
            JSONObject()
                .put("channels", app.rfedChannelClient.registrations(node))
                .put("distros", JSONArray())
                .put("relays", JSONArray())
        }
        val differences = RfedProtocol.afterHello(own, hello) ?: run {
            Log.w(TAG, "${node.take(8)}: the differences could not be reckoned")
            return null
        }
        return After(differences, RfedBackup.listsOf(own))
    }

    /** What a device sends after a hello, as app-links reckons it; [lists]: the device's own lists it was reckoned from (BackupRules.lists). */
    class After(private val o: JSONObject, val lists: String) {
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
