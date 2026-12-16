package com.newendian.retichat.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Reticulum 1.6 nodes drop an announce or a path request without a network stamp and refuse a
 * link request without one. The stack makes all three (Reticulum-rust src/network_stamps.rs,
 * tested there against stock RNS). This is the app's part, checked in the source as it needs
 * the native library to run.
 */
class NetworkStampsWiringTest {
    private val distro = File("src/main/kotlin/com/newendian/retichat/service/RfedDistroClient.kt").readText()

    private fun part(text: String, from: String, to: String): String {
        val start = text.indexOf(from)
        assertTrue("$from is in the source", start >= 0)
        return text.substring(start, text.indexOf(to, start))
    }

    private fun ordered(text: String, vararg parts: String): Boolean {
        var at = 0
        for (part in parts) {
            at = text.indexOf(part, at)
            if (at < 0) return false
            at += part.length
        }
        return true
    }

    @Test
    fun theStackStampsFromItsFirstPacketOn() {
        val init = part(
            File("../rust/retichat-jni/src/lib.rs").readText(),
            "Java_com_newendian_retichat_bridge_RetichatBridge_nativeInit(", "\n}\n",
        )
        assertTrue(ordered(init, "set_stamping(Stamping::All);", "rns::init(&dir, log_level)"))
    }

    @Test
    fun eachNodeIsOwedANewDistroAnnounce() {
        // The one a node holds from an older version has no stamp.
        val preferences = File("src/main/kotlin/com/newendian/retichat/service/UserPreferences.kt").readText()
        assertTrue(preferences.contains("getLong(\"rfed_distro_announced_stamped_\$node\", 0L)"))
        assertTrue(preferences.contains("putLong(\"rfed_distro_announced_stamped_\$node\", at)"))
    }

    @Test
    fun onlyTheDistrosAnnounceWaitsForItsStamp() {
        // What a hello says is worked off in order, the announce before the messages to pull.
        for (caller in listOf("suspend fun atHello(", "suspend fun register(")) {
            val body = part(distro, caller, "\n    }\n")
            assertTrue(caller, body.contains("announceWithoutWaiting(context, at, distro)"))
            assertFalse(caller, body.contains("publishAnnounce("))
        }
        assertTrue(ordered(
            part(distro, "private suspend fun announceWithoutWaiting(", "\n    }\n"),
            "if (!RfedProtocol.distroAnnounceWaits(distro)) return publishAnnounce(context, node, distro)",
            "republishAnnounce(context)",
            "return false",
        ))
    }

    @Test
    fun anAnnounceOfADistroNoLongerHeldIsNotHandedIn() {
        assertTrue(ordered(
            part(distro, "private suspend fun publishAnnounce(", "\n    }\n"),
            "RfedProtocol.distroAnnounce(distro, it, null)",
            "if (DistroManager.identityHandle != distro) {",
            "RfedLink.request(app, node, \"/distro/announce\", payload)",
        ))
    }
}
