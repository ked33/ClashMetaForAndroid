package com.github.kr328.clash.design

import android.content.Context
import android.graphics.Typeface
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import com.github.kr328.clash.design.adapter.traffic
import com.github.kr328.clash.design.model.Connection
import com.github.kr328.clash.design.model.endpoint
import com.github.kr328.clash.design.util.layoutInflater
import com.google.android.material.tabs.TabLayout
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

internal class ConnectionDetails(private val context: Context, private val row: Connection) {
    val id = row.info.id
    val view: View = context.layoutInflater.inflate(R.layout.dialog_connection, null)
    private val tabs = view.findViewById<TabLayout>(R.id.detail_tabs)
    private val content = view.findViewById<TextView>(R.id.detail_content)
    private val scroll = view.findViewById<ScrollView>(R.id.detail_scroll)
    private var full: JSONObject? = null
    private var loading = row.closedAt == null

    init {
        listOf(R.string.connections_overview, R.string.connections_raw, R.string.connections_chain,
            R.string.connections_geo).forEach { tabs.addTab(tabs.newTab().setText(it)) }
        tabs.onSelected { render() }
        render()
    }

    fun update(raw: String?) {
        loading = false
        full = raw?.let { runCatching { JSONObject(it) }.getOrNull() }
        render()
    }

    private fun render() {
        val metadata = full?.optJSONObject("metadata")
        val data = row.info
        val note = when {
            full != null -> ""
            loading -> context.getString(R.string.loading)
            row.closedAt != null -> context.getString(R.string.connections_last)
            else -> context.getString(R.string.connections_unavailable)
        }
        val tab = tabs.selectedTabPosition
        val body = when (tab) {
            1 -> (full ?: JSONObject(data.toJson())).toString(2)
            2 -> {
                val providers = full?.optJSONArray("providerChains")
                data.chains.indices.reversed().joinToString("\n↓\n") { index ->
                    val provider = providers?.optString(index).orEmpty()
                    if (provider.isEmpty()) data.chains[index]
                    else "${data.chains[index]}   ·   ${context.getString(R.string.connections_provider)} $provider"
                }.ifEmpty { "—" }
            }
            3 -> buildString {
                fun geo(prefix: String, title: Int, ip: String) {
                    val countries = metadata?.optJSONArray("${prefix}GeoIP")
                    val asn = metadata?.optString("${prefix}IPASN").orEmpty()
                    val regions = (0 until (countries?.length() ?: 0)).joinToString(", ") { countries!!.optString(it) }
                    if (regions.isEmpty() && asn.isEmpty()) return
                    appendLine("${context.getString(title)}   $ip")
                    if (regions.isNotEmpty()) appendLine("GeoIP   $regions")
                    if (asn.isNotEmpty()) appendLine("ASN   $asn")
                    appendLine()
                }
                geo("source", R.string.connections_origin, data.sourceIP)
                geo("destination", R.string.connections_target, data.destinationIP)
            }.trim().ifEmpty { if (loading) "" else context.getString(R.string.connections_no_geo) }
            else -> buildString {
                fun field(title: Int, value: String?) {
                    if (!value.isNullOrBlank()) appendLine("${context.getString(title)}   $value")
                }
                val format = DateFormat.getDateTimeInstance()
                field(R.string.connections_target, endpoint(row.target, data.destinationPort))
                field(R.string.connections_ip, data.destinationIP)
                field(R.string.connections_sniff, metadata?.optString("sniffHost"))
                field(R.string.connections_origin, endpoint(data.sourceIP, data.sourcePort))
                field(R.string.connections_process, data.process)
                field(R.string.connections_network, "${data.type} ${data.network.uppercase()}")
                field(R.string.connections_inbound, metadata?.optString("inboundName"))
                field(R.string.rule, row.rule)
                field(R.string.connections_chain, row.chain)
                field(R.string.connections_traffic, row.traffic())
                field(R.string.connections_start, format.format(Date(data.start)))
                row.closedAt?.let { field(R.string.connections_end, format.format(Date(it))) }
                append("ID   $id")
            }
        }
        content.typeface = if (tab == 1) Typeface.MONOSPACE else Typeface.DEFAULT
        content.text = if (note.isEmpty()) body else "$note\n\n$body"
        scroll.scrollTo(0, 0)
    }
}
