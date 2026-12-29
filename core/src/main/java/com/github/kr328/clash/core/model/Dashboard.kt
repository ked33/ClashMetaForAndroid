package com.github.kr328.clash.core.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

// Carry bounded JSON through Binder without decoding and re-encoding it in the service.
@Serializable
data class DashboardQuery(
    val kind: String,
    val name: String = "",
    val names: List<String> = emptyList(),
    val provider: Boolean = false,
    val search: String = "",
    val local: String = "",
    val sort: String = "",
    val hide: Boolean = false,
    val sections: Boolean = false,
    val offset: Int = 0,
    val focus: String = "",
    val version: Long = 0,
) {
    fun encode(): String = Json.encodeToString(serializer(), this)
}

@Serializable
data class DashboardResult(
    val groups: List<String> = emptyList(),
    val providers: List<String> = emptyList(),
    val rows: List<GroupSummary> = emptyList(),
    val nodes: List<DashboardNode> = emptyList(),
    val speeds: Map<String, Long> = emptyMap(),
    val icon: String = "",
    val total: Int = 0,
    val offset: Int = 0,
    val position: Int = -1,
    val error: String = "",
) {
    companion object {
        fun decode(raw: String): DashboardResult = Json.decodeFromString(serializer(), raw)
    }
}

@Serializable
data class GroupSummary(
    val name: String,
    val type: String,
    val now: String = "",
    val fixed: Boolean = false,
    val icon: Boolean = false,
    val hidden: Boolean = false,
    val hasGroups: Boolean = false,
    val delay: Int = 0,
    val count: Int = 0,
    val available: Int = 0,
    val preview: List<Int> = emptyList(),
    val dots: List<String> = emptyList(),
    val levels: List<Int> = emptyList(),
    val updated: Long = 0,
    val used: Long = 0,
    val quota: Long = 0,
    val expiry: Long = 0,
) {
    val selectable get() = type == "Selector" || automatic
    val automatic get() = type == "Fallback" || type == "URLTest"
}

@Serializable
data class DashboardNode(
    val name: String,
    val type: String,
    val now: String = "",
    val provider: String = "",
    val delay: Int = 0,
    val section: Boolean = false,
    val group: Boolean = false,
)

@Serializable
data class TestSettings(
    val provider: Boolean,
    val all: Boolean,
    val url: String,
    val timeout: Int,
    val concurrency: Int,
) {
    fun encode(): String = Json.encodeToString(serializer(), this)
}
