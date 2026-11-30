# 内置 KuGouMusicApi（酷狗音乐 + 酷狗音乐概念版）

本改动把酷音 3.1.1 中经过验证的内置 KuGouMusicApi 运行时移植到 MeiloX，并扩展为**同时支持两个平台**：

| 变体 | provider id | 平台 | appid | clientver | 资产 |
|---|---|---|---|---|---|
| 酷狗音乐（正式版） | `kugou` | `standard` | 1005 | 20489 | `assets/kugou-api-std.zip` |
| 酷狗音乐概念版 | `kugou_lite` | `lite` | 3116 | 11440 | `assets/kugou-api.zip` |

两个平台使用不同的 token，**不能混用**，因此各自拥有独立的 Native 进程、端口、会话 Cookie 与 API zip。

## 为什么不用 .meisource 插件

MeiloX 的脚本沙箱在 `ScriptNetworkPolicy` 中硬性规定：

- 请求必须是 `https` 且端口为 `443`；
- 域名必须在 manifest 白名单内；
- 拒绝 loopback / 私网 / 全数字域名（含 `127.0.0.1`）。

因此 `.meisource` 脚本无法访问本机 Node 服务。内置 KuGouMusicApi 必须以 Kotlin 原生 provider 方式接入；本改动即采用该方式，不改动沙箱安全模型。

## 架构

```
MeiloX 主进程
  AppContext
    └─ KugouBuiltIn.install() → ProviderRegistry
         └─ KugouProvider(kugou / kugou_lite)
              └─ EmbeddedApi.endpoint(variant)   [bindService]
                    │
   :kugou / :kugou_std 独立进程
    EmbeddedApiService
      ├─ ApiBundle.install()      SHA-256 校验 + 安全解压
      ├─ NativeBridge.start()     node + libnode.so + libkugou_server.so
      │    └─ Node 18.20.4 运行 embedded-entry.js，仅监听 Unix socket
      ├─ Rust 代理把 127.0.0.1:<port> 转发到 Unix socket
      └─ X-LanMusic-Key 在 JS 层最先校验；/__lanmusic/health 校验平台身份
```

`libkugou_server.so` 的 JNI 符号绑定到 `dev.lanmusic.app.embedded.NativeBridge.start`，
**该 Kotlin 包名/类名不可更改**，否则运行时报 UnsatisfiedLinkError。

## 新增/修改文件

- `app/src/main/assets/kugou-api.zip`（概念版，SHA-256 `251014ac…429b15`）
- `app/src/main/assets/kugou-api-std.zip`（正式版，SHA-256 `3739578a…66b7`）
- `app/src/main/jniLibs/arm64-v8a/libnode.so`、`libkugou_server.so`
- `app/src/main/java/dev/lanmusic/app/embedded/`：`ApiBundle.kt`、`EmbeddedApi.kt`、`EmbeddedApiService.kt`、`NativeBridge.kt`、`KugouLog.kt`
- `app/src/main/java/com/ljyh/mei/source/kugou/`：`KugouClient.kt`、`KugouModels.kt`、`KugouSession.kt`、`KugouProvider.kt`、`KugouBuiltIn.kt`
- `app/src/main/AndroidManifest.xml`：两个 `:kugou*` 独立进程服务
- `app/src/main/java/com/ljyh/mei/AppContext.kt`：注册 provider；Node 进程跳过 Hilt 初始化

`libc++_shared.so` 由 MeiloX 既有的 CMake 外部构建产出，未重复加入 jniLibs（避免 APK 重复条目）。

## 使用方式

1. 构建安装后，在「音源管理 / 搜索」的来源选择里会出现「酷狗音乐」和「酷狗音乐概念版」。
2. 选择其一作为搜索来源；搜索结果可播放、可取歌词。
3. 在「设置 → 酷狗音乐 API」中可切换平台、查看 API 服务状态、手动重启服务，
   并二维码 / 手机号登录。两个平台各自保存会话到
   `kugou_session_v1_LITE` / `kugou_session_v1_STANDARD`，token 不互通。
4. 首页（每日推荐）与发现页（推荐卡片）已实现 `FeedCapability`，选择酷狗后不再提示「此音源暂不支持这项功能」。

## 构建与验证

环境需 Android SDK + NDK 27.1.12297006（MeiloX 既有配置）。本任务所在环境无 Java/Android SDK，
因此只做了静态校验与**本机 API 运行时验证**：

- Node v24.22.1 直接运行两个 bundle 的 `embedded-entry.js`（Unix socket + 43 位 key）：
  - lite：`/__lanmusic/health` → `{"ok":true,"platform":"lite","appid":3116,"protocol":1}`
  - standard：`/__lanmusic/health` → `{"ok":true,"platform":"standard","appid":1005,"protocol":1}`
  - 两者 `/search?keywords=周杰伦&type=song` 均返回 `status:1`，可解析出歌曲列表。

标准版 bundle 由概念版 bundle 按 `embedded/upstream-patches.json` 反向生成：
`embedded-entry.js` 的 `platform` 改为空串并放宽身份断言，`embedded/version.json` 改为
`platform=standard / appid=1005`，`module/login_qr_create.js` 恢复上游无 appid 的 QR 地址，
重新以固定时间戳/权限打包。

## 限制

- 仅支持 **arm64-v8a** 且 **4KB 内存页**设备；16KB 页设备会拒绝启动（Node-mobile 预编译限制）。
- Node 运行时（预编译 native）无法在**同一进程内** stop/restart；但提供受控重启：
  `EmbeddedApi.restart()` 解绑并结束 `:kugou*` 独立进程再重新绑定，得到全新 Node 实例。
  设置页「酷狗音乐 API → 重启 API 服务」即调用它。
- 首次启动需要解压约 1565 个条目，冷启动约数秒。
- 标准版 bundle 的 SHA-256 是在上述确定性打包流程下生成的；若重新打 zip（时间戳/权限/顺序不同）必须同步更新
  `ApiVariant.STANDARD.bundleSha256`。

## 来源与许可

- KuGouMusicApi（MIT）：https://github.com/MakcRe/KuGouMusicApi
  固定提交 `786fe07514b99158d19b24f7f5cea11977a1db67`，原 LICENSE 随 zip 一起打包。
- 内置运行时/客户端 Kotlin 实现参考酷音 3.1.1 源码（assets/kugou-api.zip、
  `dev/lanmusic/app/embedded/`、`com/melox/player/online/`）。
- `libnode.so` 为 nodejs-mobile 18.20.4；`libkugou_server.so` 为 Rust JNI 代理壳，均为预编译二进制，
  仓库内不含其构建配方。

## 本机编译结果（2026-11-30）

在当前 Android 手机的 Ubuntu(proot, aarch64) 环境中补齐工具链后实际编译：

- 安装 JDK 21、Android SDK Platform 37、Build-Tools 37、NDK 27.1.12297006、CMake 3.22.1。
- `:app:compileDebugKotlin` **BUILD SUCCESSFUL**：验证了本次新增/修改的全部 Kotlin 代码
  （编译过程中发现并修复了 `okhttp3.Proxy` 误导入、`KugouLog` 中残留的 `KugouException` 引用）。
- 完整 `:app:assembleDebug` **BUILD SUCCESSFUL**，产出验证 APK：
  `/sdcard/Download/DSH-Go/MeiloX-Kugou-verify.apk`（约 102 MB）。

完整构建使用验证副本，做了两处**仅用于绕过本机架构限制**的调整，主工程未改：
1. 禁用 app 与 Glasmio 的 CMake 外部原生构建（SDK/NDK 宿主工具均为 x86_64，
   qemu-x86_64-static 在 CMake 配置阶段触发 SIGSYS）；
2. 用 SDK build-tools 的 aapt2 替换 AGP Maven aapt2（后者在 qemu 下 daemon 启动即退出），
   Glasmio 使用固定提交 `7a2ef85` 源码（Maven 版 0.1.3 缺少所需符号）。

验证 APK 已手工补入 `libc++_shared.so`，因此内置 KuGou 运行时的三个 .so 与两个 API zip
均已确认打包进 APK。但因 CMake 构建被跳过，MeiloX 自身的 `native_audio_output` /
`beatnet_native` 等原生库未包含，**该 APK 仅用于验证编译与打包，不建议作为日常安装包**。
在具备 x86_64 Linux 构建机的环境中按正常命令构建即可得到完整 APK。

## GitHub Actions 云端打包（最终）

已登录账号 `meng-jin`，创建 fork `meng-jin/MeiloX` 并推送分支 `feat/kugou-builtin`。

- 工作流：`.github/workflows/build-kugou-apk.yml`（同时在 fork 的 `main` 与功能分支上）
- 成功运行：https://github.com/meng-jin/MeiloX/actions/runs/46402767020
- 构建环境：GitHub `ubuntu-latest`，x86_64，完整 CMake/NDK 原生构建，**没有本机 qemu 限制**
- 结果：所有步骤通过（含内置酷狗资产校验），`assembleDebug` 成功
- 产物：从 Actions artifact 下载后保存到
  `/sdcard/Download/DSH-Go/MeiloX-Kugou-GitHub.apk`（约 101 MB）

已确认该 APK 同时包含：两个酷狗 API zip、`libnode.so`、`libkugou_server.so`、
`libc++_shared.so`，以及 MeiloX 自身的 `libnative_audio_output.so` / `libbeatnet_native.so` /
`libnetease_log_policy.so`。这是完整版本，区别于前面本机 qemu 环境产出的验证包。

## 三项遗留问题的处理（最新提交 e747c5f）

- **显式重启/恢复**：新增 `EmbeddedApi.status()` 与 `EmbeddedApi.restart()`。Node 运行时无法在同一进程内
  stop/restart，但服务运行在 `:kugou*` 独立进程：解绑触发进程结束，重新绑定得到全新 Node 实例，
  因此设置页提供了确定性的「重启 API 服务」。
- **登录 UI**：新增「设置 → 酷狗音乐 API」页面（路由 `setting/kugou`），支持正式版/概念版切换、
  服务状态徽章、重启按钮、二维码登录（自动轮询）、手机号验证码登录、退出登录。
  登录逻辑封装在 `source/kugou/KugouAuth.kt`，两个平台会话隔离。
- **首页/发现页**：`KugouProvider` 实现 `FeedCapability`，提供每日推荐与发现推荐卡片，
  解决选择酷狗后首页提示「此音源暂不支持这项功能」。

云端验证：https://github.com/meng-jin/MeiloX/actions/runs/46408228974（BUILD SUCCESSFUL）
新 APK：`/sdcard/Download/DSH-Go/MeiloX-Kugou-Settings.apk`
