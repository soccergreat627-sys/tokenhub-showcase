[返回首页](../README.md)　/　[接口与游标](API.md)　/　[验证结果](RESULTS.md)

# 从一次请求读懂 TokenHub

TokenHub 是面向开发者的多厂商 API 中转站，采用模块化单体设计。每个 Spring Boot 实例都能处理用户请求，实例间共享数据库、Redis 和 Kafka。为便于本机复现，演示会在同一台电脑上启动两个 JVM 和一个模拟上游。

![架构图](assets/architecture.svg)

## 1. 一笔调用的生命周期

| 顺序 | 入口 | 需要读懂的决策 |
| --- | --- | --- |
| 1 | [WebConfig](../src/main/java/com/tokenhub/config/WebConfig.java) · [ConsoleSessions](../src/main/java/com/tokenhub/service/ConsoleSessions.java) | 控制台密码登录后核对签名令牌、Redis 会话与账号状态。SDK 请求使用独立的用户密钥。 |
| 2 | [RateLimiter](../src/main/java/com/tokenhub/redis/RateLimiter.java) · [enter.lua](../src/main/resources/lua/enter.lua) | IP、节点、单把密钥的请求速率和在途数作用不同。只对新聊天占用聊天名额，避免停止与补读也被堵住。 |
| 3 | [ChatController](../src/main/java/com/tokenhub/controller/ChatController.java) · [CostCalculator](../src/main/java/com/tokenhub/billing/CostCalculator.java) | 绑定价格版本，限制最大输出。调用前使用请求字节数及最大输出计算预留，最终按适用的用量来源结算。 |
| 4 | [ReservationService](../src/main/java/com/tokenhub/billing/ReservationService.java) · [WalletMapper](../src/main/java/com/tokenhub/mapper/WalletMapper.java) | [ReserveCommand](../src/main/java/com/tokenhub/billing/ReserveCommand.java) 显式传入客户端流引用和限流名额编号。唯一约束拦截重复请求，再按可用余额条件原子预留，失败回滚。 |
| 5 | [RouteSelector](../src/main/java/com/tokenhub/upstream/RouteSelector.java) · [UpstreamCaller](../src/main/java/com/tokenhub/upstream/UpstreamCaller.java) | 按优先级取最多三个候选，先记尝试再发请求。候选共享总时限，已开始交付的回答不切换供应商拼接。 |
| 6 | [StreamRelay](../src/main/java/com/tokenhub/stream/StreamRelay.java) · [MemberStream](../src/main/java/com/tokenhub/stream/MemberStream.java) | Servlet 线程预读并保存首段，再将后续生成与结算交给后台虚拟线程。写响应时检测到客户端断开，原线程即可返回。 |
| 7 | [SettlementService](../src/main/java/com/tokenhub/billing/SettlementService.java) · [ReconciliationService](../src/main/java/com/tokenhub/service/ReconciliationService.java) | 钱包扣款、预留释放和流水写入在事务内完成。后台另查流水、订单与余额之间的约束。 |

**举例**　余额 10 元，预留 7 元时，可用额度为 3 元。此时又有一笔要预留 7 元，MySQL 条件更新不会成功。第一笔最终费用为 2 元时，余额变成 8 元，预留回到 0 元。若这笔业务在未产生用户费用时失败，则只释放原先的 7 元。

## 2. 区分四个编号

| 编号 | 标识对象 | 使用方式 |
| --- | --- | --- |
| Idempotency-Key | 调用方的一次业务意图 | 由调用方生成，在同一 API Key 下防止重复提交。 |
| X-Request-Id | 网关请求单 | 用于跨节点补读、停止、查历史和查账。 |
| attempt_id | 一次上游尝试 | 可与多个候选路由的实际结果对应。一笔请求可能有多条尝试。 |
| SSE id | 原单中的事件位置 | 处理完一条完整事件再更新。after=7 表示从第 8 条起读取。 |

客户端还可预先设置 `X-Stream-Ref`，在尚未取得网关请求号就断网时找回原流。`X-Gateway-Node` 标识当前响应的交付节点。续传时它可能与生成节点不同。

## 3. 断线、主动停止和供应商故障

| 情况 | 生成和交付 | 计费处理 |
| --- | --- | --- |
| 下游网络断开 | 后台生成继续，恢复后只读原单 | 成功保存的完整回答按原单结算，不重复采购 |
| 主动停止被受理 | 停止与正常收尾通过数据库条件更新竞争，保存可交付的完整尾段 | 有最终用量按回执，缺少用量且已交付正文的适用订单进入待核账 |
| 上游异常中断 | 已经输出后不再换模型续写 | 缺少完整回答时释放用户预留，供应商成本待核 |
| 完整回答但缺用量 | 正常结束与缺失回执分别记录 | 可计费时只按保守输出估算，明确标示来源 |
| 发送前已本地超时 | 调用未发出 | 该次尝试的供应商费用为 0。发送后超时则可能未知 |

### 谁持有并发名额

[CallAdmission](../src/main/java/com/tokenhub/interceptor/CallAdmission.java) 将节点和 API Key 的释放操作一并移交给流式任务。任务在收尾时释放一次，移交前的异常由请求清理路径处理。这样，读者断开后 HTTP 线程无需等待生成结束，上游任务结束前依然占用并发名额。跨节点停止由 [StreamStops](../src/main/java/com/tokenhub/stream/StreamStops.java) 通过 Redis Pub/Sub 通知，生成节点还会定期核对数据库。关闭读取连接无法保证厂商立刻停算。

### 回放从哪里读

- **持久化**　[MemberStream](../src/main/java/com/tokenhub/stream/MemberStream.java) 立即提交首段正文。后续页按时间、事件数或字符数触发提交，当新页的起始事件号达到 65 时，定时窗口从 65 ms 放宽至 125 ms，以部分交付延迟换取更少的小事务。[ReplayStore](../src/main/java/com/tokenhub/stream/ReplayStore.java) 仍把加密页写入 MySQL，保留 24 小时。长流写入仍需评估数据库容量。
- **多读者补读**　每条连接先核验归属和保留期。[ReplayReadCache](../src/main/java/com/tokenhub/stream/ReplayReadCache.java) 按请求号、游标和通知版本合并同节点并发读取，缓存状态与密文页。每节点 16 个分片，每片按估算大小限 1 MiB。活动快照缓存 150 ms，完整成功的快照缓存 30 秒。缓存过期或未命中时回查 MySQL。
- **通知与恢复**　[ReplayHints](../src/main/java/com/tokenhub/stream/ReplayHints.java) 用 Kafka 唤醒补读节点，漏通知可轮询恢复。崩溃恢复核账直接验证数据库中的回放页与结束帧，绕过读缓存。

### 两层状态

请求主状态依次为 `RESERVED`、`IN_FLIGHT`，最终为 `SUCCEEDED` 或 `FAILED`。原因字段可标记 `STOPPING`、`FINALIZING` 和 `AWAITING_USAGE` 等阶段。已完成计费的主动停止订单可以同时出现 `SUCCEEDED` 与 `CLIENT_STOP`。判断是否完整回答、如何计费和供应商成本是否已知，要分别查看终止原因、用量来源与尝试记录。

### 证据与估算

- [ProviderMeteringStrategy](../src/main/java/com/tokenhub/billing/ProviderMeteringStrategy.java) 按实际选中渠道的上游模型匹配 Spring 策略。智谱 FlashX 启用有界文本采集和分词估算，百炼 Qwen 校验审计请求号并保存可选缓存价，星火等其他模型默认使用文本估算。新增策略可独立注册，已有的智谱分钟账单和风险表继续保留。
- [StopSettlements](../src/main/java/com/tokenhub/billing/StopSettlements.java) 先锁订单，再由 [StopSettlementRepository](../src/main/java/com/tokenhub/billing/StopSettlementRepository.java) 锁定凭证并映射为类型化记录。状态变更和钱包扣款在同一事务完成。优先使用有效逐笔证据，缺少时等待到期。代码默认等待 120 秒，本机演示调整为 12 秒。
- [BailianAudit](../src/main/java/com/tokenhub/billing/BailianAudit.java) 支持导入按请求标识对齐的审计材料。[GlmMinute](../src/main/java/com/tokenhub/billing/GlmMinute.java) 对受控独占渠道核对已结算分钟账单。仅剩一笔未知才可归属差额总量，不能据此拆出真实输入和输出。
- [GlmTokenizer](../src/main/java/com/tokenhub/billing/GlmTokenizer.java) 使用同系列公开词表估算支持的文本。其他情况使用保守文本规则。多笔未知的分摊只供平台内部试算。等待本身不会产生证据，分词器无法观察隐藏输出或推断缓存命中。

## 4. 额度包和崩溃恢复

开发者拉新或新模型推广时，平台可以设置领取时间、总份数和每份额度。例如新装演示环境配置 20 份，每份 5 个额度，活动总补贴上限为 100。发放后进入通用钱包，当前未限定特定模型或仅限新注册账号。

[PackService](../src/main/java/com/tokenhub/packs/PackService.java) 在 Redis Lua 准入后，通过库存条件和活动、用户联合唯一键确认订单。订单表也记录待投递任务。[PackWorker](../src/main/java/com/tokenhub/packs/PackWorker.java) 发送订单号并重投未到账订单。消费端先按到账状态做条件更新，再在同一事务中写流水和增加额度。即使数据库提交成功后消费位点未提交，重复执行也无法再次到账。

[GatewayLease](../src/main/java/com/tokenhub/job/GatewayLease.java) 为每个实例续租。[RecoveryService](../src/main/java/com/tokenhub/billing/RecoveryService.java) 对失去处理者的请求重新锁单核查。可回放流要检查完整回复和回执证据，仅靠进度快照不足以证明完整交付。待核账停流由专门的结算任务接管。

## 5. 数据结构与配套组件

[Flyway 迁移目录](../src/main/resources/db/migration) 含 15 份迁移，记录钱包、回放、限量活动和供应商核账的演进。普通查询使用 MyBatis-Plus，条件更新和复杂核对也使用 MyBatis 注解 SQL 与 JdbcTemplate。

| 领域 | 主要表 |
| --- | --- |
| 身份 | users、api_keys、console_accounts |
| 定价 | models、model_pricing、model_routes、providers |
| 调用与钱包 | requests、upstream_attempts、user_wallets、wallet_ledger |
| 交付与恢复 | stream_pages、gateway_instances、stop_settlements |
| 采购与核对 | provider_statements、procurement_days、procurement_commitments、glm_stream_risk_days、glm_stream_risk_holds、glm_minutes、glm_stop_allocations |
| 发放与支付沙箱 | pack_sales、pack_orders、payment_orders、payment_events |

对照 [前端实现](../src/main/resources/static/console)、[模拟上游](../mock-upstream/src/main/java/com/tokenhub/mock)、[测试目录](../src/test/java/com/tokenhub) 和 [Maven 依赖](../pom.xml) 可继续追踪各模块。配套使用 HikariCP、Lettuce、Actuator、Micrometer、springdoc、JUnit Jupiter、MockMvc、Mockito 和 Awaitility。

## 控制台阅读入口

- [角色路由](../src/main/resources/static/console/shell.js) 与 [鉴权拦截器](../src/main/java/com/tokenhub/interceptor/ApiKeyAuthInterceptor.java) 分别处理导航和服务端授权。
- [密钥管理](../src/main/resources/static/console/keys.js) 调用 [用户接口](../src/main/java/com/tokenhub/controller/MeController.java)。签发时在 [密钥服务](../src/main/java/com/tokenhub/service/ApiKeyService.java) 内锁定用户记录，串行核对有效密钥数量。
- [调用台](../src/main/resources/static/console/studio.js) 每次发送生成新的请求防重标识。[请求追踪](../src/main/resources/static/console/trace.js) 展示当前订单的路由、状态和结算结果。[流读取器](../src/main/resources/static/console/streams.js) 断线后按游标读取，不重发原始消息。
- [API 指南](../src/main/resources/static/console/guide.js) 依据当前网关地址生成示例。[渠道页](../src/main/resources/static/console/catalog.js) 按环境区分本地体验和真实接入。

## 对账统计与明细

- [对账接口](../src/main/java/com/tokenhub/controller/AdminReconciliationController.java) 的 `GET /api/admin/reconciliation` 返回同一可重复读事务中的 `totals` 和 `checks`。传入 `userId` 时，二者都按相同用户核对。
- [汇总 SQL](../src/main/java/com/tokenhub/mapper/ReconciliationMapper.java) 分别统计钱包、订单、流水和上游尝试数。一张订单可有多次尝试，充值或赠送额度也会产生流水。每项规则最多展示 100 行。平台成本提醒按渠道、状态、原因聚合，缺失任一成本凭证时标记待核实。
- [请求记录](../src/main/java/com/tokenhub/service/UsageHistory.java) 的 `GET /api/admin/usage` 使用 `scope=all|normal|archive`。核对页与请求记录使用相同的归档条件。管理员默认看到全部，个人调用默认日常。毛利只统计最近 24 小时已结束的日常订单，展示最新 50 笔。
- 报表是核对时点的快照。数据持续写入时，稍后打开的订单页可能包含新单。可点击「重新核对」读取新快照。演示库、历史开发库和独立压测库分别记账。
