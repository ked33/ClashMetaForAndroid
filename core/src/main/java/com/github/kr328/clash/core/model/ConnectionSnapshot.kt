package com.github.kr328.clash.core.model

import android.os.Parcel
import android.os.Parcelable
import com.github.kr328.clash.common.util.createListFromParcelSlice
import com.github.kr328.clash.common.util.writeToParcelSlice
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class ConnectionInfo(
    val id: String,
    val start: Long,
    val upload: Long,
    val download: Long,
    val network: String = "",
    val type: String = "",
    val sourceIP: String = "",
    val sourcePort: Int = 0,
    val host: String = "",
    val destinationIP: String = "",
    val destinationPort: Int = 0,
    val process: String = "",
    val rule: String = "",
    val rulePayload: String = "",
    val chains: List<String> = emptyList(),
) {
    fun toJson(): String = Json.encodeToString(serializer(), this)
}

@Serializable
data class ConnectionList(
    val uploadTotal: Long,
    val downloadTotal: Long,
    val connections: List<ConnectionInfo>,
)

// Keep the common case in one transaction. Large lists use slices of the same snapshot,
// so changes while reading cannot skip rows or make live connections appear closed.
class ConnectionSnapshot(val json: String) : Parcelable {
    fun decode(): ConnectionList = Json.decodeFromString(ConnectionList.serializer(), json)

    override fun describeContents() = 0

    override fun writeToParcel(dest: Parcel, flags: Int) {
        if (json.length <= CHUNK) {
            dest.writeString(json)
        } else {
            dest.writeString(null)
            json.chunked(CHUNK) { ConnectionSnapshot(it.toString()) }.writeToParcelSlice(dest, flags)
        }
    }

    companion object CREATOR : Parcelable.Creator<ConnectionSnapshot> {
        private const val CHUNK = 64 * 1024

        override fun createFromParcel(source: Parcel): ConnectionSnapshot {
            source.readString()?.let { return ConnectionSnapshot(it) }
            val slices = createListFromParcelSlice(source, 0, 1)
            return ConnectionSnapshot(slices.joinToString("") { it.json })
        }

        override fun newArray(size: Int): Array<ConnectionSnapshot?> = arrayOfNulls(size)
    }
}
