package com.yagay.yauto.ui.editor

import android.app.AppOpsManager
import android.app.Notification
import android.bluetooth.BluetoothManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.UserManager
import android.provider.CalendarContract
import android.telephony.SubscriptionManager
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.yagay.yauto.core.registry.*
import com.yagay.yauto.ui.design.R as TextR
import com.yagay.yauto.ui.design.NavigationDialog
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class InstalledApp(val label: String, val packageName: String, val system: Boolean)

data class SystemPickerOption(
    val value: String,
    val label: String,
    val detail: String? = null,
    val relatedValues: Map<String, String> = emptyMap(),
    /** Optional source identity for an icon, never used as the selected value. */
    val iconPackage: String? = null,
    val iconComponent: String? = null,
)

internal fun inferredPickerSource(
    descriptor: FeatureDescriptor,
    field: FieldSchema,
): FieldPickerSource? {
    if (field !is FieldSchema.Text && field !is FieldSchema.Number) return null
    return when (field.key) {
        "tileSpec" -> if (descriptor.id.value.contains("qs_tile", ignoreCase = true))
            FieldPickerSource.LiveSystem else null
        "slot" -> if (descriptor.id.value.contains("qs_tile", ignoreCase = true))
            FieldPickerSource.LiveSystem else null
        "channelId", "groupId", "groupKey", "actionTitle", "actionIndex", "titleContains",
        "textContains", "notificationId", "id", "tag" -> if (
            descriptor.id.value.contains("notification", ignoreCase = true)
        ) FieldPickerSource.LiveSystem else null
        "package" -> FieldPickerSource.InstalledApp
        "component" -> if (descriptor.id.value.contains("qs_tile", ignoreCase = true))
            FieldPickerSource.LiveSystem else FieldPickerSource.Component(
            packageFieldKey = descriptor.fields.firstOrNull { it.key == "package" }?.key,
            kinds = inferredComponentKinds(descriptor.id.value),
        )
        "permission" -> descriptor.fields.firstOrNull { it.key == "package" }?.let {
            FieldPickerSource.Permission(it.key)
        }
        "subscriptionId" -> FieldPickerSource.Subscription
        "cameraId" -> FieldPickerSource.Camera
        "userId", "parentUserId" -> FieldPickerSource.AndroidUser
        "timeZone" -> FieldPickerSource.TimeZone
        "languageTag", "languageTags", "locales" -> FieldPickerSource.Locale
        "calendarId" -> FieldPickerSource.Calendar
        "imeId" -> FieldPickerSource.InputMethod
        "keyCode", "keyCode1", "keyCode2" -> FieldPickerSource.KeyCode
        "ssid" -> FieldPickerSource.WifiSsid
        "provider" -> if (descriptor.id.value.contains("location", ignoreCase = true)) {
            FieldPickerSource.LocationProvider
        } else {
            null
        }
        "address" -> if (
            descriptor.id.value.contains("bluetooth", ignoreCase = true) ||
            descriptor.id.value.contains(".ble", ignoreCase = true)
        ) {
            FieldPickerSource.BluetoothDevice
        } else {
            null
        }
        "hour" -> FieldPickerSource.Options(
            (0..23).map { FieldPickerOption(it.toString()) }
        )
        "minute" -> FieldPickerSource.Options(
            (0..59).map { FieldPickerOption(it.toString()) }
        )
        "operation" -> if (descriptor.id.value.contains("appop", ignoreCase = true)) {
            FieldPickerSource.AppOperation
        } else {
            null
        }
        "action" -> if (descriptor.id.value.contains("intent", ignoreCase = true)) {
            FieldPickerSource.IntentAction
        } else {
            null
        }
        "category" -> when {
            descriptor.id.value.contains("notification", ignoreCase = true) ->
                FieldPickerSource.NotificationCategory
            descriptor.id.value.contains("intent", ignoreCase = true) ->
                FieldPickerSource.IntentCategory
            else -> null
        }
        "class", "className", "receiverClass" -> {
            val packageKey = descriptor.fields.firstOrNull { it.key == "package" }?.key
            if (packageKey != null) {
                FieldPickerSource.Component(
                    packageFieldKey = packageKey,
                    kinds = inferredComponentKinds(descriptor.id.value),
                    valueMode = ComponentPickerValueMode.CLASS_NAME,
                )
            } else {
                null
            }
        }
        "mimeType" -> FieldPickerSource.Options(
            listOf(
                "text/plain",
                "text/html",
                "application/json",
                "application/xml",
                "application/pdf",
                "image/*",
                "audio/*",
                "video/*",
                "application/octet-stream",
                "*/*",
            ).map { FieldPickerOption(it) }
        )
        else -> null
    }
}

private fun inferredComponentKinds(descriptorId: String): Set<ComponentPickerKind> = when {
    descriptorId.contains("qs_tile", ignoreCase = true) ->
        setOf(ComponentPickerKind.QUICK_SETTINGS_TILE)
    descriptorId.contains("service", ignoreCase = true) ->
        setOf(ComponentPickerKind.SERVICE)
    descriptorId.contains("activity", ignoreCase = true) ||
        descriptorId.contains("launcher", ignoreCase = true) ->
        setOf(ComponentPickerKind.ACTIVITY)
    else -> ComponentPickerKind.entries.toSet()
}

@Composable
internal fun PickerBackedField(
    descriptorId: String,
    field: FieldSchema,
    picker: FieldPickerSource,
    allValues: Map<String, String>,
    value: String,
    enabled: Boolean,
    allowManualInput: Boolean,
    onValue: (String) -> Unit,
    onRelatedValue: (String, String) -> Unit = { _, _ -> },
    onHardwareKeyCaptured: (HardwareKeyCaptureResult) -> Unit = {},
) {
    val label = localizedFieldLabelShared(descriptorId, field)
    val context = LocalContext.current
    val captureHardwareKey = LocalHardwareKeyCapture.current
    val scope = rememberCoroutineScope()
    var showPicker by remember(picker) { mutableStateOf(false) }
    var capturingKey by remember(picker) { mutableStateOf(false) }
    var lastCapturedKey by remember(descriptorId, field.key) { mutableStateOf<HardwareKeyCaptureResult?>(null) }
    // Select-first for all device-backed parameters. A service component,
    // notification ID, tile spec or hardware key is a *choice*, not a prompt
    // to type implementation details. Keep explicit manual entry as fallback.
    var manualEntry by remember(descriptorId, field.key, picker) { mutableStateOf(false) }
    var selectedOption by remember(descriptorId, field.key, picker) {
        mutableStateOf<SystemPickerOption?>(null)
    }
    val numeric = field is FieldSchema.Number || field is FieldSchema.Duration
    val hardwareKeyField = picker == FieldPickerSource.KeyCode
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (manualEntry && allowManualInput) {
            OutlinedTextField(
                value = value,
                onValueChange = onValue,
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(),
                label = {
                    Text(
                        if (field.required) stringResource(TextR.string.editor_required_field_format, label)
                        else label
                    )
                },
                singleLine = true,
                keyboardOptions = if (numeric) {
                    KeyboardOptions(keyboardType = KeyboardType.Decimal)
                } else {
                    KeyboardOptions.Default
                },
            )
            TextButton(
                onClick = { manualEntry = false; showPicker = true },
                enabled = enabled && !capturingKey,
            ) {
                Text(stringResource(TextR.string.live_picker_choose_from_device))
            }
        } else {
            Text(
                if (field.required) stringResource(TextR.string.editor_required_field_format, label)
                else label,
                style = MaterialTheme.typography.bodyMedium,
            )
            OutlinedButton(
                onClick = { showPicker = true },
                enabled = enabled && !capturingKey,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    selectedOption?.takeIf { it.value == value }?.label
                        ?: value.ifBlank { stringResource(TextR.string.feature_picker_select_value) }
                )
            }
            if (allowManualInput) {
                TextButton(onClick = { manualEntry = true }, enabled = enabled) {
                    Text(stringResource(TextR.string.live_picker_enter_manually))
                }
            }
        }
        if (hardwareKeyField) {
            OutlinedButton(
                onClick = {
                    scope.launch {
                        capturingKey = true
                        Toast.makeText(
                            context,
                            context.getString(TextR.string.hardware_key_capture_waiting),
                            Toast.LENGTH_SHORT,
                        ).show()
                        val captured = runCatching { captureHardwareKey(10_000L) }.getOrNull()
                        lastCapturedKey = captured
                        capturingKey = false
                        if (captured == null) {
                            Toast.makeText(
                                context,
                                context.getString(TextR.string.hardware_key_capture_timeout),
                                Toast.LENGTH_LONG,
                            ).show()
                        } else {
                            if (captured.keyCode > 0) {
                                onValue(captured.keyCode.toString())
                            }
                            onHardwareKeyCaptured(captured)
                            Toast.makeText(
                                context,
                                if (captured.keyCode > 0) {
                                    context.getString(
                                        TextR.string.hardware_key_capture_result,
                                        captured.keyCode,
                                    )
                                } else if (captured.linuxEvKey > 0) {
                                    context.getString(TextR.string.hardware_key_capture_result_oem, captured.linuxEvKey)
                                } else {
                                    context.getString(TextR.string.hardware_key_capture_scan_code, captured.scanCode)
                                },
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                    }
                },
                enabled = enabled && !capturingKey,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    stringResource(
                        if (capturingKey) TextR.string.hardware_key_capture_waiting_button
                        else TextR.string.hardware_key_capture_button
                    )
                )
            }
            lastCapturedKey?.let { key ->
                if (key.keyCode <= 0) {
                    Text(
                        if (key.linuxEvKey > 0) {
                            stringResource(TextR.string.hardware_key_capture_result_oem, key.linuxEvKey)
                        } else {
                            stringResource(TextR.string.hardware_key_capture_scan_code, key.scanCode)
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
    if (showPicker && hardwareKeyField) {
        PhysicalKeyPickerDialog(
            current = value,
            onDismiss = { showPicker = false },
            onPick = { chosen ->
                selectedOption = chosen
                manualEntry = false
                onValue(chosen.value)
                showPicker = false
            },
            onRecord = {
                showPicker = false
                scope.launch {
                    capturingKey = true
                    val captured = runCatching { captureHardwareKey(10_000L) }.getOrNull()
                    lastCapturedKey = captured
                    capturingKey = false
                    if (captured != null && captured.keyCode > 0) {
                        onValue(captured.keyCode.toString())
                        onHardwareKeyCaptured(captured)
                    } else {
                        Toast.makeText(context, context.getString(TextR.string.hardware_key_capture_timeout), Toast.LENGTH_LONG).show()
                    }
                }
            },
        )
    }
    if (showPicker && !hardwareKeyField) {
        SystemValuePickerDialog(
            picker = picker,
            descriptorId = descriptorId,
            fieldKey = field.key,
            allValues = allValues,
            current = value,
            onDismiss = { showPicker = false },
            onPick = { option ->
                selectedOption = option
                manualEntry = false
                onValue(option.value)
                option.relatedValues.forEach { (key, next) ->
                    if (allValues[key].isNullOrBlank()) onRelatedValue(key, next)
                }
                showPicker = false
            },
        )
    }
}

/** A dedicated, compact physical-button selector; generic key codes stay in manual mode. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PhysicalKeyPickerDialog(
    current: String,
    onDismiss: () -> Unit,
    onPick: (SystemPickerOption) -> Unit,
    onRecord: () -> Unit,
) {
    val context = LocalContext.current
    val locale = currentEditorLocale()
    val labels = listOf(
        android.view.KeyEvent.KEYCODE_POWER to "Power",
        android.view.KeyEvent.KEYCODE_VOLUME_UP to "Volume up",
        android.view.KeyEvent.KEYCODE_VOLUME_DOWN to "Volume down",
        android.view.KeyEvent.KEYCODE_BACK to "Back",
        android.view.KeyEvent.KEYCODE_HEADSETPHOOK to "Headset",
        android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE to "Play / pause",
        android.view.KeyEvent.KEYCODE_CAMERA to "Camera",
        android.view.KeyEvent.KEYCODE_MEDIA_NEXT to "Next track",
        android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS to "Previous track",
    )
    val options = remember(locale) {
        labels.map { (code, name) ->
            val native = android.view.KeyEvent.keyCodeToString(code)
            SystemPickerOption(code.toString(), name, "$native ($code)")
        }
    }
    var selected by remember(current) { mutableStateOf(current) }
    var mode by remember { mutableIntStateOf(0) }
    var manual by remember(current) { mutableStateOf(current) }
    NavigationDialog(onBack = onDismiss) {
        Scaffold(topBar = {
            TopAppBar(
                title = { Text(stringResource(TextR.string.hardware_key_capture_button)) },
                navigationIcon = {
                    TextButton(onClick = onDismiss) { Text(stringResource(TextR.string.common_close)) }
                },
            )
        }) { padding ->
            Column(Modifier.fillMaxSize().padding(padding).padding(16.dp)) {
                TabRow(selectedTabIndex = mode) {
                    Tab(selected = mode == 0, onClick = { mode = 0 }, text = { Text(stringResource(TextR.string.live_picker_choose_from_device)) })
                    Tab(selected = mode == 1, onClick = { mode = 1 }, text = { Text(stringResource(TextR.string.hardware_key_capture_button)) })
                    Tab(selected = mode == 2, onClick = { mode = 2 }, text = { Text(stringResource(TextR.string.live_picker_enter_manually)) })
                }
                Spacer(Modifier.height(12.dp))
                when (mode) {
                    0 -> LazyColumn(Modifier.weight(1f)) {
                        items(options, key = { it.value }) { option ->
                            Row(
                                Modifier.fillMaxWidth().clickable { selected = option.value }.padding(vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(selected = selected == option.value, onClick = { selected = option.value })
                                Spacer(Modifier.width(8.dp))
                                Column {
                                    Text(option.label)
                                    Text(option.detail.orEmpty(), style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                    1 -> Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
                        Button(onClick = onRecord, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(TextR.string.hardware_key_capture_button))
                        }
                    }
                    else -> Column(Modifier.weight(1f)) {
                        OutlinedTextField(
                            value = manual,
                            onValueChange = { manual = it.filter(Char::isDigit) },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text(stringResource(TextR.string.live_picker_enter_manually)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                        )
                    }
                }
                HorizontalDivider()
                Text(android.view.KeyEvent.keyCodeToString((if (mode == 2) manual else selected).toIntOrNull() ?: 0), modifier = Modifier.padding(vertical = 12.dp))
                Button(
                    onClick = {
                        val code = if (mode == 2) manual else selected
                        val number = code.toIntOrNull()
                        if (number != null && number > 0) {
                            onPick(options.firstOrNull { it.value == code }
                                ?: SystemPickerOption(code, android.view.KeyEvent.keyCodeToString(number)))
                        }
                    },
                    enabled = (if (mode == 2) manual else selected).toIntOrNull()?.let { it > 0 } == true,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(TextR.string.feature_picker_select_value)) }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SystemValuePickerDialog(
    picker: FieldPickerSource,
    descriptorId: String,
    fieldKey: String,
    allValues: Map<String, String>,
    current: String,
    onDismiss: () -> Unit,
    onPick: (SystemPickerOption) -> Unit,
) {
    val context = LocalContext.current
    val locale = currentEditorLocale()
    val hardwareKeyCatalogLoader = LocalHardwareKeyCatalogLoader.current
    val liveSystemLoader = LocalLiveSystemFieldPicker.current
    var query by remember { mutableStateOf("") }
    var showAllAndroidKeys by remember(picker) { mutableStateOf(false) }
    var loading by remember(picker, allValues) { mutableStateOf(true) }
    var refreshSequence by remember(picker, descriptorId, fieldKey) { mutableIntStateOf(0) }
    var options by remember(picker, allValues) { mutableStateOf(emptyList<SystemPickerOption>()) }

    var unavailable by remember { mutableStateOf(false) }
    LaunchedEffect(picker, descriptorId, fieldKey, allValues, locale, hardwareKeyCatalogLoader,
        liveSystemLoader, refreshSequence) {
        loading = true
        val hardwareKeys = if (picker == FieldPickerSource.KeyCode) {
            runCatching { hardwareKeyCatalogLoader() }.getOrDefault(HardwareKeyPickerCatalog())
        } else {
            HardwareKeyPickerCatalog()
        }
        val discovered = runCatching {
            if (picker == FieldPickerSource.LiveSystem) {
                liveSystemLoader?.load(descriptorId, fieldKey, allValues).orEmpty()
            } else {
                withContext(Dispatchers.IO) {
                    loadSystemPickerOptions(context, picker, allValues, locale, hardwareKeys)
                }
            }
        }
        unavailable = discovered.isFailure || (picker == FieldPickerSource.LiveSystem &&
            liveSystemLoader == null)
        options = discovered.getOrDefault(emptyList())
        loading = false
    }

    val filtered = remember(options, query, showAllAndroidKeys) {
        val visible = if (picker == FieldPickerSource.KeyCode && !showAllAndroidKeys) {
            options.filter { option ->
                option.value.toIntOrNull() in setOf(26, 24, 25, 27, 80, 79, 85, 87, 88, 126, 127, 4, 3, 187, 219, 231) ||
                    option.detail.orEmpty().contains("KeyCode ")
            }
        } else options
        visible.filter { option ->
            query.isBlank() ||
                option.label.contains(query, ignoreCase = true) ||
                option.value.contains(query, ignoreCase = true) ||
                option.detail.orEmpty().contains(query, ignoreCase = true)
        }
    }

    NavigationDialog(onBack = onDismiss) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(stringResource(TextR.string.feature_picker_choose_value)) },
                    navigationIcon = {
                        TextButton(onClick = onDismiss) { Text(stringResource(TextR.string.common_close)) }
                    },
                )
            },
        ) { padding ->
            LazyColumn(
                Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                item {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(TextR.string.feature_picker_search_value)) },
                        singleLine = true,
                    )
                }
                item {
                    OutlinedButton(
                        onClick = { refreshSequence++ },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(TextR.string.live_picker_refresh))
                    }
                }
                if (picker == FieldPickerSource.KeyCode) {
                    item {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                if (showAllAndroidKeys) "All Android key codes" else "Physical buttons",
                                modifier = Modifier.weight(1f),
                            )
                            Switch(checked = showAllAndroidKeys, onCheckedChange = { showAllAndroidKeys = it })
                        }
                    }
                }
                if (unavailable) {
                    item { Text(stringResource(TextR.string.live_picker_unavailable),
                        modifier = Modifier.padding(12.dp)) }
                }
                if (loading) {
                    item {
                        Box(
                            Modifier.fillMaxWidth().padding(24.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator()
                        }
                    }
                } else if (filtered.isEmpty()) {
                    item {
                        Text(
                            stringResource(
                                if (picker == FieldPickerSource.LiveSystem)
                                    TextR.string.live_picker_no_visible_data
                                else TextR.string.feature_picker_no_values
                            ),
                            modifier = Modifier.padding(12.dp),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                } else {
                    items(filtered, key = { it.value + "\u0000" + it.label }) { option ->
                        ListItem(
                            leadingContent = {
                                val appPackage = option.iconPackage
                                    ?: option.relatedValues["package"]
                                    ?: allValues["package"]
                                    ?: if (fieldKey == "package") option.value else null
                                val serviceComponent = option.iconComponent
                                    ?: option.value.takeIf { ComponentName.unflattenFromString(it) != null }
                                val category = when {
                                    descriptorId.contains("qs_tile", ignoreCase = true) ->
                                        DevicePickerIconKind.TILE
                                    descriptorId.contains("notification", ignoreCase = true) ->
                                        DevicePickerIconKind.NOTIFICATION
                                    picker == FieldPickerSource.InstalledApp ||
                                        picker is FieldPickerSource.Component ->
                                        DevicePickerIconKind.APP
                                    picker == FieldPickerSource.KeyCode -> DevicePickerIconKind.KEY
                                    picker == FieldPickerSource.Camera -> DevicePickerIconKind.CAMERA
                                    picker == FieldPickerSource.WifiSsid ||
                                        picker == FieldPickerSource.BluetoothDevice -> DevicePickerIconKind.NETWORK
                                    picker == FieldPickerSource.TimeZone ||
                                        picker == FieldPickerSource.Calendar -> DevicePickerIconKind.TIME
                                    picker == FieldPickerSource.LocationProvider -> DevicePickerIconKind.LOCATION
                                    else -> DevicePickerIconKind.GENERIC
                                }
                                DeviceEntryIcon(
                                    packageName = appPackage,
                                    componentName = serviceComponent,
                                    kind = category,
                                )
                            },
                            headlineContent = {
                                Text(
                                    option.label,
                                    fontWeight = if (option.value == current) FontWeight.Bold else FontWeight.Normal,
                                )
                            },
                            supportingContent = {
                                val detail = option.detail
                                    ?.takeIf { it.isNotBlank() }
                                    ?: option.value.takeIf { it != option.label }
                                if (detail != null) Text(detail)
                            },
                            modifier = Modifier.clickable { onPick(option) },
                        )
                        HorizontalDivider()
                    }
                }
            }
        }
    }
}

/**
 * The installed-app chooser is always available, even with no notification
 * access. A second chooser narrows to apps that actually posted an observable
 * notification, so users need not guess package identifiers.
 */
@Composable
internal fun NotificationAppField(
    descriptorId: String,
    field: FieldSchema.AppPicker,
    value: String,
    enabled: Boolean,
    onValue: (String) -> Unit,
) {
    var showRecent by remember(descriptorId, field.key) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        InstalledAppField(descriptorId, field, value, enabled, onValue)
        OutlinedButton(
            onClick = { showRecent = true },
            enabled = enabled,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(TextR.string.live_picker_notification_apps))
        }
    }
    if (showRecent) {
        SystemValuePickerDialog(
            picker = FieldPickerSource.LiveSystem,
            descriptorId = descriptorId,
            fieldKey = "package",
            allValues = emptyMap(),
            current = value,
            onDismiss = { showRecent = false },
            onPick = {
                onValue(it.value)
                showRecent = false
            },
        )
    }
}

@Composable
internal fun InstalledAppField(
    descriptorId: String,
    field: FieldSchema.AppPicker,
    value: String,
    enabled: Boolean,
    onValue: (String) -> Unit,
) {
    val context = LocalContext.current
    var show by remember { mutableStateOf(false) }
    var manualEntry by remember(descriptorId, field.key) { mutableStateOf(false) }
    val label = localizedFieldLabelShared(descriptorId, field)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (manualEntry) {
            OutlinedTextField(
                value = value,
                onValueChange = onValue,
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(),
                label = {
                    Text(
                        if (field.required) stringResource(TextR.string.editor_required_field_format, label)
                        else label
                    )
                },
                singleLine = true,
                supportingText = { Text(stringResource(TextR.string.feature_picker_app_input_hint)) },
            )
            TextButton(onClick = { manualEntry = false; show = true }, enabled = enabled) {
                Text(stringResource(TextR.string.live_picker_choose_from_device))
            }
        } else {
            Text(
                if (field.required) stringResource(TextR.string.editor_required_field_format, label)
                else label,
                style = MaterialTheme.typography.bodyMedium,
            )
            OutlinedButton(
                onClick = { show = true },
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(value.ifBlank { stringResource(TextR.string.feature_picker_select_installed_app) })
            }
            TextButton(onClick = { manualEntry = true }, enabled = enabled) {
                Text(stringResource(TextR.string.live_picker_enter_manually))
            }
        }
    }
    if (show) {
        InstalledAppDialog(
            context = context,
            current = value,
            onDismiss = { show = false },
        ) {
            onValue(it)
            show = false
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun InstalledAppDialog(
    context: Context,
    current: String,
    onDismiss: () -> Unit,
    onPick: (String) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var includeSystem by remember(context) {
        mutableStateOf(EditorDisplayPreferences.showSystemAppsByDefault(context))
    }
    val locale = currentEditorLocale()
    val apps = remember(context, locale) { installedApps(context, locale) }
    val filtered = remember(apps, query, includeSystem) {
        apps.filter {
            (includeSystem || !it.system) &&
                (query.isBlank() || it.label.contains(query, true) || it.packageName.contains(query, true))
        }
    }
    NavigationDialog(onBack = onDismiss) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(stringResource(TextR.string.feature_picker_choose_app)) },
                    navigationIcon = {
                        TextButton(onClick = onDismiss) { Text(stringResource(TextR.string.common_close)) }
                    },
                )
            },
        ) { padding ->
            LazyColumn(
                Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                item {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(TextR.string.feature_picker_search_app)) },
                        singleLine = true,
                    )
                }
                item {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(TextR.string.editor_show_system_apps), Modifier.weight(1f))
                        Switch(includeSystem, { includeSystem = it })
                    }
                }
                items(filtered, key = { it.packageName }) { app ->
                    ListItem(
                        leadingContent = {
                            DeviceEntryIcon(
                                packageName = app.packageName,
                                kind = DevicePickerIconKind.APP,
                            )
                        },
                        headlineContent = {
                            Text(
                                app.label,
                                fontWeight = if (app.packageName == current) FontWeight.Bold else FontWeight.Normal,
                            )
                        },
                        supportingContent = { Text(app.packageName) },
                        trailingContent = {
                            if (app.system) {
                                Text(
                                    stringResource(TextR.string.editor_system_app),
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        },
                        modifier = Modifier.clickable { onPick(app.packageName) },
                    )
                    HorizontalDivider()
                }
            }
        }
    }
}

