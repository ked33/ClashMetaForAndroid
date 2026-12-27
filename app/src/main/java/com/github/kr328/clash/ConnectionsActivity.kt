package com.github.kr328.clash

import android.os.SystemClock
import com.github.kr328.clash.design.ConnectionsDesign
import com.github.kr328.clash.design.ConnectionsDesign.Request
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.remote.StatusClient
import com.github.kr328.clash.util.withClash
import kotlinx.coroutines.*

class ConnectionsActivity : BaseActivity<ConnectionsDesign>() {
    override suspend fun main() {
        val page = ConnectionsDesign(this)
        setContentDesign(page)
        var session: Job? = null
        try {
            for (event in events) {
                when (event) {
                    Event.ActivityStart -> {
                        if (session == null && activityStarted) {
                            session = launch { visibleSession(page) }
                        }
                    }
                    Event.ActivityStop -> {
                        session?.cancel()
                        session = null
                        page.stop()
                    }
                    Event.ClashStart, Event.ClashStop, Event.ServiceRecreated,
                    Event.ProfileChanged, Event.ProfileLoading, Event.ProfileLoaded -> {
                        finish()
                        return
                    }
                    else -> Unit
                }
            }
        } finally {
            session?.cancel()
            page.stop()
        }
    }

    private suspend fun visibleSession(page: ConnectionsDesign) = coroutineScope {
        val status = withContext(Dispatchers.IO) {
            StatusClient(this@ConnectionsActivity).serviceStatus()
        }
        if (!status.running || !status.profileLoaded) {
            finish()
            return@coroutineScope
        }

        var failed = false
        suspend fun refresh() {
            try {
                val snapshot = withClash { queryConnections().decode() }
                page.update(snapshot, SystemClock.elapsedRealtime(), System.currentTimeMillis())
                failed = false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (!failed) page.showToast(R.string.connections_failed, ToastDuration.Long)
                failed = true
            }
        }

        fun startPolling() = launch {
            while (isActive && activityStarted) {
                val start = SystemClock.elapsedRealtime()
                refresh()
                delay((1000L - (SystemClock.elapsedRealtime() - start)).coerceAtLeast(1L))
            }
        }

        page.setPaused(false)
        var polling: Job? = startPolling()
        var details: Job? = null
        for (request in page.requests) {
            when (request) {
                Request.TogglePause -> {
                    val paused = polling != null
                    polling?.cancelAndJoin()
                    page.setPaused(paused)
                    polling = if (paused) null else startPolling()
                }
                is Request.Details -> {
                    details?.cancel()
                    details = launch {
                        val raw = try {
                            withClash { queryConnection(request.id) }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                        page.showDetails(request.id, raw)
                    }
                }
                is Request.Disconnect -> {
                    polling?.cancelAndJoin()
                    val success = try {
                        withClash {
                            val ids = request.ids
                            if (ids == null) {
                                closeAllConnections()
                                true
                            } else {
                                var ok = true
                                for (id in ids) {
                                    currentCoroutineContext().ensureActive()
                                    if (!closeConnection(id)) ok = false
                                }
                                ok
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        false
                    }
                    if (!success) page.showToast(R.string.connections_action_failed, ToastDuration.Long)
                    if (polling != null) polling = startPolling() else refresh()
                }
            }
        }
    }
}
