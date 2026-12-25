# NeoClash

[中文](#中文) | [English](#english)

---

## 中文

### 项目简介

**NeoClash** 是一款面向现代 Android 设备（`minSdk = 34` / Android 14+，`targetSdk = 35`，仅 `arm64-v8a`）的**极简纯原生代理 VPN 客户端**，底层集成 Go `mihomo` 核心，上层采用纯 Kotlin + Jetpack Compose（Material 3 动态取色）单进程架构。

项目的设计目标非常明确：**极致低内存、低后台耗电、最小化权限、零冗余功能**——适合搭配家庭透明代理网关（如路由器旁路/主路由代理）使用：在家走路由器时彻底静默休眠（0 常驻转发、0 后台定位轮询），离家切 5G 时通过系统自动化或快捷磁贴秒级接管。

### 与其他 Clash 客户端的核心区别

| 对比维度            | NeoClash                                                                                   | 常见 Flutter / 多进程 Clash 客户端（如 Clash Mi、FlClash、CMFA 等）       |
|---------------------|--------------------------------------------------------------------------------------------|---------------------------------------------------------------------------|
| **UI 与进程架构**   | 单进程纯原生 Kotlin + Jetpack Compose（R8 后 `classes.dex` 仅 `2.29 MiB`）                 | 常携带整套 Flutter / Dart VM 引擎或双进程常驻，UI 与基础进程开销显著更高  |
| **Go 核心裁剪**     | 仅 `arm64-v8a`，`16KB` 页对齐，编译关闭 `easytier`/`tailscale`/`zerotier`（立省 `22.6 MiB`） | 普遍携带多 ABI 或默认全量编入 EasyTier（含 WASM 运行时）/ Tailscale 等组件 |
| **安装包体积**      | Release 签名包 **`51.75 MiB`**（核心 `.so` 占 95%）                                        | 同类带 Flutter 引擎的客户端通常在 `80 ~ 100+ MiB`                         |
| **回家/离家自动化** | 零定位权限：通过系统自动化（如三星 One UI「模式和日常程序」）调静态 `App Shortcuts` 静默启停 | 常见做法依赖 `ACCESS_FINE/BACKGROUND_LOCATION` 后台轮询 Wi-Fi SSID        |
| **后台唤醒与保活**  | 禁用 `WorkManager`/`Room`；强制测速组 `lazy: true` 且 `interval >= 1800s`；无后台定时唤醒   | 部分客户端默认保留订阅定时任务与高频节点健康检查，易引起移动基带唤醒      |
| **本机与链路安全**  | 随机端口 + 256-bit Secret；强校 TLS + 纯 IP DoH + `sniffer`；`protect(fd)` 兼容 Lockdown | 常见客户端默认开放无鉴权端口、放行 `skip-cert-verify` 或难以兼容系统 Lockdown |
| **5G 兼容与默认栈** | 默认 `gVisor` + 内置 `Country.mmdb`；关 `geodata-mode` 并剥离缺失 `GEOSITE`/`IP-ASN`     | 部分配置默认 `mixed`/`system` 栈或冷启动联网拉 GeoIP/ASN 易在弱网/5G 下卡死   |
| **隐私与权限边界**  | 彻底移除位置、相机、外部存储、安装未知应用权限；SAF 备份提供**脱敏导出**（不含订阅 URL）    | 权限面通常更宽，配置导出容易无意暴露订阅凭证                              |

### 真机实测参考（Samsung Galaxy S25 Edge · Release 签名版）

| 指标                           | 实测数据                                                       |
|--------------------------------|----------------------------------------------------------------|
| Release APK 大小               | `51.75 MiB`（`zipalign -c -P 16` 16KB 页对齐通过）             |
| 冷启动耗时                     | `196 ms`                                                       |
| 冷启动未连接退后台内存         | `TOTAL PSS 46.4 MiB`（`Private Dirty 25.7 MiB`，Go 核心惰性加载） |
| 接入真实订阅后台静置内存 / CPU | Go 堆 `~18.2 MiB`，`Java Heap 7.4 MiB`，`Private Dirty 65.4 MiB`，CPU `0.0%` |
| 5 次连续热重载 FD 审计         | `/dev/tun` FD 数 `2 -> 2 -> 0`（主从 `dup` FD 协议零泄漏）      |

### 核心功能一览

- **4-Tab 极简界面**：
  - **主页**：状态与计时、`Rule / Global / Direct` 模式秒切、订阅切换与 `Subscription-Userinfo` 流量/到期进度条、仅前台 `STARTED` 生效的实时速率仪表；
  - **节点**：策略组横向标签、双列延迟着色卡片、`Unified Delay` 并发测速，以及**未连接状态下的离线预览与节点预选**（下次连接自动回放生效，离线零加载 Go 核心）；
  - **配置**：URL / 本地 YAML 订阅管理（后台更新仅走代理防基站探测、手动失败经确认后 `protect` 直连回退、内核预校验防覆盖坏配置）、YAML 锚点展开与结构化覆写（默认强校 TLS、纯 IP DoH 引导、`Global` 零直连 DNS、`bypassLan` 私网/CGNAT 收敛、`sniffer`、强制 `https://` 镜像源）、分应用黑白名单、SAF JSON 加密/脱敏备份、通知渠道快捷开关、电池优化与 Lockdown VPN 说明；
  - **监控**：`1s` 节流活跃连接（零分配过滤、单条/全部断开）与 `500` 条定长环形缓冲实时日志。
- **无界面系统集成**：下拉快捷设置磁贴（`NeoTileService`）、零闪烁透明快捷操作入口（`ExternalControlActivity`）、三态门禁防竞态且默认关闭的 Token 鉴权本地广播（`AutomationReceiver`，供 ADB / Tasker 使用）。

### 构建与测试

前置依赖：Go 1.24+（已安装 `gomobile` / `gobind`）、JDK 17、Android SDK（API 35）与 NDK r28+。

```powershell
# 1. 编译 16KB 页对齐的瘦身 Go 核心 AAR
.\core\scripts\build_aar.ps1

# 2. 运行 Go 与 Android JVM 单元测试
cd core; go test -v -tags "with_gvisor,cmfa,no_easytier,no_tailscale,no_zerotier" -ldflags="-checklinkname=0" ./neoclashcore/...; cd ..
.\gradlew.bat :app:testDebugUnitTest

# 3. 编译未签名 Release APK（随后请使用本机 keystore 与 apksigner 签名）
.\gradlew.bat :app:assembleRelease
```

更完整的状态机、主从 `dup` FD 协议与架构决策详见 [ARCHITECTURE.md](ARCHITECTURE.md)；2026-12-25 全量安全审计与 20 项加固记录详见 [SECURITY_AUDIT.md](SECURITY_AUDIT.md)。

---

## English

### Overview

**NeoClash** is an ultra-lightweight, pure native Android proxy VPN client (`minSdk = 34` / Android 14+, `targetSdk = 35`, `arm64-v8a` only) built with a Go `mihomo` core and a single-process Kotlin + Jetpack Compose (Material 3 Dynamic Color) UI.

It is engineered for **minimal RAM footprint, low battery drain, minimal permissions, and zero feature bloat**—especially suited for users who run a transparent proxy gateway on their home router and only need an on-device VPN while away on cellular/5G.

### How NeoClash Differs from Other Clash Clients

| Aspect                       | NeoClash                                                                                               | Typical Flutter / Multi-Process Clash Clients (e.g. Clash Mi, FlClash, CMFA)    |
|------------------------------|--------------------------------------------------------------------------------------------------------|---------------------------------------------------------------------------------|
| **UI & Process Runtime**     | Single-process native Kotlin + Jetpack Compose (R8 `classes.dex` is only `2.29 MiB`)                   | Often ships a full Flutter / Dart VM runtime or multiple resident processes     |
| **Go Core Slimming**         | `arm64-v8a` only, 16KB page-aligned, compiled with `no_easytier,no_tailscale,no_zerotier` (`-22.6 MiB`) | Usually bundles multiple ABIs or default mesh backends (EasyTier WASM, Tailscale) |
| **Release APK Size**         | **`51.75 MiB`** signed Release APK (`95%` is uncompressed 16KB-aligned `libgojni.so`)                  | Flutter-based Clash clients are typically `80 ~ 100+ MiB`                       |
| **Home Wi-Fi Automation**    | Zero location permissions: uses OS automation (e.g. Samsung Modes & Routines) + static `App Shortcuts` | Commonly relies on `ACCESS_FINE/BACKGROUND_LOCATION` to poll Wi-Fi SSIDs        |
| **Background Wakeups**       | No `WorkManager` / `Room`; forces `lazy: true` and `interval >= 1800s` on auto-test groups             | Often runs scheduled subscription jobs and frequent health-check wakeups        |
| **Local & Link Security**    | Ephemeral port + RAM secret; TLS verify + IP-DoH + `sniffer`; `protect(fd)` Lockdown support            | Many clients expose unauthenticated ports, skip TLS verify, or break Lockdown   |
| **5G Cellular Reliability**  | `gVisor` stack + bundled `Country.mmdb`; `geodata-mode: false` + strip missing `GEOSITE`/`IP-ASN`       | `mixed`/`system` stacks or cold-start GeoIP/ASN downloads can stall on 5G       |
| **Privacy & Permissions**    | No location, camera, storage, or install-package permissions; SAF backup supports **redacted export**  | Broader permission surface; full exports can accidentally leak subscription URLs |

### Real-Device Measurements (Samsung Galaxy S25 Edge · Signed Release)

| Metric                               | Measured Result                                                       |
|--------------------------------------|-----------------------------------------------------------------------|
| Signed Release APK Size              | `51.75 MiB` (`zipalign -c -P 16` 16KB page alignment verified)        |
| Cold Start Time                      | `196 ms`                                                              |
| Idle Background Memory (`STOPPED`)   | `46.4 MiB` TOTAL PSS (`25.7 MiB` Private Dirty; Go core lazy-loaded)  |
| Active Background (`ACTIVE`, real sub) | `~18.2 MiB` Go heap, `7.4 MiB` Java heap, `65.4 MiB` Private Dirty, `0.0%` CPU |
| 5x Hot-Reload `/dev/tun` FD Audit    | `2 -> 2 -> 0` (zero FD leaks via master/dup FD lifecycle)             |

### Key Features

- **Minimal 4-Tab UI**:
  - **Home**: Connection status & uptime, instant `Rule / Global / Direct` switching, active profile switcher with `Subscription-Userinfo` quota/expiry bar, and `STARTED`-lifecycle-bound live throughput meter.
  - **Proxies**: Policy group tabs, 2-column latency-coded node cards, `Unified Delay` concurrent URL-testing, plus **offline proxy preview & pre-selection** while `STOPPED` (replayed automatically on next connect without loading `libgojni.so` offline).
  - **Profiles & Settings**: URL / raw YAML profiles (proxy-only background refresh, user-confirmed protected direct fallback, core validation before overwrite), anchor-expanding AST overrides (default enforced TLS verify, IP-DoH bootstrap, leak-free `Global` DNS, `bypassLan` LAN/CGNAT containment, `sniffer`, HTTPS-only mirrors), per-app blacklist/whitelist, SAF encrypted/redacted JSON backup, notification channel shortcut, battery exemption & Lockdown VPN guidance.
  - **Monitor**: `1s`-throttled active connections (zero-alloc filtering, close single/all) and fixed `500`-entry ring-buffered real-time logs.
- **Headless System Controls**: Quick Settings tile (`NeoTileService`), zero-animation translucent shortcut trampoline (`ExternalControlActivity`), and cold-start-race-free opt-in token-authenticated local broadcast (`AutomationReceiver`) for ADB/Tasker.

### Build & Test

Prerequisites: Go 1.24+ (with `gomobile` & `gobind`), JDK 17, Android SDK (API 35), and Android NDK r28+.

```powershell
# 1. Build slimmed 16KB-aligned arm64 Go core AAR
.\core\scripts\build_aar.ps1

# 2. Run Go and Android JVM unit tests
cd core; go test -v -tags "with_gvisor,cmfa,no_easytier,no_tailscale,no_zerotier" -ldflags="-checklinkname=0" ./neoclashcore/...; cd ..
.\gradlew.bat :app:testDebugUnitTest

# 3. Build unsigned Release APK (sign locally with apksigner and your keystore)
.\gradlew.bat :app:assembleRelease
```

For full state-machine, master/dup FD protocol, and architecture details, see [ARCHITECTURE.md](ARCHITECTURE.md). For the full 20-item security, bug-fix, and performance hardening log, see [SECURITY_AUDIT.md](SECURITY_AUDIT.md).
