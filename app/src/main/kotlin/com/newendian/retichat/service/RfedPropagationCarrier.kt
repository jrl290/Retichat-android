package com.newendian.retichat.service

import android.util.Log
import com.newendian.retichat.RetichatApp
import com.newendian.retichat.bridge.RetichatBridge

/**
 * The router's LXMF propagation on rfed.link (RFed-spec-next `RFed.md` §8):
 * every node of this standard takes LXMF's upload and get as requests on its
 * link, so this device holds one link to the node and none to its
 * `lxmf.propagation`. The carrier itself is app-links' (retichat-jni
 * `rfed_carrier`): it goes on the held link, and the router stamps each upload
 * at the cost the carrier gives, LXMF's cost at the node less its flexibility,
 * read from the node's `lxmf.propagation` announce (§8; 8 at a node of this
 * standard). Until that announce is heard no carrier is set: the path is
 * asked for, and the announce's arrival sets it ([listen]). The iOS app has
 * the same (RfedLink.swift).
 */
object RfedPropagationCarrier {

    private const val TAG = "RfedPropagation"

    /** The `lxmf.propagation` the carrier is set for (hex), and its cost. */
    @Volatile private var carried: String? = null
    @Volatile private var carriedCost: Int? = null
    @Volatile private var listening = false

    /** Whether the router's propagation to [node] (an `lxmf.propagation` hash) goes on rfed.link. */
    fun carries(node: ByteArray): Boolean = carried == node.joinToString("") { "%02x".format(it) }

    /**
     * Set the router's carrier to [nodeHex]'s rfed.link at the cost LXMF's
     * announce there asks, or take it away from a node of an old version; only
     * for the node this device propagates through, the node in use: home
     * (Settings, else the default), or the backup while it is activated
     * (RFed-spec-next RFed.md §7.3). Returns the `lxmf.propagation` hash the
     * carrier reaches: the router uses it while that is its propagation node.
     */
    fun sync(app: RetichatApp, nodeHex: String): ByteArray? {
        listen(app)
        val node = RfedLink.normal(nodeHex)
        // Only the node this device propagates through decides: it also links
        // to the nodes its channels live on, and to its backup in step.
        if (node != RfedBackup.nodeInUse(app)) return null
        val router = StackRuntime.routerHandle
        val identity = RfedProtocol.bytes(node)?.takeIf { it.size == 16 }
        if (router == 0L || identity == null) return null
        val known = RfedProtocol.node(node)
        val cost = known?.takeIf { !(it.heard && !it.usable) }?.lxmfAsks
        if (cost == null && known?.lxmfAsks == null) {
            // LXMF's terms are read from its announce (§8): asked for here, and
            // its arrival calls this again.
            known?.propagation?.let { RetichatBridge.transportRequestPath(it) }
        }
        // Set on every call: a new stack's router has none.
        val set = RfedProtocol.setCarrier(router, if (cost != null) identity else null, maxOf(0, cost ?: 0))
        val was = carried to carriedCost
        carried = if (set && cost != null) known?.propagation?.joinToString("") { "%02x".format(it) } else null
        carriedCost = if (carried != null) cost else null
        if (carried != was.first || carriedCost != was.second) {
            Log.i(TAG, "${node.take(8)}: LXMF propagation " +
                if (carried != null) "on rfed.link, stamped at $cost" else "not carried: LXMF's terms there not heard yet")
            // What the distro outbox owes follows the propagation to its link.
            DistroOutboxRuntime.linkChanged()
        }
        return if (carried != null) known?.propagation else null
    }

    /** Each `lxmf.propagation` announce heard with LXMF's terms syncs the carrier for its node: the event the carrier waits for. */
    private fun listen(app: RetichatApp) {
        if (listening) return
        listening = true
        RfedProtocol.onPropagationHeard { node -> sync(app, node) }
    }
}
