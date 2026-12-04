# Desktop Android 兼容组件

`stubs.jar` 基于旧版 OXTV 的 `assets/jvm/stubs.jar`，保留 Android 和 AndroidX 类型及少量 CatVod 兼容类型。当前应用提供 Context、Application、ActivityThread、Dalvik 类加载器和 CatVod Spider。

`src/main/resources/compat/native-bridge.jar` 来自旧版 OXTV 的同名文件。其中的桥接类在每个原生蜘蛛包的类加载器中加载。旧版的 GuestFileAccess 源码由应用类加载器加载，和 unidbg 的包级 API 使用相同类身份。Unidbg 依赖和 macOS 仿真器动态库由 Gradle 解析。

沿用旧版 OXTV 的 GPL-3.0 许可证。见同目录 LICENSE。
