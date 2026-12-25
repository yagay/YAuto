package com.yagay.yauto.core.runtime

import com.yagay.yauto.core.model.ConfigValue
import com.yagay.yauto.core.model.RuntimeEvent
import com.yagay.yauto.core.model.numberOrNull
import com.yagay.yauto.core.model.string

/** Only higher-order gestures that are actually configured may delay shorter ones. */
data class HardwareKeyGesturePlan(
    val single: Boolean = false,
    val double: Boolean = false,
    val triple: Boolean = false,
    val longThresholdsMs: Set<Long> = emptySet(),
    val singleHoldLimitMs: Long = 500L,
)

/**
 * One non-consuming recognizer for all hardware observers. Long press is armed on DOWN;
 * when it fires, UP only cleans up. Counted presses fire on their terminal DOWN unless
 * a configured higher-count gesture still needs to be distinguished.
 */
class HardwareKeyGestureRecognizer(
    private val clock: () -> Long,
    private val schedule: (Long, () -> Unit) -> (() -> Unit),
    private val planFor: (RuntimeEvent) -> HardwareKeyGesturePlan,
    private val emit: (RuntimeEvent) -> Unit,
) {
    private val lock = Any()
    private val activeKeys = linkedMapOf<KeyIdentity, DownState>()
    private val sequences = linkedMapOf<KeyIdentity, PressSequence>()
    private val activeCombos = linkedSetOf<KeyPair>()

    fun accept(event: RuntimeEvent) {
        if (event.typeId != RAW_EVENT) return
        val identity = event.identity() ?: return
        when (event.payload.string("action")) {
            "down" -> onDown(identity, event)
            "up" -> onUp(identity, event)
        }
    }

    fun clear() = synchronized(lock) {
        activeKeys.values.forEach { it.cancelTimers() }
        sequences.values.forEach { it.cancel?.invoke() }
        activeKeys.clear()
        sequences.clear()
        activeCombos.clear()
    }

    private fun onDown(identity: KeyIdentity, event: RuntimeEvent) {
        if ((event.payload["repeatCount"].numberOrNull()?.toInt() ?: 0) > 0) return
        val immediate = mutableListOf<RuntimeEvent>()
        synchronized(lock) {
            if (identity in activeKeys) return
            val now = clock()
            val previous = sequences.remove(identity)
            previous?.cancel?.invoke()
            val prior = previous?.takeIf { now - it.releaseAt < MULTI_PRESS_WINDOW_MS }
            if (previous != null && prior == null) finishTaps(identity, previous)?.let(immediate::add)
            val plan = planFor(event)
            val down = DownState(now, event, plan, (prior?.count ?: 0) + 1, prior?.maxHoldMs ?: 0L)
            activeKeys[identity] = down

            val terminalGesture = when {
                down.count == 3 && plan.triple -> "triple_press"
                down.count == 2 && plan.double && !plan.triple -> "double_press"
                else -> null
            }
            if (terminalGesture != null) {
                down.consumed = true
                immediate += gestureEvent(identity, down.event, terminalGesture, down.count, down.previousMaxHoldMs)
            } else {
                for (threshold in plan.longThresholdsMs.filter { it > 0 }.sorted()) {
                    down.timers += schedule(threshold) {
                        val result = synchronized(lock) {
                            if (activeKeys[identity] !== down) null
                            else fireLong(identity, down, threshold, clock() - down.startedAt)
                        }
                        result?.let(emit)
                    }
                }
            }

            activeKeys.keys.filter { it != identity && compatibleDevices(it.deviceId, identity.deviceId) }
                .forEach { other ->
                    val pair = KeyPair.of(other, identity)
                    if (activeCombos.add(pair)) immediate += comboEvent(pair, event)
                }
        }
        immediate.forEach(emit)
    }

    private fun onUp(identity: KeyIdentity, event: RuntimeEvent) {
        val immediate = mutableListOf<RuntimeEvent>()
        synchronized(lock) {
            val down = activeKeys.remove(identity) ?: return
            activeCombos.removeAll { identity == it.first || identity == it.second }
            down.cancelTimers()
            val canceled = (event.payload["canceled"] as? ConfigValue.BooleanValue)?.value == true ||
                ((event.payload["flags"].numberOrNull()?.toInt() ?: 0) and 0x20) != 0
            if (canceled || down.consumed) return
            val now = clock()
            val holdMs = (now - down.startedAt).coerceAtLeast(0L)
            // Normally timers fire while held. If the scheduler was stalled, don't
            // lose a genuine long press that completed before the UP was processed.
            down.plan.longThresholdsMs.sorted().filter { it > 0 && it <= holdMs }.forEach { threshold ->
                fireLong(identity, down, threshold, holdMs)?.let(immediate::add)
            }
            if (down.longFired.isEmpty()) {
                val tapLimit = down.plan.longThresholdsMs.minOrNull()
                    ?: maxOf(500L, down.plan.singleHoldLimitMs)
                if (holdMs < tapLimit) {
                    val sequence = PressSequence(down.count, maxOf(holdMs, down.previousMaxHoldMs),
                        now, event, down.plan)
                    val mayExtend = when (down.count) {
                        1 -> down.plan.double || down.plan.triple
                        2 -> down.plan.triple
                        else -> false
                    }
                    if (mayExtend) {
                        sequences[identity] = sequence
                        sequence.cancel = schedule(MULTI_PRESS_WINDOW_MS) {
                            val result = synchronized(lock) {
                                if (sequences[identity] !== sequence) null
                                else {
                                    sequences.remove(identity)
                                    finishTaps(identity, sequence)
                                }
                            }
                            result?.let(emit)
                        }
                    } else {
                        finishTaps(identity, sequence)?.let(immediate::add)
                    }
                }
            }
        }
        immediate.forEach(emit)
    }

    private fun fireLong(identity: KeyIdentity, down: DownState, threshold: Long, holdMs: Long): RuntimeEvent? {
        if (down.consumed || !down.longFired.add(threshold)) return null
        return gestureEvent(identity, down.event, "long_press", 1, maxOf(threshold, holdMs), threshold)
    }

    private fun finishTaps(identity: KeyIdentity, sequence: PressSequence): RuntimeEvent? {
        val gesture = when {
            sequence.count == 1 && sequence.plan.single -> "single_press"
            sequence.count == 2 && sequence.plan.double -> "double_press"
            sequence.count == 3 && sequence.plan.triple -> "triple_press"
            else -> return null
        }
        return gestureEvent(identity, sequence.event, gesture, sequence.count, sequence.maxHoldMs)
    }

    private fun gestureEvent(
        identity: KeyIdentity, event: RuntimeEvent, gesture: String,
        count: Int, maxHoldMs: Long, threshold: Long? = null,
    ): RuntimeEvent = RuntimeEvent(
        typeId = GESTURE_EVENT,
        payload = buildMap {
            put("keyCode", ConfigValue.NumberValue(identity.keyCode.toDouble()))
            put("scanCode", ConfigValue.NumberValue(identity.scanCode.toDouble()))
            put("linuxEvKey", ConfigValue.NumberValue(identity.linuxEvKey.toDouble()))
            put("deviceId", ConfigValue.NumberValue(identity.deviceId.toDouble()))
            event.payload["mscScan"]?.let { put("mscScan", it) }
            put("pressCount", ConfigValue.NumberValue(count.toDouble()))
            put("maxHoldMs", ConfigValue.NumberValue(maxHoldMs.toDouble()))
            put("gesture", ConfigValue.StringValue(gesture))
            threshold?.let { put("longPressThresholdMs", ConfigValue.NumberValue(it.toDouble())) }
        },
        source = event.source.ifBlank { "hardware-key.gesture" },
    )

    private fun comboEvent(pair: KeyPair, source: RuntimeEvent): RuntimeEvent =
        RuntimeEvent(
            typeId = COMBO_EVENT,
            payload = mapOf(
                "keyCode1" to ConfigValue.NumberValue(pair.first.keyCode.toDouble()),
                "scanCode1" to ConfigValue.NumberValue(pair.first.scanCode.toDouble()),
                "linuxEvKey1" to ConfigValue.NumberValue(pair.first.linuxEvKey.toDouble()),
                "keyCode2" to ConfigValue.NumberValue(pair.second.keyCode.toDouble()),
                "scanCode2" to ConfigValue.NumberValue(pair.second.scanCode.toDouble()),
                "linuxEvKey2" to ConfigValue.NumberValue(pair.second.linuxEvKey.toDouble()),
                "deviceId" to ConfigValue.NumberValue(
                    if (pair.first.deviceId == pair.second.deviceId) pair.first.deviceId.toDouble() else -1.0
                ),
            ),
            source = source.source.ifBlank { "hardware-key.combo" },
        )

    private fun RuntimeEvent.identity(): KeyIdentity? {
        val keyCode = payload["keyCode"].numberOrNull()?.toInt() ?: 0
        val scanCode = payload["scanCode"].numberOrNull()?.toInt() ?: 0
        val linuxEvKey = payload["linuxEvKey"].numberOrNull()?.toInt() ?: 0
        val deviceId = payload["deviceId"].numberOrNull()?.toInt() ?: -1
        if (keyCode <= 0 && scanCode <= 0 && linuxEvKey <= 0) return null
        return KeyIdentity(keyCode, scanCode, linuxEvKey, deviceId)
    }

    private fun compatibleDevices(first: Int, second: Int): Boolean =
        first < 0 || second < 0 || first == second

    private data class KeyIdentity(
        val keyCode: Int,
        val scanCode: Int,
        val linuxEvKey: Int,
        val deviceId: Int,
    ) {
        val sortKey: String
            get() = "%08d:%08d:%08d:%08d".format(deviceId, keyCode, scanCode, linuxEvKey)
    }

    private data class KeyPair(
        val first: KeyIdentity,
        val second: KeyIdentity,
    ) {
        companion object {
            fun of(left: KeyIdentity, right: KeyIdentity): KeyPair =
                if (left.sortKey <= right.sortKey) KeyPair(left, right) else KeyPair(right, left)
        }
    }

    private class DownState(
        val startedAt: Long,
        val event: RuntimeEvent,
        val plan: HardwareKeyGesturePlan,
        val count: Int,
        val previousMaxHoldMs: Long,
        var consumed: Boolean = false,
        val longFired: MutableSet<Long> = linkedSetOf(),
        val timers: MutableList<() -> Unit> = mutableListOf(),
    ) {
        fun cancelTimers() = timers.forEach { it() }
    }

    private class PressSequence(
        val count: Int,
        val maxHoldMs: Long,
        val releaseAt: Long,
        val event: RuntimeEvent,
        val plan: HardwareKeyGesturePlan,
        var cancel: (() -> Unit)? = null,
    )

    private companion object {
        const val RAW_EVENT = "android.event.hardware_key"
        const val GESTURE_EVENT = "android.event.hardware_key_gesture"
        const val COMBO_EVENT = "android.event.hardware_key_combo"
        const val MULTI_PRESS_WINDOW_MS = 350L
    }
}
