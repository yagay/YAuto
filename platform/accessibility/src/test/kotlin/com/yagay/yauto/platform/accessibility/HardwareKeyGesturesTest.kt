package com.yagay.yauto.platform.accessibility

import org.junit.Assert.assertEquals
import org.junit.Test

class HardwareKeyGesturesTest {
    private class Fixture {
        var now = 0L
        private val pending = linkedMapOf<() -> Unit, Long>()
        val emitted = mutableListOf<Pair<Int, String>>()
        val gestures = HardwareKeyGestures(
            scheduleAt = { at, task ->
                pending[task] = at
                val cancel: () -> Unit = { pending.remove(task); Unit }
                cancel
            },
            emit = { key, gesture -> emitted += key.keyCode to gesture },
        )

        fun advance(to: Long) {
            while (true) {
                val next = pending.entries.filter { it.value <= to }.minByOrNull { it.value } ?: break
                val callback = next.key
                now = next.value
                pending.remove(callback)
                callback()
            }
            now = to
        }

        fun down(code: Int = 24, device: Int = 1, start: Long = now, repeat: Int = 0) =
            gestures.down(PhysicalKey(device, code), start, repeat)
        fun up(start: Long, code: Int = 24, device: Int = 1, canceled: Boolean = false) =
            gestures.up(PhysicalKey(device, code), start, now, canceled)
        fun tap(at: Long, code: Int = 24, device: Int = 1) {
            advance(at); down(code, device)
            advance(at + 35); up(at, code, device)
        }
    }

    @Test fun longPressFiresWhileHeldAndOnlyOnce() = with(Fixture()) {
        down()
        advance(499); down(start = 0, repeat = 1)
        assertEquals(emptyList<Pair<Int, String>>(), emitted)
        advance(500)
        assertEquals(listOf(24 to "long_press"), emitted)
        advance(650); down(start = 0, repeat = 2); up(0)
        advance(1100)
        assertEquals(listOf(24 to "long_press"), emitted)
    }

    @Test fun threeTapsDoNotAlsoFireSingleOrDouble() = with(Fixture()) {
        tap(0); tap(120)
        assertEquals(emptyList<Pair<Int, String>>(), emitted)
        tap(240); advance(900)
        assertEquals(listOf(24 to "triple_press"), emitted)
    }

    @Test fun singleAndDoubleFireAfterTheirOwnWindow() = with(Fixture()) {
        tap(0); advance(334)
        assertEquals(emptyList<Pair<Int, String>>(), emitted)
        advance(335)
        tap(500); tap(650); advance(985)
        assertEquals(listOf(24 to "single_press", 24 to "double_press"), emitted)
    }

    @Test fun otherKeysAndDevicesNeverCombine() = with(Fixture()) {
        tap(0); tap(120, 25); tap(240, device = 2); advance(800)
        assertEquals(listOf(24 to "single_press", 25 to "single_press", 24 to "single_press"), emitted)
    }

    @Test fun cancellationAndServiceResetDropPendingTriggers() = with(Fixture()) {
        down(); advance(100); up(0, canceled = true)
        tap(150); gestures.reset(); advance(900)
        assertEquals(emptyList<Pair<Int, String>>(), emitted)
    }

    @Test fun previousReleaseCannotEndAReplacementPress() = with(Fixture()) {
        down(); advance(70); down()
        advance(100); up(0)
        advance(570); up(70); advance(950)
        assertEquals(listOf(24 to "long_press"), emitted)
    }
}
