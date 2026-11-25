package com.newendian.retichat.service

import android.content.Context
import android.util.Log
import com.newendian.retichat.bridge.RetichatBridge
import com.newendian.retichat.data.repository.DistroHolding
import com.newendian.retichat.service.DistroCodec.toHex
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * The device's copy of a distro identity: one LXMF identity shared by all of
 * a person's devices (RFed SPEC §17). Mirrors Retichat-js/lib/distro.js.
 *
 * The 64-byte private key is kept in the app's private files directory next
 * to the device identity (`filesDir/identity`), which is the protection the
 * app already gives its main key. The web client keeps it in localStorage,
 * iOS in the Keychain. The key is never shown in the UI; it moves to another
 * device only through the LXMF transfer message (field 0x0D).
 *
 * When a distro is loaded it is the identity the app sends from and the
 * address it shows, exactly as the web client's `sendingIdentity()` does.
 * The device identity keeps owning the network layer (lxmf.delivery inbound,
 * rfed.delivery, link identification); the distro's own lxmf.delivery is
 * never registered inbound here — RFed announces it on our behalf.
 */
object DistroManager {
    private const val TAG = "Distro"
    private const val FILE_NAME = "distro_identity"

    data class DistroState(
        val deliveryHashHex: String,
        val publicKeyHex: String,
        val identityHashHex: String,
    ) {
        val contactUri: String get() = DistroCodec.contactUri(deliveryHashHex, publicKeyHex)
    }

    @Volatile var identityHandle: Long = 0L
        private set
    @Volatile var deliveryHash: ByteArray? = null
        private set

    private val _state = MutableStateFlow<DistroState?>(null)
    /** Null when no distro identity is loaded. */
    val state: StateFlow<DistroState?> = _state

    private val _holding = MutableStateFlow<DistroHolding>(DistroHolding.Unknown)
    /**
     * What this device holds of a distro: [DistroHolding.Unknown] until [init]
     * has looked at the stored key (start-up), then none, stored but not
     * loaded, or loaded. A null [state] is start-up as often as a give-up;
     * this says which (GROUPS-DISTRO-DESIGN.md §6.5, §8.7, §9.1).
     */
    val holding: StateFlow<DistroHolding> = _holding

    val hasDistro: Boolean get() = identityHandle != 0L
    val deliveryHashHex: String? get() = deliveryHash?.toHex()

    /** Load the stored key, if any. Safe to call more than once. */
    @Synchronized
    fun init(context: Context) {
        if (identityHandle != 0L) return
        val f = file(context)
        if (!f.isFile) {
            _holding.value = DistroHolding.None
            return
        }
        val key = runCatching { f.readBytes() }.getOrNull()
        if (key == null || key.size != DistroCodec.PRIVATE_KEY_BYTES) {
            Log.w(TAG, "stored distro key unreadable (${key?.size} bytes) — ignoring")
            _holding.value = DistroHolding.StoredNotLoaded
            return
        }
        if (!adopt(key)) {
            Log.w(TAG, "stored distro key rejected by the core: ${RetichatBridge.lastError()}")
            _holding.value = DistroHolding.StoredNotLoaded
        }
    }

    /** Create a fresh distro identity, persist it and load it. */
    @Synchronized
    fun generate(context: Context): Boolean {
        val key = RetichatBridge.distroGenerate() ?: run {
            Log.e(TAG, "generate failed: ${RetichatBridge.lastError()}")
            return false
        }
        return importKey(context, key)
    }

    /** Import from a transfer URI, the legacy URI or bare 128-hex. */
    @Synchronized
    fun importText(context: Context, text: String): Boolean {
        val key = DistroCodec.parsePrivateKey(text) ?: return false
        return importKey(context, key)
    }

    @Synchronized
    fun importKey(context: Context, key: ByteArray): Boolean {
        if (key.size != DistroCodec.PRIVATE_KEY_BYTES) return false
        // A different key already on this device is a distro the person may
        // hold nowhere else. Keep it beside the store before it is replaced:
        // on 2026-09-24 a test import overwrote a fresh distro and the only
        // copy of its key was gone.
        backupExistingKey(context, key)
        val previous = identityHandle
        if (!adopt(key)) return false
        runCatching { file(context).writeBytes(key) }
            .onFailure { Log.e(TAG, "could not persist distro key", it) }
        if (previous != 0L && previous != identityHandle) RetichatBridge.identityDestroy(previous)
        return true
    }

    /**
     * Copy the stored key to `distro_identity.bak-<hash8>-<unix time>` when
     * [incoming] would replace a different one. Backups are never deleted by
     * the app; the Identity screen's import can bring one back.
     */
    private fun backupExistingKey(context: Context, incoming: ByteArray) {
        val current = file(context)
        if (!current.exists()) return
        val existing = runCatching { current.readBytes() }.getOrNull() ?: return
        if (existing.contentEquals(incoming)) return
        val label = deliveryHashHex?.take(8) ?: "unknown"
        val backup = File(context.filesDir, "$FILE_NAME.bak-$label-${System.currentTimeMillis() / 1000}")
        runCatching { backup.writeBytes(existing) }
            .onSuccess { Log.w(TAG, "replacing distro $label — previous key kept as ${backup.name}") }
            .onFailure { Log.e(TAG, "could not back up the previous distro key", it) }
    }

    /** Backups written by [backupExistingKey], newest first. */
    fun backups(context: Context): List<File> =
        context.filesDir.listFiles { f -> f.name.startsWith("$FILE_NAME.bak-") }
            ?.sortedByDescending { it.lastModified() } ?: emptyList()

    /** The 128-hex private key, for the device-to-device transfer only. */
    fun exportHex(): String? {
        val h = identityHandle
        if (h == 0L) return null
        return RetichatBridge.distroPrivateKey(h)?.toHex()
    }

    /** Drop the distro identity from this device (the caller unregisters first). */
    @Synchronized
    fun forget(context: Context) {
        val h = identityHandle
        identityHandle = 0L
        deliveryHash = null
        _state.value = null
        if (h != 0L) RetichatBridge.identityDestroy(h)
        // Given up is said only once the key file is gone: a key still stored is held.
        val gone = file(context).delete() || !file(context).exists()
        _holding.value = if (gone) DistroHolding.None else DistroHolding.StoredNotLoaded
        if (gone) Log.i(TAG, "distro identity forgotten")
        else Log.e(TAG, "distro identity unloaded, but its key file could not be deleted: it is still held here")
        // The backup node holds the Distro as home does: brought in step, it removes it (RFed.md §7.1).
        (context.applicationContext as? com.newendian.retichat.RetichatApp)?.let {
            RfedBackup.registrationsChanged(it, "the Distro forgotten")
        }
    }

    /**
     * The distro this device holds and the identity handle that signs as it,
     * read together: a generate, import or forget cannot come between them, so
     * a message made from them is signed by the key its source names. Null when
     * no distro is held.
     */
    @Synchronized
    fun signing(): Pair<DistroState, Long>? {
        val state = _state.value ?: return null
        val handle = identityHandle
        return if (handle != 0L) state to handle else null
    }

    /**
     * A distro key is stored on this device, loaded or not: with none loaded
     * yet (start-up), a group's actions as its distro are not offered until it
     * is (GROUPS-DISTRO-DESIGN.md §8.7, DESIGN_PRINCIPLES §5).
     */
    fun isStored(context: Context): Boolean = file(context).isFile

    /**
     * `(sourceHash, signingIdentityHandle)` for an outgoing message: the
     * distro when one is loaded, otherwise the device.
     */
    fun sendingIdentity(deviceHash: ByteArray, deviceHandle: Long): Pair<ByteArray, Long> {
        val h = identityHandle
        val d = deliveryHash
        return if (h != 0L && d != null) d to h else deviceHash to deviceHandle
    }

    private fun adopt(key: ByteArray): Boolean {
        val handle = RetichatBridge.identityFromBytes(key)
        if (handle == 0L) return false
        val delivery = RetichatBridge.distroDeliveryHash(handle)
        val pub = RetichatBridge.identityPublicKey(handle)
        val idHash = RetichatBridge.identityHash(handle)
        if (delivery == null || pub == null || idHash == null) {
            RetichatBridge.identityDestroy(handle)
            return false
        }
        identityHandle = handle
        deliveryHash = delivery
        _state.value = DistroState(delivery.toHex(), pub.toHex(), idHash.toHex())
        _holding.value = DistroHolding.Loaded(delivery.toHex())
        Log.i(TAG, "distro loaded: address=${delivery.toHex()}")
        return true
    }

    private fun file(context: Context) = File(context.filesDir, FILE_NAME)
}
