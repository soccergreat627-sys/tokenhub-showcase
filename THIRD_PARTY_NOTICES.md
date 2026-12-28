# 第三方材料与分发说明

TokenHub 的原创代码使用 [MIT 许可证](LICENSE)。以下第三方材料分别遵循各自的许可条款，请保留对应的版权说明与许可文件。

| 材料 | 来源和范围 | 随附文件 |
| --- | --- | --- |
| GLM 本地词表 | Zhipu AI GLM-4-32B-0414，保留普通词的字节序列，仅用于文本用量估算，不含模型权重 | [MIT 许可](src/main/resources/tokenizers/glm-4-0414/LICENSE) · [来源、版本和转换说明](src/main/resources/tokenizers/glm-4-0414/NOTICE) |
| Maven Wrapper | Apache Maven Wrapper 3.3.4 的启动脚本和配置，保留原许可声明 | [Apache License 2.0](third-party/Apache-2.0.txt) · [配置](.mvn/wrapper/maven-wrapper.properties) |
| 构建与服务依赖 | 由 Maven 及 Docker 按需下载，发布源码不含第三方二进制服务镜像 | [应用依赖](pom.xml) · [模拟上游依赖](mock-upstream/pom.xml) · [容器列表](deploy/compose.demo.yml) |

这是独立整理的源码快照。历史开发笔记、原始访问日志、机器本地配置、部分早期实验脚本和私有 Git 历史不随公开版本分发。源码中的少量旧版实验引用用于说明开发背景，以当前首页和运行手册为准。
