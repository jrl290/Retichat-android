package com.newendian.retichat.service

import android.content.Context
import android.util.Log
import com.newendian.retichat.RetichatApp
import com.newendian.retichat.bridge.RetichatBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.io.File

/**
 * This device's wakes (RFed-spec-next `RFed.md` §6): the alias, its wake
 * address, and the relays registered with the home node. The iOS app has the
 * same (RfedNotifyRegistrar.swift).
 *
 * The alias is an identity of its own, made once and kept in the app's private
 * files: the node and a push bridge know the device only by it, never by its
 * Device Address (§6.1, §10). Its wake address is `rfed.notify` under it. A
 * wake is encrypted to the alias and names the node, the message and the
 * channel (§6.3); the app opens it with the alias (MeshWake, RetichatFcmService).
 *
 * A relay is a row at the node: the wake address, and the push bridge it goes
 * through, or none (§6.2):
 *   - through the bridge (`rfed.push`, PushBridgeConfig.json
 *     `PushBridgeAddress`), once the old-form token removal is proved
 *     ([FcmTokenRegistrar]);
 *   - with no bridge, while this device hosts its wake address itself: with a
 *     mesh radio set up (§6.5; MeshWake.kt).
 *
 * The node's hello lists the rows it holds, and [RfedHello] sends only the
 * differences ([relays], [atHello]).
 *
 * Once, at the first start after the move, the old-version node this device
 * used is asked in today's form to forget the device's wake registrations
 * (§11.4; James, 2026-11-24: "Tell it once").
 */
object RfedNotifyRegistrar {

    private const val TAG = "RfedNotify"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + logEscapedExceptions(TAG))

    /** The alias's identity handle in the stack (0: none loaded). */
    @Volatile var aliasHandle: Long = 0L
        private set

    /** The wake address this run hosts (MeshWake), null when it hosts none. */
    @Volatile private var hostedWake: ByteArray? = null

    /** Whether this run hosts its own wake address ([RfedLink.holdsNoLink]). */
    val hostsMeshRelay: Boolean get() = hostedWake != null

    /** The relays registered at a node in this run, or being registered (node/bridge or "-"), so each goes once. */
    private val relaysSent = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    // ── The alias (§6.1) ──

    private fun aliasFile(context: Context) = File(context.filesDir, "rfed_alias")

    /** Load the alias, or make it once (kept in the app's private files). */
    fun loadAlias(context: Context) {
        if (aliasHandle != 0L) return
        val file = aliasFile(context)
        val key = if (file.exists()) {
            runCatching { file.readBytes() }.getOrNull()?.takeIf { it.size == 64 } ?: run {
                Log.w(TAG, "the alias could not be read: no wakes this run")
                return
            }
        } else {
            val made = RfedProtocol.newIdentityKey() ?: run {
                Log.w(TAG, "no alias could be made: no wakes this run")
                return
            }
            runCatching {
                val partial = File(context.filesDir, "rfed_alias.new")
                partial.writeBytes(made)
                if (!partial.renameTo(file)) error("rename failed")
            }.onFailure {
                Log.w(TAG, "the new alias was not kept (${it.message}): no wakes this run")
                return
            }
            Log.i(TAG, "a new alias made and kept")
            made
        }
        val handle = RetichatBridge.identityFromBytes(key)
        if (handle == 0L) {
            Log.w(TAG, "the alias did not load: no wakes this run")
            return
        }
        aliasHandle = handle
        Log.i(TAG, "alias loaded, wake address ${wakeAddress()?.toHex()?.take(8) ?: "?"}")
    }

    /** The wake address: `rfed.notify` under the alias. */
    fun wakeAddress(): ByteArray? = aliasHandle.takeIf { it != 0L }?.let { RfedProtocol.wakeAddress(it) }

    /** The stack stopped: its wake address went with it, and the next start loads the alias again. */
    fun onStackStopped() {
        if (aliasHandle != 0L) runCatching { RetichatBridge.identityDestroy(aliasHandle) }
        aliasHandle = 0L
        hostedWake = null
        relaysSent.clear()
    }

    // ── The relays, against the hello (§3.2, §6.2) ──

    /** This device's relays at its home node, as the hello's list 3 has them: `[wake address, bridge or null]`. */
    fun relays(context: Context): JSONArray {
        val rows = JSONArray()
        val wake = wakeAddress()?.toHex() ?: return rows
        wantedBridge(context)?.let { rows.put(JSONArray().put(wake).put(it.toHex())) }
        if (hostedWake != null) rows.put(JSONArray().put(wake).put(org.json.JSONObject.NULL))
        return rows
    }

    /**
     * The bridge this device's wakes go through: configured, with a push
     * token, and the old-form removal done with (§11.4: proved, or sent at two
     * starts with no proof). Wanted at the node from
     * then on, also before this run's registration at the bridge is in:
     * removing the row at each start until then would leave the device
     * unwakeable meanwhile.
     */
    private fun wantedBridge(context: Context): ByteArray? {
        val bridge = FcmBridgeHashes.pushBridge(context) ?: return null
        if (UserPreferences.getFcmDeviceToken(context).isEmpty() || !UserPreferences.isRfedOldTokenRemovalDone(context)) return null
        return bridge
    }

    /**
     * What the home node's hello says of the relays, brought in step: each row
     * it has lost registered (`/notify/register` [alias key, bridge]), each it
     * holds that this device no longer has removed (`/notify/unregister`
     * [wake address, bridge]).
     */
    suspend fun atHello(app: RetichatApp, node: String, register: List<Pair<String, String?>>, unregister: List<Pair<String, String?>>) {
        for ((wake, bridge) in unregister) {
            val data = RfedProtocol.request(mapOf("path" to "/notify/unregister", "wake_address" to wake, "bridge" to bridge))
            val ok = send(app, node, "/notify/unregister", data)
            Log.i(TAG, "relay ${wake.take(8)} via ${bridge?.take(8) ?: "none"}: ${if (ok) "removed" else "not removed"}")
        }
        for ((_, bridge) in register) registerRelay(app, node, bridge?.let { RfedProtocol.bytes(it) })
    }

    private suspend fun registerRelay(app: RetichatApp, node: String, bridge: ByteArray?) {
        val key = "$node/${bridge?.toHex() ?: "-"}"
        val alias = aliasHandle
        if (alias == 0L || !relaysSent.add(key)) return
        val aliasKey = RetichatBridge.identityPublicKey(alias) ?: run { relaysSent.remove(key); return }
        val data = RfedProtocol.request(mapOf("path" to "/notify/register", "alias_key" to aliasKey.toHex(), "bridge" to bridge?.toHex()))
        val ok = send(app, node, "/notify/register", data)
        if (!ok) relaysSent.remove(key)
        Log.i(TAG, "relay via ${bridge?.toHex()?.take(8) ?: "none"}: ${if (ok) "registered" else "not registered"}")
    }

    private suspend fun send(app: RetichatApp, node: String, path: String, data: ByteArray?): Boolean {
        data ?: return false
        val answer = RfedLink.request(app, node, path, data)
        val (ok, reason) = RfedProtocol.accepted(path, answer)
        if (!ok) Log.w(TAG, "$path: ${reason ?: "no answer"}")
        return ok
    }

    /**
     * The bridge holds the token in the new form now ([FcmTokenRegistrar]):
     * the relay through it goes to the home node at once when its last hello
     * did not list it; otherwise the next hello brings it in step.
     */
    fun tokenRegistered(context: Context, bridge: ByteArray) {
        val app = context.applicationContext as? RetichatApp ?: return
        val node = RfedLink.normal(UserPreferences.getEffectiveRfedNodeIdentityHash(context))
        val hello = RfedLink.hello(node) ?: return
        val wake = wakeAddress()?.toHex() ?: return
        if (listed(hello, wake, bridge.toHex())) return
        scope.launch { registerRelay(app, node, bridge) }
    }

    private fun listed(hello: org.json.JSONObject, wake: String, bridge: String?): Boolean {
        val rows = hello.optJSONArray("relays") ?: return false
        return (0 until rows.length()).any { i ->
            val row = rows.optJSONArray(i) ?: return@any false
            row.optString(0) == wake && (if (bridge == null) row.isNull(1) else row.optString(1) == bridge)
        }
    }

    // ── The own wake address (§6.5, MeshWake.kt) ──

    /**
     * Host the wake address with a mesh radio set up: proving every packet
     * that reaches it, each wake opened with the alias and handed to [onWake].
     * Announced through the radios when it has not been in the last day. Its
     * relay with no bridge then goes to the node by the hello's differences,
     * or at once when the hello is in.
     */
    fun hostWake(app: RetichatApp, onWake: (String) -> Unit) {
        val alias = aliasHandle
        if (hostedWake != null || alias == 0L) return
        val home = listOfNotNull(RfedLink.destHash(UserPreferences.getEffectiveRfedNodeIdentityHash(app)))
        if (!RfedProtocol.hostWake(alias, home, onWake)) {
            Log.w(MeshWake.TAG, "the wake address was not hosted: ${RetichatBridge.lastError()}")
            return
        }
        hostedWake = wakeAddress()
        if (System.currentTimeMillis() - UserPreferences.getWakeAnnouncedAt(app) >= 24 * 3600 * 1000L) {
            val went = RfedProtocol.announceWake(alias, null)
            if (went > 0) UserPreferences.setWakeAnnouncedAt(app, System.currentTimeMillis())
            Log.i(MeshWake.TAG, "wake address announced on $went interface(s)")
        }
        Log.i(MeshWake.TAG, "wake address ${hostedWake?.toHex()?.take(8) ?: "?"} hosted")
        val node = RfedLink.normal(UserPreferences.getEffectiveRfedNodeIdentityHash(app))
        val hello = RfedLink.hello(node) ?: return
        val wake = hostedWake?.toHex() ?: return
        if (!listed(hello, wake, null)) scope.launch { registerRelay(app, node, null) }
    }

    // ── The old node, told once (§11.4) ──

    /**
     * At the first start after the move to this standard, the old-version
     * node this device used, the one chosen in Settings or else today's
     * default, is asked once to forget its wake registrations, with today's
     * request kept for just that: `/rfed/notify/clear` on its `rfed.notify`,
     * signed as today's requests are. Once, whatever comes of it: an answer
     * that does not come is written in the log.
     */
    fun tellOldNodeOnce(context: Context, identityHandle: Long) {
        if (UserPreferences.isRfedOldNodeTold(context)) return
        UserPreferences.setRfedOldNodeTold(context, true)
        val chosen = UserPreferences.getRfedNodeIdentityHash(context)
        val old = chosen.ifEmpty { UserPreferences.TODAYS_DEFAULT_RFED_NODE_IDENTITY_HASH }
        val dest = RfedChannelClient.rfedDestHash(old, "rfed", listOf("notify"))?.let { FcmTokenRegistrar.hexToBytes(it) }
        val payload = todaysSignedClear(identityHandle)
        if (dest == null || payload == null) {
            Log.w(TAG, "the old node ${old.take(8)} could not be told")
            return
        }
        Log.i(TAG, "telling the old node ${old.take(8)} once to forget this device's wakes")
        scope.launch {
            val answer = ConnectionStateManager.appLinkSend(dest, "rfed", "notify", "/rfed/notify/clear", payload)
            ConnectionStateManager.closeAppLink(dest)
            val forgot = answer != null && answer.size == 1 && answer[0] == 0xc3.toByte()
            Log.i(TAG, "the old node ${old.take(8)} ${if (forgot) "forgot this device's wakes" else "did not answer true; not asked again"}")
        }
    }

    /** Today's signed clear: `[bin value, bin public key, bin signature]`, the value the msgpack `["clear", nil, nil]`. */
    private fun todaysSignedClear(identityHandle: Long): ByteArray? {
        val value = byteArrayOf(0x93.toByte(), 0xa5.toByte()) + "clear".toByteArray() + byteArrayOf(0xc0.toByte(), 0xc0.toByte())
        val pubkey = RetichatBridge.identityPublicKey(identityHandle) ?: return null
        val sig = RetichatBridge.identitySign(identityHandle, value) ?: return null
        fun bin(d: ByteArray) = byteArrayOf(0xc4.toByte(), d.size.toByte()) + d
        return byteArrayOf(0x93.toByte()) + bin(value) + bin(pubkey) + bin(sig)
    }

    /**
     * The user chose another node in Settings: the one given up is told to
     * forget this device (`/forget`, §3.6). The next start registers at the
     * new one by its hello.
     */
    fun deregisterFrom(context: Context, oldNodeHex: String) {
        val app = context.applicationContext as? RetichatApp ?: return
        val node = RfedLink.normal(oldNodeHex)
        val data = RfedProtocol.request(mapOf("path" to "/forget")) ?: return
        scope.launch {
            val ok = send(app, node, "/forget", data)
            Log.i(TAG, "/forget at the node given up ${node.take(8)}: ${if (ok) "forgotten" else "not answered true"}")
        }
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
