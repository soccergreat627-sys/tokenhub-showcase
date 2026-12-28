<p align="center"><img src="docs/assets/header.svg" width="100%" alt="TokenHub · 多厂商大模型 API 中转站"></p>

<div align="center">

**TokenHub 用一个兼容 OpenAI Chat Completions 的接口接入智谱、百炼和讯飞，支持断线续传与逐笔核账。**

![Java 21+](docs/assets/badges/java.svg) ![Spring Boot 4](docs/assets/badges/spring-boot.svg) ![MySQL 8](docs/assets/badges/mysql.svg) ![Redis 7.2](docs/assets/badges/redis.svg) ![Kafka 3.9](docs/assets/badges/kafka.svg)

[快速开始](#快速开始) · [界面导览](docs/GALLERY.md) · [API 示例](docs/API.md) · [架构与源码](docs/ARCHITECTURE.md) · [实测报告](docs/RESULTS.md) · [MIT](LICENSE) · [English](README.en.md)

</div>

[![本地调用台演示：流式回复中途断网，客户端按 SSE 游标继续接收，原请求号保持不变](docs/assets/resume.gif)](docs/GALLERY.md)

**看右侧的请求追踪。** 点击「断网重连」后，请求编号保持不变，SSE 游标从断点继续。结算后点击「同键重试」，网关返回 `409` 和原单号。两个验证按钮仅在本地演示中提供。

## 核心能力

| 关心的问题 | TokenHub 的处理方式 |
| --- | --- |
| 如何接入多个厂商？ | 用 **模型路由** 选择渠道和价格版本。上游异常时，按**超时与冷却**策略在允许切换的阶段尝试后备渠道。 |
| 断网后会重新生成吗？ | **生成与交付分离**。浏览器用请求号或 **`X-Stream-Ref`** 找回原单，按 **SSE 游标跨节点续传**。已结束的回复可回放 24 小时。 |
| 并发、重试会多扣钱吗？ | **MySQL 条件预留**保护共享钱包，**`Idempotency-Key`** 拦截重复提交，**流水唯一约束**防止同一笔请求重复扣款。 |
| 主动停止后怎么计费？ | 进入 **`STOPPING`** 后继续交付尾段。若缺少最终用量，按厂商策略**延迟结算**，优先核验逐笔凭证，到期仍无凭证则标明估算依据。 |
| 节点退出后怎么办？ | 通过**心跳与租约**识别失联节点，恢复任务核对上游回执、回放完整性和订单状态，再结算或释放预留。 |
| 谁能调用模型？ | **角色隔离**。管理员开通账户、配置渠道和额度。开发者自助创建、停用多把 **API Key**，也可由管理员代签发。 |
| 限量体验包如何避免超发？ | 拉新和模型推广活动按份数控制补贴。**Redis Lua** 控制准入，**MySQL** 扣库存并限制每人一份，**Kafka** 异步发放到钱包。 |

## 快速开始

准备 **JDK 21+、Python 3.10+、Docker Compose v2**。本地演示使用模拟上游，无需厂商密钥，不产生真实费用。

```bash
git clone https://github.com/soccergreat627-sys/tokenhub-showcase.git
cd tokenhub-showcase
python scripts/demo.py --cluster
```

看到启动地址后打开 [节点 A](http://127.0.0.1:28086/console/) 或 [节点 B](http://127.0.0.1:28088/console/)。在本机 `deploy/demo.env` 查找随机密码，`learner` 对应 `DEMO_MEMBER_PASSWORD`，`admin` 对应 `ADMIN_INITIAL_PASSWORD`。**不要上传该文件或 `deploy/runtime/`。**

<details>
<summary>查看下载、Windows / WSL、首条请求和停止步骤</summary>

- [下载源码 ZIP](https://github.com/soccergreat627-sys/tokenhub-showcase/archive/refs/heads/main.zip) 后，在含 `pom.xml` 的目录中运行上面的最后一行。按需将 `python` 换为 `python3`。首次运行需要联网下载 Maven 依赖和容器镜像。
- Windows 优先使用本机 Docker CLI，缺少时尝试 WSL 中名为 `Ubuntu` 的发行版。无需单独安装 Maven 或前端工具链。
- 用 `learner` 登录，选择模型和示例再发送。也可另开终端执行 `python scripts/example.py`，查看请求号、正文和用量。
- 在启动终端按 Ctrl+C，等待 Java 进程退出后运行 `python scripts/demo.py --stop-infra`。该命令保留数据卷。请保管好对应的本地配置。

[运行手册](docs/RUNBOOK.md) · [接入真实厂商](docs/PROVIDERS.md) · [安全说明](SECURITY.md)

</details>

## 系统架构

![两个网关实例共享 MySQL、Redis 与 Kafka，处理额度预留、模型路由、流式交付和结算](docs/assets/architecture.svg)

生成任务持有并发名额，读者断开后 HTTP 线程可先返回。MySQL 持久化账本和加密回放页，每个节点用有容量上限的密文缓存合并并发读取。Redis 管理会话、限流和停流通知，Kafka 唤醒跨节点读者并异步发放额度包。

**沿一笔请求读源码**　[接收调用](src/main/java/com/tokenhub/controller/ChatController.java) → [额度预留](src/main/java/com/tokenhub/billing/ReservationService.java) → [流式转发](src/main/java/com/tokenhub/stream/StreamRelay.java) → [停止结算](src/main/java/com/tokenhub/billing/StopSettlements.java)

## V20 验证与复现

| 验证场景 | 实测结果 |
| --- | --- |
| [自动化回归](scripts/verify.py) | **V20 通过 497 项 Java 测试**，新增对账分组用例后当前版 **498 项全通过**。另通过 16 项 Python 测试与 4 项[前端读取器测试](scripts/console-stream.test.cjs)。 |
| [双节点独立生成](scripts/parallel_demo.py) | 单独运行两轮，每轮 **32 笔请求、32 次跨节点续传、32 笔扣款**，最终预留归零。 |
| [停流结算竞态](src/test/java/com/tokenhub/billing/ProviderStopRaceTest.java) | **32 笔模拟停流订单、64 次并发结算、0 次重复入账**。两条结算路径分别使用逐笔凭证和到期估算。 |
| [V17 真实渠道历史基线](docs/bench/V17-live.json) | 智谱、讯飞共 **160 笔真实调用，网关测试钱包 0 次重复扣款**。**144 次跨节点续传逐帧一致**。 |

<details>
<summary>查看详细测试口径与边界说明</summary>

- **V20 本地环境**使用同一台主机上的两个网关和模拟上游。32 笔独立生成单独运行两轮，完成时间 P95 分别为 3.203 秒和 3.000 秒。与全量回归并行运行时出现过客户端超时，后台 32 单最终完成。短批次不能证明持续容量。
- [32 个读者续读同一单](scripts/stream_resume_test.py)是独立的回放测试，所有读者取得相同的 92 条后续事件。旧版 V12 / V13 短流数据及性能变化见[实测报告](docs/RESULTS.md)。
- **V17 真实渠道**的 144 次续传含 16 次预热。8 笔主动停止缺少最终用量，网关使用估算，不能据此推断厂商最终扣费。该历史实验早于 V20 的并发与缓存改动。
- 在空闲的本地双节点环境中，按[运行手册](docs/RUNBOOK.md)依次验证续读、停流和独立生成。脚本使用 `stream_tester`，会在当前演示库产生测试流水。历史报告不会自动导入本机订单。
- 项目覆盖 Chat Completions 常用文本子集，由管理员开通账户。充值退款仅供沙箱实验。对外部署前仍需核验真实账单、长期容量与部署安全。

</details>

[贡献指南](CONTRIBUTING.md) · 原创代码采用 [MIT 许可](LICENSE)，第三方材料遵循[各自的许可](THIRD_PARTY_NOTICES.md)。
