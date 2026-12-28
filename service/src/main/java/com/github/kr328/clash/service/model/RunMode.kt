package com.github.kr328.clash.service.model

enum class RunMode {
    VPN, ROOT;

    companion object {
        fun resolve(name: String?): RunMode = entries.find { it.name == name } ?: VPN
    }
}

enum class Congestion(val id: String) {
    CUBIC("cubic"), BBR3("bbr3"), BBR("bbr"), RENO("reno");

    companion object {
        fun resolve(id: String) = entries.find { it.id == id } ?: CUBIC
    }
}
