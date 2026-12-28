package com.github.kr328.clash.service.root

import com.github.kr328.clash.service.model.AccessControlMode
import com.github.kr328.clash.service.model.Congestion
import com.github.kr328.clash.service.model.RunMode
import org.junit.Assert.assertEquals
import org.junit.Test

class RootPolicyTest {
    @Test fun tunDnsTargetsFollowSessionFlags() {
        assertEquals("172.19.0.2", rootDnsAddresses(ipv6 = false, hijack = false))
        assertEquals("172.19.0.2,fdfe:dcba:9876::2", rootDnsAddresses(ipv6 = true, hijack = false))
        assertEquals("0.0.0.0", rootDnsAddresses(ipv6 = false, hijack = true))
        assertEquals("0.0.0.0,::", rootDnsAddresses(ipv6 = true, hijack = true))
    }

    @Test fun upgradeAndUnknownPreferences() {
        assertEquals(RunMode.VPN, RunMode.resolve(null, true))
        assertEquals(RunMode.PROXY, RunMode.resolve("", false))
        assertEquals(RunMode.ROOT, RunMode.resolve("ROOT", true))
        assertEquals(Congestion.CUBIC, Congestion.resolve("invalid"))
        Congestion.entries.forEach { assertEquals(it, Congestion.resolve(it.id)) }
    }

    @Test fun coalescesAndExcludesOwnUid() {
        val selected = setOf(112000, 112002, 112001, 112003, 12000)
        assertEquals(listOf(112000..112001, 112003..112003),
            uidRanges(112002, AccessControlMode.AcceptSelected, selected))
        assertEquals(listOf(100000..111999, 112004..199999),
            uidRanges(112002, AccessControlMode.DenySelected, selected))
        assertEquals(listOf(100000..112001, 112003..199999),
            uidRanges(112002, AccessControlMode.AcceptAll, selected))
        assertEquals(emptyList<IntRange>(), uidRanges(112002, AccessControlMode.AcceptSelected, emptySet()))
    }
}
