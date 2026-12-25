# 飞牛TV Lite

面向 **Android TV / 老电视盒子** 的轻量级飞牛 NAS（fnOS）媒体库客户端。

使用遥控器完成全部操作：发现 NAS → 扫码或输入账号登录 → 浏览媒体库 → 选片播放。  
项目针对低内存、低分辨率、性能有限的老电视设备做了专门优化。

> **最低支持 Android 4.4（API 19）**  
> 适配从 Android 4.4 起的老电视、老盒子；Android 4.3 及以下无法安装，Android 5.0+ 设备可直接使用。

> 本项目是非官方第三方客户端，仅用于连接用户自己搭建的飞牛 NAS（fnOS）服务，与飞牛官方无关。

---

## 界面预览

![飞牛TV Lite 媒体库首页](docs/screenshots/media-library.jpg)

---

## 功能特性

### NAS 发现与登录

- 局域网自动发现飞牛 NAS：网段探测 + mDNS 兜底。
- 支持手动填写主机地址和端口，默认 `192.168.1.5:5666`，可直接修改。
- 支持域名方式配置（如 DDNS / 反向代理域名 + 端口）。
- 支持手机扫码登录（电视端内置局域网登录页，手机浏览器提交账号密码）和遥控器直接输入登录。
- 密码不落盘，仅保存登录后的 token；设置页支持「更换服务器」和「重新登录」。

### 媒体库浏览

- 首页 3 列 16:9 媒体库拼贴大卡片，支持多库展示。
- 媒体库 / 目录 / 剧集统一使用大字卡片布局，适合电视远距离观看。
- 文件名自然排序：`0-9` → `a-z` → 中文，不再按创建时间乱序。
- 支持目录逐级下钻，返回上一级时恢复焦点卡片和滚动位置。
- 视频卡片显示观看进度条；打开已看一半的剧集时自动从上次位置续播，观看进度超过 95% 时从头播放。
- 首页采用缓存优先策略：进入主页先显示本地缓存，同时后台检查媒体库是否有变化，有变化才刷新；无变化不重绘、不抢焦点。
- 目录加载失败时显示失败原因和「重试」按钮，不再把网络错误误显示为空目录。

### 播放与网络优化

- 播放器：IjkPlayer 0.8.8（SurfaceView 硬/软解渲染）。
- 解码方式可在设置中选择「自动（硬解优先）/ 硬解 / 软解」，默认软解（兼容性最好）；自动模式会优先尝试 MediaCodec 硬解，硬解失败自动回退 FFmpeg 软解并从当前位置继续。
- 清晰度策略：默认原画优先；原画接口失败时按码率从高到低自动回退。
- 本地 HLS 代理与磁盘预取：播放列表经本地代理转发，后台提前缓存后续分段，降低远程/不稳定网络下的卡顿。
- 进度条区分播放进度和已缓存分段（浅色缓存段），暂停、快进、快退时都能看到缓存范围。
- 断流自动恢复：播放中断后自动重新获取播放地址并从断点续播，不设重试次数上限。
- 自动联播下一集，并记住用户手动选择的音轨、字幕偏好（找不到同款轨道时回退默认）。
- 快进 / 快退长按加速，显示目标时间和 `X2 / X4 / X8` 倍速（不显示加减秒数）。
- 切换视频时对 HLS 磁盘缓存做 LRU 清理，避免长期占用电视存储。
- 缓存分段进度条、原画优先、音轨/字幕偏好等均为针对远程 NAS 与老电视场景的定制优化。

### 老电视适配

- **minSdk 19（Android 4.4）**，使用 Multidex 兼容旧系统。
- 所有依赖均锁定在支持 API 19 的版本：
  - OkHttp 固定 `3.12.13`（3.13.0+ 要求 Android 5.0/API 21）；
  - IjkPlayer `0.8.8`；
  - Glide `4.16.0`；
  - 不使用 `java.time`、`java.util.stream`、`java.util.Optional` 等 Java 8+ 运行时 API。
- 封面按显示尺寸降采样解码，避免老电视加载 4K 原图时 OOM 或卡顿。
- 大卡片焦点描边 + 缩放动画，方向键导航，无需触摸屏或鼠标。
- 横屏沉浸式界面，支持 Android TV Leanback 启动器入口。
- 内置 ABI：`armeabi-v7a`（老电视 / 盒子）与 `x86`（模拟器调试）；不包含 `arm64-v8a` 播放器库。

---

## 使用说明

1. 下载并安装 APK（需要允许安装未知来源应用）。
2. 首次启动自动搜索局域网内的飞牛 NAS；搜索不到时可手动输入 IP/域名和端口。
3. 使用手机扫描电视上的二维码登录，或直接在电视上输入账号密码。
4. 进入「媒体库」选择媒体库，继续进入目录或详情页，选择视频播放。
5. 遥控器操作：
   - 方向键：移动焦点 / 浏览；
   - OK / 确认：选择、播放、暂停；
   - 返回键：返回上一级；
   - 播放页左右方向键：快退 / 快进（长按加速）；
   - 菜单键 / 上方向键：打开播放设置（清晰度、音轨、字幕、倍速）；
   - 主页菜单键：打开设置（更换服务器、重新登录）。

---

## 构建

### 环境要求

- JDK 17
- Android SDK：`compileSdk 34`、`targetSdk 34`、`minSdk 19`
- Gradle Wrapper 8.7（仓库已包含 `gradlew` / `gradlew.bat`）

### 命令行构建

```bash
# 确保已设置 ANDROID_HOME / ANDROID_SDK_ROOT，或在根目录创建 local.properties
./gradlew assembleDebug

# Windows
gradlew.bat assembleDebug
```

构建产物：

```text
app/build/outputs/apk/debug/app-debug.apk
```

### 持续集成

仓库包含 `.github/workflows/build-apk.yml`：向 `main` / `master` 分支推送、提交 PR 或手动触发时，自动构建 Debug APK 并上传构建产物；非 PR 事件会创建预发布 Release。

---

## 项目结构

```text
app/src/main/java/ink/sunrui/feiniutv/
├── MainActivity.kt                 # 首页：媒体库 3 列拼贴卡片
├── BrowseActivity.kt               # 媒体库 / 目录浏览
├── BrowseAdapter.kt                # 目录卡片适配器（含观看进度）
├── PlayerActivity.kt               # 播放页：Ijk 播放、续播、恢复、轨道选择
├── AppConfig.kt                    # 动态配置（无硬编码服务器/账号）
├── MediaItem.kt / MediaLibrary.kt / Episode.kt / ItemDetail.kt
│
├── modules/
│   ├── splash/SplashActivity.kt    # 启动路由（未配置 → 扫描；无 token → 登录；否则主页）
│   ├── server/                     # 局域网发现、手动添加设备
│   ├── login/                      # 扫码 / 手动登录
│   └── detail/                     # 详情页、季/集选择
│
├── network/
│   ├── NasApiClient.kt             # 飞牛私有 API 封装（OkHttp + Gson）
│   ├── HlsProxyServer.kt           # 本地 HLS 代理、磁盘预取、缓存时间轴
│   ├── WebLoginServer.kt           # 内嵌 NanoHTTPD 登录页（手机扫码提交）
│   ├── MediaCacheStore.kt          # 媒体库本地缓存
│   └── MediaStreams.kt             # 音轨 / 字幕模型
│
├── store/                          # AppPrefs / ServerStore / AccountStore
├── ui/
│   ├── home/HomeViewModel.kt       # 首页缓存优先 + 后台差异刷新
│   └── widget/CachedProgressBar.kt # 缓存分段进度条
├── util/                           # 自然排序、网络工具、二维码生成
└── widget/                         # 拼贴封面、圆角容器、TV GridView

app/src/main/
├── AndroidManifest.xml
└── res/                            # 布局、主题、颜色、字符串资源
```

---

## 技术栈

| 层 | 选型 |
|---|---|
| 语言 | Kotlin（JVM target 1.8） |
| 架构 | MVVM + ViewBinding + LiveData + Kotlin Coroutines |
| 最低版本 | **Android 4.4（API 19）** |
| 播放器 | IjkPlayer 0.8.8（armeabi-v7a / x86） |
| 网络 | OkHttp 3.12.13 + Gson 2.8.9 |
| 图片 | Glide 4.16.0 |
| 组件 | AndroidX AppCompat / RecyclerView / ConstraintLayout / Leanback |
| 登录页 | NanoHTTPD 2.3.1（内嵌局域网服务） |
| 二维码 | ZXing Core 3.3.3 |

---

## 兼容性与已知限制

- 仅支持飞牛 NAS（fnOS）私有 API，不适用于 Emby / Jellyfin / Plex。
- 飞牛接口基于 Web 客户端方式实现，后续 fnOS 版本升级可能需要同步调整 API 适配。
- 最低 Android 4.4（API 19）；Android 4.3 及以下设备无法安装。
- 内置播放器原库仅包含 `armeabi-v7a` 和 `x86`；纯 64 位、且系统不支持 32 位应用的设备无法直接播放（需自行补充 `arm64-v8a` 的 IjkPlayer 库）。
- 播放页的缓存段仅表示本地 HLS 代理已缓存到磁盘的分段，不等同于播放器内存中的解码缓冲。
- 远程访问（DDNS / 内网穿透）延迟较高时，起播和拖动仍受实际网络带宽与 NAS 转码能力影响。
- 当前未配置按时间自动清理 HLS 缓存，仅在切换视频时做容量 LRU 清理。

---

## 隐私与安全

- 账号密码只用于登录换取 token，不在本地持久化；持久化的只有服务器地址、用户名和 token。
- 所有缓存与配置保存在 App 私有目录 / 私有 SharedPreferences 中。
- 因局域网 NAS 通常使用 HTTP，应用允许明文流量（`usesCleartextTraffic="true"`）；请仅在可信局域网或可信网络中使用。
- 提交 Issue / PR 或公开仓库前，请勿包含真实的服务器地址、账号、密码、token、截图中的敏感信息。
- 源码中不包含任何个人服务器地址或账号凭据；首次运行由用户自行配置。

---

## 许可证

当前仓库暂未附带开源许可证文件。如需公开发布或允许他人复用，请先补充 `LICENSE`（例如 MIT License）并更新本节说明。

---

## 反馈

欢迎通过 GitHub Issues 反馈问题，提交时建议附上：

- 电视 / 盒子型号与 Android 版本；
- 问题复现步骤；
- `adb logcat` 相关日志（注意删除 token、服务器地址等敏感信息）。