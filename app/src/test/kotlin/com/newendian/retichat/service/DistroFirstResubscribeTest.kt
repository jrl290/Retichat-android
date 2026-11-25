package com.newendian.retichat.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Stack start with a distro: the distro's queue is pulled and applied before any
 * persisted channel is subscribed again. Found in private staging, 2026-10-10: on a
 * push wake RFed saw /rfed/subscribe, then 0.3 s later the /rfed/unsubscribe of a
 * sibling's leave the wake's pull applied, and a post fanned out between them
 * reached a device whose distro had left the channel. Also the truth rule for the
 * pull's and the announce's no-answer lines.
 *
 * Since RFed's standard, version 3 (Android 18caf3b), a start sends nothing per
 * channel: the node keeps a subscription (RFed-spec-next RFed.md §4.1), and the
 * hello on each new link lists what it holds and what waits (§3.2). RfedHello
 * brings the two in step in James's order, the Distro first. The gate that ran
 * the start's pull before its re-subscription (DistroFirst) has no caller now,
 * and its tests went with it. RfedHello needs org.json and the JNI, so its order
 * is pinned on its source.
 */
class DistroFirstResubscribeTest {
    private fun src(path: String) = File("src/main/kotlin/com/newendian/retichat/$path").readText()

    private fun ordered(text: String, vararg needles: String): Boolean {
        var from = 0
        for (needle in needles) {
            val at = text.indexOf(needle, from)
            if (at < 0) return false
            from = at + needle.length
        }
        return true
    }

    @Test
    fun theHellosRunAppliesTheDistroQueueBeforeAnyChannelIsSubscribedAgain() {
        val hello = src("service/RfedHello.kt")
        val run = hello.substringAfter("private suspend fun run(").substringBefore("    /**")
        assertTrue(
            "the Distro's registration and queue first, then the relays and LXMF, then the channels, reckoned again after the queue",
            ordered(
                run,
                "val first = after(app, node, role, hello) ?: return",
                "RfedDistroClient.atHello(app, node, listedDistros(hello), first.unregisterDistros)",
                "if (pulls && first.pullDistros) {",
                "RfedDistroClient.pull(app, node)",
                "RfedNotifyRegistrar.atHello(app, node, first.registerRelays, first.unregisterRelays)",
                "PropagationSync.runOnce(app)",
                "val now = after(app, node, role, hello) ?: return",
                "for (channel in now.unsubscribe) ok = app.rfedChannelClient.unsubscribeListed(channel, node) && ok",
                "for ((channel, _) in now.subscribe) ok = app.rfedChannelClient.subscribeListed(channel, node) && ok",
                "app.rfedChannelClient.pullListed(channel, node)",
            ),
        )
        assertFalse("no channel is subscribed before the Distro's queue", run.substringBefore("RfedDistroClient.pull(app, node)").contains("subscribeListed("))
        // The differences are this device's channels now against the hello's list (app-links
        // rfed_app::after_hello): a channel a sibling's leave took off this device is not
        // among them, so it is never subscribed again.
        val after = hello.substringAfter("private suspend fun after(").substringBefore("    /**")
        assertTrue(after.contains(".put(\"channels\", app.rfedChannelClient.registrations(node))"))
        assertTrue(after.contains("RfedProtocol.afterHello(own, hello)"))
    }

    @Test
    fun aHelloWaitsForTheStackAndRunsOneAtATimeOnANode() {
        // The registrations a run compares with are the stack's.
        val hello = src("service/RfedHello.kt")
        val take = hello.substringAfter("fun take(app: RetichatApp, node: String, answer: JSONObject, ran: List<CompletableDeferred<Unit>> = emptyList()) {").substringBefore("    /**")
        assertTrue(ordered(take, "if (!StackRuntime.isReady || node in running) {", "waiting[node] = Pending(answer, (parked?.ran.orEmpty() + ran).toMutableList())"))
        assertTrue(
            "a hello accepted during a run is run after it, on the node's held link",
            ordered(take, "RfedLink.holding(node) { run(app, node, pending.answer) }", "val more = waiting.remove(node)"),
        )
        assertTrue(hello.substringAfter("fun onStackReady(app: RetichatApp) {").substringBefore("    /**").contains("take(app, node, pending.answer, pending.ran)"))
        val start = src("service/StackRuntime.kt").substringAfter("private suspend fun startIfNeeded(")
        assertTrue("the answers that waited run once the start has finished", ordered(start, "isReady = ok", "deferred.complete(ok)", "RfedHello.onStackReady(app)"))
    }

    @Test
    fun aRunThatThrowsNeverLeavesTheNodeMarkedRunning() {
        // A run that died with its node in `running` would park every later hello there
        // and hold every collection (RfedHello.collect waits for the run's end). An Error
        // counts as well: a stale .so throws UnsatisfiedLinkError (10-19).
        val take = src("service/RfedHello.kt")
            .substringAfter("fun take(app: RetichatApp, node: String, answer: JSONObject, ran: List<CompletableDeferred<Unit>> = emptyList()) {")
            .substringBefore("    /**")
        assertTrue(
            "an error in a run is said, cancellation passes, the run's waits end, and the next hello still runs",
            ordered(
                take, "RfedLink.holding(node) { run(app, node, pending.answer) }", "catch (e: CancellationException)", "throw e",
                "catch (e: Throwable)", "Log.e(", "pending.ran.forEach { it.complete(Unit) }", "val more = waiting.remove(node)",
            ),
        )
        assertTrue(
            "a run cut short takes its node out of running and ends the waits for it",
            ordered(take, "} finally {", "if (!finished)", "running.remove(node)", "waiting.remove(node)", "parked?.ran?.forEach { it.complete(Unit) }"),
        )
    }

    @Test
    fun theStartHoldsTheChannelsLinksAndSendsNothingPerChannel() {
        // §4.1: the node keeps a subscription; "it is not sent again at a start".
        val runtime = src("service/StackRuntime.kt")
        assertFalse(runtime.contains("DistroFirst.thenResubscribe("))
        assertFalse(runtime.contains("reregisterChannelPushOnStart("))
        assertEquals(1, Regex("scheduleResubscribeOnRfedChannelActive\\(").findAll(runtime).count())
        assertTrue(runtime.contains(
            "// // NEVER REMOVE EVER — see DESIGN_PRINCIPLES.md §1\n" +
                "            runCatching { app.rfedChannelClient.scheduleResubscribeOnRfedChannelActive(superseded = stopped) }",
        ))
        val channels = src("service/RfedChannelClient.kt")
        val body = channels.substringAfter("suspend fun scheduleResubscribeOnRfedChannelActive(").substringBefore("    /**")
        assertTrue("a stop under the start ends it", body.contains("if (StackRuntime.identityHandle == 0L || superseded()) return@withContext"))
        assertTrue(body.contains("Log.i(TAG, \"No persisted channels at this start\")"))
        assertTrue(body.contains("persisted channel(s) on \${nodes.size} node(s): each hello brings them in step"))
        assertTrue(body.contains("reconfigureChannelStreams()"))
        assertFalse("nothing is subscribed per channel", body.contains("subscribeOnServer("))
    }

    @Test
    fun overASlowRouteTheHelloComesWithTheNextLinkOpenedOrAWake() {
        // DESIGN_PRINCIPLES §1, "LoRa connections" (2026-11-13): a phone on Bluetooth to an RTNode
        // and LoRa waited 5 s here for RFed and re-subscribed no channel in the whole run. Now
        // nothing waits: over a slow route the links are not held (RfedLink.holdsNoLink), a link
        // opened for a request says the hello on it, and a wake asks for it (RfedHello.collect).
        val channels = src("service/RfedChannelClient.kt")
        val reconfigure = channels.substringAfter("private suspend fun reconfigureChannelStreams()").substringBefore("    // ──")
        assertTrue(ordered(reconfigure, "if (RfedLink.holdsNoLink(node)) continue", "RfedLink.ensure(app, node)"))
        assertFalse("no 5 s wait for RFed at the start", channels.contains("waitForRfedReachable(timeoutMs = 5_000L)"))
        val ensure = src("service/RfedLink.kt").substringAfter("suspend fun ensure(").substringBefore("    /**")
        assertTrue("every new link says the hello", ensure.contains("if (!applyHello(app, node, dest)) {"))
        val hello = src("service/RfedHello.kt")
        val say = hello.substringAfter("suspend fun say(app: RetichatApp, nodeHex: String): Said {").substringBefore("    // ──")
        assertTrue(
            "a wake says it again on a link that is up, or opens one",
            ordered(say, "RfedLink.isActive(node) -> RfedLink.sayAgain(app, node)", "else -> RfedLink.ensure(app, node) != null"),
        )
        val run = hello.substringAfter("private suspend fun run(").substringBefore("    /**")
        assertTrue("over a slow route only the channels with push on are pulled", run.contains("if (slow && !UserPreferences.isChannelPushEnabled(app, channel)) continue"))
    }

    @Test
    fun aRoundThatCannotGoIsNeverSentAndNeverSaidAsRfedsSilence() {
        // Review of 0670af8: a pull that waited on pullLock while a restart tore the stack
        // down read the stop count only after the lock, then sent through a router of 0
        // (appLinkSend returns null at once) and said "no answer from RFed".
        assertEquals(null, DistroPullRounds.unsent(stoppedSince = false, stackUp = true))
        assertEquals("the stack is not running: no request was sent", DistroPullRounds.unsent(stoppedSince = false, stackUp = false))
        val cancelled = "cancelled: the stack was stopped (StackRuntime.restart) before the round was sent"
        assertEquals(cancelled, DistroPullRounds.unsent(stoppedSince = true, stackUp = true))
        assertEquals("a stop is said as the stop", cancelled, DistroPullRounds.unsent(stoppedSince = true, stackUp = false))
        val client = src("service/RfedDistroClient.kt")
        val body = client.substring(client.indexOf("suspend fun pullOutcome("), client.indexOf("suspend fun handleBlob("))
        assertTrue("the stop count is read before the pull waits its turn", body.indexOf("val stops = StackRuntime.stops") in 0 until body.indexOf("pullLock.withLock {"))
        val check = body.indexOf("DistroPullRounds.unsent(")
        assertTrue("checked before each round is sent", check > body.indexOf("DistroPullRounds.drain(") && check < body.indexOf("RfedLink.request(app, node, \"/distro/pull\""))
        assertTrue(body.contains("stackUp = ConnectionStateManager.isRegistered"))
        assertTrue(src("service/ConnectionStateManager.kt").contains("get() = routerHandle != 0L"))
    }

    @Test
    fun aPullItsRoundCapStoppedIsNeverSaidDrained() {
        // Review of 0670af8: "pull drained N blob(s)" followed the round cap's warning.
        val client = src("service/RfedDistroClient.kt")
        val body = client.substring(client.indexOf("suspend fun pullOutcome("), client.indexOf("suspend fun handleBlob("))
        val cap = body.indexOf("lastMore -> Log.w(TAG, \"pull stopped at its round cap after \$total blob(s); RFed has more\")")
        val drained = body.indexOf("else -> {\n                    Log.i(TAG, \"pull drained \$total blob(s)\")")
        assertTrue(cap >= 0 && drained > cap)
        assertEquals(1, Regex("pull drained").findAll(body).count())
        // Only a drained pull lets what was received direct go up (RFed SPEC §17.15, after the pull).
        assertEquals(1, Regex("DistroOutboxRuntime\\.pulled\\(\\)").findAll(body).count())
        assertTrue(body.indexOf("DistroOutboxRuntime.pulled()") > drained)
    }

    @Test
    fun aRoundWithNoAnswerIsSaidAsNoAnswerOrAsTheRestartsCancellationNeverAsAFailure() {
        assertEquals("no answer from RFed (no link inside 5 s, or the request went unanswered)", DistroPullRounds.noAnswer(false))
        assertEquals(
            "cancelled: the stack was stopped (StackRuntime.restart) while the round waited for RFed",
            DistroPullRounds.noAnswer(true),
        )
        val client = src("service/RfedDistroClient.kt")
        assertFalse("until 2026-10-10 a round with no answer read \"request failed\"", client.contains("Log.w(TAG, \"pull: request failed\")"))
        assertTrue(client.contains("DistroPullRounds.noAnswer(stoppedSince = StackRuntime.stops != stops)"))
        assertTrue(client.contains("Log.w(TAG, \"pull stopped after \$total blob(s): \$unfinished\")"))
        val runtime = src("service/StackRuntime.kt")
        val shutdown = runtime.substring(runtime.indexOf("private fun shutdownNow("))
        assertTrue("the stop is counted before anything is torn down", shutdown.indexOf("stops++") < shutdown.indexOf("ConnectionStateManager.unregister()"))
    }

    @Test
    fun pullsRunOneAtATimeSoNoPullComesBackEmptyBesideAnother() {
        // RFed drains each page as it serves it: a hello's pull and the foreground's at
        // once would split the queue between them.
        val client = src("service/RfedDistroClient.kt")
        val body = client.substring(client.indexOf("suspend fun pullOutcome("), client.indexOf("suspend fun handleBlob("))
        val lock = body.indexOf("pullLock.withLock {")
        assertTrue(lock >= 0)
        assertTrue("every round, and the handling of its blobs, is inside the lock", body.indexOf("DistroPullRounds.drain(") > lock)
        assertTrue(client.contains("suspend fun pull(context: Context, node: String? = null): Int = pullOutcome(context, node).blobs"))
    }

    @Test
    fun anUnusableNodeHashIsSaidAsWhatItIsNeverAsNoNodeConfigured() {
        // An unset hash is the default node (UserPreferences.getEffectiveRfedNodeIdentityHash):
        // destHash is null only for a set one that is not 32 hex characters.
        val client = src("service/RfedDistroClient.kt")
        assertTrue(client.contains("private const val NO_NODE = \"the RFed node identity hash set here is not 32 hex characters\""))
        assertTrue(client.contains("Log.w(TAG, \"pull: \$NO_NODE\")"))
        assertTrue(client.contains("return@withContext PullOutcome(0, NO_NODE)"))
        assertTrue(client.contains("return@withContext fail(NO_NODE)"))
        assertFalse(client.contains("no RFed node configured"))
    }

    @Test
    fun noAnswerToTheAnnounceIsNeverCalledARefusal() {
        // RFed-spec-next RFed.md §3.3: an answer is [true] or [false, reason], read by
        // app-links (RfedProtocol.accepted); no answer is said as no answer.
        assertTrue(src("service/RfedProtocol.kt").contains("if (answer == null) return JSONObject().put(\"ok\", false).put(\"reason\", \"no answer\")"))
        val client = src("service/RfedDistroClient.kt")
        assertFalse("until 2026-10-10 no answer read \"refused (resp=null bytes)\"", client.contains("resp=\${resp?.size} bytes"))
        assertFalse(client.contains("fail(if (resp == null) \"RFed link not reachable\""))
        val announce = client.substring(client.indexOf("private suspend fun publishAnnounce("), client.indexOf("suspend fun unregister("))
        assertTrue(ordered(
            announce,
            "val (ok, reason) = RfedProtocol.accepted(\"/distro/announce\", resp)",
            "val said = \"Distro announce at \${node.take(8)}: \${reason ?: \"no answer\"}\"",
            "Log.w(TAG, said)",
        ))
        assertTrue(client.contains("return@withContext fail(\"registration: \${reason ?: \"no answer\"}\")"))
    }
}
