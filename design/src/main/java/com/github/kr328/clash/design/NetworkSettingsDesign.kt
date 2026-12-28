package com.github.kr328.clash.design

import android.content.Context
import android.os.Build
import android.view.View
import com.github.kr328.clash.design.databinding.DesignSettingsCommonBinding
import com.github.kr328.clash.design.preference.*
import com.github.kr328.clash.design.store.UiStore
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.design.util.applyFrom
import com.github.kr328.clash.design.util.bindAppBarElevation
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.root
import com.github.kr328.clash.service.model.AccessControlMode
import com.github.kr328.clash.service.model.RunMode
import com.github.kr328.clash.service.model.Congestion
import com.github.kr328.clash.service.store.ServiceStore
import kotlinx.coroutines.launch

class NetworkSettingsDesign(
    context: Context,
    uiStore: UiStore,
    srvStore: ServiceStore,
    running: Boolean,
) : Design<NetworkSettingsDesign.Request>(context) {
    enum class Request {
        StartAccessControlList, RefreshMode
    }

    private val binding = DesignSettingsCommonBinding
        .inflate(context.layoutInflater, context.root, false)

    override val root: View
        get() = binding.root

    private var wifi: SwitchPreference? = null
    private var usb: SwitchPreference? = null

    fun sharingStatus(states: String) {
        fun description(state: Char?) = root.context.getString(when (state) {
            '1' -> R.string.sharing_waiting
            '2' -> R.string.sharing_active
            '3' -> R.string.sharing_failed
            '4' -> R.string.sharing_offload
            '5' -> R.string.sharing_restore_failed
            else -> R.string.sharing_summary
        })
        wifi?.summary = description(states.getOrNull(0))
        usb?.summary = description(states.getOrNull(1))
    }

    init {
        binding.surface = surface

        binding.activityBarLayout.applyFrom(context)

        binding.scrollRoot.bindAppBarElevation(binding.activityBarLayout)

        val screen = preferenceScreen(context) {
            val mode = uiStore.runMode
            val editable = !running && mode != RunMode.PROXY
            selectableList(
                value = uiStore::runMode,
                values = RunMode.values(),
                valuesText = arrayOf(R.string.run_vpn, R.string.run_root, R.string.run_proxy),
                icon = R.drawable.ic_baseline_vpn_lock,
                title = R.string.run_mode,
            ) {
                enabled = !running
                listener = OnChangedListener { requests.trySend(Request.RefreshMode) }
            }

            category(if (mode == RunMode.ROOT) R.string.root_network else R.string.vpn_service_options)

            switch(
                value = srvStore::bypassPrivateNetwork,
                title = R.string.bypass_private_network,
                summary = R.string.bypass_private_network_summary,
                configure = { enabled = editable },
            )

            switch(
                value = srvStore::dnsHijacking,
                title = R.string.dns_hijacking,
                summary = R.string.dns_hijacking_summary,
                configure = { enabled = editable },
            )

            if (mode == RunMode.VPN) switch(
                value = srvStore::allowBypass,
                title = R.string.allow_bypass,
                summary = R.string.allow_bypass_summary,
                configure = { enabled = editable },
            )

            switch(
                value = srvStore::allowIpv6,
                title = R.string.allow_ipv6,
                summary = if (mode == RunMode.ROOT) R.string.root_ipv6_summary else R.string.allow_ipv6_summary,
                configure = { enabled = editable },
            )

            if (mode == RunMode.VPN && Build.VERSION.SDK_INT >= 29) {
                switch(
                    value = srvStore::systemProxy,
                    title = R.string.system_proxy,
                    summary = R.string.system_proxy_summary,
                    configure = { enabled = editable },
                )
            }

            val stack = selectableList(
                value = srvStore::tunStackMode,
                values = arrayOf(
                    "system",
                    "gvisor",
                    "mixed",
                    "mips"
                ),
                valuesText = arrayOf(
                    R.string.tun_stack_system,
                    R.string.tun_stack_gvisor,
                    R.string.tun_stack_mixed,
                    R.string.tun_stack_mips
                ),
                title = R.string.tun_stack_mode,
                configure = { enabled = editable },
            )

            val cc = selectableList(
                value = srvStore::congestion,
                values = Congestion.values(),
                valuesText = arrayOf(R.string.cc_cubic, R.string.cc_bbr3, R.string.cc_bbr, R.string.cc_reno),
                title = R.string.tun_congestion_controller,
            )
            cc.enabled = editable && srvStore.tunStackMode == "mips"
            stack.listener = OnChangedListener { cc.enabled = editable && srvStore.tunStackMode == "mips" }

            selectableList(
                value = srvStore::accessControlMode,
                values = AccessControlMode.values(),
                valuesText = arrayOf(
                    R.string.allow_all_apps,
                    R.string.allow_selected_apps,
                    R.string.deny_selected_apps
                ),
                title = R.string.access_control_mode,
                configure = { enabled = editable },
            )

            clickable(
                title = R.string.access_control_packages,
                summary = R.string.access_control_packages_summary,
            ) {
                clicked {
                    requests.trySend(Request.StartAccessControlList)
                }
            }

            if (mode == RunMode.ROOT) {
                category(R.string.root_sharing)
                wifi = switch(
                    value = srvStore::shareWifi,
                    title = R.string.share_wifi,
                    summary = R.string.sharing_summary,
                )
                usb = switch(
                    value = srvStore::shareUsb,
                    title = R.string.share_usb,
                    summary = R.string.sharing_summary,
                )
            }
        }

        binding.content.addView(screen.root)

        if (running && uiStore.runMode != RunMode.ROOT) {
            launch {
                showToast(R.string.options_unavailable, ToastDuration.Indefinite)
            }
        }
    }
}
