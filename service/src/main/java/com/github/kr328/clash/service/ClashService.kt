package com.github.kr328.clash.service

import android.content.Intent
import android.os.Binder
import android.os.IBinder
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.service.clash.clashRuntime
import com.github.kr328.clash.service.clash.module.*
import com.github.kr328.clash.service.store.ServiceStore
import com.github.kr328.clash.service.util.cancelAndJoinBlocking
import com.github.kr328.clash.service.util.sendClashStarted
import com.github.kr328.clash.service.util.sendClashStopped
import com.github.kr328.clash.service.root.RootSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext

class ClashService : BaseService() {
    private val self: ClashService
        get() = this

    private var reason: String? = null
    private var ownsRuntime = false
    private var started = false
    private var rootMode = false

    companion object {
        const val ROOT = "com.github.kr328.clash.action.START_ROOT"
    }

    private val runtime = clashRuntime {
        val store = ServiceStore(self)

        val close = install(CloseModule(self))
        val root = if (rootMode) RootSession(self, store) else null
        val failure = Channel<String>(Channel.CONFLATED)
        val worker = root?.let {
            CoroutineScope(currentCoroutineContext()).launch {
                try {
                    it.run()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("Root session stopped", e)
                    failure.trySend(e.message ?: getString(R.string.root_failed))
                }
            }
        }
        val config = install(ConfigurationModule(self) { root?.awaitReady() })
        val network = install(NetworkObserveModule(self))

        if (store.dynamicNotification)
            install(DynamicNotificationModule(self, rootMode))
        else
            install(StaticNotificationModule(self, rootMode))

        install(AppListCacheModule(self))
        install(TimeZoneModule(self))
        install(SuspendModule(self))

        try {
            while (isActive) {
                val quit = select<Boolean> {
                    failure.onReceive {
                        reason = it
                        true
                    }
                    close.onEvent {
                        config.debugAudit("pre_shutdown")

                        true
                    }
                    config.onEvent {
                        reason = it.message

                        true
                    }
                    network.onEvent {
                        false
                    }
                }

                if (quit) break
            }
        } catch (e: Exception) {
            Log.e("Create clash runtime: ${e.message}", e)

            reason = e.message
        } finally {
            withContext(NonCancellable) {
                worker?.cancelAndJoin()
                stopSelf()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()

        if (StatusProvider.serviceRunning)
            return stopSelf()

        StatusProvider.serviceRunning = true
        ownsRuntime = true

        StaticNotificationModule.createNotificationChannel(this)
        StaticNotificationModule.notifyLoadingNotification(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!ownsRuntime) return START_NOT_STICKY
        if (!started) {
            started = true
            rootMode = intent?.action == ROOT
            StaticNotificationModule.notifyLoadingNotification(this, rootMode)
            runtime.launch()
            if (!rootMode) sendClashStarted()
        }
        return if (rootMode) START_REDELIVER_INTENT else START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder {
        return Binder()
    }

    override fun onDestroy() {
        if (!ownsRuntime) return super.onDestroy()
        cancelAndJoinBlocking()
        StatusProvider.serviceRunning = false

        sendClashStopped(reason)

        Log.i("ClashService destroyed: ${reason ?: "successfully"}")

        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)

        runtime.requestGc()
    }
}
