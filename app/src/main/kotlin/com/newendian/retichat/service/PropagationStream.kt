package com.newendian.retichat.service

import android.util.Log
import com.newendian.retichat.RetichatApp
import com.newendian.retichat.bridge.RetichatBridge

/**
 * The live route RFed pushes LXMF messages on, for this device's own address
 * and for its Distro (RFed-spec-next `RFed.md` §3.4): `/lxmf/delivery`
 * requests on the home node's held rfed.link, which its hello made this
 * device's link at the node, and this device's answer is its proof. Nothing
 * is opened per stream any more: the hello does it ([RfedLink]). Until
 * 2026-11-24 it was the `/propagation/stream/open` binding on each fresh link.
 */
object PropagationStream {

    private const val TAG = "PropStream"

    private class Session(
        val nodeHex: String,
        val routerHandle: Long,
        val identityHandle: Long,
        val selfDestHash: ByteArray,
    )

    @Volatile
    private var session: Session? = null

    /**
     * Bind the configured RFed node's rfed.link for LXMF pushes, now and on
     * every fresh link ([RfedLink] calls [onLinkActive]). Call after
     * [ConnectionStateManager.register]: it needs the router and APP_LINKs.
     */
    suspend fun start(app: RetichatApp, routerHandle: Long, identityHandle: Long, selfDestHash: ByteArray) {
        val nodeHex = UserPreferences.getEffectiveRfedNodeIdentityHash(app).lowercase()
        if (nodeHex.length != 32 || selfDestHash.size != 16) {
            session = null
            return
        }
        val current = Session(nodeHex, routerHandle, identityHandle, selfDestHash)
        session = current
        // Not opened just to be pushed to over a slow route (RfedLink.holdsNoLink).
        if (RfedLink.holdsNoLink(nodeHex)) return
        RfedLink.ensure(app, nodeHex)
    }

    /** A `/lxmf/delivery` push on rfed.link. True when this device now holds it. */
    suspend fun onLinkPush(app: RetichatApp, blob: ByteArray): Boolean {
        val current = session ?: return false
        return onPush(app, current, blob)
    }

    /** The stack is stopping: pushes for this session are no longer taken. */
    fun stop() {
        session = null
    }

    /**
     * One push: the bare LXMF propagation blob, `dest(16) | encrypted`. A blob
     * for the distro goes to the distro client (the router holds no
     * destination for it); one for this device to the router, as a sync
     * would; one for neither is refused (Retichat-js _onRfedLinkPush).
     */
    private suspend fun onPush(app: RetichatApp, current: Session, blob: ByteArray): Boolean {
        if (session !== current || blob.size <= 16) return false
        val destHex = blob.copyOfRange(0, 16).toHex()
        val distroHex = DistroManager.deliveryHashHex
        if (distroHex != null && destHex == distroHex) {
            Log.i(TAG, "distro push ${blob.size}B")
            return RfedDistroClient.handleBlob(app, blob)
        }
        if (destHex != current.selfDestHash.toHex()) {
            Log.i(TAG, "push for ${destHex.take(8)}, neither this device nor its distro — refused")
            return false
        }
        if (!RetichatBridge.routerIngestPropagated(current.routerHandle, blob)) {
            Log.w(TAG, "push not taken by the router (${blob.size}B): ${RetichatBridge.lastError()}")
            return false
        }
        return true
    }

    /** `[true, nil]`: msgpack fixarray-2 whose first element is true. */
    internal fun openAccepted(response: ByteArray?): Boolean =
        response != null && response.size >= 2 &&
            (response[0].toInt() and 0xff) == 0x92 && (response[1].toInt() and 0xff) == 0xc3

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
