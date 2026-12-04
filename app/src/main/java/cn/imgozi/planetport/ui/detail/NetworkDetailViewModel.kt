package cn.imgozi.planetport.ui.detail

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import cn.imgozi.planetport.store.DnsMode
import cn.imgozi.planetport.store.NetworkEntry
import cn.imgozi.planetport.store.PlanetProfile
import cn.imgozi.planetport.store.StoreRepo
import cn.imgozi.planetport.tunnel.NetConf
import cn.imgozi.planetport.tunnel.NetworkFilter
import cn.imgozi.planetport.tunnel.TunnelController
import cn.imgozi.planetport.tunnel.TunnelStateBus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 网络配置快照的 UI 投影（来源 TunnelStateBus.networkConfigs 的隧道内部契约 [NetConf]）。
 * 不让 internal 类型出现在公开签名里；文案（状态）仍由视图层经 [statusCode] 生成。
 */
data class NetworkSnapshot(
    val name: String,
    /** ZT_VirtualNetworkStatus 原始码 0..6（-1/其他 = 未知） */
    val statusCode: Int,
    /** "PRIVATE"/"PUBLIC" */
    val type: String,
    /** 12 位小写十六进制（对齐 iOS %012llx） */
    val mac: String,
    val mtu: Int,
    val broadcastEnabled: Boolean,
    val bridge: Boolean,
    /** "ip/prefix" */
    val assignedAddrs: List<String>,
    /** "dest/prefix" 或 "dest/prefix via gw" */
    val routes: List<String>,
    /** 网络下发的 DNS 服务器（不含端口） */
    val dns: List<String>,
)

data class NetworkDetailUiState(
    /** 持久化条目（null = 加载中或已被删除） */
    val entry: NetworkEntry? = null,
    /** 首次 store 读取已完成（entry 仍为 null 时视图渲染「不存在」而非转圈） */
    val loaded: Boolean = false,
    val snapshot: NetworkSnapshot? = null,
    /** 条目归属行星（iOS 19f7681：判定锚定 entry.planetId，不用全局选中页） */
    val entryPlanetId: String? = null,
    val activePlanetId: String? = null,
    /** 同行星下是否还有其它已启用网络（allowDefault 锁定判定的第二个条件） */
    val otherActivatedExists: Boolean = false,
)

/**
 * 网络详情页状态（对齐 iOS NetworkDetailView 的数据通路差异）：
 * iOS 是 onAppear/refreshable 经 ProviderMessage 向扩展拉取快照（拉模式），
 * Android 与隧道同进程——快照改走 TunnelStateBus.networkConfigs 推模式流，
 * 配置写入侧维持「写 store → configChanges → 隧道热重配」同构语义。
 */
class NetworkDetailViewModel(
    /** 条目归属行星：不同行星可加入同 ID 网络，条目定位一律按 (planetId, nwid) 双键。 */
    private val planetId: String,
    private val nwid: String,
    application: Application,
) : AndroidViewModel(application) {

    private val _ui = MutableStateFlow(NetworkDetailUiState())
    val ui: StateFlow<NetworkDetailUiState> = _ui.asStateFlow()

    /** 总线最近一帧配置：快照派生的输入之一，与 store 侧状态任一变化都需重算 */
    private var latestConfigs: Map<String, NetConf> = emptyMap()

    init {
        viewModelScope.launch {
            // store 侧：初始加载 + configChanges 全量重读（level-triggered 契约）
            reloadStoreState()
            StoreRepo.configChanges.collect { reloadStoreState() }
        }
        viewModelScope.launch {
            // 快照侧：推模式订阅（停机清空 → 页面回退显示「—」）。实时快照只对
            // 隧道行星的网络有意义：不同行星可加入同 ID 网络，总线 networkConfigs
            // 键无行星维度，非隧道行星直取会拿到隧道行星同名网络的配置（iOS 19f7681
            // refresh 同款串台防护）。StateFlow 只在新帧到达时发射——store 侧
            // 状态后到（entryPlanetId 就绪）不会触发重放，故快照在两侧任一
            // 更新时统一重派生（[deriveSnapshot]）
            TunnelStateBus.networkConfigs.collect { configs ->
                latestConfigs = configs
                _ui.update { st -> st.copy(snapshot = deriveSnapshot(st)) }
            }
        }
    }

    /** 快照统一派生：条目归属行星 == 隧道行星时取总线配置，否则置空（串台防护）。 */
    private fun deriveSnapshot(st: NetworkDetailUiState): NetworkSnapshot? {
        val onActivePlanet = st.entryPlanetId != null && st.entryPlanetId == st.activePlanetId
        return if (onActivePlanet) latestConfigs[nwid]?.toSnapshot() else null
    }

    private suspend fun reloadStoreState() {
        val store = StoreRepo.store
        // 双键直取归属行星列表（跨行星同 ID 网络只命中本行星条目，iOS 卡片直传 entry 同构）
        val list = store.readNetworks(planetId)
        val index = list.indexOfFirst { it.networkId == nwid }
        val hit = index.takeIf { it >= 0 }?.let { list[it] }
        val others = list.any { it.networkId != nwid && it.lastActivated }
        // 挂起读先算完再赋值：不把挂起调用放进 StateFlow.update 的 CAS 重试循环
        val active = store.activePlanetId()
        _ui.update {
            val next = it.copy(
                entry = hit,
                loaded = true,
                entryPlanetId = if (hit != null) planetId else null,
                activePlanetId = active,
                otherActivatedExists = others,
            )
            next.copy(snapshot = deriveSnapshot(next))
        }
    }

    /** 「应用 DNS 配置」：写 dnsMode/customDns（network/none 模式清空自定义列表，对齐 iOS applyDNS）。 */
    fun applyDns(mode: DnsMode, servers: List<String>) {
        viewModelScope.launch {
            mutateEntry { it.copy(dnsMode = mode, customDns = if (mode == DnsMode.custom) servers else emptyList()) }
        }
    }

    /** 四设置开关（立即写库，通知隧道热重配） */
    fun setUserSetting(mutate: (NetworkEntry) -> NetworkEntry) {
        viewModelScope.launch { mutateEntry(mutate) }
    }

    /** 逐条停用：全量替换停用清单（隧道侧即时重放） */
    fun setRouteDisabled(route: String, on: Boolean) {
        viewModelScope.launch {
            mutateEntry { e ->
                val key = NetworkFilter.disabledKey(route)
                e.copy(
                    routesDisabled = if (on) e.routesDisabled - key
                    else (e.routesDisabled + key).distinct(),
                )
            }
        }
    }

    /** 删除网络条目（隧道经 configChanges 自动 leave）。[onDeleted] 供视图退栈。 */
    fun delete(onDeleted: () -> Unit) {
        viewModelScope.launch {
            // 写盘失败只记日志不崩进程（对齐 HomeViewModel storeWrite 兜底范式，
            // JsonFileStore.rename 失败抛 IOException 会直通崩溃）：失败时不执行
            // 停隧道与退栈——条目仍在盘上，UI 与磁盘态由 configChanges 收敛
            runCatching { StoreRepo.store.deleteNetwork(networkId = nwid, planetId = planetId) }
                .onFailure { Log.w(TAG, "deleteNetwork 写盘失败", it); return@launch }
            // 空跑收敛（iOS 19f7681 stopVPNIfNoActiveNetworks）：删的可能是
            // 活跃行星最后一个启用网络，隧道不得无网络空跑。stop 幂等，未跑直过
            if (StoreRepo.store.readActiveNetworks().none { it.lastActivated }) {
                TunnelController.stop(getApplication())
            }
            onDeleted()
        }
    }

    /** 读-改-写整组替换（writeNetworks 按 planet 整组盖写，必须传全量列表）。 */
    private suspend fun mutateEntry(transform: (NetworkEntry) -> NetworkEntry) {
        val list = StoreRepo.store.readNetworks(planetId)
        val index = list.indexOfFirst { it.networkId == nwid }
        if (index < 0) return
        val updated = list.toMutableList()
        updated[index] = transform(updated[index])
        // 写盘失败直接放弃（storeWrite 兜底范式）：UI 开关态由 configChanges
        // 全量重读回滚，不留内存/磁盘分歧
        runCatching { StoreRepo.store.writeNetworks(updated, planetId) }
            .onFailure { Log.w(TAG, "writeNetworks 写盘失败", it) }
    }
}

private const val TAG = "NetworkDetailVM"

private fun NetConf.toSnapshot(): NetworkSnapshot = NetworkSnapshot(
    name = name,
    statusCode = status,
    type = type,
    mac = "%012x".format(mac),
    mtu = mtu,
    broadcastEnabled = broadcastEnabled,
    bridge = bridge,
    assignedAddrs = assignedAddrs,
    routes = routes,
    dns = dns,
)
