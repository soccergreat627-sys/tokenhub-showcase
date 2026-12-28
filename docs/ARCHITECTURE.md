[返回首页](../README.md)　/　[接口与游标](API.md)　/　[验证结果](RESULTS.md)

# 从一次请求读懂 TokenHub

TokenHub 采用模块化单体设计。每个 Spring Boot 实例都能处理成员请求，实例间共享数据库、Redis 和 Kafka。为便于本机复现，演示会在同一台电脑上启动两个 JVM 和一个模拟上游。

![架构图](assets/architecture.svg)

## 1. 一笔调用的生命周期

| 顺序 | 入口 | 需要读懂的决策 |
| --- | --- | --- |
| 1 | [WebConfig](../src/main/java/com/tokenhub/config/WebConfig.java) · [ConsoleSessions](../src/main/java/com/tokenhub/service/ConsoleSessions.java) | 控制台密码登录后核对签名令牌、Redis 会话与账号状态。SDK 请求使用独立的成员密钥。 |
| 2 | [RateLimiter](../src/main/java/com/tokenhub/redis/RateLimiter.java) · [enter.lua](../src/main/resources/lua/enter.lua) | IP、节点、单把密钥的请求速率和在途数作用不同。只对新聊天占用聊天名额，避免停止与补读也被堵住。 |
| 3 | [ChatController](../src/main/java/com/tokenhub/controller/ChatController.java) · [CostCalculator](../src/main/java/com/tokenhub/billing/CostCalculator.java) | 绑定价格版本，限制最大输出。调用前使用请求字节数及最大输出计算预留，最终按适用的用量来源结算。 |
| 4 | [ReservationService](../src/main/java/com/tokenhub/billing/ReservationService.java) · [WalletMapper](../src/main/java/com/tokenhub/mapper/WalletMapper.java) | 请求唯一约束先挡住幂等重试，再以可用余额条件原子增加预留，失败回滚。 |
| 5 | [RouteSelector](../src/main/java/com/tokenhub/upstream/RouteSelector.java) · [UpstreamCaller](../src/main/java/com/tokenhub/upstream/UpstreamCaller.java) | 按优先级取最多三个候选，先记尝试再发请求。候选共享总时限，已开始交付的回答不切换供应商拼接。 |
| 6 | [StreamRelay](../src/main/java/com/tokenhub/stream/StreamRelay.java) · [MemberStream](../src/main/java/com/tokenhub/stream/MemberStream.java) | 预读首段并保存，独立虚拟线程继续生成。网络 I/O 置于数据库事务之外。 |
| 7 | [SettlementService](../src/main/java/com/tokenhub/billing/SettlementService.java) · [ReconciliationService](../src/main/java/com/tokenhub/service/ReconciliationService.java) | 钱包扣款、预留释放和流水写入在事务内完成。后台另查流水、订单与余额之间的约束。 |

**举例**　余额 10 元，预留 7 元时，可用额度为 3 元。此时又有一笔要预留 7 元，MySQL 条件更新不会成功。第一笔最终费用为 2 元时，余额变成 8 元，预留回到 0 元。若这笔业务在未产生用户费用时失败，则只释放原先的 7 元。

## 2. 区分四个编号

| 编号 | 标识对象 | 使用方式 |
| --- | --- | --- |
| Idempotency-Key | 调用方的一次业务意图 | 由调用方生成，在同一 API Key 下防止重复提交。 |
| X-Request-Id | 网关请求单 | 用于跨节点补读、停止、查历史和查账。 |
| attempt_id | 一次上游尝试 | 可与多个候选路由的实际结果对应。一笔请求可能有多条尝试。 |
| SSE id | 原单中的事件位置 | 处理完一条完整事件再更新。after=7 表示从第 8 条起读取。 |

客户端还可预先设置 `X-Stream-Ref`，在尚未取得网关请求号就断网时找回原流。

## 3. 断线、主动停止和供应商故障

| 情况 | 生成和交付 | 计费处理 |
| --- | --- | --- |
| 下游网络断开 | 后台生成继续，恢复后只读原单 | 成功保存的完整回答按原单结算，不重复采购 |
| 主动停止被受理 | 停止与正常收尾通过数据库条件更新竞争，保存可交付的完整尾段 | 有最终用量按回执，缺少用量且已交付正文的适用订单进入待核账 |
| 上游异常中断 | 已经输出后不再换模型续写 | 缺少完整回答时释放用户预留，供应商成本待核 |
| 完整回答但缺用量 | 正常结束与缺失回执分别记录 | 可计费时只按保守输出估算，明确标示来源 |
| 发送前已本地超时 | 调用未发出 | 该次尝试的供应商费用为 0。发送后超时则可能未知 |

[ReplayStore](../src/main/java/com/tokenhub/stream/ReplayStore.java) 将有序回复页加密写入 MySQL。[ReplayHints](../src/main/java/com/tokenhub/stream/ReplayHints.java) 用 Kafka 传递唤醒提示，各节点独立消费，漏通知仍可查库。[StreamStops](../src/main/java/com/tokenhub/stream/StreamStops.java) 用 Redis Pub/Sub 加速停止通知，生成节点定期核对数据库中的停止状态。关闭读取连接不能保证供应商立刻停算。

### 两层状态

请求主状态依次为 `RESERVED`、`IN_FLIGHT`，最终为 `SUCCEEDED` 或 `FAILED`。原因字段可标记 `STOPPING`、`FINALIZING` 和 `AWAITING_USAGE` 等阶段。已完成计费的主动停止订单可以同时出现 `SUCCEEDED` 与 `CLIENT_STOP`。判断是否完整回答、如何计费和供应商成本是否已知，要分别查看终止原因、用量来源与尝试记录。

### 证据与估算

- [StopSettlements](../src/main/java/com/tokenhub/billing/StopSettlements.java) 在短事务内校验凭证和订单状态。优先使用有效逐笔证据，缺少时等待到期。代码默认等待 120 秒，本机演示调整为 12 秒。
- [BailianAudit](../src/main/java/com/tokenhub/billing/BailianAudit.java) 支持导入按请求标识对齐的审计材料。[GlmMinute](../src/main/java/com/tokenhub/billing/GlmMinute.java) 对受控独占渠道核对已结算分钟账单。仅剩一笔未知才可归属差额总量，不能据此拆出真实输入和输出。
- [GlmTokenizer](../src/main/java/com/tokenhub/billing/GlmTokenizer.java) 使用同系列公开词表估算支持的文本。其他情况使用保守文本规则。多笔未知的分摊只供平台内部试算。等待本身不会产生证据，分词器无法观察隐藏输出或推断缓存命中。

## 4. 额度包和崩溃恢复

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
- [密钥管理](../src/main/resources/static/console/keys.js) 调用 [成员接口](../src/main/java/com/tokenhub/controller/MeController.java)。签发时在 [密钥服务](../src/main/java/com/tokenhub/service/ApiKeyService.java) 内锁定成员记录，串行核对有效密钥数量。
- [调用台](../src/main/resources/static/console/studio.js) 每次发送生成新的请求防重标识。[流读取器](../src/main/resources/static/console/streams.js) 断线后按游标读取，不重发原始消息。
- [API 指南](../src/main/resources/static/console/guide.js) 依据当前网关地址生成示例。[渠道页](../src/main/resources/static/console/catalog.js) 按环境区分本地体验和真实接入。
