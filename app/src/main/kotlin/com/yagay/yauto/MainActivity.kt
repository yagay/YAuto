package com.yagay.yauto

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import com.yagay.yauto.ui.editor.LocalLiveSystemFieldPicker
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.yagay.yauto.ui.design.YAutoTheme

class MainActivity : ComponentActivity() {
    override fun attachBaseContext(base: android.content.Context) {
        super.attachBaseContext(com.yagay.common.sdk.plugin.YPluginRuntime.wrap(base))
    }

    private val graph: AppGraph
        get() = (application as YAutoApplication).graph

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            YAutoTheme {
                val source = remember(graph) {
                    liveAndroidFieldPicker(applicationContext, graph.quickSettingsTiles, graph.deviceQuickSettingsTiles)
                }
                CompositionLocalProvider(LocalLiveSystemFieldPicker provides source) {
                    YAutoAppScreen(graph)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // A package update terminates the old foreground service. Recover it when
        // the user returns, without clearing the persisted master/emergency pause.
        graph.workspace.snapshotOrNull()?.let { workspace ->
            AutomationRuntimeService.ensureRunningIfEnabled(this, workspace)
        }
        if (FeatureHealthScanner.autoScanEnabled(this)) {
            lifecycleScope.launch {
                delay(1_000L)
                graph.featureHealth.requestReadOnlyVerification()
            }
        }
    }
}
