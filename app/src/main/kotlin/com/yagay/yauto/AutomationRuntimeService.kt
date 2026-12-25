package com.yagay.yauto

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.yagay.yauto.core.logging.TraceEvent
import com.yagay.yauto.core.logging.TraceKind
import com.yagay.yauto.core.logging.TraceLevel
import com.yagay.yauto.core.model.ConfigValue
import com.yagay.yauto.core.model.ExecutionId
import com.yagay.yauto.core.model.RuntimeEvent
import com.yagay.yauto.core.model.userText
import com.yagay.yauto.core.runtime.HardwareKeyEventArbiter
import com.yagay.yauto.core.storage.WorkspaceData
import com.yagay.yauto.core.storage.runtimeEventFeatureIds
import com.yagay.yauto.core.storage.runtimeEventFeatures
import com.yagay.yauto.platform.accessibility.AccessibilityRuntimeBridge
import com.yagay.yauto.platform.android.*
import com.yagay.yauto.platform.xposed.XposedHookRuntimeBridge
import com.yagay.yauto.platform.xposed.XposedSystemEventRuntimeBridge
import com.yagay.yauto.ui.design.R as TextR
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

class AutomationRuntimeService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val eventSources = AndroidEventSourceManager()
    private var graph: AppGraph? = null
    private var runtimeDispatcher: RuntimeEventDispatcher? = null
    private var workspaceSubscription: AutoCloseable? = null
    private var hardwareKeyArbiter: HardwareKeyEventArbiter? = null
    private var hardwareKeyGestureEngine: HardwareKeyGestureEngine? = null
    private var safetyController: RuntimeSafetyController? = null
    @Volatile private var hardwareKeyAutomationEnabled = false
    private val lsposedSubscriptions = Channel<Set<String>>(Channel.CONFLATED)
    private val workspaceSubscriptions = Channel<WorkspaceData>(Channel.CONFLATED)
    private val workspaceRevision = AtomicLong(0L)

    override fun onCreate() {
        super.onCreate()
        if (!promoteToForeground()) { stopSelf(); return }
        val appGraph = runCatching { (application as YAutoApplication).graph }
            .onFailure { StartupFailureRecorder.record(this, "runtime:graph", it) }.getOrNull()
        if (appGraph == null) { stopSelf(); return }
        graph = appGraph
        // Retry when LSPosed/system_server starts after the automation service.
        // Periodic refresh recovers subscriptions after a hooked process restart.
        scope.launch {
            var desired = emptySet<String>()
            var refreshAfterMs = 60_000L
            while (isActive) {
                withTimeoutOrNull(refreshAfterMs) { lsposedSubscriptions.receive() }?.let { desired = it }
                val accepted = runCatching { appGraph.xposed.setSystemEventSubscriptions(desired) }
                    .getOrDefault(false)
                if (!isActive) break
                val newState = when {
                    "android.event.hardware_key" !in desired -> "not_requested"
                    accepted -> "ready"
                    else -> "retrying"
                }
                if (lastKeySubscription != newState) {
                    Log.i(TAG, "LSPosed hardware-key subscription: $newState, reply=$accepted")
                }
                lastKeySubscription = newState
                // A failed handshake must retry in five seconds, not wait for the
                // next 60-second periodic refresh. New workspaces can wake it earlier.
                refreshAfterMs = if (accepted) 60_000L else 5_000L
            }
        }
        scope.launch {
            for (data in workspaceSubscriptions) {
                configureAccessibilitySubscriptions(data)
                configureLsposedSubscriptions(data)
            }
        }
        val dispatcher = RuntimeEventDispatcher(appGraph, scope)
        runtimeDispatcher = dispatcher
        safetyController = RuntimeSafetyController(this, appGraph, scope)
        hardwareKeyGestureEngine = HardwareKeyGestureEngine(scope) { derived ->
            if (!HardwareKeyCaptureSession.active && !RuntimeEmergencyState.isPaused()) {
                dispatcher.dispatch(derived)
            }
        }
        hardwareKeyArbiter = HardwareKeyEventArbiter(
            publish = { chosen ->
                safetyController?.observeKey(chosen)
                if (!RuntimeEmergencyState.isPaused()) {
                    dispatcher.dispatch(chosen)
                    hardwareKeyGestureEngine?.accept(chosen)
                } else {
                    hardwareKeyGestureEngine?.clear()
                }
            },
            schedule = { milliseconds, callback ->
                scope.launch {
                    delay(milliseconds)
                    callback()
                }
            },
            privilegedFirst = { RuntimeSettingsPreferences.preferRootWhenAvailable(this) },
        )
        workspaceSubscription = appGraph.workspace.addListener { data ->
            workspaceRevision.incrementAndGet()
            workspaceSubscriptions.trySend(data)
        }
        val baselineRevision = workspaceRevision.get()
        appGraph.workspace.snapshotOrNull()?.let { snapshot ->
            if (workspaceRevision.get() == baselineRevision) workspaceSubscriptions.trySend(snapshot)
        } ?: scope.launch {
            runCatching { appGraph.workspace.load() }.onSuccess { data ->
                if (workspaceRevision.get() == baselineRevision) workspaceSubscriptions.trySend(data)
            }
        }
        registerRuntimeEventSources(this, appGraph, ::registerSource)
        // The learned OEM raw-key reader must actually be registered. It stays
        // dormant unless an enabled rule contains a validated hidden EV_KEY map.
        registerSource("root-learned-keys") {
            RootHardwareKeyEventSource(appGraph.workspace, appGraph.rootShell)
        }
        val emitter = RuntimeEventEmitter { event ->
            if (event.typeId == "android.event.hardware_key") {
                dispatchHardwareKeyEvent(dispatcher, event)
            } else {
                dispatcher.dispatch(event)
            }
        }
        SurfaceRuntimeBridge.attach(emitter)
        AdvancedParityRuntimeBridge.attach(emitter)
        ModeRuntimeBridge.attach(emitter)
        WearRuntimeBridge.attach(emitter)
        VendorBridgeRuntime.attach(emitter)
        XposedSystemEventRuntimeBridge.attach { event ->
            if (event.typeId == "android.event.hardware_key") {
                dispatchHardwareKeyEvent(dispatcher, event)
            } else {
                dispatcher.dispatch(event)
            }
        }
        XposedHookRuntimeBridge.attach { event ->
            dispatcher.dispatch(XposedHookRuntimeBridge.toRuntimeEvent(event))
            val mapped = when {
                event.sessionId.contains("-activity_start-") && event.methodName == "onStart" -> RuntimeEvent(
                    "android.event.activity_lifecycle",
                    mapOf(
                        "package" to ConfigValue.StringValue(event.packageName),
                        "processName" to ConfigValue.StringValue(event.processName),
                        "className" to ConfigValue.StringValue(event.className),
                        "lifecycle" to ConfigValue.StringValue("started"),
                    ),
                    source = "lsposed.lifecycle",
                    timestampEpochMs = event.timestampEpochMs,
                )
                event.sessionId.contains("-activity_stop-") && event.methodName == "onStop" -> RuntimeEvent(
                    "android.event.activity_lifecycle",
                    mapOf(
                        "package" to ConfigValue.StringValue(event.packageName),
                        "processName" to ConfigValue.StringValue(event.processName),
                        "className" to ConfigValue.StringValue(event.className),
                        "lifecycle" to ConfigValue.StringValue("stopped"),
                    ),
                    source = "lsposed.lifecycle",
                    timestampEpochMs = event.timestampEpochMs,
                )
                event.sessionId.contains("-activity_destroy-") && event.methodName == "onDestroy" -> RuntimeEvent(
                    "android.event.activity_lifecycle",
                    mapOf(
                        "package" to ConfigValue.StringValue(event.packageName),
                        "processName" to ConfigValue.StringValue(event.processName),
                        "className" to ConfigValue.StringValue(event.className),
                        "lifecycle" to ConfigValue.StringValue("destroyed"),
                    ),
                    source = "lsposed.lifecycle",
                    timestampEpochMs = event.timestampEpochMs,
                )
                event.sessionId.contains("-process_start-") && event.methodName == "onCreate" -> {
                    RuntimeEvent(
                        "android.event.app_process_started",
                        mapOf(
                            "package" to ConfigValue.StringValue(event.packageName),
                            "processName" to ConfigValue.StringValue(event.processName),
                            "className" to ConfigValue.StringValue(event.className),
                        ),
                        source = "lsposed.lifecycle",
                        timestampEpochMs = event.timestampEpochMs,
                    )
                }
                else -> null
            }
            if (mapped != null) dispatcher.dispatch(mapped)
        }
        AccessibilityRuntimeBridge.setListener { previous, current ->
            val currentPayload = mapOf("package" to ConfigValue.StringValue(current.packageName), "class" to ConfigValue.StringValue(current.className.orEmpty()))
            dispatcher.dispatch(RuntimeEvent("android.event.window_changed", currentPayload, source = "accessibility.window"))
            if (previous?.packageName != current.packageName) {
                previous?.let { dispatcher.dispatch(RuntimeEvent("android.event.app_background", mapOf("package" to ConfigValue.StringValue(it.packageName), "class" to ConfigValue.StringValue(it.className.orEmpty()), "nextPackage" to ConfigValue.StringValue(current.packageName)), source = "accessibility.window")) }
                dispatcher.dispatch(RuntimeEvent("android.event.app_foreground", currentPayload, source = "accessibility.window"))
            }
        }
        AccessibilityRuntimeBridge.setFingerprintGestureListener { gesture ->
            dispatcher.dispatch(
                RuntimeEvent(
                    "android.event.fingerprint_gesture",
                    mapOf("gesture" to ConfigValue.StringValue(gesture.gesture)),
                    source = "accessibility.fingerprint",
                    timestampEpochMs = gesture.timestampEpochMs,
                )
            )
        }
        AccessibilityRuntimeBridge.setKeyListener { key ->
            // Do not forward keys into the automation engine when the workspace
            // has no enabled hardware-key trigger. Key learning has its own
            // independent one-shot bridge and continues to work.
            if (!hardwareKeyAutomationEnabled) return@setKeyListener
            val action = when (key.action) { KeyEvent.ACTION_DOWN -> "down"; KeyEvent.ACTION_UP -> "up"; else -> "other" }
            dispatchHardwareKeyEvent(
                dispatcher,
                RuntimeEvent(
                    "android.event.hardware_key",
                    mapOf(
                        "keyCode" to ConfigValue.NumberValue(key.keyCode.toDouble()),
                        "scanCode" to ConfigValue.NumberValue(key.scanCode.toDouble()),
                        "action" to ConfigValue.StringValue(action),
                        "repeatCount" to ConfigValue.NumberValue(key.repeatCount.toDouble()),
                        "canceled" to ConfigValue.BooleanValue(key.canceled),
                        "metaState" to ConfigValue.NumberValue(key.metaState.toDouble()),
                        "deviceId" to ConfigValue.NumberValue(key.deviceId.toDouble()),
                        "deviceName" to ConfigValue.StringValue(key.deviceName),
                        "deviceDescriptor" to ConfigValue.StringValue(key.deviceDescriptor),
                        "vendorId" to ConfigValue.NumberValue(key.vendorId.toDouble()),
                        "productId" to ConfigValue.NumberValue(key.productId.toDouble()),
                    ),
                    source = "accessibility.key",
                )
            )
        }
        AccessibilityRuntimeBridge.setUiEventListener { event ->
            val typeId = when (event.event) {
                "click" -> "android.event.ui_click"
                "long_click" -> "android.event.ui_long_click"
                "text_changed" -> "android.event.ui_text_changed"
                "focused" -> "android.event.ui_focused"
                "scrolled" -> "android.event.ui_scrolled"
                "content_changed" -> "android.event.screen_content_changed"
                "toast" -> "android.event.toast_shown"
                else -> return@setUiEventListener
            }
            dispatcher.dispatch(
                RuntimeEvent(
                    typeId,
                    mapOf(
                        "package" to ConfigValue.StringValue(event.packageName),
                        "class" to ConfigValue.StringValue(event.className.orEmpty()),
                        "text" to ConfigValue.StringValue(event.text),
                        "description" to ConfigValue.StringValue(event.contentDescription),
                        "viewId" to ConfigValue.StringValue(event.viewId),
                        "screenText" to ConfigValue.StringValue(event.screenText),
                        "left" to ConfigValue.NumberValue(event.left.toDouble()),
                        "top" to ConfigValue.NumberValue(event.top.toDouble()),
                        "right" to ConfigValue.NumberValue(event.right.toDouble()),
                        "bottom" to ConfigValue.NumberValue(event.bottom.toDouble()),
                        "x" to ConfigValue.NumberValue(event.centerX.toDouble()),
                        "y" to ConfigValue.NumberValue(event.centerY.toDouble()),
                    ),
                    source = "accessibility.ui",
                )
            )
        }
        eventSources.startAll(emitter).forEach(::reportSourceFailure)
        running = true
        Log.i(TAG, "Automation runtime ready; hardware-key event bridges attached")
        dispatcher.dispatch(RuntimeEvent("android.event.runtime_started", source = "android.runtime"), statesOnly = true)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_REFRESH_ENGINE_SETTINGS) {
            graph?.workspace?.snapshotOrNull()?.let(workspaceSubscriptions::trySend)
            return START_STICKY
        }
        if (intent?.action == ACTION_REFRESH_LOCALIZED_SURFACES) { if (!promoteToForeground()) { stopSelf(); return START_NOT_STICKY }; return START_STICKY }
        if (intent?.action == ACTION_EXTERNAL_COMMAND) {
            val runtime = graph ?: runCatching { (application as YAutoApplication).graph }.getOrNull()
            if (runtime != null) (runtimeDispatcher ?: RuntimeEventDispatcher(runtime, scope)).dispatch(
                RuntimeEvent(
                    "android.event.external_command",
                    mapOf(
                        "name" to ConfigValue.StringValue(intent.getStringExtra(EXTRA_COMMAND_NAME).orEmpty()),
                        "payload" to ConfigValue.StringValue(intent.getStringExtra(EXTRA_COMMAND_PAYLOAD).orEmpty()),
                        "senderPackage" to ConfigValue.StringValue(intent.getStringExtra(EXTRA_COMMAND_SENDER).orEmpty()),
                    ),
                    source = "android.external_command",
                )
            )
            return START_STICKY
        }
        if (intent?.action == ACTION_SECURITY_EVENT) {
            val type = intent.getStringExtra(EXTRA_SECURITY_EVENT_TYPE).orEmpty()
            if (type.startsWith("android.event.")) {
                val appGraph = graph ?: runCatching { (application as YAutoApplication).graph }.getOrNull()
                if (appGraph != null) {
                    (runtimeDispatcher ?: RuntimeEventDispatcher(appGraph, scope)).dispatch(
                        RuntimeEvent(type, source = "android.device_admin")
                    )
                }
            }
            return START_STICKY
        }
        if (intent?.action == ACTION_SHARE_DISPATCH) {
            val appGraph = graph ?: runCatching { (application as YAutoApplication).graph }.getOrNull()
            if (appGraph != null) {
                val dispatcher = runtimeDispatcher ?: RuntimeEventDispatcher(appGraph, scope)
                val text = intent.getStringExtra(EXTRA_SHARE_TEXT).orEmpty()
                val subject = intent.getStringExtra(EXTRA_SHARE_SUBJECT).orEmpty()
                val mimeType = intent.getStringExtra(EXTRA_SHARE_MIME).orEmpty()
                val uris = intent.getStringArrayListExtra(EXTRA_SHARE_URIS).orEmpty()
                if (text.isNotBlank() || subject.isNotBlank()) {
                    dispatcher.dispatch(
                        RuntimeEvent(
                            "android.event.share_text_received",
                            mapOf(
                                "text" to ConfigValue.StringValue(text),
                                "subject" to ConfigValue.StringValue(subject),
                                "mimeType" to ConfigValue.StringValue(mimeType),
                            ),
                            source = "android.share",
                        )
                    )
                }
                if (uris.isNotEmpty()) {
                    dispatcher.dispatch(
                        RuntimeEvent(
                            "android.event.share_file_received",
                            mapOf(
                                "mimeType" to ConfigValue.StringValue(mimeType),
                                "count" to ConfigValue.NumberValue(uris.size.toDouble()),
                                "uris" to ConfigValue.ListValue(uris.map(ConfigValue::StringValue)),
                            ),
                            source = "android.share",
                        )
                    )
                }
            }
            return START_STICKY
        }
        if (intent?.getBooleanExtra("boot", false) == true) runCatching { (application as YAutoApplication).graph }.onFailure { StartupFailureRecorder.record(this, "runtime:boot-graph", it) }.getOrNull()?.let { (runtimeDispatcher ?: RuntimeEventDispatcher(it, scope)).dispatch(RuntimeEvent("android.event.boot", source = "android.boot")) }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        lastKeySubscription = "not_started"
        workspaceSubscription?.close()
        workspaceSubscription = null
        workspaceSubscriptions.close()
        hardwareKeyArbiter?.close()
        hardwareKeyArbiter = null
        safetyController = null
        hardwareKeyAutomationEnabled = false
        hardwareKeyGestureEngine?.clear()
        hardwareKeyGestureEngine = null
        RuntimeBridgeLifecycle.detachAll()
        eventSources.stopAll().forEach(::reportSourceFailure)
        eventSources.clear()
        graph = null
        runtimeDispatcher = null
        scope.cancel()
        super.onDestroy()
    }
    private fun dispatchHardwareKeyEvent(
        dispatcher: RuntimeEventDispatcher,
        event: RuntimeEvent,
    ) {
        // Editing/learning must not execute an existing rule bound to this key.
        if (HardwareKeyCaptureSession.active) return hardwareKeyGestureEngine?.clear() ?: Unit
        // One arbiter for Root, LSPosed and Accessibility. Do not allow the
        // quickest (possibly lower-priority) observer to trigger twice.
        hardwareKeyArbiter?.accept(event) ?: dispatcher.dispatch(event)
    }

    private fun configureLsposedSubscriptions(workspace: WorkspaceData) {
        val eventTypes = workspace.runtimeEventFeatureIds().toMutableSet()
        if (
            "android.event.hardware_key_gesture" in eventTypes ||
            "android.event.hardware_key_combo" in eventTypes
        ) {
            eventTypes += "android.event.hardware_key"
        }
        if (RuntimeSettingsPreferences.keyEventPrompt(this) ||
            RuntimeSettingsPreferences.emergencyPowerKey(this)
        ) eventTypes += "android.event.hardware_key"
        lsposedSubscriptions.trySend(eventTypes)
    }

    private fun configureAccessibilitySubscriptions(workspace: WorkspaceData) {
        // The LSPosed subscription and Root getevent source already follow this
        // workspace's active triggers; Accessibility must not push a duplicate
        // stream when no hardware-key rules exist.
        val activeIds = workspace.runtimeEventFeatureIds()
        hardwareKeyGestureEngine?.configure(workspace.runtimeEventFeatures())
        hardwareKeyAutomationEnabled = RuntimeSettingsPreferences.keyEventPrompt(this) ||
            RuntimeSettingsPreferences.emergencyPowerKey(this) || activeIds.any {
                it == "android.event.hardware_key" ||
                    it == "android.event.hardware_key_gesture" ||
                    it == "android.event.hardware_key_combo"
            }
        val subscribed = buildSet {
            activeIds.forEach { typeId ->
                when (typeId) {
                    "android.event.screen_text_appeared" -> add("android.event.screen_content_changed")
                    "android.event.ui_click",
                    "android.event.ui_long_click",
                    "android.event.ui_text_changed",
                    "android.event.ui_focused",
                    "android.event.ui_scrolled",
                    "android.event.screen_content_changed",
                    "android.event.toast_shown" -> add(typeId)
                }
            }
        }
        AccessibilityRuntimeBridge.configureUiRuntimeEvents(subscribed)
    }

    override fun onBind(intent: Intent?): IBinder? = null
    private fun registerSource(component: String, factory: () -> AndroidEventSource) { eventSources.add(component, factory)?.let(::reportSourceFailure) }
    private fun reportSourceFailure(failure: EventSourceFailure) {
        val sourceId = failure.sourceId ?: failure.component; val phase = failure.phase.name.lowercase(); StartupFailureRecorder.record(this, "event-source:${failure.component}:$phase", failure.error); val appGraph = graph ?: return
        scope.launch {
            appGraph.tracer.record(
                TraceEvent(
                    executionId = ExecutionId("source-${UUID.randomUUID()}"),
                    kind = TraceKind.ERROR,
                    level = TraceLevel.ERROR,
                    timestampEpochMs = System.currentTimeMillis(),
                    message = userText("runtime.event_source_failed", sourceId, failure.error.message ?: failure.error::class.simpleName.orEmpty()),
                    success = false,
                    attributes = mapOf("eventSource" to sourceId, "eventSource.component" to failure.component, "eventSource.phase" to phase, "exception" to failure.error::class.qualifiedName.orEmpty()),
                )
            )
        }
    }
    private fun promoteToForeground(): Boolean = runCatching { startForeground(NOTIFICATION_ID, createNotification()); true }.getOrElse { Log.e(TAG, "Unable to promote automation runtime to foreground", it); StartupFailureRecorder.record(this, "runtime:foreground", it); false }
    private fun createNotification(): Notification {
        val localizedContext = AppLanguageManager.localizedContext(this); val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, localizedContext.getString(TextR.string.runtime_notification_channel_name), NotificationManager.IMPORTANCE_LOW).apply { description = localizedContext.getString(TextR.string.runtime_notification_channel_description); setShowBadge(false) })
        return NotificationCompat.Builder(this, CHANNEL_ID).setSmallIcon(android.R.drawable.ic_popup_sync).setContentTitle(localizedContext.getString(TextR.string.runtime_notification_title)).setContentText(localizedContext.getString(TextR.string.runtime_notification_text)).setOngoing(true).setOnlyAlertOnce(true).build()
    }
    companion object {
        const val ACTION_REFRESH_ENGINE_SETTINGS = "com.yagay.yauto.action.REFRESH_ENGINE_SETTINGS"
        const val ACTION_REFRESH_LOCALIZED_SURFACES = "com.yagay.yauto.action.REFRESH_LOCALIZED_SURFACES"
        const val ACTION_SHARE_DISPATCH = "com.yagay.yauto.action.SHARE_DISPATCH"
        const val ACTION_SECURITY_EVENT = "com.yagay.yauto.action.SECURITY_EVENT"
        const val ACTION_EXTERNAL_COMMAND = "com.yagay.yauto.action.EXTERNAL_COMMAND"
        private const val EXTRA_COMMAND_NAME = "externalCommandName"
        private const val EXTRA_COMMAND_PAYLOAD = "externalCommandPayload"
        private const val EXTRA_COMMAND_SENDER = "externalCommandClaimedSender"
        private const val EXTRA_SHARE_TEXT = "shareText"
        private const val EXTRA_SHARE_SUBJECT = "shareSubject"
        private const val EXTRA_SHARE_MIME = "shareMime"
        private const val EXTRA_SHARE_URIS = "shareUris"
        private const val EXTRA_SECURITY_EVENT_TYPE = "securityEventType"
        private const val CHANNEL_ID = "yauto_runtime"
        private const val NOTIFICATION_ID = 1001
        private const val TAG = "YAutoRuntime"
        @Volatile private var running = false
        @Volatile private var lastKeySubscription = "not_started"

        fun isRunning(): Boolean = running
        fun hardwareKeySubscriptionStatus(): String = lastKeySubscription

        /** Restore an enabled runtime after an APK replacement or process loss.
         * An explicit global pause or emergency latch remains authoritative.
         */
        fun ensureRunningIfEnabled(context: Context, workspace: WorkspaceData): Boolean {
            if (!workspace.runtimeEnabled || RuntimeEmergencyState.isPaused() ||
                RuntimeSettingsPreferences.emergencyLatched(context)) return false
            return running || start(context)
        }

        fun start(context: Context, boot: Boolean = false): Boolean = runCatching {
            ContextCompat.startForegroundService(context, Intent(context, AutomationRuntimeService::class.java).putExtra("boot", boot))
            true
        }.getOrElse {
            Log.e(TAG, "Unable to start automation runtime service", it)
            StartupFailureRecorder.record(context, "runtime:start", it)
            false
        }

        fun startExternalCommand(context: Context, name: String, payload: String, claimedSenderPackage: String): Boolean = runCatching {
            ContextCompat.startForegroundService(
                context,
                Intent(context, AutomationRuntimeService::class.java)
                    .setAction(ACTION_EXTERNAL_COMMAND)
                    .putExtra(EXTRA_COMMAND_NAME, name.take(256))
                    .putExtra(EXTRA_COMMAND_PAYLOAD, payload.take(65_536))
                    .putExtra(EXTRA_COMMAND_SENDER, claimedSenderPackage.take(256)),
            )
            true
        }.getOrElse {
            Log.e(TAG, "Unable to deliver external command", it)
            StartupFailureRecorder.record(context, "runtime:external-command", it)
            false
        }

        fun startSecurityEvent(context: Context, type: String): Boolean = runCatching {
            ContextCompat.startForegroundService(
                context,
                Intent(context, AutomationRuntimeService::class.java)
                    .setAction(ACTION_SECURITY_EVENT)
                    .putExtra(EXTRA_SECURITY_EVENT_TYPE, type),
            )
            true
        }.getOrElse {
            StartupFailureRecorder.record(context, "runtime:security-event", it)
            false
        }

        fun startShareDispatch(context: Context, text: String, subject: String, mimeType: String, uris: List<String>): Boolean = runCatching {
            ContextCompat.startForegroundService(
                context,
                Intent(context, AutomationRuntimeService::class.java)
                    .setAction(ACTION_SHARE_DISPATCH)
                    .putExtra(EXTRA_SHARE_TEXT, text)
                    .putExtra(EXTRA_SHARE_SUBJECT, subject)
                    .putExtra(EXTRA_SHARE_MIME, mimeType)
                    .putStringArrayListExtra(EXTRA_SHARE_URIS, ArrayList(uris)),
            )
            true
        }.getOrElse {
            Log.e(TAG, "Unable to dispatch share trigger", it)
            StartupFailureRecorder.record(context, "runtime:share-dispatch", it)
            false
        }
    }
}
