# y700-gen4-c17-tuning

专为刷了 **ColorOS 17（OPD2515 移植底包，如咕咕 C17 包）** 的 **联想拯救者 Y700 四代（TB322FC，骁龙 8 Elite）** 打造的 Root 修复补丁与实用模块合集。

> **零外部依赖 · 全内存无损运行**：所有模块均支持 **KernelSU / Magisk / APatch**，自带 `skip_mount`，不依赖 `meta-overlayfs`、不依赖 LSPosed。全部修改仅通过内存挂载（`mount --bind` / `tmpfs`）、`resetprop` 与系统动态资源覆盖（`FabricatedOverlay`）生效，**绝不改动系统只读分区**；禁用或卸载模块后重启即 100% 恢复原厂。

---

## 模块一览与下载

安装包可直接前往 **[Releases 页面](../../releases)** 下载，或在仓库 [`dist/`](dist/) 目录获取，完整源码位于 [`modules/`](modules/)。

| 模块 | 安装包 | 作用 |
|---|---|---|
| **[`y700g4_c17_fix`](modules/y700g4_c17_fix)**<br>C17 终极修复补丁 **v3.1**（主推） | [`拯救者Y700四代-C17终极修复补丁-v3.1.zip`](dist/拯救者Y700四代-C17终极修复补丁-v3.1.zip) | **全能核心补丁**：单进程零-fork 刷新率守护 v5.0、8×6 桌面横竖屏校准、密度 420、音量条+游戏助手分应用音量条同步对齐、禁咕咕 V8 强制换字体、反诈/遥测拦截、应用系统化+Scene 保活、IPv6 断网修复、全量挂载隐藏 |
| **[`adb_wifi_auto`](modules/adb_wifi_auto)**<br>无线调试安全自启 **v1.3** | [`adb_wifi_auto-v1.3.zip`](dist/adb_wifi_auto-v1.3.zip) | **事件驱动零开销**：连上指定的自家 Wi-Fi（支持全屋漫游多 SSID）时自动开启无线调试；**一旦连上外部公共 Wi-Fi 或离家断网，秒级强制关闭无线调试保安全** |
| **[`sys_apps_autostart`](modules/sys_apps_autostart)**<br>应用系统化 + 自启 **v1.1** | [`sys_apps_autostart-v1.1.zip`](dist/sys_apps_autostart-v1.1.zip) | 将指定应用（默认 Scene、WireGuard）无损挂为 `/system/app` 系统应用、写入 ColorOS 自启白名单，支持开机解锁联网后自动连接 WireGuard 隧道 |

---

## 一、`y700g4_c17_fix` · 拯救者 Y700 四代 C17 终极修复补丁（v3.1）

### 核心修复与特性

1. **修复刷新率乱跳 60Hz、亮屏瞬间掉帧、切窗口掉帧与待机耗电**
   - **原包问题**：移植包自带刷新率调度会在切应用、负一屏滑动甚至停手时莫名掉到 60Hz，或装了 Scene 互相抢控制权导致闪跳 60Hz。
   - **补丁效果**：重构为单进程零-fork 原生守护 **[`VrrDaemon v5.0`](tools/VrrDaemon.java)**（进程内直读 `/dev/input/event*` + 直调 SurfaceFlinger Binder + 250ms 单帧毛刺防抖，CPU 降耗约 90%），底层接管并关掉 ColorOS（`touch_idle` / `refreshrate_director` / `ovfr` / 2100+ 条应用限帧表）与高通动态降帧机制，锁定系统高刷档位 `3` 并开机自动屏蔽 Scene 刷新率抢帧：
     - **触屏点击、手写笔书写、按音量键、按电源键息屏/亮屏、皮套/双击唤醒、旋转屏幕**：瞬间拉满 **165Hz**（转屏与亮屏唤醒均抢在动画第 1 帧前预触发并卡点补发，彻底告别 30Hz 锁屏唤醒瞬间掉帧卡顿）；
     - **看视频、信息流或列表滚动**：自动给到 **120Hz**（整除 24/30/60 帧片源不抖动）；
     - **大型游戏或 `games.txt` 名单内应用（预置 421 款）**：全程稳定 **165Hz**；
     - **抬手静置 5 秒**：直接降到 **30Hz** 省电，熄屏瞬间交还系统。守护进程跑在小核，静止期每分钟 CPU 占用不到 `0.01` 秒。

2. **修复 8×6 桌面横竖屏错位、底部页码圆点悬空、横屏压 Dock 遮挡**
   - **原包问题**：套用小尺寸底包参数导致竖屏图标区过窄与 Dock 对不齐、页码点悬在半空；横屏最后一行图标压到 Dock 栏上，竖屏握持开机再转横屏还会漏读尺寸。
   - **补丁效果**：开机赶在桌面加载前分三组（`y700_port`、`y700_land`、`y700_lau`）原子提交动态覆盖，无论竖屏还是横屏开机、怎么来回旋转都严丝合缝：
     - **竖屏**：左右边距扩至 `12dp` 与 Dock 对齐；突破 `OplusPageIndicator` 硬编码底边距限制，将页码圆点精准下移 `10dp` 居中于最后一行与 Dock 之间；
     - **横屏**：网格整体微调上移、缩小格内边距、文字微调至 `10sp`，并将页码点顶置到上方留白处；
     - **首次刷入**：支持按**音量加键**一键将桌面设为适配最佳的 `8×6` 布局（10 秒不按默认启用，后续随时可在桌面设置自由切换）。

3. **修复屏幕默认密度偏大（440）且手动改完老被重置**
   - 开机早期直接通过 `resetprop` 将出厂密度固定为最协调的 **`420`**，进系统「显示大小」也不会再被重置回 440。

4. **音量面板彻底重构 + 游戏助手分应用音量条同步对齐（v3.1 新增）**
   - 通过 **[`PatchSysUI.java`](tools/PatchSysUI.java)** 在平板本地按特征原地零位移动态修补 `SystemUI.apk` 与 `OplusGames.apk` 缓存副本（通过 `.sysui_src.sig` / `.games_src.sig` 指纹 0ms 内存 `mount --bind`，卸载 100% 还原）：
     - **主音量条与二级菜单**：挪回右侧贴边 `4dp`、`vertical_bias=0.0915` 精确对齐实体音量键、二级菜单平行展开不掉底（`0.22f -> 0.0f`）、设置键改挂滑块底边并放大至 `60dp`、隐藏无用顶部标题；
     - **游戏助手分应用音量条（v3.1）**：修复游戏内后台多音频源时 `com.oplus.games`（`MultiVolumeView`）仍按原厂 `verticalBias=0.25` 与 `120/162dp` 边距弹出导致分应用条掉在下方、偏到画面中间的问题，自动同步为 `0.0913`（与主条齐平误差 `< 0.4px`）并随 `VOLUME_MARGIN_DP` 自动收紧间距。

5. **禁用咕咕 V8.0+ 强制内置字体（v3.1 新增）**
   - V8.0 默认开启 `gugu_builtin_font=1`，首次开机强行将用户选好的 **OPPO Serif** / 默认字体劫持为保时捷体（`porsche.ttf`）。开启 `GUGU_FONT_OFF=1`（默认开启）后开机自动关闭 `gugu_builtin_font` 并还原用户字体，设为 `0` 可自由恢复使用内置字体。

6. **反诈采集拦截 + 后台遥测/无用 OTA 禁用 + 通用应用系统化 & 全量挂载隐藏**
   - 精准禁用 4 个反诈/云扫描包、24 个安全中心/平板管家实时监控组件（含 IPv4/IPv6 内核防火墙断网）及 12 个后台遥测/无用 OTA 包，不碰权限弹窗与安装器本体；
   - 通用零-APK 应用系统化（默认 `com.omarea.vtools`，动态同步本机 APK 挂入 `/system/app`）+ 防清理/自启白名单 + Scene 无障碍开机保活；
   - 自动识别 KernelSU / APatch / Magisk 与元模块，通过 `kernel_umount` 与进程私密清理对 GMS / 第三方 App 隐藏全部挂载点（含 `SystemUI.apk` / `OplusGames.apk`）。

7. **修复安卓 17 下新应用全断网 & 网络优化 & 模块多线程小核化**
   - 部分路由器下发全零 IPv6 前缀（`::/64`）时，安卓 17 的本地网络保护机制会把整个公网 IPv4（内部映射为 `::ffff:x.x.x.x`）误判为局域网并拦截所有 `targetSdk=37` 新应用。补丁实时监听地址变化，一旦检测到全零前缀秒关当前 Wi-Fi 的 IPv6，换到正常网络不受影响。
   - 开机自动停掉无用的高通 Wi-Fi 诊断日志服务（`vendor.cnss_diag`），将 TCP 接收窗口放大到 `4MB / 32MB`；
   - 自动读取 `/dev/cpuset/background/cpus` 小核范围，开机及定时扫描所有已装与新刷模块的进程及**全部子线程**，统一锁进小核并降低 `nice` 优先级（保留负值高优先级线程如 `uperf` 的 `-20` 不变）。

### 安装与配置说明

1. 在 KernelSU（需管理器版本匹配内核，如咕咕 C17 V6.3 请使用 ≥32725 管理器）、Magisk 或 APatch 中刷入 zip，重启生效。
2. 所有开关与微调参数均集中在 `/data/adb/modules/y700g4_c17_fix/config.conf`（改完重启生效，升级补丁自动保留配置和 `games.txt` 游戏名单）：

| 配置项 | 默认值 | 说明 |
|---|---|---|
| `VRR` | `1` | 智能刷新率总开关（`1` 开 / `0` 关） |
| `LAUNCHER_FIX` | `1` | 8×6 桌面横竖屏适配开关 |
| `PORT_IND_DOWN_DP` | `10` | 竖屏桌面页码圆点下移距离（dp，范围 `1~12`，`0` = 不调） |
| `DENSITY` | `420` | 屏幕出厂密度（`0` = 不改） |
| `VOLUME_RIGHT` | `1` | 音量条显示在右侧（改 `0` 重启自动恢复左侧） |
| `VOLUME_MARGIN_DP` | `4` | 音量条离屏幕边缘距离（dp，`0` = 不改） |
| `VOLUME_UP_DP` | `0` | 额外竖屏上移微调（v2.6+ 已原生 `vertical_bias` 对齐实体键，默认 `0`） |
| `GUGU_FONT_OFF` | `1` | 自动关闭咕咕 V8.0+ 强制内置字体（防止劫持用户所选字体；`0` = 不干预） |
| `ANTIFRAUD_BLOCK` / `TELEMETRY_OFF` | `1` / `1` | 反诈采集拦截（含内核断网）/ 禁用后台遥测与无用 OTA |
| `SYS_APPS` / `SCENE_KEEPALIVE` | `com.omarea.vtools` / `1` | 动态系统化应用名单 / Scene 无障碍开机保活 |
| `HIDE_MOUNTS` | `1` | 自动隐藏模块全部挂载点（含 `SystemUI.apk` / `OplusGames.apk` 与元模块） |
| `IPV6_FIX` | `1` | 安卓 17 全零 IPv6 前缀断网修复开关 |
| `NET_TUNE` / `CNSS_DIAG_OFF` | `1` / `1` | TCP 接收窗口优化 / 停高通 WiFi 诊断日志服务 |
| `LITTLECORE` | `1` | 通用模块多线程自动小核化开关 |
| `TOUCH_HZ` / `IDLE_HZ` / `VIDEO_HZ` / `GAME_HZ` | `165` / `30` / `120` / `165` | 各场景目标刷新率档位（支持 `30 60 90 120 144 165`） |
| `SHOW_REFRESH` / `DEBUG` | `0` / `0` | 左上角刷新率显示 / 在 `vrr.log` 记录每次档位切换 |

- **运行日志**：同目录下的 `vrr.log`、`launcher.log`、`ipv6.log`、`net.log`、`littlecore.log`、`privacy.log`、`sysapp.log`、`hide.log`（均带自动行数轮转，不占空间）。
- **关于 `fab.dex`**：合编自 [`tools/Fab.java`](tools/Fab.java)（原子动态资源覆盖）、[`tools/PatchSysUI.java`](tools/PatchSysUI.java)（本机无损修补 `SystemUI.apk` & `OplusGames.apk`）与 [`tools/VrrDaemon.java`](tools/VrrDaemon.java)（单进程零-fork 刷新率守护 v5.0）。

---

## 二、`adb_wifi_auto` · 无线调试安全自启（v1.2）

安卓在每次重连 Wi-Fi、切换漫游节点或重启后都会自动关掉「无线调试」；但如果无差别在任何网络下自动开启无线调试，且 adb Shell 授了 Root，出门连公共 Wi-Fi 时会有严重安全隐患。

- **白名单自动开启**：只在连上 `config.conf` 里 `HOME_SSIDS` 指定的自家 Wi-Fi（支持一行一个填写全屋漫游多个分支、支持空格与中文）时自动打开无线调试。
- **出门强制关闭（`AUTO_CLOSE_OUTSIDE=1`）**：一旦检测到连上名单外的任何外部公共 Wi-Fi，**0 秒立即关闭无线调试**；断开 Wi-Fi（预留 5 秒缓冲防家里漫游切换瞬断）确认离家后也自动关闭。
- **使用前配置**：刷入后编辑 `/data/adb/modules/adb_wifi_auto/config.conf`，把 `YOUR_HOME_WIFI_5G` 改成你自己的 Wi-Fi 名称。

---

## 三、`sys_apps_autostart` · 应用系统化 + 开机自启（v1.1）

- **无元模块依赖系统化**：安装时自动把当前已装的指定应用（默认 `com.omarea.vtools:Scene` 与 `com.wireguard.android:WireGuard`，含 Split APK 分包）复制进模块目录；开机 `post-fs-data` 阶段在内存 `tmpfs` 中核对合并原有 `/system/app` 应用与新应用后整体 `mount --rbind`，应用获得 `SYSTEM | UPDATED_SYSTEM_APP` 标志且不影响日常升级。
- **ColorOS 自启白名单**：自动写入并在开机后补写 `/data/oplus/os/startup/autostart_white_list.txt`，卸载自动清理。
- **WireGuard 自动连隧道**：修改 `/data/adb/modules/sys_apps_autostart/config.conf` 中的 `WG_TUNNEL` 为你的隧道名后，开机解锁联网即可自动拉起隧道；也可在 KernelSU 管理器中直接点本模块的「操作」按钮一键切换开关。
