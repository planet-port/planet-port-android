package cn.imgozi.planetport.tunnel

import android.net.VpnService
import cn.imgozi.planetport.R
import cn.imgozi.planetport.store.AppConfigStore
import cn.imgozi.planetport.store.DisabledRoute
import cn.imgozi.planetport.store.DnsMode
import cn.imgozi.planetport.store.NetworkEntry
import com.zerotier.sdk.VirtualNetworkConfigOperation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * netconf 聚合与 TUN 建立器（对齐 iOS PacketTunnelProvider 的聚合应用路径）。
 *
 * 配置回调只登记快照；合并、冲突检测、Builder 组装与 establish 统一在
 * configMutex 内串行（iOS 靠 configQueue + setTunnelNetworkSettings 异步
 * 单飞；Android establish 同步返回，mutex 串行即等价，无需 dirty 机制）。
 * 去抖 300ms：连续配置回调合并为一次应用。
 */
internal class TunnelManager(
    private val scope: CoroutineScope,
    private val runtime: NodeRuntime,
    private val converter: FrameConverter,
    private val dataplane: Dataplane,
    private val store: AppConfigStore,
    // Builder 是 VpnService 的非静态内部类，构造必须挂在外层实例上（UdpCom 同模式）
    private val vpnService: VpnService,
) {
    /** 用户侧配置比较键：四设置+DNS 三模式为每网络值，IPv6 禁用位为全局偏好
     *  （进每网络键以让任一网络的重配循环都能感知全局位变化） */
    private data class AppliedNetConf(
        val allowManaged: Boolean,
        val allowGlobal: Boolean,
        val allowDefault: Boolean,
        val dnsMode: DnsMode,
        val customDns: List<String>,
        val routesDisabled: List<DisabledRoute>,
        val disableIpv6: Boolean,
    )

    private val configMutex = Mutex()
    private var snapshots = HashMap<Long, NetConf>()
    private var settingsJob: Job? = null
    private var joinedNetworks = HashSet<Long>()
    private var orbitedMoons = HashSet<Long>()
    /** 已应用的用户侧配置（nwid → [AppliedNetConf]），任一字段变更即热重配 */
    private var appliedEntries = HashMap<Long, AppliedNetConf>()
    /** 最近一次成功 establish 的配置签名——CONFIG_UPDATE 每 60s 重推一次完整
     *  netconf，无变化时跳过重建（Android establish 无系统级幂等，重复 swap
     *  会关旧 fd 开新 fd，打断在途连接并使 TUN 接口序号持续增长） */
    private var appliedSignature: String? = null
    private var configChangesJob: Job? = null
    private var keepaliveJob: Job? = null
    private var peersJob: Job? = null

    fun start() {
        // 配置变更订阅：P1 configChanges 有损合并（16 溢出即丢），
        // 订阅方必须 level-triggered 全量重读——applyConfig 每次读文件现算
        configChangesJob = scope.launch {
            store.configChanges.collect { applyConfig() }
        }
        // 闲置保活：45s 周期广播（防 peer 路径/NAT 冷却死亡，对齐 iOS keepaliveTimer）
        keepaliveJob = scope.launch {
            while (isActive) {
                delay(45_000)
                converter.sendKeepalive()
            }
        }
        // Peer 快照轮询：5s 周期，仅隧道 Running 态推流（对齐 iOS pollRuntime 的
        // 5s 拉取节奏；Peers 页只订阅此流展示当前值——「下拉刷新」语义即等下一
        // 个推流周期，不做 NodeRuntime.peersNow JNI 直查）
        peersJob = scope.launch {
            while (isActive) {
                delay(5_000)
                if (TunnelStateBus.tunnelState.value is TunnelState.Running) {
                    TunnelStateBus.setPeers(runtime.peersNow())
                }
            }
        }
    }

    fun stop() {
        configChangesJob?.cancel(); configChangesJob = null
        keepaliveJob?.cancel(); keepaliveJob = null
        peersJob?.cancel(); peersJob = null
        settingsJob?.cancel(); settingsJob = null
        snapshots = HashMap()
        appliedSignature = null
        // 总线镜像同步清空（网络配置快照/冲突表与 Peer 列表都只在隧道存活期有意义）
        TunnelStateBus.clearNetworkConfigs()
        TunnelStateBus.clearNetworkConflicts()
        TunnelStateBus.clearPeers()
        // 未 join 的 JNI 任务清单（P5 停机收口统一处理）：keepaliveJob（JNI send）、
        // peersJob（JNI peers 查询）、configChangesJob（applyConfig 内 join/orbit JNI）、
        // settingsJob（去抖 applyAggregated 内 multicastSubscribe JNI）——cancel 只置
        // 标志不中断 JNI，与 frame/config 消费协程（服务侧 joinConsumerJobs 已收口）
        // 不同；若恰在 JNI 内关 Node 理论上 native UAF，窗口微秒级
    }

    /**
     * 配置回调（消费协程调用）。状态所有回调都上报；快照只在
     * 「UP(1)/CONFIG_UPDATE(2) 且带地址」时登记——
     * 核心语义：端口首次初始化后的第一份完整 netconf 以 UP 回调，仅认
     * CONFIG_UPDATE 会漏掉首次加入的网络（磁盘有缓存后控制器重推才变 2，
     * 表现为“新网络永远不生效，重开一次就好”）；DOWN(3)/DESTROY(4) 的
     * 回调可能仍带旧地址，误存会把已离开网络的残留配置塞回快照。
     * UP/CONFIG_UPDATE 但不带地址 = 控制器剔除（吊销授权/移出网络）：
     * 清既有快照并重聚合，让路由随下次 establish 自然剔除。
     */
    suspend fun onNetworkConfig(nwid: Long, op: VirtualNetworkConfigOperation, conf: NetConf) {
        TunnelStateBus.setNetworkStatus("%016x".format(nwid), conf.status)
        TunnelStateBus.log(
            "cfg %016x op=%s status=%d addrs=%d".format(nwid, op.name, conf.status, conf.assignedAddrs.size)
        )
        if (op != VirtualNetworkConfigOperation.VIRTUAL_NETWORK_CONFIG_OPERATION_UP &&
            op != VirtualNetworkConfigOperation.VIRTUAL_NETWORK_CONFIG_OPERATION_CONFIG_UPDATE
        ) return
        if (conf.assignedAddrs.isEmpty()) {
            // 无地址的完整配置 = 被控制器剔除（吊销授权/移出网络）：清快照让
            // 聚合自然剔除，否则旧快照保留会路由滞留 TUN 黑洞（对齐 iOS
            // “应用无地址新配置即剔除”）。首启 REQUESTING 中间态删不到快照，
            // no-op 无害；DOWN/DESTROY 已在上面过滤
            configMutex.withLock {
                if (snapshots.remove(nwid) != null) {
                    syncNetworkConfigsLocked()
                    scheduleApplyLocked()
                }
            }
            return
        }
        configMutex.withLock {
            snapshots[nwid] = conf
            syncNetworkConfigsLocked()
            scheduleApplyLocked()
        }
    }

    /** 去抖：连续配置回调合并为一次应用（300ms 窗口） */
    private fun scheduleApplyLocked() {
        settingsJob?.cancel()
        settingsJob = scope.launch {
            delay(300)
            applyAggregated()
        }
    }

    /**
     * 配置同步（首启 + configChanges 回调共用）：join/leave/orbit 与
     * 用户侧配置热重配。level-triggered——每次全量重读文件现算差分。
     */
    suspend fun applyConfig() = configMutex.withLock {
        val networks = store.readActiveNetworks()
        val moons = store.readActiveMoons()
        val wanted = networks.filter { it.lastActivated }
            .mapNotNull { it.networkId.toULongOrNull(16)?.toLong() }
            .toHashSet()
        for (nwid in wanted) if (nwid !in joinedNetworks) {
            runtime.join(nwid)
            joinedNetworks.add(nwid)
            TunnelStateBus.log("join %016x".format(nwid))
        }
        for (nwid in joinedNetworks.toList()) if (nwid !in wanted) {
            runtime.leave(nwid)
            joinedNetworks.remove(nwid)
            converter.removeNetwork(nwid)
            snapshots.remove(nwid)
            syncNetworkConfigsLocked()
            TunnelStateBus.log("leave %016x".format(nwid))
            scheduleApplyLocked()
        }
        for (moon in moons) {
            val worldId = moon.worldId.toLong()
            if (worldId !in orbitedMoons) {
                runtime.orbit(worldId, moon.seed.toLong())
                orbitedMoons.add(worldId)
            }
        }
        // 用户侧配置（默认路由/DNS/IPv6 禁用位）变更 → 用核心当前配置热重套
        //（对齐 iOS appliedEntries；IPv6 禁用位为 Android 领先项——iOS 不在比较
        //  键内，靠 PrefsView 显式热重启生效。禁用位是全局偏好，进每个网络的比较
        //  值，变更即触发全部已 join 网络重套，聚合时 v6 过滤随新值生效）
        val disableIpv6 = store.disableIpv6()
        for (nwid in joinedNetworks) {
            val entry = networks.firstOrNull {
                it.networkId.toULongOrNull(16)?.toLong() == nwid
            } ?: continue
            val applied = AppliedNetConf(
                entry.allowManaged, entry.allowGlobal, entry.allowDefault,
                entry.dnsMode, entry.customDns, entry.routesDisabled, disableIpv6,
            )
            if (appliedEntries[nwid] != applied) {
                appliedEntries[nwid] = applied
                // 网络配置可能在核心下发间隙短暂不可见（networkConf 返回 null），
                // 此时也要调度聚合让用户设置变更尽快落地；无变化的空跑由
                // applyAggregated 末尾的幂等签名闸门兜底
                scheduleApplyLocked()
                runtime.networkConf(nwid)?.let { upsertSnapshotLocked(nwid, it) }
            }
        }
    }

    /** onNetworkConfig 锁内变体用的快照登记（Mutex 非重入，P1 教训） */
    private fun upsertSnapshotLocked(nwid: Long, conf: NetConf) {
        TunnelStateBus.setNetworkStatus("%016x".format(nwid), conf.status)
        if (conf.assignedAddrs.isEmpty()) return
        snapshots[nwid] = conf
        syncNetworkConfigsLocked()
        scheduleApplyLocked()
    }

    /** 快照 → 总线镜像（须在 configMutex 锁内调用；HashMap 读取无并发写即可） */
    private fun syncNetworkConfigsLocked() {
        TunnelStateBus.setNetworkConfigs(snapshots)
    }

    /** 聚合应用：冲突检测 → 转换器上下文 → 合并地址/路由/MTU/DNS → 单次 establish */
    private suspend fun applyAggregated() = configMutex.withLock {
        val entries = store.readActiveNetworks().filter { it.lastActivated }
        val disableIpv6 = store.disableIpv6()

        class Item(val nwid: Long, val entry: NetworkEntry, val conf: NetConf,
                   val eff: NetworkFilter.Effective, val v4: List<String>, val v6: List<String>)

        // 四级过滤（allowManaged → allowGlobal → allowDefault → 逐条停用）后没有
        // 可用地址的配置不进数据面（残缺设置同样会黑洞物理路由）
        val items = entries.mapNotNull { entry ->
            val nwid = entry.networkId.toULongOrNull(16)?.toLong() ?: return@mapNotNull null
            val conf = snapshots[nwid] ?: return@mapNotNull null
            val eff = NetworkFilter.effective(entry, conf.assignedAddrs, conf.routes)
            val v4 = eff.addresses.filter { it.contains('.') }
            val v6 = if (disableIpv6) emptyList() else eff.addresses.filter { it.contains(':') }
            if (v4.isEmpty() && v6.isEmpty()) return@mapNotNull null
            Item(nwid, entry, conf, eff, v4, v6)
        }

        // 冲突检测（后进入者让路）→ 冲突透出（原始码，文案 UI 层生成；对齐 iOS
        // Extension 每次聚合推流 StatusStore.networkConflicts）→ 转换器上下文
        //（冲突网络不建，保留 join 仅展示状态）。全量替换：冲突解除的网络自然出表
        val conflicts = NetworkContextMath.detectConflicts(
            items.map { Triple(it.nwid, it.v4, it.v6) }
        )
        TunnelStateBus.setNetworkConflicts(conflicts)
        for (item in items) {
            converter.updateNetworkInfo(
                item.nwid, enabled = !conflicts.containsKey(item.nwid),
                mac = item.conf.mac, ipv4 = item.v4, ipv6 = item.v6, routes = item.eff.routes,
            )
        }
        // 收敛：清理本次快照之外的网络上下文（读文件与 leave 并发时的幽灵路由）
        converter.retainOnly(items.map { it.nwid }.toHashSet())
        val valid = items.filter { !conflicts.containsKey(it.nwid) }
        TunnelStateBus.log(
            "apply items=${items.size} valid=${valid.size} conflicts=${conflicts.size} " +
                "快照=${snapshots.keys.sorted().joinToString(",") { "%016x".format(it) }}"
        )
        if (valid.isEmpty()) {
            // 全部网络失效（被踢/无地址）：拆 TUN——fd 关闭即接口消失、系统路由自动撤销。
            // converter 侧软清理（retainOnly）已在上面完成。iOS 同构行为是保留旧设置成
            // 黑洞，Android 主动拆优于此（iOS 侧同步修复记 P5）。teardownTun 不带停机
            // 闩锁（后续恢复可继续 swap）；签名必须同置 null：同配置网络恢复时若签名
            // 命中会被幂等闸门挡住不重建
            dataplane.teardownTun()
            appliedSignature = null
            // 拆 TUN 不动宏观状态：服务仍活（核心/UDP/保活在跑），仅数据面暂无网络；
            // 若从 Running 掉到 Stopped/Failed，UI 会误判隧道已停而重复启动。仅把
            // 常驻通知标注无网络（幂等 notify，CONFIG_UPDATE 重推重复触发无害）。
            // 与 iOS 的已知差异：iOS 同场景「未套设置」留存旧配置且 vpnRunning=false，
            // Android 保留服务存活语义、数据面按拆 TUN 处理
            if (TunnelStateBus.tunnelState.value is TunnelState.Running) {
                VpnNotification.update(vpnService, vpnService.getString(R.string.tunnel_status_runningNoNetwork))
            }
            TunnelStateBus.setApplyTrace(
                "items=${items.size} valid=0（无可用网络，已拆 TUN）\n" + converter.debugSummary()
            )
            return@withLock
        }

        // 多网络下默认路由一律不生效；单网络按用户选择（对齐 iOS allowDefault）
        val allowDefault = valid.size == 1 && valid[0].entry.allowDefault
        val allV4 = valid.flatMap { it.v4 }
        val allV6 = valid.flatMap { it.v6 }
        // 物理 on-link 子网挖除：ZT managed routes 会覆盖本机物理局域网
        val v4Holes = RoutePlanner.physicalOnLinkPrefixes4(allV4)
        val v6Holes = RoutePlanner.physicalOnLinkPrefixes6(allV6)

        val v4Routes = ArrayList<RouteEntry>()
        val seenV4 = HashSet<String>()
        fun appendV4(routes: List<RouteEntry>) {
            for (r in routes) if (seenV4.add("${r.addr}/${r.prefix}")) v4Routes.add(r)
        }
        val v6Routes = ArrayList<RouteEntry>()
        val seenV6 = HashSet<String>()
        fun appendV6(routes: List<RouteEntry>) {
            for (r in routes) if (seenV6.add("${r.addr}/${r.prefix}")) v6Routes.add(r)
        }
        if (allowDefault) {
            appendV4(RoutePlanner.expandV4("0.0.0.0/0", v4Holes))
            appendV6(RoutePlanner.expandV6("::/0", v6Holes))
        }
        for (item in valid) {
            // 分配地址的直连网段（分配地址本身不会自动保证其网段进 TUN）
            for (address in item.v4) {
                val cidr = RoutePlanner.networkCIDR4(address)
                appendV4(listOf(RouteEntry(RoutePlanner.ipOnly(cidr), RoutePlanner.prefixLen(cidr))))
            }
            for (address in item.v6) {
                val cidr = RoutePlanner.networkCIDR6(address)
                appendV6(listOf(RouteEntry(RoutePlanner.ipOnly(cidr), RoutePlanner.prefixLen(cidr))))
            }
            // managed 路由：per-entry 过滤看不见聚合层网络数，默认路由唯一性必须
            // 在聚合层兜底——多网络时控制器下发的 0.0.0.0/0、::/0 即使过了
            // allowDefault 也在本处遮蔽
            val routes = if (allowDefault) item.eff.routes
            else item.eff.routes.filter { !NetworkFilter.isDefault(it) }
            for (r in routes) {
                if (r.contains('.')) appendV4(RoutePlanner.expandV4(r, v4Holes))
                if (r.contains(':')) appendV6(RoutePlanner.expandV6(r, v6Holes))
            }
        }

        val trace = buildString {
            append("items=${items.size} valid=${valid.size}\n")
            for (i in items) {
                append("item %016x v4=${i.v4} v6=${i.v6} conflict=${conflicts[i.nwid] ?: "-"}\n"
                    .format(i.nwid))
            }
            append("includedV4=" + v4Routes.joinToString(",") { "${it.addr}/${it.prefix}" } + "\n")
            append("includedV6=" + v6Routes.joinToString(",") { "${it.addr}/${it.prefix}" } + "\n")
            // 核心侧 peer 可达性摘要（对齐 iOS applyTrace 末行 PacketTunnelProvider
            // 438-444）：leaf/moon/planet 计数 + leaf 前 10 条逐 peer 展示
            // 「地址(延迟ms,路径)」——路径取首条物理路径，无路径即 relay 中转；
            // 与数据面计数同屏对照（ARP 无回应时先看对端路径是否还活着）。
            // peersNow 是 JNI 直查（node 未起返回空表），本协程在 configMutex
            // 锁内串行执行，线程安全性与 peersJob 推流同源（C 核心内部有锁）
            run {
                val peers = runtime.peersNow()
                val leafs = peers.filter { it.role == "LEAF" }
                val leafLine = leafs.take(10).joinToString(" ") { p ->
                    "%010x(%dms,%s)".format(p.address, p.latency, p.paths.firstOrNull() ?: "relay")
                }
                append(
                    "peers leaf=${leafs.size} moon=${peers.count { it.role == "MOON" }} " +
                        "planet=${peers.count { it.role == "PLANET" }} [$leafLine]\n"
                )
            }
            append(converter.debugSummary())
        }

        // Builder 组装（单网络 DNS 三模式；多网络不设——默认路由已禁用，ZT DNS 无意义）
        val mtu = valid.map { it.conf.mtu }.filter { it > 0 }.minOrNull() ?: 2800
        val dnsServers = if (valid.size == 1) {
            when (valid[0].entry.dnsMode) {
                DnsMode.network -> valid[0].conf.dns
                DnsMode.custom -> valid[0].entry.customDns
                DnsMode.none -> emptyList()
            }
        } else emptyList()
        // 组播订阅（ARP broadcast + 各 v6 地址的请求节点组播，地址解析可达性的关键，
        // SDK 文档要求；组语义等价核心 MulticastGroup::deriveMulticastGroupForAddressResolution）。
        // 每次都发：core 侧按组去重幂等无代价；且 leave 会连带丢弃 Network 的全部
        // 订阅记录，rejoin 后须重订——不能只挂在 establish 分支内
        for (item in valid) {
            item.v4.firstOrNull()
                ?.let { NetworkContextMath.parseIPv4(RoutePlanner.ipOnly(it)) }
                ?.let { runtime.multicastSubscribe(item.nwid, Ethernet.BROADCAST_MAC, it.toLong()) }
            // v6：请求节点组播（33:33:ff:xx:xx:xx + ADI 0）——不订阅则对端内核的 NS
            // 到不了本端，NDP 应答与 DAD 应答路径无触发源；陈旧地址的订阅由应答侧
            // 地址归属检查把关，无害
            for (cidr in item.v6) {
                val addr = NetworkContextMath.parseIPv6(RoutePlanner.ipOnly(cidr)) ?: continue
                val group = NdpTable.multicastMAC(NdpTable.solicitedNodeMulticast(addr))
                runtime.multicastSubscribe(item.nwid, group, 0L)
            }
        }
        // 幂等闸门：与当前 TUN 生效配置完全一致则跳过重建（CONFIG_UPDATE 60s 重推）
        val signature = "$allV4|$allV6|" +
            v4Routes.joinToString(",") { "${it.addr}/${it.prefix}" } + "|" +
            v6Routes.joinToString(",") { "${it.addr}/${it.prefix}" } + "|mtu=$mtu|dns=$dnsServers"
        if (signature == appliedSignature) {
            TunnelStateBus.setApplyTrace(trace)
            TunnelStateBus.log("apply 幂等跳过（配置无变化）")
            return@withLock
        }
        // Builder 组装 + establish 整段包 try-catch：customDns 是用户输入面（网络
        // 详情页自定义 DNS 表单），非法值（空串/非 IP 字面量）会让 addDnsServer 抛
        // IllegalArgumentException；addRoute/addAddress 同理可因畸形路由拒绝。不
        // catch 会击穿 applyAggregated 崩进程。catch 后置 Failed 存活态（服务仍活、
        // 可停止或改配置重试），appliedSignature 不记——下次 apply 走完整重建
        val fd = try {
            val builder = vpnService.Builder()
                .setSession("Planet Port")
                .setMtu(mtu)
            for (a in allV4) builder.addAddress(RoutePlanner.ipOnly(a), RoutePlanner.prefixLen(a))
            for (a in allV6) builder.addAddress(RoutePlanner.ipOnly(a), RoutePlanner.prefixLen(a))
            for (r in v4Routes) builder.addRoute(r.addr, r.prefix)
            for (r in v6Routes) builder.addRoute(r.addr, r.prefix)
            for (dns in dnsServers) builder.addDnsServer(dns)
            // NonCancellable：establish 已向系统建好新 fd，若此处因协程被取消
            // （服务停机竞态）抛 CancellationException 跳过 swap，fd 失主泄漏且
            // 旧 TUN 留存。放进不可取消上下文保证一路走完；迟到的 swap 由
            // Dataplane 停机闩锁拒绝并关 fd（P3 终审 M3 修正结论）
            withContext(Dispatchers.IO + NonCancellable) { builder.establish() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TunnelStateBus.log("TUN 组装异常: ${e.javaClass.simpleName}: ${e.message}")
            TunnelStateBus.setTunnelState(
                TunnelState.Failed(vpnService.getString(R.string.tunnel_error_tunAssemble), recoverable = true),
            )
            return@withLock
        }
        if (fd == null) {
            TunnelStateBus.log("establish 失败（Builder 拒绝，多为路由/地址冲突）")
            TunnelStateBus.setTunnelState(
                TunnelState.Failed(vpnService.getString(R.string.tunnel_error_tunEstablish), recoverable = true),
            )
            return@withLock
        }
        if (!dataplane.swap(fd)) {
            // swap 被拒（已停机的迟到 establish）：TUN 实际不存在，不记签名——
            // 否则幂等闸门会把「无 TUN」状态误认为已应用
            TunnelStateBus.log("swap 被拒（Dataplane 已停机），本次应用作废")
            return@withLock
        }
        // swap 成功才记签名——若先记后 swap 抛异常，签名已更新而 fd 未接线，
        // 后续 apply 全部被闸门跳过（TUN 永不重建）
        appliedSignature = signature
        TunnelStateBus.setApplyTrace(trace)
        TunnelStateBus.log("establish 成功")
    }
}
