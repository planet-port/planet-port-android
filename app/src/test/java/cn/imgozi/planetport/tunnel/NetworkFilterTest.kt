package cn.imgozi.planetport.tunnel

import cn.imgozi.planetport.store.DisabledRoute
import cn.imgozi.planetport.store.DnsMode
import cn.imgozi.planetport.store.NetworkEntry
import cn.imgozi.planetport.store.decodeNetworksForTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 四级过滤：managed → global → default → 逐条停用（契约与 iOS 参照实现一致） */
class NetworkFilterTest {

    private fun entry(mutate: (NetworkEntry) -> NetworkEntry = { it }) =
        mutate(
            NetworkEntry(
                "8056c2e21c000001", "n", true,
                allowDefault = false, dnsMode = DnsMode.none, customDns = emptyList(),
            ),
        )

    @Test
    fun allowManagedOffClearsEverything() {
        val r = NetworkFilter.effective(
            entry { it.copy(allowManaged = false) },
            listOf("10.0.0.5/24"), listOf("10.0.0.0/24", "8.8.8.0/24 via 10.0.0.1"),
        )
        assertTrue(r.addresses.isEmpty() && r.routes.isEmpty())
    }

    @Test
    fun allowGlobalOffFiltersGlobalSpaceOnly() {
        val r = NetworkFilter.effective(
            entry(),
            listOf("10.0.0.5/24", "8.8.8.8/32"),
            listOf("10.0.0.0/24", "8.8.8.0/24 via 10.0.0.1"),
        )
        assertEquals(listOf("10.0.0.5/24"), r.addresses)
        assertEquals(listOf("10.0.0.0/24"), r.routes)
    }

    @Test
    fun allowGlobalOnKeepsGlobal() {
        val r = NetworkFilter.effective(
            entry { it.copy(allowGlobal = true) },
            listOf("8.8.8.8/32"), listOf("8.8.8.0/24 via 10.0.0.1"),
        )
        assertEquals(listOf("8.8.8.8/32"), r.addresses)
        assertEquals(listOf("8.8.8.0/24 via 10.0.0.1"), r.routes)
    }

    @Test
    fun nonGlobalV4Classes() {
        for (cidr in listOf("100.64.0.1/10", "127.0.0.1/8", "169.254.1.1/16", "224.0.0.1/4")) {
            assertFalse(cidr, NetworkFilter.isGlobal(cidr))
        }
        for (cidr in listOf("1.1.1.1/32", "172.32.0.1/12", "192.169.0.1/16")) {
            assertTrue(cidr, NetworkFilter.isGlobal(cidr))
        }
    }

    @Test
    fun nonGlobalV6Classes() {
        for (cidr in listOf("fd00::1/8", "fe80::1/10", "::1/128", "ff02::1/8")) {
            assertFalse(cidr, NetworkFilter.isGlobal(cidr))
        }
        assertTrue(NetworkFilter.isGlobal("2001:db8::1/64"))
    }

    @Test
    fun allowDefaultOffFiltersOnlyDefault() {
        val r = NetworkFilter.effective(
            entry(), listOf("10.0.0.5/24"),
            listOf("0.0.0.0/0", "::/0 via fd00::1", "10.0.0.0/24", "172.16.1.0/24 via 10.0.0.1"),
        )
        assertEquals(listOf("10.0.0.0/24", "172.16.1.0/24 via 10.0.0.1"), r.routes)
        assertEquals(listOf("10.0.0.5/24"), r.addresses)
    }

    @Test
    fun disabledRouteMatchesViaAndNormalization() {
        val e = entry {
            it.copy(
                routesDisabled = listOf(
                    DisabledRoute("172.16.1.0/24", "10.0.0.1"),
                    DisabledRoute("10.9.0.0/16", null),
                ),
            )
        }
        val r = NetworkFilter.effective(
            e, emptyList(),
            listOf("172.16.1.0/24 via 10.0.0.1", "172.16.1.0/24", "10.9.3.4/16", "10.0.0.0/24"),
        )
        assertEquals(listOf("172.16.1.0/24", "10.0.0.0/24"), r.routes)
    }

    @Test
    fun controllerChangedRouteKeyReenables() {
        val e = entry { it.copy(routesDisabled = listOf(DisabledRoute("10.0.0.0/24", "10.0.0.99"))) }
        val r = NetworkFilter.effective(e, emptyList(), listOf("10.0.0.0/24 via 10.0.0.1"))
        assertEquals(listOf("10.0.0.0/24 via 10.0.0.1"), r.routes)
    }

    @Test
    fun isOwnSubnet() {
        val addrs = listOf("10.0.0.5/24", "fd00::abcd:1/64")
        assertTrue(NetworkFilter.isOwnSubnet("10.0.0.0/24", addrs))
        assertTrue(NetworkFilter.isOwnSubnet("10.0.0.7/24 via 10.0.0.1", addrs))
        assertTrue(NetworkFilter.isOwnSubnet("fd00:0:0:0::/64", addrs))
        assertFalse(NetworkFilter.isOwnSubnet("10.0.1.0/24", addrs))
        assertFalse(NetworkFilter.isOwnSubnet("172.16.0.0/24", addrs))
    }

    @Test
    fun isDefaultVariants() {
        assertTrue(NetworkFilter.isDefault("0.0.0.0/0"))
        assertTrue(NetworkFilter.isDefault("::/0 via fd00::1"))
        assertFalse(NetworkFilter.isDefault("0.0.0.0/1"))
    }

    @Test
    fun legacyRouteViaJsonMigratesToAllowDefault() {
        val json = """
            [{"networkId":"8056c2e21c000001","networkName":"n","lastActivated":true,
              "routeViaZeroTier":true,"dnsMode":"none","customDns":[]}]
        """.trimIndent()
        val list = decodeNetworksForTest(json)
        assertTrue(list.single().allowDefault)
        assertTrue(list.single().allowManaged)
        assertFalse(list.single().allowGlobal)
    }
}
