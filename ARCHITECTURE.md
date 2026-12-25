# NeoClash (Android) 架构设计方案

## 1. 背景、设计目标与核心取舍

基于对 `KaringX/clashmi` 的源码分析，原项目面向 5 端跨平台（Flutter）并集成了内置 Web 面板（Zashboard + WebView）、商业机场面板、多端云同步及 16MB+ 内置静态 Geo/字体资产，存在明显的常驻内存冗余（180–300MB+ PSS）与后台定时唤醒耗电问题。

`NeoClash` 面向个人主力设备构建一版**极致精简、稳定、超低内存占用、超低待机耗电**的纯原生 Android 客户端：

- **目标硬件与系统基线**：
  - 主力手机：Samsung Galaxy S25 Edge（One UI 8/9，Android 15/16）
  - 辅助平板：Samsung Galaxy Tab S10+（Android 14/15/16）
  - 编译基线：仅构建 **`arm64-v8a`** 单一 ABI；**`minSdk = 34`（Android 14），`targetSdk = 35`（Android 15）**，彻底剔除 Android 13 及以下所有历史权限、通知与前台服务兼容分支。
- **家庭网络拓扑与「零驻留」自动化协同**：
  - 家庭主路由（小米 BE6500 Pro，运行 ShellCrash / Mihomo）已承担局域网透明网关分流，终端在家无需开启本地 VPN。
  - **核心架构取舍**：放弃在应用内常驻后台服务自建 Wi-Fi 轮询/监听（避免申请 `ACCESS_FINE_LOCATION` + `ACCESS_BACKGROUND_LOCATION` 高危后台定位权限、避免强迫手机常开系统定位开关、避免在家长期挂前台通知及驻留 35MB+ Go 运行时内存），直接通过 **三星系统级「模式和日常程序（Modes & Routines）」调用 NeoClash 无界面快捷操作（`App Shortcuts`）**：
    - **连入家庭 Wi-Fi**：系统 Routine 静默触发「断开代理」，`NeoVpnService` 彻底卸载 TUN 与 Go 活跃配置并调用 `stopSelf()` 退出服务，**在家期间 0 通知、0 定位权限、系统 Cached Freezer 冻结后 0 CPU 唤醒**；
    - **离开家庭 Wi-Fi**：系统 Routine 静默触发「连接代理」，通过零动画透明控制组件毫秒级拉起 `NeoVpnService` 重建 TUN，全程无主界面弹窗或闪屏。
- **技术栈**：纯原生 Kotlin（Jetpack Compose + Material 3 + Coroutines/Flow + OkHttp + DataStore） + Go 1.23+（`metacubex/mihomo` 内核，`gomobile bind` 编译 16KB 页对齐单架构 AAR）。

### 1.1 功能范围边界

| 维度     | 保留与针对性增强功能（核心必需）                                  | 明确砍掉功能（对比 clashmi 与常规客户端精简项）                |
|----------|-------------------------------------------------------------------|----------------------------------------------------------------|
| 订阅配置 | URL 订阅导入、多订阅切换、解析 `Subscription-Userinfo` 流量与到期 | 机场账号登录（SSPanel/V2Board/XBoard）、远端商业运营配置       |
| 更新策略 | 手动一键更新 + 启动连接时若距上次更新 > 24h 则后台顺带静默更新    | 引入 `WorkManager`（省去 Room/SQLite `workdb` 与后台定时唤醒） |
| 规则覆写 | 纯函数式 YAML 覆写管线（直连保障 / DNS / 测速 `lazy` 收敛 / TUN） | 内嵌 `goja` 等 JS 引擎、`ScriptCode` 死代码预留、重型代码编辑器|
| 节点控制 | 策略组选节点（持久化选择）、并发 URL-test 测速、Rule/Global/Direct| 内置 Zashboard 本地 HTTP 服务 + WebView（含 3D 地球渲染）      |
| 流量接管 | TUN 模式（`mixed`/`system`/`gvisor`）、分应用黑/白名单、QS 磁贴   | 桌面端系统代理胶水、Android TV Leanback 适配、多 ABI 打包      |
| 自动化   | One UI Routine `App Shortcuts`（连接/断开/切换）、带鉴权广播接口  | 应用内后台定位 SSID 监听、二维码相机扫描、应用内自更新         |
| 配置迁移 | 基于系统 SAF 文件选择器的单文件 JSON 配置导入/导出（零存储权限）  | iCloud / WebDAV / 局域网同步服务                               |
| 状态监控 | 严格绑定前台 `STARTED` 的实时速率、活跃连接管理、500 条环形日志   | 后台无界面时的流量/连接轮询、10.7MB `ASN.mmdb` 与全量 GeoSite  |
| 离线兜底 | 仅内置 ~280KB `Country-only-cn-private.mmdb` 防 5G 冷启动下载死锁 | 16MB+ 全量静态 Geo/字体资产、自动后台拉取全量 Geo 数据库       |

---

## 2. 总体架构设计（单进程模型与幂等生命周期）

### 2.1 单进程模型的优势与 Go 运行时真实边界

在无 Flutter Engine、无 WebView、无常驻大图缓存的纯原生 Compose 应用中，**单进程架构在运行期总内存上显著优于「主进程 + `:core` 双进程」**：

1. **省去双虚拟机基础开销**：每多拆一个 Android 进程会额外消耗一份独立的 ART 虚拟机私有内存（~15–25MB PSS）。单进程下 UI 与 `NeoVpnService` 共享进程空间，Activity 退后台后仅驻留极轻量的服务层与 Go 核心（预期 `ACTIVE` 后台总占用 **45–85MB PSS**）。
2. **零 IPC 复杂度**：省去 `AIDL` 编解码、`DeathRecipient` 断线重连及多进程并发读写 `DataStore` / `cache.db` 的文件锁竞争，Service 与 ViewModel 直接通过进程内 `StateFlow` 零拷贝同步状态。
3. **单进程必须遵守的 Go 单例约束（关键防坑准则）**：
   - JNI 动态库 `libneoclashcore.so` 一旦加载进进程便无法在进程存活期 `dlclose` 卸载；
   - `mihomo` 内部大量子系统依赖包级全局变量与 `sync.Once`（例如 `tunnel` 包在 `init()` 启动全局处理协程、`statistic.DefaultManager` 全局连接追踪器、`cachefile.Cache()` 通过 `sync.Once` 打开 `bbolt` `cache.db`）。
   - **架构铁律**：在单进程存活期间，**严禁调用 `executor.Shutdown()` 作为日常停止代理的手段**（该函数会关闭 `sync.Once` 保护的 `bbolt` 数据库句柄，导致同一进程内再次启动代理时 `store-selected` 与 Fake-IP 缓存永久失效甚至异常）。日常停止代理必须采用**「热切换至极简休眠配置（`DormantConfig`）+ 主动掐断活跃连接 + `debug.FreeOSMemory()`」**的幂等软休眠机制，确保同一进程内 `Start <-> Stop` 循环上千次也不会产生句柄损坏或协程泄漏。

### 2.2 架构分层与数据流

```text
┌────────────────────────────────────────────────────────────────────────────────────┐
│                            NeoClash Single Process (Kotlin + Go)                   │
│                                                                                    │
│  ┌──────────────────────────────────────────┐   StateFlow (进程内内存零拷贝)       │
│  │       UI Layer (MainActivity/Compose)    │ ◄─────────────────────────────────┐  │
│  │   Home | Proxies | Profiles | Monitor    │                                   │  │
│  └────────────────────┬─────────────────────┘                                   │  │
│                       │ 仅 Lifecycle.STARTED 时建立 HTTP / WS                   │  │
│                       │ (127.0.0.1:<dynamic-port> + 随机内存 Bearer Secret)     │  │
│                       ▼                                                         │  │
│  ┌──────────────────────────────────────────────────────────────────────────────┴┐ │
│  │                        System Entry & Service Layer                           │ │
│  │  - ExternalControlActivity: 承接 One UI Routine App Shortcuts (零动画透明秒退)│ │
│  │  - NeoTileService         : 系统下拉快捷设置磁贴                              │ │
│  │  - AutomationReceiver     : 本地 Token 鉴权广播接口 (ADB / Tasker 联动)       │ │
│  │  - NeoVpnService          : 状态机串行调度 + specialUse 通知 + 主从 FD 管理   │ │
│  │  - PhysicalNetworkTracker : 仅 ACTIVE 态监听底层切网并触发连接池复位          │ │
│  └──────────────────────────────────────┬────────────────────────────────────────┘ │
│                                         │ JNI (gomobile 16KB-aligned AAR)          │
│  ┌──────────────────────────────────────▼────────────────────────────────────────┐ │
│  │                          Go Core Layer (neoclashcore)                         │ │
│  │  - CoreController : InitCore / ApplyTunConfig / SuspendCore / ResetNetwork    │ │
│  │  - ConfigPatcher  : yaml.v3 纯函数覆写管线 (Runtime / LazyGroup / DNS / Rule) │ │
│  │  - Mihomo Engine  : sing-tun (mixed/system/gvisor) + .mrs RuleSet + REST API  │ │
│  └───────────────────────────────────────────────────────────────────────────────┘ │
└────────────────────────────────────────────────────────────────────────────────────┘
```

### 2.3 核心运行状态机与并发串行化

为彻底防止「One UI Routine 自动触发、用户点击磁贴、主页手动开关」在极短时间内并发交错导致 `VpnService.establish()` 与 Go `ApplyConfig` 状态撕裂，所有生命周期指令统一收敛至 `CoreController` 的单协程互斥锁（`Mutex`）中串行流转：

```text
             CONNECT 指令 (UI / QS 磁贴 / One UI Routine)
       ┌──────────────────────────────────────────────────────┐
       │                                                      ▼
 ┌───────────┐                                         ┌────────────┐
 │  STOPPED  │ ◄────── 启动失败 (回滚 FD + 告警通知) ──│  STARTING  │
 └───────────┘                                         └──────┬─────┘
       ▲                                                      │ establish() 成功
       │                                                      │ + ApplyTunConfig 成功
       │ SuspendCore 完成                                     ▼
 ┌───────────┐                                         ┌────────────┐
 │ STOPPING  │ ◄───────────────────────────────────────│   ACTIVE   │
 └───────────┘   DISCONNECT 指令 / 系统 onRevoke 抢占  └──────┬─────┘
                                                              │
                                                              │ RELOAD 指令
                                                              │ - 仅规则/订阅变更 -> dup 新子 FD 热重载
                                                              │ - 内核级参数变更  -> 重建 establish() 后重载
                                                              └──────► (保持 ACTIVE)
```

**状态幂等与防崩溃短路规则**：

1. **`STOPPED`（彻底停止态）**：
   - 无前台服务通知、主 `masterTunPfd` 已关闭（状态栏无 VPN 钥匙）、`PhysicalNetworkTracker` 已注销、Go 核心处于 `DormantConfig` 零监听状态并已执行 `debug.FreeOSMemory()`，服务已执行 `stopSelf()`，交由 Android 15/16 Cached Apps Freezer 冻结进程（0 CPU 占用）。
   - **关键短路规则**：当处于 `STOPPED` 状态且外部（如回家触发 Routine `DISCONNECT`）发来停止指令时，入口层读取内存 `StateFlow` 判定已是 `STOPPED`，**必须直接静默返回（No-op），绝对禁止调用 `startForegroundService()`**——否则拉起服务后不执行 `startForeground()` 会在 5 秒后直接触发系统 `ForegroundServiceDidNotStartInTimeException` 崩溃。
2. **`STARTING`（启动过渡态）**：
   - `NeoVpnService.onStartCommand()` **首行同步调用 `startForeground(..., FOREGROUND_SERVICE_TYPE_SPECIAL_USE)`** 完成系统前台服务履约，随后切入 `Dispatchers.IO` 协程异步执行 `BuildConfig` -> `VpnService.Builder.establish()` -> `ApplyTunConfig`，彻底杜绝大配置文件解析阻塞主线程超过 5 秒引发 ANR 或前台启动超时异常。
   - 过渡期间若收到重复 `CONNECT` 指令，直接忽略。
3. **`ACTIVE`（代理运行态）**：
   - 持有前台服务通知、主 `masterTunPfd` 与 Go 子 `tunFd` 均处于打开态、`PhysicalNetworkTracker` 监听底层物理网络切换。
   - 此时若收到重复 `CONNECT` 指令，直接忽略（No-op）；若距离上次订阅更新已超过 24 小时且当前网络可用，后台低优协程顺带静默执行一次订阅拉取与平滑热重载。
4. **`STOPPING`（停止过渡态）**：
   - 按严格顺序执行：注销 `PhysicalNetworkTracker` -> Go `SuspendCore()`（卸载 TUN 监听器并关闭 Go 侧子 FD、掐断所有活跃代理连接、归还物理内存页） -> Kotlin 关闭主 `masterTunPfd` -> `stopForeground(STOP_FOREGROUND_REMOVE)` -> `stopSelf()` -> 状态置为 `STOPPED`。
   - 当用户在系统设置中开启了其他 VPN 应用导致系统回调 `VpnService.onRevoke()` 时，同样走此标准 `STOPPING` 链路优雅回收资源。

---

## 3. 关键底层机制与深度防坑设计

### 3.1 `tunFd`「主从 `dup` 单一所有权」协议（彻底杜绝 `EBADF` 与 Double-Close）

在 Linux / Android 多线程进程中，文件描述符（FD）整数编号一旦关闭便会被新创建的网络 Socket 瞬间复用。同时，`mihomo` 的 `executor.ApplyConfig()` 在每次热重载或切换配置时，内部都会销毁旧 TUN Listener 并调用系统 `close(oldFd)`。

若简单将 `establish()` 获得的原始 FD 传给 Go，热重载时旧 FD 被 Go 关闭会导致新 Listener 报 `EBADF (bad file descriptor)`；若 Kotlin 与 Go 双方同时持有同一 FD 编号并各自关闭，则会触发致命的 Double-Close（误关其他协程刚创建的 TCP/UDP Socket 引发随机崩溃）。

**NeoClash 强制执行以下「主从 `dup` 严格单一所有权」生命周期协议**：

```text
Kotlin (NeoVpnService)                              Go (neoclashcore / sing-tun)
──────────────────────                              ────────────────────────────
1. masterPfd = builder.establish()
   (内核 tun0 引用计数 = 1, 归 Kotlin 独占)

2. childFd = ParcelFileDescriptor
               .dup(masterPfd.fileDescriptor)
               .detachFd()
   (内核 tun0 引用计数 = 2, childFd 移交 Go) ─────► 3. ApplyTunConfig(yamlPath, childFd)
                                                       - 若配置解析失败: Go 兜底 unix.Close(childFd)
                                                       - 若启动成功: sing-tun 接管 childFd

4. [平滑热重载订阅/规则, 不重建 establish()]
   newChildFd = dup(masterPfd).detachFd()
   (内核 tun0 引用计数 = 3)                  ─────► 5. ApplyTunConfig(newYamlPath, newChildFd)
                                                       - mihomo 先关旧 childFd (计数 3 -> 2, tun0 不断!)
                                                       - mihomo 绑定 newChildFd (全程零丢包无缝切换)

6. [停止服务进入 STOPPING]
   先调 Go SuspendCore()                     ─────► 7. ApplyConfig(DormantConfig) (tun.enable: false)
                                                       - mihomo 关闭当前 newChildFd (计数 2 -> 1)
8. masterPfd.close(); masterPfd = null
   (内核 tun0 引用计数 1 -> 0, 系统立即销毁 tun0 并移除状态栏 VPN 钥匙图标)
```

**内核参数变更判定**：
- 当仅变更「订阅源、节点选择、代理模式、自定义分流规则、上游 DoH」时，走步骤 4–5 **免重建热重载**；
- 当变更「`tun.mtu`、IPv6 开关、Fake-IP 网段、分应用代理黑/白名单」时，因这些参数由 Android `netd` 在 `establish()` 时固化在内核中，必须先执行一次新的 `builder.establish()` 替换 `masterPfd`（旧 `masterPfd` 待 Go 切换完成后关闭），再向 Go 注入新 `dup` 出的子 FD。

### 3.2 TUN 防回环、Netlink 权限规避与物理切网快速收敛

1. **Lockdown VPN 兼容的 `VpnService.protect(fd)` 出站保护（替代旧版 `addDisallowedApplication(packageName)`）**：
   - 在 Go 核心侧通过 `mihomo/component/dialer.DefaultSocketHook` 挂载导出的 `SocketProtector` 接口：除字面回环地址（`127.0.0.0/8`、`::1`）外，所有出站 TCP/UDP/ICMP Socket（含 `""` / `:0` / `0.0.0.0:0` / `[::]:0` 等未指定源地址 UDP `PacketConn`）在建连前统一回调 `VpnService.protect(fd)`（失败即 fail-closed 拦截）。
   - `PerAppMode.OFF` 与 `BLACKLIST` 模式下**不再**调用 `builder.addDisallowedApplication(packageName)`，从而完整兼容 Android 系统级「始终开启的 VPN + 阻止未通过 VPN 的连接（Lockdown VPN）」零泄漏模式，避免自身出站 Socket 被 `netd` 阻断；`WHITELIST` 模式下仍强制过滤掉自身包名。
   - **应用自身网络请求路由**：Kotlin 层的 `ProfileRepository`（拉取订阅）按当前状态动态路由：
     - `ACTIVE` 态下优先通过带鉴权的 `127.0.0.1:<mixed-port>` 代理通道请求；
     - **防基站探测约束**：连接顺带触发的后台静默更新（`autoUpdateOnConnect`）**严禁**回退物理网直连（失败即中止，防止伪基站故意阻断节点诱发直连暴露订阅域名明文 DNS 与 TLS SNI）；
     - 仅在用户**手动**添加/更新订阅且代理失败时，弹窗提示直连会向当前基站/Wi-Fi 暴露订阅域名 DNS/SNI（路径与内容仍受 HTTPS 加密保护）；经用户明确确认后，使用先 `socket.bind(null)` 再调 `VpnService.protect(socket)` 的定制 `SocketFactory` 与物理网卡 `Network.getAllByName` 直连重试一次。
2. **Android 11+ Netlink SELinux 权限拦截规避**：
   - Android 11（API 30）起，SELinux 禁止第三方非特权应用在 Netlink Route Socket 上发送 `RTM_GETLINK`，Go 标准库 `net.Interfaces()` 及 `sing-tun` 默认网卡监控会直接报 `route ip+net: netlinkrib: permission denied` 导致启动失败。
   - **硬性约束**：`ConfigPatcher` 必须在生成的最终运行时配置中**无条件强制覆写 `tun.auto-route: false` 与 `tun.auto-detect-interface: false`**。TUN 路由与系统 DNS 注入完全由 Kotlin `VpnService.Builder` 托管：
     - **显式注入虚拟 TUN DNS**：必须调用 `builder.addDnsServer("198.18.0.2")`（与 `tun.inet4-address` `198.18.0.1/30` 同网段），确保 Android 系统 `DnsResolver` 将全局 DNS 查询送入 `tun0` 触发 `mihomo` `dns-hijack` 与 `fake-ip`（否则系统会绕过隧道直连运营商 DNS 导致污染与泄露）；同时检测 `LinkProperties.isPrivateDnsActive`，若用户开启了系统级「私人 DNS（DoT 853 端口）」则在主页提示其会绕过 Fake-IP 分流。
     - **利用 API 33+ 原生 `excludeRoute` 旁路局域网与组播**：得益于 `minSdk = 34`，无需像旧客户端那样将 `0.0.0.0/0` 拆成几十条碎片 CIDR，直接 `addRoute("0.0.0.0", 0)` 后调用原生 `builder.excludeRoute(IpPrefix)` 排除组播（`224.0.0.0/4`，保障局域网无线投屏 / mDNS / PairDrop 零开销直通）及私有局域网段（支持设置页一键开关局域网绕过；注意不可传入 `127.0.0.0/8`、`::1/128` 等回环网段，系统默认不代理回环且 `VpnService.check()` 会以 `Bad address` 拒绝）。
3. **物理网络跟踪与切网「防假死」连接复位（`PhysicalNetworkTracker`）**：
   - 仅在 `ACTIVE` 期间通过 `ConnectivityManager.registerNetworkCallback` 监听 `NET_CAPABILITY_INTERNET` + `NET_CAPABILITY_NOT_VPN` 物理网络。
   - 维护活跃物理网络表，选出当前具备 `NET_CAPABILITY_VALIDATED` 的主物理网络（Wi-Fi 优先于蜂窝数据）。当主物理网络句柄 `Network` 发生切换（如走出家门/电梯 Wi-Fi 断线切至 5G）或物理网络 IPv4/IPv6 双栈能力变化时，依次执行：
     1. 调用 `VpnService.setUnderlyingNetworks(arrayOf(activePhysicalNetwork))`，告知 Android 系统正确的底层计费属性与 MTU 传播；
     2. 若开启「系统 DNS 辅助」，从新网络的 `LinkProperties.dnsServers` 提取纯 IP 列表平滑更新；
     3. **立即调用 Go `ResetConnections()`**：由于自身排除了 TUN，已建立的代理长连接（特别是 Hysteria2 / TUIC / WireGuard 等 UDP/QUIC 会话）仍绑定在已失效的旧网卡源 IP 上等待漫长超时；主动关闭旧连接池并清空 DNS 缓存可让新请求毫秒级在 5G 网卡上重连，彻底消除切网后 10–30 秒的「有信号但断网假死」。

### 3.3 Android 14/15/16 前台服务合规与 One UI 零闪烁自动化

1. **采用 `specialUse` 替代高风险的 `systemExempted`**：
   - 在 `targetSdk = 35` 下，`FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED` 受限于严格的 `AppOps`（如 `OP_ACTIVATE_VPN` 激活态）校验，在授权边界或槽位切换瞬间极易抛出 `ForegroundServiceTypeNotAllowedException`。
   - 作为不上架 Google Play 的自用侧载应用，统一使用无运行时长上限且无苛刻前置状态校验的 **`specialUse`** 前台服务类型：
     ```xml
     <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
     <uses-permission android:name="android.permission.FOREGROUND_SERVICE_SPECIAL_USE" />

     <service
         android:name=".service.NeoVpnService"
         android:permission="android.permission.BIND_VPN_SERVICE"
         android:foregroundServiceType="specialUse"
         android:exported="true">
         <property
             android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"
             android:value="vpn" />
         <intent-filter>
             <action android:name="android.net.VpnService" />
         </intent-filter>
     </service>
     ```
   - *注*：`android:exported="true"` 确保三星系统「设置 -> 连接 -> 更多连接设置 -> VPN（含始终开启的 VPN）」能正常扫描识别本服务；而 `android:permission="android.permission.BIND_VPN_SERVICE"` 属于系统签名级（`signature`）权限，任何第三方普通应用均无法获取该权限，系统内核会直接拦截一切非系统进程的外部绑定或启动请求。
2. **One UI「模式和日常程序（Modes & Routines）」无界面快捷集成（`ExternalControlActivity`）**：
   - 三星系统自带 Modes & Routines 不支持向第三方应用发送自定义广播，仅支持触发应用的 **App Shortcuts（打开应用或执行应用操作）**。
   - **为什么不用 `@android:style/Theme.NoDisplay`**：Android 14/15 对 `Theme.NoDisplay` 施加了严格约束（无真实可视窗口 Token 可能导致冷启动后台拉起 FGS 豁免判定失效，且稍有延迟未在 `onResume` 完成前 `finish()` 即抛 `IllegalStateException`）。
   - **零闪烁透明控制 Activity 规范**：
     - 使用自定义零动画全透明主题 `Theme.NeoClash.TransparentControl`（`windowIsTranslucent = true`、`windowBackground = @android:color/transparent`、`windowAnimationStyle = @null`、`windowContentOverlay = @null`、`backgroundDimEnabled = false`）；
     - Manifest 声明：**`android:exported="false"`**、`android:excludeFromRecents="true"`、`android:taskAffinity=""`、`android:launchMode="singleInstance"`、`android:showWhenLocked="true"`、`android:turnScreenOn="false"`（One UI 桌面与系统 Modes & Routines 均通过系统特权服务 `LauncherApps.startShortcut()` 触发快捷操作，可合法穿透 `exported="false"` 启动目标 Activity，同时 **100% 阻断手机上其他第三方应用通过 `startActivity` 越权恶意启停你的 VPN**；锁屏属性确保在后台静默派发且不点亮屏幕、不留最近任务残影）；
     - **纯静态 `shortcuts.xml` 注册快捷方式**：统一包名 `com.neoclash` 下仅使用 `res/xml/shortcuts.xml` 静态声明（`vpn_connect` / `vpn_disconnect` / `vpn_toggle`），在 APK 安装瞬间即由系统注册为不可变快捷方式且零启动开销（切勿再对同名 ID 调用 `ShortcutManagerCompat.setDynamicShortcuts`，否则 Android `ShortcutService` 会抛出 `Manifest shortcut ID=... may not be manipulated via APIs`）；
     - **`onCreate()` 极速同步决策流（全程 < 5ms）**：
       1. 若动作为 `DISCONNECT`（或 `TOGGLE` 且当前为 `ACTIVE`）：若当前状态已是 `STOPPED` / `STOPPING` 则直接 `finish()`；否则向运行中的 `NeoVpnService` 发送停止指令并 `finish()`；
       2. 若动作为 `CONNECT`（或 `TOGGLE` 且当前为 `STOPPED`）：检查 `VpnService.prepare(this) != null`（首次未授系统 VPN 权限）或本地无任何订阅配置——若是则跳转 `MainActivity` 提示用户初始化；若已就绪且当前非 `ACTIVE` / `STARTING`，立即调用 `ContextCompat.startForegroundService()` 并执行 `finish()` + 关闭过渡动画（API 34+ `overrideActivityTransition(OVERRIDE_TRANSITION_OPEN/CLOSE, 0, 0)`）。
   - **电池「不受限制」保底豁免**：在主页首次配置引导中检测 `!PowerManager.isIgnoringBatteryOptimizations(packageName)`，提供一键跳转授权（`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`）。在 Android 12–16 官方规范中，用户授予电池不受限制豁免的应用享有**永久后台启动前台服务豁免权**，与透明 `ExternalControlActivity` 构成双重保险，同时防止 One UI 深度休眠冻结运行中的 `NeoVpnService`。

### 3.4 DNS 引导收敛、280KB 极简 Geo 基线与外部规则集防死锁

1. **解决 Android 无 `/etc/resolv.conf` 与 DNS 泄漏/并发泛滥问题**：
   - Android 不存在 `/etc/resolv.conf`，Go 原生解析器直连 `"system"` 会回退请求 `127.0.0.1:53` 超时失败。
   - `ConfigPatcher` 默认将 `dns.default-nameserver`（仅用于解析加密 DoH 域名与代理节点域名的引导 DNS）替换为**纯 IP 加密 DoH**（`https://223.5.5.5/dns-query`、`https://1.12.12.12/dns-query`），彻底消除冷启动引导阶段的明文 UDP/53 查询，并清理任何订阅自带的不受信引导 IP 或 `"system"` 字符串；`appendSystemDns` 默认**关闭**（仅在用户显式开启时追加物理网络公网纯 IP DNS，且切网后触发热重载更新）。
   - 摒弃动辄 15 个上游同时并发竞速的做法，默认收敛为 **2 个国内 DoH**（`https://dns.alidns.com/dns-query`、`https://doh.pub/dns-query`，用于 `proxy-server-nameserver` / `direct-nameserver` 及 `Rule` 模式下 `+.cn` / 局域网策略）与 **2 个海外 DoH**（Cloudflare / Google，按 `MATCH` 选出的主出口组或 `#GLOBAL` 走代理）；`enableDnsOverride` 开启时**整体新建替换 `nameserver-policy`** 并剥离 `fallback`、`fallback-filter`、`edns-client-subnet`、`proxy-server-nameserver-policy`、`direct-nameserver-follow-policy`、`fake-ip-filter-mode`。
   - 在线切换 `Rule / Global / Direct` 模式时走免重建 `dup(masterTunPfd)` 热重载：**`Global` 模式下强制绑定 `#GLOBAL` 且删除全部 `nameserver-policy`**，确保无任何 `.cn` 或局域网域名绕过全局隧道直连解析。
   - 开启 `enhanced-mode: fake-ip` + `cache-algorithm: arc`，内置精简 `fake-ip-filter`，并同时强制启用干净的 `sniffer`（HTTP `80/8080-8880`、TLS/QUIC `443/8443`，`parse-pure-ip: true`、`override-destination: true`），防止 HTTPDNS 或内置异步 DoH 纯 IP 连接绕过域名规则。
2. **280KB 极简 `Country.mmdb` 消除户外 5G 冷启动死锁**：
   - **死锁隐患分析**：几乎所有机场订阅末尾都包含 `GEOIP,CN,DIRECT`。若 APK 完全不内置 `Country.mmdb`，用户在户外 5G 网络下首次启动或清缓存重连时，`mihomo` 会在代理节点尚未初始化前走物理网络直连 GitHub 同步下载全量 Geo 数据库，导致直接卡死超时、VPN 无法启动！
   - **极简解法**：不内置 10.7MB `ASN.mmdb` 与 10MB+ `geosite.dat`，仅在 APK `assets/` 内置裁剪版 **`Country-only-cn-private.mmdb`（~280KB）**；配置层无条件强制写入 **`geodata-mode: false`、`geo-auto-update: false`** 并剥离 `geox-url` / `geo-update-interval`，同时在本地缺失对应数据库时自动剥离 `rules` / `sub-rules` 中的 `GEOSITE,*` 与 `IP-ASN,*` 规则（关闭 DNS 覆写时亦会清理 `nameserver-policy` / `proxy-server-nameserver-policy` 中的 `geosite:*` 与 `fallback-filter.geosite`）。
3. **外部 `rule-providers` / `proxy-providers` 安全与格式优选**：
   - 自定义分流规则优先采用 `mihomo` 原生 **`.mrs`（Mihomo Rule Set）二进制格式**。
   - 所有 `type: http` 的 `proxy-providers` / `rule-providers` URL 及 `rule_provider_mirror` 均强制校验 **`https://`**（拦截 `http://` 明文下载被基站篡改），且 `path` 统一重写哈希隔离至 `./providers/` 下。
   - 针对 `type: http` 的 `rule-providers`，若缺失 `proxy` 字段则自动绑定至基于 `MATCH/FINAL` 优先选取的主代理组（跳过纯 `DIRECT`/`REJECT` 广告拦截组与 `hidden: true` 组）；对 `proxy-providers` 则在 `enforceTlsVerify = true` 时强制注入 `override: { skip-cert-verify: false }` 并剥离 `override-expr`。

### 3.5 Go Runtime 内存调优与「反基带唤醒」省电基线

| 调优项               | NeoClash 强制基线值                | 底层原因与省电/省内存收益                                                        |
|----------------------|------------------------------------|----------------------------------------------------------------------------------|
| `GOGC`               | `50`                               | 比默认 `100` 更积极回收短生命周期连接缓冲区，压低常驻 Go Heap 体积               |
| `GOMEMLIMIT`         | `180MiB`                           | 软内存上限防泄漏；避免设过低（如 64MiB）在解析规则集峰值时引发连续 GC 跑满 CPU   |
| `geodata-loader`     | `memconservative`                  | 强制使用低内存驻留模式加载 Geo 结构                                              |
| 物理页主动归还       | `debug.FreeOSMemory()`             | App 异步防抖（3s）回收；`SuspendCore()` 双轮 GC + 60ms 窗口释放脏页              |
| `find-process-mode`  | `off`                              | 分应用路由已由内核 `VpnService` UID 规则完成，关闭按包反查 UID 消除高并发 CPU 刺 |
| **自动测速懒加载**   | **强制 `lazy: true`**              | **头号省电项**：无实际流量命中该策略组/Provider 时绝不后台测速，熄屏 0 基带唤醒  |
| **自动测速最小间隔** | **强制钳制 `interval >= 1800` 秒** | 拦截机场订阅默认的 `300s`（5 分钟）高频测速，防止待机频繁拉起 5G Radio Tail      |
| `tun.stack`          | `mixed`（可选 `system` / `gvisor`）| TCP 走轻量 `system` 栈、UDP 走 `gvisor`，兼顾高吞吐与 QUIC/UDP 转发稳定性        |
| `tun.mtu`            | `1500`（可选 `9000`）              | 默认 `1500` 确保 Hysteria2 / QUIC 等 UDP 协议无分片丢包；留 `9000` 供实测切换    |
| TUN IPv6 动态对齐    | 跟随物理网络或手动开关             | 当底层物理网络无全局 IPv6 时自动在 `establish()` 关闭 IPv6，消除连接超时回退耗电 |
| `PARTIAL_WAKE_LOCK`  | **绝不持有**                       | 熄屏允许 CPU 进入深度 Doze 休眠，仅由网卡真实数据包硬件中断按需唤醒              |
| WebSocket 监控流     | 严格绑定页面 `Lifecycle.STARTED`   | 锁屏、切走 Tab 或退后台毫秒级断开 `/traffic`、`/connections`、`/logs` 采集推送   |
| `/connections` 节流  | 客户端 `1000ms` 采样合并           | 防止数百条活跃连接时高频 JSON 反序列化与 Compose LazyColumn 重排引发前台发热     |
| 分应用图标缓存       | 页面级 `LruCache(maxSize = 60)`    | 仅在打开分应用设置页时懒加载可见小尺寸缩略图，退出页面立即清空，省下 30–50MB     |

### 3.6 纯函数式配置覆写管线（`ConfigPatcher`）

砍掉一期用不到的 JS 虚拟机与空洞接口抽象，在 Go 侧直接复用 `mihomo` 依赖树中的 `gopkg.in/yaml.v3` 操作 `*yaml.Node` AST（保留原始节点顺序且无需反序列化全部未知协议字段）：

```go
// OverrideOptions 由 Kotlin DataStore 序列化为 JSON 传入 Go StageConfig / BuildConfig
type OverrideOptions struct {
    ControllerPort       int      `json:"controller_port"`
    ControllerSecret     string   `json:"controller_secret"`
    ProxySecret          string   `json:"proxy_secret,omitempty"`
    MixedPort            int      `json:"mixed_port"`
    Mode                 string   `json:"mode"` // "rule" | "global" | "direct"
    TunStack             string   `json:"tun_stack"`
    TunMtu               int      `json:"tun_mtu"`
    EnableIpv6           bool     `json:"enable_ipv6"`
    BypassLan            *bool    `json:"bypass_lan,omitempty"`
    EnableDnsOverride    bool     `json:"enable_dns_override"`
    SystemDnsServers     []string `json:"system_dns_servers"`
    CustomDomesticDirect bool     `json:"custom_domestic_direct"`
    PrependRules         []string `json:"prepend_rules"`
    MinTestIntervalSec   int      `json:"min_test_interval_sec"` // 默认 1800
    RuleProviderMirror   string   `json:"rule_provider_mirror"`  // 可选 https:// GitHub 加速前缀
    UnifiedDelay         bool     `json:"unified_delay"`
    AllowGeoSite         bool     `json:"allow_geosite,omitempty"`
    AllowASN             bool     `json:"allow_asn,omitempty"`
    AllowInsecureTls     bool     `json:"allow_insecure_tls,omitempty"` // 默认 enforceTlsVerify=true 即 false
}
```

解析入口 `parseRootMapping` 会先执行 **YAML 锚点/别名展开、`<<` 合并键摊平与重复键去重**（带 `maxDepth=64` 与循环引用拒绝），杜绝锚点继承或重复键绕过安全清洗。随后 `StageConfig`（纯内存交接，零 `runtime.yaml` 磁盘读写）按固定顺序串行执行 4 个变换步骤并调用 `executor.ParseWithBytes()` 预校验：

1. **`enforceCoreRuntime(doc, opts)`**：
   - 强制写入 `mixed-port`、`allow-lan: false`、`bind-address: 127.0.0.1`、`mode`、`ipv6`、`unified-delay`、`find-process-mode: off`、`geodata-mode: false`、`geodata-loader: memconservative`、`geo-auto-update: false`、`profile.store-selected: true`、`profile.store-fake-ip: false`；
   - 循环删除全部同名危险键（含 `hosts`、`tls`、`listeners`、`tunnels`、`geox-url`、`geo-update-interval`、`external-controller-*`、`secret`、`external-ui*`、`inbound-tfo`/`inbound-mptcp`、`routing-mark`、`interface-name`）；
   - 强制写入受控 `tun` 块（剔除静态 `file-descriptor`、`device`、`include/exclude-package`、`include/exclude-uid`、`route-address-set`、`auto-redirect`）并整体替换干净的 `sniffer` 块（HTTP/TLS/QUIC，`parse-pure-ip: true`、`override-destination: true`）。
2. **`enforceBatteryAndProviders(doc, opts)`**：
   - 清理内联 `proxies` 的 `interface-name`/`routing-mark`，并在 `enforceTlsVerify = true`（`AllowInsecureTls = false`）时强写 `skip-cert-verify: false`；
   - 钳制 `url-test` / `fallback` / `load-balance` 与 `health-check` 的 `lazy: true` 与 `interval >= 1800`；
   - 优先从 `rules` 末尾 `MATCH`/`FINAL` 选取非纯 `DIRECT`/`REJECT` 的主代理组（避免误选前置广告拦截组）；
   - 对 `proxy-providers` 与 `rule-providers` 强制隔离 `path` 至 `./providers/`，拦截一切非 `https://` URL 与镜像前缀；`proxy-providers` 强制注入 `override.skip-cert-verify: false` 并剥离 `override-expr`，`rule-providers` 缺失 `proxy` 时自动绑定主代理组。
3. **`applyDnsOverride(doc, opts, primaryGroup)`**：
   - `EnableDnsOverride = true` 时弃用订阅自带 `default-nameserver`，采用纯 IP DoH `https://223.5.5.5/dns-query` 与 `https://1.12.12.12/dns-query`（仅在显式开启 `appendSystemDns` 时追加公网系统 DNS），并删除 `fallback`、`fallback-filter`、`edns-client-subnet`、`proxy-server-nameserver-policy`、`direct-nameserver-follow-policy`、`fake-ip-filter-mode`；
   - `Global` 模式绑定 `#GLOBAL` 且删除 `nameserver-policy`；`Rule` 模式整体新建替换 `nameserver-policy`（仅在对应开关开启时写入 `+.cn` 与局域网/NTP 策略），支持组名含 `#` 经 URL fragment 编码透传。
4. **`applyCustomRules(doc, opts)`**：
   - 在 `rules` 与 `sub-rules` 中剥离本地缺失数据库时的 `GEOSITE,*` 与 `IP-ASN,*`；
   - 将 `PrependRules` 与 IPv6 快速 `REJECT`（关闭 IPv6 时）置顶；若 `bypass_lan = false`，**仅**保留 `127.0.0.0/8` 回环 `DIRECT`，并剔除订阅自带的 RFC1918 / CGNAT (`100.64.0.0/10`) / 链路本地 / ULA / 组播 `,DIRECT` 规则，真正将流量收敛进隧道策略。

---

## 4. Go 编译规范、跨语言接口与本地控制面安全

### 4.1 Windows PowerShell 编译规范（`core/scripts/build_aar.ps1`）

面向 S25 Edge（Android 15/16 `arm64-v8a`）与 Go 1.23+ 工具链，编译脚本必须满足以下 3 项硬性参数，缺一不可：

1. **启用 `gVisor` 与非 Root Android 内嵌标签（`-tags "with_gvisor,cmfa"`）**：
   - `with_gvisor`：保留 `gVisor` 用户态协议栈，支持 `tun.stack: mixed` / `gvisor`；
   - `cmfa`：启用 `mihomo` 官方针对 Android 非 Root 内嵌客户端的条件编译路径——跳过读取 `/data/system/packages.xml`（避免普通 App `permission denied` 导致 TUN 监听静默失败与 FD 泄漏）、禁用依赖 Netlink 的 UDP 回环检测器，并默认开启 `route.SetEmbedMode(true)`。
2. **放行 Go 1.23+ 内部符号链接检查（`-ldflags="-checklinkname=0 -s -w"`）**：`mihomo` 及其底层网络库使用了 `//go:linkname` 访问运行时内部函数，Go 1.23+ 必须显式传入 `-checklinkname=0`，同时用 `-s -w` 剥离符号表减小 `.so` 体积。
3. **Android 15/16 16KB 内存页 ELF 对齐（`max-page-size=16384`）**：使用 **Android NDK r27+**，通过 `CGO_LDFLAGS` 向 Clang 链接器注入 16KB 页对齐标志，并在产物生成后用 `llvm-readelf` 自动校验 `LOAD` 段对齐值为 `0x4000`（16384），防止在 16KB 内核页设备上 `dlopen` 崩溃：

```powershell
$env:CGO_ENABLED = "1"
$env:CGO_LDFLAGS = "-O2 -s -w -Wl,-z,max-page-size=16384"

gomobile bind `
  -v `
  -target=android/arm64 `
  -androidapi 34 `
  -tags "with_gvisor,cmfa" `
  -trimpath `
  -ldflags="-checklinkname=0 -s -w -buildid=" `
  -o "../app/libs/neoclash-core.aar" `
  ./neoclashcore
```

### 4.2 Go 导出接口契约（`package neoclashcore`）

`gomobile` 对导出类型有限制（仅支持基本类型、`string`、`[]byte`、简单 `interface`/`struct` 及 `error`），边界保持极简内聚：

| Go 导出方法签名                                                    | 职责与异常契约说明                                                                        |
|--------------------------------------------------------------------|-------------------------------------------------------------------------------------------|
| `InitCore(homeDir string, memLimitMB int64) error`                 | 进程级幂等初始化（`sync.Once`）：设 `constant.SetHomeDir`、`GOGC=50`、`GOMEMLIMIT`        |
| `SetSocketProtector(p SocketProtector)`                            | 注册/清理 Android `VpnService.protect(fd)` 回调（豁免字面回环地址，保护出站 TCP/UDP/ICMP） |
| `StageConfig(basePath, overrideJson string) (int64, error)`        | 纯内存执行 YAML 展开与 4 步覆写 + `ParseWithBytes` 预校验，零磁盘中转返回单调 `stageId`    |
| `ApplyStagedTunConfig(stageId int64, detachedFd int) (int, error)` | 按 `stageId` 消费内存配置并应用 TUN/控制面/回环 `mixed-port` 自愈；失败必关 FD 并复位状态 |
| `ValidateConfigContent(rawYaml, overrideJson string) error`        | 校验远端/导入订阅 YAML 语法（不改动会话密钥或暂存状态），防止损坏本地可用配置              |
| `GetActiveMixedPort() int`                                         | 返回 `mihomo` 实际监听的本机回环 `mixed-port`（未启动返回 `0`）                            |
| `BuildConfig(basePath, outPath, overrideJson string) error`        | 保留的落盘覆写与校验入口（主要供离线测试与兼容调用）                                       |
| `ApplyTunConfig(yamlPath string, detachedFd int) (int, error)`     | 从文件加载并应用配置与 TUN FD；TUN 启动失败时同步重置 `running`/`controllerActive`         |
| `SuspendCore() error`                                              | 复位状态并切至 `DormantYAML`，执行双轮 GC + 60ms finalizer 窗口后归还脏页                 |
| `ResetConnections()`                                               | 持 `coreMu` 锁并确认运行态后关闭活跃连接并清空 `resolver` DNS 缓存                         |
| `FreeMemory()`                                                     | 供 Kotlin `NeoClashApp.onTrimMemory()` 异步防抖回调：触发 `runtime.GC()` + `FreeOSMemory`  |
| `IsRunning() bool`                                                 | 返回当前是否处于活跃 TUN 代理态（非 `Dormant` 态）                                        |

### 4.3 本地控制面 API 通信与安全隔离（`MihomoApiClient`）

策略组列表拉取、节点切换、单组/单节点 URL-test 测速、模式热切换、实时速率/连接/日志流直接复用 `mihomo` 标准 RESTful / WebSocket 接口，避免编写冗余易碎的 JNI JSON 胶水代码，但**必须执行严格的本机安全隔离**：

1. **防止本机跨应用端口劫持**：
   - Android 上所有拥有 `INTERNET` 权限的普通第三方 App 均可访问 `127.0.0.1` 回环接口。若固定监听 `127.0.0.1:9090` 且无鉴权，手机上任何其他 App 都能静默篡改你的代理规则、读取你的活跃连接域名记录或获取节点信息！
   - **安全方案**：每次进程启动时由 Kotlin `SecureRandom` 生成 **32 字节（256-bit）高熵随机 Bearer Secret**（仅存于当前进程内存，不落盘持久化）；由 Go `hub/route` 绑定 `127.0.0.1:0`（或固定重试空闲高位回环端口，热重载时保持同一 `route` 实例免重启防 `EADDRINUSE`，`SuspendCore()` 时传空地址彻底关闭监听释放端口）并将实际绑定端口返回给 Kotlin，`MihomoApiClient` 全请求携带 `Authorization: Bearer <secret>`。
2. **生命周期严格绑定的流式订阅**：
   - `/traffic`（仅 `Home` 页处于 `Lifecycle.State.STARTED` 时建立 WebSocket）；
   - `/connections`（仅 `Monitor - 连接` 子页处于 `STARTED` 时建立 WebSocket，客户端以 `1000ms` 窗口丢弃中间帧后再更新 UI 状态）；
   - `/logs?level=<level>`（仅 `Monitor - 日志` 子页处于 `STARTED` 时建立 WebSocket，写入容量固定为 **500 条** 的 `ArrayDeque` 环形缓冲，超出即淘汰队首，长开绝不涨内存）。

---

## 5. 功能模块、UI 规划与系统集成

### 5.1 极简 4-Tab 界面（Jetpack Compose + Material 3）

遵循原生 Material You 动态取色（深色模式友好，适配 S25 Edge AMOLED 省电）：

1. **主页（Home）**：
   - 核心连接大开关卡片（明确展示 `已停止` / `启动中...` / `运行中` / `停止中...` 状态及当前运行时长）；
   - 全局代理模式分段按钮（`Rule` / `Global` / `Direct`，运行中点击直接调 `PATCH /configs` 秒切并同步持久化至 `DataStore`）；
   - **当前订阅与流量概览卡片**：快捷切换激活订阅，直接展示由上次拉取订阅解析出的**已用流量（上行 + 下行）/ 总配额进度条、剩余流量 GB 数及套餐到期时间**（附「立即更新订阅」快捷图标）；
   - 实时上下行速率仪表（仅主页前台可见时跳动，退后台零开销）。
2. **节点（Proxies）**：
   - 顶部横向策略组标签栏（自动隐藏 `hidden: true` 的内部辅助组）；
   - 双列/单列紧凑节点卡片（展示节点名称、协议标签如 `VLESS` / `Hysteria2` / `Trojan`、按延迟着色徽标）；
   - 右下角 FAB 一键并发延迟测速（调用 `GET /group/{name}/delay?url=https://www.gstatic.com/generate_204&timeout=5000`）。
3. **配置（Profiles & Settings）**：
   - **订阅管理**：新增/编辑/删除订阅（名称、订阅 URL、User-Agent 默认 `clash.meta`）、手动单条/全部更新、「连接时自动静默更新（间隔 > 24h）」开关；
   - **结构化覆写**：
     - 「国内与私有地址强制直连」快捷开关；
     - 自定义前置规则编辑器（支持 `DOMAIN-SUFFIX,example.com,DIRECT` 等逐行增删排序）；
     - DNS 覆写开关、自定义上游 DoH 与「追加当前物理网络系统 DNS」开关；
     - TUN 高级参数（Stack `mixed`/`system`/`gvisor`、MTU `1500`/`9000`、IPv6 开关；运行中修改保存时自动触发平滑重建）；
   - **分应用代理**：总开关、黑名单（绕过选中应用）/ 白名单（仅代理选中应用）模式切换、已勾选应用置顶、按应用名/包名即时搜索、「显示系统应用」过滤开关（图标采用页面级 `LruCache(60)` 异步懒加载）；
   - **One UI 自动化与电池引导**：
     - 实时自检「电池优化 - 不受限制」状态，未开启时展示一键授权按钮；
     - 清晰展示三星「设置 -> 模式和日常程序」配置指引（如果：Wi-Fi 已连接 `家庭SSID` -> 那么：打开应用或执行应用操作 -> `NeoClash: 断开代理`；离开/断开时反之，或直接使用 Routine 的「日常程序结束时撤消操作」）；
     - 外部广播控制开关与随机鉴权 Token 查看/重置（供 ADB 调试或 Tasker 使用）；
   - **配置备份与迁移（SAF JSON）**：
     - 「导出配置备份」与「导入配置备份」（调用系统 `ActivityResultContracts.CreateDocument("application/json")` / `OpenDocument`）；
     - 备份范围涵盖：订阅元数据（提供**「含订阅 URL 完整导出」与「脱敏导出（仅导出覆写规则与分应用名单，不含订阅 URL 密钥）」**两个选项，防止分享或云盘备份泄露机场凭证）、全部结构化覆写参数、分应用黑/白名单包名列表。
4. **监控（Monitor）**：
   - **活跃连接子页**：展示目标域名/IP、源应用（若可识别）、匹配规则链、累计上下行字节，支持关键字过滤、单条断开与右上角「一键断开全部连接」；
   - **实时日志子页**：`Error / Warning / Info / Debug` 分级筛选与搜索，500 条环形队列内存封顶。

### 5.2 `Subscription-Userinfo` 流量解析规范

拉取订阅 HTTP 响应时，大小写不敏感读取 `Subscription-Userinfo` 响应头（标准格式示例：`upload=12345678; download=87654321; total=107374182400; expire=1798761600`）：

- 按 `;` 分割键值对并安全解析 `Long`（缺省或非数字字段容错为 `null`，绝不因非标机场响应头导致订阅更新失败）；
- 随订阅元数据一并持久化至本地 `profiles.json` / `DataStore`，无需任何后台轮询或登录机场账号即可在主页直观掌握 `NewENET` / `Xfltd` 等配置源的流量水位。

### 5.3 无界面系统控制入口汇总

| 入口组件                  | 触发来源                        | 安全鉴权与防坑要点                                                         |
|---------------------------|---------------------------------|----------------------------------------------------------------------------|
| `ExternalControlActivity` | One UI Routine / 桌面长按快捷项 | 零动画透明主题 + `showWhenLocked="true"`；`STOPPED` 收断开指令直接短路退出 |
| `NeoTileService`          | 系统下拉快捷设置面板磁贴        | `onStartListening` 订阅内存 `StateFlow` 秒刷状态；未首次授权则拉起主页     |
| `AutomationReceiver`      | ADB 命令行 / Tasker 显式广播    | **默认关闭外部触发**；开启后强制校验 `intent.getStringExtra("token")`      |

*ADB 调试调用示例（开启广播控制后）*：
```powershell
adb shell am broadcast -n com.neoclash/.service.AutomationReceiver `
  -a com.neoclash.action.CONNECT --es token "<本地设置页生成的Token>"
```

---

## 6. 工程目录与极简权限清单

### 6.1 目录结构

```text
NeoClash/
├── ARCHITECTURE.md
├── core/                                           # Go 核心模块 (mihomo 封装与 AST 覆写管线)
│   ├── go.mod
│   ├── neoclashcore/
│   │   ├── core.go                                 # gomobile 导出接口 (Init/ApplyTun/Suspend/Reset)
│   │   ├── dormant.go                              # 单进程软休眠极简空配置与连接清理逻辑
│   │   ├── patcher.go                              # yaml.v3 4 步纯函数覆写管线
│   │   └── patcher_test.go                         # 覆写管线、lazy 钳制、DNS 清洗与幂等启停单测
│   └── scripts/
│       └── build_aar.ps1                           # PowerShell 编译脚本 (16KB 页对齐 + with_gvisor)
└── app/                                            # Android 原生应用模块 (minSdk=34, targetSdk=35)
    ├── libs/
    │   └── neoclash-core.aar                       # Go 编译产物 (仅含 arm64-v8a)
    ├── build.gradle.kts
    └── src/main/
        ├── AndroidManifest.xml
        ├── assets/
        │   └── Country.mmdb                        # ~280KB Country-only-cn-private.mmdb 冷启动兜底
        ├── res/
        │   ├── values/themes.xml                   # Material 3 主题 + TransparentControl 零动画主题
        │   └── xml/shortcuts.xml                   # 连接 / 断开 / 切换 App Shortcuts 静态声明
        └── kotlin/com/neoclash/
            ├── NeoClashApp.kt                      # 进程初始化与核心依赖装配
            ├── control/
            │   └── ExternalControlActivity.kt      # 承接 One UI Routine 快捷操作 (零闪烁即起即退)
            ├── service/
            │   ├── NeoVpnService.kt                # specialUse 前台服务、主从 dup FD 管理
            │   ├── PhysicalNetworkTracker.kt       # 仅 ACTIVE 态监听底层切网与连接池复位
            │   ├── NeoTileService.kt               # 系统下拉快捷磁贴
            │   └── AutomationReceiver.kt           # 带本地 Token 鉴权的外部控制广播接收器
            ├── core/
            │   ├── CoreController.kt               # Mutex 串行状态机与 StateFlow 状态源
            │   └── MihomoApiClient.kt              # 127.0.0.1 动态端口 + 随机内存 Secret 客户端
            ├── data/
            │   ├── AppPreferences.kt               # DataStore 结构化设置与覆写参数持久化
            │   ├── ProfileRepository.kt            # 订阅拉取、Userinfo 解析、超 24h 连接顺带更新
            │   ├── AppListRepository.kt            # 已安装应用查询与页面级 LruCache(60) 图标加载
            │   └── BackupManager.kt                # 基于 SAF 的配置导入/导出 (支持完整/脱敏模式)
            └── ui/
                ├── MainActivity.kt
                ├── home/                           # 主页开关、模式分段、订阅流量条与实时速率
                ├── proxies/                        # 策略组标签与并发 URL-test 测速
                ├── profiles/                       # 订阅、YAML 覆写、分应用、One UI 引导与 SAF 备份
                └── monitor/                        # 1s 节流活跃连接与 500 条环形缓冲日志
```

### 6.2 极简最小化权限清单

对比初版方案与 `clashmi`，**彻底清除了 `ACCESS_FINE_LOCATION`、`ACCESS_BACKGROUND_LOCATION`、`CAMERA`、`READ/WRITE_EXTERNAL_STORAGE`、`REQUEST_INSTALL_PACKAGES` 等全部高危隐私与存储权限**：

| 权限名称                                     | 必需原因说明                                                         |
|----------------------------------------------|----------------------------------------------------------------------|
| `INTERNET`                                   | 代理流量出站转发、拉取订阅配置与规则集                               |
| `ACCESS_NETWORK_STATE`                       | `ACTIVE` 期间感知底层物理网络（Wi-Fi <-> 5G）切换并复位失效连接      |
| `FOREGROUND_SERVICE`                         | 运行 `NeoVpnService` 前台服务的基础权限                              |
| `FOREGROUND_SERVICE_SPECIAL_USE`             | Android 14/15+ 自用侧载 VPN 服务最稳健合规的前台服务类型权限         |
| `POST_NOTIFICATIONS`                         | 展示 `ACTIVE` 代理运行状态常驻通知及异常告警                         |
| `QUERY_ALL_PACKAGES`                         | 分应用代理设置页枚举手机已安装的全部用户与系统应用                   |
| `RECEIVE_BOOT_COMPLETED`                     | （设置页默认关闭，可选开启）手机重启后按需自动恢复上次开启的代理状态 |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`       | 引导加入系统电池「不受限制」，保障 One UI 后台保活与静默拉起豁免     |

---

## 7. 分阶段落地路线与真机验证门禁

1. **阶段一（Go 核心层与 16KB 编译链验收）**：
   - 完成 `core/neoclashcore` 的 4 步 `ConfigPatcher`（含 `auto-route: false`、`auto-detect-interface: false`、测速组 `lazy: true` + `1800s` 钳制、DNS `"system"` 清洗）并编写完整 Go 单元测试；
   - 实现 `ApplyTunConfig` 与 `SuspendCore`（`DormantYAML` 软休眠），验证同一 Go 进程内连续交替执行 `ApplyConfig <-> Dormant` 无 `bbolt` 锁报错或协程暴涨；
   - 编写 `build_aar.ps1` 产出 `neoclash-core.aar`，使用 NDK `llvm-readelf -l` 验证 `libgojni.so` `LOAD` 段对齐严格等于 `0x4000`（16KB）。
2. **阶段二（VPN 底座、主从 FD 协议与 One UI 9 锁屏门禁验证）**：
   - 搭建 `minSdk = 34` 单进程工程，落地 `CoreController` 互斥状态机、`NeoVpnService`（`specialUse` + 主从 `dup` FD 协议）、280KB `Country.mmdb` 首次释放、`NeoTileService` 及 `ExternalControlActivity`（App Shortcuts）；
   - **前置真机硬门禁（在开发复杂 UI 前优先在 S25 Edge One UI 9 上实测验证）**：
     1. 亮屏解锁态下，连接/断开家庭 Wi-Fi 触发 One UI Routine `App Shortcuts` 是否零闪烁启停；
     2. **熄屏指纹锁屏揣兜态下**，关闭路由器 Wi-Fi 或走出家门，验证 One UI 9 Routine 调用带 `showWhenLocked="true"` + 电池「不受限制」的 `ExternalControlActivity` 能否在未解锁屏幕前立即在后台静默建立 VPN（见第 8 章边界预案）；
     3. 在 `ACTIVE` 态下连续触发 5 次热重载与启停，检查 `ls -l /proc/<pid>/fd` 确认无任何 `tun` FD 泄漏，断开后状态栏 VPN 钥匙 100% 立即消失。
3. **阶段三（数据层、订阅 `Userinfo`、分应用与 SAF 备份）**：
   - 实现 `ProfileRepository`（`OkHttp` 动态代理 + 直连回退、`Subscription-Userinfo` 解析、连接时超 24h 顺带静默更新）；
   - 实现 `AppListRepository`（UID 排除自身防回环 + `LruCache(60)` 图标加载）与 `BackupManager`（SAF 完整/脱敏 JSON 导入导出）。
4. **阶段四（4-Tab Compose UI 与内存/功耗实测验收）**：
   - 完善 `Home`、`Proxies`、`Profiles`、`Monitor`（`STARTED` 生命周期绑定 WS + 1s 连接节流 + 500 条环形日志）；
   - **S25 Edge 真机验收基线**：
     - `ACTIVE` 退后台静置 10 分钟后，`adb shell dumpsys meminfo com.neoclash` 总 `TOTAL PSS` 控制在 **85MB 以内**；
     - 在家触发 `STOPPED` 静置后，无前台通知、进程进入系统 `Cached` 冻结态、CPU 占用 `0%`；
     - 5G 移动网络下开启代理熄屏待机 8 小时，无高频定时 URL-test 基带唤醒耗电异常。

---

## 8. 边界场景与已知风险预案

1. **One UI 9 安全锁屏对 Routine「执行应用操作」的拦截预案**：
   - **风险描述**：虽然 `ExternalControlActivity` 已配置 `showWhenLocked="true"` + `turnScreenOn="false"` + 电池「不受限制」，但若三星 One UI 9 的系统 `Modes and Routines` 宿主应用自身在安全锁屏（未触发手表/地点 Extend Unlock）下强制挂起所有 `App Shortcut` 类型动作直至用户解锁屏幕，则手机锁屏揣在兜里刚离家但尚未亮屏解锁的那段窗口期内，代理会推迟到首次解锁瞬间才启动。
   - **兜底预案**：在阶段二真机门禁中立即实测该行为。若实测解锁前就已经静默拉起（最佳情况），无需任何额外代码；若 One UI 9 宿主确有锁屏挂起限制且你要求「锁屏在兜里未解锁时也必须立刻收海外推送」，只需在设置页保留一个可选的轻量开关（或用 MacroDroid/Tasker 发鉴权广播至 `AutomationReceiver`，广播不受锁屏 Activity 限制）。
2. **全部代理节点失效时的「订阅自愈更新」防死锁与防探测策略**：
   - **风险描述**：`ACTIVE` 状态下若当前订阅的所有节点均已过期/被封（或遭伪基站恶意丢包阻断），盲目静默回退物理网直连拉取订阅会向当前基站暴露订阅域名的明文 DNS 与 TLS SNI；但完全禁止直连又会在节点全部失效时陷入更新死锁。
   - **已内置解法**：`ProfileRepository` 默认禁止后台静默更新回退直连（`autoUpdateOnConnect` 仅走鉴权 `127.0.0.1:<mixed-port>`，失败即放弃）；仅在用户**手动**点击添加/更新且代理失败时抛出 `ProxyFetchFailedException`，由 UI 弹窗显式提示风险并在用户确认后才通过 `Socket.bind(null)` + `VpnService.protect(socket)` 与物理网卡 DNS 直连重试一次。
3. **离家切网自动化拉起的裸奔时间窗与系统 Lockdown VPN 兜底**：
   - **风险描述**：在家 `STOPPED`、离家靠 One UI Routine 触发连接时，从断开 Wi-Fi 到拉起透明 Activity 建立 `tun0` 之间存在约 `0.5~3s` 空窗期。
   - **已内置解法**：已改用 `VpnService.protect(fd)` 放行自身出站 Socket，**完整兼容 Android 系统「始终开启的 VPN + 阻止未通过 VPN 的连接（Lockdown VPN）」**。对安全敏感场景，可在系统 VPN 设置中开启该模式彻底消除切网空窗期的旁路直连。
4. **`cache.db`（`bbolt`）在进程被系统强杀时的刷盘安全**：
   - `mihomo` 的 `bbolt` 数据库采用 `mmap` + CoW B+ 树事务写入，每次切换节点（`PUT /proxies/{name}`）在事务提交时即已完成落盘，不依赖 `executor.Shutdown()` 刷盘，因此单进程在 `STOPPED` 处于 Cached 态被系统 LMK 回收时不会损坏 `cache.db`。
