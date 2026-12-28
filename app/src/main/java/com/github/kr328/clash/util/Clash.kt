package com.github.kr328.clash.util

import android.content.Context
import android.content.Intent
import android.net.VpnService
import com.github.kr328.clash.common.compat.startForegroundServiceCompat
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.design.store.UiStore
import com.github.kr328.clash.service.ClashService
import com.github.kr328.clash.service.TunService
import com.github.kr328.clash.service.model.RunMode
import com.github.kr328.clash.service.util.sendBroadcastSelf

fun Context.startClashService(): Intent? {
    when (UiStore(this).runMode) {
        RunMode.VPN -> {
            VpnService.prepare(this)?.let { return it }
            startForegroundServiceCompat(TunService::class.intent)
        }
        RunMode.ROOT -> startForegroundServiceCompat(ClashService::class.intent.setAction(ClashService.ROOT))
        RunMode.PROXY -> startForegroundServiceCompat(ClashService::class.intent)
    }

    return null
}

fun Context.stopClashService() {
    sendBroadcastSelf(Intent(Intents.ACTION_CLASH_REQUEST_STOP))
}