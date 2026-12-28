package com.github.kr328.clash.service.model

enum class RunMode {
    VPN, ROOT, PROXY;

    companion object {
        fun resolve(name: String?, legacyVpn: Boolean): RunMode =
            entries.find { it.name == name } ?: if (legacyVpn) VPN else PROXY
    }
}

enum class Congestion(val id: String) {
    CUBIC("cubic"), BBR3("bbr3"), BBR("bbr"), RENO("reno");

    companion object {
        fun resolve(id: String) = entries.find { it.id == id } ?: CUBIC
    }
}
