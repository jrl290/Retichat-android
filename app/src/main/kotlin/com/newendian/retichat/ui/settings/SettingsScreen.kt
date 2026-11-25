package com.newendian.retichat.ui.settings

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.newendian.retichat.ServiceState
import com.newendian.retichat.bridge.RetichatBridge
import com.newendian.retichat.data.db.entity.InterfaceConfigEntity
import com.newendian.retichat.service.ConnectionStateManager
import com.newendian.retichat.service.DefaultEndpointManager
import com.newendian.retichat.service.DisplayNameSettings
import com.newendian.retichat.service.LocalNetwork
import com.newendian.retichat.service.RTNodeBluetooth
import com.newendian.retichat.service.RTNodeBluetoothStatus
import com.newendian.retichat.service.RfedBackup
import com.newendian.retichat.service.UserPreferences
import org.json.JSONObject

/**
 * Changes on this page wait for Apply, as on iOS (James, 2026-10-19:
 * "Settings are adjusted but not applied until the user presses the Apply
 * button"): the cards edit the view model's draft, Apply saves it and
 * restarts the stack when a change needs it (there is no Restart button),
 * and leaving with the draft changed asks to revert first.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    viewModel: SettingsViewModel,
    onOpenIdentity: () -> Unit = {},
) {
    val state by viewModel.serviceState.collectAsState()
    val saved by viewModel.saved.collectAsState()
    val draft by viewModel.draft.collectAsState()
    val applying by viewModel.applying.collectAsState()
    val changed = hasChanges(saved, draft)

    var showAddDialog by remember { mutableStateOf(false) }
    var editingInterface by remember { mutableStateOf<InterfaceConfigEntity?>(null) }
    var showRevertDialog by remember { mutableStateOf(false) }

    // The back arrow and Android's back both ask first when there are changes.
    fun leave() {
        if (changed) showRevertDialog = true else onBack()
    }
    BackHandler(enabled = changed) { showRevertDialog = true }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = { leave() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    TextButton(
                        onClick = { viewModel.apply() },
                        enabled = changed && draft?.valid == true && !applying,
                    ) {
                        Text("Apply")
                    }
                },
            )
        },
    ) { padding ->
        val values = draft
        val applied = saved
        if (values == null || applied == null) return@Scaffold
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            // ---- Section: Service Status ----
            item {
                ServiceStatusCard(state = state)
            }

            // ---- Section: Identity (device + distro addresses), as on retichat.com ----
            item {
                IdentityNavRow(onClick = onOpenIdentity)
            }

            // ---- Section: Display names (announce, message, channel; DISPLAY_NAMES.md §6) ----
            item {
                ProfileCard(
                    name = values::name,
                    onNameChange = { kind, name -> viewModel.edit { it.withName(kind, name) } },
                )
            }

            // ---- Section: Privacy ----
            item {
                PrivacyCard(
                    filterStrangers = values.filterStrangers,
                    onFilterStrangersChange = { on -> viewModel.edit { it.copy(filterStrangers = on) } },
                )
            }

            // ---- Section: RFed node + LXMF Propagation ----
            item {
                RfedConfigCard(
                    nodeHash = values.rfedNodeHash,
                    lxmfPropOverride = values.lxmfPropOverride,
                    backupOn = values.backupOn,
                    backupAutomatic = values.backupAutomatic,
                    backupNodeHash = values.backupNodeHash,
                    backupProblem = values.backupNodeProblem,
                    onNodeHashChange = { hash -> viewModel.edit { it.copy(rfedNodeHash = hash) } },
                    onLxmfPropOverrideChange = { hash -> viewModel.edit { it.copy(lxmfPropOverride = hash) } },
                    onBackupOnChange = { on -> viewModel.edit { it.copy(backupOn = on) } },
                    onBackupAutomaticChange = { on -> viewModel.edit { it.copy(backupAutomatic = on) } },
                    onBackupNodeHashChange = { hash -> viewModel.edit { it.copy(backupNodeHash = hash) } },
                )
            }

            // ---- Section: Interfaces ----
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Interfaces",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        modifier = Modifier.weight(1f),
                    )
                    FilledTonalIconButton(onClick = { showAddDialog = true }) {
                        Icon(Icons.Default.Add, contentDescription = "Add interface")
                    }
                }
            }

            // Default TCP endpoint (always shown)
            item {
                DefaultTcpCard(
                    enabled = values.defaultTcp,
                    onEnabledChange = { on -> viewModel.edit { it.copy(defaultTcp = on) } },
                )
            }

            // AutoInterface: Reticulum devices on the same network (always
            // shown, second: James, 2026-10-19)
            item {
                LocalNetworkCard(
                    enabled = values.localNetwork,
                    applied = applied.localNetwork,
                    onEnabledChange = { on -> viewModel.edit { it.copy(localNetwork = on) } },
                )
            }

            // Bluetooth to any RTNode in range (always shown)
            item {
                RTNodeBluetoothCard(
                    enabled = values.rtnodeBluetooth,
                    applied = applied.rtnodeBluetooth,
                    onEnabledChange = { on -> viewModel.edit { it.copy(rtnodeBluetooth = on) } },
                )
            }

            items(values.interfaces, key = { it.id }) { iface ->
                InterfaceRow(
                    iface = iface,
                    onToggle = { on -> viewModel.edit { it.withInterfaceEnabled(iface.id, on) } },
                    onEdit = { editingInterface = iface },
                    onDelete = { viewModel.edit { it.withoutInterface(iface.id) } },
                )
            }

            // ---- Section: About ----
            item {
                HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))
                Text(
                    "About",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
            item {
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Text("Retichat", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "Powered by Reticulum + LXMF (Rust)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }

    // ---- Add dialog ----
    if (showAddDialog) {
        InterfaceEditorDialog(
            existing = null,
            onDismiss = { showAddDialog = false },
            onSave = { entity ->
                viewModel.edit { it.withInterfaceAdded(entity) }
                showAddDialog = false
            },
        )
    }

    // ---- Edit dialog ----
    editingInterface?.let { existing ->
        InterfaceEditorDialog(
            existing = existing,
            onDismiss = { editingInterface = null },
            onSave = { entity ->
                viewModel.edit { it.withInterfaceSaved(entity) }
                editingInterface = null
            },
        )
    }

    // ---- Leaving with changes (iOS's "Unsaved Changes" alert) ----
    if (showRevertDialog) {
        AlertDialog(
            onDismissRequest = { showRevertDialog = false },
            title = { Text("Unsaved Changes") },
            text = { Text("Revert to your original settings and go back?") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRevertDialog = false
                        viewModel.revert()
                        onBack()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) {
                    Text("Revert")
                }
            },
            dismissButton = {
                TextButton(onClick = { showRevertDialog = false }) {
                    Text("Cancel")
                }
            },
        )
    }
}

// ---- Interface row ----

@Composable
private fun InterfaceRow(
    iface: InterfaceConfigEntity,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val spec = InterfaceTypes.forType(iface.type)
    val typeLabel = spec?.label ?: iface.type
    val summary = buildSummary(iface)

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clickable(onClick = onEdit),
        colors = CardDefaults.cardColors(
            containerColor = if (iface.enabled)
                MaterialTheme.colorScheme.surfaceContainerHigh
            else
                MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Toggle
            Switch(
                checked = iface.enabled,
                onCheckedChange = onToggle,
            )
            Spacer(Modifier.width(12.dp))

            // Info
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = iface.name,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                )
                Text(
                    text = typeLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                if (summary.isNotEmpty()) {
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        maxLines = 1,
                    )
                }
            }

            // Edit
            IconButton(onClick = onEdit) {
                Icon(
                    Icons.Default.Edit,
                    contentDescription = "Edit",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // Delete
            IconButton(onClick = onDelete) {
                Icon(
                    Icons.Default.Delete,
                    contentDescription = "Delete",
                    tint = MaterialTheme.colorScheme.error.copy(alpha = 0.7f),
                )
            }
        }
    }
}

// ---- Add / Edit dialog ----

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun InterfaceEditorDialog(
    existing: InterfaceConfigEntity?,
    onDismiss: () -> Unit,
    onSave: (InterfaceConfigEntity) -> Unit,
) {
    val isEdit = existing != null

    // Selected type
    var selectedTypeIndex by remember {
        mutableIntStateOf(
            if (existing != null) InterfaceTypes.ALL.indexOfFirst { it.type == existing.type }.coerceAtLeast(0)
            else 0
        )
    }
    val spec = InterfaceTypes.ALL[selectedTypeIndex]

    // Name
    var name by remember { mutableStateOf(existing?.name ?: "") }

    // Field values
    val fieldValues = remember {
        val initial = mutableMapOf<String, String>()
        val json = try { JSONObject(existing?.configJson ?: "{}") } catch (_: Exception) { JSONObject() }
        spec.fields.forEach { f ->
            initial[f.key] = json.optString(f.key, f.default)
        }
        mutableStateMapOf(*initial.toList().toTypedArray())
    }

    // When type changes, reset field values to defaults
    LaunchedEffect(selectedTypeIndex) {
        if (!isEdit) {
            fieldValues.clear()
            spec.fields.forEach { f -> fieldValues[f.key] = f.default }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isEdit) "Edit Interface" else "Add Interface") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Type selector (only when adding)
                if (!isEdit) {
                    var expanded by remember { mutableStateOf(false) }
                    ExposedDropdownMenuBox(
                        expanded = expanded,
                        onExpandedChange = { expanded = it },
                    ) {
                        OutlinedTextField(
                            value = spec.label,
                            onValueChange = {},
                            readOnly = true,
                            label = { Text("Type") },
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .menuAnchor(),
                            shape = MaterialTheme.shapes.medium,
                        )
                        ExposedDropdownMenu(
                            expanded = expanded,
                            onDismissRequest = { expanded = false },
                        ) {
                            InterfaceTypes.ALL.forEachIndexed { idx, typeSpec ->
                                DropdownMenuItem(
                                    text = { Text(typeSpec.label) },
                                    onClick = {
                                        selectedTypeIndex = idx
                                        expanded = false
                                    },
                                )
                            }
                        }
                    }
                }

                // Name
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Interface Name") },
                    placeholder = { Text("e.g. Home Server") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words),
                )

                // Dynamic fields for selected type
                spec.fields.forEach { field ->
                    OutlinedTextField(
                        value = fieldValues[field.key] ?: "",
                        onValueChange = { fieldValues[field.key] = it },
                        label = { Text(field.label) },
                        placeholder = { Text(field.hint) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.medium,
                        keyboardOptions = if (field.isNumber)
                            KeyboardOptions(keyboardType = KeyboardType.Number)
                        else KeyboardOptions.Default,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val json = JSONObject()
                    fieldValues.forEach { (k, v) -> json.put(k, v) }
                    onSave(
                        InterfaceConfigEntity(
                            id = existing?.id ?: 0,
                            name = name.ifBlank { spec.label },
                            type = spec.type,
                            enabled = existing?.enabled ?: true,
                            configJson = json.toString(),
                            createdAt = existing?.createdAt ?: System.currentTimeMillis(),
                        )
                    )
                },
                enabled = name.isNotBlank() || !isEdit,
            ) {
                Text(if (isEdit) "Save" else "Add")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

// ---- Display names card (LXMF-rust/DISPLAY_NAMES.md §6) ----

@Composable
private fun ProfileCard(
    name: (DisplayNameSettings.Kind) -> String,
    onNameChange: (DisplayNameSettings.Kind, String) -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                "Profile",
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
            )
            Spacer(Modifier.height(12.dp))
            DisplayNameField(
                label = "Announce Display Name",
                hint = "Public. Sent in your announces to the whole network, including other " +
                    "Reticulum apps. Leave empty to stay anonymous.",
                value = name(DisplayNameSettings.Kind.ANNOUNCE),
                onValueChange = { onNameChange(DisplayNameSettings.Kind.ANNOUNCE, it) },
            )
            Spacer(Modifier.height(12.dp))
            DisplayNameField(
                label = "Message Display Name",
                hint = "Sent inside your messages, only to the people you message.",
                value = name(DisplayNameSettings.Kind.MESSAGE),
                onValueChange = { onNameChange(DisplayNameSettings.Kind.MESSAGE, it) },
            )
            Spacer(Modifier.height(12.dp))
            DisplayNameField(
                label = "Channel Display Name",
                hint = "Shown on your channel posts. Anyone who can read a channel can see it. " +
                    "Leave empty to post without a name.",
                value = name(DisplayNameSettings.Kind.CHANNEL),
                onValueChange = { onNameChange(DisplayNameSettings.Kind.CHANNEL, it) },
            )
        }
    }
}

/**
 * One of the three names. Typing edits the page's copy; Apply saves it,
 * cleaned by the Rust cleaner and applied to the running router at once
 * (DisplayNameSettings), and the field then shows the cleaned name, exactly
 * what goes out.
 */
@Composable
private fun DisplayNameField(
    label: String,
    hint: String,
    value: String,
    onValueChange: (String) -> Unit,
) {
    val focusManager = LocalFocusManager.current

    Text(
        label,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        placeholder = { Text("Not set") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.Words,
            imeAction = ImeAction.Done,
        ),
        keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
    )
    Spacer(Modifier.height(4.dp))
    Text(
        hint,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
    )
}

@Composable
private fun PrivacyCard(filterStrangers: Boolean, onFilterStrangersChange: (Boolean) -> Unit) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                "Privacy",
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
            )
            Spacer(Modifier.height(8.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Privacy filter",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        "Only accept messages from contacts you have explicitly added",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = filterStrangers,
                    onCheckedChange = onFilterStrangersChange,
                )
            }
        }
    }
}

// ---- Push delivery info card (replaces former PersistentConnectionCard) ----

@Composable
private fun PushDeliveryInfoCard() {
    val context = LocalContext.current
    val tokenSet = remember { UserPreferences.getFcmDeviceToken(context).isNotEmpty() }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                "Background delivery",
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
            )
            Spacer(Modifier.height(2.dp))
            Text(
                if (tokenSet) "Push registered \u2014 messages wake the app on arrival."
                else "Push not yet registered. Open the app while online.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "Retichat now uses Firebase Cloud Messaging instead of a " +
                    "persistent foreground service. The app sleeps when not " +
                    "in use and wakes briefly when the rfed bridge has new " +
                    "traffic for you.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
            )
        }
    }
}

// ---- Default TCP card ----

@Composable
private fun DefaultTcpCard(enabled: Boolean, onEnabledChange: (Boolean) -> Unit) {
    // The three the running stack uses, picked at its start; none when the
    // user's own interfaces are in use.
    val endpoints by DefaultEndpointManager.inUse.collectAsState()
    val endpointText = remember(endpoints) {
        endpoints.joinToString("\n") { "${it.first}:${it.second}" }
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (enabled)
                MaterialTheme.colorScheme.surfaceContainerHigh
            else
                MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Switch(
                checked = enabled,
                onCheckedChange = onEnabledChange,
            )
            Spacer(Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = DefaultEndpointManager.DEFAULT_NAME,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                )
                Text(
                    text = "TCP Client",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                if (endpointText.isNotEmpty()) {
                    Text(
                        text = endpointText,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    )
                }
                Text(
                    text = "Used only when no other interfaces are configured.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                )
            }
        }
    }
}

// ---- Nearby RTNode (Bluetooth) card ----

/**
 * On/off for the Bluetooth link to any RTNode in range (RTNodeBluetooth);
 * there is nothing to set up. Off by default, and turning it on is the only
 * place the app asks for the Bluetooth (Nearby devices) permission. Granted,
 * the switch turns on, and Apply starts Bluetooth on the running stack with
 * no restart (StackRuntime.applyRtnodeBluetoothSetting). Denied, it stays
 * off and says why; when Android may not show the request again, the card
 * offers Retichat's system settings, and a grant made there turns it on when
 * the user comes back. Off, Apply stops it. [enabled] is the page's value,
 * [applied] the saved one; the last line is the live status.
 */
@Composable
private fun RTNodeBluetoothCard(enabled: Boolean, applied: Boolean, onEnabledChange: (Boolean) -> Unit) {
    val context = LocalContext.current
    // Saveable: the permission dialog and the system settings are other
    // activities, and this one can be recreated while they are in front.
    var permitted by rememberSaveable { mutableStateOf(RTNodeBluetooth.hasPermissions(context)) }
    // Why the last permission request left it off; null when none did.
    var refusal by rememberSaveable { mutableStateOf<String?>(null) }
    // Android may not show the permission request again: only Retichat's
    // system settings can grant it for certain.
    var blocked by rememberSaveable { mutableStateOf(false) }
    // Android would have explained the request before it was made: the user
    // had denied it once, and a second denial is final.
    var rationaleBefore by rememberSaveable { mutableStateOf(false) }
    // Sent to the system settings from here: on when the user comes back
    // with the permission granted.
    var awaitingSystemSettings by rememberSaveable { mutableStateOf(false) }
    val status by RTNodeBluetooth.status.collectAsState()

    // Only ever called with the permissions granted.
    fun turnOn() {
        refusal = null
        blocked = false
        onEnabledChange(true)
    }

    fun turnOff() {
        onEnabledChange(false)
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        permitted = RTNodeBluetooth.hasPermissions(context)
        if (permitted) {
            turnOn()
            return@rememberLauncherForActivityResult
        }
        // Denied. With a rationale Android will ask again next time. Without
        // one it will not, unless this was the first request and the user
        // dismissed it; the two look the same from here, so the card offers
        // the system settings either way and says only what is certain.
        val rationaleAfter = context.bluetoothPermissionRationale()
        blocked = !rationaleAfter
        refusal = when {
            rationaleAfter ->
                "Off: Retichat needs the Nearby devices permission to find an " +
                    "RTNode and connect to it over Bluetooth. Turn this on again " +
                    "to be asked again."
            rationaleBefore ->
                "Off: Android will not ask for the Nearby devices permission " +
                    "again. Allow it in Retichat's system settings to use Bluetooth."
            else ->
                "Off: Retichat does not have the Nearby devices permission. If " +
                    "Android does not ask for it when you turn this on, allow it " +
                    "in Retichat's system settings."
        }
        if (enabled) turnOff()
    }

    fun askForPermission() {
        rationaleBefore = context.bluetoothPermissionRationale()
        permissionLauncher.launch(RTNodeBluetooth.PERMISSIONS)
    }

    // Back from the system settings (or the permission dialog): a grant
    // made there turns it on; one withdrawn there shows here.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        val now = RTNodeBluetooth.hasPermissions(context)
        val grantedSince = now && !permitted
        permitted = now
        if (grantedSince && (enabled || awaitingSystemSettings)) turnOn()
        awaitingSystemSettings = false
    }

    val statusText = refusal ?: if (!enabled) "Off" else if (!permitted) {
        "Bluetooth permission not granted"
    } else if (!applied) {
        "On after Apply"
    } else when (val s = status) {
        RTNodeBluetoothStatus.Off -> "Not running"
        RTNodeBluetoothStatus.Searching -> "Looking for an RTNode in range"
        RTNodeBluetoothStatus.Connecting -> "Connecting…"
        is RTNodeBluetoothStatus.Connected -> "Connected to RTNode ${s.node}"
        is RTNodeBluetoothStatus.Unavailable -> s.reason
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (enabled)
                MaterialTheme.colorScheme.surfaceContainerHigh
            else
                MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Switch(
                checked = enabled,
                onCheckedChange = { newValue ->
                    when {
                        !newValue -> {
                            refusal = null
                            turnOff()
                        }
                        RTNodeBluetooth.hasPermissions(context) -> {
                            permitted = true
                            turnOn()
                        }
                        // Stays off until the request comes back granted.
                        else -> askForPermission()
                    }
                },
            )
            Spacer(Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Nearby RTNode",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                )
                Text(
                    text = "Bluetooth",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                )
                if (blocked) {
                    TextButton(
                        onClick = {
                            awaitingSystemSettings = context.openAppSystemSettings()
                            if (!awaitingSystemSettings) {
                                refusal = "Off: Retichat's system settings did not open. Allow " +
                                    "Nearby devices for Retichat in Android's Settings, under Apps."
                            }
                        },
                        contentPadding = PaddingValues(0.dp),
                    ) { Text("Open settings") }
                } else if (enabled && !permitted) {
                    // Withdrawn since it was turned on.
                    TextButton(
                        onClick = { askForPermission() },
                        contentPadding = PaddingValues(0.dp),
                    ) { Text("Allow Bluetooth") }
                }
            }
        }
    }
}

// ---- Local network (AutoInterface) card ----

/**
 * On/off for the built-in AutoInterface (James, 2026-10-19): finds other
 * Reticulum devices on the same Wi-Fi or Ethernet network and talks to them
 * directly. Can't be removed, off by default. Turning it on asks for the local
 * network permission where Android has one (LocalNetwork.needsPermission:
 * Android 17 with targetSdk 37; below that Android grants it with INTERNET).
 * Granted (or not needed), the switch turns on, and Apply restarts the stack
 * with the interface in its config; off, Apply restarts it without. Denied,
 * it stays off and says why, offering Retichat's system settings when Android
 * won't ask again. [enabled] is the page's value, [applied] the saved one;
 * the last line is the live status: how many devices it has found.
 */
@Composable
private fun LocalNetworkCard(enabled: Boolean, applied: Boolean, onEnabledChange: (Boolean) -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as com.newendian.retichat.RetichatApp
    // Saveable: the permission dialog and the system settings are other
    // activities, and this one can be recreated while they are in front.
    var refusal by rememberSaveable { mutableStateOf<String?>(null) }
    var blocked by rememberSaveable { mutableStateOf(false) }
    var awaitingSystemSettings by rememberSaveable { mutableStateOf(false) }
    val state by app.serviceState.collectAsState()

    fun setEnabled(on: Boolean) {
        onEnabledChange(on)
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            refusal = null
            blocked = false
            setEnabled(true)
            return@rememberLauncherForActivityResult
        }
        val rationale = context.findActivity()?.let {
            ActivityCompat.shouldShowRequestPermissionRationale(it, LocalNetwork.PERMISSION)
        } ?: false
        blocked = !rationale
        refusal = if (rationale) {
            "Off: Retichat needs the local network permission to find Reticulum " +
                "devices on this network. Turn this on again to be asked again."
        } else {
            "Off: Retichat does not have the local network permission. If Android " +
                "does not ask for it when you turn this on, allow it in Retichat's system settings."
        }
    }

    // Back from the system settings: a grant made there turns it on.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (awaitingSystemSettings && !LocalNetwork.needsPermission(context)) {
            refusal = null
            blocked = false
            if (!enabled) setEnabled(true)
        }
        awaitingSystemSettings = false
    }

    val peers = state.autoInterfacePeers
    val statusText = refusal ?: when {
        !enabled -> "Off"
        LocalNetwork.needsPermission(context) -> "Local network permission not granted"
        !applied -> "On after Apply"
        !state.isInitialized -> "Starting…"
        peers == 0 -> "Looking for Reticulum devices on this network"
        peers == 1 -> "1 device found on this network"
        else -> "$peers devices found on this network"
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (enabled)
                MaterialTheme.colorScheme.surfaceContainerHigh
            else
                MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Switch(
                checked = enabled,
                onCheckedChange = { newValue ->
                    when {
                        !newValue -> {
                            refusal = null
                            setEnabled(false)
                        }
                        !LocalNetwork.needsPermission(context) -> {
                            refusal = null
                            setEnabled(true)
                        }
                        // Stays off until the request comes back granted.
                        else -> permissionLauncher.launch(LocalNetwork.PERMISSION)
                    }
                },
            )
            Spacer(Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Local network",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                )
                Text(
                    text = "AutoInterface",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                )
                if (blocked) {
                    TextButton(
                        onClick = {
                            awaitingSystemSettings = context.openAppSystemSettings()
                            if (!awaitingSystemSettings) {
                                refusal = "Off: Retichat's system settings did not open. Allow " +
                                    "local network access for Retichat in Android's Settings, under Apps."
                            }
                        },
                        contentPadding = PaddingValues(0.dp),
                    ) { Text("Open settings") }
                }
            }
        }
    }
}

/** Android would explain the Bluetooth request: it was denied once, and will be asked again. */
private fun Context.bluetoothPermissionRationale(): Boolean {
    val activity = findActivity() ?: return false
    return RTNodeBluetooth.PERMISSIONS.any {
        ActivityCompat.shouldShowRequestPermissionRationale(activity, it)
    }
}

private fun Context.findActivity(): Activity? {
    var c: Context? = this
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return null
}

/**
 * Retichat's page in the system settings, where a permission can be granted.
 * False, logged, if the device has no such page to open.
 */
private fun Context.openAppSystemSettings(): Boolean {
    val intent = Intent(
        android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", packageName, null),
    )
    val activity = findActivity()
    return runCatching {
        if (activity != null) {
            activity.startActivity(intent)
        } else {
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }.onFailure { Log.e("SettingsScreen", "App system settings did not open", it) }.isSuccess
}

// ---- Drop Announces card ----

@Composable
private fun DropAnnouncesCard() {
    val context = LocalContext.current
    var enabled by remember {
        mutableStateOf(UserPreferences.isDropAnnouncesEnabled(context))
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (enabled)
                MaterialTheme.colorScheme.surfaceContainerHigh
            else
                MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Drop Announces",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    )
                    Text(
                        text = if (enabled) "Enabled" else "Disabled",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (enabled) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                    )
                }
                Spacer(Modifier.width(12.dp))
                Switch(
                    checked = enabled,
                    onCheckedChange = { newValue ->
                        enabled = newValue
                        UserPreferences.setDropAnnouncesEnabled(context, newValue)
                        com.newendian.retichat.bridge.RetichatBridge.setDropAnnounces(newValue)
                    },
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                "Silently discard inbound announces from the network. " +
                    "Saves battery and bandwidth on busy networks. " +
                    "Path responses for your own messages are always kept.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
            )
        }
    }
}

// ---- Service status card ----

@Composable
private fun ServiceStatusCard(state: ServiceState) {
    val statusColor = when {
        state.error != null -> MaterialTheme.colorScheme.error
        state.isInitialized -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
    }
    val statusText = when {
        state.error != null -> "Error"
        state.isInitialized -> "Connected"
        else -> "Not started"
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = statusColor.copy(alpha = 0.15f),
                    modifier = Modifier.padding(end = 8.dp),
                ) {
                    Text(
                        text = statusText,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                        style = MaterialTheme.typography.labelMedium,
                        color = statusColor,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }

            if (state.isInitialized) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "LXMF Address",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SelectionContainer {
                    Text(
                        text = state.identityHashHex.ifEmpty { "—" },
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    "${state.interfaceCount} interface(s) active",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                )
            }

            if (state.error != null) {
                Spacer(Modifier.height(8.dp))
                Text(
                    state.error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

// ---- RFed config card ----

/**
 * [nodeHash] and [lxmfPropOverride] are the page's values; Apply saves them
 * and restarts the stack. Under the node, its backup (RFed-spec-next RFed.md
 * §7; the plan's §7, "Settings"): the switch; "Automatic backup node" (James,
 * 2026-11-25), on for the node the RFed node names, shown once named; off for
 * the backup node field; and a line saying which node is in use while the
 * backup is activated. Apply saves them, with no restart.
 */
@Composable
private fun RfedConfigCard(
    nodeHash: String,
    lxmfPropOverride: String,
    backupOn: Boolean,
    backupAutomatic: Boolean,
    backupNodeHash: String,
    backupProblem: String?,
    onNodeHashChange: (String) -> Unit,
    onLxmfPropOverrideChange: (String) -> Unit,
    onBackupOnChange: (Boolean) -> Unit,
    onBackupAutomaticChange: (Boolean) -> Unit,
    onBackupNodeHashChange: (String) -> Unit,
) {
    val isDefaultNode = rfedNodeOrDefault(nodeHash) == UserPreferences.DEFAULT_RFED_NODE_IDENTITY_HASH
    val backupState = RfedBackup.state.collectAsState().value
    val context = LocalContext.current
    LaunchedEffect(Unit) { RfedBackup.showState(context) }

    DisposableEffect(Unit) {
        ConnectionStateManager.retainRfedNodeStatusMonitor()
        // Ask for a path now so the dot reflects reachability, not just
        // whatever happened to be in the path table.
        ConnectionStateManager.openRfedNodeLink()
        onDispose { ConnectionStateManager.releaseRfedNodeStatusMonitor() }
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "RFed Node",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                )
                Spacer(Modifier.width(8.dp))
                val nodeStatus = ConnectionStateManager.rfedNodeLinkStatusFlow.collectAsState().value
                AppLinkStatusDot(status = nodeStatus)
                Spacer(Modifier.width(6.dp))
                Text(
                    when (nodeStatus) {
                        RetichatBridge.AppLinkStatus.ACTIVE -> "Reachable"
                        RetichatBridge.AppLinkStatus.DISCONNECTED -> "No path yet"
                        else -> "Stack not started"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(12.dp))

            Text(
                "Node Identity Hash",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = nodeHash,
                onValueChange = { onNodeHashChange(it.trim().lowercase()) },
                placeholder = { Text(UserPreferences.DEFAULT_RFED_NODE_IDENTITY_HASH) },
                supportingText = {
                    Text(if (isDefaultNode) "Default RFed node" else "Custom RFed node")
                },
                singleLine = true,
                isError = nodeHash.isNotEmpty() && !isHex32(nodeHash),
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    keyboardType = KeyboardType.Ascii,
                ),
                modifier = Modifier.fillMaxWidth(),
            )

            backupState.inUse?.let { backup ->
                Text(
                    "Your RFed node can't be reached: Retichat is using your backup node $backup until it can",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }

            Spacer(Modifier.height(12.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Backup node",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        "A second RFed node keeps your channels and messages, and takes over while yours can't be reached",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = backupOn,
                    onCheckedChange = onBackupOnChange,
                )
            }

            if (backupOn) {
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "Automatic backup node",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            "Your RFed node names one for you",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = backupAutomatic,
                        onCheckedChange = onBackupAutomaticChange,
                    )
                }
            }

            if (backupOn && backupAutomatic) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "Backup RFed Node",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    backupState.automatic ?: "Not named yet: your RFed node is asked when Retichat next reaches it",
                    style = if (backupState.automatic != null) {
                        MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                    } else {
                        MaterialTheme.typography.bodySmall
                    },
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (backupOn && !backupAutomatic) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "Backup RFed Node",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = backupNodeHash,
                    onValueChange = { onBackupNodeHashChange(it.trim().lowercase()) },
                    placeholder = { Text("Node Identity Hash") },
                    supportingText = {
                        Text(
                            backupProblem ?: if (backupNodeHash.isNotEmpty()) "Your choice of backup node" else "Empty: no backup node",
                        )
                    },
                    singleLine = true,
                    isError = backupProblem != null,
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        keyboardType = KeyboardType.Ascii,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Spacer(Modifier.height(12.dp))

            Text(
                "LXMF Propagation",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = lxmfPropOverride,
                onValueChange = { onLxmfPropOverrideChange(it.trim().lowercase()) },
                placeholder = { Text("32-char hex (optional)") },
                singleLine = true,
                isError = lxmfPropOverride.isNotEmpty() && !isHex32(lxmfPropOverride),
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    keyboardType = KeyboardType.Ascii,
                ),
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(Modifier.height(8.dp))
            Text(
                "The RFed Node's public identity hash. Notify, channel, delivery, distro " +
                    "and LXMF propagation hashes are derived automatically. Leave the propagation " +
                    "field empty to use the derived address, or enter a different one to override it.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
            )

            if (!isDefaultNode) {
                Spacer(Modifier.height(12.dp))
                TextButton(
                    onClick = { onNodeHashChange(UserPreferences.DEFAULT_RFED_NODE_IDENTITY_HASH) },
                    modifier = Modifier.align(Alignment.End),
                ) {
                    Text("Use default")
                }
            }
        }
    }
}

// ---- Helpers ----

/**
 * Status dot for RFed reachability. We reuse the APP_LINK status constants
 * for color mapping: NONE=no config, ACTIVE=path present,
 * DISCONNECTED=no path.
 *
 * Color semantics follow `/memories/ui-conventions.md`:
 *   * Grey   \u2014 NONE                                 (idle / not yet attempted)
 *   * Green  \u2014 ACTIVE                               (connected)
 *   * Red    \u2014 DISCONNECTED                         (attempt made, failed)
 *
 * NEVER use Red for "unknown" / "not yet tried" \u2014 that is Grey.
 * NEVER use Green until the success condition is actually verified.
 */
@Composable
private fun AppLinkStatusDot(status: Int) {
    val color = when (status) {
        RetichatBridge.AppLinkStatus.ACTIVE -> Color(0xFF34C759)          // Green
        RetichatBridge.AppLinkStatus.DISCONNECTED -> Color(0xFFFF3B30)     // Red
        else -> Color(0xFF8E8E93)                                          // Grey (NONE)
    }
    Box(
        modifier = Modifier
            .size(10.dp)
            .background(color = color, shape = CircleShape),
    )
}

private fun buildSummary(iface: InterfaceConfigEntity): String {
    val json = try { JSONObject(iface.configJson) } catch (_: Exception) { return "" }
    return when (iface.type) {
        "TCPClientInterface" -> "${json.optString("target_host")}:${json.optString("target_port")}"
        else -> ""
    }
}
