package com.newendian.retichat.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * This device's own wake address, so RFed can wake it over the mesh (James,
 * 2026-10-23: "have rfed send the notify ping directly to the requesting
 * device as well. Then RTNode would be able to push those notifications to
 * wake Retichat at low power"). RFed-spec-next `RFed.md` §6.5: with a mesh
 * radio set up, or over a low data rate connection to its node, the device
 * hosts `rfed.notify` under its alias and registers a relay with no bridge; a
 * wake is one packet encrypted to the alias (§6.3),
 * which app-links opens (`rfed_app::open_wake`) to flat JSON. Port of
 * Retichat-ios/tests/MeshWakeTests.swift.
 *
 * The rules are pure; the JNI, the registrar and the stack are asserted on
 * their source, as OnlineInterfaceCountContractTest does: the .so is not
 * loaded in a JVM test, and org.json is android.jar's stub here, which is why
 * MeshWake reads the opened wake itself.
 */
class MeshWakeTest {

    // ── The rules ───────────────────────────────────────────────────────

    @Test
    fun wantedOnlyWithABluetoothRadio() {
        assertFalse("no Bluetooth radio: no wake address of its own (FCM only)", MeshWake.wanted(savedRNode = false, rtnodeSwitchOn = false))
        assertTrue("an enabled saved RNode: hosted", MeshWake.wanted(savedRNode = true, rtnodeSwitchOn = false))
        assertTrue("the Nearby RTNode switch on: hosted", MeshWake.wanted(savedRNode = false, rtnodeSwitchOn = true))
        assertTrue("and with both", MeshWake.wanted(savedRNode = true, rtnodeSwitchOn = true))
    }

    private fun hash(byte: Int, size: Int = 16) = ByteArray(size) { byte.toByte() }
    private fun hex(byte: Int, size: Int = 16) = "%02x".format(byte).repeat(size)

    private val node = hash(0x11)
    private val message = hash(0x44, 32)
    private val channel = hash(0x33)

    /** A wake as app-links' `wake_json` writes it (serde_json: keys sorted, no spaces). */
    private fun opened(node: String?, message: String, channel: String?, namesHome: Boolean): String {
        fun s(v: String?) = if (v == null) "null" else "\"$v\""
        return "{\"channel\":${s(channel)},\"message\":${s(message)},\"names_home\":$namesHome,\"node\":${s(node)},\"ok\":true}"
    }

    @Test
    fun readsTheWakeTheAliasOpened() {
        // §6.3: [node, message, channel or nil].
        val lxmf = opened(hex(0x11), hex(0x44, 32), null, namesHome = true)
        assertEquals(
            "an LXMF wake (for the device or its Distro): the node and the message, no channel",
            MeshWake.Wake(node, message = message, namesHome = true), MeshWake.parse(lxmf),
        )

        val post = opened(hex(0x11), hex(0x44, 32), hex(0x33), namesHome = true)
        assertEquals("a post's wake names its channel", MeshWake.Wake(node, message, channel, namesHome = true), MeshWake.parse(post))

        val reordered = "{ \"ok\": true, \"node\": \"${hex(0x11)}\", \"names_home\": true,\n" +
            "  \"message\": \"${hex(0x44, 32)}\", \"channel\": \"${hex(0x33)}\" }"
        assertEquals("keys in any order, with spaces", MeshWake.parse(post), MeshWake.parse(reordered))
    }

    /** §6.3: the device acts only on a wake from its home or backup node; app-links says which (`names_home`). */
    @Test
    fun aWakeSaysWhetherItNamesHome() {
        val elsewhere = MeshWake.parse(opened(hex(0x11), hex(0x44, 32), null, namesHome = false))
        assertTrue("a wake from another node opens, and says so", elsewhere != null && !elsewhere.namesHome)
        val unsaid = MeshWake.parse("{\"ok\":true,\"node\":\"${hex(0x11)}\",\"message\":\"${hex(0x44, 32)}\"}")
        assertTrue("one that does not say is not taken for home", unsaid != null && !unsaid.namesHome)
    }

    @Test
    fun dropsAnythingElse() {
        assertNull("one the alias did not open: dropped", MeshWake.parse("{\"ok\":false}"))
        assertNull("no node: dropped", MeshWake.parse(opened(null, hex(0x44, 32), null, namesHome = true)))
        assertNull("a node that is not 16 bytes: dropped", MeshWake.parse(opened(hex(0x11, 8), hex(0x44, 32), null, namesHome = true)))
        assertNull("a node that is not hex: dropped", MeshWake.parse(opened("zz".repeat(16), hex(0x44, 32), null, namesHome = true)))
        assertNull("a node of odd length: dropped", MeshWake.parse(opened(hex(0x11) + "1", hex(0x44, 32), null, namesHome = true)))
        assertNull("empty: dropped", MeshWake.parse(""))
        assertNull("not JSON: dropped", MeshWake.parse("not a wake"))

        val shortChannel = MeshWake.parse(opened(hex(0x11), hex(0x44, 32), hex(0x33, 8), namesHome = true))
        assertTrue("a channel that is not 16 bytes is left out, and the wake goes on", shortChannel != null && shortChannel.channel == null)
    }

    // ── The source ──────────────────────────────────────────────────────

    private fun source(path: String) = File(path).readText()

    /** From [marker] up to the next function at the same depth (or the end). */
    private fun member(text: String, marker: String): String {
        val start = text.indexOf(marker)
        if (start < 0) return ""
        val rest = text.substring(start + marker.length)
        val ends = listOf("\n    fun ", "\n    private fun ", "\n    private suspend fun ", "\n    suspend fun ",
            "\n    internal fun ", "\n    /**", "\n#[no_mangle]", "\n#[cfg(test)]", "\n}\n")
            .map { rest.indexOf(it) }.filter { it >= 0 }
        return rest.substring(0, ends.minOrNull() ?: rest.length)
    }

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
    fun theJniHostsTheWakeAddressAndHandsOnEachWake() {
        val rust = source("../rust/retichat-jni/src/rfed.rs")
        val bridge = source("src/main/kotlin/com/newendian/retichat/bridge/RetichatBridge.kt")
        val protocol = source("src/main/kotlin/com/newendian/retichat/service/RfedProtocol.kt")

        // app-links hosts rfed.notify under the alias, proving every packet (§6.5).
        val host = member(rust, "fn Java_com_newendian_retichat_bridge_RetichatBridge_nativeRfedHostWake(")
        assertTrue(
            "hosted under the alias, each wake opened for the home addresses and handed to the callback",
            ordered(host, listOf("identity(alias)", "json_callback(&env, &callback)", "rfed_app::host_wake(&alias, addresses(&env, &home), on_wake)")),
        )
        assertTrue("the callback is onJson(String)", member(rust, "fn json_callback(").contains("\"onJson\", \"(Ljava/lang/String;)V\""))
        assertTrue(
            "a wake through a bridge is opened the same way (§6.3)",
            member(rust, "fn Java_com_newendian_retichat_bridge_RetichatBridge_nativeRfedOpenWake(")
                .contains("rfed_app::open_wake(&alias, &jbytes_to_vec(&env, &encrypted), &addresses(&env, &home))"),
        )
        val announce = member(rust, "fn Java_com_newendian_retichat_bridge_RetichatBridge_nativeRfedAnnounceWake(")
        assertTrue("announced with no app_data", announce.contains("AppLinks::announce_held(&address, None, &names)"))
        assertTrue("on every interface up when none is named", announce.contains("Transport::online_interface_names()"))

        assertTrue(bridge.contains("external fun nativeRfedHostWake(alias: Long, home: ByteArray, callback: RfedJsonCallback): Int"))
        assertTrue(bridge.contains("fun interface RfedJsonCallback {\n    fun onJson(json: String)"))
        assertTrue(
            "the home addresses go as one array of 16-byte addresses",
            protocol.contains("RetichatBridge.nativeRfedHostWake(alias, home.fold(ByteArray(0)) { a, b -> a + b }, RfedJsonCallback { onWake(it) }) == 0"),
        )
        val proguard = source("proguard-rules.pro")
        assertTrue("the callback survives R8", proguard.contains("-keep interface com.newendian.retichat.bridge.RfedJsonCallback { *; }"))
    }

    @Test
    fun theRegistrarHostsTheWakeAddressAndRegistersItsRelayWithNoBridge() {
        val registrar = source("src/main/kotlin/com/newendian/retichat/service/RfedNotifyRegistrar.kt")

        val host = member(registrar, "fun hostWake(app: RetichatApp, onWake: (String) -> Unit) {")
        assertTrue("once a run, under the alias", host.contains("if (hostedWake != null || alias == 0L) return"))
        assertTrue(
            "hosted for the home node, then announced when it has not been in the last day (§6.5)",
            ordered(host, listOf("RfedProtocol.hostWake(alias, home, onWake)", "hostedWake = wakeAddress()", "24 * 3600 * 1000L", "RfedProtocol.announceWake(alias, null)")),
        )
        assertTrue(
            "its relay with no bridge goes at once when the hello is in and does not list it",
            host.contains("if (!listed(hello, wake, null)) scope.launch { registerRelay(app, node, null) }"),
        )
        assertTrue(
            "the hello's list 3 has [wake address, nil] only while it is hosted",
            member(registrar, "fun relays(context: Context): JSONArray {")
                .contains("if (hostedWake != null) rows.put(JSONArray().put(wake).put(org.json.JSONObject.NULL))"),
        )
        assertTrue(
            "a relay is registered by the alias's public key and its bridge (§6.2)",
            member(registrar, "private suspend fun registerRelay(")
                .contains("mapOf(\"path\" to \"/notify/register\", \"alias_key\" to aliasKey.toHex(), \"bridge\" to bridge?.toHex())"),
        )
        assertTrue(
            "and removed by its wake address and bridge",
            member(registrar, "suspend fun atHello(")
                .contains("mapOf(\"path\" to \"/notify/unregister\", \"wake_address\" to wake, \"bridge\" to bridge)"),
        )
        assertTrue("the stack's stop takes the hosted address with it", member(registrar, "fun onStackStopped() {").contains("hostedWake = null"))
    }

    /** §6.2: there is no relay for a channel; "wake me for this channel" is the flag on the subscription (§4.1). */
    @Test
    fun channelWakesFollowThePushToggle() {
        val client = source("src/main/kotlin/com/newendian/retichat/service/RfedChannelClient.kt")
        assertTrue(
            "the toggle saves the setting and subscribes again",
            ordered(member(client, "suspend fun enableChannelPush("), listOf("setChannelPushEnabled(appContext, channelHashHex, true)", "setWakeFlag(channelHashHex)")) &&
                ordered(member(client, "suspend fun disableChannelPush("), listOf("setChannelPushEnabled(appContext, channelHashHex, false)", "setWakeFlag(channelHashHex)")),
        )
        assertTrue("setWakeFlag subscribes", member(client, "private suspend fun setWakeFlag(").contains("subscribeOnServer(channelHashBytes, rfedNode, identityHandle)"))
        val subscribe = member(client, "private suspend fun subscribeOnServer(")
        assertTrue(
            "with the push setting as the wake flag",
            ordered(subscribe, listOf("val wake = UserPreferences.isChannelPushEnabled(appContext, channelHex)",
                "mapOf(\"path\" to \"/channel/subscribe\", \"channel\" to channelHex, \"wake\" to wake)")),
        )
    }

    @Test
    fun theStackHostsItWithABluetoothRadioOrOverALowDataRateConnection() {
        val stack = source("src/main/kotlin/com/newendian/retichat/service/StackRuntime.kt")

        val bootstrap = member(stack, "private suspend fun bootstrap(")
        assertTrue(
            "hosted after the lxmf.delivery publish and the alias, before the RTNode starts (its up-edge announces it)",
            ordered(bootstrap, listOf("transportPublishDestination(selfDestHash", "RfedNotifyRegistrar.loadAlias(app)",
                "setUpMeshWake(app, withChannels = false)", "RTNodeBluetooth.start(")),
        )
        val setUp = member(stack, "private suspend fun setUpMeshWake(")
        assertTrue(
            "only with a Bluetooth radio configured",
            setUp.contains("MeshWake.wanted(") && setUp.contains("rtnodeSwitchOn = UserPreferences.isRtnodeBluetoothEnabled(app)"),
        )
        assertTrue(
            "with none it hosts none (the home node's hello removes the relay it still lists)",
            ordered(setUp, listOf("if (!wanted) return", "hostWake(app)")),
        )
        assertTrue(
            "each wake it hosts goes to onMeshWake",
            member(stack, "fun hostWake(app: RetichatApp) {").contains("RfedNotifyRegistrar.hostWake(app) { opened -> onMeshWake(app, opened) }"),
        )
        // §6.5: also when the first link of a start to the home node came up over
        // a low data rate connection (the round trip Reticulum measured, over 1 s).
        val link = source("src/main/kotlin/com/newendian/retichat/service/RfedLink.kt")
        assertTrue(
            "judged once a start, at the first ACTIVE link of the node in use (home, or the backup while it is activated, §7.3)",
            ordered(member(link, "private fun judgeConnection("), listOf(
                "if (node != RfedBackup.nodeInUse(app)) return",
                "if (!connectionJudged.compareAndSet(false, true)) return",
                "val slow = RetichatBridge.appLinkRouteSpeed(dest) == RetichatBridge.RouteSpeed.SLOW",
                "if (slow) StackRuntime.hostWake(app)",
            )),
        )
        assertTrue(member(link, "private fun onActive(").contains("judgeConnection(app, node)"))
        assertTrue("each start judges again", member(link, "fun reset() {").contains("connectionJudged.set(false)"))

        val apply = member(stack, "suspend fun applyRtnodeBluetoothSetting(")
        assertTrue(
            "the switch applied on: hosted before Bluetooth starts",
            ordered(apply, listOf("setUpMeshWake(app, withChannels = true)", "RTNodeBluetooth.start(")),
        )
        assertTrue(
            "the switch applied off: Bluetooth stops first",
            ordered(apply, listOf("RTNodeBluetooth.stop()", "setUpMeshWake(app, withChannels = true)")),
        )

        val stop = member(stack, "private fun shutdownNow(")
        assertTrue(
            "the wake address goes before the stack shuts down",
            ordered(stop, listOf("RTNodeBluetooth.stop()", "RfedNotifyRegistrar.onStackStopped()", "RetichatBridge.shutdown()")),
        )
    }

    @Test
    fun aWakeForThisDeviceCollectsAsOnIos() {
        val stack = source("src/main/kotlin/com/newendian/retichat/service/StackRuntime.kt")
        val sync = source("src/main/kotlin/com/newendian/retichat/service/PropagationSync.kt")

        val wake = member(stack, "private fun onMeshWake(")
        assertTrue(
            "opened; one the alias did not open or naming another node than home or the backup is ignored (§6.3, §7.3); " +
                "any other collects at the node it names, a channel wake for a joined channel",
            ordered(wake, listOf("MeshWake.parse(opened)", "val named = wake?.let { RfedBackup.nodeNamed(app, it.node) }",
                "wake == null ->", "named == null ->", "RfedCollect.request(app, \"a wake for message", "node = named",
                "not joined here: ignored", "RfedCollect.request(app, \"a wake for channel", "node = named")),
        )
        // Staging, 2026-11-05: over LoRa WakeWorker's 25 s budget ran out on
        // its pull of every channel, and the propagation sync never ran.
        assertTrue("collected on the running stack, not WakeWorker", !wake.contains("WakeWorker.enqueue("))
        assertTrue("over a slow route the sync has no deadline of ours",
            sync.contains("while (slow || System.currentTimeMillis() < deadline)"))
        assertTrue("RFed's slow route counts while the propagation node's is unmeasured",
            sync.contains("(rfedDest != null && RetichatBridge.appLinkRouteSpeed(rfedDest) == RetichatBridge.RouteSpeed.SLOW)"))
    }
}
