[返回首页](../README.md)　/　[查看接口](API.md)　/　[核对测试结果](RESULTS.md)

# 本地运行手册

## 1. 准备环境

- 在项目根目录打开终端。确认 `java -version` 与 `javac -version` 都可用，且 JDK 版本至少为 21。使用项目自带的 Maven Wrapper。
- 安装 Python 3.10+。演示和附带的主测试使用标准库。Windows 可用 `py -3.12`，其他环境可用 `python3`。
- 准备 Docker 和支持 `up --wait` 的 Compose v2 插件。优先使用系统 PATH 内的 Docker CLI。Windows 没有本机 CLI 时，脚本尝试调用 WSL 中名为 `Ubuntu` 的发行版，并在必要时启动其中的 Docker 服务。
- 这份展示版在 Windows + WSL Ubuntu 验证过。Linux、macOS 的原生 Docker 启动入口已提供，未在这些系统实测。首次使用需要访问 Maven 仓库和容器镜像源。

```bash
python scripts/demo.py --cluster
```

该命令会创建本地配置，启动 MySQL、Redis、Kafka，构建网关与模拟上游，再初始化账号、路由、价格和一个限量活动。启动终端保持运行。只体验单节点时可省去 `--cluster`。已成功构建并且代码未改动时，可加 `--skip-build`。

| 服务 | 本机端口 | 作用 |
| --- | ---: | --- |
| 网关 A | 28086 | [控制台](http://127.0.0.1:28086/console/) 与聊天 API |
| 网关 B | 28088 | [另一节点](http://127.0.0.1:28088/console/)，仅双节点 |
| 模拟上游 | 19001 | 合成流式回复和故障场景 |
| MySQL | 23317 | 演示数据库 |
| Redis | 26382 | 演示会话、限流及通知 |
| Kafka | 29094 | 额度包消息、跨实例回放唤醒 |

## 2. 登录和观察

密码由脚本随机生成，首次创建于 `deploy/demo.env`。在本地编辑器中打开，找各自对应行即可。不要把整个文件粘贴到聊天或问题单。

| 用户 | 变量名 | 适用操作 |
| --- | --- | --- |
| learner | DEMO_MEMBER_PASSWORD | 发起调用、看钱包、领取体验包 |
| admin | ADMIN_INITIAL_PASSWORD | 管理模型、路由和成员，核查账本 |
| stream_tester | DEMO_TEST_PASSWORD | 专项测试使用，运行脚本时保持空闲 |

选择对应的模型可观察不同分支。

| 模型 | 推荐操作 | 重点观察 |
| --- | --- | --- |
| demo-chat | 正常提问，尝试切换流式开关 | 用量、余额、预留、输出上限 |
| demo-deferred | 流式发送后尽快点击停止 | 等待凭证的窗口缩短为 12 秒，生成结束过快时改跑专项脚本 |
| demo-cut | 等待上游中断 | 未正常结束的异常流释放预留 |
| demo-nousage | 等待完整回答 | 无有效最终用量时标为估算 |
| demo-failover | 发送请求 | 首选模拟渠道失败时的后备尝试 |
| demo-stall、demo-mute、demo-slow | 对照无响应和慢响应 | 在途时间、截止时间与主动停止 |

体验断线时，请在开发者工具中只断开浏览器的网络，保持服务进程运行。恢复后检查 GET 的游标以及历史记录中的原请求号。模型回复较短，想稳定复现可用下面的脚本。

## 3. 检查安装

在项目根目录另开终端，按顺序执行。不要同时使用测试账号。

```bash
python scripts/example.py
python scripts/stream_resume_test.py --require-kafka --readers32
python scripts/deferred_demo.py
```

第一条使用 `learner` 的本地演示凭证。第二条会检查 6 笔调用及 5 笔扣款、32 个并发读者和双节点 Kafka 通知。第三条会分别验证提前取得凭证和等待到期估算。若要复现隔离实验的数据库参数，应在第一次启动时加入 `--capacity-db`，不要在运行中切换配置。

## 4. 离线检查和完整回归

无需账户、Docker 或供应商的 Python 检查如下。

```bash
python scripts/verify.py --offline
```

完整 Java 测试另起临时 MySQL 和 Redis，使用独立的 `tokenhub_test` 数据库。默认不自动拉取这两个测试镜像。若已启动过演示，可以直接执行最后一行。

```bash
docker pull mysql:8.0
docker pull redis:7.2
python scripts/verify.py
```

Windows 仅用 WSL Docker 时，可在 Ubuntu 里运行两条 pull 命令，再在 Windows 项目目录运行 Python。全量回归会模拟超时、进程故障、并发锁竞争，期间会看到预期内的异常日志。以测试汇总和进程退出码为准。集成脚本单独验证 Kafka，Java 回归不需要真实上游。不要将测试指向已有业务数据库。

## 5. 停止和排查

启动终端按 Ctrl+C，或从另一个终端执行第一行通知启动器退出。确认启动器退出后，再执行第二行。

```bash
python scripts/demo.py --stop
python scripts/demo.py --stop-infra
```

- **端口已占用**　先查是否已启动展示版。容器项目名为 `tokenhub-showcase`，同机重复解压也可能复用同一卷。不要盲目清理数据库。
- **登录失败**　核对当前目录下首次生成的凭证与卷是否匹配。重启不会重置既有账号，保留原始配置。重启后若会话失效，重新登录即可。
- **页面无法连接**　检查 `deploy/runtime/gateway.log`、`peer.log` 和 `mock.log`，再访问节点 A 的 [健康检查](http://127.0.0.1:28086/actuator/health)。分享日志前删除令牌和标识符。
- **环境缺失**　检查 Docker 服务、Compose 版本、端口和 JDK。首次构建失败时，先确认依赖下载成功，再尝试启动。普通演示不使用真实供应商账号。

不要把本地模拟服务暴露到公网。涉及真实模型的 `dual_live.py` 默认只列计划。显式付费模式依赖 Windows、WSL Ubuntu、已准备的镜像与私有供应商凭据，可能消耗真实额度，不属于安装步骤。
