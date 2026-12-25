package com.yagay.yauto.platform.xposed

object SystemBridgeProtocol {
    const val VERSION = 1
    const val ACTION = "com.yagay.yauto.SYSTEM_OPERATION"
    const val PERMISSION = "com.yagay.yauto.permission.SYSTEM_BRIDGE"
    const val PING = "ping"
    const val GOOGLE_CIRCLE_SEARCH = "system.google.circle_search"
}
