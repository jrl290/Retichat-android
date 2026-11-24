package com.newendian.retichat.service

import com.newendian.retichat.service.DistroCodec.toHex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DistroCodecTest {
    private val hex = (0 until 64).joinToString("") { "%02x".format(it) }

    @Test
    fun parsesEveryAcceptedKeyForm() {
        val expected = hex
        assertEquals(expected, DistroCodec.parsePrivateKey(hex)!!.toHex())
        assertEquals(expected, DistroCodec.parsePrivateKey("  ${hex.uppercase()}\n")!!.toHex())
        assertEquals(expected, DistroCodec.parsePrivateKey("rfed-distro-private-key://$hex")!!.toHex())
        assertEquals(expected, DistroCodec.parsePrivateKey("RFED-DISTRO-ID://$hex/")!!.toHex())
    }

    @Test
    fun rejectsWrongLengthOrJunk() {
        assertNull(DistroCodec.parsePrivateKey(hex.dropLast(2)))
        assertNull(DistroCodec.parsePrivateKey("lxma://$hex"))
        assertNull(DistroCodec.parsePrivateKey("zz" + hex.drop(2)))
        assertNull(DistroCodec.parsePrivateKey(""))
    }

    @Test
    fun exportUriRoundTrips() {
        val key = DistroCodec.hexToBytes(hex)!!
        val uri = DistroCodec.exportUri(key)
        assertTrue(uri.startsWith("rfed-distro-private-key://"))
        assertEquals(hex, DistroCodec.parsePrivateKey(uri)!!.toHex())
    }

    // RFed's answers and pull pages are app-links' to read since RFed's standard,
    // version 3 (RfedProtocol.accepted and .page; RfedLinkTest): today's `true` /
    // `[true, nil]` answers and `[[[hash, blob], ...], more]` page are no longer read here.

    @Test
    fun seenListIsCappedAndDeduped() {
        var seen = emptyList<String>()
        repeat(600) { seen = DistroCodec.appendSeen(seen, "k$it", cap = 500) }
        assertEquals(500, seen.size)
        assertEquals("k100", seen.first())
        assertEquals(seen, DistroCodec.appendSeen(seen, "k599", cap = 500))
        assertNotNull(DistroCodec.messageId("ab", 1.5, "hi"))
        assertEquals(32, DistroCodec.messageId("ab", 1.5, "hi").length)
    }
}
