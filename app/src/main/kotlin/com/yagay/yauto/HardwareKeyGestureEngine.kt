package com.yagay.yauto

import android.os.SystemClock
import com.yagay.yauto.core.model.FeatureRef
import com.yagay.yauto.core.model.RuntimeEvent
import com.yagay.yauto.core.model.string
import com.yagay.yauto.core.runtime.HardwareKeyGesturePlan
import com.yagay.yauto.core.runtime.HardwareKeyGestureRecognizer
import com.yagay.yauto.platform.accessibility.hardwareKeyLongPressThresholdMs
import com.yagay.yauto.platform.accessibility.matchesHardwareKeyIdentity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** One state machine for the merged LSPosed, Root and Accessibility hardware-key stream. */
internal class HardwareKeyGestureEngine(
    scope: CoroutineScope,
    emit: (RuntimeEvent) -> Unit,
) {
    @Volatile private var rules: List<FeatureRef> = emptyList()
    private val recognizer = HardwareKeyGestureRecognizer(
        clock = SystemClock::uptimeMillis,
        schedule = { milliseconds, task ->
            val job = scope.launch {
                delay(milliseconds)
                task()
            }
            val cancel: () -> Unit = { job.cancel() }
            cancel
        },
        planFor = ::planFor,
        emit = emit,
    )

    fun configure(features: List<FeatureRef>) {
        val next = features.filter { it.gesture() != null }.distinct()
        if (next != rules) {
            rules = next
            recognizer.clear()
        }
    }

    fun accept(event: RuntimeEvent) = recognizer.accept(event)
    fun clear() = recognizer.clear()

    private fun planFor(event: RuntimeEvent): HardwareKeyGesturePlan {
        val matching = rules.filter { matchesHardwareKeyIdentity(it.config, event.payload) }
        val singles = matching.filter { it.gesture() == "single_press" }
        return HardwareKeyGesturePlan(
            single = singles.isNotEmpty(),
            double = matching.any { it.gesture() == "double_press" },
            triple = matching.any { it.gesture() == "triple_press" },
            longThresholdsMs = matching.filter { it.gesture() == "long_press" }
                .map { hardwareKeyLongPressThresholdMs(it.config) }.toSet(),
            singleHoldLimitMs = singles.maxOfOrNull { hardwareKeyLongPressThresholdMs(it.config) } ?: 500L,
        )
    }

    private fun FeatureRef.gesture(): String? {
        val value = when (typeId) {
            "android.event.hardware_key_gesture" -> config.string("gesture", "single_press")
            "android.event.hardware_key" -> config.string("action", "any")
            else -> return null
        }
        return value.takeIf { it in setOf("single_press", "double_press", "triple_press", "long_press") }
    }
}
