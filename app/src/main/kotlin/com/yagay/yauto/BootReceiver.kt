package com.yagay.yauto

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED &&
            RuntimeSettingsPreferences.startAtBoot(context)) {
            AutomationRuntimeService.start(context, boot = true)
            return
        }
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED ||
            !RuntimeSettingsPreferences.startAtBoot(context) ||
            RuntimeSettingsPreferences.emergencyLatched(context)) return

        // Android kills the running service when the APK is replaced. Resume
        // the saved enabled workspace directly; never manufacture a boot event.
        val pending = goAsync()
        val app = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val graph = (app as YAutoApplication).graph
                val workspace = graph.workspace.snapshotOrNull() ?: graph.workspace.load()
                AutomationRuntimeService.ensureRunningIfEnabled(app, workspace)
            } catch (error: Exception) {
                StartupFailureRecorder.record(app, "runtime:package-replaced", error)
            } finally {
                pending.finish()
            }
        }
    }
}
