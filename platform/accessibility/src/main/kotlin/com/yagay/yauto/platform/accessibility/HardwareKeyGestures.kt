package com.yagay.yauto.platform.accessibility

data class PhysicalKey(val deviceId: Int, val keyCode: Int)

/** Classifies non-consuming observations. Callbacks and timeouts run on one event loop. */
class HardwareKeyGestures(
    private val scheduleAt: (uptimeMs: Long, task: () -> Unit) -> (() -> Unit),
    private val emit: (PhysicalKey, String) -> Unit,
) {
    private class State {
        var pressedAt: Long? = null
        var longSent = false
        var taps = 0
        var tapDeadline = 0L
        var cancel: (() -> Unit)? = null
    }

    private val active = linkedMapOf<PhysicalKey, State>()

    fun down(key: PhysicalKey, downTime: Long, repeat: Int) {
        if (key.keyCode <= 0 || repeat != 0) return
        val previous = active[key]
        if (previous?.pressedAt == downTime) return
        if (previous?.pressedAt != null) discard(key)
        if (previous?.pressedAt == null && previous != null && downTime >= previous.tapDeadline) {
            finishTaps(key, previous)
        }
        if (key !in active && active.size >= MAX_ACTIVE_KEYS) discard(active.keys.first())
        val state = active.getOrPut(key) { State() }
        state.cancel?.invoke()
        state.pressedAt = downTime
        state.cancel = scheduleAt(downTime + LONG_PRESS_MS) {
            if (active[key] === state && state.pressedAt == downTime) sendLongPress(key, state)
        }
    }

    fun up(key: PhysicalKey, downTime: Long, eventTime: Long, canceled: Boolean) {
        val state = active[key] ?: return
        if (state.pressedAt != downTime) return
        if (canceled || eventTime < downTime) {
            discard(key)
            return
        }
        state.cancel?.invoke()
        if (eventTime - downTime >= LONG_PRESS_MS) sendLongPress(key, state)
        if (state.longSent) {
            discard(key)
            return
        }
        state.pressedAt = null
        state.taps++
        if (state.taps == 3) {
            discard(key)
            emit(key, "triple_press")
        } else {
            state.tapDeadline = eventTime + MULTI_PRESS_MS
            val deadline = state.tapDeadline
            state.cancel = scheduleAt(deadline) {
                if (active[key] === state && state.pressedAt == null && state.tapDeadline == deadline) {
                    finishTaps(key, state)
                }
            }
        }
    }

    fun reset() {
        active.values.forEach { it.cancel?.invoke() }
        active.clear()
    }

    private fun sendLongPress(key: PhysicalKey, state: State) {
        if (state.longSent) return
        state.longSent = true
        state.taps = 0
        emit(key, "long_press")
    }

    private fun finishTaps(key: PhysicalKey, state: State) {
        val count = state.taps
        discard(key)
        if (count > 0) emit(key, if (count == 1) "single_press" else "double_press")
    }

    private fun discard(key: PhysicalKey) {
        active.remove(key)?.cancel?.invoke()
    }

    private companion object {
        const val LONG_PRESS_MS = 500L
        const val MULTI_PRESS_MS = 300L
        const val MAX_ACTIVE_KEYS = 64
    }
}
