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
│   │   │   │   └── NodeConfigRuntime.kt      Node.js 订阅配置执行接口
│   │   │   ├── site/            CMS、扩展 HTTP、分类、详情与浏览页面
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
│       ├── main/java/com/github/catvod/  Desktop 蜘蛛二进制兼容层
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
- **扩展运行时。** `shared/runtime` 管理模块状态和生命周期。Python、QuickJS、Node.js 的解释器与原生库由各端接入。Node.js 的站点蜘蛛与订阅配置走各自的共享入口，共用同一平台 Node.js 模块。
- **网络、Web 和存储。** 请求策略、网页规则、文件读写和数据迁移放在 `commonMain`。平台提供 HTTP 引擎、浏览器、应用目录和系统凭据存储。Desktop 的 Ktor 与 CatVod 请求共用 OkHttp 配置。
- **播放。** Desktop 首选 MediaMP + libmpv，Android 首选 Media3 ExoPlayer，每端使用一个播放引擎。共享层负责播放状态、控制条、续播、连播和切源。Desktop 选型需在打包应用中验证带 Cookie 的 HLS、蜘蛛 `/chunk`、MKV 和字幕。
- **Android 设备。** 一个 `androidApp` 模块承载手机、平板和 TV。共享层提供业务与页面状态，Android 接入触控、遥控器和媒体会话。Android Auto 复用共享媒体目录与播放控制。

## 当前仓库结构

代码基线为 `2ca44ad`。当前仓库包含 Compose Multiplatform 模板应用、Desktop／Android／iOS 入口及示例测试。下图列出计划文件、模块配置和源码入口，图标文件按目录展示。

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
│       │   │   └── Platform.kt
│       │   └── composeResources/drawable/compose-multiplatform.xml
│       ├── androidMain/kotlin/Platform.android.kt
│       ├── jvmMain/kotlin/Platform.jvm.kt
│       ├── iosMain/kotlin/
│       │   ├── MainViewController.kt
│       │   └── Platform.ios.kt
│       ├── commonTest/kotlin/SharedCommonTest.kt
│       ├── androidHostTest/kotlin/SharedLogicAndroidHostTest.kt
│       ├── jvmTest/kotlin/SharedLogicDesktopTest.kt
│       └── iosTest/kotlin/SharedLogicIOSTest.kt
├── desktopApp/
│   ├── build.gradle.kts
│   └── src/main/kotlin/main.kt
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

Gradle 工程包含 `:shared`、`:desktopApp` 和 `:androidApp`，iOS 应用由 Xcode 工程启动。Compose Multiplatform 版本为 `1.13.0`。本地 `.codex/config.toml` 通过 `:desktopApp:hotMcpServer` 接入热重载 MCP，由仓库忽略规则排除。详见[工程设置](../../settings.gradle.kts)、[版本目录](../../gradle/libs.versions.toml)和[启动说明](../../README.md)。
