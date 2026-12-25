package com.yagay.yauto.platform.xposed

/** Outcome of a read-only PING. A matching reply is not proof of event authentication. */
internal enum class XposedBridgeProbe(val messageKey: String, val retryable: Boolean = false) {
    READY("diagnostics.xposed.connected"),
    NO_REPLY("diagnostics.xposed.no_reply", true),
    TIMEOUT("diagnostics.xposed.timeout", true),
    SEND_DENIED("diagnostics.xposed.send_denied"),
    SEND_FAILED("diagnostics.xposed.send_failed"),
    PROTOCOL_MISMATCH("diagnostics.xposed.protocol_mismatch"),
    REJECTED("diagnostics.xposed.ping_rejected");

    companion object {
        fun fromReply(expected: Int, version: Int?, success: Boolean): XposedBridgeProbe = when {
            version == null -> NO_REPLY
            expected != version -> PROTOCOL_MISMATCH
            success -> READY
            else -> REJECTED
        }
    }
}

internal data class XposedBridgeProbeSample(val outcome: XposedBridgeProbe, val completedMs: Long) {
    fun isFresh(nowMs: Long): Boolean =
        nowMs - completedMs in 0L..(if (outcome == XposedBridgeProbe.READY) 10_000L else 2_000L)
}
