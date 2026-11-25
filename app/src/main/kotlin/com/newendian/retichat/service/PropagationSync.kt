package com.newendian.retichat.service

import android.content.Context
import android.util.Log
import com.newendian.retichat.RetichatApp
import com.newendian.retichat.bridge.RetichatBridge
import kotlinx.coroutines.delay

/**
 * One-shot LXMF propagation pull.
 *
 * Mirrors iOS [`ChatRepository.pollPropagationNode()`] +
 * `LxmfClient.sync(nodeHash:)` — i.e. set the user-configured (or randomly
 * chosen) propagation node, ask the router to request messages, and monitor
 * the propagation state machine until it reaches a terminal state or the
 * deadline expires. Over a slow route there is no deadline of ours: the
 * sync ends with its answer or its own failure (DESIGN_PRINCIPLES.md §1,
 * "LoRa connections"; over LoRa the link alone took 13 s on 2026-11-05).
 *
 * Designed to be called from both the FCM/expedited-WakeWorker path and the
 * foreground 5-minute polling timer so both share identical behaviour.
 *
 * The caller is responsible for ensuring the Reticulum stack is up
 * ([StackRuntime.acquire]).
 *
 * With an RFed node of protocol version 2 the sync goes on its rfed.link
 * ([RfedPropagationCarrier]), held for the whole sync, and no link to its
 * `lxmf.propagation` is opened.
 *
 * Returns `true` if the request reached PR_COMPLETE, `false` otherwise.
 */
object PropagationSync {
    private const val TAG = "PropagationSync"
    private const val DEADLINE_MS = 20_000L
    private const val WAKE_LINK_READY_TIMEOUT_MS = 5_000L

    suspend fun runOnce(context: Context, requireFreshTransport: Boolean = false): Boolean {
        val identityHandle = StackRuntime.identityHandle
        val routerHandle = StackRuntime.routerHandle
        if (identityHandle == 0L || routerHandle == 0L) {
            Log.d(TAG, "stack not ready; skipping")
            return false
        }

        val nodeManager = PropagationNodeManager(
            userConfiguredHash = resolvePropagationOverride(context)
        )
        val nodeHash = nodeManager.primaryNode

        // RFed-spec-next RFed.md §8: the node in use takes the sync on its
        // rfed.link, the one link this device holds to it: home, or the
        // backup while it is activated (§7.3).
        val rfedNode = RfedBackup.nodeInUse(context)
        val app = context.applicationContext as? RetichatApp
        val viaRfedLink = app != null && rfedNode.length == 32 &&
            RfedPropagationCarrier.sync(app, rfedNode)?.contentEquals(nodeHash) == true

        if (requireFreshTransport && !viaRfedLink) {
            Log.d(TAG, "wake sync: reopening lxmf.propagation app-link before pull")
            if (!ConnectionStateManager.reopenPersistentAppLinkAndAwaitActive(
                    nodeHash,
                    "lxmf",
                    "propagation",
                    timeoutMs = WAKE_LINK_READY_TIMEOUT_MS,
                )
            ) {
                Log.w(TAG, "wake sync: propagation app-link did not reach ACTIVE")
                return false
            }
        }

        if (!RetichatBridge.routerSetPropagationNode(routerHandle, nodeHash)) {
            Log.w(TAG, "setPropagationNode failed: ${RetichatBridge.lastError()}")
            return false
        }
        // The list, the fetch and the purge are three requests: over a slow
        // route the link a device doesn't hold stays up from one to the next.
        return if (viaRfedLink) {
            RfedLink.holding(rfedNode) { requestAndFollow(context, routerHandle, identityHandle, nodeHash) }
        } else {
            requestAndFollow(context, routerHandle, identityHandle, nodeHash)
        }
    }

    /** Ask the router for the node's messages, and follow its sync to its end. */
    private suspend fun requestAndFollow(context: Context, routerHandle: Long, identityHandle: Long, nodeHash: ByteArray): Boolean {
        if (!RetichatBridge.routerRequestMessages(routerHandle, identityHandle)) {
            Log.w(TAG, "requestMessages failed: ${RetichatBridge.lastError()}")
            return false
        }

        // Over a slow route no deadline of ours. The propagation node's own
        // route is measured only once its link is up, so RFed's, on the same
        // radio, counts too (staging, 2026-11-05: unmeasured, the sync was
        // cut at 20 s over LoRa before its link came up).
        val rfedDest = RfedLink.destHash(RfedBackup.nodeInUse(context))
        val slow = RetichatBridge.appLinkRouteSpeed(nodeHash) == RetichatBridge.RouteSpeed.SLOW ||
            (rfedDest != null && RetichatBridge.appLinkRouteSpeed(rfedDest) == RetichatBridge.RouteSpeed.SLOW)
        val deadline = System.currentTimeMillis() + DEADLINE_MS
        var lastState = -1
        while (slow || System.currentTimeMillis() < deadline) {
            val state = RetichatBridge.routerGetPropagationState(routerHandle)
            if (state != lastState) {
                Log.d(TAG, "propagation state=0x${"%02X".format(state)}")
                lastState = state
            }
            when {
                state == RetichatBridge.PropagationState.PR_COMPLETE -> return true
                state == RetichatBridge.PropagationState.PR_IDLE && lastState > 0 -> return false
                state >= 0xF0 -> return false
            }
            delay(500)
        }
        runCatching { RetichatBridge.routerCancelPropagation(routerHandle) }
        return false
    }

    /**
     * Resolve the user-configured propagation node hash. RFed-derived
     * `rfedLxmfPropOverride` takes precedence over the manually-entered
     * `lxmfPropagationHash`; if neither is set we derive `lxmf.propagation`
     * directly from the configured RFed node identity (mirrors the RFed
     * config blob's `destinations.lxmf.propagation` value).
     * Returns `null` only if no RFed identity is configured either.
     */
    fun resolvePropagationOverride(context: Context): String? {
        val rfedOverride = UserPreferences.getRfedLxmfPropOverride(context)
        if (rfedOverride.isNotEmpty()) return rfedOverride
        val manual = UserPreferences.getLxmfPropagationHash(context)
        if (manual.isNotEmpty()) return manual
        return rfedDerivedPropagationHash(context)
    }

    /**
     * Whether a propagation node is set in Settings ([resolvePropagationOverride]'s
     * first two branches): the router fetches from it on a link of its own,
     * with no RFed carrier.
     */
    fun hasOverride(context: Context): Boolean =
        UserPreferences.getRfedLxmfPropOverride(context).isNotEmpty() || UserPreferences.getLxmfPropagationHash(context).isNotEmpty()

    /**
     * The RFed node's own `lxmf.propagation`: `Destination.hash(<the RFed
     * node in use>, "lxmf", "propagation")`, hex, or null when no RFed
     * identity is configured. The node in use is home, or the backup while it
     * is activated (RFed-spec-next RFed.md §7.3: LXMF goes there too).
     * [resolvePropagationOverride]'s last branch, used when no override is
     * set; on its own it is the distro sync proof's gate
     * (DISTRO-SYNC-PROOF-DESIGN.md §5.4, [SyncProofGate]): an owed upload
     * carries its claim only to this node, never to an override, whose LXMF
     * would drop a three-element envelope.
     */
    fun rfedDerivedPropagationHash(context: Context): String? {
        val rfedId = RfedBackup.nodeInUse(context)
        if (rfedId.length != 32) return null
        return FcmTokenRegistrar.rnsDestHash(rfedId, "lxmf", listOf("propagation"))?.takeIf { it.isNotEmpty() }
    }
}
