package com.newendian.retichat.service

import com.newendian.retichat.bridge.RetichatBridge
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A request unanswered on home's rfed.link links home again, once (James,
 * 2026-11-30: "Yes, fix them"; HomeRelink). On 11-30 the home node stopped
 * answering requests on the links devices already held, while new links were
 * answered at once, and a device that kept its link stayed unanswered until
 * it was restarted.
 */
class HomeRelinkTest {

    private val home = "a1".repeat(16)
    private val backup = "b2".repeat(16)
    private val channelNode = "c3".repeat(16)

    /** A request on [node]'s link of [sentOn], unanswered, with that link up and the generation still [current]. */
    private fun HomeRelink.noAnswer(
        sentOn: Long,
        current: Long = sentOn,
        node: String = home,
        homeInUse: Boolean = true,
        up: Boolean = true,
        helloWaits: Boolean = false,
    ) = unanswered(node = node, home = home, homeInUse = homeInUse, sentOn = sentOn, current = current, up = up, helloWaits = helloWaits)

    // ── The decision ──

    @Test
    fun aRequestUnansweredOnHomesLinkLinksHomeAgainOnce() {
        val relink = HomeRelink()
        assertEquals(HomeRelink.Decision.RELINK, relink.noAnswer(sentOn = 3))
        // The caller closes the link: its end is counted, and the link opened next is generation 4.
        relink.relinked(home, 4)
        // A late outcome from the closed link decides nothing more.
        assertEquals(HomeRelink.Decision.RELINKING, relink.noAnswer(sentOn = 3, current = 4))
    }

    @Test
    fun severalRequestsUnansweredTogetherLinkHomeAgainOnce() {
        val relink = HomeRelink()
        // Three requests on the same link, their 5 s up together, all told
        // before the close has ended the link.
        val decisions = (1..3).map { relink.noAnswer(sentOn = 7) }
        assertEquals(listOf(HomeRelink.Decision.RELINK, HomeRelink.Decision.RELINKING, HomeRelink.Decision.RELINKING), decisions)
        relink.relinked(home, 8)
        // And one told after the close.
        assertEquals(HomeRelink.Decision.RELINKING, relink.noAnswer(sentOn = 7, current = 8))
    }

    @Test
    fun aRequestUnansweredOnTheLinkARelinkOpenedIsHandledAsBefore() {
        val relink = HomeRelink()
        assertEquals(HomeRelink.Decision.RELINK, relink.noAnswer(sentOn = 3))
        relink.relinked(home, 4)
        // No second relink, however many go unanswered there.
        repeat(3) { assertEquals(HomeRelink.Decision.MARKED, relink.noAnswer(sentOn = 4)) }
    }

    @Test
    fun anAnswerOnTheRelinkedLinkEndsItsMarkAndALaterRequestUnansweredLinksAgain() {
        val relink = HomeRelink()
        relink.noAnswer(sentOn = 3)
        relink.relinked(home, 4)
        assertEquals(HomeRelink.Decision.MARKED, relink.noAnswer(sentOn = 4))
        // A request other than the hello answered on that link (the hello's
        // answer never comes to RfedLink.request).
        assertTrue(relink.answered(home, 4))
        assertFalse("the mark ends once", relink.answered(home, 4))
        assertEquals(HomeRelink.Decision.RELINK, relink.noAnswer(sentOn = 4))
        relink.relinked(home, 5)
        // The link that one opens is marked in its turn.
        assertEquals(HomeRelink.Decision.MARKED, relink.noAnswer(sentOn = 5))
    }

    @Test
    fun anAnswerOnAnotherLinkEndsNoMark() {
        val relink = HomeRelink()
        relink.noAnswer(sentOn = 3)
        relink.relinked(home, 4)
        assertFalse("an answer from the closed link", relink.answered(home, 3))
        assertFalse("an answer on a channel's node's link", relink.answered(channelNode, 4))
        assertEquals(HomeRelink.Decision.MARKED, relink.noAnswer(sentOn = 4))
        // An answer with no mark anywhere changes nothing either.
        val fresh = HomeRelink()
        assertFalse(fresh.answered(home, 1))
        assertEquals(HomeRelink.Decision.RELINK, fresh.noAnswer(sentOn = 1))
    }

    @Test
    fun aLinkOpenedOtherwiseAfterTheMarkedOneEndedIsNotMarked() {
        // As on the web, the mark is the link the relink opened: once that
        // link ends (down, its hello unanswered, ...), the next one opened by
        // whatever event is not marked.
        val relink = HomeRelink()
        relink.noAnswer(sentOn = 3)
        relink.relinked(home, 4)
        assertEquals(HomeRelink.Decision.RELINK, relink.noAnswer(sentOn = 5))
    }

    @Test
    fun theBackupsLinkAndHomesWhileTheBackupServesAreHandledAsBefore() {
        val relink = HomeRelink()
        assertEquals(HomeRelink.Decision.BACKUP_SERVES, relink.noAnswer(sentOn = 3, homeInUse = false))
        assertEquals(HomeRelink.Decision.NOT_HOME, relink.noAnswer(sentOn = 3, node = backup, homeInUse = false))
        assertEquals(HomeRelink.Decision.NOT_HOME, relink.noAnswer(sentOn = 3, node = backup))
        assertEquals("a channel's node's link", HomeRelink.Decision.NOT_HOME, relink.noAnswer(sentOn = 3, node = channelNode))
        // None of them took the relink: home's own link still may.
        assertEquals(HomeRelink.Decision.RELINK, relink.noAnswer(sentOn = 3))
    }

    @Test
    fun aRequestOnALinkThatHasEndedSinceClosesNothing() {
        val relink = HomeRelink()
        assertEquals("sent on the old link", HomeRelink.Decision.GONE, relink.noAnswer(sentOn = 2, current = 3))
        assertEquals("the link is not up now", HomeRelink.Decision.GONE, relink.noAnswer(sentOn = 3, up = false))
        assertEquals(HomeRelink.Decision.RELINK, relink.noAnswer(sentOn = 3))
    }

    @Test
    fun aHelloWaitingAtHomeIsNotEndedByARelink() {
        // A hello said at home (RfedHello.say: a start's or a wake's) waits for
        // its answer: closing its link would end it unanswered, which RfedBackup
        // takes for home down (RFed.md §7.3). Its own answer decides.
        val relink = HomeRelink()
        assertEquals(HomeRelink.Decision.HELLO_WAITS, relink.noAnswer(sentOn = 3, helloWaits = true))
        assertEquals("nothing was taken: once the hello is answered, a request unanswered relinks",
            HomeRelink.Decision.RELINK, relink.noAnswer(sentOn = 3))
    }

    @Test
    fun aStopForgetsTheMark() {
        val relink = HomeRelink()
        relink.noAnswer(sentOn = 3)
        relink.relinked(home, 4)
        relink.reset()
        // The next stack's link may carry the same generation: it starts unmarked.
        assertEquals(HomeRelink.Decision.RELINK, relink.noAnswer(sentOn = 4))
    }

    // ── What a request's outcome is (ConnectionStateManager.replyOf) ──

    @Test
    fun onlyNoAnswerWithinTheRequestsOwnDeadlineIsUnanswered() {
        val bytes = byteArrayOf(0x91.toByte(), 0xc3.toByte())
        val answered = ConnectionStateManager.replyOf(RetichatBridge.AppLinkRequestStatus.RESPONSE, bytes, 9)
        assertTrue(answered is ConnectionStateManager.AppLinkReply.Answered)
        assertArrayEquals(bytes, (answered as ConnectionStateManager.AppLinkReply.Answered).bytes)
        assertEquals(9L, answered.generation)

        val unanswered = ConnectionStateManager.replyOf(RetichatBridge.AppLinkRequestStatus.TIMEOUT, null, 9)
        assertTrue(unanswered is ConnectionStateManager.AppLinkReply.Unanswered)
        assertEquals(9L, (unanswered as ConnectionStateManager.AppLinkReply.Unanswered).generation)

        // The request's own failure (its RNS timeout, the link closed), an
        // error, anything else: a failure, handled as before.
        for (status in listOf(RetichatBridge.AppLinkRequestStatus.FAILED, 3, -1)) {
            assertSame(ConnectionStateManager.AppLinkReply.Failed, ConnectionStateManager.replyOf(status, null, 9))
        }
        // A slow route's request has no deadline of ours: nothing is unanswered there.
        assertSame(ConnectionStateManager.AppLinkReply.Failed,
            ConnectionStateManager.replyOf(RetichatBridge.AppLinkRequestStatus.TIMEOUT, null, 9, deadline = false))
        assertTrue(ConnectionStateManager.replyOf(RetichatBridge.AppLinkRequestStatus.RESPONSE, bytes, 9, deadline = false)
            is ConnectionStateManager.AppLinkReply.Answered)
    }

    // ── The wiring ──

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

    private fun member(text: String, marker: String): String {
        val start = text.indexOf(marker)
        if (start < 0) return ""
        val rest = text.substring(start + marker.length)
        val end = listOf("\n    fun ", "\n    private fun ", "\n    private suspend fun ", "\n    suspend fun ",
            "\n    internal fun ", "\n    /**", "\n    // ──", "\n}\n")
            .map { rest.indexOf(it) }.filter { it >= 0 }.minOrNull() ?: rest.length
        return rest.substring(0, end)
    }

    @Test
    fun everyRequestOnTheLinkTakesPartAndItsCallerHasItsAnswerAsBefore() {
        val link = src("service/RfedLink.kt")
        assertTrue("the signature its callers use is kept",
            link.contains("suspend fun request(app: RetichatApp, nodeHex: String, path: String, payload: ByteArray): ByteArray? {"))
        val request = member(link, "suspend fun request(")
        assertTrue(ordered(request,
            "val dest = ensure(app, nodeHex) ?: return null",
            "val reply = ConnectionStateManager.appLinkRequest(dest, \"rfed\", \"link\", path, payload)",
            "val answer = (reply as? ConnectionStateManager.AppLinkReply.Answered)?.bytes",
            "if (answer != null) RfedBackup.heard(app, nodeHex)",
            "afterReply(app, normal(nodeHex), dest, path, reply)",
            "closeIfIdle(nodeHex, dest)",
            "return answer",
        ))
        assertFalse("the request is not sent again", request.substringAfter("afterReply(").contains("appLinkRequest("))

        val after = member(link, "private suspend fun afterReply(")
        assertTrue(ordered(after,
            "is ConnectionStateManager.AppLinkReply.Answered -> if (relink.answered(node, reply.generation))",
            "is ConnectionStateManager.AppLinkReply.Unanswered ->",
            "withContext(Dispatchers.IO) { unanswered(app, node, dest, path, reply.generation) }",
            "ConnectionStateManager.AppLinkReply.Failed -> Unit",
        ))
    }

    @Test
    fun theRelinkClosesHomesLinkAndLinksHomeAgainOnTheEventWithNoClockOfItsOwn() {
        val link = src("service/RfedLink.kt")
        val unanswered = member(link, "private suspend fun unanswered(")
        assertTrue(ordered(unanswered,
            "val home = RfedBackup.home(app)",
            "val homeInUse = RfedBackup.nodeInUse(app) == home",
            "synchronized(relinkGate) {",
            "relink.unanswered(",
            "current = ConnectionStateManager.appLinkEndCount(dest)",
            "up = ConnectionStateManager.appLinkStatus(dest) == RetichatBridge.AppLinkStatus.ACTIVE",
            "helloWaits = helloUnanswered(node)",
            "if (it == HomeRelink.Decision.RELINK) {",
            "ConnectionStateManager.closeAppLink(dest)",
            "relink.relinked(node, ConnectionStateManager.appLinkEndCount(dest))",
            "HomeRelink.Decision.RELINK -> {",
            "ensure(app, node)",
        ))
        // The link is opened again by ensure(), as for any request: the same
        // setup and hello (RfedLink.setUp, helloSet), nothing of the backup's.
        assertFalse(unanswered.contains("RfedHello.say(") || unanswered.contains("drop(") || unanswered.contains("RfedBackup.collect("))
        val relink = src("service/HomeRelink.kt")
        for (clock in listOf("delay(", "withTimeout", "Timer(", "postDelayed", "schedule", "Thread.sleep", "while (true)")) {
            assertFalse(clock, unanswered.contains(clock) || relink.contains(clock) || member(link, "private suspend fun afterReply(").contains(clock))
        }
        // A stop forgets the mark.
        assertTrue(member(link, "fun reset() {").contains("relink.reset()"))
    }

    @Test
    fun theRelinksCloseNeverEndsAHelloWaitingAtHome() {
        val link = src("service/RfedLink.kt")
        // A hello's wait counts the link's ends under the same gate as the
        // relink's look and close: the close is an end before the wait, or
        // none of it, so linkEnded never answers it null for it.
        val expect = member(link, "internal fun expectHello(")
        assertTrue(ordered(expect,
            "return synchronized(relinkGate) {",
            "val wait = HelloWait(ConnectionStateManager.appLinkEndCount(dest))",
            "synchronized(helloWaits) { helloWaits.getOrPut(node) { mutableListOf() }.add(wait) }",
        ))
        assertTrue(member(link, "private fun helloUnanswered(").contains("helloWaits[node].orEmpty().any { !it.answer.isCompleted }"))
        // The close is NONE, which the offline use of a Distro Address does not take for RFed unreachable.
        assertEquals(null, DistroOfflineRules.reached(RetichatBridge.AppLinkStatus.NONE))
    }

    @Test
    fun aFastRoutesRequestNamesItsLinkAndOnlyItsDeadlineMakesItUnanswered() {
        val csm = src("service/ConnectionStateManager.kt")
        val request = member(csm, "suspend fun appLinkRequest(")
        assertTrue(ordered(request,
            "return@withContext slowRouteSend(rh, destHash, app, aspectsCsv, path, payload)",
            "if (!awaitAppLinkActive(destHash, timeoutMs = 5_000L)) return@withContext AppLinkReply.Failed",
            "val generation = appLinkEndCount(destHash)",
            "RetichatBridge.appLinkRequestAsync(",
            "rh, destHash, path, payload, /* timeoutSecs = */ 5.0,",
            "cont.resume(replyOf(status, bytes, generation))",
            "if (!ok) cont.resume(AppLinkReply.Failed)",
        ))
        val slow = member(csm, "private suspend fun slowRouteSend(")
        assertTrue(ordered(slow,
            "if (!awaitAppLinkSettled(destHash)) return@withLock AppLinkReply.Failed",
            "val generation = appLinkEndCount(destHash)",
            "rh, destHash, path, payload, /* timeoutSecs = none */ 0.0,",
            "cont.resume(replyOf(status, bytes, generation, deadline = false))",
        ))
        // Its other callers keep the bytes, or null, as before.
        assertTrue(member(csm, "suspend fun appLinkSend(")
            .contains("(appLinkRequest(destHash, app, aspectsCsv, path, payload) as? AppLinkReply.Answered)?.bytes"))
    }
}
