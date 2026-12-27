package com.github.kr328.clash

import androidx.activity.OnBackPressedCallback
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.DashboardResult
import com.github.kr328.clash.core.model.Provider
import com.github.kr328.clash.core.model.ProxyDelay
import com.github.kr328.clash.design.ProxyDesign
import com.github.kr328.clash.design.ProxyDesign.Request
import com.github.kr328.clash.remote.StatusClient
import com.github.kr328.clash.service.remote.IUrlTestObserver
import com.github.kr328.clash.util.ProxyDelayUpdates
import com.github.kr328.clash.util.withClash
import com.github.kr328.clash.util.withProfile
import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select

class ProxyActivity : BaseActivity<ProxyDesign>() {
    private suspend fun activeProfile() = withContext(Dispatchers.IO) {
        if (StatusClient(this@ProxyActivity).serviceStatus().profileLoaded) {
            withProfile { queryActive()?.uuid }
        } else null
    }

    override suspend fun main() {
        val profile = activeProfile() ?: return finish()
        val slot = Clash.OverrideSlot.Session
        val (mode, effective) = withClash { queryOverride(slot).mode to queryTunnelState().mode }
        val page = ProxyDesign(this, profile.toString(), uiStore, mode, effective) { query ->
            withClash { DashboardResult.decode(queryDashboard(query.encode())) }
        }
        setContentDesign(page)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!page.back()) finish()
            }
        })

        var initialStart = true
        var reloading = false
        val operations = mutableSetOf<Job>()
        fun startOperation(block: suspend () -> Unit) {
            val job = launch { block() }
            operations.add(job)
            job.invokeOnCompletion { operations.remove(job) }
        }

        while (isActive && !isFinishing) {
            try {
                select<Unit> {
                    events.onReceive { event ->
                        when (event) {
                            Event.ActivityStop -> page.stopped()
                            Event.ProfileLoading -> {
                                initialStart = false
                                reloading = true
                                page.loading()
                                operations.toList().forEach { it.cancel() }
                            }
                            Event.ActivityStart, Event.ProfileLoaded -> {
                                if (activityStarted) {
                                    if (!initialStart || event == Event.ProfileLoaded) {
                                        if (activeProfile() != profile) {
                                            finish()
                                            return@onReceive
                                        }
                                        val state = withClash { queryOverride(slot).mode to queryTunnelState().mode }
                                        page.modeChanged(state.first, state.second)
                                    }
                                    initialStart = false
                                    reloading = false
                                    page.started()
                                }
                            }
                            Event.ClashStop, Event.ServiceRecreated -> finish()
                            else -> Unit
                        }
                    }
                    page.requests.onReceive { request ->
                        if (reloading) return@onReceive
                        // Serialize selection writes, including returning to automatic before a test.
                        when (request) {
                            is Request.Mode -> {
                                withClash {
                                    val config = queryOverride(slot)
                                    config.mode = request.mode
                                    patchOverride(slot, config)
                                }
                            }
                            is Request.Select -> {
                                if (!withClash { patchSelector(request.group, request.name, request.disconnect) }) page.failed()
                                page.changed(request.group)
                            }
                            is Request.Clear -> {
                                if (!withClash { clearProxyFixed(request.name) }) page.failed()
                                page.changed(request.name)
                            }
                            is Request.TestNodes -> {
                                if (request.clear) {
                                    try {
                                        check(withClash { clearProxyFixed(requireNotNull(request.name)) })
                                        page.changed(requireNotNull(request.name))
                                    } catch (e: Exception) {
                                        page.finishTest(request, false)
                                        throw e
                                    }
                                }
                                startOperation { test(page, request) }
                            }
                            is Request.Update -> startOperation { update(page, request.names) }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                page.failed()
            }
        }
    }

    private suspend fun update(page: ProxyDesign, names: List<String>) {
        var failed = false
        try {
            for (name in names) {
                try {
                    withClash { updateProvider(Provider.Type.Proxy, name) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    failed = true
                }
            }
            if (failed) page.failed()
        } finally {
            page.updated(names)
        }
    }

    private suspend fun test(page: ProxyDesign, request: Request.TestNodes) = coroutineScope {
        val progress = ProxyDelayUpdates()
        val updater = launch {
            for (signal in progress.available) page.results(request, progress.drain())
        }
        var success = false
        try {
            val observer = object : IUrlTestObserver {
                override fun onResults(results: List<ProxyDelay>) =
                    this@coroutineScope.isActive && progress.offer(results)
            }
            withClash { healthCheck(request.name.orEmpty(), observer, request.node, request.settings.encode()) }
            progress.close()
            updater.join()
            success = true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            page.failed()
        } finally {
            progress.cancel()
            updater.cancel()
            page.finishTest(request, success)
        }
    }
}
