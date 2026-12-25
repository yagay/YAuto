package com.yagay.yauto.platform.android

import android.app.KeyguardManager
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.PowerManager
import android.view.Display
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import com.yagay.yauto.core.capability.CapabilityIds
import com.yagay.yauto.core.capability.CapabilityRequest
import com.yagay.yauto.core.model.ConfigValue
import com.yagay.yauto.core.model.userText
import com.yagay.yauto.core.registry.*

/** Replays the ordinary system navigation gesture using the existing, authorized Root backend. */
internal class AndroidCircleToSearchFeaturePack(private val context: Context) : FeaturePack {
    override val id = "android.circle_search.root"

    override fun install(registry: FeatureRegistry) {
        registry.registerAction(
            FeatureDescriptor(
                FeatureId(FEATURE_ID), FeatureKind.ACTION,
                "Google Circle to Search (Root, experimental)",
                "Long-press the bottom gesture navigation control with Root. Enable Circle to Search in Android first.",
                FeatureCategory.UI_AUTOMATION,
                capabilities = setOf(CapabilityIds.PRIVILEGED_SHELL),
                implementationOptions = listOf(FeatureImplementationOption("root", setOf(AccessRequirement.ROOT))),
                keywords = setOf("circle to search", "google", "root", "navigation"),
                ownerPackId = id,
            )
        ) { _, ctx ->
            val power = context.getSystemService(PowerManager::class.java)
            val keyguard = context.getSystemService(KeyguardManager::class.java)
            if (power?.isInteractive != true || keyguard == null || keyguard.isDeviceLocked || keyguard.isKeyguardLocked) {
                return@registerAction ActionExecutionResult(false, message = userText("accessibility.circle_search_screen_unavailable"))
            }
            val command = runCatching { navigationLongPress() }.getOrNull()
                ?: return@registerAction ActionExecutionResult(false, message = userText("accessibility.circle_search_navigation_unavailable"))
            val result = ctx.capabilities.execute(
                CapabilityRequest(
                    capability = CapabilityIds.PRIVILEGED_SHELL,
                    operationId = FEATURE_ID,
                    payload = mapOf("command" to ConfigValue.StringValue(command)),
                    preferredBackendId = "root",
                    allowFallback = false,
                )
            )
            ActionExecutionResult(
                result.success, result.value,
                if (result.success) userText("accessibility.circle_search_gesture_dispatched") else result.message,
            )
        }
    }

    private fun navigationLongPress(): String? {
        val display = context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
            ?: return null
        val window = context.createDisplayContext(display)
            .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
        val metrics = window.getSystemService(WindowManager::class.java)?.currentWindowMetrics ?: return null
        if (!metrics.windowInsets.isVisible(WindowInsets.Type.navigationBars())) return null
        val bar = metrics.windowInsets.getInsets(WindowInsets.Type.navigationBars())
        if (bar.left != 0 || bar.right != 0 || bar.bottom <= 0) return null
        val density = window.resources.displayMetrics.density
        val bounds = metrics.bounds
        if (bounds.left != 0 || bounds.top != 0 || bounds.width() >= bounds.height() ||
            bar.bottom / density !in 8f..32f || bar.bottom >= bounds.height()
        ) return null

        val x = bounds.centerX()
        val y = bounds.bottom - (bar.bottom / 2).coerceAtLeast(1)
        val duration = (ViewConfiguration.getLongPressTimeout().toLong() + 250L).coerceIn(750L, 2500L)
        return "input swipe $x $y $x $y $duration"
    }

    private companion object {
        // Keep the ID from the earlier experimental UI so saved rules still resolve.
        const val FEATURE_ID = "accessibility.circle_to_search"
    }
}
