# NeoClash 安全审计与修复归档（2026-12-25）

本文档完整归档 2026-12-25 全量代码审查发现的 **20 项问题（`S1–S8` 安全性、`B1–B8` 功能/并发 Bug、`P1–P4` 性能优化）** 的根因、修复方案、涉及文件与验证结果，供后续版本回溯参考。

> [!WARNING]
> **工作区敏感文件提醒**：Git 跟踪文件内未发现硬编码密钥或凭证。建议将本地签名密钥与口令文件移出 IDE/Agent 活跃工作区并将口令迁入密码管理器，仅在本地执行签名时输入或通过受限文件参数传递。

---

## 1. 问题与修复总览矩阵

| ID | Category | Severity | Summary                                                      | Key Files                                                      | Status |
|----|----------|----------|--------------------------------------------------------------|----------------------------------------------------------------|--------|
| S1 | Security | High     | Enforce TLS verify by default + `proxy-providers.override`   | `Models.kt`, `AppPreferences.kt`, `patcher.go`                 | Fixed  |
| S2 | Security | High     | Resolve YAML anchors/aliases/merge keys and duplicate keys   | `patcher.go`                                                   | Fixed  |
| S3 | Security | High     | Honor `bypass_lan=false` in Go rules (strip private/CGNAT)   | `Models.kt`, `patcher.go`                                      | Fixed  |
| S4 | Security | High     | Hot-reload on mode switch; isolate `Global` DNS from policy  | `HomeScreen.kt`, `CoreController.kt`, `patcher.go`             | Fixed  |
| S5 | Security | Med-High | Replace `nameserver-policy` wholesale and strip `ecs`/policy | `patcher.go`                                                   | Fixed  |
| S6 | Security | Med-High | Stop silent direct sub fallback; IP-DoH bootstrap; HTTPS URL | `ProfileRepository.kt`, `patcher.go`, `HomeScreen.kt`          | Fixed  |
| S7 | Security | Med-High | Switch self-bypass to `VpnService.protect(fd)` for Lockdown  | `core.go`, `NeoVpnService.kt`, `CoreController.kt`             | Fixed  |
| S8 | Security | Medium   | Enable clean `sniffer` (HTTP/TLS/QUIC) against pure-IP bypass| `patcher.go`                                                   | Fixed  |
| B1 | Bug      | High     | 3-state broadcast gate fixes cold-start receiver race        | `AutomationReceiver.kt`, `AppPreferences.kt`, `NeoClashApp.kt` | Fixed  |
| B2 | Bug      | High     | Force `geodata-mode: false`; strip `geox-url` and `IP-ASN`   | `patcher.go`                                                   | Fixed  |
| B3 | Bug      | High     | Reset core/controller state on TUN fallback & rebuild failure| `core.go`, `CoreController.kt`                                 | Fixed  |
| B4 | Bug      | Med-High | Pick `primaryGroup` from `MATCH/FINAL`; allow `#` in tag     | `patcher.go`                                                   | Fixed  |
| B5 | Bug      | Medium   | Parse JSON Clash configs; validate via Go core before write  | `ProfileRepository.kt`, `core.go`, `CoreController.kt`         | Fixed  |
| B6 | Bug      | Medium   | Replay offline selections before `ACTIVE` and close stale    | `NeoClashApp.kt`, `CoreController.kt`, `ProxySnapshotStore.kt` | Fixed  |
| B7 | Bug      | Medium   | Lock `ResetConnections`; reload system DNS; stable dual-WiFi | `core.go`, `CoreController.kt`, `PhysicalNetworkTracker.kt`    | Fixed  |
| B8 | Bug      | Low-Med  | Clear stale delays; `include-all` & quoted keys; `ON_RESUME` | `ProxiesScreen.kt`, `ProxySnapshotStore.kt`, `ProfilesScreen`  | Fixed  |
| P1 | Perf     | Med-High | Remove main-thread Service `onTrimMemory`; debounce Go GC    | `NeoVpnService.kt`, `NeoClashApp.kt`, `CoreController.kt`      | Fixed  |
| P2 | Perf     | Medium   | Two-pass GC with 60ms finalizer window inside `SuspendCore`  | `core.go`                                                      | Fixed  |
| P3 | Perf     | Medium   | Eliminate `runtime.yaml` disk I/O via memory `StageConfig`   | `core.go`, `CoreController.kt`                                 | Fixed  |
| P4 | Perf     | Low      | Persist `insecureNodeCount`; zero-alloc `ignoreCase` search  | `Models.kt`, `ProfileRepository.kt`, `MonitorScreen.kt`        | Fixed  |

---

## 2. 安全性加固明细（防中间基站截获 / 劫持）

### S1. 默认强制节点 TLS 证书校验并封堵绕过路径
- **根因**：`enforceTlsVerify` 默认值为 `false`（允许 `skip-cert-verify: true`），伪基站可用自签证书中间人解密节点外层 TLS/QUIC 握手；即使开启校验，YAML 锚点继承与远程 `proxy-providers` 节点池仍可绕过改写。
- **改动**：
  - [Models.kt](app/src/main/kotlin/com/neoclash/data/Models.kt)、[AppPreferences.kt](app/src/main/kotlin/com/neoclash/data/AppPreferences.kt)、[BackupManager.kt](app/src/main/kotlin/com/neoclash/data/BackupManager.kt)：`enforceTlsVerify` 默认值改为 `true`（`allow_insecure_tls = false`）。
  - [patcher.go](core/neoclashcore/patcher.go)：在展开 YAML 锚点后对内联 `proxies` 及 `plugin-opts` 强制写入 `skip-cert-verify: false`；对所有 `proxy-providers` 注入 `override: { skip-cert-verify: false }` 并剥离 `override-expr`、`interface-name`、`routing-mark`。

### S2. YAML 锚点 / 合并键展开与重复键清洗
- **根因**：`deleteMapKey` 命中首个键即提前返回，且未展开 `<<: *alias`；恶意订阅可通过锚点或重复键注入 `hosts`、`tls.custom-certifactes`、`listeners` 或绕过 `./providers/` 路径隔离覆盖 `Country.mmdb`。
- **改动**：
  - [patcher.go](core/neoclashcore/patcher.go)：在 `parseRootMapping` 中新增 `resolveYAMLNode`（限制 `maxYAMLResolveDepth = 64` 并拦截循环别名），深度克隆展开全部 `yaml.AliasNode`、摊平 `<<` 合并键（显式键优先、多别名序列靠前者优先）并对重复显式键去重；修正 `deleteMapKey` 移除全部同名键；对 `type: http/file` 及含 `path` 的 provider 统一哈希重写至 `./providers/`；同时剥离 `tun` 下 `include/exclude-package`、`include/exclude-uid`、`route-address-set`、`auto-redirect` 等字段。

### S3. 关闭 `bypassLan` 时彻底收紧私网与 CGNAT 直连规则
- **根因**：`OverrideConfig` 未向 Go 传递 `bypassLan`，导致关闭「旁路局域网」时 `CustomDomesticDirect` 仍强插 `10.0.0.0/8`、`100.64.0.0/10`（运营商基站内网常用段）、`172.16.0.0/12`、`192.168.0.0/16`、`fc00::/7`、`fe80::/10` 的 `DIRECT` 规则，且未过滤订阅自带同类直连规则。
- **改动**：
  - [Models.kt](app/src/main/kotlin/com/neoclash/data/Models.kt)：`OverrideConfig` 新增 `@SerialName("bypass_lan") val bypassLan: Boolean = true`。
  - [patcher.go](core/neoclashcore/patcher.go)：`OverrideOptions` 新增 `BypassLan *bool`（缺省 `true`）；当 `bypass_lan = false` 时仅前置 `127.0.0.0/8` 回环直连，并经 `isDisallowedLocalDirectRule` 从 `rules` 与 `sub-rules` 中剔除落入私网/CGNAT/链路本地/ULA/组播段的 `IP-CIDR`/`IP-CIDR6` `,DIRECT` 规则。

### S4. 模式切换 DNS 拓扑一致性与 `Global` 模式零直连泄漏
- **根因**：在线切换 `Rule / Global / Direct` 仅改内存 `tunnel.SetMode`，未重跑 `applyDnsOverride`，导致切到 `Global` 时 `+.cn` 或旧 `Direct` 上游仍走国内直连解析。
- **改动**：
  - [HomeScreen.kt](app/src/main/kotlin/com/neoclash/ui/home/HomeScreen.kt) & [CoreController.kt](app/src/main/kotlin/com/neoclash/core/CoreController.kt)：切换模式先持久化再触发免重建 `dup(masterTunPfd)` 热重载。
  - [patcher.go](core/neoclashcore/patcher.go)：`mode == "global"` 时将 `nameserver` 绑定至 `#GLOBAL` 并彻底删除 `nameserver-policy`。

### S5. 整体替换 `nameserver-policy` 并清理子网泄露键
- **根因**：旧逻辑复用订阅自带 `nameserver-policy` 映射节点，保留了潜在的明文 DNS 或 `geosite:*` 项，且未删除 `edns-client-subnet`、`proxy-server-nameserver-policy` 等键。
- **改动**：
  - [patcher.go](core/neoclashcore/patcher.go)：`EnableDnsOverride = true` 时新建空 `MappingNode` 整体替换 `nameserver-policy`（仅按 `CustomDomesticDirect` 与 `bypassLan` 写入必要策略），并删除 `fallback`、`fallback-filter`、`edns-client-subnet`、`proxy-server-nameserver-policy`、`direct-nameserver-follow-policy`、`fake-ip-filter-mode`、`listen-routing-mark`。

### S6. 阻止静默订阅直连回退、纯 IP DoH 引导与全量 `https://` 校验
- **根因**：伪基站丢包阻断节点满 8 秒会诱发后台静默订阅更新回退至物理网直连，向基站暴露订阅域名明文 DNS 与 TLS SNI；引导层使用明文 UDP `223.5.5.5`/`119.29.29.29` 且默认追加基站下发系统 DNS；镜像源与远程 provider URL 未校验 `https://`。
- **改动**：
  - [patcher.go](core/neoclashcore/patcher.go)：引导 DNS 默认收敛为纯 IP DoH（`https://223.5.5.5/dns-query`、`https://1.12.12.12/dns-query`），不再保留订阅自带 `default-nameserver`；强制 `RuleProviderMirror` 及全部 `type: http` provider URL 使用 `https://`。
  - [Models.kt](app/src/main/kotlin/com/neoclash/data/Models.kt)、[AppPreferences.kt](app/src/main/kotlin/com/neoclash/data/AppPreferences.kt)、[BackupManager.kt](app/src/main/kotlin/com/neoclash/data/BackupManager.kt)：`appendSystemDns` 默认改为 `false`；规则保存与备份导入均校验/清洗非 `https://` 镜像源。
  - [ProfileRepository.kt](app/src/main/kotlin/com/neoclash/data/ProfileRepository.kt)、[CoreController.kt](app/src/main/kotlin/com/neoclash/core/CoreController.kt)、[HomeScreen.kt](app/src/main/kotlin/com/neoclash/ui/home/HomeScreen.kt)、[ProfilesScreen.kt](app/src/main/kotlin/com/neoclash/ui/profiles/ProfilesScreen.kt)：后台静默更新强制 `allowDirectFallback = false`；手动操作代理失败抛出 `ProxyFetchFailedException`，由弹窗明确提示基站暴露风险并经用户确认后才通过受保护直连重试（同时在 `PrependRulesDialog` 前端校验 `https://`）。

### S7. 改用 `VpnService.protect(fd)` 兼容系统 Lockdown VPN
- **根因**：旧版依赖 `addDisallowedApplication(packageName)` 避开回环，在系统开启「始终开启的 VPN + 阻止未通过 VPN 的连接」时自身出站 Socket 会被 `netd` 阻断；同时离家自动化拉起存在约 `0.5~3s` 空窗期。
- **改动**：
  - [core.go](core/neoclashcore/core.go)：导出 `SocketProtector` 与 `SetSocketProtector`，挂载 `dialer.DefaultSocketHook`；仅豁免字面回环（`127.0.0.0/8`、`::1`），对所有非回环及未指定地址（`""` / `:0` / `0.0.0.0:0` / `[::]:0`）出站 Socket 回调 `Protect(fd)`（失败即报错 fail-closed）。
  - [NeoVpnService.kt](app/src/main/kotlin/com/neoclash/service/NeoVpnService.kt) & [CoreController.kt](app/src/main/kotlin/com/neoclash/core/CoreController.kt)：按 Service owner 注册/注销 `protectFd` 与 `protectSocket`；`PerAppMode.OFF` 与 `BLACKLIST` 不再排除自身包名。
  - [ProfileRepository.kt](app/src/main/kotlin/com/neoclash/data/ProfileRepository.kt)：用户确认直连重试时通过 `ProtectedSocketFactory`（先 `socket.bind(null)` 分配 OS FD 再调 `VpnService.protect(socket)`）与物理网络 `Network.getAllByName` 绕过 Lockdown 阻断。

### S8. 启用受控 `sniffer` 域名嗅探
- **根因**：未启用 `sniffer`，HTTPDNS / 内置 DoH / 缓存 IP 直连流量绕过全部域名分流规则。
- **改动**：[patcher.go](core/neoclashcore/patcher.go) 整体写入受控 `sniffer` 配置（`enable: true`、`force-dns-mapping: true`、`parse-pure-ip: true`、`override-destination: true`；覆盖 HTTP `80/8080-8880`、TLS/QUIC `443/8443`；`skip-domain: ["Mijia Cloud", "+.push.apple.com"]`）。

---

## 3. 功能性 Bug 与性能优化明细

### B1–B8（功能性与并发稳定性）
- **B1 三态广播门禁（[AutomationReceiver.kt](app/src/main/kotlin/com/neoclash/service/AutomationReceiver.kt)）**：将 `isBroadcastGateOpen: Boolean = false` 改为 `broadcastGateState: Boolean? = null`，仅在 DataStore 明确返回 `false` 时同步短路，避免冷启动唤醒进程的首条合法广播在 IO 协程读盘前被误丢弃；并在协程读取后回写缓存。
- **B2 `geodata-mode` 与 `IP-ASN` 拦截（[patcher.go](core/neoclashcore/patcher.go)、[core.go](core/neoclashcore/core.go)）**：强制 `geodata-mode: false` 并剥离 `geox-url` / `geo-update-interval`；检测本地 `hasLocalASN()`，缺失时在 `rules` 与 `sub-rules` 剥离 `IP-ASN,*`；关闭 DNS 覆写且无本地 `geosite.dat` 时剥离 `nameserver-policy` / `proxy-server-nameserver-policy` 中 `geosite:*` 与 `fallback-filter.geosite`。
- **B3 异常回退状态一致性（[core.go](core/neoclashcore/core.go)、[CoreController.kt](app/src/main/kotlin/com/neoclash/core/CoreController.kt)）**：抽出 `enterDormantLocked()` 统一重置 `running=false`、`controllerActive=false`、`activePort=0`、`activeSecret=""`；`ApplyConfig` 后若 `mixed-port` 绑定失败则自动换新回环端口重试并导出 `GetActiveMixedPort()`；Kotlin `reload()` 在 `establish()` 已替换内核 `tun0` 后若后续 Go 启动失败，关闭双句柄、休眠核心、停止服务并切回 `STOPPED`，消除“假活”黑洞。
- **B4 `primaryGroup` 与 `#` 编码（[patcher.go](core/neoclashcore/patcher.go)）**：`selectPrimaryProxyGroup` 优先匹配 `rules` 末尾 `MATCH/FINAL` 指向且非纯 `DIRECT`/`REJECT` 的组，其次选首个非 `hidden`、首项非 `REJECT` 的 `select` 组；`buildForeignDoHServers` 仅在组名含 `&` 或 `=` 时省略 fragment，`#` 交由 `url.URL` 编码透传。
- **B5 JSON 订阅与内核预校验（[ProfileRepository.kt](app/src/main/kotlin/com/neoclash/data/ProfileRepository.kt)、[core.go](core/neoclashcore/core.go)）**：`validateClashYaml` 兼容 JSON 根对象 Clash 配置并拒绝缩进伪匹配行；Go 核心已加载时先经 `ValidateConfigContent` 完整校验，通过后才原子覆盖 `<id>.yaml`；另在 [BackupManager.kt](app/src/main/kotlin/com/neoclash/data/BackupManager.kt) 补齐 `salt`/`iv` 长度校验及悬空 `activeProfileId` 修复。
- **B6 离线预选回放时序（[NeoClashApp.kt](app/src/main/kotlin/com/neoclash/NeoClashApp.kt)、[CoreController.kt](app/src/main/kotlin/com/neoclash/core/CoreController.kt)、[ProxySnapshotStore.kt](app/src/main/kotlin/com/neoclash/data/ProxySnapshotStore.kt)、[MihomoApiClient.kt](app/src/main/kotlin/com/neoclash/core/MihomoApiClient.kt)）**：改为 `attachPreActivateHook`，在发布 `VpnState.ACTIVE` 前使用 `portOverride` 回放节点预选、执行 `closeStaleGroupConnections` 并仅移除成功的组记录（`peekPendingSelections` + `removePendingSelections`），随后保存最新快照。
- **B7 切网并发锁、DNS 热更与双 Wi-Fi 防抖动（[core.go](core/neoclashcore/core.go)、[CoreController.kt](app/src/main/kotlin/com/neoclash/core/CoreController.kt)、[PhysicalNetworkTracker.kt](app/src/main/kotlin/com/neoclash/service/PhysicalNetworkTracker.kt)）**：`ResetConnections` 补齐 `coreMu` 与 `running.Load()` 检查；物理网络 DNS 变更且 `appendSystemDns` 开启时触发热重载；`selectBestCandidate` 按 `validated -> transportPriority -> osDefault -> previousPrimary -> networkHandle` 确定性选网。
- **B8 UI 与离线预览瑕疵（[ProxiesScreen.kt](app/src/main/kotlin/com/neoclash/ui/proxies/ProxiesScreen.kt)、[ProxySnapshotStore.kt](app/src/main/kotlin/com/neoclash/data/ProxySnapshotStore.kt)、[ProfilesScreen.kt](app/src/main/kotlin/com/neoclash/ui/profiles/ProfilesScreen.kt)）**：并发测速清空本组非子组超时节点的旧延迟，并在非 `Selector` 组测速后刷新 `now`；`ProfileYamlPreviewParser` 支持带引号键名与 `include-all` / `include-all-proxies` + `filter` / `exclude-filter`；`ProfilesScreen` 监听 `ON_RESUME` 刷新电池豁免与通知渠道状态。

### P1–P4（内存 / CPU / I/O 性能优化）
- **P1 消除重复同步 Go STW GC**：移除 [NeoVpnService.kt](app/src/main/kotlin/com/neoclash/service/NeoVpnService.kt) 的 `onTrimMemory`，统一由 [NeoClashApp.kt](app/src/main/kotlin/com/neoclash/NeoClashApp.kt) 在 `TRIM_MEMORY_RUNNING_LOW` 及以上异步派发，并在 [CoreController.kt](app/src/main/kotlin/com/neoclash/core/CoreController.kt) 增加 3 秒防抖。
- **P2 双轮 GC 归还断开态脏页**：[core.go](core/neoclashcore/core.go) `SuspendCore()` 释放 `coreMu` 后执行 `runtime.GC() -> sleep 60ms -> runtime.GC() -> debug.FreeOSMemory()`，给 `dnsOverHTTPS` finalizer 与异步 gVisor 退场协程留出回收窗口。
- **P3 废除 `runtime.yaml` 磁盘中转**：新增 `StageConfig` / `ApplyStagedTunConfig` 纯内存单调 `stageId` 交接，消除启动/重载时的闪存写入、重读与双重 SHA-256，初始化时顺带清理历史残留 `runtime.yaml`。
- **P4 元数据缓存与零分配过滤**：`SubscriptionProfile` 持久化 `insecureNodeCount` 避免每次切 Tab 正则扫描 YAML；[MonitorScreen.kt](app/src/main/kotlin/com/neoclash/ui/monitor/MonitorScreen.kt) 搜索改用 `.contains(q, ignoreCase = true)`。

---

## 4. 构建与测试验证结果

| Check Item                                  | Result                                                      | Notes                                                                 |
|---------------------------------------------|-------------------------------------------------------------|-----------------------------------------------------------------------|
| Go Core Unit Tests (`neoclashcore/...`)     | PASS (`7/7`, `2.732s`)                                      | 30-cycle stress: `baselineGoroutines=4 -> finalGoroutines=4`          |
| `build_aar.ps1` (`arm64-v8a`, `android-34`) | PASS (`17,714,068` bytes, `16KB` `0x4000` ELF verified)     | Exported `SocketProtector`, `StageConfig`, `ValidateConfigContent`    |
| Android JVM `Phase2CoreTest`                | PASS (`8/8`, `0` failures, `0` errors)                      | Covers defaults, `bypass_lan`, 3-state gate, dual-WiFi tie-breaking   |
| Android JVM `Phase3And4Test`                | PASS (`11/11`, `0` failures, `0` errors)                    | Covers JSON Clash validation, quoted keys, `include-all` filters      |
| Android JVM `ProxiesScreenLogicTest`        | PASS (`4/4`, `0` failures, `0` errors)                      | Covers cancellation safety and DataStore load-key gating              |
| APK Packaging & On-Device Verification      | Not run in this session (per authorization scope)           | Recommend verifying Lockdown VPN + `protect(fd)` + PSS on S25 Edge    |

---

## 5. 后续真机验证建议（待你决定打包签名后执行）

1. **强制 TLS 校验兼容性**：用常用订阅连接并测速，确认无自签节点误杀；若个别节点需临时放行，可在「配置」页手动关闭「强制节点 TLS 证书校验」。
2. **Android 系统 Lockdown VPN 验证**：开启系统「始终开启的 VPN + 阻止未通过 VPN 的连接」，验证 `PerAppMode.OFF` 与 `BLACKLIST` 下网页、DNS 与手动订阅更新（含确认直连回退弹窗）均可正常通联且离家切网零旁路。
3. **断开态脏页复测**：按 [BENCHMARK.md](BENCHMARK.md) 命令复采 `ACTIVE -> STOPPED` 后 `Private Dirty` 指标，对比本次双轮 GC 优化收益（上一基线为 `43.4 MiB`）。
4. **物理基站抓包/行为复核**：确认 `Global` 模式下 `.cn` 域名不再产生直连 DNS 查询，关闭 `bypassLan` 后私网 / `100.64.0.0/10` 流量不再直连物理网卡，且冷启动无明文 UDP/53 引导包。
