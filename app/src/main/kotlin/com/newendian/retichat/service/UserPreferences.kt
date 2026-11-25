package com.newendian.retichat.service

import android.content.Context
import android.content.SharedPreferences
import com.newendian.retichat.ClosedGroups
import com.newendian.retichat.FilteredInvites
import com.newendian.retichat.names.DisplayNames

/**
 * Shared preferences helper for user-facing settings that multiple
 * components need to read (service, worker, UI).
 *
 * Mirrors the iOS `UserPreferences.swift` keys 1:1 so behaviour is
 * identical across platforms.
 */
object UserPreferences {
    /**
     * The RFed node the app uses unless Settings names another (shown there
     * explicitly), the one place the app takes it from. A node of
     * RFed-spec-next's version 3 (James, 2026-11-24: "Yes, default to a new
     * node beside today's"): until that node runs beside today's on the NAS,
     * the private test network's node stands in. The iOS app has the same.
     */
    const val DEFAULT_RFED_NODE_IDENTITY_HASH = "555b67301ca172f552768afb8c854654"

    /** Today's default node, of the old version: the node a device that moves from today's app tells once to forget it. */
    const val TODAYS_DEFAULT_RFED_NODE_IDENTITY_HASH = "7e5ff856dc2aa0fbc9fc8831b62d2834"

    const val PREF_NAME = "user_prefs"

    // ── Existing keys ──────────────────────────────────────────────────
    /** The pre-2026-09-27 single display name; read once into [PREF_KEY_MESSAGE_DISPLAY_NAME]. */
    const val PREF_KEY_DISPLAY_NAME = "display_name"
    /** DISPLAY_NAMES.md §1: sent in field 0xD1 of messages, only to the people messaged. */
    const val PREF_KEY_MESSAGE_DISPLAY_NAME = "message_display_name"
    /** DISPLAY_NAMES.md §1: public, in the lxmf.delivery announces. Empty by default. */
    const val PREF_KEY_ANNOUNCE_DISPLAY_NAME = "announce_display_name"
    const val PREF_KEY_DEFAULT_TCP = "default_tcp_enabled"
    const val PREF_KEY_RTNODE_BLUETOOTH = "rtnode_bluetooth_enabled"
    const val PREF_KEY_AUTO_INTERFACE = "auto_interface_enabled"
    const val PREF_KEY_DROP_ANNOUNCES = "drop_announces"
    /** Default backbones that failed their start-up test, and when (DefaultEndpointManager). */
    const val PREF_KEY_BACKBONE_SKIP_LIST = "default_backbone_skip_list"

    // ── New keys (iOS parity) ──────────────────────────────────────────
    /** DISPLAY_NAMES.md §1: on channel posts only. Never falls back to another name. */
    const val PREF_KEY_CHANNEL_DISPLAY_NAME = "channel_display_name"
    /** rfed.notify destination hash (32-char hex), empty when push disabled. */
    const val PREF_KEY_RFED_NOTIFY_HASH = "rfed_notify_hash"
    /** Last-seen FCM registration token (variable length). */
    const val PREF_KEY_FCM_DEVICE_TOKEN = "fcm_device_token"
    /** Optional override of the LXMF propagation node hash (32-char hex). */
    const val PREF_KEY_LXMF_PROPAGATION_HASH = "lxmf_propagation_hash"
    /** RFed node identity hash (32-char hex) used to derive rfed.{channel,notify,delivery}. */
    const val PREF_KEY_RFED_NODE_IDENTITY_HASH = "rfed_node_identity_hash"
    /** Optional explicit lxmf.propagation override derived from RFed node. */
    const val PREF_KEY_RFED_LXMF_PROP_OVERRIDE = "rfed_lxmf_prop_override"
    /**
     * Keep direct messages and group invites only from allowlisted contacts
     * (default true). Enforced in the app, as on iOS (DeliveryPolicy).
     */
    const val PREF_KEY_FILTER_STRANGERS = "filter_strangers"
    /** Comma-separated chat IDs with notifications muted. */
    const val PREF_KEY_MUTED_CHAT_IDS = "muted_chat_ids"
    /** Comma-separated channel hashes opted-in to notifications (default off). */
    const val PREF_KEY_CHANNEL_NOTIFICATIONS_ON = "channel_notifications_on"
    const val PREF_KEY_CHANNEL_PUSH_ENABLED     = "channel_push_enabled"
    /** This device's own RFed Notify relay as last registered (MeshWake.kt); absent when none is. */
    const val PREF_KEY_MESH_WAKE_RELAY_HEX = "mesh_wake_relay_hex"

    /**
     * The placeholder Android sent as the name of every user who never set
     * one. DISPLAY_NAMES.md §5.4: it migrates to no name.
     */
    private const val OLD_PLACEHOLDER_NAME = "Retichat"

    /** The web's placeholder name (§5.4: it migrates to no name too). */
    private const val OLD_WEB_PLACEHOLDER_NAME = "Retichat Web"

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    // ── Display names (LXMF-rust/DISPLAY_NAMES.md) ────────────────────
    //
    // Three independent names, all empty by default; none falls back to
    // another. The values stored are already cleaned (§3, cleaned by
    // DisplayNameSettings on save), "" meaning no name.

    /** The name sent in 0xD1 of messages ("" = none). */
    fun getMessageDisplayName(context: Context): String {
        val p = prefs(context)
        p.getString(PREF_KEY_MESSAGE_DISPLAY_NAME, null)?.let { return it }
        // §5.4: the old display name becomes the Message Display Name; the
        // "Retichat" placeholder becomes no name.
        val migrated = migratedMessageName(p.getString(PREF_KEY_DISPLAY_NAME, null))
        p.edit().putString(PREF_KEY_MESSAGE_DISPLAY_NAME, migrated).apply()
        return migrated
    }

    fun setMessageDisplayName(context: Context, name: String) {
        prefs(context).edit().putString(PREF_KEY_MESSAGE_DISPLAY_NAME, name).apply()
    }

    /** The PUBLIC name in this device's (and its distro's) announces ("" = anonymous). */
    fun getAnnounceDisplayName(context: Context): String =
        prefs(context).getString(PREF_KEY_ANNOUNCE_DISPLAY_NAME, "").orEmpty()

    fun setAnnounceDisplayName(context: Context, name: String) {
        prefs(context).edit().putString(PREF_KEY_ANNOUNCE_DISPLAY_NAME, name).apply()
    }

    /** The name on this device's channel posts ("" = posts carry no name). */
    fun getChannelDisplayName(context: Context): String =
        prefs(context).getString(PREF_KEY_CHANNEL_DISPLAY_NAME, "").orEmpty().trim()

    fun setChannelDisplayName(context: Context, name: String) {
        prefs(context).edit().putString(PREF_KEY_CHANNEL_DISPLAY_NAME, name).apply()
    }

    /**
     * §5.4: the pre-2026-09-27 display name as a Message Display Name.
     * Android's literal "Retichat", the web's "Retichat Web" and an old web
     * node default become empty; white space is §3's.
     */
    fun migratedMessageName(old: String?): String {
        val trimmed = DisplayNames.trimWhiteSpace(old.orEmpty())
        return if (trimmed == OLD_PLACEHOLDER_NAME || trimmed == OLD_WEB_PLACEHOLDER_NAME ||
            DisplayNames.isWebNodeDefault(trimmed)) "" else trimmed
    }

    // ── Default TCP endpoint ──────────────────────────────────────────

    fun isDefaultTcpEnabled(context: Context): Boolean =
        prefs(context).getBoolean(PREF_KEY_DEFAULT_TCP, true)

    /**
     * When true, the app links over Bluetooth to any RTNode in range, with
     * no other configuration (RTNodeBluetooth). Off by default: a user who
     * never turns it on in Settings is never asked for the Bluetooth
     * (Nearby devices) permission and nothing scans. The Settings switch
     * turns on only once the permission is granted; Apply writes it and
     * brings the running stack in line (StackRuntime.applyRtnodeBluetoothSetting,
     * or the restart Apply makes for other changes); bootstrap reads it at
     * stack start.
     */
    fun isRtnodeBluetoothEnabled(context: Context): Boolean =
        prefs(context).getBoolean(PREF_KEY_RTNODE_BLUETOOTH, false)

    fun setRtnodeBluetoothEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(PREF_KEY_RTNODE_BLUETOOTH, enabled).apply()
    }

    /**
     * When true, the stack runs an AutoInterface: it finds other Reticulum
     * devices on the same Wi-Fi or Ethernet network by IPv6 multicast and
     * talks to them directly, with no server (James, 2026-10-19). A built-in
     * interface that can't be removed, off by default. The Settings switch
     * turns on only once the local network permission is granted (where
     * Android asks for one, LocalNetwork.needsPermission); Apply writes it and
     * restarts the stack, whose bootstrap writes it into the config.
     */
    fun isAutoInterfaceEnabled(context: Context): Boolean =
        prefs(context).getBoolean(PREF_KEY_AUTO_INTERFACE, false)

    fun setAutoInterfaceEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(PREF_KEY_AUTO_INTERFACE, enabled).apply()
    }

    fun setDefaultTcpEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(PREF_KEY_DEFAULT_TCP, enabled).apply()
    }

    /** DefaultEndpointManager's skip list, in its encoding ("" when empty). */
    fun backboneSkipList(context: Context): String =
        prefs(context).getString(PREF_KEY_BACKBONE_SKIP_LIST, "").orEmpty()

    fun setBackboneSkipList(context: Context, text: String) {
        prefs(context).edit().putString(PREF_KEY_BACKBONE_SKIP_LIST, text).apply()
    }

    // ── Drop announces ────────────────────────────────────────────────

    fun isDropAnnouncesEnabled(context: Context): Boolean =
        prefs(context).getBoolean(PREF_KEY_DROP_ANNOUNCES, true)

    fun setDropAnnouncesEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(PREF_KEY_DROP_ANNOUNCES, enabled).apply()
    }

    // ── Filter strangers ──────────────────────────────────────────────

    fun isFilterStrangersEnabled(context: Context): Boolean =
        prefs(context).getBoolean(PREF_KEY_FILTER_STRANGERS, true)

    fun setFilterStrangersEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(PREF_KEY_FILTER_STRANGERS, enabled).apply()
    }

    // ── RFed node config ──────────────────────────────────────────────

    private fun normalizedHex(value: String?): String =
        value.orEmpty().trim().lowercase()

    fun getRfedNodeIdentityHash(context: Context): String =
        normalizedHex(prefs(context).getString(PREF_KEY_RFED_NODE_IDENTITY_HASH, ""))

    /** Runtime RFed identity hash. Uses the hidden fallback only when Settings is blank. */
    fun getEffectiveRfedNodeIdentityHash(context: Context): String {
        val configured = getRfedNodeIdentityHash(context)
        if (configured.isNotEmpty()) return configured
        return DEFAULT_RFED_NODE_IDENTITY_HASH
    }

    fun setRfedNodeIdentityHash(context: Context, hex: String) {
        prefs(context).edit()
            .putString(PREF_KEY_RFED_NODE_IDENTITY_HASH, normalizedHex(hex))
            .apply()
    }

    // ── RFed backup (RFed-spec-next RFed.md §7; RfedBackup) ───────────

    /** Backup on (the default) or off: with it off the device registers at no second node (§7.3). */
    fun isRfedBackupOn(context: Context): Boolean = prefs(context).getBoolean("rfed_backup_on", true)
    fun setRfedBackupOn(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("rfed_backup_on", on).apply()
    }

    /**
     * "Automatic backup node", on by default: the backup is the node home
     * names when asked (`/backup`; James, 2026-11-25). Off: the user's choice.
     */
    fun isRfedBackupAutomatic(context: Context): Boolean = prefs(context).getBoolean("rfed_backup_automatic", true)
    fun setRfedBackupAutomatic(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("rfed_backup_automatic", on).apply()
    }

    /** The backup node the user chose in Settings (32 hex), used with "Automatic backup node" off; or empty: none. */
    fun getRfedBackupNodeIdentityHash(context: Context): String =
        normalizedHex(prefs(context).getString("rfed_backup_node", ""))
    fun setRfedBackupNodeIdentityHash(context: Context, hex: String) {
        prefs(context).edit().putString("rfed_backup_node", normalizedHex(hex)).apply()
    }

    /** The node home named as the backup, once taken (RfedBackup.take), or empty. */
    fun getRfedBackupAuto(context: Context): String = normalizedHex(prefs(context).getString("rfed_backup_auto", ""))
    fun setRfedBackupAuto(context: Context, hex: String) {
        prefs(context).edit().putString("rfed_backup_auto", normalizedHex(hex)).apply()
    }

    /** The backup node: the node home named, or the user's choice; never home; none while backup is off (BackupRules.backupOf). */
    fun getRfedBackupNode(context: Context): String? = BackupRules.backupOf(
        on = isRfedBackupOn(context),
        automatic = isRfedBackupAutomatic(context),
        chosen = getRfedBackupNodeIdentityHash(context),
        named = getRfedBackupAuto(context),
        home = getEffectiveRfedNodeIdentityHash(context),
    )

    /** The backup registration is activated (§7.3): an active hello was accepted there and no silent one since. */
    fun isRfedBackupActivated(context: Context): Boolean = prefs(context).getBoolean("rfed_backup_activated", false)
    fun setRfedBackupActivated(context: Context, activated: Boolean) {
        prefs(context).edit().putBoolean("rfed_backup_activated", activated).apply()
    }

    /** When the device last heard from its home node (an answer or a push on its link there), ms since 1970; 0: never. */
    fun getRfedHomeHeardAt(context: Context): Long = prefs(context).getLong("rfed_home_heard_at", 0L)
    fun setRfedHomeHeardAt(context: Context, at: Long) {
        prefs(context).edit().putLong("rfed_home_heard_at", at).apply()
    }

    /** What was last brought to the backup: its node, that hello's time and the lists (BackupRules.Brought), or null. */
    internal fun getRfedBackupBrought(context: Context): BackupRules.Brought? =
        BackupRules.Brought.read(prefs(context).getString("rfed_backup_brought", null))
    internal fun setRfedBackupBrought(context: Context, brought: BackupRules.Brought?) {
        prefs(context).edit().putString("rfed_backup_brought", brought?.written()).apply()
    }

    // ── RFed's standard, version 3: the move from today's protocol ─────

    /** The push token's old-form removal was proved by the bridge (RFed §11.4): the new form may go. */
    fun isRfedOldTokenRemoved(context: Context): Boolean = prefs(context).getBoolean("rfed_old_token_removed", false)
    fun setRfedOldTokenRemoved(context: Context, removed: Boolean) {
        prefs(context).edit().putBoolean("rfed_old_token_removed", removed).apply()
    }

    /** How many starts have sent the push token's old-form removal (RFed §11.4, item 23): at most two. */
    fun getRfedOldTokenRemovalSends(context: Context): Int = prefs(context).getInt("rfed_old_token_removal_sends", 0)
    fun setRfedOldTokenRemovalSends(context: Context, sends: Int) {
        prefs(context).edit().putInt("rfed_old_token_removal_sends", sends).apply()
    }

    /**
     * The old-form removal is done with (RFed §11.4): proved by the bridge, or
     * sent at two starts with no proof, after which the token goes in the new
     * form anyway (James, 2026-11-24: "Yes, register anyway").
     */
    fun isRfedOldTokenRemovalDone(context: Context): Boolean =
        isRfedOldTokenRemoved(context) || getRfedOldTokenRemovalSends(context) >= 2

    /** The old-version node was told once to forget this device (RFed §11.4). */
    fun isRfedOldNodeTold(context: Context): Boolean = prefs(context).getBoolean("rfed_old_node_told", false)
    fun setRfedOldNodeTold(context: Context, told: Boolean) {
        prefs(context).edit().putBoolean("rfed_old_node_told", told).apply()
    }

    /** When the wake address was last announced through the radios (§6.5: once a day at most), ms since 1970. */
    fun getWakeAnnouncedAt(context: Context): Long = prefs(context).getLong("rfed_wake_announced_at", 0L)
    fun setWakeAnnouncedAt(context: Context, at: Long) {
        prefs(context).edit().putLong("rfed_wake_announced_at", at).apply()
    }

    /** When this device last handed [node] a Distro announce (§5.2), ms since 1970. */
    fun getDistroAnnouncedAt(context: Context, node: String): Long = prefs(context).getLong("rfed_distro_announced_$node", 0L)
    fun setDistroAnnouncedAt(context: Context, node: String, at: Long) {
        prefs(context).edit().putLong("rfed_distro_announced_$node", at).apply()
    }

    fun getRfedNotifyHash(context: Context): String =
        normalizedHex(prefs(context).getString(PREF_KEY_RFED_NOTIFY_HASH, ""))

    fun setRfedNotifyHash(context: Context, hex: String) {
        prefs(context).edit()
            .putString(PREF_KEY_RFED_NOTIFY_HASH, normalizedHex(hex))
            .apply()
    }

    fun getRfedLxmfPropOverride(context: Context): String =
        normalizedHex(prefs(context).getString(PREF_KEY_RFED_LXMF_PROP_OVERRIDE, ""))

    fun setRfedLxmfPropOverride(context: Context, hex: String) {
        prefs(context).edit()
            .putString(PREF_KEY_RFED_LXMF_PROP_OVERRIDE, normalizedHex(hex))
            .apply()
    }

    // ── LXMF propagation node ─────────────────────────────────────────

    fun getLxmfPropagationHash(context: Context): String =
        normalizedHex(prefs(context).getString(PREF_KEY_LXMF_PROPAGATION_HASH, ""))

    fun setLxmfPropagationHash(context: Context, hex: String) {
        prefs(context).edit()
            .putString(PREF_KEY_LXMF_PROPAGATION_HASH, normalizedHex(hex))
            .apply()
    }

    // ── Mesh wake ─────────────────────────────────────────────────────

    /**
     * The device's own RFed Notify relay (MeshWake.kt) as last registered
     * with the RFed node, so it can be unregistered once no Bluetooth radio
     * is configured or the node changes; null when none is registered. Port
     * of `UserPreferences.meshWakeRelayHex` in Retichat-ios.
     */
    fun getMeshWakeRelayHex(context: Context): String? =
        normalizedHex(prefs(context).getString(PREF_KEY_MESH_WAKE_RELAY_HEX, "")).ifEmpty { null }

    fun setMeshWakeRelayHex(context: Context, hex: String?) {
        val edit = prefs(context).edit()
        if (hex.isNullOrEmpty()) edit.remove(PREF_KEY_MESH_WAKE_RELAY_HEX)
        else edit.putString(PREF_KEY_MESH_WAKE_RELAY_HEX, normalizedHex(hex))
        edit.apply()
    }

    // ── FCM token ─────────────────────────────────────────────────────

    fun getFcmDeviceToken(context: Context): String =
        prefs(context).getString(PREF_KEY_FCM_DEVICE_TOKEN, "").orEmpty()

    fun setFcmDeviceToken(context: Context, token: String) {
        prefs(context).edit().putString(PREF_KEY_FCM_DEVICE_TOKEN, token).apply()
    }

    // ── Muted chats / channel notification opt-ins ────────────────────

    private fun getCsvSet(context: Context, key: String): Set<String> =
        prefs(context).getString(key, "").orEmpty()
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()

    private fun putCsvSet(context: Context, key: String, values: Set<String>) {
        prefs(context).edit()
            .putString(key, values.joinToString(",") { it.trim() })
            .apply()
    }

    /** Newest-first list of `source:timestamp` keys of distro copies already stored (cap 500). */
    const val PREF_KEY_DISTRO_SEEN = "distro_seen"
    /** Comma-separated addresses whose announce carried the distro flag (RFed SPEC §17.10). */
    const val PREF_KEY_DISTRO_CONTACTS = "distro_contacts"

    /** Record a fan-out copy; false when this copy was already stored. */
    @Synchronized
    fun markDistroSeen(context: Context, key: String): Boolean {
        val raw = prefs(context).getString(PREF_KEY_DISTRO_SEEN, "") ?: ""
        val existing = if (raw.isEmpty()) emptyList() else raw.split('\n')
        if (existing.contains(key)) return false
        val next = DistroCodec.appendSeen(existing, key)
        prefs(context).edit().putString(PREF_KEY_DISTRO_SEEN, next.joinToString("\n")).apply()
        return true
    }

    /**
     * Whether [key] is recorded, without recording it: the group branches
     * check first and record only once the message is kept, never when it is
     * held (GROUPS-DISTRO-DESIGN.md §6.2).
     */
    fun hasDistroSeen(context: Context, key: String): Boolean {
        val raw = prefs(context).getString(PREF_KEY_DISTRO_SEEN, "") ?: ""
        return raw.isNotEmpty() && raw.split('\n').contains(key)
    }

    /**
     * Un-record a fan-out copy that was dropped: nothing of it is kept, so a
     * later copy is judged again (RFed SPEC §17.12 "Receiving": only a message
     * held, applied, an own echo or stale, is recorded as seen).
     */
    @Synchronized
    fun forgetDistroSeen(context: Context, key: String) {
        val raw = prefs(context).getString(PREF_KEY_DISTRO_SEEN, "") ?: ""
        if (raw.isEmpty()) return
        val existing = raw.split('\n')
        if (!existing.contains(key)) return
        prefs(context).edit().putString(PREF_KEY_DISTRO_SEEN, existing.filter { it != key }.joinToString("\n")).apply()
    }

    /**
     * Every address whose past announce carried the distro flag: what the send
     * path takes as a distro, and the distros a sender watches for at start
     * ([DistroOffline.start], RFed SPEC §17.15).
     */
    fun getDistroContacts(context: Context): Set<String> = getCsvSet(context, PREF_KEY_DISTRO_CONTACTS)
    fun isDistroContact(context: Context, destHashHex: String): Boolean =
        getDistroContacts(context).contains(destHashHex.lowercase())
    fun setDistroContact(context: Context, destHashHex: String, isDistro: Boolean) {
        val current = getDistroContacts(context).toMutableSet()
        if (isDistro) current.add(destHashHex.lowercase()) else current.remove(destHashHex.lowercase())
        putCsvSet(context, PREF_KEY_DISTRO_CONTACTS, current)
    }

    // ── Offline use of a distro address (RFed SPEC §17.15) ─────────────
    /** The offline toggle: off by default (James, 2026-11-17). */
    const val PREF_KEY_DISTRO_OFFLINE = "distro_offline_enabled"
    /** `distro_direct_random:<distro hex>`: this device's random part for that distro. */
    private const val PREF_KEY_DISTRO_DIRECT_RANDOM = "distro_direct_random:"
    /** `distro_direct_kept:<distro hex>`: the random parts of that distro's offline addresses a sender keeps. */
    private const val PREF_KEY_DISTRO_DIRECT_KEPT = "distro_direct_kept:"

    /**
     * Offline use of the distro address (RFed SPEC §17.15): while this is on
     * and the device can reach neither RFed nor the internet, it holds an
     * offline address of its own and announces it on its mesh connections, so
     * senders nearby can reach it directly. Off by default; it may stay on.
     */
    fun isDistroOfflineEnabled(context: Context): Boolean =
        prefs(context).getBoolean(PREF_KEY_DISTRO_OFFLINE, false)

    fun setDistroOfflineEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(PREF_KEY_DISTRO_OFFLINE, enabled).apply()
    }

    /**
     * This device's random part for the distro [distroHex] (§17.15): 16
     * lowercase hex characters from 8 random bytes, made the first time and
     * kept, so its offline address stays the same across offline periods and
     * restarts. Null when storage refused to keep a new one: an address that
     * would change at the next start is never held.
     */
    @Synchronized
    fun distroOfflineRandom(context: Context, distroHex: String): String? {
        val key = PREF_KEY_DISTRO_DIRECT_RANDOM + distroHex.lowercase()
        prefs(context).getString(key, null)?.takeIf(DistroOfflineRules::isRandomPart)?.let { return it }
        val bytes = ByteArray(8).also { java.security.SecureRandom().nextBytes(it) }
        val random = bytes.joinToString("") { "%02x".format(it) }
        return if (prefs(context).edit().putString(key, random).commit()) random else null
    }

    /** The random parts of [distroHex]'s offline addresses this device keeps as a sender (§17.15). */
    fun distroOfflineKept(context: Context, distroHex: String): Set<String> =
        getCsvSet(context, PREF_KEY_DISTRO_DIRECT_KEPT + distroHex.lowercase())

    /** Keep [random] as an offline address of [distroHex]; false when it was kept already. */
    @Synchronized
    fun keepDistroOfflineAddress(context: Context, distroHex: String, random: String): Boolean {
        val key = PREF_KEY_DISTRO_DIRECT_KEPT + distroHex.lowercase()
        val current = getCsvSet(context, key)
        if (random in current) return false
        putCsvSet(context, key, current + random)
        return true
    }

    // ── Groups the user rejected or left ──────────────────────────────

    /** Oldest-first group ids the user declined or left ([ClosedGroups]), one per line. */
    const val PREF_KEY_CLOSED_GROUPS = "closed_groups"

    private fun closedGroups(context: Context): List<String> =
        prefs(context).getString(PREF_KEY_CLOSED_GROUPS, "").orEmpty().split('\n').filter { it.isNotEmpty() }

    /** The user declined or left group [groupId]: for good (a later invite to it is ignored). */
    @Synchronized
    fun closeGroup(context: Context, groupId: String) {
        val next = ClosedGroups.record(closedGroups(context), groupId.lowercase())
        prefs(context).edit().putString(PREF_KEY_CLOSED_GROUPS, next.joinToString("\n")).apply()
    }

    fun isGroupClosed(context: Context, groupId: String): Boolean =
        groupId.lowercase() in closedGroups(context)

    // ── Groups for distro holders (GROUPS-DISTRO-DESIGN.md §6.5, §9.1, §10.2) ──

    /** Oldest-first ids of invites to the distro the privacy filter dropped ([FilteredInvites]), one per line. */
    const val PREF_KEY_FILTERED_INVITES = "filtered_group_invites"

    private fun lines(context: Context, key: String): List<String> =
        prefs(context).getString(key, "").orEmpty().split('\n').filter { it.isNotEmpty() }

    private fun putLines(context: Context, key: String, values: List<String>) {
        prefs(context).edit().putString(key, values.joinToString("\n")).apply()
    }

    /**
     * The privacy filter dropped an invite to the distro for [groupId]: group
     * traffic for it is never held from now on (the filter has decided, and
     * spends nothing more on that group), until a group sync makes it held here.
     */
    @Synchronized
    fun filterInvite(context: Context, groupId: String) {
        putLines(context, PREF_KEY_FILTERED_INVITES, FilteredInvites.record(lines(context, PREF_KEY_FILTERED_INVITES), groupId.lowercase()))
    }

    fun isInviteFiltered(context: Context, groupId: String): Boolean =
        groupId.lowercase() in lines(context, PREF_KEY_FILTERED_INVITES)

    /** The group became held here from a group sync: its id leaves the filtered-invite set (§11.2). */
    @Synchronized
    fun unfilterInvite(context: Context, groupId: String) {
        val current = lines(context, PREF_KEY_FILTERED_INVITES)
        val id = groupId.lowercase()
        if (id in current) putLines(context, PREF_KEY_FILTERED_INVITES, current.filter { it != id })
    }

    private fun leftKey(distroHex: String) = "group_left_${distroHex.lowercase()}"

    /** This device's `left` list for distro [distroHex]: the D-groups it holds as left by D, most recent first, at most 32 (§10.2). */
    fun groupsLeftBy(context: Context, distroHex: String): List<String> = lines(context, leftKey(distroHex))

    /** [ids] are held as left by [distroHex] from now on, as the most recent. */
    @Synchronized
    fun recordGroupsLeft(context: Context, distroHex: String, ids: List<String>) {
        if (ids.isEmpty()) return
        putLines(context, leftKey(distroHex), DistroGroupSync.recordLeft(groupsLeftBy(context, distroHex), ids))
    }

    private fun siblingsKey(distroHex: String) = "distro_siblings_${distroHex.lowercase()}"
    /** The distros a set of known siblings is kept for, one per line. */
    private const val PREF_KEY_SIBLING_SETS = "distro_sibling_sets"

    /** The known siblings of [distroHex] (§9.1): learned from the `fields[0xFD]` of D-signed syncs, never queried. */
    fun distroSiblings(context: Context, distroHex: String): Set<String> = lines(context, siblingsKey(distroHex)).toSet()

    /** [sibling] sent a D-signed sync for [distroHex]; true when it was not known yet. */
    @Synchronized
    fun learnDistroSibling(context: Context, distroHex: String, sibling: String): Boolean {
        val d = distroHex.lowercase()
        val known = lines(context, siblingsKey(d))
        if (sibling in known) return false
        putLines(context, siblingsKey(d), known + sibling)
        val sets = lines(context, PREF_KEY_SIBLING_SETS)
        if (d !in sets) putLines(context, PREF_KEY_SIBLING_SETS, sets + d)
        return true
    }

    /** The distros a set of known siblings is kept for. */
    fun distrosWithSiblings(context: Context): List<String> = lines(context, PREF_KEY_SIBLING_SETS)

    /** Drop the known siblings of [distroHex] (it was given up and no group here has it as its own address, §8.7). */
    @Synchronized
    fun forgetDistroSiblings(context: Context, distroHex: String) {
        val d = distroHex.lowercase()
        prefs(context).edit().remove(siblingsKey(d)).apply()
        putLines(context, PREF_KEY_SIBLING_SETS, lines(context, PREF_KEY_SIBLING_SETS).filter { it != d })
    }

    fun getMutedChatIds(context: Context): Set<String> =
        getCsvSet(context, PREF_KEY_MUTED_CHAT_IDS)

    fun isChatMuted(context: Context, chatId: String): Boolean =
        getMutedChatIds(context).contains(chatId)

    fun setChatMuted(context: Context, chatId: String, muted: Boolean) {
        val current = getMutedChatIds(context).toMutableSet()
        if (muted) current.add(chatId) else current.remove(chatId)
        putCsvSet(context, PREF_KEY_MUTED_CHAT_IDS, current)
    }

    fun getChannelNotificationsOn(context: Context): Set<String> =
        getCsvSet(context, PREF_KEY_CHANNEL_NOTIFICATIONS_ON)

    fun isChannelNotificationsEnabled(context: Context, channelHashHex: String): Boolean =
        getChannelNotificationsOn(context).contains(channelHashHex.lowercase())

    fun setChannelNotificationsEnabled(context: Context, channelHashHex: String, enabled: Boolean) {
        val current = getChannelNotificationsOn(context).toMutableSet()
        val key = channelHashHex.lowercase()
        if (enabled) current.add(key) else current.remove(key)
        putCsvSet(context, PREF_KEY_CHANNEL_NOTIFICATIONS_ON, current)
    }

    // ---- Per-channel push wakeup (rfed.notify registration) ----
    //
    // When push is enabled the device registers with the rfed.notify destination so a
    // silent push is fired for every new channel message (waking the app to pull it).
    // Push is opt-in: a freshly joined channel has no entry until the user toggles it on.

    fun getChannelPushEnabled(context: Context): Set<String> =
        getCsvSet(context, PREF_KEY_CHANNEL_PUSH_ENABLED)

    fun isChannelPushEnabled(context: Context, channelHashHex: String): Boolean =
        getChannelPushEnabled(context).contains(channelHashHex.lowercase())

    fun setChannelPushEnabled(context: Context, channelHashHex: String, enabled: Boolean) {
        val current = getChannelPushEnabled(context).toMutableSet()
        val key = channelHashHex.lowercase()
        if (enabled) current.add(key) else current.remove(key)
        putCsvSet(context, PREF_KEY_CHANNEL_PUSH_ENABLED, current)
    }
}
