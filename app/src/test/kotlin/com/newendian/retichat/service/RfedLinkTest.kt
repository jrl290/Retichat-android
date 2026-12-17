package com.newendian.retichat.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * rfed.link (RFed-spec-next RFed.md §3): how the link is set up, says its
 * hello and is bound; the requests and answers on it, both made and read by
 * app-links (RfedProtocol); the node's pushes; and the link over a slow route.
 */
class RfedLinkTest {

    private fun src(path: String) = File("src/main/kotlin/com/newendian/retichat/$path").readText()

    private fun ordered(text: String, needles: List<String>): Boolean {
        var from = 0
        for (needle in needles) {
            val at = text.indexOf(needle, from)
            if (at < 0) return false
            from = at + needle.length
        }
        return true
    }

    @Test
    fun aPublishIsTheRequestAppLinksMakesAndItsAnswerIsReadThere() {
        // A request's data is a msgpack value: Reticulum-rust hands a bin's
        // bytes to rfed and re-encodes anything else (link.rs). Until
        // 2026-10-18 the post went bare, so its bytes were read as msgpack and
        // rewritten: a channel hash starting 0x9a is a 10-element array, its
        // 0xd2 (int32) came back as 0xce (uint32), and rfed fanned the post
        // out to a channel nobody holds (staging, iOS, 2026-10-18 16:11).
        // Now app-links makes §4.2's [channel, post, stamp] from the parts
        // (rfed_app::request, bytes as hex in the JSON) and reads the answer,
        // [true] or [false, reason] (§3.3).
        val send = src("service/RfedChannelClient.kt").substringAfter("private suspend fun trySend(").substringBefore("// ── Subscribe (server)")
        assertTrue(ordered(send, listOf(
            "val finalPayload = RfedProtocol.request(mapOf(",
            "\"path\" to \"/channel/publish\", \"channel\" to channelPart.toHex(), \"post\" to postPart.toHex(),",
            "\"stamp\" to (if (stamp.isEmpty()) null else stamp.toHex()),",
            "RfedLink.request(app, rfedNode, \"/channel/publish\", finalPayload)",
            "RfedProtocol.accepted(\"/channel/publish\", answer)",
        )))
        val protocol = src("service/RfedProtocol.kt")
        assertTrue(protocol.contains("RetichatBridge.nativeRfedRequest(JSONObject(request.mapValues { (_, v) -> v ?: JSONObject.NULL }).toString())"))
        assertTrue(protocol.contains("RetichatBridge.nativeRfedRead(path, answer)"))
    }

    @Test
    fun theLinkIsSetUpWithItsHelloBeforeItIsOpenedAndIsActiveOnceTheNodeAcceptsIt() {
        val link = src("service/RfedLink.kt")
        val ensure = link.substringAfter("suspend fun ensure(").substringBefore("    /**")
        assertTrue(
            "the push handlers and the hello (§3.1) are set up before the link is opened",
            ordered(ensure, listOf(
                "RetichatBridge.appLinkSetOutboundSetup(",
                "listOf(PUSH_CHANNEL_DELIVERY, PUSH_LXMF),",
                "if (!applyHello(app, node, dest)) {",
                "return null",
                "ConnectionStateManager.primeAppLink(dest, \"rfed\", \"link\")",
            )),
        )
        // The hello each node's links say is the backup's choice (RFed.md §7.1):
        // active where this device is served, silent at its backup, none on a
        // link that says /forget in its place; set again only when it changes.
        val apply = link.substringAfter("private fun applyHello(").substringBefore("    /**")
        assertTrue(ordered(apply, listOf(
            "val wanted = RfedBackup.helloAt(app, node)",
            "if (helloSet[node] == wanted) return true",
            "RfedProtocol.clearHello(dest)",
            "RfedProtocol.setHello(dest, active = wanted.active, since = wanted.since) { json -> heardHello(app, node, json, wanted) }",
        )))
        // app-links reports ACTIVE only once the node accepted the hello.
        assertTrue(ensure.contains("if (status != RetichatBridge.AppLinkStatus.ACTIVE) return@setAppLinkStatusHandler\n                scope.launch { onActive(app, node) }"))
        // One held link for every RFed operation: the only rfed aspect kept open.
        val csm = src("service/ConnectionStateManager.kt")
        assertEquals(
            listOf("rfed.link"),
            Regex("""appLinkRegisterReconnect\(routerHandle, "(rfed\.[a-z.]+)"\)""").findAll(csm).map { it.groupValues[1] }.toList(),
        )
    }

    @Test
    fun aSetupThatThrowsIsNotMarkedAndIsTriedAgain() {
        // 10-19 00:26:44: a stale libretichat_jni.so had no
        // nativeAppLinkSetOutboundSetup. The UnsatisfiedLinkError left the node
        // marked, so every later ensure() skipped the setup and opened
        // rfed.link with no LINKIDENTIFY and no /delivery handlers.
        val marks = mutableMapOf<String, Long>()
        val missing = UnsatisfiedLinkError("nativeAppLinkSetOutboundSetup")
        val failed = RfedLink.setUpOnce(marks, "node", 7L) { throw missing }
        assertTrue(failed is RfedLink.Setup.Failed)
        assertSame(missing, (failed as RfedLink.Setup.Failed).error)
        assertTrue(marks.isEmpty())

        // A refusal is not marked either.
        assertEquals(RfedLink.Setup.Failed(null), RfedLink.setUpOnce(marks, "node", 7L) { false })
        assertTrue(marks.isEmpty())

        var calls = 0
        assertSame(RfedLink.Setup.Fresh, RfedLink.setUpOnce(marks, "node", 7L) { calls++; true })
        assertSame(RfedLink.Setup.Held, RfedLink.setUpOnce(marks, "node", 7L) { calls++; true })
        assertEquals(1, calls)
        assertEquals(mapOf("node" to 7L), marks)
        // A new stack's identity sets the link up again.
        assertSame(RfedLink.Setup.Fresh, RfedLink.setUpOnce(marks, "node", 8L) { calls++; true })
        assertEquals(2, calls)

        // ensure() opens nothing after a failed setup.
        val ensure = src("service/RfedLink.kt").substringAfter("suspend fun ensure(").substringBefore("    /**")
        val failure = ensure.indexOf("is Setup.Failed")
        assertTrue(failure >= 0 && failure < ensure.indexOf("ConnectionStateManager.primeAppLink("))
        assertTrue(ensure.contains("rfed.link setup failed"))
    }

    @Test
    fun aPullRefusalIsNamed() {
        // RFed-spec-next RFed.md §3.3, §3.5: a refusal is [false, reason] and
        // a page [true, [item...], more]; app-links reads both (rfed_app::read,
        // through RfedProtocol.page and .accepted). Until 10-19 a refusal was
        // logged as "malformed response (2 bytes)".
        val pull = src("service/RfedChannelClient.kt").substringAfter("suspend fun pullDeferred(").substringBefore("    // ──")
        assertTrue(ordered(pull, listOf(
            "RfedProtocol.request(mapOf(\"path\" to \"/channel/pull\", \"channel\" to channelHashBytes.toHex()))",
            "RfedLink.request(app, rfedNode, \"/channel/pull\", request)",
            "RfedProtocol.page(\"/channel/pull\", resp) ?: run {",
            "Log.w(TAG, \"PULL: \${RfedProtocol.accepted(\"/channel/pull\", resp).second ?: \"refused\"}\")",
        )))
        val protocol = src("service/RfedProtocol.kt")
        val read = protocol.substringAfter("fun read(path: String, answer: ByteArray?): JSONObject {").substringBefore("    /**")
        assertTrue("no answer is said as such", read.contains("JSONObject().put(\"ok\", false).put(\"reason\", \"no answer\")"))
        val accepted = protocol.substringAfter("fun accepted(path: String, answer: ByteArray?): Pair<Boolean, String?> {").substringBefore("    /**")
        assertTrue("a refusal gives the node's reason", accepted.contains("ok to if (ok || o.isNull(\"reason\")) null else o.optString(\"reason\")"))
        val page = protocol.substringAfter("fun page(path: String, answer: ByteArray?): Pair<List<ByteArray>, Boolean>? {").substringBefore("    /**")
        assertTrue("a page is its items and whether more wait", ordered(page, listOf(
            "if (!o.optBoolean(\"ok\")) return null", "o.optJSONArray(\"items\")", "o.optBoolean(\"more\")",
        )))
    }

    @Test
    fun aDistroPullRefusalIsNamed() {
        // §5.4: /distro/pull answers a page of every Distro's messages, or a
        // refusal, read by app-links: until 10-19 the pull ended on
        // "malformed response (2 bytes)".
        val pull = src("service/RfedDistroClient.kt").substringAfter("suspend fun pullOutcome(").substringBefore("    /**")
        assertTrue(ordered(pull, listOf(
            "RfedProtocol.request(mapOf(\"path\" to \"/distro/pull\"))",
            "RfedLink.request(app, node, \"/distro/pull\", request)",
            "RfedProtocol.page(\"/distro/pull\", resp) ?: run {",
            "unfinished = \"rfed refused the pull: \${RfedProtocol.accepted(\"/distro/pull\", resp).second ?: \"unreadable\"}\"",
        )))
    }

    @Test
    fun aFreshLinksHelloPullsWhatTheNodeHoldsForTheChannels() {
        // 10-19: posts deferred while rfed.link was down came ~30 min late, on
        // rfed's re-send. Now the hello on each new link lists the channels with
        // posts waiting (§3.2), and its run pulls them after the Distro and LXMF
        // (James, 2026-11-05: "distro and propagation should be first"), each
        // channel's pages in that one run.
        val hello = src("service/RfedHello.kt")
        val run = hello.substringAfter("private suspend fun run(").substringBefore("    /**")
        assertTrue(ordered(run, listOf(
            "RfedDistroClient.pull(app, node)", "PropagationSync.runOnce(app)", "for (channel in now.pullChannels) {", "app.rfedChannelClient.pullListed(channel, node)",
        )))
        assertTrue(hello.contains("RfedLink.holding(node) { run(app, node, pending.answer, pending.said) }"))
        val client = src("service/RfedChannelClient.kt")
        val listed = client.substringAfter("suspend fun pullListed(channelHex: String, nodeHex: String) {").substringBefore("    /**")
        // At the node whose hello listed it (home, the backup, a node given up: RFed.md §7.3).
        assertTrue(ordered(listed, listOf(
            "channelDao.findById(channelHex.lowercase()) ?: return",
            "pullPages(listOf(channel), \"the hello listed\", atNode = RfedLink.normal(nodeHex))",
        )))
        val pages = client.substringAfter("private suspend fun pullPages(").substringBefore("    // ──")
        assertTrue("a channel already pulling is left to that pull", pages.contains("if (pullStateKey(channel) in _pullInFlight.value) continue"))
        assertTrue(pages.contains("} while (more && n > 0 && pages < ACTIVE_EDGE_PULL_PAGES)"))
    }

    @Test
    fun overASlowRouteTheLinkOpensForRequestsOnly() {
        // James, 2026-11-05: "for LoRa/Slow connections we can't maintain a
        // link to RFed". Measured slow, with this device's own wake address
        // hosted, RFed wakes the device instead of pushing: nothing opens the
        // link to be pushed to, and it closes once no request waits its turn.
        val link = src("service/RfedLink.kt")
        val holds = link.substringAfter("fun holdsNoLink(").substringBefore("    /**")
        assertTrue(holds.contains("RetichatBridge.appLinkRouteSpeed(dest) == RetichatBridge.RouteSpeed.SLOW"))
        assertTrue(holds.contains("RfedNotifyRegistrar.hostsMeshRelay"))
        val request = link.substringAfter("suspend fun request(").substringBefore("    /**")
        val sent = request.indexOf("ConnectionStateManager.appLinkRequest(")
        assertTrue(sent >= 0 && request.indexOf("closeIfIdle(nodeHex, dest)") > sent)
        val close = link.substringAfter("private fun closeIfIdle(").substringBefore("    /**")
        assertTrue(close.contains("ConnectionStateManager.slowRouteIdle(dest)"))
        assertTrue(close.contains("ConnectionStateManager.closeAppLink(dest)"))

        // Staging, 2026-11-05: closed after each request, a run of channel
        // pulls opened a link per pull over LoRa. A run holds it to its end:
        // a hello's run, a release of queued posts, a Distro pull.
        assertTrue(close.contains("runs.containsKey(normal(nodeHex))"))
        val holding = link.substringAfter("suspend fun <T> holding(nodeHexes: Collection<String>").substringBefore("    suspend fun")
        assertTrue(holding.substringAfter("} finally {").contains("closeIfIdle(node, it)"))
        assertTrue(src("service/RfedHello.kt").contains("RfedLink.holding(node) { run(app, node, pending.answer, pending.said) }"))
        val client = src("service/RfedChannelClient.kt")
        // The node serving each channel: home's are served by the backup while it is activated (RFed.md §7.3).
        assertTrue(client.contains("RfedLink.holding(channelDao.activeChannels().map { servedBy(it) }) { for (row in rows) {"))
        assertTrue(src("service/RfedDistroClient.kt").contains("RfedLink.holding(node) { DistroPullRounds.drain("))

        // A request is counted from before its turn until it ends.
        val csm = src("service/ConnectionStateManager.kt")
        val send = csm.substringAfter("private suspend fun slowRouteSend(").substringBefore("    /**")
        val counted = send.indexOf("slowRouteWaiting.merge(key, 1, Int::plus)")
        assertTrue(counted >= 0 && counted < send.indexOf("slowRouteTurns.getOrPut(key)"))
        assertTrue(send.substringAfter("} finally {").contains("slowRouteWaiting.computeIfPresent(key)"))

        // Neither the home node's link nor a channel's node's is opened just to be pushed to.
        val start = src("service/RfedBackup.kt").substringAfter("fun atStart(").substringBefore("    /**")
        assertTrue(start.indexOf("if (RfedLink.holdsNoLink(home(app))) {") in 0 until start.indexOf("linkHome(app, \"at this start\", stops)"))
        assertFalse("the start's link is RfedBackup's", src("service/PropagationStream.kt").substringAfter("suspend fun start(").substringBefore("    /**").contains("RfedLink.ensure("))
        val reconfigure = client.substringAfter("private suspend fun reconfigureChannelStreams()").substringBefore("    // ──")
        assertTrue(reconfigure.indexOf("if (RfedLink.holdsNoLink(node)) continue") in 0 until reconfigure.indexOf("RfedLink.ensure(app, node)"))

        // The casual poll waits six hours there; wakes sync at once.
        val app = File("src/main/kotlin/com/newendian/retichat/RetichatApp.kt").readText()
        assertTrue(app.contains("private const val WOKEN_POLL_INTERVAL_MS = 6 * 60 * 60 * 1000L"))
        assertTrue(app.contains("if (RfedLink.holdsNoLink(node)) WOKEN_POLL_INTERVAL_MS else 0L"))
        assertTrue(app.contains("RfedCollect.request(this@RetichatApp, \"the 6-hour check\")"))
    }

    @Test
    fun aCollectionSaysTheHelloAndItsRunPullsTheDistroQueueThenLxmfThenTheChannels() {
        // James, 2026-11-05: "if a Channel is registered as a notify, it
        // should be pulled", and "distro and propagation should be first". A
        // collection says the hello on the home node's link, again or on a link
        // opened for it (§3.2), and ends with its run; over a slow route the
        // run pulls only the channels with push on. A wake naming the backup
        // collects there (§7.3, RfedBackup.collect).
        val collect = src("service/RfedCollect.kt").substringAfter("private suspend fun collect(")
        assertTrue(collect.contains("RfedBackup.collect(app, named.getAndSet(null), why)"))
        val home = src("service/RfedBackup.kt").substringAfter("private suspend fun linkHome(").substringBefore("    /**")
        assertTrue(ordered(home, listOf("RfedHello.say(app, home)", "val outcome = when (said) {")))
        val hello = src("service/RfedHello.kt")
        val run = hello.substringAfter("private suspend fun run(").substringBefore("    /**")
        val distro = run.indexOf("RfedDistroClient.pull(app, node)")
        val sync = run.indexOf("PropagationSync.runOnce(app)")
        val channels = run.indexOf("app.rfedChannelClient.pullListed(channel, node)")
        assertTrue("distro, propagation, channels", distro in 0 until sync && sync < channels)
        assertTrue(run.contains("if (slow && !UserPreferences.isChannelPushEnabled(app, channel)) continue"))
        val say = hello.substringAfter("suspend fun say(app: RetichatApp, nodeHex: String): Said {").substringBefore("    // ──")
        assertTrue(
            "it ends with the run, or when the link could not be made or closed first, or after a refusal's close",
            ordered(say, listOf(
                "val wait = RfedLink.expectHello(node) ?: return Said.Unusable",
                "val heard = wait.answer.await()",
                "BackupRules.outcomeOf(answered = answer != null, ok = answer?.optBoolean(\"ok\") == true, reason = reason)",
                "BackupRules.Outcome.NOT_MADE -> Said.NotMade",
                "wait.ended.await()",
                "Said.Refused(reason ?: \"unreadable\")",
                "wait.ran.await()",
                "Said.Ran",
                "RfedLink.stopExpecting(node, wait)",
            )),
        )
    }

    @Test
    fun oneCollectionAtATimeAndAWakeDuringOneHasItRunAgain() {
        val turns = RfedCollect.Turns()
        assertTrue(turns.ask(linkOpened = false))
        // The link it opened is covered by it.
        assertFalse(turns.ask(linkOpened = true))
        assertFalse(turns.next())
        // Ended: the next asks collects.
        assertTrue(turns.ask(linkOpened = true))
        // A wake during it: once more, however many wakes came.
        assertFalse(turns.ask(linkOpened = false))
        assertFalse(turns.ask(linkOpened = false))
        assertTrue(turns.next())
        assertFalse(turns.next())
        // Cancelled: nothing is left running.
        assertTrue(turns.ask(linkOpened = false))
        assertFalse(turns.ask(linkOpened = false))
        turns.stopped()
        assertTrue(turns.ask(linkOpened = false))
    }

    // ── RFed's standard, version 3 (RFed-spec-next RFed.md) ─────────────

    @Test
    fun onlyANodeThatAnnouncesVersion3IsUsed() {
        // §11.1. A node that announces an old version is not linked to; the
        // node chosen in Settings gives way to the default, the user is told,
        // and the stack starts again on it (James, 2026-11-24: "Use the
        // default"); a channel on another old node moves to this device's node.
        val link = src("service/RfedLink.kt")
        assertTrue(link.substringAfter("fun announcesOldVersion(").substringBefore("    /**").contains("return node.heard && !node.usable"))
        val ensure = link.substringAfter("suspend fun ensure(").substringBefore("    /**")
        assertTrue(ordered(ensure, listOf("if (announcesOldVersion(node)) {", "oldVersion(app, node)", "return null", "RetichatBridge.appLinkSetOutboundSetup(")))
        val old = link.substringAfter("private suspend fun oldVersion(").substringBefore("    /**")
        assertTrue(ordered(old, listOf(
            "if (!oldNodes.add(node)) return",
            "if (chosen == node && node != UserPreferences.DEFAULT_RFED_NODE_IDENTITY_HASH) {",
            "UserPreferences.setRfedNodeIdentityHash(app, \"\")",
            "Toast.makeText(",
            "scope.launch { StackRuntime.restart(app) }",
            "return",
            "app.rfedChannelClient.moveChannels(offOldNode = node)",
        )))
        assertTrue(
            "a hello such a node did not accept says so too",
            link.substringAfter("private suspend fun helloAnswered(").substringBefore("    /**").contains("if (announcesOldVersion(node)) oldVersion(app, node)"),
        )
    }

    @Test
    fun theNodesTwoPushesReachTheirTakers() {
        // §3.4: the node pushes /channel/delivery [channel, post] and
        // /lxmf/delivery bin; today's /delivery and /notify pushes are gone.
        assertEquals("/channel/delivery", RfedLink.PUSH_CHANNEL_DELIVERY)
        assertEquals("/lxmf/delivery", RfedLink.PUSH_LXMF)
        val link = src("service/RfedLink.kt")
        assertTrue(
            "set up before the link exists, with the two names",
            link.substringAfter("suspend fun ensure(").contains("listOf(PUSH_CHANNEL_DELIVERY, PUSH_LXMF),"),
        )
        val push = link.substringAfter("private fun onPush(")
        assertTrue(
            "a post is read by app-links and handed on as channel then post; one not [channel, post] is refused",
            ordered(push, listOf(
                "PUSH_CHANNEL_DELIVERY -> {", "RfedProtocol.readPush(path, data)",
                "if (channel == null || channel.size != 16 || post == null) {", "false",
                "app.rfedChannelClient.dispatchInboundBlob(channel + post)",
            )),
        )
        assertTrue("LXMF goes to the propagation stream's taker", push.contains("PUSH_LXMF -> runBlocking(Dispatchers.IO) { PropagationStream.onLinkPush(app, data) }"))
        assertTrue("any other path is refused", push.contains("else -> false"))
    }

    @Test
    fun lxmfPropagationGoesOnRfedLinkAtWhatLxmfAsksLessItsFlexibility() {
        // §8: the router's upload and get go as requests on the held link, so
        // no link to the node's lxmf.propagation is held; the sync holds the
        // link for its whole run.
        val sync = src("service/PropagationSync.kt")
        assertTrue(sync.contains("RfedPropagationCarrier.sync(app, rfedNode)?.contentEquals(nodeHash) == true"))
        assertTrue(sync.contains("RfedLink.holding(rfedNode) { requestAndFollow("))
        val link = src("service/RfedLink.kt")
        assertTrue("a fresh setup sets it", link.substringAfter("if (setup == Setup.Fresh) {").trimStart().startsWith("RfedPropagationCarrier.sync(app, node)"))
        assertTrue(
            "each ACTIVE edge decides again, before the posts are released",
            ordered(link.substringAfter("private fun onActive(").substringBefore("    /**"),
                listOf("RfedPropagationCarrier.sync(app, node)", "app.rfedChannelClient.onRfedLinkActive()")),
        )
        val carrier = src("service/RfedPropagationCarrier.kt")
        assertTrue(
            "only the node this device propagates through decides, never a channel's node: the node in use (RFed.md §7.3)",
            carrier.contains("if (node != RfedBackup.nodeInUse(app)) return null"),
        )
        // Stamped so that every node on LXMF's defaults takes the message from
        // another node; until the node's lxmf.propagation announce is heard none is
        // set: its path is asked for, and its arrival sets it (nativeRfedOnPropagationHeard).
        assertTrue(carrier.contains("val cost = known?.takeIf { !(it.heard && !it.usable) }?.lxmfStamps"))
        assertTrue(carrier.contains("known?.propagation?.let { RetichatBridge.transportRequestPath(it) }"))
        assertTrue(carrier.contains("RfedProtocol.setCarrier(router, if (cost != null) identity else null, maxOf(0, cost ?: 0))"))
        assertTrue(carrier.contains("RfedProtocol.onPropagationHeard { node -> sync(app, node) }"))
        // The carrier itself is app-links', on the held link (retichat-jni rfed.rs).
        assertTrue(File("../rust/retichat-jni/src/rfed.rs").readText().contains("pub fn rfed_carrier(node_identity: &[u8], stamp_cost: u32) -> PropagationCarrier"))
        // A propagated send gives the router its node after the carrier is synced, so no
        // link to lxmf.propagation opens first (iPad, 2026-11-13: one did, at first contact).
        val select = src("data/repository/ChatRepository.kt").substringAfter("private fun selectPropagationNode(): ByteArray? {")
        assertTrue(select.indexOf("RfedPropagationCarrier.sync(app,") in 0 until select.indexOf("RetichatBridge.routerSetPropagationNode(routerHandle, nodeHash)"))
    }

    @Test
    fun theDistroOutboxUploadsOnRfedLinkADistroSyncAsItsOwnRequest() {
        val outbox = src("service/DistroOutboxRuntime.kt")
        // Its link events are rfed.link's, and its uploads requests on it.
        assertTrue(outbox.contains("val node = port?.linkDest() ?: return"))
        assertTrue(outbox.contains("rfedCarrier()?.let { rfed -> return uploadOnRfedLink(rfed, upload, sink) }"))
        val upload = outbox.substringAfter("private fun uploadOnRfedLink(").substringBefore("/** Whether [data]")
        assertTrue("only on an ACTIVE link", upload.contains("RetichatBridge.propagationLink(dest)?.takeIf { it.active }"))
        // §5.5, §8: a Distro Sync message as /distro/sync, anything else as LXMF's upload.
        assertTrue(ordered(upload, listOf(
            "val path = if (sync) \"/distro/sync\" else \"/propagation/upload\"",
            "val payload = if (sync) upload else app.rfedChannelClient.msgpackBin(upload)",
            "RfedLink.request(app, rfed, path, payload)",
            "val (ok, reason) = RfedProtocol.accepted(path, answer)",
        )))
        assertTrue("[true] is the proof", upload.contains("if (ok) {\n                    sink.proved()"))
        assertTrue("a loss keeps the link", upload.contains("sink.lost()") && !upload.contains("teardown"))
        // §5.5: on the RFed node's link a sealed entry is a Distro Sync message,
        // stamped at what LXMF asks there less its flexibility.
        val build = outbox.substringAfter("override suspend fun build(entry: OwedEntry): ByteArray")
        assertTrue(ordered(build, listOf(
            "if (rfed != null && how is SyncProofGate.Build.Sealed && sealed != null) {",
            "RfedProtocol.node(rfed)?.lxmfAsks",
            "RfedProtocol.distroSync(sealed, maxOf(0, asks))",
        )))
        // When the propagation's link changes, a link already up is its coming-up.
        assertTrue(src("service/RfedPropagationCarrier.kt").contains("DistroOutboxRuntime.linkChanged()"))
    }
}
