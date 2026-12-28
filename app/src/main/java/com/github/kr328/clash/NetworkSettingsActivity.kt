package com.github.kr328.clash

import android.database.ContentObserver
import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.service.StatusProvider
import com.github.kr328.clash.service.model.RunMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import com.github.kr328.clash.design.NetworkSettingsDesign
import com.github.kr328.clash.service.store.ServiceStore
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select

class NetworkSettingsActivity : BaseActivity<NetworkSettingsDesign>() {
    override suspend fun main() {
        val design = NetworkSettingsDesign(
            this,
            uiStore,
            ServiceStore(this),
            clashRunning,
        )

        setContentDesign(design)

        val status = Channel<Unit>(Channel.CONFLATED)
        if (clashRunning && uiStore.runMode == RunMode.ROOT) {
            val observer = object : ContentObserver(null) {
                override fun onChange(selfChange: Boolean) { status.trySend(Unit) }
            }
            contentResolver.registerContentObserver(StatusProvider.sharingUri, false, observer)
            defer { contentResolver.unregisterContentObserver(observer) }
            status.trySend(Unit)
        }

        while (isActive) {
            select<Unit> {
                status.onReceive {
                    val states = withContext(Dispatchers.IO) {
                        contentResolver.call(StatusProvider.sharingUri, StatusProvider.METHOD_SHARING, null, null)
                            ?.getString("states").orEmpty()
                    }
                    design.sharingStatus(states)
                }
                events.onReceive {
                    when (it) {
                        Event.ClashStart, Event.ClashStop, Event.ServiceRecreated ->
                            recreate()
                        else -> Unit
                    }
                }
                design.requests.onReceive {
                    when (it) {
                        NetworkSettingsDesign.Request.RefreshMode -> recreate()
                        NetworkSettingsDesign.Request.StartAccessControlList ->
                            startActivity(AccessControlActivity::class.intent)
                    }
                }
            }
        }
    }

}
