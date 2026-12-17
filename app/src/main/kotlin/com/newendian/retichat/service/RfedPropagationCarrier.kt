package com.newendian.retichat.service

import android.util.Log
import com.newendian.retichat.RetichatApp
import com.newendian.retichat.bridge.RetichatBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * The router's LXMF propagation on rfed.link (RFed-spec-next `RFed.md` §8):
 * every node of this standard takes LXMF's upload and get as requests on its
 * link, so this device holds one link to the node and none to its
 * `lxmf.propagation`. The carrier itself is app-links' (retichat-jni
 * `rfed_carrier`): it goes on the held link, and the router stamps each upload
 * at the cost the carrier gives: what the node takes by its
 * `lxmf.propagation` announce, and never less than 23, so that LXMF's nodes
 * hand the message on to one another (§8; app-links `PropagationTerms::stamps`).
 * Until that announce is heard no carrier is set: the path is asked for, and
 * the announce's arrival sets it ([listen]). The iOS app has the same
 * (RfedLink.swift).
 *
 * A hello that lists LXMF held for this device at the node in use while no
 * carrier is set there yet (the backup just activated, whose
 * `lxmf.propagation` announce was not heard yet) owes the fetch
 * ([oweFetch]): the carrier's being set for that node, on the event of that
 * announce, runs it. Until 2026-11-25 the run fetched at once, the router
 * tried a link of its own to the backup's `lxmf.propagation` and failed
 * (0xF1), and nothing fetched again: the message stayed at the backup.
 */
object RfedPropagationCarrier {

    private const val TAG = "RfedPropagation"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + logEscapedExceptions(TAG))

    /** The `lxmf.propagation` the carrier is set for (hex), its cost, and the RFed node it is on. */
    @Volatile private var carried: String? = null
    @Volatile private var carriedCost: Int? = null
    @Volatile private var carriedNode: String? = null
    @Volatile private var listening = false

    /** The one LXMF fetch owed until the carrier is set at its node. */
    private val owed = OwedFetch()

    /** Whether the router's propagation to [node] (an `lxmf.propagation` hash) goes on rfed.link. */
    fun carries(node: ByteArray): Boolean = carried == node.joinToString("") { "%02x".format(it) }

    /**
     * LXMF is held for this device at [nodeHex], the node in use (§3.2,
     * position 5), and the router's carrier is not set there yet: the fetch is
     * owed, and runs when [sync] sets the carrier for that node (the event of
     * its `lxmf.propagation` announce). No timer and no second try: one fetch
     * owed, the last asked for, dropped when the node in use changes.
     */
    fun oweFetch(app: RetichatApp, nodeHex: String) {
        val node = RfedLink.normal(nodeHex)
        owed.owe(node)
        Log.i(TAG, "${node.take(8)}: LXMF held there, and LXMF's terms there not heard yet: the fetch waits for the carrier")
        // Its announce may have set the carrier since the run looked.
        if (carried != null && carriedNode == node) runOwed(app, node)
    }

    /** The node in use changed (RfedBackup), or the stack stopped: a fetch owed at the node before is dropped. */
    fun dropOwedFetch() {
        owed.clear()
    }

    /** The carrier is set for [node], the node in use: the fetch owed there goes now, once. */
    private fun runOwed(app: RetichatApp, node: String) {
        if (!owed.carrierSet(node)) return
        Log.i(TAG, "${node.take(8)}: the carrier is set, the owed LXMF fetch goes now")
        scope.launch { PropagationSync.runOnce(app) }
    }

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
        val cost = known?.takeIf { !(it.heard && !it.usable) }?.lxmfStamps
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
        carriedNode = if (carried != null) node else null
        if (carried != was.first || carriedCost != was.second) {
            Log.i(TAG, "${node.take(8)}: LXMF propagation " +
                if (carried != null) "on rfed.link, stamped at $cost" else "not carried: LXMF's terms there not heard yet")
            // What the distro outbox owes follows the propagation to its link.
            DistroOutboxRuntime.linkChanged()
        }
        // The carrier is set here: a fetch owed at this node goes now; one
        // owed at another node, no longer in use, is dropped.
        if (carried != null) runOwed(app, node)
        return if (carried != null) known?.propagation else null
    }

    /** Each `lxmf.propagation` announce heard with LXMF's terms syncs the carrier for its node: the event the carrier waits for. */
    private fun listen(app: RetichatApp) {
        if (listening) return
        listening = true
        RfedProtocol.onPropagationHeard { node -> sync(app, node) }
    }
}

/**
 * The one LXMF fetch owed at a node until the router's carrier is set there
 * ([RfedPropagationCarrier.oweFetch]): owed again, it stays one; taken when
 * the carrier is set at its node; dropped when the carrier is set at another
 * node (the node in use changed) or when it is cleared. Pure, for its unit
 * test (RfedBackupTest).
 */
internal class OwedFetch {
    private var node: String? = null

    /** A fetch is owed at [node]; one owed before, at any node, gives way to it. */
    @Synchronized
    fun owe(node: String) {
        this.node = node
    }

    /** The carrier is set at [node], the node in use: true when the fetch owed is there and goes now; either way none is owed after. */
    @Synchronized
    fun carrierSet(node: String): Boolean {
        val owedAt = this.node ?: return false
        this.node = null
        return owedAt == node
    }

    @Synchronized
    fun clear() {
        node = null
    }

    /** Where the fetch is owed, or null. */
    @Synchronized
    fun owedAt(): String? = node
}
