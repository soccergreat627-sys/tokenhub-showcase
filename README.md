<p align="center"><img src="docs/assets/header.svg" width="100%" alt="TokenHub — 可断线续传、可核账的大模型网关"></p>

<div align="center">

**面向开发者的多厂商大模型 API 中转站，支持流式续传与逐笔核账。**

[快速开始](#快速开始) · [界面导览](docs/GALLERY.md) · [API 示例](docs/API.md) · [架构与源码](docs/ARCHITECTURE.md) · [厂商接入](docs/PROVIDERS.md) · [实测报告](docs/RESULTS.md) · [English](README.en.md)

[下载源码 ZIP](https://github.com/soccergreat627-sys/tokenhub-showcase/archive/refs/heads/main.zip)　 / 　Java 21+　 / 　Spring Boot 4　 / 　MySQL 8　 / 　Redis 7.2　 / 　Kafka 3.9

</div>

## TokenHub

开发者通过一套兼容 OpenAI Chat Completions 的接口调用智谱 GLM、阿里云百炼 Qwen 和讯飞星火。管理员开通账号，按模型配置路由、进价和售价。开发者可为不同应用创建独立密钥，在调用台查看每笔请求如何转发、交付和扣款。**本地演示自带模拟上游，无需大模型 API Key。**

[![开发者调用台与请求追踪](docs/assets/answer.png)](docs/GALLERY.md)

> **在本地验证一笔请求**　流式接收时点「断网重连」，观察右侧 SSE 游标从断点继续，原请求编号保持不变。成功结算后点「同键重试」，核对返回的 409 和原单号。另发一笔点「停止」，对比预留、实扣、释放预留和用量来源。

| 关心的问题 | TokenHub 的处理方式 |
| --- | --- |
| 谁可以使用模型？ | 用户可自行创建、停用多把 API Key，也可由管理员签发。管理账号只负责运营，不能参与模型调用。 |
| 网络闪断会再次生成吗？ | 生成与交付分离。已保存的 SSE 事件按序补读，支持跨节点恢复，已结束回复可回放 24 小时。 |
| 并发请求怎样共享钱包？ | 调用前按可用额度做条件预留，调用后按价格版本结算，请求幂等键和唯一流水分别处理两类重复。 |
| 用户点停，最后的用量没收到？ | 等待可核验的用量凭证，到期仍缺凭证则按适用规则估算。账单分别标明用量来源、停止原因和扣款状态。 |
| 供应商出故障怎么办？ | 按优先级路由，在允许切换的阶段尝试后备渠道。支持超时、冷却、采购预算与独立成本记录。 |
| 怎样控制拉新和模型推广的补贴？ | 每场限量额度包设置份数与单份额度，每人限领一次。Redis Lua 控制准入，MySQL 确认库存和订单，Kafka 异步发放到通用钱包。 |
| 节点退出后，预留会一直占用吗？ | 节点心跳与租约识别失联实例，后台核查回执、回放完整性和请求状态，决定结算或释放。 |

## 快速开始

准备 **JDK 21 或更高版本、Python 3.10+、Docker Compose v2**。首次构建需要联网下载 Maven 依赖和容器镜像。Windows 使用本机 Docker CLI 或 WSL 的 Ubuntu。无需安装 Node.js、前端工具链或系统 Maven。

```bash
git clone https://github.com/soccergreat627-sys/tokenhub-showcase.git
cd tokenhub-showcase
python scripts/demo.py --cluster
```

如果系统只提供 `python3`，请将命令中的 `python` 换成 `python3`。下载 ZIP 的用户直接在解压后含有 `pom.xml` 的目录运行最后一行。等终端打印控制台地址，再打开 [节点 A](http://127.0.0.1:28086/console/) 或 [节点 B](http://127.0.0.1:28088/console/)。

| 入口 | 用户名 | 在本机 `deploy/demo.env` 中查找密码 |
| --- | --- | --- |
| 开发者中心 | `learner` | `DEMO_MEMBER_PASSWORD` |
| 管理控制台 | `admin` | `ADMIN_INITIAL_PASSWORD` |
| 隔离的演示测试 | `stream_tester` | `DEMO_TEST_PASSWORD` |

首次启动会生成随机密码和本地调用凭证。不要上传 `deploy/demo.env` 或 `deploy/runtime/`。保留它们以便下次访问原数据卷。

**在网页体验**　用户登录后从左上角选择智谱 GLM、百炼 Qwen 或讯飞星火，点击示例再发送。三款预设使用本机响应，不产生厂商费用。参数设置可切换调用密钥和调整输出上限，站内 API 文档提供可复制的代码。真实部署见 [厂商接入](docs/PROVIDERS.md)。

**跑第一条请求**　在另一个终端进入同一目录，运行以下命令。示例从本机文件读取演示密钥，输出请求号、正文、用量和结束标志。

```bash
python scripts/example.py
```

**验证断线恢复**　保持双节点运行，让测试账号空闲。以下脚本只针对预置的本机模拟路由，运行时会产生演示流水。

```bash
python scripts/stream_resume_test.py --require-kafka --readers32
python scripts/deferred_demo.py
```

**停止**　在启动终端按 Ctrl+C。等 Java 进程退出后，执行 `python scripts/demo.py --stop-infra` 停止配套容器并保留数据卷。端口、运行条件、复测与常见问题见 [运行手册](docs/RUNBOOK.md)。

## 界面预览

| 模型与渠道 | 调用历史 |
| --- | --- |
| [![模型与渠道](docs/assets/models.png)](docs/assets/models.png) | [![按调用结果和扣款状态筛选](docs/assets/history.png)](docs/assets/history.png) |
| 渠道状态、模型路由与价格 | 调用结果、计费来源与历史回放 |

[浏览站内 API 文档、密钥管理、手机端、额度包与对账界面 →](docs/GALLERY.md)

## 系统结构

![两个网关实例共享 MySQL、Redis 与 Kafka，处理额度预留、模型路由、流式交付和结算](docs/assets/architecture.svg)

同一套 Spring Boot 应用可运行多个实例。生成任务接管并发名额，客户端断开后，原 HTTP 线程可先返回。MySQL 持久化账本和加密回放页，每个节点用有容量上限的短时密文缓存合并重复读取。Redis 负责会话、限流和停止通知，Kafka 异步发放额度包并唤醒等待回放的节点。

第一次读源码，建议从 [ChatController](src/main/java/com/tokenhub/controller/ChatController.java) 进入，再读 [额度预留](src/main/java/com/tokenhub/billing/ReservationService.java)、[流式中转](src/main/java/com/tokenhub/stream/StreamRelay.java) 和 [停止结算](src/main/java/com/tokenhub/billing/StopSettlements.java)。[逐模块阅读路线](docs/ARCHITECTURE.md) 给出了关键数据表、事务边界和测试入口。

## 验证与复现

[V20 双节点复测](docs/RESULTS.md)涵盖了 32 个读者续读同一单，以及 32 笔独立生成分别跨节点续读。后者单独运行两轮均逐笔核对通过，与全量回归同时运行时出现过超时。

### 历史实验与复现入口

下表保留对应版本的实验记录。V20 调整了生成线程与回放缓存，旧版耗时和连接借用次数不能代表本版性能。

| 实验 | 条件 | 观察结果 |
| --- | --- | --- |
| [V17 真实渠道](docs/bench/V17-live.json) | 智谱、讯飞各两轮，本机双 JVM，每轮 32 个并发客户端，另有预热与对照 | 160 个请求对应 160 条测试扣款，144 次跨节点续传逐帧一致，其中 128 次来自并发批次 |
| [V12 → V13 流式写入](docs/RESULTS.md) | 本机模拟短流，32 并发，每版持续 60 秒 | 端到端 P95 从 967 ms 降至 665 ms，每单平均借用数据库连接从 11.09 次降至 8.01 次 |
| [停流并发结算](src/test/java/com/tokenhub/billing/ProviderStopRaceTest.java) | 32 笔模拟停止订单，64 次并发结算 | 32 笔扣款，无重复入账 |
| [额度发放](src/test/java/com/tokenhub/packs/PackTest.java) | 绕过 Redis 的服务层测试，20 人抢 5 份，每单并发发放 8 次 | 成交 5 单，每单到账一次 |

**如何解读**　真实渠道的上游尝试峰值为智谱 32、讯飞 16。8 笔真实停流均使用估算，缺少对应的最终供应商逐笔账单。模拟短流的耗时不能用于预测真实模型响应速度。详细口径、版本差异与复现步骤见 [实验记录](docs/RESULTS.md)。

## 项目范围

这是可本地运行的 Java 工程实践项目，暂未开放自助注册或线上运营。协议覆盖 Chat Completions 的常用文本子集。充值退款仅为沙箱实验，供应商审计文件需要自行提供。上线前仍需完成真实账单核验、长期容量测试和部署安全评估。

- [接口与回放示例](docs/API.md)　[本机运行和测试](docs/RUNBOOK.md)　[安全与数据边界](SECURITY.md)
- [贡献指南](CONTRIBUTING.md)　[第三方许可与分发说明](THIRD_PARTY_NOTICES.md)
