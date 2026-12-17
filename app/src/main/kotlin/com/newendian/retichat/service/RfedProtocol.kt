package com.newendian.retichat.service

import com.newendian.retichat.bridge.RetichatBridge
import com.newendian.retichat.bridge.RfedFlagCallback
import com.newendian.retichat.bridge.RfedJsonCallback
import org.json.JSONArray
import org.json.JSONObject

/**
 * RFed's standard, version 3 (RFed-spec-next `RFed.md`), in the app's terms:
 * every request this device sends is made by app-links' `rfed_app` and every
 * answer and push it reads is read there (retichat-jni `rfed.rs`), so the
 * forms live in one place for both phones. The iOS app has the same
 * (`RfedProtocol.swift`).
 *
 * Bytes cross as ByteArray, structure as JSON (org.json here).
 */
object RfedProtocol {

    fun hex(data: ByteArray): String = data.joinToString("") { "%02x".format(it) }

    fun bytes(hex: String): ByteArray? {
        if (hex.length % 2 != 0) return null
        return try {
            ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        } catch (e: NumberFormatException) {
            null
        }
    }

    private fun json(text: String?): JSONObject? = text?.let { runCatching { JSONObject(it) }.getOrNull() }

    /** What this device knows of a node from its announces (§2, §8). */
    data class Node(
        val link: ByteArray,
        val propagation: ByteArray,
        /** Its rfed.link announce is held. */
        val heard: Boolean,
        /** Heard, and of version 3: a node this app uses (§11.1). */
        val usable: Boolean,
        val version: Int?,
        /** The cost of a post the node announces (null: none asked). */
        val cost: Int?,
        val backup: Boolean,
        /** LXMF's cost at the node less its flexibility, from its lxmf.propagation announce: for Distro Sync (§5.5). */
        val lxmfAsks: Int?,
        /** The stamp of a message left there (§8): never below what LXMF's nodes take from one another on their defaults, so that it gets to them too. */
        val lxmfStamps: Int?,
        val name: String?,
    )

    fun node(identityHex: String): Node? {
        val id = bytes(identityHex)?.takeIf { it.size == 16 } ?: return null
        val o = json(RetichatBridge.nativeRfedNode(id)) ?: return null
        val link = o.optString("link").let(::bytes) ?: return null
        val propagation = o.optString("propagation").let(::bytes) ?: return null
        fun int(key: String): Int? = if (o.isNull(key) || !o.has(key)) null else o.optInt(key)
        return Node(
            link = link,
            propagation = propagation,
            heard = o.optBoolean("heard"),
            usable = o.optBoolean("usable"),
            version = int("version"),
            cost = int("cost"),
            backup = o.optBoolean("backup"),
            lxmfAsks = int("lxmf_asks"),
            lxmfStamps = int("lxmf_stamps"),
            name = if (o.isNull("name")) null else o.optString("name"),
        )
    }

    /** The data of the request [request] describes, by its "path" (rfed_app::request's JSON). */
    fun request(request: Map<String, Any?>): ByteArray? =
        RetichatBridge.nativeRfedRequest(JSONObject(request.mapValues { (_, v) -> v ?: JSONObject.NULL }).toString())

    /** The node's answer to the request on [path], read: `{"ok": ...}`. */
    fun read(path: String, answer: ByteArray?): JSONObject {
        if (answer == null) return JSONObject().put("ok", false).put("reason", "no answer")
        return json(RetichatBridge.nativeRfedRead(path, answer)) ?: JSONObject().put("ok", false).put("reason", "unreadable")
    }

    /** Whether the node answered `[true]` to the request on [path], and its reason when not (§3.3). */
    fun accepted(path: String, answer: ByteArray?): Pair<Boolean, String?> {
        val o = read(path, answer)
        val ok = o.optBoolean("ok")
        return ok to if (ok || o.isNull("reason")) null else o.optString("reason")
    }

    /** A pull's page (§3.5): its items and whether more wait; null when refused. */
    fun page(path: String, answer: ByteArray?): Pair<List<ByteArray>, Boolean>? {
        val o = read(path, answer)
        if (!o.optBoolean("ok")) return null
        val items = o.optJSONArray("items") ?: JSONArray()
        return (0 until items.length()).mapNotNull { bytes(items.optString(it)) } to o.optBoolean("more")
    }

    /** A push from the node, read; null when it is not the standard's form. */
    fun readPush(path: String, data: ByteArray): JSONObject? = json(RetichatBridge.nativeRfedReadPush(path, data))

    /** What to send after a hello (§3.2), from this device's registrations and the hello's answer. */
    fun afterHello(own: JSONObject, hello: JSONObject): JSONObject? =
        json(RetichatBridge.nativeRfedAfterHello(own.toString(), hello.toString()))

    /** Say `/hello` on each new held link to [nodeLink], after identify; ACTIVE only once accepted (§3.1). */
    fun setHello(nodeLink: ByteArray, active: Boolean, since: Long?, answered: (String) -> Unit): Boolean =
        RetichatBridge.nativeRfedSetHello(nodeLink, active, since ?: -1, RfedJsonCallback { answered(it) }) == 0

    /** No hello on the next link to [nodeLink]: a link that says `/forget` in its place (§3.1 rule 5, §3.6). */
    fun clearHello(nodeLink: ByteArray): Boolean = RetichatBridge.nativeRfedClearHello(nodeLink) == 0

    /** The hello again on the link held to [nodeLink] (§10): true when it went. */
    fun helloAgain(nodeLink: ByteArray): Boolean = RetichatBridge.nativeRfedHelloAgain(nodeLink) == 1

    /** The router's LXMF propagation on the held link to [nodeIdentity] at [stampCost] (§8); null removes it. */
    fun setCarrier(router: Long, nodeIdentity: ByteArray?, stampCost: Int): Boolean =
        RetichatBridge.nativeRfedSetCarrier(router, nodeIdentity, stampCost) >= 0

    /** A post's stamp at [cost] (§4.2): empty for no stamp (cost 0), null when none was made. */
    fun postStamp(channel: ByteArray, post: ByteArray, cost: Int): ByteArray? =
        RetichatBridge.nativeRfedPostStamp(channel, post, cost)

    fun distroRegister(distro: Long, devicePublicKey: ByteArray): ByteArray? =
        RetichatBridge.nativeRfedDistroRegister(distro, devicePublicKey)

    /** Off the main thread: the Distro's first announce waits for its network stamp. */
    fun distroAnnounce(distro: Long, appData: ByteArray?, ratchet: ByteArray?): ByteArray? =
        RetichatBridge.nativeRfedDistroAnnounce(distro, appData, ratchet)

    /** Whether [distroAnnounce] would wait for that stamp. It is being made from then on. */
    fun distroAnnounceWaits(distro: Long): Boolean = RetichatBridge.nativeRfedDistroAnnounceWaits(distro)

    /** The Distro announce's app_data as clients read it (§5.2): the name, and the Distro flag. */
    fun distroAppData(announceName: String): ByteArray? =
        RetichatBridge.nativeRfedDistroAppData(announceName.toByteArray(Charsets.UTF_8))

    /** The data of `/distro/sync` (§5.5): [message] marked and stamped at [cost]. Off the main thread. */
    fun distroSync(message: ByteArray, cost: Int): ByteArray? = RetichatBridge.nativeRfedDistroSync(message, cost)

    /** A new identity's 64-byte private key, for the alias (§6.1). */
    fun newIdentityKey(): ByteArray? = RetichatBridge.nativeRfedNewIdentity()

    /** The wake address of [alias]: `rfed.notify` under it (§6.1). */
    fun wakeAddress(alias: Long): ByteArray? = RetichatBridge.nativeRfedWakeAddress(alias)?.let(::bytes)

    /** A wake opened with [alias] (§6.3): `{"ok", "node", "message", "channel", "names_home"}`. */
    fun openWake(alias: Long, encrypted: ByteArray, home: List<ByteArray>): JSONObject? =
        json(RetichatBridge.nativeRfedOpenWake(alias, encrypted, home.fold(ByteArray(0)) { a, b -> a + b }))

    /** Host the wake address under [alias], announced every 65 minutes, proving every packet that reaches it (§6.5). */
    fun hostWake(alias: Long, home: List<ByteArray>, onWake: (String) -> Unit): Boolean =
        RetichatBridge.nativeRfedHostWake(alias, home.fold(ByteArray(0)) { a, b -> a + b }, RfedJsonCallback { onWake(it) }) == 0

    /**
     * `/register [token, env]` (or `/unregister` with no [token]) at the push
     * bridge whose `rfed.push` is [bridge], on a link identified with the
     * alias (§6.4); [done] gets `{"ok": ...}` once.
     */
    fun bridgeToken(bridge: ByteArray, alias: Long, token: String?, environment: String?, done: (JSONObject) -> Unit): Boolean =
        RetichatBridge.nativeRfedBridgeToken(bridge, alias, token, environment, RfedJsonCallback { done(json(it) ?: JSONObject()) }) == 0

    /** Today's removal of the push token under the Device Address, with the bridge's proof asked for (§11.4). */
    fun oldTokenRemoval(bridge: ByteArray, apple: Boolean, device: ByteArray, proved: (Boolean) -> Unit): Boolean =
        RetichatBridge.nativeRfedOldTokenRemoval(bridge, apple, device, RfedFlagCallback { proved(it) }) == 0

    /** [heard] (node identity hex) on each `lxmf.propagation` announce heard with LXMF's terms (§8). One for the process. */
    fun onPropagationHeard(heard: (String) -> Unit): Boolean =
        RetichatBridge.nativeRfedOnPropagationHeard(RfedJsonCallback { heard(it) }) == 0

    /**
     * [heard] on each node's `rfed.link` announce heard, a path response
     * included (§2): `{"node", "link", "name", "version", "backup", "usable",
     * "hops"}`, hops null when no path is held. Home's, and the path response
     * of the node home named as the backup ([backupNamed]). One for the
     * process.
     */
    fun onNodeHeard(heard: (String) -> Unit): Boolean =
        RetichatBridge.nativeRfedOnNodeHeard(RfedJsonCallback { heard(it) }) == 0

    /**
     * The node at [linkHex] that home named as the backup (`/backup`), as
     * [onNodeHeard] gives a node, when Reticulum holds its announce; else
     * null, once its path is asked for: the path response then comes to
     * [onNodeHeard] (app-links rfed_app::backup_named).
     */
    fun backupNamed(linkHex: String): JSONObject? {
        val link = bytes(linkHex)?.takeIf { it.size == 16 } ?: return null
        return json(RetichatBridge.nativeRfedBackupNamed(link))
    }
}
