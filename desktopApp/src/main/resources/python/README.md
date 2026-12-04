# Python 蜘蛛兼容

`runtime/loader.py` 来自本地参考项目 FongMi-TV 的 `e296b59`，保留其模块命名空间、依赖加载和清理逻辑。`base/spider.py` 来自同一版本，Desktop 通过回环代理地址替换 Chaquopy 的 Java 调用，并由 `worker.py` 提供宿主网络和本地数据存储。

原路径为 `chaquo/src/main/python/runtime/loader.py` 与 `chaquo/src/main/python/base/spider.py`。沿用参考项目的 GPL-3.0 许可证，见同目录 [LICENSE](LICENSE)。
