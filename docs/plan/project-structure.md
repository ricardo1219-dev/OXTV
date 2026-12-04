# OXTV 项目结构

## 维护约定

本文件分别记录目标设计和当前仓库实况。架构、模块归属或依赖关系的决策有变化时，更新目标结构。新增、移动、重命名或删除影响结构的文件时，在同一次变更里更新当前结构。涉及功能范围、优先级或验收状态的变动时，同步更新[功能清单](feature-list.md)。

## 目标设计

Desktop 首先交付，Android 手机、平板和 TV 纳入同一设计。共享层负责业务、页面和可复用实现。各平台提供应用入口、兼容适配、系统集成和打包。目录随相应功能落地。

以下两棵目录树省略 Kotlin 包路径 `com/znyh/muti/ox/tv/`。蜘蛛兼容层保留第三方包使用的 `com.github.catvod` 包名。

```text
OXTV/
├── AGENTS.md                   仓库指引与计划更新约定
├── docs/plan/
│   ├── feature-list.md
│   └── project-structure.md
├── shared/src/
│   ├── commonMain/
│   │   ├── kotlin/
│   │   │   ├── app/             App、导航、主题、设备布局模式
│   │   │   ├── config/
│   │   │   │   ├── SubscriptionParser.kt
│   │   │   │   ├── SubscriptionRepository.kt
│   │   │   │   └── NodeConfig.kt      Node.js 订阅识别和站点映射
│   │   │   ├── site/            CMS、扩展 HTTP、分类、详情与浏览页面
│   │   │   │   ├── HttpSiteClient.kt    组装 HTTP 站点参数、补齐封面及分流取址
│   │   │   │   └── SiteResponse.kt      目录、剧集和播放响应模型
│   │   │   ├── spider/
│   │   │   │   ├── SpiderRuntime.kt         蜘蛛执行接口
│   │   │   │   ├── SpiderRuntimeRouter.kt   按源选择 JAR／DEX、Python、QuickJS、Node.js
│   │   │   │   ├── SpiderSourceClient.kt    调用参数与结果解析
│   │   │   │   └── SpiderInteraction.kt     action、网页、弹窗与回调
│   │   │   ├── network/         HTTP 客户端、请求头、DNS／代理策略、缓存
│   │   │   ├── web/             解析规则、浏览器接口和 JS 桥接协议
│   │   │   ├── storage/         文件读写、缓存、备份和数据迁移
│   │   │   ├── search/          SearchService、SearchViewModel、SearchScreen
│   │   │   ├── playback/
│   │   │   │   ├── PlaybackResolver.kt     播放地址、线路、鉴权参数
│   │   │   │   ├── PlaybackController.kt   播放状态、连播、切线、预载
│   │   │   │   ├── MediaEngine.kt          平台播放接口
│   │   │   │   └── PlayerScreen.kt         共享界面与控制条
│   │   │   ├── subtitle/        字幕加载、搜索和调整
│   │   │   ├── danmaku/         弹幕来源、同步和显示
│   │   │   ├── live/            频道、EPG、回看与时移
│   │   │   ├── library/         收藏、历史、续播和本地媒体
│   │   │   ├── remote/          遥控、投放、同步和文件传输协议
│   │   │   ├── runtime/
│   │   │   │   ├── RuntimeModule.kt             模块类型、版本和可用状态
│   │   │   │   └── RuntimeModuleRepository.kt   安装、更新和移除流程
│   │   │   └── settings/        设置模型与页面
│   │   └── composeResources/
│   │       ├── values/
│   │       ├── drawable/
│   │       └── files/web/       共享 JS 与网页遥控资源
│   ├── commonTest/              协议、搜索、缓存和播放策略测试
│   ├── jvmMain/                 共享模块的 JVM 源集
│   ├── androidMain/             共享模块的 Android 源集
│   └── iosMain/                 iOS Compose 入口
├── desktopApp/
│   ├── build.gradle.kts         依赖、原生运行库与 DMG 打包
│   └── src/
│       ├── main/kotlin/
│       │   ├── main.kt          组装依赖、启动共享 App
│       │   ├── spider/          DEX 转 JAR、类加载、蜘蛛实例生命周期
│       │   ├── network/         OkHttp、Cookie、媒体中继
│       │   ├── browser/         内嵌浏览器、JS 和事件回调
│       │   ├── storage/         应用目录、系统凭据
│       │   ├── media/           MediaMP + libmpv、视频渲染、媒体控制
│       │   ├── remote/          局域网监听、设备发现、DLNA
│       │   ├── runtime/
│       │   │   ├── python/      I01 Desktop Python 执行适配
│       │   │   ├── quickjs/     I02 Desktop QuickJS 执行适配
│       │   │   └── nodejs/      I03 Desktop Node.js 蜘蛛与订阅配置适配
│       │   └── window/          窗口、菜单、快捷键、文件选择
│       ├── main/kotlin/com/github/catvod/  Desktop 蜘蛛二进制兼容层
│       └── test/                JAR／DEX、请求头、取流和原生库测试
├── androidApp/
│   ├── build.gradle.kts         手机、平板和 TV 的应用模块
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml
│       │   ├── kotlin/
│       │   │   ├── MainActivity.kt    手机和平板入口
│       │   │   ├── tv/              TV 入口、遥控器和焦点恢复
│       │   │   ├── spider/          AndroidSpiderRuntime、ART／DEX
│       │   │   ├── network/         OkHttp、WebView Cookie、媒体中继
│       │   │   ├── browser/         WebView、JS、导航和下载回调
│       │   │   ├── storage/         应用目录、系统文件选择和凭据
│       │   │   ├── media/           Media3、播放服务、画中画
│       │   │   ├── remote/          局域网监听、设备发现、DLNA
│       │   │   ├── runtime/
│       │   │   │   ├── python/      I01 Android Python 执行适配
│       │   │   │   ├── quickjs/     I02 Android QuickJS 执行适配
│       │   │   │   └── nodejs/      I03 Android Node.js 蜘蛛与订阅配置适配
│       │   │   └── car/             Android Auto 媒体目录与控制
│       │   ├── java/com/github/catvod/  Android 蜘蛛二进制兼容层
│       │   └── res/                 TV 横幅、入口主题与系统配置
│       └── androidTest/             DEX、WebView、播放服务和 TV 焦点测试
├── iosApp/                     iOS 应用入口与后续平台适配
└── gradle/libs.versions.toml   依赖版本
```

### 关键职责

- **蜘蛛执行与交互。** Desktop 在应用 JVM 内加载 JAR，DEX 先转换。Android 用 ART 执行 DEX。共享层按 FongMi 的协议组织调用、解析结果和分发交互。A07 的网盘配置流程由蜘蛛包提供，客户端负责网页、弹窗与输入回调。
- **扩展运行时。** `shared/runtime` 管理模块状态和生命周期。Python、QuickJS、Node.js 的解释器与原生库由各端接入。QuickJS 在共用的蜘蛛调用协议上执行 FongMi 的 ES 模块和 `catvod` SDK。Node.js 的站点蜘蛛与订阅配置走各自的共享入口，共用同一平台 Node.js 模块。
- **网络、Web 和存储。** 请求策略、网页规则、文件读写和数据迁移放在 `commonMain`。平台提供 HTTP 引擎、浏览器、应用目录和系统凭据存储。共享层负责决定请求规则。Desktop 的订阅、CMS、扩展 HTTP、CatVod、解析服务和媒体中继使用同一套 OkHttp 请求适配。
- **订阅管理。** 共享层解析 FongMi `urls` 仓库、图片封装 Base64 配置和带注释的订阅 JSON，定义订阅档案、站点偏好和管理界面。平台负责读取订阅、组装运行时和保存档案。
- **站点协议。** `SpiderSourceClient` 按协议分流。CMS 和扩展 HTTP 的请求参数、JSON 响应、封面补齐和播放地址处理位于 `commonMain`。Desktop 使用 `jvmMain` 的 JAXP 解码 CMS XML，Android 接入时提供平台 XML 解码和 HTTP 请求。
- **播放。** Desktop 首选 MediaMP + libmpv，Android 首选 Media3 ExoPlayer，每端使用一个播放引擎。共享层负责播放状态、控制条、续播、连播和切源。Desktop 选型需在打包应用中验证带 Cookie 的 HLS、蜘蛛 `/chunk`、MKV 和字幕。
- **播放解析。** 共享层负责解析服务路由、静态提取和媒体响应判断。平台提供动态网页执行与请求监听，并把媒体地址和实际请求头交给已有播放链路。
- **高级音画。** 共享层提供设置模型、画质和均衡器预设、调整面板。平台负责读取设备列表、映射引擎参数并保存偏好。Apple Silicon Desktop 通过同一 libmpv 解码器将 HDR 帧输出至窗口内的 Metal EDR 图层，SDR 屏沿用 Compose 显示路径。
- **字幕。** 共享层解析 FongMi-TV 的 `subs`，处理匹配、默认选择、样式状态和双轨偏移，并提供调整面板。平台负责文件与字体、外观偏好存储和播放器字幕接口。
- **Android 设备。** 一个 `androidApp` 模块承载手机、平板和 TV。共享层提供业务与页面状态，Android 接入触控、遥控器和媒体会话。Android Auto 复用共享媒体目录与播放控制。

### Desktop JNI 兼容

- `shared` 继续通过 `SpiderRuntime` 执行蜘蛛调用。Desktop 在现有 `DesktopSpiderRuntime` 中识别 Android ARM ELF，普通 JAR 和可转换的 DEX 直接在 JVM 加载。Android 继续使用 ART。
- Desktop 在初始化前用 dex2jar 转换外层 DEX，并在收到运行时 DEX 时使用同一套进程内转换和构造器修复。两条路径在转换时兼容 Android 的 `JSONObject.getString` 类型转换和 AES/CBC 的填充名称，缓存文件按转换版本区分。兼容桥转发 JNI 调用，`unidbg 0.9.9` 与 dynarmic 运行 Android ELF。宿主保持 JVM 字节码校验，兼容桥的静态状态由每个包的类加载器承载。
- Desktop 使用旧版可复用的 Android 桩，`Context`、`Application`、`ActivityThread`、Dalvik 类加载器和 CatVod 宿主接口由当前应用提供。包级静态代理与站点代理通过带令牌的回环路径分发。包初始化生成的代理地址绑定所在类加载器。Wex 的 `GoProxy` 由包级 JNI 兼容层接入 Desktop 回环服务器，提供 `/health` 和普通 HTTP 取流中继。Wex 冷启动会限时等待域名配置写完，地址测速和选择继续由蜘蛛处理。
- Wex 配置页由 Desktop 主窗口内的 JCEF 浏览器显示，通过 CatVod 回环代理访问。页面和回调由同一个蜘蛛包处理。关闭配置页可返回原浏览位置。Desktop 提供二维码 PNG 所需的 Android Bitmap 兼容，并将蜘蛛写入的 SharedPreferences 保存在各自 Context 的应用私有目录。Android `PreferenceManager` 的默认偏好也通过该 Context 读取。
- 首个验证目标为 Apple Silicon。原生桥接调用按包串行。豆豆蜘蛛的 JNI 工作目录在每次加载时独立创建，关闭后清理。转换结果和蜘蛛应用私有数据继续使用各自的持久目录。普通蜘蛛可跨站并行，同站点的排队调用可取消。网络子会话使用独立 Cookie，随站点或包的宿主关闭。类加载隔离负责类身份及状态，原生故障隔离另行评估。
- A05 验证包初始化、JNI 和运行时 DEX。B01 跟踪真实站点连接，A06/B03 验证取流、中继和播放。网盘配置交互按 A07 接入蜘蛛提供的页面和回调。

## 当前仓库结构

Desktop 使用共享 Compose 的首页、搜索、详情、播放记录和设置界面。共享 `SearchViewModel` 管理推荐、首页分类与分页、搜索、剧集和播放历史。Desktop 提供海报下载、解码和缓存，播放由 MediaMP 承载。Android、iOS 入口当前沿用模板。下图列出已实现流程涉及的计划文件、模块与源码入口。

`DesktopServices` 按站点键提供蜘蛛配置页地址。共享 `SearchViewModel` 管理配置站点的选择，`SearchScreen` 通过首页站点菜单打开配置，交给 `DesktopBrowser` 在首页内嵌显示。`ConfigBrowserSurface` 保留 CEF 离屏帧的透明度，并转发鼠标和键盘事件。`DesktopPosters` 复用当前订阅的网络设置，分订阅缓存封面，磁盘数据存放在应用数据目录的 `image-cache` 下。设置页通过 `DesktopServices` 读取缓存大小并清理。

Desktop 入口先创建 Compose 窗口，然后在后台读取启动设置和播放记录。恢复订阅复用共享层的导入状态，首屏通过 `SubscriptionLoading` 显示等待提示。MediaMP 首次打开播放器时在后台初始化，`DesktopBrowser` 按需启动 JCEF。

`DesktopServices` 在应用数据目录维护 `subscriptions.json`，存储原始订阅输入、当前订阅和各订阅的站点偏好。旧 URL 设置按同一档案模型恢复。`SearchViewModel` 管理切换和站点筛选，Desktop 在新订阅加载成功后切换运行时。

共享播放请求保留 FongMi 的 `format`。Desktop 的 `MediaRelay` 使用同一套 OkHttp 会话处理中继鉴权和 Range。`DashManifest` 将 MPD 的资源路径改写到带令牌的回环地址，分段模板仍由 libmpv 展开。

播放页面需要执行脚本时，`DesktopPlaybackSniffer` 通过 JCEF 使用独立的离屏会话，监听媒体响应。找到地址或结束解析后关闭该会话。清单和分片继续走 `MediaRelay`，保留已观察到的鉴权请求头。

Apple Silicon 构建通过 `prepareMacMpvAudioFilters` 校验并编译 FFmpeg 8.0.4 的滤镜库。生成的运行时 JAR 沿用 MediaMP 0.5.3 的 libmpv 和解码库，替换同一 ABI 的 `libavfilter`，并随应用提供均衡器需要的滤镜及 LGPL 许可证。

Desktop 在 `type: 3` 入口按 API 类型分流。Python 站点各用一个 CPython 进程，通过标准输入输出交换消息。QuickJS 站点各用一个 QuickJS 上下文，通过模块加载器解析站点脚本、相对依赖和应用内的 `catvod` SDK。Python 与 QuickJS 通过 `SpiderNetwork` 复用 Desktop OkHttp 会话，通过 `MediaRelay` 处理站点代理。订阅切换会释放运行时，站点的持久数据跨启动保留。Android 接入时继续使用同一 `SpiderRuntime` 接口。

Apple Silicon 打包时，Gradle 的 `prepareMacPython` 获取并校验固定版本的 CPython 归档，在生成 JVM 运行时后复制到应用包的 `Contents/runtime/Contents/Home/oxtv-python/`。打包版从该目录启动解释器。开发启动继续支持本机 Python 和 `OXTV_PYTHON`。

`NodeConfig` 识别 `index.js.md5`，将 FongMi `/config` 返回的站点映射为 `node:` 路由。Desktop 校验两份脚本和可选签名清单，再启动一个仅侦听回环地址的 Node.js 进程。当前订阅的配置和蜘蛛调用共用该进程。`NodeBridge` 验证宿主消息令牌并处理启动、配置档案和 Cookie 回调。Apple Silicon 打包通过 `prepareMacNode` 将解释器复制到应用包的 `Contents/runtime/Contents/Home/oxtv-node/`。

```text
OXTV/
├── .codex/
│   └── config.toml               本地 Compose Hot Reload MCP 配置
├── docs/
│   └── plan/
│       ├── feature-list.md
│       └── project-structure.md
├── shared/
│   ├── build.gradle.kts
│   └── src/
│       ├── commonMain/
│       │   ├── kotlin/
│       │   │   ├── App.kt
│       │   │   ├── Greeting.kt
│       │   │   ├── GreetingUtil.kt
│       │   │   ├── Platform.kt
│       │   │   ├── config/
│       │   │   │   ├── SubscriptionParser.kt
│       │   │   │   └── NodeConfig.kt
│       │   │   ├── network/RequestRules.kt
│       │   │   ├── playback/
│       │   │   │   ├── AdvancedPlaybackSettings.kt
│       │   │   │   ├── AdvancedPlaybackPanel.kt
│       │   │   │   ├── PlaybackHistory.kt
│       │   │   │   ├── PlaybackHistoryScreen.kt
│       │   │   │   └── PlaybackLoading.kt
│       │   │   ├── site/
│       │   │   │   ├── HttpSiteClient.kt
│       │   │   │   └── SiteResponse.kt
│       │   │   ├── spider/SpiderSourceClient.kt
│       │   │   ├── subtitle/
│       │   │   │   ├── Subtitle.kt
│       │   │   │   ├── SubtitleAdjustment.kt
│       │   │   │   └── SubtitleAdjustmentPanel.kt
│       │   │   ├── search/
│       │   │   │   ├── SearchService.kt
│       │   │   │   ├── SearchViewModel.kt
│       │   │   │   ├── SearchScreen.kt
│       │   │   │   ├── SubscriptionLibrary.kt
│       │   │   │   ├── SubscriptionManagement.kt
│       │   │   │   └── CatalogViews.kt
│       │   │   ├── ui/OxTheme.kt、OxIcon.kt
│       │   │   └── web/PlaybackResolver.kt
│       │   └── composeResources/drawable/compose-multiplatform.xml
│       ├── androidMain/kotlin/Platform.android.kt
│       ├── jvmMain/kotlin/
│       │   ├── Platform.jvm.kt
│       │   └── site/CmsXml.kt
│       ├── iosMain/kotlin/
│       │   ├── MainViewController.kt
│       │   └── Platform.ios.kt
│       ├── commonTest/kotlin/
│       │   ├── PlaybackHistoryTest.kt
│       │   ├── PlaybackResolverTest.kt
│       │   ├── SharedCommonTest.kt
│       │   ├── SearchServiceTest.kt
│       │   ├── SubtitleAdjustmentTest.kt
│       │   └── SubscriptionTest.kt
│       ├── androidHostTest/kotlin/SharedLogicAndroidHostTest.kt
│       ├── jvmTest/kotlin/SharedLogicDesktopTest.kt
│       └── iosTest/kotlin/SharedLogicIOSTest.kt
├── desktopApp/
│   ├── build.gradle.kts
│   ├── vendor/
│   │   ├── legacy-android/     Android 桩、来源说明与许可
│   │   └── mpv/
│   │       ├── compile-mac-avfilter.sh
│   │       ├── compile-mac-edr.sh
│   │       ├── macos-edr.patch    MediaMP macOS 渲染器接入补丁
│   │       └── macos_edr.h        AppKit、Metal 与 IOSurface 显示桥
│   └── src/
│       ├── main/packaging/macos/OXTV.icns
│       ├── main/kotlin/
│       │   ├── com/znyh/muti/ox/tv/
│       │   │   ├── main.kt
│       │   │   └── desktop/
│       │   │       ├── DesktopServices.kt
│       │   │       ├── DesktopPlaybackHistory.kt
│       │   │       ├── DesktopPlaybackSettings.kt
│       │   │       ├── DesktopPosters.kt
│       │   │       ├── DesktopBrowser.kt
│       │   │       ├── DesktopPlaybackSniffer.kt
│       │   │       ├── ConfigBrowserSurface.kt
│       │   │       ├── DesktopSpiderRuntime.kt
│       │   │       ├── SpiderNetwork.kt
│       │   │       ├── python/DesktopPythonRuntime.kt
│       │   │       ├── quickjs/
│       │   │       │   ├── DesktopQuickJsRuntime.kt
│       │   │       │   └── QuickJsHost.kt
│       │   │       ├── nodejs/
│       │   │       │   ├── DesktopNodeRuntime.kt
│       │   │       │   ├── NodeBridge.kt
│       │   │       │   └── NodeBundle.kt
│       │   │       ├── DesktopNativeBridge.kt
│       │   │       ├── DesktopGoProxy.kt
│       │   │       ├── DexConstructors.kt
│       │   │       ├── DesktopNetwork.kt
│       │   │       ├── MediaRelay.kt
│       │   │       ├── DashManifest.kt
│       │   │       ├── DesktopSubtitleControls.kt
│       │   │       ├── MacosHdrBridge.kt
│       │   │       └── DesktopPlayer.kt
│       │   ├── android/
│       │   │   ├── app/ActivityThread.kt、Application.kt
│       │   │   ├── content/Context.kt
│       │   │   └── graphics/Bitmap.kt、graphics/drawable/、view/、widget/  Android 类型兼容
│       │   ├── dalvik/system/DexClassLoader.kt
│       │   └── com/github/catvod/
│       │       ├── Proxy.kt
│       │       ├── Runtime.kt
│       │       ├── crawler/Spider.kt
│       │       ├── net/Net.kt
│       │       └── utils/Local.kt
│       ├── main/java/
│       │   ├── android/content/SharedPreferences.java
│       │   ├── android/preference/PreferenceManager.java
│       │   └── com/github/unidbg/linux/android/dvm/jni/GuestFileAccess.java
│       ├── main/java/com/znyh/muti/ox/tv/desktop/quickjs/
│       │   ├── Crypto.java
│       │   └── HtmlQuery.java
│       ├── main/resources/
│       │   ├── compat/native-bridge.jar
│       │   ├── python/
│       │   │   ├── worker.py
│       │   │   ├── base/spider.py
│       │   │   ├── runtime/loader.py
│       │   │   └── LICENSE、README.md
│       │   ├── quickjs/
│       │   │   ├── js/lib/      FongMi SDK 和 Desktop 宿主模块
│       │   │   ├── js/vendor/   蜘蛛可导入的 JS 工具
│       │   │   └── LICENSE、README.md
│       │   └── nodejs/
│       │       ├── bootstrap.js
│       │       └── LICENSE、README.md
│       └── test/kotlin/
│           ├── DesktopNetworkTest.kt
│           ├── DesktopServicesTest.kt
│           ├── DesktopNodeRuntimeTest.kt
│           ├── DesktopPlaybackSettingsTest.kt
│           ├── SpiderRuntimeTest.kt
│           └── MediaRelayTest.kt
├── androidApp/
│   ├── build.gradle.kts
│   ├── proguard-rules.pro
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── kotlin/MainActivity.kt
│       └── res/
├── iosApp/
│   ├── Configuration/Config.xcconfig
│   ├── iosApp.xcodeproj/
│   └── iosApp/
│       ├── iOSApp.swift
│       ├── ContentView.swift
│       ├── Info.plist
│       ├── Assets.xcassets/
│       └── Preview Content/
├── gradle/
│   ├── gradle-daemon-jvm.properties
│   ├── libs.versions.toml
│   └── wrapper/
├── .gitignore
├── AGENTS.md
├── README.md
├── build.gradle.kts
├── gradle.properties
├── gradlew
├── gradlew.bat
└── settings.gradle.kts
```

Gradle 工程包含 `:shared`、`:desktopApp` 和 `:androidApp`，iOS 应用由 Xcode 工程启动。Desktop 使用 MediaMP `0.5.3` 和 libmpv。Compose Multiplatform 固定在 `1.12.2`，该版本的 Skiko 保留 MediaMP 使用的渲染接口。本地 `.codex/config.toml` 通过 `:desktopApp:hotMcpServer` 接入热重载 MCP，由仓库忽略规则排除。详见[工程设置](../../settings.gradle.kts)、[版本目录](../../gradle/libs.versions.toml)和[启动说明](../../README.md)。
