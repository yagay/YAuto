package com.yagay.yauto.platform.xposed

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.util.UUID
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.yagay.yauto.core.capability.*
import com.yagay.yauto.core.diagnostics.*
import com.yagay.yauto.core.model.ConfigValue
import com.yagay.yauto.core.model.numberOrNull
import com.yagay.yauto.core.model.string
import com.yagay.yauto.core.model.userText
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.resume

class XposedBackend(context: Context) : CapabilityBackend, XposedBridgeContract, DiagnosticCollector {
    private val context = context.applicationContext
    private val availabilityMutex = Mutex()
    private val transportProbeMutex = Mutex()
    @Volatile private var lastProbe: XposedBridgeProbeSample? = null
    private val systemEventAuthToken = UUID.randomUUID().toString().also(XposedEventAuth::expect)
    override val id = "lsposed"
    override val priority = 90
    override val protocolVersion = SystemBridgeProtocol.VERSION

    override fun isConnected() =
        lastProbe?.let { it.outcome == XposedBridgeProbe.READY && it.isFresh(monotonicMs()) } == true
    override fun supportedOperations() = PrivilegedOperationContract.lsposedSystemUiOperations + SystemOperations.GOOGLE_CIRCLE_SEARCH

    override suspend fun isAvailable(environment: RuntimeEnvironment): Boolean =
        probeSystemBridge() == XposedBridgeProbe.READY

    // Circle to Search is user-interactive. Its version-checked, permission-protected
    // operation reply doubles as the transport check; never queue a separate PING first.
    // Other operations and the diagnostics screen retain their existing live probes.
    override suspend fun canAttempt(request: CapabilityRequest, environment: RuntimeEnvironment): Boolean =
        if (request.operationId == SystemOperations.GOOGLE_CIRCLE_SEARCH &&
            (request.capability == CapabilityIds.LSPOSED || request.capability == CapabilityIds.SYSTEM_UI)) true
        else isAvailable(environment)

    private suspend fun probeSystemBridge(force: Boolean = false): XposedBridgeProbe = availabilityMutex.withLock {
        if (!force) lastProbe?.takeIf { it.isFresh(monotonicMs()) }?.let { return@withLock it.outcome }
        var outcome = pingSystemBridge()
        // Refreshing diagnostics permits one retry for a process that is waking up.
        // Never repeat a rejected, mismatched or denied request.
        if (force && outcome.retryable) {
            delay(250)
            outcome = pingSystemBridge()
        }
        val previous = lastProbe?.outcome
        lastProbe = XposedBridgeProbeSample(outcome, monotonicMs())
        if (force || previous != outcome) Log.i("YAutoBridge", "system_server PING: ${outcome.name}")
        outcome
    }

    private suspend fun pingSystemBridge(): XposedBridgeProbe = orderedBridgeReply(
        Intent(SystemBridgeProtocol.ACTION)
            .setPackage("android")
            .putExtra("version", protocolVersion)
            .putExtra("operation", SystemBridgeProtocol.PING),
        requestTimeoutMs = 2_500L,
    ).outcome

    private fun monotonicMs() = System.nanoTime() / 1_000_000L

    suspend fun setSystemEventSubscriptions(eventTypes: Set<String>): Boolean {
        val safe = eventTypes
            .asSequence()
            .map(String::trim)
            .filter { it.startsWith("android.event.") }
            .distinct()
            .take(256)
            .toCollection(ArrayList())
        val result = orderedRequest(
            Intent(SystemBridgeProtocol.ACTION)
                .setPackage("android")
                .putExtra("version", protocolVersion)
                .putExtra("operation", SystemBridgeProtocol.SYSTEM_EVENT_SUBSCRIPTIONS_SET)
                .putStringArrayListExtra("eventTypes", safe)
                .putExtra(XposedEventAuth.EXTRA_TOKEN, systemEventAuthToken)
        )
        return result?.getBoolean("success") == true
    }

    /** Safe SystemUI process diagnostics; never spawns su in SystemUI. */
    suspend fun querySystemUi(command: String): Pair<Boolean, String> {
        val cmd = command.trim()
        if (cmd != "id" && !cmd.matches(Regex("getprop [A-Za-z0-9_.-]{1,128}")))
            return false to "Unsupported SystemUI read-only command"
        val bundle = requestSystem(
            SystemBridgeProtocol.STATUS_SHELL_QUERY,
            mapOf("command" to ConfigValue.StringValue(cmd)),
            "com.android.systemui",
            SystemBridgeProtocol.CHIP_ACTION,
        )
        val ok = bundle?.getBoolean("success") == true
        val message = if (ok) bundle?.getString("stdout") else bundle?.getString("error")
        return ok to (message ?: "SystemUI bridge unavailable")
    }

    /** Returns null when the SystemUI hook has no verified host snapshot. */
    suspend fun quickSettingsTileSpecs(): List<String>? {
        val response = requestSystem(
            SystemBridgeProtocol.QS_TILES_SNAPSHOT,
            destination = "com.android.systemui",
            action = SystemBridgeProtocol.CHIP_ACTION,
        )
        if (response?.getBoolean("success") != true) return null
        return response.getStringArrayList("specs")?.take(80)?.filter { it.length in 1..250 }
    }

    /**
     * Actual system_server -> authenticated broadcast -> app receiver round
     * trip. Unlike PING this detects a failed sender-UID gate on OEM ROMs.
     * Only invoked from diagnostics: sends no KeyEvent or automation action.
     */
    suspend fun probeSystemEventDelivery(): Boolean = transportProbeMutex.withLock {
        coroutineScope {
        val nonce = UUID.randomUUID().toString()
        val waiter = async(start = CoroutineStart.UNDISPATCHED) {
            XposedSystemEventRuntimeBridge.awaitTransportProbe(nonce, 4_000L)
        }
        try {
            val response = orderedRequest(
                Intent(SystemBridgeProtocol.ACTION)
                    .setPackage("android")
                    .putExtra("version", protocolVersion)
                    .putExtra("operation", SystemBridgeProtocol.EVENT_DELIVERY_PROBE)
                    .putExtra("nonce", nonce)
                    .putExtra(XposedEventAuth.EXTRA_TOKEN, systemEventAuthToken),
                requestTimeoutMs = 2_500L,
            )
            response?.let { it.getBoolean("success") && it.getBoolean("probeSent") } == true &&
                waiter.await()
        } finally {
            waiter.cancel()
        }
        }
    }

    suspend fun beginHardwareKeyCapture(timeoutMs: Long): Boolean {
        val result = orderedRequest(
            Intent(SystemBridgeProtocol.ACTION)
                .setPackage("android")
                .putExtra("version", protocolVersion)
                .putExtra("operation", SystemBridgeProtocol.HARDWARE_KEY_CAPTURE_START)
                .putExtra("timeoutMs", timeoutMs.coerceIn(1_000L, 60_000L))
                .putExtra(XposedEventAuth.EXTRA_TOKEN, systemEventAuthToken)
        , requestTimeoutMs = 5_000L)
        val success = result?.getBoolean("success") == true
        // Device-local diagnostics only. Never log the authenticated token.
        // A previous silent failure made an unavailable system_server Hook
        // indistinguishable from a working Hook that saw no Android key.
        Log.i("YAutoKeyCapture", "LSPosed arm: success=$success " +
            "bridgeReply=${result != null} inputHooks=${result?.getInt("inputHookCount", 0) ?: 0} " +
            "error=${result?.getString("error").orEmpty()}")
        return success
    }

    /** End the temporary one-shot Hook capture before moving to another source. */
    suspend fun endHardwareKeyCapture(): Boolean {
        val reply = orderedRequest(
            Intent(SystemBridgeProtocol.ACTION)
                .setPackage("android")
                .putExtra("version", protocolVersion)
                .putExtra("operation", SystemBridgeProtocol.HARDWARE_KEY_CAPTURE_STOP),
            requestTimeoutMs = 1_000L,
        )
        return reply?.getBoolean("success") == true
    }

    override fun supports(request: CapabilityRequest, environment: RuntimeEnvironment): Boolean =
        (request.capability == CapabilityIds.SYSTEM_UI && request.operationId in supportedOperations()) ||
            (request.capability == CapabilityIds.ACCESSIBILITY &&
                ShellAccessibilityOperations.systemUiOperation(request)?.let(
                    PrivilegedOperationContract::lsposedSystemUiSupported
                ) == true) ||
            (request.capability == CapabilityIds.LSPOSED &&
                request.operationId in setOf(
                    SystemBridgeProtocol.GOOGLE_CIRCLE_SEARCH,
                    SystemBridgeProtocol.SHORTX_BEHAVIOR_SET,
                    SystemBridgeProtocol.STATUS_ICON_SET,
                    SystemBridgeProtocol.STATUS_ICON_REMOVE,
                    SystemBridgeProtocol.APP_PROCESS_START,
                    SystemBridgeProtocol.STATUS_CHIP_SHOW,
                    SystemBridgeProtocol.STATUS_CHIP_HIDE,
                    SystemBridgeProtocol.STATUS_SHELL_QUERY,
                    SystemBridgeProtocol.TILE_LABEL_SET,
                    SystemBridgeProtocol.TILE_LABEL_CLEAR,
                )) ||
            (request.capability == CapabilityIds.LSPOSED_HOOK &&
                request.operationId in setOf(
                    SystemBridgeProtocol.HOOK_INSTALL_SESSION,
                    SystemBridgeProtocol.SHORTX_PACKAGE_BEHAVIOR_SET,
                    SystemBridgeProtocol.HOOK_DISABLE_SESSION,
                    SystemBridgeProtocol.HOOK_QUERY_SESSION,
                    SystemBridgeProtocol.HOOK_CRASH_GUARD_STATUS,
                    SystemBridgeProtocol.HOOK_CRASH_GUARD_RESET,
                ))

    override suspend fun execute(request: CapabilityRequest, environment: RuntimeEnvironment): CapabilityResult {
        val result = when {
            request.capability == CapabilityIds.ACCESSIBILITY ->
                ShellAccessibilityOperations.systemUiOperation(request)?.let { requestSystem(it) }
            request.capability == CapabilityIds.LSPOSED_HOOK &&
                request.operationId == SystemBridgeProtocol.SHORTX_PACKAGE_BEHAVIOR_SET ->
                requestPackageBehavior(request)
            request.capability == CapabilityIds.LSPOSED_HOOK -> requestHook(request)
            request.capability == CapabilityIds.LSPOSED &&
                request.operationId in setOf(SystemBridgeProtocol.STATUS_CHIP_SHOW,
                    SystemBridgeProtocol.STATUS_CHIP_HIDE, SystemBridgeProtocol.STATUS_SHELL_QUERY) ->
                requestSystem(request.operationId, request.payload, "com.android.systemui", SystemBridgeProtocol.CHIP_ACTION)
            request.capability == CapabilityIds.LSPOSED &&
                request.operationId in setOf(SystemBridgeProtocol.TILE_LABEL_SET, SystemBridgeProtocol.TILE_LABEL_CLEAR) ->
                requestSystem(request.operationId, request.payload, "com.android.systemui", SystemBridgeProtocol.TILE_LABEL_ACTION)
            request.capability == CapabilityIds.LSPOSED -> requestSystem(request.operationId, request.payload)
            else -> requestSystem(request.operationId)
        }
        val success = result?.getBoolean("success") == true
        val value = when {
            request.operationId == SystemBridgeProtocol.STATUS_SHELL_QUERY && result != null ->
                ConfigValue.StringValue(result.getString("stdout").orEmpty())
            request.capability == CapabilityIds.ACCESSIBILITY -> ConfigValue.BooleanValue(success)
            request.capability == CapabilityIds.LSPOSED_HOOK && result != null -> ConfigValue.ObjectValue(
                mapOf(
                    "hookedCount" to ConfigValue.NumberValue(result.getInt("hookedCount", 0).toDouble()),
                    "newHookedCount" to ConfigValue.NumberValue(result.getInt("newHookedCount", 0).toDouble()),
                    "failedHookCount" to ConfigValue.NumberValue(result.getInt("failedHookCount", 0).toDouble()),
                    "disabled" to ConfigValue.BooleanValue(result.getBoolean("disabled", false)),
                    "active" to ConfigValue.BooleanValue(result.getBoolean("active", false)),
                    "quarantined" to ConfigValue.BooleanValue(result.getBoolean("quarantined", false)),
                    "crashCount" to ConfigValue.NumberValue(result.getInt("crashCount", 0).toDouble()),
                    "lastCrash" to ConfigValue.NumberValue(result.getLong("lastCrash", 0).toDouble()),
                    "lastException" to ConfigValue.StringValue(result.getString("lastException").orEmpty()),
                    "lastFamily" to ConfigValue.StringValue(result.getString("lastFamily").orEmpty()),
                    "restartRequired" to ConfigValue.BooleanValue(result.getBoolean("restartRequired", false)),
                    "targetPackage" to ConfigValue.StringValue(request.payload.string("package")),
                    "sessionId" to ConfigValue.StringValue(request.payload.string("sessionId")),
                )
            )
            request.operationId == SystemOperations.SENSORS_OFF_QUERY && result != null ->
                ConfigValue.BooleanValue(result.getBoolean("enabled", false))
            else -> ConfigValue.NullValue
        }
        if (result == null) {
            // A process restart invalidates a previously cached Hook handshake.
            lastProbe = null
        }
        return CapabilityResult(
            success = success,
            backendId = id,
            value = value,
            message = result?.getString("error") ?: if (result == null) userText("capability.lsposed_no_response") else null,
        )
    }

    private suspend fun requestSystem(
        operation: String,
        payload: Map<String, ConfigValue> = emptyMap(),
        destination: String = "android",
        action: String = SystemBridgeProtocol.ACTION,
    ): Bundle? {
        val intent = Intent(action)
            .setPackage(destination)
            .putExtra("version", protocolVersion)
            .putExtra("operation", operation)
        payload.forEach { (key, value) ->
            when (value) {
                is ConfigValue.StringValue -> intent.putExtra(key, value.value)
                is ConfigValue.BooleanValue -> intent.putExtra(key, value.value)
                is ConfigValue.NumberValue -> intent.putExtra(key, value.value)
                else -> Unit
            }
        }
        if (operation != SystemBridgeProtocol.GOOGLE_CIRCLE_SEARCH) return orderedRequest(intent)

        // A single foreground-priority broadcast is enough; do not retry a session
        // after a timeout because Google may already have accepted the first request.
        val dispatchElapsedMs = SystemClock.elapsedRealtime()
        intent.addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        intent.putExtra(SystemBridgeProtocol.CTS_DISPATCH_ELAPSED_MS, dispatchElapsedMs)
        val reply = orderedRequest(intent)
        val roundTripMs = SystemClock.elapsedRealtime() - dispatchElapsedMs
        val queueMs = reply?.getLong(SystemBridgeProtocol.CTS_QUEUE_MS, -1L) ?: -1L
        val nativeMs = reply?.getLong(SystemBridgeProtocol.CTS_NATIVE_MS, -1L) ?: -1L
        Log.i("YAutoBridge", "Google CTS: roundTripMs=$roundTripMs queueMs=$queueMs nativeMs=$nativeMs " +
            "reply=${reply != null} success=${reply?.getBoolean("success") == true}")
        return reply
    }

    private suspend fun requestPackageBehavior(request: CapabilityRequest): Bundle? {
        val targetPackage = request.payload.string("package").trim()
        if (!PACKAGE_NAME.matches(targetPackage)) return Bundle().apply {
            putInt("version", protocolVersion)
            putBoolean("success", false)
            putString("error", "Invalid target package")
        }
        val intent = Intent(SystemBridgeProtocol.HOOK_ACTION)
            .setPackage(targetPackage)
            .putExtra("version", protocolVersion)
            .putExtra("operation", SystemBridgeProtocol.SHORTX_PACKAGE_BEHAVIOR_SET)
            .putExtra("behavior", request.payload.string("behavior"))
            .putExtra("enabled", request.payload["enabled"] is ConfigValue.BooleanValue &&
                (request.payload["enabled"] as ConfigValue.BooleanValue).value)
        return orderedRequest(intent)
    }

    private suspend fun requestHook(request: CapabilityRequest): Bundle? {
        val targetPackage = request.payload.string("package").trim()
        if (!PACKAGE_NAME.matches(targetPackage)) return Bundle().apply {
            putInt("version", protocolVersion)
            putBoolean("success", false)
            putString("error", "Invalid target package")
        }
        val sessionId = request.payload.string("sessionId").trim()
        if (request.operationId in setOf(
                SystemBridgeProtocol.HOOK_DISABLE_SESSION,
                SystemBridgeProtocol.HOOK_QUERY_SESSION,
                SystemBridgeProtocol.HOOK_CRASH_GUARD_STATUS,
                SystemBridgeProtocol.HOOK_CRASH_GUARD_RESET,
            )) {
            val isCrashGuard = request.operationId in setOf(
                SystemBridgeProtocol.HOOK_CRASH_GUARD_STATUS,
                SystemBridgeProtocol.HOOK_CRASH_GUARD_RESET,
            )
            if (!isCrashGuard && !sessionId.matches(Regex("[A-Za-z0-9_.:-]{1,96}"))) return Bundle().apply {
                putInt("version", protocolVersion)
                putBoolean("success", false)
                putString("error", "Invalid session ID")
            }
            val response = orderedRequest(
                Intent(SystemBridgeProtocol.HOOK_ACTION)
                    .setPackage(targetPackage)
                    .putExtra("version", protocolVersion)
                    .putExtra("operation", request.operationId)
                    .putExtra("sessionId", sessionId)
            )
            if (response?.getBoolean("success") == true &&
                request.operationId == SystemBridgeProtocol.HOOK_DISABLE_SESSION) {
                XposedHookRuntimeBridge.unregisterSession(sessionId)
            }
            return response
        }
        val eventToken = request.payload.string("eventToken")
        if (!sessionId.matches(Regex("[A-Za-z0-9_.:-]{1,96}")) || eventToken.length !in 32..128) {
            return Bundle().apply {
                putInt("version", protocolVersion)
                putBoolean("success", false)
                putString("error", "Invalid hook session credentials")
            }
        }
        val newlyRegistered = XposedHookRuntimeBridge.registerSession(sessionId, eventToken)
            ?: return Bundle().apply {
                putInt("version", protocolVersion)
                putBoolean("success", false)
                putString("error", "Session ID already has different credentials")
            }
        val intent = Intent(SystemBridgeProtocol.HOOK_ACTION)
            .setPackage(targetPackage)
            .putExtra("version", protocolVersion)
            .putExtra("operation", request.operationId)
            .putExtra("sessionId", sessionId)
            .putExtra("eventToken", eventToken)
            .putExtra("className", request.payload.string("className"))
            .putExtra("memberKind", request.payload.string("memberKind", "method"))
            .putExtra("captureValues", (request.payload["captureValues"] as? ConfigValue.BooleanValue)?.value ?: false)
            .putExtra("methodName", request.payload.string("methodName"))
            .putExtra("parameterCount", request.payload["parameterCount"].numberOrNull()?.toInt() ?: -1)
            .putExtra("parameterTypes", request.payload.string("parameterTypes"))
            .putExtra("returnType", request.payload.string("returnType"))
            .putExtra("lifecycle", request.payload.string("lifecycle", "before"))
            .putExtra("mode", request.payload.string("mode", "observe"))
            .putExtra("replacementType", request.payload.string("replacementType", "null"))
            .putExtra("replacementValue", request.payload.string("replacementValue"))
        val result = orderedRequest(intent)
        // A failed reinstall must not remove an existing live listener's token.
        if (result?.getBoolean("success") != true && newlyRegistered) {
            XposedHookRuntimeBridge.unregisterSessionIfMatching(sessionId, eventToken)
        }
        return result
    }

    private data class OrderedBridgeReply(val data: Bundle?, val outcome: XposedBridgeProbe)

    private suspend fun orderedRequest(intent: Intent, requestTimeoutMs: Long = 2_500L): Bundle? =
        orderedBridgeReply(intent, requestTimeoutMs).data

    private suspend fun orderedBridgeReply(intent: Intent, requestTimeoutMs: Long): OrderedBridgeReply =
        withTimeoutOrNull(requestTimeoutMs) {
            suspendCancellableCoroutine { continuation ->
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(context: Context?, intent: Intent?) {
                        if (!continuation.isActive) return
                        val data = getResultExtras(false)
                        val version = data?.takeIf { it.containsKey("version") }?.getInt("version")
                        continuation.resume(OrderedBridgeReply(
                            data = data?.takeIf { version == protocolVersion },
                            outcome = XposedBridgeProbe.fromReply(
                                protocolVersion, version, data?.getBoolean("success") == true,
                            ),
                        ))
                    }
                }
                try {
                    context.sendOrderedBroadcast(
                        intent,
                        null,
                        receiver,
                        Handler(Looper.getMainLooper()),
                        0,
                        null,
                        null,
                    )
                } catch (error: Exception) {
                    // OEM policy or transport failures must not crash settings or automation.
                    Log.w("YAutoBridge", "Ordered bridge request failed: " + error.javaClass.simpleName)
                    if (continuation.isActive) continuation.resume(OrderedBridgeReply(
                        data = null,
                        outcome = if (error is SecurityException) XposedBridgeProbe.SEND_DENIED else XposedBridgeProbe.SEND_FAILED,
                    ))
                }
            }
        } ?: OrderedBridgeReply(null, XposedBridgeProbe.TIMEOUT)

    override suspend fun status(): CollectorStatus = probeSystemBridge().toCollectorStatus()

    private fun XposedBridgeProbe.toCollectorStatus() =
        CollectorStatus(id, this == XposedBridgeProbe.READY, userText(messageKey))

    override suspend fun collect(context: DiagnosticContext): List<DiagnosticRecord> {
        val bridge = probeSystemBridge(force = true)
        val bridgeStatus = bridge.toCollectorStatus()
        val probeResult = if (bridgeStatus.available) {
            try {
                probeSystemEventDelivery()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
        } else false
        val delivery = XposedEventTransportHealth.snapshot()
        // PING proves only the system bridge is reachable. Event delivery is
        // measured independently; a permission grant and eleven installed
        // Hooks did not prevent the OEM senderUid=-1 rejection.
        return listOf(
            DiagnosticRecord(
                DiagnosticSource.LSPOSED,
                System.currentTimeMillis(),
                title = userText("diagnostics.xposed.title"),
                message = bridgeStatus.message.orEmpty(),
                context = context,
                attributes = mapOf("ping" to bridge.name, "expectedProtocol" to protocolVersion.toString()),
            ),
            DiagnosticRecord(
                DiagnosticSource.LSPOSED,
                System.currentTimeMillis(),
                severity = if (!probeResult ||
                    (delivery.lastRuntimeFailureEpochMs > 0 &&
                        System.currentTimeMillis() - delivery.lastRuntimeFailureEpochMs in 0L..300_000L) ||
                    (delivery.lastRejectedEpochMs > 0 &&
                        System.currentTimeMillis() - delivery.lastRejectedEpochMs in 0L..300_000L))
                    DiagnosticSeverity.WARNING else DiagnosticSeverity.INFO,
                title = userText("diagnostics.xposed.transport_title"),
                message = userText(
                    "diagnostics.xposed.transport_message",
                    userText(when {
                        !bridgeStatus.available -> "diagnostics.xposed.transport_not_run"
                        probeResult -> "diagnostics.xposed.transport_pass"
                        else -> "diagnostics.xposed.transport_fail"
                    }),
                    delivery.accepted,
                    delivery.forwarded,
                    delivery.rejected,
                    delivery.runtimeFailures,
                    delivery.lastAcceptedType.ifBlank { "-" },
                    delivery.lastForwardedType.ifBlank { "-" },
                    delivery.lastRejectedReason.ifBlank { "-" },
                ),
                context = context,
            ),
        )
    }

    private companion object {
        val PACKAGE_NAME = Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+")
    }
}
