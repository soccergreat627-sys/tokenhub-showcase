[返回首页](../README.md) · [本地运行](RUNBOOK.md) · [验证记录](RESULTS.md)

# 三家模型与运行环境

## 在哪里配置

用用户账号进入「调用台」，从左上角选模型。用管理员账号进入「模型与渠道」配置渠道、路由、输出上限与售价。管理员如需发起调用，请先创建用户账号，设置密码并分配额度。

| 项目中的接入预设 | 模型 ID | 项目所用的兼容接口基础地址 |
| --- | --- | --- |
| 智谱 AI | `glm-4-flashx-250414` | `https://open.bigmodel.cn/api/paas/v4` |
| 阿里云百炼 | `qwen-flash` | `https://dashscope.aliyuncs.com/compatible-mode/v1` |
| 讯飞星火 | `spark-x2.6` | `https://maas-api.cn-huabei-1.xf-yun.com/v2` |

这些是项目使用的配置。实际接入前，按账号地域、已开通模型及合同核对地址、模型 ID 和进价。

**停止后核账**　[计量策略](../src/main/java/com/tokenhub/billing/ProviderMetering.java) 按路由实际使用的上游模型 ID 选择。百炼可用有效的响应头请求号关联另行提供的审计记录。智谱 FlashX 仅在满足隔离与归属条件时采用分钟总量，其他情况可用本地分词估算。讯飞缺少逐笔凭证时使用通用文本估算。延迟结算只提供等待证据的时间，不保证获得真实用量。

**本地体验**　运行 `python scripts/demo.py --cluster` 后，三条路由全部指向本机服务。界面显示「本地体验」，模型目录返回 `localSimulation: true`。回答来自固定示例，输入和输出每百万 Token 分别按 1 和 2 个体验额度结算，不能用作供应商报价。启动器会补齐旧版展示卷中的缺失配置，保留账号、已发密钥、历史流水和自定义价格。故障注入模型只供专项测试账号使用。

**独立部署**　使用 `production` 配置和独立基础服务。此环境不会自动创建演示账号和渠道。请勿复用本地体验的数据卷或凭据。服务只监听回环地址，对外访问还需由部署方配置 TLS 入口、访问控制和流式转发。

## 生产配置检查清单

1. 准备独立 MySQL 库 `tokenhub_prod`、非 root 数据库账号、开启密码的 Redis 和 Kafka。应用通过本机回环地址连接，远端服务需提供对应本机隧道。新库由 Flyway 初始化。
2. 通过服务管理器或密钥管理系统注入下表配置。生产防护会检查生效值和环境变量，不要把密码写入启动命令、源码或配置样例。
3. 使用 JDK 21+ 构建 `./mvnw -DskipTests package`，Windows 使用 `mvnw.cmd`。在独立运行目录用 `java -jar tokenhub-0.0.1-SNAPSHOT.jar` 启动，检查 `/actuator/health`。首次部署需设置管理员初始密码。
4. 管理员选择「接入渠道」中的厂商，核对地址再录入厂商密钥。确认渠道的取消能力后，在「流式策略」配置关闭上游连接。未确认能力的生产渠道不开放流式调用。断开连接后最终成本仍以供应商明细为准。
5. 新建模型，添加路由，填写准确的厂商模型 ID、优先级、输入与输出采购价，再设置面向用户的售价。每百万 Token 为一个计价单位。本机与真实地址不能混入同一个模型。使用用户账号检查模型列表及权限后，再按授权额度进行真实试用。

| 环境变量 | 用途 |
| --- | --- |
| `SPRING_PROFILES_ACTIVE` | 设为 `production` |
| `DB_USER`、`DB_PASSWORD`、`REDIS_PASSWORD` | 独立凭据，密码至少 16 位且至少 8 种字符 |
| `DB_PORT`、`REDIS_PORT`、`KAFKA_PORT` | 默认 3306、6379、9092，勿使用演示服务端口 |
| `TOKENHUB_SESSION_SECRET`、`PROVIDER_MASTER_KEY` | 分别生成 32 个随机字节后用 Base64 编码。必须相互独立，多节点共享同一套值，妥善备份 |
| `ADMIN_INITIAL_PASSWORD` | 首次初始化管理员，16 至 120 位，与数据库和 Redis 密码不同 |
| `TOKENHUB_ALLOWED_PROVIDER_HOSTS` | 仅列实际使用的域名，用英文逗号分隔，例如 `open.bigmodel.cn,dashscope.aliyuncs.com,maas-api.cn-huabei-1.xf-yun.com` |
| `PROCUREMENT_DAILY_PER_PROVIDER`、`PROCUREMENT_PER_ATTEMPT` | 每渠道每日采购预算和单次尝试上限，两者均应为正数，单次上限不得超过日预算 |

## 不付费验证生产配置

打包后运行 `python scripts/check_production.py`。脚本在临时 Docker 容器中启动独立依赖，使用随机凭据运行生产配置，检查三家渠道录入、加密存储、角色隔离、两种签发方式和停用后拒绝访问。要求已准备 MySQL 8、Redis 7.2 和 Kafka 3.9.2 镜像。脚本不发起模型生成，也不验证供应商账号余额、模型可用性或真实扣费。

参考 [生产配置](../src/main/resources/application-production.yaml)、[启动检查](../src/main/java/com/tokenhub/config/ProductionGuard.java)、[域名白名单](../src/main/java/com/tokenhub/config/ProductionProviderPolicy.java) 和 [隔离验证脚本](../scripts/check_production.py)。
