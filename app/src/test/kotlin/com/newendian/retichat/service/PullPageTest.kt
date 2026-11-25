package com.newendian.retichat.service

import com.newendian.retichat.bridge.MiniJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * The 2026-10-09 crash: one malformed distro blob in a `/rfed/pull` page threw
 * out of RfedDistroClient.handleBlob, out of the pull loop and out of an
 * unguarded launch, killing the app, and RFed had already drained the page,
 * so the blobs after it were lost. A stranger who knows a distro's address
 * could do it to every Android device of the distro, again and again. The
 * page is `/distro/pull`'s now (RFed-spec-next RFed.md §5.4), read by
 * app-links, and RFed still drains it as it serves it.
 *
 * The handler below makes handleBlob's two required reads, `getString
 * ("source_hash")` and `getDouble("timestamp")`, on unwrap JSON. org.json is
 * a stub in JVM tests, so the JSON is read with MiniJson; a JSON null
 * timestamp is what a msgpack NaN becomes (serde_json writes non-finite
 * floats as null), and reading it throws as getDouble throws.
 */
class PullPageTest {

    private val distroHash = ByteArray(16) { 0x11 }

    private fun unwrapJson(source: String, timestamp: String) =
        """{"source_hash":"$source","timestamp":$timestamp,"title":"","content":"hi"}"""

    private val good1 = unwrapJson("a47157bd61e038c5a7d32104377877c5", "1790000000.5").toByteArray()
    private val malformed = unwrapJson("d8939c64bc3b5589e5119035addb7486", "null").toByteArray()
    private val good2 = unwrapJson("0123456789abcdef0123456789abcdef", "1790000001.25").toByteArray()

    /**
     * A `/distro/pull` page's items as app-links reads them (RFed-spec-next RFed.md
     * §5.4: `[true, [message, ...], more]`, RfedProtocol.page): each message from its
     * Distro Address, `dest(16) | ...`, paired with its first 16 bytes as pullOutcome
     * pairs them. Here the rest is the unwrap JSON the handler below reads.
     */
    private fun pageItems(blobs: List<ByteArray>): List<Pair<ByteArray, ByteArray>> =
        blobs.map { distroHash + it }.map { it.copyOfRange(0, minOf(16, it.size)) to it }

    /** handleBlob's required reads: a missing or wrong-typed field throws. */
    private fun readRequired(blob: ByteArray): String {
        @Suppress("UNCHECKED_CAST")
        val o = MiniJson.parse(String(blob, 16, blob.size - 16, Charsets.UTF_8)) as Map<String, Any?>
        val source = o["source_hash"] as String
        val timestamp = (o["timestamp"] as Number).toDouble()
        return "$source@$timestamp"
    }

    @Test
    fun aMalformedBlobCostsItselfOnlyAndThePageGoesOn() = runBlocking {
        val pairs = pageItems(listOf(good1, malformed, good2))
        assertEquals(3, pairs.size)

        val handled = mutableListOf<String>()
        val dropped = mutableListOf<Pair<String, Exception>>()
        val count = PullPage.handleEach(pairs, { hash, blob ->
            assertTrue(hash.contentEquals(distroHash))
            handled += readRequired(blob)
        }) { id, e -> dropped += id to e }

        assertEquals(2, count)
        assertEquals(
            listOf("a47157bd61e038c5a7d32104377877c5@1.7900000005E9", "0123456789abcdef0123456789abcdef@1.79000000125E9"),
            handled,
        )
        assertEquals(1, dropped.size)
        assertEquals(PullPage.blobId(distroHash + malformed), dropped[0].first)
        assertEquals(16, dropped[0].first.length)
    }

    @Test
    fun cancellationIsNotABadBlob() = runBlocking {
        val pairs = listOf(good1, good2).map { distroHash to it }
        val handled = mutableListOf<ByteArray>()
        try {
            PullPage.handleEach(pairs, { _, blob ->
                if (blob === good1) throw CancellationException("stack stopping")
                handled += blob
            }) { _, _ -> fail("a cancellation was reported as a dropped blob") }
            fail("the cancellation was swallowed")
        } catch (_: CancellationException) {
        }
        assertTrue(handled.isEmpty())
    }

    @Test
    fun blobIdIsStableAndDistinguishesBlobs() {
        assertEquals(PullPage.blobId(good1), PullPage.blobId(good1.copyOf()))
        assertFalse(PullPage.blobId(good1) == PullPage.blobId(good2))
    }

    // ── Wiring: checked in the source, as the other contract tests here are ──

    private fun src(path: String) = File("src/main/kotlin/com/newendian/retichat/$path").readText()

    private fun between(source: String, from: String, to: String): String {
        val start = source.indexOf(from)
        assertTrue("$from not found", start >= 0)
        val end = source.indexOf(to, start + from.length)
        assertTrue("$to not found after $from", end > start)
        return source.substring(start, end)
    }

    @Test
    fun bothPullLoopsHandleTheirPageBlobByBlob() {
        val distroPull = between(src("service/RfedDistroClient.kt"), "suspend fun pull(", "suspend fun handleBlob(")
        assertTrue(distroPull.contains("PullPage.handleEach(pairs, { _, blob -> handleBlob(context, blob) })"))
        assertFalse(distroPull.contains("for ((_, blob) in pairs)"))
        val channelPull = between(src("service/RfedChannelClient.kt"), "suspend fun pullDeferred(", "// ── Inbound blob dispatch")
        assertTrue(channelPull.contains("PullPage.handleEach(pairs, { channelHashBytes, blob -> dispatchBlob(channelHashBytes.toHex(), blob) })"))
        assertFalse(channelPull.contains("for ((channelHashBytes, blob) in pairs)"))
    }

    @Test
    fun theScopesThatHandleReceivedContentLogWhatEscapes() {
        for ((path, decl) in listOf(
            "service/RfedDistroClient.kt" to "private val scope = CoroutineScope(",
            // A fresh link's ACTIVE edge and its hello's answer (RFed-spec-next RFed.md §3.1).
            "service/RfedLink.kt" to "private val scope = CoroutineScope(",
            // What follows the hello: the Distro's queue, LXMF and the channels pulled (§3.2).
            "service/RfedHello.kt" to "private val scope = CoroutineScope(",
            // The backup's runs: in step, the switch over and back, a node given up (§7).
            "service/RfedBackup.kt" to "private val scope = CoroutineScope(",
            // The repository's and the channel client's scope.
            "RetichatApp.kt" to "val applicationScope = CoroutineScope(",
        )) {
            val line = src(path).substringAfter(decl, "").substringBefore("\n")
            assertTrue("$path: $decl has no handler", line.contains("logEscapedExceptions(TAG)"))
        }
        // rfed.link's ACTIVE edge and the hello's answer run on those scopes.
        val link = src("service/RfedLink.kt")
        val ensure = between(link, "suspend fun ensure(", "    /**")
        assertTrue(between(link, "private fun heardHello(", "    /**").contains("scope.launch { helloAnswered(app, node, answer, waits, said) }"))
        assertTrue(ensure.contains("scope.launch { onActive(app, node) }"))
        assertTrue(between(src("service/RfedHello.kt"), "fun take(", "    /**").contains("scope.launch {"))
    }
}
