package com.yagay.yauto.platform.xposed

import org.junit.Assert.*
import org.junit.Test

class XposedBridgeProbeTest {
    @Test fun `only an affirmative matching protocol is ready`() {
        assertEquals(XposedBridgeProbe.READY, XposedBridgeProbe.fromReply(4, 4, true))
        assertEquals(XposedBridgeProbe.REJECTED, XposedBridgeProbe.fromReply(4, 4, false))
        assertEquals(XposedBridgeProbe.PROTOCOL_MISMATCH, XposedBridgeProbe.fromReply(4, 3, true))
        assertEquals(XposedBridgeProbe.NO_REPLY, XposedBridgeProbe.fromReply(4, null, false))
    }

    @Test fun `only temporary transport failures can retry`() {
        assertEquals(setOf(XposedBridgeProbe.NO_REPLY, XposedBridgeProbe.TIMEOUT),
            XposedBridgeProbe.entries.filter { it.retryable }.toSet())
    }

    @Test fun `cached failure expires faster than verified readiness`() {
        assertTrue(XposedBridgeProbeSample(XposedBridgeProbe.READY, 100).isFresh(4_000))
        assertFalse(XposedBridgeProbeSample(XposedBridgeProbe.TIMEOUT, 100).isFresh(4_000))
        assertFalse(XposedBridgeProbeSample(XposedBridgeProbe.READY, 100).isFresh(10_101))
        assertFalse(XposedBridgeProbeSample(XposedBridgeProbe.READY, 100).isFresh(99))
    }
}
