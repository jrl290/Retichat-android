package com.newendian.retichat.service

import com.newendian.retichat.bridge.RetichatBridge
import com.newendian.retichat.data.db.entity.ChannelEntity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class ConnectionStateManagerTest {
    private fun sourceFile(relativePath: String): String =
        File(relativePath).readText()

    @Test
    fun persistentRequestAlwaysUpgradesToHeldLink() {
        assertEquals(
            ConnectionStateManager.RequestOpenMode.PERSISTENT,
            ConnectionStateManager.requestOpenMode(
                usePersistentLink = true,
                currentStatus = RetichatBridge.AppLinkStatus.ACTIVE,
            ),
        )
    }

    @Test
    fun nonPersistentActiveRequestDoesNotReopen() {
        assertEquals(
            ConnectionStateManager.RequestOpenMode.NONE,
            ConnectionStateManager.requestOpenMode(
                usePersistentLink = false,
                currentStatus = RetichatBridge.AppLinkStatus.ACTIVE,
            ),
        )
    }

    @Test
    fun nonPersistentInactiveRequestOpensEphemeralLink() {
        assertEquals(
            ConnectionStateManager.RequestOpenMode.EPHEMERAL,
            ConnectionStateManager.requestOpenMode(
                usePersistentLink = false,
                currentStatus = RetichatBridge.AppLinkStatus.PATH_REQUESTED,
            ),
        )
    }

    @Test
    fun channelPullDoesNotPreferPersistentAppLinks() {
        assertFalse(ConnectionStateManager.prefersPersistentAppLink("rfed", "channel.pull"))
    }

    @Test
    fun openingAChannelHoldsItsNodesLinkWithNoStreamOfItsOwn() {
        // RFed-spec-next RFed.md §3.2, §3.4: the hello makes the held link this
        // device's at the node, which pushes every channel subscribed there on
        // it. The per-channel stream (`/channel/stream/open` with the opened
        // channels as its filter) is gone: opening a channel only sees that its
        // node's link is held, where this device holds one.
        val channelClient = sourceFile("src/main/kotlin/com/newendian/retichat/service/RfedChannelClient.kt")
        val opened = channelClient.substringAfter("suspend fun markChannelOpenedForStreaming(").substringBefore("    // ──")
        assertTrue(opened.contains("reconfigureChannelStreams()"))
        val reconfigure = channelClient.substringAfter("private suspend fun reconfigureChannelStreams()").substringBefore("    // ──")
        assertTrue(reconfigure.contains("if (RfedLink.holdsNoLink(node)) continue"))
        assertTrue(reconfigure.contains("RfedLink.ensure(app, node)"))
        assertFalse(channelClient.contains("\"/channel/stream/open\""))
    }

    @Test
    fun pullStateIsScopedPerChannel() {
        val first = ChannelEntity(id = "aa", channelName = "a", rfedNodeIdentityHashHex = "node1")
        val second = ChannelEntity(id = "bb", channelName = "b", rfedNodeIdentityHashHex = "node1")

        assertEquals("aa", RfedChannelClient.pullStateKey(first))
        assertEquals("bb", RfedChannelClient.pullStateKey(second))
        assertEquals("AA and aa are one channel's pull", RfedChannelClient.pullStateKey(first.copy(id = "AA")), RfedChannelClient.pullStateKey(first))
    }

    @Test
    fun androidChannelPullGoesOnRfedLinkWithForegroundHooks() {
        val channelClient = sourceFile("src/main/kotlin/com/newendian/retichat/service/RfedChannelClient.kt")
        val conversation = sourceFile("src/main/kotlin/com/newendian/retichat/ui/conversation/ConversationScreen.kt")
        val app = sourceFile("src/main/kotlin/com/newendian/retichat/RetichatApp.kt")
        val stackRuntime = sourceFile("src/main/kotlin/com/newendian/retichat/service/StackRuntime.kt")

        // RFed-spec-next RFed.md §4.4: `/channel/pull` {channel}, the request app-links makes.
        assertTrue(channelClient.contains("RfedProtocol.request(mapOf(\"path\" to \"/channel/pull\", \"channel\" to channelHashBytes.toHex()))"))
        assertTrue(channelClient.contains("RfedLink.request(app, rfedNode, \"/channel/pull\", request)"))
        assertFalse(channelClient.contains("listOf(\"channel\", \"pull\")"))

        assertTrue(conversation.contains("retainRfedLinkMonitor()"))
        assertTrue(conversation.contains("rfedLinkGeneration.collectAsState()"))
        assertTrue(conversation.contains("LifecycleEventObserver"))
        assertTrue(conversation.contains("pullDeferred(ch)"))

        assertTrue(app.contains("triggerForegroundPropagationPull()"))
        assertTrue(app.contains("onStackReadyWhileForeground()"))
        assertTrue(app.contains("PropagationSync.runOnce(this@RetichatApp)"))
        assertTrue(stackRuntime.contains("RetichatApp)?.onStackReadyWhileForeground()"))
    }

    @Test
    fun aWakeCollectsThroughTheHomeNodesHelloAndItsLxmfGoesOnRfedLink() {
        // RFed-spec-next RFed.md §3.2, §8: a wake no longer reopens a link to
        // the node's lxmf.propagation for its own pull. The hello of the node
        // the wake names (home, or the backup, §7.3) says what waits; LXMF
        // held for this device is fetched at the node in use only, on
        // rfed.link (the carrier), held for the whole sync.
        val wakeWorker = sourceFile("src/main/kotlin/com/newendian/retichat/service/WakeWorker.kt")
        val hello = sourceFile("src/main/kotlin/com/newendian/retichat/service/RfedHello.kt")
        val propagation = sourceFile("src/main/kotlin/com/newendian/retichat/service/PropagationSync.kt")

        assertTrue(wakeWorker.contains("RfedBackup.collect(app, named, \"wake \$id\")"))
        assertFalse(wakeWorker.contains("requireFreshTransport = true"))
        assertTrue(hello.contains("if (pulls && first.fetchLxmf && node == RfedBackup.nodeInUse(app)) {"))
        assertTrue(hello.contains("if (PropagationSync.hasOverride(app) || RfedPropagationCarrier.sync(app, node) != null) {\n                PropagationSync.runOnce(app)"))
        assertTrue(propagation.contains("RfedPropagationCarrier.sync(app, rfedNode)?.contentEquals(nodeHash) == true"))
        assertTrue(propagation.contains("RfedLink.holding(rfedNode) { requestAndFollow(context, routerHandle, identityHandle, nodeHash) }"))
    }
}