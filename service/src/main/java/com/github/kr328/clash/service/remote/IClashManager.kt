package com.github.kr328.clash.service.remote

import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.*
import com.github.kr328.kaidl.BinderInterface

@BinderInterface
interface IClashManager {
    fun queryTunnelState(): TunnelState
    fun queryTrafficTotal(): Long
    fun queryConnections(): ConnectionSnapshot
    fun queryConnection(id: String): String?
    fun closeConnection(id: String): Boolean
    fun closeAllConnections()
    fun queryProxyGroupNames(excludeNotSelectable: Boolean): List<String>
    fun queryProxyGroup(name: String, proxySort: ProxySort): ProxyGroup
    fun queryProxyGroupNow(name: String): String?
    fun queryConfiguration(): UiConfiguration
    fun queryProviders(): ProviderList

    fun queryDashboard(request: String): String
    fun clearProxyFixed(group: String): Boolean
    fun patchSelector(group: String, name: String, disconnect: Boolean = true): Boolean

    suspend fun healthCheck(group: String, observer: IUrlTestObserver? = null, proxyName: String? = null, settings: String = "{}")
    suspend fun updateProvider(type: Provider.Type, name: String)

    fun queryOverride(slot: Clash.OverrideSlot): ConfigurationOverride
    fun patchOverride(slot: Clash.OverrideSlot, configuration: ConfigurationOverride)
    fun clearOverride(slot: Clash.OverrideSlot)

    fun setLogObserver(observer: ILogObserver?)
}
