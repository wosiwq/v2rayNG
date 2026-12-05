# v2rayNG-ts：内嵌 Tailscale 的 v2rayNG

这是 [2dust/v2rayNG](https://github.com/2dust/v2rayNG) 的 fork，在 v2rayNG 里内嵌了一个 Tailscale 客户端。开着 v2rayNG 就能访问 tailnet 里的设备，不用再开第二个 VPN。

- 下载：[Releases](https://github.com/wosiwq/v2rayNG/releases)，文件名是 `v2rayNG-ts_*.apk`，Release 标签是上游标签加 `-ts`。
- 如果手机上已经安装了同一渠道、但签名不同的 v2rayNG，安装前需要先导出配置，再卸载旧版本。同一渠道的包名是 Play Store 的 `com.v2ray.ang` 或 F-Droid 的 `com.v2ray.ang.fdroid`。
- 内嵌的 Tailscale 版本见 [`tailscale/tailscale.version`](tailscale/tailscale.version)，每个 release 的说明里也会写。

## 和上游相比改了什么

### 功能

- **内嵌 Tailscale**：用 `tsnet` 在 App 里以用户态运行一个 Tailscale 节点，不占用系统 VPN，和 v2rayNG 的代理同时工作。VPN、仅代理、Root 三种模式都支持。
- **自动分流**：前提是已打开 Tailscale 开关，并且使用 v2rayNG 自动生成的节点配置。v2rayNG 服务运行时，会在生成的 Xray 配置里加一个 `tailscale` 出站和 Tailscale DNS，下面这些流量走 Tailscale：
  - tailnet 地址：`100.64.0.0/10`、`fd7a:115c:a1e0::/48`；
  - MagicDNS 名字：tailnet 的 MagicDNS 后缀、`ts.net`、已发现设备的 MagicDNS 短名、不在当前后缀下的已知设备全名，以及手动添加的内部域名；
  - 已接受的子网路由。

  导入的完整自定义 Xray JSON 不会自动注入这些配置，需要自行配置。其余流量照旧按 v2rayNG 的路由规则走代理或直连。
- **侧边栏新增「Tailscale」页面**：
  - 用浏览器或 auth key 登录；
  - 自定义控制服务器，可以用自建的 Headscale；
  - 设备列表，可以 ping 设备；
  - 出口节点、接受子网路由、设备名、内部域名、本地端口、日志。
- **出口节点**：选了出口节点后，注入顺序是先处理 DNS 和 tailnet 分流，再处理拦截规则和被识别为私网的直连规则，最后用出口节点兜底其余 TCP/UDP 流量。私网直连规则通过 `geoip:private`、`geosite:private`、带 `:private` 的规则，或内置私网 CIDR 清单识别。出口节点离线时，原本要走出口节点的流量会中断并提示，不会悄悄改成直连。
- **启动方式**：在 Tailscale 页面打开开关时，会启动 Tailscale 服务。v2rayNG 核心启动时，如果 Tailscale 开关已打开，也会在 `:daemon` 进程里一起启动。开机启动由 `BootReceiver` 处理，必须打开 v2rayNG 的开机自启，并且 Tailscale 开关已打开，才会启动 Tailscale。
- **隐私**：编译时去掉了 logtail，不会向 `log.tailscale.com` 上传日志。
- **不支持的功能**：入站服务（Serve/Funnel）、Tailscale SSH、Taildrop，以及把本机作为出口节点或发布子网路由。这些都在编译时去掉了。

### 代码位置

- `tailscale/tsbridge/`：Go 桥。它运行 tsnet，在本机回环地址上提供 SOCKS5 和 DNS 给 Xray 使用，并把节点状态推给 App。
- `tailscale/build-libv2ray.sh`：把 Xray 和 tsbridge 一起打进 `libv2ray.aar`。Tailscale 版本从 `tailscale/tailscale.version` 读取。
- App 代码：
  - `V2rayNG/app/src/main/java/com/v2ray/ang/tailscale/`：配置注入、设置、进程间通信、运行时；
  - `service/TailscaleService.kt`：后台服务；
  - `ui/mobile/tailscale/`：界面。
- 对上游文件只加了少量接入代码，涉及 `CoreServiceManager`、`CoreConfigManager`、`LauncherManager`、`CoreVpnService`、`RootProxyManager`、`BootReceiver`、`MainDrawer`、`MainActivity`、`AndroidManifest.xml` 等。这样合并上游时冲突最少。

### 自动同步上游和自动发布

- `.github/workflows/ts-sync-upstream.yml`：每小时把上游 `master` 合并进本仓库的 `master`。
  - 只同步代码，不构建、不打包；
  - 有冲突时这次运行会失败，运行摘要里会提示手动合并；
  - 需要仓库 secret `SYNC_TOKEN`，用于推送上游对 workflow 文件的改动。
- `.github/workflows/ts-release.yml`：每 2 小时检查一次上游有没有新 release。
  - 上游发了 `X`，就把本仓库的改动套到 `X` 上，打 tag `X-ts`，构建签名 APK 并发布；
  - 是否为预发布和上游一致；
  - 也可以手动运行：指定版本，或者用 `force` 重新发布已有版本。
- `.github/workflows/ts-build.yml`：构建带 Tailscale 的 AAR 和 APK。只在发版、手动运行和 PR 检查时构建，推送或同步到 `master` 不会触发。签名需要 `APP_KEYSTORE_BASE64`、`APP_KEYSTORE_PASSWORD`、`APP_KEYSTORE_ALIAS`、`APP_KEY_PASSWORD` 这四个 secret；单测只在非 release 构建时运行。
- 上游自带的 `build.yml`、`test.yml` 在本仓库是停用的。

## 已知问题

### Headscale v0.29.8 之前的版本：本 App 连不上 1.104 及更早的 Tailscale 设备

**现象**：控制服务器是 Headscale v0.29.7 或更早的版本时，本 App（内嵌 Tailscale 1.106）和 tailnet 里还在用 Tailscale 1.104 或更早版本的设备之间连不通：

- 设备列表里对方显示在线；
- 但 TCP 等实际连接都失败；
- Tailscale 日志里反复出现 `Sending handshake initiation (hybrid, retry)`。

官方 Tailscale 1.106 客户端在同样的环境下也会遇到这个问题，不是本 App 特有的。

**原因**：Tailscale 1.106 只对能力版本（capability version）≥ 152 的设备使用新的混合后量子 WireGuard 握手。Headscale 在 v0.29.8 之前有个 bug：下发设备列表时，它把接收方自己的能力版本填给了每一台设备。所以 1.106 客户端会误以为老设备也支持新握手，老设备收到后无法识别。

**解决办法**：

- **推荐**：把 Headscale 升级到 [v0.29.8](https://github.com/juanfont/headscale/releases/tag/v0.29.8) 或更新的版本。修复见 [juanfont/headscale#3724](https://github.com/juanfont/headscale/pull/3724)，升级后各设备会拿到自己正确的能力版本。如果升级后还是不通，把两端的 Tailscale 各断开、重连一次。
- 如果暂时升级不了 Headscale，就把 tailnet 里的设备都升级到 Tailscale 1.106 或更新的版本。

本仓库曾经额外打包过一个内嵌 Tailscale 1.104 的版本来绕开这个问题，现在已经去掉了：修好 Headscale 才是正解。

---

# v2rayNG

A V2Ray client for Android, support [Xray core](https://github.com/XTLS/Xray-core) and [v2fly core](https://github.com/v2fly/v2ray-core)

[![API](https://img.shields.io/badge/API-24%2B-yellow.svg?style=flat)](https://developer.android.com/about/versions/lollipop)
[![Kotlin Version](https://img.shields.io/badge/Kotlin-2.4.0-blue.svg)](https://kotlinlang.org)
[![GitHub commit activity](https://img.shields.io/github/commit-activity/m/2dust/v2rayNG)](https://github.com/2dust/v2rayNG/commits/master)
[![CodeFactor](https://www.codefactor.io/repository/github/2dust/v2rayng/badge)](https://www.codefactor.io/repository/github/2dust/v2rayng)
[![GitHub Releases](https://img.shields.io/github/downloads/2dust/v2rayNG/latest/total?logo=github)](https://github.com/2dust/v2rayNG/releases)
[![Chat on Telegram](https://img.shields.io/badge/Chat%20on-Telegram-brightgreen.svg)](https://t.me/v2rayn)

---

## Download / 下载

Download the latest release here:

在这里下载最新版本：

[https://github.com/2dust/v2rayNG/releases](https://github.com/2dust/v2rayNG/releases)

> [!TIP]
> v2rayNG is the mobile version. For the desktop version, please visit the v2rayN \
> v2rayNG 是手机版，电脑版请访问 v2rayN
>
> https://github.com/2dust/v2rayN

---

### Geoip and Geosite

- geoip.dat and geosite.dat files are in `Android/data/com.v2ray.ang/files/assets` (path may differ on some Android device)
- download feature will get enhanced version in this [repo](https://github.com/Loyalsoldier/v2ray-rules-dat) (note: it needs a working proxy)
- latest official [domain list](https://github.com/Loyalsoldier/v2ray-rules-dat) and [ip list](https://github.com/Loyalsoldier/geoip) can be imported manually
- possible to use a third-party dat file in the same folder, like [h2y](https://guide.v2fly.org/routing/sitedata.html#%E5%A4%96%E7%BD%AE%E7%9A%84%E5%9F%9F%E5%90%8D%E6%96%87%E4%BB%B6)

More in our [wiki](https://github.com/2dust/v2rayNG/wiki)

### Geoip 与 Geosite

- geoip.dat 和 geosite.dat 文件位于 `Android/data/com.v2ray.ang/files/assets`（部分设备路径可能不同）
- 下载功能将获取该 [仓库](https://github.com/Loyalsoldier/v2ray-rules-dat) 中的增强版本（注意：此功能需要一个可用的代理）
- 最新官方 [域名列表](https://github.com/Loyalsoldier/v2ray-rules-dat) 和 [IP 列表](https://github.com/Loyalsoldier/geoip) 可手动导入
- 也可在同一文件夹中使用第三方 dat 文件，例如 [h2y](https://guide.v2fly.org/routing/sitedata.html#%E5%A4%96%E7%BD%AE%E7%9A%84%E5%9F%9F%E5%90%8D%E6%96%87%E4%BB%B6)

更多内容请见我们的 [wiki](https://github.com/2dust/v2rayNG/wiki)

---

## Development guide / 开发指南

### Note

- Android project under the V2rayNG folder can be compiled directly in Android Studio, or using the Gradle wrapper. But the v2ray core inside the aar is (probably) outdated.
- The aar can be compiled from the Golang project [AndroidLibV2rayLite](https://github.com/2dust/AndroidLibV2rayLite) or [AndroidLibXrayLite](https://github.com/2dust/AndroidLibXrayLite). For a quick start, read the guides for [Go Mobile](https://github.com/golang/go/wiki/Mobile) and [Makefiles for Go Developers](https://tutorialedge.net/golang/makefiles-for-go-developers/).
- v2rayNG can run on Android Emulators. For WSA, VPN permission needs to be granted via `appops set [package name] ACTIVATE_VPN allow`.

### 提示

- V2rayNG 文件夹下的 Android 项目可直接在 Android Studio 中编译，或使用 Gradle wrapper 编译。但 aar 内置的 v2ray core（可能）已过时。
- aar 可由 Golang 项目 [AndroidLibV2rayLite](https://github.com/2dust/AndroidLibV2rayLite) 或 [AndroidLibXrayLite](https://github.com/2dust/AndroidLibXrayLite) 编译而成。快速入门可参考 [Go Mobile](https://github.com/golang/go/wiki/Mobile) 指南和 [Makefiles for Go Developers](https://tutorialedge.net/golang/makefiles-for-go-developers/)。
- v2rayNG 可在 Android 模拟器上运行。对于 WSA，需要通过 `appops set [package name] ACTIVATE_VPN allow` 授予 VPN 权限。

---


## GPG Verification / GPG 签名校验

Release files are signed with GPG to verify authenticity and integrity, helping prevent mirror, ISP, or CDN hijacking.

发布文件已使用 GPG 签名，可用于校验文件真实性与完整性，预防镜像站、运营商或 CDN 劫持。

### Fingerprint / 公钥指纹

```text
7694 5E9F 3E9A 168F 8070 F195 805D 661C
134D FAF6 8903 C199 463C 31E5 AE90 3AE0
```

---

## Community / 社区

Telegram Group / Telegram 群组：

[https://t.me/v2rayN](https://t.me/v2rayN)

Telegram Channel / Telegram 频道：

[https://t.me/github_2dust](https://t.me/github_2dust)
