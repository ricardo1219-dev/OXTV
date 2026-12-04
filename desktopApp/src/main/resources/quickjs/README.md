# QuickJS 蜘蛛兼容

`js/lib/{spider,catvod,net,dialog}.js`、`js/vendor/` 资源以及 Desktop 的 `HtmlQuery.java` 和 `Crypto.java` 来自 FongMi-TV `e296b59`。原路径分别是 `quickjs/src/main/assets/js/`、`quickjs/src/main/java/com/fongmi/quickjs/utils/HtmlQuery.java` 和 `catvod/src/main/java/com/github/catvod/utils/Crypto.java`。

`desktop-host.js` 通过 QuickJS JVM 绑定提供 FongMi 的 `catvod:host` 模块。Desktop 编译使用 Jsoup 和 JDK Base64，JS 资源保留上游的许可与署名，FongMi 的许可证见同目录 [LICENSE](LICENSE)。
