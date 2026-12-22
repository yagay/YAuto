package com.yagay.yauto

import android.content.Context
import android.os.Build
import com.yagay.common.sdk.device.YDeviceCompat
import com.yagay.common.services.YAndroidPrivilegeAdapters
import com.yagay.yauto.core.model.userText
import com.yagay.yauto.core.capability.*
import com.yagay.yauto.core.diagnostics.*
import com.yagay.yauto.core.importer.ImporterRegistry
import com.yagay.yauto.core.logging.*
import com.yagay.yauto.core.registry.FeaturePack
import com.yagay.yauto.core.registry.FeatureRegistry
import com.yagay.yauto.core.runtime.AutomationRuntime
import com.yagay.yauto.core.runtime.ReconcilingWorkspaceRepository
import com.yagay.yauto.feature.standard.StandardFeaturePacks
import com.yagay.yauto.platform.accessibility.AccessibilityBackend
import com.yagay.yauto.platform.accessibility.AccessibilityDiagnosticCollector
import com.yagay.yauto.platform.accessibility.AccessibilityFeaturePack
import com.yagay.yauto.platform.accessibility.AccessibilityKeyFeaturePack
import com.yagay.yauto.platform.android.*
import com.yagay.yauto.platform.root.*
import com.yagay.yauto.platform.shizuku.ShizukuBackend
import com.yagay.yauto.platform.xposed.LsposedLogCollector
import com.yagay.yauto.platform.xposed.XposedBackend

class AppGraph(context: Context) {
    private val appContext = context.applicationContext

    val features = FeatureRegistry()
    /**
     * Reserved for YAuto-native import/export formats. Third-party compatibility importers are
     * intentionally not registered in the main product graph.
     */
    val importers = ImporterRegistry()
    val diagnosticRegistry = DiagnosticRegistry()
    val traceStore = InMemoryExecutionTracer()
    private val persistentTracer = FileExecutionTracer(appContext)
    val tracer: ExecutionTracer = SequencedExecutionTracer(CompositeExecutionTracer(listOf(traceStore, persistentTracer)))

    val rootShell by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { RootShell() }
    val shizuku by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { ShizukuBackend(appContext) }
    val xposed by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { XposedBackend(appContext) }
    val accessibility by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { AccessibilityBackend() }
    private val workspaceStorage = JsonWorkspaceRepository(appContext)
    val workspace = ReconcilingWorkspaceRepository(workspaceStorage, features)
    val importReports = JsonImportReportStore(appContext)
    val quickSettingsTiles by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { QuickSettingsTileController(appContext) }
    val overlaySurfaces by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { OverlaySurfaceController(appContext) }

    val capabilities = CapabilityBroker(environmentProvider = {
        val device = YDeviceCompat.inspect(appContext)
        RuntimeEnvironment(
            sdkInt = device.api(),
            manufacturer = device.manufacturer(),
            brand = Build.BRAND,
            model = device.model(),
        )
    })
    val diagnostics = DiagnosticCoordinator(diagnosticRegistry)
    val runtime = AutomationRuntime(workspace, features, capabilities, tracer)

    init {
        installCatalog("features.standard.catalog") { StandardFeaturePacks.all(runtime, runtime) }
        installCatalog("features.android.catalog") {
            AndroidFeaturePacks.all(appContext, quickSettingsTiles, overlaySurfaces)
        }
        installPack("feature:accessibility") { AccessibilityFeaturePack() }
        installPack("feature:accessibility.key") { AccessibilityKeyFeaturePack() }

        safelyUnit("backend:root") { capabilities.register(RootBackend(rootShell)) }
        safelyUnit("backend:shizuku") { capabilities.register(shizuku) }
        safelyUnit("backend:lsposed") { capabilities.register(xposed) }
        safelyUnit("backend:accessibility") { capabilities.register(accessibility) }

        safelyUnit("diagnostic:execution-files") {
            diagnosticRegistry.register(ExecutionFileDiagnosticCollector(appContext))
        }
        safelyUnit("diagnostic:import-reports") {
            diagnosticRegistry.register(ImportReportDiagnosticCollector(appContext))
        }
        safelyUnit("diagnostic:notification-access") {
            diagnosticRegistry.register(NotificationAccessDiagnosticCollector(appContext))
        }
        safelyUnit("diagnostic:accessibility") {
            diagnosticRegistry.register(AccessibilityDiagnosticCollector())
        }
        // Read-only shared capability evidence; the original suspend backends own execution.
        safelyUnit("diagnostic:ycommon") {
            diagnosticRegistry.register(object : DiagnosticCollector {
                override val id = "ycommon.platform"
                override suspend fun status() = CollectorStatus(id, true)
                override suspend fun collect(context: DiagnosticContext): List<DiagnosticRecord> {
                    val device = YDeviceCompat.inspect(appContext)
                    val enabled = YAndroidPrivilegeAdapters.ownAccessibilityEnabled(appContext)
                    return listOf(DiagnosticRecord(
                        source = DiagnosticSource.ANDROID,
                        timestampEpochMs = System.currentTimeMillis(),
                        title = userText("diagnostics.accessibility.title"),
                        message = userText(if(enabled) "diagnostics.enabled" else "diagnostics.disabled"),
                        context = context,
                        attributes = mapOf("accessibilityEnabled" to enabled.toString(),
                            "family" to device.family().name, "api" to device.api().toString(),
                            "shizukuPermission" to shizuku.hasPermission().toString())
                    ))
                }
            })
        }
        safelyUnit("diagnostic:root") { diagnosticRegistry.register(RootDiagnosticCollector(rootShell)) }
        safelyUnit("diagnostic:lsposed-log") { diagnosticRegistry.register(LsposedLogCollector(rootShell)) }
        safelyUnit("diagnostic:shizuku") { diagnosticRegistry.register(shizuku) }
        safelyUnit("diagnostic:xposed") { diagnosticRegistry.register(xposed) }
    }

    private fun installCatalog(component: String, factory: () -> List<FeaturePack>) {
        safely(component, factory).orEmpty().forEach { pack ->
            installPack("feature:${pack.id}") { pack }
        }
    }

    private fun installPack(component: String, factory: () -> FeaturePack) {
        var pack: FeaturePack? = null
        try {
            pack = factory()
            features.install(pack)
        } catch (error: Throwable) {
            if (error is VirtualMachineError || error is ThreadDeath) throw error
            pack?.let { runCatching { features.uninstallPack(it.id) } }
            StartupFailureRecorder.record(appContext, component, error)
        }
    }

    private fun safelyUnit(component: String, block: () -> Unit) {
        try {
            block()
        } catch (error: Throwable) {
            if (error is VirtualMachineError || error is ThreadDeath) throw error
            StartupFailureRecorder.record(appContext, component, error)
        }
    }

    private fun <T> safely(component: String, block: () -> T): T? = try {
        block()
    } catch (error: Throwable) {
        if (error is VirtualMachineError || error is ThreadDeath) throw error
        StartupFailureRecorder.record(appContext, component, error)
        null
    }
}
