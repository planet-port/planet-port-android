package cn.imgozi.planetport.tunnel

import cn.imgozi.planetport.store.DisabledRoute
import cn.imgozi.planetport.store.NetworkEntry
import java.net.Inet6Address

/** 每网络托管配置过滤引擎（纯函数）。四级优先级：
 *  allowManaged → allowGlobal → allowDefault → routesDisabled，
 *  语义对齐官方 ZeroTier per-network 设置；TunnelManager 聚合与
 *  FrameConverter 喂入、UI 不可停用判定共用此处，禁止散落过滤条件。 */
object NetworkFilter {

    data class Effective(val addresses: List<String>, val routes: List<String>)

    fun effective(entry: NetworkEntry, addresses: List<String>, routes: List<String>): Effective {
        if (!entry.allowManaged) return Effective(emptyList(), emptyList())
        val addrs = if (entry.allowGlobal) addresses else addresses.filter { !isGlobal(it) }
        val rts = routes.filter { route ->
            if (!entry.allowGlobal && isGlobal(route)) return@filter false
            if (!entry.allowDefault && isDefault(route)) return@filter false
            if (isDisabled(route, entry.routesDisabled)) return@filter false
            true
        }
        return Effective(addrs, rts)
    }

    /** "10.0.0.0/24 via 10.0.0.1" → ("10.0.0.0/24", "10.0.0.1")；target 规范化 */
    fun split(route: String): Pair<String, String?> {
        val parts = route.split(' ').filter { it.isNotBlank() }
        if (parts.isEmpty()) return route to null
        val via = if (parts.size >= 3 && parts[1].equals("via", ignoreCase = true)) parts[2] else null
        return normalizeTarget(parts[0]) to via
    }

    fun disabledKey(route: String) = split(route).let { DisabledRoute(it.first, it.second) }

    fun isDisabled(route: String, list: List<DisabledRoute>) = disabledKey(route) in list

    fun isDefault(route: String): Boolean {
        val t = split(route).first
        return t == "0.0.0.0/0" || t == "::/0"
    }

    /** route target 命中任一分配地址网段（网络自身网段，不可逐条停用） */
    fun isOwnSubnet(route: String, addresses: List<String>): Boolean {
        val target = split(route).first
        return addresses.any { networkCIDR4(it) == target || networkCIDR6(it) == target }
    }

    // 公网判定：口径与 ZT 核心 InetAddress 一致
    fun isGlobalV4(ip: Int): Boolean {
        val p = (ip ushr 24) and 0xff; val q = (ip ushr 16) and 0xff
        if (p == 0 || p == 10 || p == 127 || p >= 224) return false
        if (p == 172 && q in 16..31) return false
        if (p == 192 && q == 168) return false
        if (p == 169 && q == 254) return false
        if (p == 100 && q in 64..127) return false
        return true
    }

    fun isGlobalV6(bytes: ByteArray): Boolean {
        if (bytes.size != 16) return false
        if (bytes[0].toInt() and 0xfe == 0xfc) return false          // fc00::/7
        if (bytes[0] == 0xfe.toByte() && bytes[1].toInt() and 0xc0 == 0x80) return false  // fe80::/10
        if (bytes[0] == 0xff.toByte()) return false                  // ff00::/8
        if (bytes.copyOfRange(0, 15).all { it == 0.toByte() }) return false  // ::/::1
        return true
    }

    /** CIDR 串是否属公网空间；解析失败按非公网处理（保守：不接管） */
    fun isGlobal(cidr: String): Boolean {
        val ip = ipOnly(cidr)
        return if (ip.contains('.')) {
            val parts = ip.split('.').mapNotNull { it.toIntOrNull() }
            if (parts.size != 4 || parts.any { it !in 0..255 }) return false
            isGlobalV4((parts[0] shl 24) or (parts[1] shl 16) or (parts[2] shl 8) or parts[3])
        } else {
            val addr = try { java.net.InetAddress.getByName(ip) } catch (_: Exception) { return false }
            (addr as? Inet6Address)?.let { isGlobalV6(it.address) } ?: false
        }
    }

    fun normalizeTarget(cidr: String) =
        if (ipOnly(cidr).contains('.')) networkCIDR4(cidr) else networkCIDR6(cidr)

    fun networkCIDR4(cidr: String): String {
        val parts = ipOnly(cidr).split('.').mapNotNull { it.toIntOrNull() }
        if (parts.size != 4 || parts.any { it !in 0..255 }) return cidr
        val prefix = minOf(prefixLen(cidr, 32), 32)
        val mask = if (prefix == 0) 0 else (-1 shl (32 - prefix))
        val network = ((parts[0] shl 24) or (parts[1] shl 16) or (parts[2] shl 8) or parts[3]) and mask
        return "${(network ushr 24) and 0xff}.${(network ushr 16) and 0xff}.${(network ushr 8) and 0xff}.${network and 0xff}/$prefix"
    }

    fun networkCIDR6(cidr: String): String {
        val prefix = minOf(prefixLen(cidr, 128), 128)
        val addr = try { java.net.InetAddress.getByName(ipOnly(cidr)) } catch (_: Exception) { return cidr }
        val bytes = (addr as? Inet6Address)?.address ?: return cidr
        for (bit in prefix until 128) {
            bytes[bit / 8] = (bytes[bit / 8].toInt() and (0xff - (1 shl (7 - bit % 8)))).toByte()
        }
        // hostAddress 是全展开形（fd00::1 → fd00:0:0:0:0:0:0:1），作匹配键会导致
        // "::/0"、"fd00::/64" 等零段写法对不上自身，须压回 RFC 5952 规范形
        return "${compressV6(bytes)}/$prefix"
    }

    /** IPv6 字节 → 规范压缩文本（最长零段 ≥2 组才用 "::"，RFC 5952） */
    private fun compressV6(bytes: ByteArray): String {
        val groups = IntArray(8) { i ->
            ((bytes[2 * i].toInt() and 0xff) shl 8) or (bytes[2 * i + 1].toInt() and 0xff)
        }
        var bestStart = -1
        var bestLen = 0
        var curStart = -1
        var curLen = 0
        for (i in 0..7) {
            if (groups[i] == 0) {
                if (curStart < 0) { curStart = i; curLen = 1 } else curLen++
                if (curLen > bestLen) { bestStart = curStart; bestLen = curLen }
            } else {
                curStart = -1
                curLen = 0
            }
        }
        if (bestLen < 2) bestStart = -1
        val sb = StringBuilder()
        var i = 0
        while (i < 8) {
            if (i == bestStart) {
                sb.append("::")
                i += bestLen
                continue
            }
            if (sb.isNotEmpty() && !sb.endsWith("::")) sb.append(':')
            sb.append(groups[i].toString(16))
            i++
        }
        return sb.toString()
    }

    fun ipOnly(cidr: String) = cidr.substringBefore('/')

    fun prefixLen(cidr: String, dflt: Int) =
        cidr.substringAfter('/', "").toIntOrNull()?.coerceAtLeast(0) ?: dflt
}
