package com.newendian.retichat.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * After a fresh link, the device pulls what rfed deferred while its previous
 * link was dead, as the web does after its binding (staging, 2026-10-06: a
 * sibling's channel leave, pushed in the seconds before the re-open, never
 * arrived). Since RFed's standard, version 3, no stream is opened for it: the
 * hello on each new link (RFed-spec-next RFed.md §3.1, §3.2) lists what waits,
 * and its run pulls the Distro's queue when Distro messages wait. Checked in
 * the source, as the other contract tests here are.
 */
class PropagationStreamPullTest {
    private fun src(name: String) = File("src/main/kotlin/com/newendian/retichat/service/$name").readText()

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
    fun aFreshLinksHelloIsFollowedByThePullOfWhatWaits() {
        val link = src("RfedLink.kt")
        val ensure = link.substringAfter("suspend fun ensure(").substringBefore("    /**")
        assertTrue("the hello is set before each new link opens", ensure.contains("if (!applyHello(app, node, dest)) {"))
        assertTrue(
            "and its answer taken",
            link.substringAfter("private fun applyHello(").substringBefore("    /**").contains("{ json -> heardHello(app, node, json, wanted) }") &&
                link.substringAfter("private fun heardHello(").substringBefore("    /**").contains("scope.launch { helloAnswered(app, node, answer, waits, said) }"),
        )
        val answered = link.substringAfter("private suspend fun helloAnswered(").substringBefore("    /**")
        assertTrue("an accepted hello's answer is run", ordered(answered, "hellos[node] = answer", "RfedHello.take(app, node, answer, waits.map { it.ran }, said)"))
        val run = src("RfedHello.kt").substringAfter("private suspend fun run(")
        assertTrue(
            "the Distro's queue is pulled when the answer says it waits (not at the backup kept in step, RFed.md §7)",
            run.contains("if (pulls && first.pullDistros) {\n            val pulled = RfedDistroClient.pull(app, node)"),
        )
        assertFalse("no stream is opened", src("PropagationStream.kt").contains("\"/propagation/stream/open\""))
    }
}
