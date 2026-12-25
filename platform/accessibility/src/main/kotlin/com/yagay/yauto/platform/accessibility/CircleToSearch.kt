package com.yagay.yauto.platform.accessibility

import android.app.KeyguardManager
import android.graphics.Rect
import android.os.PowerManager
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

internal enum class CircleSearchResult { SCREEN_UNAVAILABLE, NAVIGATION_UNAVAILABLE, GESTURE_CANCELED, GESTURE_DISPATCHED }

/**
 * Use only the same visible System UI navigation target the user can long-press.
 * This is not a Google API: successful dispatch does not confirm the overlay opened.
 */
internal suspend fun YAutoAccessibilityService.requestCircleToSearch(): CircleSearchResult {
    val power = getSystemService(PowerManager::class.java)
    val keyguard = getSystemService(KeyguardManager::class.java)
    if (power?.isInteractive != true || keyguard == null || keyguard.isDeviceLocked || keyguard.isKeyguardLocked) {
        return CircleSearchResult.SCREEN_UNAVAILABLE
    }
    val target = runCatching {
        val metrics = getSystemService(WindowManager::class.java)?.currentWindowMetrics ?: return@runCatching null
        val navInsets = metrics.windowInsets.getInsets(WindowInsets.Type.navigationBars())
        // Never guess a point in fullscreen mode, or when navigation is on the side.
        if (navInsets.bottom <= 0 || navInsets.left != 0 || navInsets.right != 0) return@runCatching null
        val screen = metrics.bounds
        val navigationBar = Rect(screen.left, screen.bottom - navInsets.bottom, screen.right, screen.bottom)
        windows.asSequence()
            .filter { it.type == AccessibilityWindowInfo.TYPE_SYSTEM }
            .mapNotNull { it.root }
            .filter { it.packageName?.toString() == SYSTEM_UI }
            .firstNotNullOfOrNull { root ->
                navigationTarget(root, navigationBar, navInsets.bottom / resources.displayMetrics.density <= 32f)
            }
    }.getOrNull() ?: return CircleSearchResult.NAVIGATION_UNAVAILABLE
    val hold = (ViewConfiguration.getLongPressTimeout().toLong() + 250L).coerceIn(750L, 2500L)
    return if (tap(target.centerX().toFloat(), target.centerY().toFloat(), hold)) {
        CircleSearchResult.GESTURE_DISPATCHED
    } else {
        CircleSearchResult.GESTURE_CANCELED
    }
}

private const val SYSTEM_UI = "com.android.systemui"
private val BUTTON_IDS = listOf("home_handle", "navigation_handle", "gesture_handle", "home")
private val FRAME_IDS = listOf("navigation_bar_frame", "navigation_bar_view", "navigation_bar")

private fun navigationTarget(root: AccessibilityNodeInfo, navigationBar: Rect, compactBar: Boolean): Rect? {
    fun find(ids: List<String>): Rect? = ids.firstNotNullOfOrNull { id ->
        val fullId = "$SYSTEM_UI:id/$id"
        val nodes = if (root.viewIdResourceName == fullId) listOf(root) else root.findAccessibilityNodeInfosByViewId(fullId)
        nodes.firstNotNullOfOrNull target@{ node ->
            if (!node.isVisibleToUser || node.packageName?.toString() != SYSTEM_UI) return@target null
            val bounds = Rect().apply { node.getBoundsInScreen(this) }
            bounds.takeIf {
                !it.isEmpty && navigationBar.contains(it.centerX(), it.centerY())
            }
        }
    }
    return find(BUTTON_IDS) ?: if (compactBar) {
        find(FRAME_IDS)?.takeIf { navigationBar.centerX() in it.left until it.right }
    } else null
}
