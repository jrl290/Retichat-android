package com.newendian.retichat.service

import android.content.Context
import android.util.Log
import com.newendian.retichat.bridge.RetichatBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.security.MessageDigest

/**
 * Registers this device's FCM token with the push bridge in the form of
 * RFed-spec-next RFed.md §6.4: `/register [token, env]` at the bridge's
 * `rfed.push`, on a link identified with the alias ([RfedNotifyRegistrar]),
 * answered `[true]`. The bridge knows the device only by the alias's wake
 * address, never by its Device Address.
 *
 * Before the first registration in the new form the token is removed in
 * today's form (§11.4): one packet of `{"subscriber_hash": Device Address}` to
 * the bridge's old removal address, `fcm.unregister`, with Reticulum's proof
 * asked for. The new form waits for that proof. A removal that is not proved
 * is written in the log and sent once more at the next start, never on a
 * timer, never twice in one run, and never a third time (James, 2026-11-24:
 * "Yes, at next start"; RFed.md item 23, "the one re-send decided for that
 * send"). The iOS app has the same (ApnsTokenRegistrar.swift).
 *
 * The bridge's address comes from `PushBridgeConfig.json`
 * (`PushBridgeAddress`); without it, push registration is off.
 */
object FcmTokenRegistrar {

    private const val TAG = "FcmRegistrar"

    private val lock = Any()

    /** What this process registered (token tag, bridge), and whether a step is under way. */
    @Volatile private var registered: String? = null
    private var inFlight = false
    private var askedAgain: ByteArray? = null
    /** The old-form removal went in this process: it goes at most once a run. */
    @Volatile private var removalSentThisRun = false

    /**
     * Call after the stack starts (and the identity is known), and whenever
     * the FCM token changes. [subscriberHash] is the Device Address, which
     * only the old-form removal names.
     */
    suspend fun registerIfNeeded(context: Context, subscriberHash: ByteArray) {
        if (subscriberHash.size != 16) {
            Log.w(TAG, "registerIfNeeded: bad subscriberHash length ${subscriberHash.size}")
            return
        }
        val token = UserPreferences.getFcmDeviceToken(context)
        if (token.isEmpty()) {
            Log.d(TAG, "No FCM token yet — skipping registration")
            return
        }
        val bridge = FcmBridgeHashes.pushBridge(context) ?: run {
            Log.i(TAG, "PushBridgeConfig.json has no PushBridgeAddress — no push registration")
            return
        }
        val alias = RfedNotifyRegistrar.aliasHandle
        if (alias == 0L) {
            Log.i(TAG, "no alias this run — no push registration")
            return
        }
        // The token itself stays out of the key, which is logged.
        val tokenTag = MessageDigest.getInstance("SHA-256").digest(token.toByteArray())
            .copyOfRange(0, 4).joinToString("") { "%02x".format(it) }
        val key = "$tokenTag/${bridge.toHex().take(8)}"
        val done = UserPreferences.isRfedOldTokenRemovalDone(context)
        val go = synchronized(lock) {
            when {
                registered == key -> false
                inFlight -> { askedAgain = subscriberHash; false }
                // §11.4: the removal goes at a start, and once more at the next
                // start when it was not proved; never again and never twice in
                // one run (item 23: "the one re-send decided for that send").
                // Not proved at the second start either, the token goes in the
                // new form all the same (James, 2026-11-24: "Yes, register
                // anyway"): a phone that could not reach the bridge at both
                // starts would otherwise get no pushes.
                !done && removalSentThisRun -> false
                else -> { inFlight = true; true }
            }
        }
        if (!go) return
        if (!done) {
            // §11.4: today's removal first, proved by the bridge.
            val went = RfedProtocol.oldTokenRemoval(bridge, apple = false, device = subscriberHash) { proved ->
                synchronized(lock) { inFlight = false }
                if (proved) {
                    UserPreferences.setRfedOldTokenRemoved(context, true)
                    Log.i(TAG, "the bridge proved the token's old-form removal: registering it in the new form")
                    scope.launch { registerIfNeeded(context, subscriberHash) }
                } else if (UserPreferences.getRfedOldTokenRemovalSends(context) < 2) {
                    Log.w(TAG, "the token's old-form removal was not proved: it goes once more at the next start, and the new form waits for its proof")
                    takeAskedAgain(context)
                } else {
                    Log.w(TAG, "the token's old-form removal was not proved at its second start either: it is not sent again, and the token goes in the new form all the same")
                    scope.launch { registerIfNeeded(context, subscriberHash) }
                }
            }
            if (went) {
                removalSentThisRun = true
                val sends = UserPreferences.getRfedOldTokenRemovalSends(context) + 1
                UserPreferences.setRfedOldTokenRemovalSends(context, sends)
                Log.i(TAG, "the token's old-form removal sent (start $sends of at most 2)")
            } else {
                synchronized(lock) { inFlight = false }
                Log.w(TAG, "the token's old-form removal could not be sent yet (${RetichatBridge.lastError()}): it goes once the bridge is heard")
                waitForBridge(context, bridge, subscriberHash)
            }
            return
        }
        if (!UserPreferences.isRfedOldTokenRemoved(context)) {
            Log.w(TAG, "the token's old-form removal went at two starts with no proof: the token goes in the new form all the same")
        }
        val went = RfedProtocol.bridgeToken(bridge, alias, token, null) { reply ->
            synchronized(lock) { inFlight = false }
            if (reply.optBoolean("ok")) {
                registered = key
                Log.i(TAG, "the bridge holds the token ($key)")
                RfedNotifyRegistrar.tokenRegistered(context, bridge)
            } else {
                Log.w(TAG, "the bridge did not take the token: ${reply.optString("reason", "no answer")}; the next start sends it")
            }
            takeAskedAgain(context)
        }
        if (!went) {
            synchronized(lock) { inFlight = false }
            Log.w(TAG, "the token could not be sent to the bridge yet (${RetichatBridge.lastError()}): it goes once the bridge is heard")
            waitForBridge(context, bridge, subscriberHash)
        }
    }

    private fun takeAskedAgain(context: Context) {
        val again = synchronized(lock) { askedAgain.also { askedAgain = null } } ?: return
        scope.launch { registerIfNeeded(context, again) }
    }

    /**
     * The bridge's path or key is not known yet: once both are (an event of
     * ConnectionStateManager's essential paths, whose list has the bridge's
     * rfed.push), this asks again. Not a retry: nothing went.
     */
    private fun waitForBridge(context: Context, bridge: ByteArray, subscriberHash: ByteArray) {
        scope.launch {
            ConnectionStateManager.setEssentialDestinationReadyHandler(bridge) {
                scope.launch {
                    ConnectionStateManager.setEssentialDestinationReadyHandler(bridge, null)
                    registerIfNeeded(context, subscriberHash)
                }
            }
            RetichatBridge.transportRequestPath(bridge)
        }
    }

    /** The stack stopped: the next one registers again. */
    fun onStackStopped() {
        synchronized(lock) { registered = null; inFlight = false; askedAgain = null }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + logEscapedExceptions(TAG))

    // ── helpers (also reused by RfedNotifyRegistrar / RfedChannelClient) ──

    private fun normalizedDestinationAspects(app: String, aspects: List<String>): List<String> {
        val normalizedApp = app.trim()
        val segments = aspects.flatMap { aspect ->
            aspect.split('.', ',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
        }

        return if (segments.firstOrNull() == normalizedApp) segments.drop(1) else segments
    }

    /** Compute an RNS SINGLE-destination hash (mirrors `Destination::hash()`). */
    internal fun rnsDestHash(identityHashHex: String, app: String, aspects: String): String? =
        rnsDestHash(identityHashHex, app, listOf(aspects))

    /** Compute an RNS SINGLE-destination hash (mirrors `Destination::hash()`). */
    internal fun rnsDestHash(identityHashHex: String, app: String, aspects: List<String>): String? {
        val hex = identityHashHex.trim().lowercase()
        if (hex.length != 32) return null
        val identityBytes = hexToBytes(hex) ?: return null
        val name = (listOf(app) + normalizedDestinationAspects(app, aspects)).joinToString(".")
        val md = MessageDigest.getInstance("SHA-256")
        val nameHash = md.digest(name.toByteArray()).copyOfRange(0, 10)
        val material = nameHash + identityBytes
        val full = MessageDigest.getInstance("SHA-256").digest(material)
        return full.copyOfRange(0, 16).joinToString("") { "%02x".format(it) }
    }

    internal fun hexToBytes(hex: String): ByteArray? {
        val clean = hex.trim().lowercase()
        if (clean.length % 2 != 0) return null
        return try {
            ByteArray(clean.length / 2) {
                ((Character.digit(clean[it * 2], 16) shl 4) or
                        Character.digit(clean[it * 2 + 1], 16)).toByte()
            }
        } catch (_: Exception) { null }
    }

    private fun ByteArray.toHex(): String =
        joinToString("") { "%02x".format(it) }
}
