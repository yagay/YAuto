package com.yagay.yauto.core.runtime

import com.yagay.yauto.core.model.ConfigValue
import com.yagay.yauto.core.model.RuntimeEvent
import com.yagay.yauto.core.model.numberOrNull
import com.yagay.yauto.core.model.string
import org.junit.Assert.*
import org.junit.Test

class HardwareKeyGestureRecognizerTest {
    private class Fixture(plan: HardwareKeyGesturePlan) {
        var now = 0L
        private val pending = linkedMapOf<() -> Unit, Long>()
        val events = mutableListOf<RuntimeEvent>()
        val gestures get() = events.filter { it.typeId == "android.event.hardware_key_gesture" }
            .map { it.payload.string("gesture") }

        val recognizer = HardwareKeyGestureRecognizer(
            clock = { now },
            schedule = { delay, task ->
                pending[task] = now + delay
                val cancel: () -> Unit = { pending.remove(task); Unit }
                cancel
            },
            planFor = { plan },
            emit = { events += it },
        )

        fun advance(to: Long) {
            while (true) {
                val next = pending.entries.filter { it.value <= to }.minByOrNull { it.value } ?: break
                val task = next.key
                now = next.value
                pending.remove(task)
                task()
            }
            now = to
        }

        fun key(action: String, code: Int = 24, repeat: Int = 0, canceled: Boolean = false, device: Int = 1) {
            recognizer.accept(RuntimeEvent(
                typeId = "android.event.hardware_key",
                payload = mapOf(
                    "keyCode" to ConfigValue.NumberValue(code.toDouble()),
                    "deviceId" to ConfigValue.NumberValue(device.toDouble()),
                    "action" to ConfigValue.StringValue(action),
                    "repeatCount" to ConfigValue.NumberValue(repeat.toDouble()),
                    "canceled" to ConfigValue.BooleanValue(canceled),
                ),
                source = "lsposed.system_server",
            ))
        }
        fun tap(at: Long, code: Int = 24, device: Int = 1) {
            advance(at); key("down", code, device = device)
            advance(at + 35L); key("up", code, device = device)
        }
    }

    @Test fun longPressFiresAtConfiguredThresholdWhileHeldExactlyOnce() = with(Fixture(
        HardwareKeyGesturePlan(single = true, double = true, longThresholdsMs = setOf(700L))
    )) {
        key("down")
        advance(699); key("down", repeat = 1)
        assertTrue(gestures.isEmpty())
        advance(700)
        assertEquals(listOf("long_press"), gestures)
        advance(1000); key("down", repeat = 2); key("up")
        advance(2000)
        assertEquals(listOf("long_press"), gestures)
    }

    @Test fun multipleLongThresholdsEachFireOnlyOnceWhileHeld() = with(Fixture(
        HardwareKeyGesturePlan(longThresholdsMs = setOf(300L, 800L))
    )) {
        key("down"); advance(300)
        assertEquals(listOf("long_press"), gestures)
        advance(800)
        assertEquals(listOf(300.0, 800.0), events.map { it.payload["longPressThresholdMs"].numberOrNull() })
        key("up"); advance(1500)
        assertEquals(2, gestures.size)
    }

    @Test fun doubleOnlyFiresOnSecondDownNotSecondReleaseOrTimeout() = with(Fixture(
        HardwareKeyGesturePlan(single = true, double = true, longThresholdsMs = setOf(500L))
    )) {
        tap(0); advance(120); key("down")
        assertEquals(listOf("double_press"), gestures)
        advance(800); key("up"); advance(1500)
        assertEquals(listOf("double_press"), gestures)
    }

    @Test fun tripleWinsOverDoubleAndFiresOnThirdDown() = with(Fixture(
        HardwareKeyGesturePlan(single = true, double = true, triple = true)
    )) {
        tap(0); tap(120)
        assertTrue(gestures.isEmpty())
        advance(240); key("down")
        assertEquals(listOf("triple_press"), gestures)
        advance(300); key("up"); advance(900)
        assertEquals(listOf("triple_press"), gestures)
    }

    @Test fun doubleWaitsOnlyWhenTripleCanStillWin() = with(Fixture(
        HardwareKeyGesturePlan(single = true, double = true, triple = true)
    )) {
        tap(0); tap(120)
        advance(504)
        assertTrue(gestures.isEmpty())
        advance(505)
        assertEquals(listOf("double_press"), gestures)
    }

    @Test fun singleOnlyHasNoClickWindowDelayAndCannotFireAfterLong() = with(Fixture(
        HardwareKeyGesturePlan(single = true, longThresholdsMs = setOf(500L))
    )) {
        tap(0)
        assertEquals(listOf("single_press"), gestures)
        advance(500); key("down"); advance(1000)
        assertEquals(listOf("single_press", "long_press"), gestures)
        key("up"); advance(1500)
        assertEquals(listOf("single_press", "long_press"), gestures)
    }

    @Test fun repeatCanceledAndResetNeverCreateGhostGestures() = with(Fixture(
        HardwareKeyGesturePlan(single = true, double = true, longThresholdsMs = setOf(500L))
    )) {
        key("down"); advance(100); key("down", repeat = 1); key("up", canceled = true)
        advance(700); tap(800); recognizer.clear(); advance(1600)
        assertTrue(gestures.isEmpty())
    }

    @Test fun differentKeysAndDevicesNeverCombineAndComboStillFiresOnDown() = with(Fixture(
        HardwareKeyGesturePlan(double = true, triple = true)
    )) {
        tap(0); tap(120, device = 2); tap(240, code = 25)
        advance(800)
        assertTrue(gestures.isEmpty())
        key("down", 24); key("down", 25)
        assertEquals(1, events.count { it.typeId == "android.event.hardware_key_combo" })
        key("up", 24); key("up", 25)
    }
}
