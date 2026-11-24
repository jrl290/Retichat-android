package com.newendian.retichat.service

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

/**
 * This device's own wake address, so RFed can wake it over the mesh as well
 * as through FCM (James, 2026-10-23: "have rfed send the notify ping directly
 * to the requesting device as well. Then RTNode would be able to push those
 * notifications to wake Retichat at low power").
 *
 * RFed-spec-next `RFed.md` §6.5: with a mesh radio set up (a saved, enabled
 * RNode or the Nearby RTNode switch on) the device hosts its wake address,
 * `rfed.notify` under its alias ([RfedNotifyRegistrar]), and registers a relay
 * with no bridge. A wake reaches it as one packet, encrypted to the alias,
 * over whatever reaches the device: through a Bluetooth RTNode that is the
 * mesh, with no internet, where FCM cannot reach the phone. The app collects
 * as for an FCM wake. Over Wi-Fi or mobile data FCM already wakes the app,
 * and the device hosts no wake address then.
 *
 * A wake as the alias opens it (app-links `rfed_app::open_wake`) is flat
 * JSON: `{"ok", "node", "message", "channel", "names_home"}`. Pure (no JNI,
 * no Android), so MeshWakeTest can check it. The iOS app has the same
 * (MeshWake.swift).
 */
object MeshWake {
    const val TAG = "MeshWake"

    /** Whether the device hosts its own wake address and registers its relay with RFed. */
    fun wanted(savedRNode: Boolean, rtnodeSwitchOn: Boolean): Boolean =
        savedRNode || rtnodeSwitchOn

    /**
     * What a wake says (§6.3): the node that woke, the message, the channel
     * for a channel's post, and whether the node is this device's home or
     * backup node, the only wakes it acts on.
     */
    class Wake(
        val node: ByteArray,
        val message: ByteArray? = null,
        val channel: ByteArray? = null,
        val namesHome: Boolean = false,
    ) {
        override fun equals(other: Any?): Boolean =
            other is Wake && node.contentEquals(other.node) && message.contentEquals(other.message) &&
                channel.contentEquals(other.channel) && namesHome == other.namesHome

        override fun hashCode(): Int =
            listOf(node, message, channel).fold(if (namesHome) 1 else 0) { h, b -> 31 * h + b.contentHashCode() }
    }

    /** The wake in [opened], the JSON open_wake gives: null for one that did not open, as for a packet that is no wake. */
    fun parse(opened: String): Wake? {
        if (value(opened, "ok") != "true") return null
        val node = value(opened, "node")?.let(::hex)?.takeIf { it.size == 16 } ?: return null
        val message = value(opened, "message")?.let(::hex)
        val channel = value(opened, "channel")?.let(::hex)?.takeIf { it.size == 16 }
        return Wake(node, message, channel, value(opened, "names_home") == "true")
    }

    /** The value of [key] in flat JSON: a string's text, or true, false; null for null or none. */
    private fun value(json: String, key: String): String? {
        val m = Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*(\"([^\"]*)\"|true|false|null)").find(json) ?: return null
        return when (val raw = m.groupValues[1]) {
            "null" -> null
            "true", "false" -> raw
            else -> m.groupValues[2]
        }
    }

    private fun hex(text: String): ByteArray? {
        if (text.length % 2 != 0) return null
        return runCatching { ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() } }.getOrNull()
    }
}
