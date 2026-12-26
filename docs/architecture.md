# 架构与设计说明（Day 1–Day 5）

## 1. 目标与非目标

### 已完成目标

**Day 1（基础工程）**

1. 搭出可运行的 Spring Boot 工程骨架：统一返回、异常处理、参数校验、配置与日志。
2. 完成用户注册、登录、JWT 认证和 ADMIN 角色校验。
3. 完成活动列表/详情、管理端创建与发布；用 Redis 承载活动详情缓存和实时库存。
4. 把数据模型、Redis Key、错误码和接口文档定下来，为秒杀主链路留好扩展点。
5. 交付可复现的验证方式：测试 + 冒烟脚本 + 验收报告。

**Day 2（秒杀与订单主链路）**

1. Redis + Lua 原子完成库存校验、一人一单校验、库存预扣与订单幂等映射。
2. 单用户固定窗口限流，保证抢购入口不被单个用户高频刷请求。
3. 通过 RabbitMQ 异步创建订单：publisher confirm/return、DLX/DLQ、手动 ACK、失败重试与业务补偿。
4. MySQL 侧用库存 CAS、`CHECK` 约束和 `uk_user_activity` 唯一索引作为最终兜底；新增 `t_order`。
5. 提供订单查询、我的订单分页和管理端库存/订单统计接口。
6. 交付并发验收脚本：200 并发用户抢 100 库存，验证不超卖、不重复、数据最终收敛。

**Day 3（支付、超时关单与补偿）**

1. 用 RabbitMQ 队列级 TTL + DLX 实现延迟关单：订单事务提交后投递延迟消息，到期经关单队列消费。
2. 关单消费者使用 CAS 关闭 `PENDING → CLOSED`，同一数据库事务内回补优惠券库存；事务提交后再用幂等 Lua 回补 Redis 库存。
3. 增加定时兜底扫描，防止延迟消息发送失败、丢失或提前到达导致订单永远待支付；延迟消息、兜底任务和重复投递共用同一 CAS 关单逻辑。
4. 模拟支付：行锁串行化同一订单的支付/关单，CAS 更新为 `PAID`，同一事务发放 `t_user_coupon`；重复支付幂等，已关闭/已过期订单返回 `6004`。
5. 统一死信处理：业务失败补偿、本地重试耗尽/非法消息进入 DLQ，记录可检索的日志；新增支付、我的优惠券接口与验收脚本。
6. 修复并记录时间精度问题：`t_order` 的支付时间字段使用 `DATETIME(6)`，避免延迟消息早到被误判为“无需关单”而 ACK。

**Day 4（稳定性与工程化）**

1. 把单用户固定窗口限流升级为 Redis + Lua 的 1 秒滑动窗口：ZSET 清理过期成员、计数、判断阈值、写入当前请求原子执行；超限返回 `4290`，Redis 异常 fail-closed。
2. 完善活动详情缓存链路：保留 Cache Aside、空值缓存与随机 TTL，新增管理端编辑活动与显式 SQL 白名单更新，提交成功后删除详情缓存和空值缓存。
3. 统一可观测性与异常边界：`TraceIdFilter` 为每个 HTTP 请求生成或透传 `X-Trace-Id`，写入 MDC、响应头和统一响应体；细化全局异常处理、Controller 参数校验；Actuator 暴露 health/info/metrics。
4. 统计接口增加 `dbStockConsistent` 与 `redisStockConsistent` 两个一致性比较字段；新增只读 SQL 对账脚本。
5. 补齐边界：抢购在 Lua 预扣后再次检查活动结束时间，若刚好结束则回滚并返回 `6002`；Redis 库存 Key 缺失保持 fail-closed；管理端编辑不会覆盖并发库存变更。
6. 用 Day 4 验收脚本覆盖滑动窗口、缓存命中/空值/更新失效、traceId、异常统一响应、管理端编辑并发、活动结束竞态和统计一致性。

**Day 5（压测、瓶颈分析与优化收口）**

1. 建立可复现的 JMeter 压测链路：`jmeter/seckill.jmx`、4500 用户 token 准备、JTL 解析、失败分类、订单队列监控和 `--settle-timeout` 结算等待。
2. 完成 100/300/500 并发（每档 4500 个请求）的基线、同机两轮 Tomcat 参数实验和优化后复测，明确区分 HTTP 连接拒绝、业务拒绝与真实成功。
3. 用证据定位两个瓶颈：入口侧 Tomcat 线程/接入队列；消费侧单活动优惠券行锁。依据证据做订单事务重排与成功日志外移、统计只读 `REPEATABLE_READ` 快照、Tomcat 接入参数调整，而不是盲目扩大 Hikari 或消费者并发。
4. 完成超卖专项（库存 100、4500 请求）、113 个单测、Day 1–4 回归验收与活动 1–65 一致性对账；版本升到 `0.5.0 / day5`。
5. 明确边界：同机一次性突发压测，不是持续压测、独立压测机或生产容量结论；单活动行锁和入口突发拒绝仍未彻底解决。

### 当前明确不在范围内

- 真实支付渠道、支付回调验签、退款、支付对账与资金清结算；当前“支付”是本地模拟。
- 优惠券核销/使用、过期流转、折扣计算、按活动退款与营销规则。
- 活动结束定时任务、Redis/数据库对账自动修复、本地消息表（Outbox）与事务消息。
- DLQ 自动重放、告警平台、运维页面；Prometheus 指标、外部调用链追踪与日志聚合（当前只有单进程 traceId 日志和 Actuator 基础指标）。
- 全局/活动级限流、IP 限流、风控与验证码。
- 微服务拆分、注册中心、网关、分库分表、独立压测环境、持续/混合场景压测和生产级容量规划（Day 5 只做同机一次性突发压测）。

## 2. 架构总览

单体分层架构，一个 Spring Boot 进程同时提供认证、活动、抢购、订单/支付/优惠券 API，以及订单创建、延迟关单两类 RabbitMQ 消费者和超时关单兜底任务。所有 HTTP 请求先经过 `TraceIdFilter`，响应统一携带 traceId；Actuator 暴露 health/info/metrics。

```mermaid
flowchart LR
    Client[客户端 / Knife4j] -->|HTTP + JSON / X-Trace-Id| TF[TraceIdFilter<br/>MDC → 响应头/响应体]
    TF --> MVC[Spring MVC]
    MVC --> JWT[JWT 登录拦截器]
    JWT --> ADM[ADMIN 角色拦截器]
    ADM --> C[Controller]
    C --> S[Service]

    S --> M[Mapper · MyBatis-Plus]
    M --> DB[(MySQL 8.0+)]
    S --> R[(Redis<br/>缓存 / 库存 / 幂等 / 限流)]
    S --> MQ[(RabbitMQ)]
    S --> H[Actuator<br/>MySQL / Redis / RabbitMQ / Disk]

    MQ --> CON[OrderMessageConsumer]
    CON --> OC[OrderCreationService]
    OC --> DB
    OC -. OrderCreatedEvent .-> L[OrderCloseAfterCommitListener]
    L --> DQ[(delay exchange<br/>TTL queue → DLX)]
    DQ --> CC[OrderCloseMessageConsumer]
    CC --> CS[OrderCloseService]
    CS --> DB
    CS -. afterCommit .-> R
    T[OrderTimeoutFallbackTask] --> CS
    C --> PS[OrderPaymentService]
    PS --> DB
```

### 2.1 为什么仍是单体

- 当前业务域是认证、活动、秒杀、订单、支付模拟和优惠券，仍在一个团队/一个仓库内开发；拆成多个服务会先引入服务发现、远程调用、分布式事务和联调成本，却没有相应的业务收益。
- 业务边界已经在代码层按 `controller / service / mapper` 与业务域划分。未来拆分时可沿“活动/秒杀/订单/支付/优惠券”切分，把 Redis 库存和 RabbitMQ 作为跨服务协作点。
- 秒杀的高并发问题已经在单体内用 Redis + Lua、数据库 CAS、消息队列、事务提交后回补和兜底扫描处理；是否拆分取决于团队规模、部署与扩缩容需求。
- 面试时能说清边界和演进触发条件，比一上来堆微组件更可信：**先把一致性与失败路径做对，再按需要拆分。**

### 2.2 分层与模块职责

| 包 | 职责 | 关键类 |
| --- | --- | --- |
| `controller` | 参数接收、调用服务、组装统一响应 | `AuthController`、`ActivityController`、`AdminActivityController`、`SeckillController`、`OrderController`、`UserCouponController`、`AdminStatsController` |
| `service` | 业务规则、事务、缓存、Lua 调用、订单/支付/关单/优惠券/统计 | `AuthService`、`ActivityService`、`AdminActivityService`、`SeckillService`、`SeckillRateLimiter`、`RedisLuaScripts`、`OrderNoGenerator`、`OrderCreationService`、`OrderQueryService`、`OrderPaymentService`、`OrderCloseService`、`UserCouponQueryService`、`ActivityStatsService` |
| `mq` | RabbitMQ 拓扑、订单/延迟关单消息、生产者、消费者、afterCommit 监听 | `RabbitConfig`、`OrderMessage`、`OrderMessageProducer`、`OrderMessageConsumer`、`OrderCloseMessage`、`OrderCloseMessageProducer`、`OrderCloseMessageConsumer`、`OrderCloseAfterCommitListener`、`OrderCreatedEvent` |
| `task` | 超时关单兜底扫描 | `OrderTimeoutFallbackTask` |
| `mapper` | 数据库访问与显式 SQL | `UserMapper`、`ActivityMapper`、`SeckillCouponMapper`、`OrderMapper`、`UserCouponMapper` |
| `entity` | 数据库实体 | `User`、`Activity`、`SeckillCoupon`、`Order`、`UserCoupon` |
| `dto` / `vo` | 入参校验对象 / 出参对象 | `RegisterRequest`、`CreateActivityRequest`、`UpdateActivityRequest`、`ActivityVO`、`OrderVO`、`SeckillResultVO`、`ActivityStatsVO`、`UserCouponVO` |
| `security` | JWT 生成解析、登录上下文、拦截器 | `JwtUtil`、`JwtAuthInterceptor`、`AdminRoleInterceptor`、`UserContext` |
| `common` | 统一响应、错误码、异常处理、trace 上下文、状态枚举 | `Result`、`ErrorCode`、`BizException`、`GlobalExceptionHandler`、`TraceContext`、`ActivityStatus`、`OrderStatus`、`UserCouponStatus` |
| `config` | Web、MyBatis-Plus、Jackson、OpenAPI、Redis/Lua、订单/限流配置、trace 过滤器、健康检查 | `WebMvcConfig`、`TraceIdFilter`、`RedisConfig`、`OrderProperties`、`LimiterProperties`、`RedisPingHealthIndicator` |
| `util` | Redis Key 统一命名 | `RedisKeys` |

### 2.3 技术选型与关键决策

| 决策 | 选择 | 原因 | 代价 / 后续 |
| --- | --- | --- | --- |
| 运行基线 | Java 17 + Spring Boot 3.2.5 | LTS、Jakarta 命名空间、Knife4j 4.5.0 与 springdoc 2.3.0 匹配 | 当前构建环境使用 JDK 17，升级 Boot 需回归 Knife4j 版本 |
| ORM | MyBatis-Plus 3.5.5 | 简单 CRUD 省样板代码；发布/库存/订单 CAS 用显式 SQL | 复杂查询需转 XML 或 Wrapper |
| 缓存与库存 | Spring Data Redis + StringRedisTemplate + Lua | Key 结构、TTL 可控；Lua 在 Redis 单线程内原子执行多步操作 | 需要自己管理 Key 命名和脚本版本 |
| 消息队列 | RabbitMQ（spring-boot-starter-amqp） | 业务语义明确，支持 publisher confirm/return、DLX/DLQ、手动 ACK、延迟队列 | 引入最终一致与重复消费问题，需要幂等、DLQ 与对账 |
| 延迟关单 | 队列级 `x-message-ttl` + DLX，不用每消息 TTL/延迟插件 | 所有订单使用同一支付时限；避免 per-message TTL 队头阻塞，且不依赖额外插件 | TTL 是队列参数，修改 `pay-timeout` 必须重建队列；不能按订单自定义延迟 |
| 支付/关单并发 | `SELECT ... FOR UPDATE` 行锁 + CAS 状态更新 + 唯一索引 | 同一订单的支付与关单串行化；CAS 保证不会从终态“倒退” | 锁粒度为单订单行；需要短事务，避免持锁做远程调用 |
| 发券幂等 | 支付事务内插入 `t_user_coupon`，`order_no` 唯一 | 重复支付先被状态判断拦下；唯一约束是最后防线 | 只支持一单一张券 |
| 时间精度 | 订单的 `expire_at/paid_at/closed_at` 使用 `DATETIME(6)` | 与 Java `LocalDateTime` 微秒精度对齐，避免 MySQL 四舍五入造成提前关单失败 | 旧库需执行可重复的 `ALTER TABLE` 升级语句 |
| 限流 | Redis ZSET + Lua 滑动窗口，服务端 `TIME` | 窗口内精确计数，避免固定窗口秒边界的约 2 倍瞬时突发；Redis 异常 fail-closed | 仅单用户维度；需要 ZSET 清理与 TTL；依赖 Redis 时钟 |
| 活动编辑 | 显式字段白名单 SQL + 提交后删缓存 | 不更新库存/状态字段，避免整实体写回覆盖并发库存扣减或造成丢失更新 | 非库存字段没有版本号乐观锁；缓存删除失败只保证 TTL 过期前可能读到旧值 |
| 可观测性 | traceId 过滤器 + MDC + Actuator health/info/metrics | 低成本接入统一响应、日志和基础指标，不引额外埋点体系 | 只在单进程内生效，未接 Prometheus/外部链路追踪 |
| 密码哈希 | `spring-security-crypto` 的 BCrypt | 不引入 Security 过滤器链，鉴权逻辑由拦截器显式控制 | 后续接入 OAuth2/方法级安全需再评估 |
| JWT | jjwt 0.11.5，HS256 | 对称密钥简单，适合单体；显式校验 issuer、过期时间 | 无法主动吊销；多服务场景需非对称密钥 |
| 接口文档 | Knife4j 4.5.0 | 中文调试界面、注解完整 | 生产环境应关闭或加访问控制 |

## 3. 请求流程

### 3.1 注册、登录与鉴权

- `RegisterRequest` 没有角色字段：请求体即使附加 `role=ADMIN` 也会被忽略，服务层固定写 `USER`。
- 用户名先查重，再由数据库唯一索引 `uk_user_username` 兜底并发注册；捕获 `DuplicateKeyException` 转换为 `4090`。
- 登录时用户名不存在与密码错误使用同一提示，避免账号枚举。
- Token 载荷包含 `sub`（用户 ID）、`username`、`role`、`iss`、`iat`、`exp`；`JwtUtil` 构造时校验密钥至少 32 字节，配置不合法会启动失败。
- `JwtAuthInterceptor` 注册在 `/api/v1/**`，显式排除注册、登录、活动列表/详情；`AdminRoleInterceptor` 只拦截 `/api/v1/admin/**`，且排在 JWT 拦截器之后。
- `UserContext` 用 `ThreadLocal` 保存当前用户，`preHandle` 先清空、`afterCompletion` 再清理，避免线程复用串号。抢购、订单、支付、优惠券接口只从 `UserContext` 取用户 ID，不信任请求体中的用户 ID。
- `/api/v1/auth/me` 不信任 Token 中的角色快照，会回查数据库并确认用户仍为启用状态。

### 3.2 活动详情：Cache Aside + 空值缓存

- 读时先查缓存，未命中查库并回填；发布和管理端编辑操作在数据库提交成功后主动删除详情缓存与空值缓存。
- 不存在或草稿活动的查询回填 60 秒空值缓存，避免同一非法 ID 反复打到数据库；发布时同时删除空值缓存，保证发布后不会继续返回 404。
- 详情缓存基础 TTL 为 10 分钟，叠加 0–120 秒随机抖动，避免一批活动缓存同时过期。
- 读缓存抛出运行时异常时记录 warning 并回源数据库，写缓存失败不影响本次响应；`BizException` 不会被当成缓存故障吞掉。
- 列表不缓存：活动列表有分页参数且需要排序，当前通过 `(status, start_time)` 索引查询。
- 详情 JSON 缓存数据库库存快照，但每次响应用 `seckill:stock:{id}` 的实时值覆盖 `availableStock`。秒杀与关单都会改 Redis 库存，详情页能自然看到变化。
- 反序列化失败时删除损坏 Key，按缓存未命中处理。
- 缓存与数据库是最终一致；发布或编辑删除缓存后到下一次回填前若有并发读，存在短暂回填旧数据的窗口，写操作有限，风险可控。管理端编辑的缓存删除若失败，会在数据库已提交后记录 ERROR 并向调用方返回 `5000`，旧缓存只能等 TTL/随机抖动或下一次成功删除。

### 3.3 管理端创建与发布活动

- 活动与优惠券为 1:1 关系，在同一事务中创建；创建阶段不写 Redis，避免草稿提前占用缓存/库存 Key。
- 发布：查询活动与优惠券并校验状态/时间/库存 → `UPDATE status=1 WHERE id=? AND status=0` 提交 → 删除详情缓存、空值缓存和 `seckill:users:{id}` → 写入 `seckill:stock:{id}`。
- CAS 防重复发布；`UPDATE` 影响行数为 0 返回 `4090`。
- 先提交数据库状态，再预热 Redis，避免在数据库事务中持锁访问 Redis。Redis 预热失败时把状态从 1 改回 0 并返回 `5000`。
- 库存 TTL：`max(活动结束时间 - 当前时间 + 1 天, 60 秒)`。活动结束后仍保留一段时间便于对账；至少 60 秒避免极短活动刚写入即过期。
- Redis 不可用时的秒杀行为：详情可以降级查库，但抢购预扣依赖 Redis 库存 Key；Key 不存在时 Lua 返回 3，接口返回 `5000`，不会降级成数据库直接抢购。

发布链路的已知一致性边界（与 Day 2 相同，未在 Day 3 改变）：数据库与 Redis 无分布式事务；进程在数据库提交后、Redis 写入前崩溃，或 Redis 超时但服务端实际执行，都会留下需要核对的窗口；补偿失败只记 error，不做无限重试。Day 3 的关单 Redis 回补采用同样的“DB 提交后再做 Redis，失败记录对账”思路。

### 3.3.1 管理端编辑活动（Day 4）

- 接口：`PUT /api/v1/admin/activities/{id}`，请求体为 `UpdateActivityRequest`，字段包括标题、描述、开始/结束时间、优惠券名称、面值、抢购价；**不包含库存与状态字段**。
- 允许修改的时机：草稿活动可以修改全部上述字段，但新的结束时间必须晚于当前时间；已发布活动只能修改标题、描述和优惠券名称/面值/价格，不能修改开始/结束时间；已结束（状态 2 或原结束时间已过）拒绝编辑并返回 `6002`。
- 时间冲突返回 `4090`“已发布活动不能修改开始或结束时间”；活动或优惠券不存在返回 `4040`；参数错误返回 `4001`。
- 数据库更新使用**显式字段白名单 SQL**：`ActivityMapper.updateEditableFields` 只写 `title`、`description`、`start_time`、`end_time`、`updated_at`，并带 `WHERE id=? AND status=?`；`SeckillCouponMapper.updateEditableFields` 只写 `name`、`face_value`、`price`、`updated_at`，其中没有任何库存字段。两个更新在同一事务中，影响行数不为 1 时抛异常回滚。
- 不在事务内访问 Redis：事务提交成功后调用 `ActivityService.evictActivityCache` 删除详情缓存与空值缓存；删除失败记录 ERROR 并返回 `5000`，不会回滚已提交的数据库编辑。
- **一次真实缺陷复盘**：最初的实现使用 `updateById(整实体)`，把查询到实体时读到的 `available_stock` 一并写回，曾覆盖并发订单创建刚扣掉的库存，导致“Redis 已扣 1、DB 库存仍是原值、订单待支付”的丢失更新。改为白名单 SQL 后，并发库存扣减不会被编辑覆盖；这也是“实体全量更新在多写者场景下很危险”的具体例子。Day 4 的一致性 SQL 与统计一致性字段用于发现这类问题。

### 3.4 抢购主链路：限流 → Lua 预扣 → 发送订单消息

```mermaid
sequenceDiagram
    participant C as 客户端
    participant S as SeckillService
    participant R as Redis
    participant P as OrderMessageProducer
    participant Q as RabbitMQ
    C->>S: POST /api/v1/seckill/{activityId}/orders
    S->>S: 校验 activityId、userId
    S->>R: rate_limit.lua（ZSET 滑动窗口，每用户 5 次/1 秒，Redis TIME）
    alt 限流不通过
        S-->>C: 4290
    else 放行
        S->>S: 读取活动详情并校验状态/时间窗口
        S->>S: OrderNoGenerator 生成 orderNo
        S->>R: seckill.lua（库存 + 用户集合 + 订单映射）
        alt Lua 返回 0
            S->>S: 再次检查活动结束时间（边界竞态）
            alt 预扣后活动已结束
                S->>R: rollback.lua
                S-->>C: 6002 活动已结束
            else 未结束
                S->>R: 写 queued:{orderNo}（24h）
                S->>P: send(OrderMessage)
                P->>Q: convertAndSend + 等待 confirm
                alt 确认成功且未被 return
                    P-->>S: true
                    S-->>C: 0 / QUEUED
                else 发送失败、超时或被退回
                    S->>R: rollback.lua + 删除 queued
                    S-->>C: 5000 下单消息发送失败
                end
            end
        else 返回 1 / 2 / 3
            S-->>C: 6003 / 原订单号 / 5000 未预热
        end
    end
```

`seckill.lua` 返回值：

| 返回值 | 含义 | 接口行为 |
| --- | --- | --- |
| `0` | 预扣成功 | 写 queued 快照、发送消息、返回 `code=0` + `QUEUED` |
| `1` | `stock <= 0` | 返回 `6003` 优惠券已抢光 |
| `2` | 用户已在 `seckill:users:{activityId}` 中 | 读 `seckill:order:{activityId}:{userId}` 返回同一订单号，提示“您已抢购过该活动，请勿重复提交” |
| `3` | 库存 Key 不存在或值不是数字 | 返回 `5000` 活动库存未预热 |

关键细节：

- **请求顺序**：活动 ID 合法性 → 登录用户 → 滑动窗口限流 → 活动详情/状态/时间窗口 → 生成订单号 → Lua 预扣 → **再次检查活动结束时间** → queued 快照 → MQ 发送。限流在活动校验之前。
- **Lua 原子性**：检查库存、检查用户、扣库存、记录用户、写订单映射在一个 Lua 内完成；没有使用分布式锁。
- **返回 2 优先于售罄**：已购用户即使库存为 0，重复请求也返回原订单号。
- **TTL**：订单映射 TTL = `max(60, 距活动结束秒数 + 1 天)`；`users` Set 只在首次创建（TTL < 0）时设置同一 TTL，后续请求不续期。
- **queued 是查询辅助**：写 `seckill:queued:{orderNo}`（值 `userId`，TTL 24 小时）失败只记 warn，不阻断消息发送；它只影响订单落库前能否查询到 `QUEUED`。
- **消息发送失败补偿**：`OrderMessageProducer.send` 返回 false 时调用 `rollback.lua` 归还 Redis 库存并删除 queued，再返回 `5000`；补偿 best-effort，只记日志，不覆盖主异常。
- **状态语义**：`QUEUED` 表示 Redis 预扣成功且消息已发出并收到发布确认，订单尚未落库；客户端应轮询查询。
- **滑动窗口限流**：`seckill:limit:user:{userId}` 是 ZSET，成员为每次请求的唯一 UUID，score 为 Redis `TIME` 的毫秒时间戳。Lua 先按 `now - windowMillis` 清理旧成员，再用 `ZCARD` 判断是否达到阈值；未达阈值才 `ZADD` 当前成员并 `PEXPIRE`（窗口 + 1 秒），超限返回 0 且不写入成员。阈值默认 5 次/1 秒，Redis 异常 fail-closed 返回 `5000`。仍没有全局/活动级/IP 级限流。
- **活动结束边界**：在 Lua 预扣成功之后、发送订单消息之前再次用当前时间检查结束时间；若已结束则调用 `rollback.lua` 归还库存并返回 `6002`。这把“校验后到预扣前刚好结束”的竞态窗口缩到很小，但不是与活动状态完全原子的判定，消息已发出后到达的请求仍按订单规则处理。

### 3.5 RabbitMQ 拓扑与订单创建消费

```mermaid
flowchart LR
    OS[SeckillService] --> OE[seckill.order.exchange]
    OE --> OQ[seckill.order.queue]
    OQ --> OM[OrderMessageConsumer]
    OM --> OCS[OrderCreationService]
    OCS --> DB[(MySQL)]
    OCS -. OrderCreatedEvent afterCommit .-> L[OrderCloseAfterCommitListener]
    L --> DE[seckill.order.delay.exchange]
    DE --> DQ[seckill.order.delay.queue<br/>x-message-ttl=pay-timeout]
    DQ -->|DLX| CE[seckill.order.close.exchange]
    CE --> CQ[seckill.order.close.queue]
    CQ --> CC[OrderCloseMessageConsumer]
    CC --> CLS[OrderCloseService]
    CLS --> DB
    CLS -. afterCommit .-> R[(Redis)]
    T[OrderTimeoutFallbackTask] --> CLS
    OQ -. 系统异常/非法消息 .-> DLQ[seckill.order.dlx.exchange → seckill.order.dlx.queue]
    CQ -. 系统异常/非法消息 .-> DLQ
```

| 类型 | 名称 | 说明 |
| --- | --- | --- |
| Direct Exchange | `seckill.order.exchange` | 订单创建业务交换机 |
| Queue | `seckill.order.queue` | 订单队列，routing key `seckill.order.create` |
| Direct Exchange | `seckill.order.delay.exchange` | 延迟关单交换机 |
| Queue | `seckill.order.delay.queue` | 延迟队列，routing key `seckill.order.delay`；队列级 TTL 等于 `pay-timeout`；DLX=close exchange，routing=`seckill.order.close` |
| Direct Exchange | `seckill.order.close.exchange` | 关单交换机 |
| Queue | `seckill.order.close.queue` | 关单队列，routing key `seckill.order.close`；异常/非法消息经 DLX 进统一 DLQ |
| Direct Exchange | `seckill.order.dlx.exchange` | 统一死信交换机 |
| Queue | `seckill.order.dlx.queue` | 统一死信队列，routing key `seckill.order.dead`，无自动消费者 |

**订单生产者 `OrderMessageProducer`**：

- 使用 Jackson JSON 消息转换器；`OrderMessage` 包含 `orderNo`、`userId`、`activityId`、`couponId`、`amount`、`createTime`。
- 发送时设置 `messageId=orderNo` 和 `CorrelationData(orderNo)`，使用 correlated publisher confirm + returns + mandatory。
- `send` 阻塞等待最多 `seckill.order.publish-timeout`（默认 5 秒）；只有 `ack=true` 且消息未被退回才返回 true。超时、异常、returned 统一返回 false。
- pending future 按 orderNo 隔离，避免并发请求的确认结果互相覆盖；finally 清理。
- 它给共享 `RabbitTemplate` 安装 confirm/return 回调；新增的延迟关单生产者不得覆盖这两个回调。

**订单消费者 `OrderMessageConsumer`**：

- `@RabbitListener(queues = "seckill.order.queue")`，手动 ACK，prefetch=20，concurrency=4，max-concurrency=8，`default-requeue-rejected=false`。
- 校验消息字段完整性；不合法直接 `basicNack(requeue=false)` 进入 DLQ。
- 调用 `OrderCreationService.createOrder`（`@Transactional(rollbackFor = Exception.class)`）：
  1. 按 orderNo 查询已有订单，存在则直接返回（幂等命中）。
  2. 先插入 `t_order`：`status=0`、`expire_at=now+payTimeout`、金额为抢购价快照；唯一索引兜底 orderNo 与 `(user_id, activity_id)`。
  3. 数据库 CAS：`UPDATE t_seckill_coupon SET available_stock = available_stock - 1 WHERE id = #{couponId} AND activity_id = #{activityId} AND available_stock >= 1`；返回 0 抛 `BizException(STOCK_EMPTY)`，整个事务回滚（Day 5 调整：先插订单再做库存 CAS，缩短优惠券行锁持有时间；库存不足不会留下孤儿订单）。
  4. 发布 `OrderCreatedEvent(orderNo, expireAt)`（事务内）。事务提交后由监听器发送延迟关单消息。
- 成功：删除 queued 快照（失败仅 warn），ACK；Day 5 起成功日志由消费者在事务提交后的 `onSuccess` 分支记录，不再在数据库事务内打成功 INFO 日志。
- `BizException`：执行 `rollback.lua`，最多重试 `consumer-max-attempts`（默认 3，退避 `200ms * 第几次`）。返回 0/1 视为补偿完成，删除 queued 并 ACK；其他值或 Redis 异常继续重试，耗尽 NACK 进 DLQ。
- `DuplicateKeyException`：查询 orderNo 对应订单已存在则视为并发幂等成功 ACK；查询失败或存在其他冲突则补偿或进 DLQ。
- 其他系统异常：本地重试，耗尽或等待被中断后进 DLQ。不在此时自动回滚 Redis 预扣，避免数据库事务结果不确定时超卖；留给 DLQ 重放/人工核对。
- ACK/NACK 本身抛 IOException 会记录错误，消息可能被重投；消费幂等负责接住重投。

**`rollback.lua`**：

- 先 `SET seckill:compensate:{orderNo} 1 NX EX 86400`；若标记已存在返回 0，保证同一订单最多补偿一次。
- 只有 `seckill:order:{activityId}:{userId}` 仍等于该 orderNo 才执行删除映射、从 users Set 移除用户、删除 queued、在库存 Key 仍存在时 `INCR` 库存；否则删除补偿标记并返回 0，避免误删后续订单的映射。
- 全部步骤原子执行，消息重投、发布失败回滚、消费者补偿并发时不会重复归还库存。

### 3.6 订单查询与管理端统计

- **单条订单查询** `GET /api/v1/orders/{orderNo}`：先从数据库按 orderNo 查，存在且属于当前用户则返回完整 VO；存在但属于他人统一 `4040`；数据库不存在时再读 `seckill:queued:{orderNo}`，值等于当前 userId 才返回 `QUEUED` 快照，否则 `4040`。Redis 读取异常抛 `5000`。DB 优先保证落库订单状态是权威。
- **我的订单** `GET /api/v1/users/me/orders`：只查 `t_order` 中当前用户已落库订单，按 `created_at desc, id desc` 分页，不包含 `QUEUED`；page>0、size 1–50。
- **统计** `GET /api/v1/admin/activities/{id}/stats`（ADMIN）：读取活动、优惠券、Redis 库存、SCARD users、数据库各状态订单数，并计算 `dbStockConsistent` 与 `redisStockConsistent`。Day 5 起数据库侧读取在 `ActivityStatsService.getStats` 的只读 `REPEATABLE_READ` 事务中完成，活动、优惠券和四种订单计数来自同一个数据库快照；Redis 库存/用户数仍是在数据库事务外独立读取，所以跨存储比较在在途消息/关单补偿期间仍可能短暂为 false。Redis 异常时记录 warning 并将 `redisStock`/`redisUsers` 都置为 null，不保留部分读取结果。两个布尔值只表示读取时刻的比较结果，用于对账/演示而非强一致依据，最终核对应等待 `pendingCount=0`。离线复核使用 `scripts/consistency-check.sql`（只读 SQL，无法直接读 Redis）。
- 订单状态在数据库为 `PENDING(0)`、`PAID(1)`、`CLOSED(2)`；`QUEUED` 是接口层对“尚未落库”的表述。

### 3.7 延迟关单主链路与兜底扫描

```mermaid
sequenceDiagram
    participant OCS as OrderCreationService(事务)
    participant EP as ApplicationEventPublisher
    participant L as OrderCloseAfterCommitListener
    participant P as OrderCloseMessageProducer
    participant DQ as delay queue<br/>x-message-ttl=pay-timeout
    participant CE as close exchange / close queue
    participant CC as OrderCloseMessageConsumer
    participant S as OrderCloseService
    participant DB as MySQL
    participant R as Redis
    OCS->>EP: publish OrderCreatedEvent（orderNo, expireAt）
    Note over OCS: 事务提交
    EP-->>L: AFTER_COMMIT
    L->>P: send(OrderCloseMessage)
    P->>DQ: direct exchange + routing key seckill.order.delay
    DQ-->>CE: TTL 到期，经 DLX 路由
    CE->>CC: OrderCloseMessage
    CC->>S: closeOrder(orderNo, now)
    S->>DB: UPDATE t_order SET status=2, closed_at=?<br/>WHERE order_no=? AND status=0 AND expire_at <= ?
    alt 影响 0 行
        S-->>CC: null（已支付/已关闭/未到期）
    else 影响 1 行
        S->>S: 查订单，确认 couponId/activityId
        S->>DB: UPDATE coupon SET available_stock=available_stock+1<br/>WHERE id=? AND activity_id=? AND available_stock < total_stock
        Note over S,DB: 影响 0 行则抛异常回滚关单
        Note over S: DB 事务提交
        S->>R: afterCommit: restore_stock.lua
    end
    CC->>CC: ACK（无异常）
    Note over L,P: 发送失败只记日志，由 OrderTimeoutFallbackTask 兜底
```

- **延迟发送**：订单创建方法只发布 Spring 事件；`@TransactionalEventListener(phase = AFTER_COMMIT)` 确保只有事务成功提交才发延迟消息，避免消费者早于订单可见时消费。发送失败只记录 ERROR，不抛回已提交事务。
- **延迟队列**：消息先到 `seckill.order.delay.queue`，队列级 `x-message-ttl` 等于 `pay-timeout`；到期后 RabbitMQ 经 DLX 路由到 `seckill.order.close.exchange`，再进入 `seckill.order.close.queue`。延迟消息体是 `{orderNo, expireAt}`。
- **关单 CAS**：`closeIfUnpaid` 的条件是 `status=0 AND expire_at <= now`。影响 0 行表示无需关单（已支付/已关闭/未到期），方法返回 null；**消费端仍 ACK**。影响 1 行时才回补数据库库存。
- **数据库同事务**：关单更新与 `increaseStock` 在同一事务；库存回补失败（影响 0 行）抛异常回滚关单，避免“订单关了但库存没回”。
- **Redis afterCommit**：事务提交后执行 `restore_stock.lua`，使用既有 `seckill:compensate:{orderNo}` 标记做幂等（同一标记也被订单创建失败回滚使用）。它**只回补库存**，不删除 `users` 集合、不删除 `userId → orderNo` 映射，所以关单后“库存恢复、购买资格不恢复”；重复抢购仍返回原订单号。
- **Redis 失败处理**：DB 已提交，不回滚；按 `consumer-max-attempts` 重试，库存 Key 不存在返回 2（记录 ERROR 待对账），重试耗尽记录 ERROR 待人工/定时对账。数据库库存已正确回补。
- **兜底扫描**：`OrderTimeoutFallbackTask` 每 15 秒（`close-scan-interval-ms`）查询 `status=0 AND expire_at <= now - close-scan-grace` 的订单，按批（默认 100）调用同一个 `OrderCloseService`。与延迟消费者共用 CAS；重复/并发执行只有一次能关闭并回补 DB 库存。多实例部署时每个实例都会扫描，依赖 CAS 保证幂等，无额外调度锁。
- **关单消费者**：只消费关单队列；空订单号消息 `basicNack(requeue=false)` 进 DLQ；调用 `closeOrder` 时 RuntimeException 会本地重试，耗尽/等待被中断后 NACK 进 DLQ。`closeOrder` 返回 null（含未到期）仍 ACK。
- **配置注意**：TTL 是队列级参数。修改 `pay-timeout` 后必须删除旧 `seckill.order.delay.queue` 再重启，否则 RabbitMQ 会因同名队列参数不一致拒绝声明。当前演示默认 `pay-timeout=30s`，生产建议设为 `30m`（`ORDER_PAY_TIMEOUT` 可覆盖）。

> Day 3 首轮验收曾暴露一个时间精度问题：`t_order.expire_at` 原为 `DATETIME`（0 位小数），Java `LocalDateTime` 的亚秒部分写入 MySQL 时被四舍五入到下一秒。延迟消息按真实 30 秒 TTL 提前约 0.1 秒到达，`closeIfUnpaid` 因为数据库中的到期时间还没到而返回 0，消费者把“无需关单”当成成功 ACK，最终只能等兜底扫描在约 12 秒后关单。修复：相关时间列改为 `DATETIME(6)`，并保留可重复执行的 `ALTER TABLE` 升级语句；修复后最终验收关单延迟实测 0.0s。这是“延迟消息不保证精确到毫秒 + 消费端必须区分无需处理与处理失败”的具体案例。

### 3.8 模拟支付与优惠券发放

```mermaid
sequenceDiagram
    participant C as 客户端
    participant OC as OrderController
    participant PS as OrderPaymentService
    participant DB as MySQL
    participant UCM as UserCouponMapper
    participant UQ as UserCouponQueryService
    C->>OC: POST /api/v1/orders/{orderNo}/pay
    OC->>PS: payOrder(orderNo, userId)
    PS->>DB: SELECT * FROM t_order WHERE order_no=? FOR UPDATE
    alt 订单不存在/不属于当前用户
        PS-->>OC: 4040 订单不存在
    else 已支付
        PS-->>OC: PaymentResult(order, alreadyPaid=true)
        Note over OC: 返回幂等成功，不重复发券
    else 未支付且已过期/已关闭
        PS-->>OC: 6004 订单已关闭或已过期，无法支付
    else PENDING 且 expire_at > now
        PS->>DB: UPDATE t_order SET status=1, paid_at=?<br/>WHERE order_no=? AND user_id=? AND status=0 AND expire_at > now
        PS->>DB: INSERT t_user_coupon(order_no 唯一, face_value 快照, status=0)
        PS-->>OC: PaymentResult(order, alreadyPaid=false)
        Note over PS,DB: 同一事务；任一步失败全部回滚
    end
    C->>UQ: GET /api/v1/users/me/coupons
    UQ->>DB: 查询当前用户 t_user_coupon 分页
```

- **行锁**：支付整个方法处于 `@Transactional`，第一步 `SELECT ... FOR UPDATE` 锁定订单行；同一订单的并发支付/关单被串行化。
- **状态判断**：已支付订单直接幂等返回，不再写数据库；非 `PENDING` 或 `expire_at <= now` 抛 `6004`。
- **CAS 更新**：`payIfPending` 再次带 `status=0 AND expire_at > now` 条件；返回 0 说明并发状态已变化，抛 `6004`。
- **发券**：同一事务内读取优惠券模板、插入 `t_user_coupon`（`orderNo`、`userId`、`couponId`、`faceValue` 快照、`status=0`、`receivedAt=now`）。`t_user_coupon.order_no` 唯一索引是发券幂等最后防线；优惠券模板缺失或插入失败会抛异常回滚支付。
- **接口语义**：首次成功 message 为“支付成功，优惠券已发放”；重复支付 message 为“订单已支付，无需重复支付”；`PaymentResult(order, alreadyPaid)` 供 Controller 决定文案。
- **查询**：`GET /api/v1/users/me/coupons?page=&size=` 只读当前用户；按 `received_at desc, id desc`；返回 `UserCouponVO`（`orderNo`、`couponId`、`faceValue`、`status`、`statusText`、`receivedAt`）。状态枚举 0 未使用、1 已使用、2 已过期；当前只写入 0，核销/过期流转在后续。
- **没有改变库存**：支付成功不调用 Redis、不改变库存；库存已在下单时预扣、在关单时回补。

### 3.9 状态机、支付/关单竞态与库存不变量

```mermaid
stateDiagram-v2
    [*] --> PENDING: 订单消费落库
    PENDING --> PAID: 支付 CAS 成功 + 发券
    PENDING --> CLOSED: 到期关单 CAS 成功 + DB库存回补
    PAID --> PAID: 重复支付幂等返回
    CLOSED --> CLOSED: 重复关单消息/扫描（返回 null）
```

设计上的不变量：

1. 同一订单最多一张用户券：支付状态只有一次从 `PENDING` 变为 `PAID`；数据库 `t_user_coupon.order_no` 唯一。
2. 同一订单的支付/关单不会同时成功：支付和关单都会先锁定同一订单行，再检查状态；数据库行锁串行化它们，CAS 拒绝过期/非待支付状态。
3. 同一订单的 DB 库存最多回补一次：`closeIfUnpaid` CAS 只有一个调用能成功；`increaseStock` 的 `available_stock < total_stock` 防止超出总库存。
4. 同一订单 Redis 库存最多回补一次：`restore_stock.lua` 使用 `seckill:compensate:{orderNo}` 的 NX 标记；与创建订单失败回滚共享同一标记。关单不删除用户资格/映射。
5. 抢购不超卖：Redis Lua 预扣是入口闸门，数据库库存 CAS + CHECK 是最终防线。
6. 关单后支付返回 6004；支付后关单消息到达时 CAS 影响 0 行，不会把订单改为 CLOSED；终态不可逆。

边界：

- Redis 回补失败不回滚 DB，可能出现 DB 库存已加、Redis 库存仍偏低的短暂/长期偏差，需要重试或对账。
- 延迟消息 TTL 与 `expire_at` 的精度、消费者时钟与数据库时钟差异都会影响“最早何时能关单”；兜底扫描提供秒级兜底，但 `closeIfUnpaid` 始终以数据库时间为准。
- 支付/关单的并发验证是单实例、脚本场景；行锁在单 MySQL 内有效，不涉及分布式事务。

### 3.10 死信与失败处理汇总

| 场景 | 当前行为 | 结果 |
| --- | --- | --- |
| 订单创建消息：业务失败（DB 库存不足等） | 调用 `rollback.lua`，重试补偿；成功后 ACK | Redis 预扣回滚，订单不创建 |
| 订单创建消息：系统异常 | 本地重试 3 次（退避 200ms×次数）→ NACK | 进统一 DLQ，不自动回滚 Redis |
| 关单消息：非法字段/空订单号 | 直接 NACK | 进统一 DLQ |
| 关单消息：关单异常（DB/库存回补失败） | 本地重试，耗尽/中断后 NACK | 进统一 DLQ；DB 事务回滚 |
| 关单消息：订单已支付/已关闭/未到期 | `closeOrder` 返回 null，ACK | 无需操作（未到期则等待兜底/重投场景） |
| 延迟消息发送失败 | 只记 ERROR，不阻断订单创建事务 | 兜底扫描托底 |
| Redis 回补失败 | 重试后 ERROR（库存 Key 不存在直接 ERROR） | DB 已回补，待对账 |
| DLQ | 统一进入 `seckill.order.dlx.queue` | 当前无自动重放/告警，需管理台人工处理 |

> 注意：关单消费者“未到期返回 null 仍 ACK”是当前实现。正常延迟队列不应早到；若发生早到（历史精度问题或时钟偏差），只能依赖兜底扫描。文档与验收脚本因此同时验证延迟路径和兜底路径；对“消息提前到达但消费成功 ACK”没有自动重投机制，这是当前设计需要如实说明的边界。

### 3.11 可观测性、统一响应与参数校验（Day 4）

- **traceId 链路**：`TraceIdFilter` 最高优先级执行一次，先检查请求头 `X-Trace-Id`（允许 8–64 位字母、数字、下划线、短横线），不合法或缺失时生成 32 位十六进制 UUID；将 traceId 放入 SLF4J MDC、响应头 `X-Trace-Id`，并随所有 `Result` 响应体返回。即使进入拦截器、异常处理器或 404，也返回同一个 traceId；请求结束后清理 MDC，避免线程复用污染。
- **响应统一**：`Result` 增加 `traceId` 字段；HTTP 仍统一 200 + 业务 code。Controller 参数校验（`@Validated` + `@Min`/`@Max`/`@Positive`/`@NotBlank`）与请求体 `@Valid` 均转换为 `4001`；JSON 格式错误、Content-Type/MediaType 不支持、缺少/非法绑定参数、未知路径也统一为 JSON 错误。
- **异常细化**：`GlobalExceptionHandler` 在原有 `BizException`、DTO 校验、约束校验、重复键、数据完整性、类型转换等处理之外，新增 `HandlerMethodValidationException`（方法参数校验）、`HttpMediaTypeNotSupportedException`、`HttpMediaTypeNotAcceptableException`、`ServletRequestBindingException` 的统一映射；未预期异常记录 ERROR，响应不暴露 SQL、堆栈和内部异常文本。
- **日志**：`application.yml` 的 console pattern 增加 `[traceId:%X{traceId:-}]`；`com.example.seckill` 日志级别从 `debug` 调整为 `info`，减少 MyBatis SQL 噪音；业务日志仍保留发布、预扣、消息确认、支付/关单、状态冲突、缓存失效失败等关键事件，可凭 traceId 串联同一次请求。
- **参数边界**：活动分页 page ≥ 1、size 1–50，活动 ID 为正数，订单号非空且不超过 64 字符；服务层仍保留业务规则校验（时间先后、库存 > 0、领券状态等），控制器校验只是更早的输入防御。
- **Actuator**：暴露 `health`、`info`、`metrics`；`/actuator/metrics` 可查看 `http.server.requests` 等基础指标，`info` 当前为 `version=0.5.0`、`stage=day5`；健康检查包含 DB、Redis（PING）、RabbitMQ、磁盘。Day 5 打开 `server.tomcat.mbeanregistry.enabled` 以观察 `tomcat.threads.*`，Day 5 的压测脚本另通过 RabbitMQ 管理 API 采集队列深度；尚未接 Prometheus 或外部链路收集。

### 3.12 Day 5 压测与性能优化

- **压测链路**：`scripts/day5-prepare-users.py` 准备 4500 个独立用户与 JWT CSV；`scripts/day5-run-load.py` 先创建并预热测试活动，再调用 JMeter（`jmeter/seckill.jmx`）、解析 JTL 失败分类、采样 Tomcat/Hikari/CPU/堆与 RabbitMQ order 队列深度，并用 `--settle-timeout` 等待订单落库和超时关单结算后再核对。每档 4500 请求：100×45、300×15、500×9；成功以业务 `code=0` 判定。
- **基线结论**：旧代码 + Tomcat 默认 200 线程下，300/500 并发分别有 104/413 个请求被 HTTP 连接拒绝；Hikari 峰值仅 14–16/30。订单创建落库跨度 39–46 秒，单活动优惠券行锁（扣库存 UPDATE 平均约 52ms、最大 650ms，累计锁等待约 686s）是消费侧主要瓶颈；统计接口多次独立查询造成过程性假性不一致。详见 [pressure-test-report.md](pressure-test-report.md)。
- **优化与取舍**：`OrderCreationService` 改为事务内先插入订单、再做库存 CAS 并发布事件，成功日志移到消费者提交后；`ActivityStatsService.getStats` 加只读 `REPEATABLE_READ` 事务，让数据库侧统计同快照；Tomcat 由 500 线程中间方案最终调到 800 线程/`accept-count=1000`/`acceptor-thread-count=4`。Hikari 30 与消费者并发 4–8 保持不变，因为连接池没有饱和，盲目并发只会增加行锁排队。
- **最终结果**：v0.5.0/day5 在 100/300/500 下成功 4500/4500、4486/4500（14 个连接拒绝）、4345/4500（155 个连接拒绝）；超卖专项库存 100 恰好 100 单成功、结算后库存恢复 100；113 个单测与 Day 1–4 验收 44/47/61/59 全通过，一致性 SQL 活动 1–65 全 OK。吞吐受同机噪声影响并非全面提升（100 预热后 789.06 rps、300 为 736.98 rps、500 为 1044.08 rps），不能当作生产容量。入口突发拒绝、单活动行锁、持续/混合压测仍是边界，后续方向见 §10。

## 4. 数据模型

```mermaid
erDiagram
    t_user {
        bigint id PK
        varchar username UK
        varchar password
        varchar phone
        varchar role
        tinyint status
        datetime created_at
        datetime updated_at
    }
    t_activity {
        bigint id PK
        varchar title
        varchar description
        datetime start_time
        datetime end_time
        tinyint status
        datetime created_at
        datetime updated_at
    }
    t_seckill_coupon {
        bigint id PK
        bigint activity_id FK,UK
        varchar name
        decimal face_value
        decimal price
        int total_stock
        int available_stock
        datetime created_at
        datetime updated_at
    }
    t_order {
        bigint id PK
        varchar order_no UK
        bigint user_id
        bigint activity_id
        bigint coupon_id
        decimal amount
        tinyint status
        datetime(6) expire_at
        datetime(6) paid_at
        datetime(6) closed_at
        datetime created_at
        datetime updated_at
    }
    t_user_coupon {
        bigint id PK
        bigint user_id
        bigint coupon_id
        varchar order_no UK
        decimal face_value
        tinyint status
        datetime received_at
    }
    t_user ||--o{ t_order : "下单"
    t_activity ||--o{ t_order : "归属"
    t_seckill_coupon ||--o{ t_order : "快照"
    t_activity ||--|| t_seckill_coupon : "逻辑 1:1"
    t_order ||--o| t_user_coupon : "支付成功后发券"
```

说明：

- 表之间没有物理外键；关联关系由业务事务、唯一索引与代码查询保证，便于测试准备与后续拆分。
- `t_seckill_coupon` 的 `CHECK (total_stock >= 0 AND available_stock >= 0 AND available_stock <= total_stock)` 是库存不越界的最后防线；`increaseStock` 还会显式带 `available_stock < total_stock`。
- `t_user.role` 为 `USER` / `ADMIN`；`status` 1 正常、0 禁用。
- `t_activity.status`：0 草稿、1 已发布、2 已结束。当前有 0→1 发布流转；抢购会按开始/结束时间与状态 1/2 校验，尚无定时任务把状态自动迁移到 2。
- `t_order.status`：0 待支付 `PENDING`、1 已支付 `PAID`、2 已关闭 `CLOSED`。支付/关单已实现；`PAID`、`CLOSED` 为终态。
- `t_order` 约束与索引：`uk_order_no(order_no)` 唯一并服务单条查询/支付/关单定位；`uk_user_activity(user_id, activity_id)` 是一人一活动的最终约束；`idx_order_status_expire(status, expire_at)` 服务超时扫描；`idx_order_user_created(user_id, created_at)` 服务我的订单排序。支付/关单入口按 `order_no` 查单并对该行加锁。
- `t_order.expire_at/paid_at/closed_at` 使用 `DATETIME(6)`，与 Java 时间精度对齐；初始化脚本包含旧库升级用的幂等 `ALTER TABLE ... MODIFY COLUMN`。
- `t_user_coupon`：`order_no` 唯一；索引 `(user_id)`、`(user_id, received_at)`；`status` 0 未使用、1 已使用、2 已过期；`face_value` 为发券时面值快照。当前只插入 `status=0`。
- `amount` 保存抢购价快照，而不是查询时重新读取当前价格。
- 管理员种子通过 `INSERT IGNORE` 写入；`db/init.sql` 可重复执行且不删除已有数据。Day 2 通过 `CREATE TABLE IF NOT EXISTS` 增补 `t_order`，Day 3 增补 `t_user_coupon` 与列类型升级；Day 4 不新增表或列，新增统计数据比较与只读一致性 SQL 脚本。
- JVM/Jackson/MySQL 时区统一为 `Asia/Shanghai`。

初始化方式与字段定义见 [db/init.sql](../db/init.sql)。

## 5. Redis Key 与 Lua 设计

所有 Key 由 `RedisKeys` 生成，脚本在 `src/main/resources/lua/`：

| Key 模板 | 结构 | TTL | 用途 |
| --- | --- | --- | --- |
| `seckill:activity:{activityId}` | String（ActivityVO JSON） | 10 分钟 + 0~120 秒抖动 | 活动详情缓存 |
| `seckill:null:activity:{activityId}` | String `"1"` | 60 秒 | 空值缓存，防穿透 |
| `seckill:stock:{activityId}` | String（整数） | 活动结束 + 1 天，最少 60 秒 | 实时库存；发布预热，预扣/回滚/关单回补修改 |
| `seckill:users:{activityId}` | Set | 首次创建时设为库存剩余 TTL，不续期 | 已参与用户，一人一单的第一层；关单不清理 |
| `seckill:order:{activityId}:{userId}` | String（orderNo） | 与库存 Key 相同 | 用户资格/订单映射，重复请求返回同一订单号；关单不清理 |
| `seckill:queued:{orderNo}` | String（userId） | 24 小时 | 落库前订单查询快照；消费成功后删除 |
| `seckill:compensate:{orderNo}` | String `"1"` | 24 小时 | **创建失败回滚/关单库存回补共用的幂等标记** |
| `seckill:seq:order:{yyyyMMdd}` | String（整数） | 2 天 | 订单号日序列 |
| `seckill:limit:user:{userId}` | ZSET（member=请求 UUID，score=Redis TIME 毫秒） | 窗口 1 秒 + 1 秒冗余 | 单用户 1 秒滑动窗口限流；记录窗口内请求时间 |

Lua 脚本：

- `seckill.lua`：检查库存 Key 是否存在、判断用户是否已购、库存是否 <=0、扣减库存、SADD 用户（首次设置 TTL）、写订单映射；返回 0/1/2/3。
- `rollback.lua`：`compensate` NX 标记；映射匹配时删除映射/用户/queued 并 INCR 库存；返回 0/1。
- `rate_limit.lua`（Day 4）：KEYS=[限流 ZSET]，ARGV=[limit, windowMillis, member, ttlMillis]；使用 Redis `TIME` 得到当前毫秒时间，`ZREMRANGEBYSCORE` 清理窗口外成员，`ZCARD` 判断是否达到阈值；未达到则 `ZADD` 当前成员、`PEXPIRE` 并返回 1，达到则返回 0。拒绝请求不写入成员。
- `restore_stock.lua`（Day 3）：KEYS=[stock, compensate]，ARGV=[orderNo]。若补偿标记已存在返回 0；否则 `SET compensate 1 EX 86400`；库存 Key 缺失返回 2；存在则 INCR 并返回 1。只恢复库存，**不删除** users/mapping/queued。

约束与注意：

- **不让业务直接拼 Key**：全部通过 `RedisKeys` 生成。
- **TTL**：活动缓存、空值缓存、库存、映射和限流都有 TTL；queued 与补偿标记 24 小时覆盖异步处理/重投窗口。`users` Set 不续期。
- **Lua 原子性**：四个脚本通过 `DefaultRedisScript` 执行，结果为 Long；模板 execute 返回 null 统一视为异常（调用方映射为 -1 或 5000）。滑动窗口限流依赖 Redis 服务端 `TIME`，不依赖应用服务器时钟；Redis 限流调用异常或返回非预期值时仍 fail-closed。
- **发布时清理**：删除详情缓存、空值缓存与 `seckill:users:{id}`，再写入 `seckill:stock:{id}`。
- **不依赖分布式锁**：库存/资格/映射/补偿均用 Lua 原子完成；数据库最终一致性靠唯一索引与 CAS。支付/关单并发使用数据库行锁。
- **关单不恢复资格**：这是明确产品约定；`restore_stock.lua` 是唯一能新增库存但不清理用户集合的库存脚本。

## 6. 一致性与故障处理

| 场景 | 当前行为 | 说明 / 边界 |
| --- | --- | --- |
| 并发注册同名用户 | 先查重；数据库唯一索引兜底，捕获后返回 `4090` | 唯一索引是最终保证 |
| 并发发布同一活动 | CAS 条件更新只有一个成功，其余返回 `4090` | 失败方不做 Redis 预热 |
| 发布预热失败 | 尝试把状态从 1 改回 0，返回 `5000` | 极端崩溃/补偿失败窗口存在，需对账；见 3.3 |
| 并发抢购同一活动（多人） | Lua 原子扣减 Redis 库存；数据库 CAS 兜底 | 200 并发抢 100 库存验收：成功 100、售罄 100 |
| 同一用户并发/重复抢购 | Lua 先判用户集合，返回已有 orderNo；DB `uk_user_activity` 最终兜底 | 重复请求不扣库存 |
| 单用户高频抢购 | Redis ZSET + Lua 滑动窗口，1 秒内最多 5 次；超出返回 `4290` | 只限单用户；没有全局/活动级/IP 限流 |
| 活动在预扣前后刚好结束 | 预扣成功后再次检查结束时间，已结束则 `rollback.lua` 并返回 `6002` | 收紧边界窗口，但不是与活动状态完全原子的判定 |
| 管理端编辑与下单并发 | 编辑只写白名单字段，不更新库存列；更新活动带 `status` 条件并校验影响行数 | Day 4 修复了整实体写回覆盖并发库存扣减的丢失更新 |
| 管理端编辑缓存清理失败 | 数据库已提交，记录 ERROR，返回 `5000`；旧缓存等待 TTL 或下一次成功删除 | 缓存与 DB 最终一致，不是分布式事务 |
| 管理端并发编辑同一活动 | 活动更新带 `id + status` 条件，影响 0 行返回 `4090` | 非库存字段没有版本号；后写可能覆盖先写 |
| Redis 限流故障 | 抛 `5000`，fail-closed | 不降级放行 |
| Redis 库存 Key 缺失/格式错 | Lua 返回 3，接口 `5000` | 抢购依赖已预热的 Redis 库存，不降级查库抢购 |
| 统计读取 Redis 失败 | 记录 warning，`redisStock` 与 `redisUsers` 都返回 `null` | 不保留部分读取结果；一致性字段按可用性计算 |
| Redis 预扣成功、MQ 发送失败 | `rollback.lua` 归还库存、删映射/用户/queued，返回 `5000` | 补偿失败只记 error |
| MQ 消费重复投递 | 先按 orderNo 查库，已存在直接 ACK；唯一键冲突再做幂等/补偿 | 消费端幂等，不依赖 Broker 只投一次 |
| 订单创建 DB 库存 CAS 失败（`BizException`） | 消费者调用 `rollback.lua`，成功后 ACK；补偿失败重试，耗尽进 DLQ | 防止 Redis 与 DB 长期不一致 |
| 订单创建消费系统异常 | 本地重试，耗尽进 DLQ | 不自动回滚 Redis，避免不确定事务超卖 |
| 支付重复请求 | 行锁后看到 `PAID` → 幂等返回，不再发券 | 唯一约束 `t_user_coupon.order_no` 最后防线 |
| 支付已关闭/已过期订单 | 抛 `6004` | 终态不可逆 |
| 并发支付 + 关单 | 同一行程锁串行化；先到者成功，后到者状态不满足而失败/无操作 | 终态只可能是 `PAID` 或 `CLOSED` |
| 支付成功但发券插入失败 | 同一事务回滚支付与发券 | 不会出现已支付但无券 |
| 关单重复消息 / 扫描并发 | `closeIfUnpaid` CAS 只有一次成功；DB 与 Redis 各回补一次 | 第二次返回 null / Lua 返回 0 |
| 关单 DB 库存回补失败 | `increaseStock` 影响 0 行 → 异常回滚关单 | 订单仍 PENDING，等待重试/兜底 |
| 关单只提交 DB、Redis 回补失败 | 重试并记录 ERROR；DB 不回滚 | 可能出现 Redis 库存偏低，需对账 |
| 延迟消息发送失败/丢失 | 兜底扫描按 `expire_at + grace` 关单 | 关单延迟增加，但不会永久待支付 |
| 延迟消息早到（如历史精度问题） | `closeIfUnpaid` 0 → 当前消费者 ACK | 依赖兜底扫描；已用 DATETIME(6) 降低发生概率 |
| 延迟消息非法/关单消费异常重试耗尽 | NACK 进统一 DLQ | 无自动重放/告警 |
| Redis 读故障（详情） | 回源数据库；库存读取异常时展示数据库快照 | 抢购与限流仍 fail-closed |
| Redis 读故障（订单查询） | 返回 `5000` | queued 快照不可读时不猜测状态 |
| Redis 缓存 JSON 损坏 | 删除缓存并按未命中回源 | 自愈 |
| 请求体字段/日期格式错误 | `HttpMessageNotReadableException` → `4001` | 不暴露 Jackson 细节 |
| 分页/ID/订单号等 Controller 参数非法 | `@Validated` + 约束注解触发校验，统一返回 `4001` + traceId | 服务层仍保留业务规则校验 |
| 请求 Content-Type 或绑定参数不支持 | `HttpMediaTypeNotSupportedException` / `ServletRequestBindingException` → `4001`；方法参数校验 → `4001` | 返回统一 JSON，不返回默认错误页 |
| 未知 ID 与草稿活动详情 | 统一 `4040`，写空值缓存 | 不暴露草稿存在性 |
| 未捕获异常 | 全局处理返回 `5000`，服务端 error 日志 | 不返回堆栈/SQL |
| 过期或签名不合法 Token | 拦截器直接写统一 JSON，`4010` | HTTP 200 约定对拦截器同样生效 |

已知可靠性缺口（面试时应主动说明）：

1. **发送确认超时的不确定性**：Broker 实际已接收消息但客户端未收到 confirm 时，服务端会回滚 Redis 预扣并返回失败；消息仍可能被消费并创建订单。数据库 CAS 与唯一索引能防止超卖/重复订单，但客户端看到的失败与最终订单状态可能不一致，Redis 与数据库库存可能出现需要核对的偏差。后续应加入本地消息表/Outbox 与按 orderNo 的对账。
2. **系统异常进入 DLQ 时保留 Redis 预扣**：消费者无法判断数据库事务是否已提交，选择不回滚以避免超卖；代价是可能少卖/库存显示偏低，需要 DLQ 重放或人工核对。
3. **发布与预热的非原子窗口**没有自动对账修复。
4. **关单后的 Redis 回补是 best-effort**：数据库已关单并回补，Redis 失败/键缺失只记录 ERROR，不回滚也不自动补齐。
5. **延迟关单消息一旦早到并被 ACK，不会自动重投**：当前依赖兜底扫描；`DATETIME(6)` 修复了数据库四舍五入导致的早到，但时钟偏差等仍可能触发，后续可考虑“未到期不 ACK/延迟重投”策略。
6. **延迟队列 TTL 固定**：`pay-timeout` 是全局配置，修改后要重建队列；不能按订单定制延迟；多实例兜底扫描依赖 CAS 幂等但没有分布式调度锁。
7. **无自动 DLQ 重放、告警和运维页面**：死信只能通过 RabbitMQ 管理台或日志人工处理。
8. **限流边界**：只有单用户 1 秒滑动窗口（默认 5 次），没有全局/活动级/IP 限流；ZSET 成员靠 TTL 清理，窗口外成员在脚本内按 `TIME` 删除；Redis 故障直接拒绝抢购。
9. **模拟支付边界**：无真实支付渠道/签名验证/回调重试；优惠券只发不核销、不过期；订单金额与券面值未接入财务对账。
10. **活动结束边界仍非原子**：预扣成功后的复查可以拦住“校验后到预扣完成之间结束”的多数请求，但无法与活动结束状态完全原子；已成功发出并被确认的消息仍可能继续落库，订单超时/对账依赖既有机制。
11. **管理端编辑缺少版本号**：只对库存列做了字段白名单保护；标题、价格等非库存字段的并发编辑是后写覆盖先写，没有 `version` 乐观锁。缓存删除在 DB 提交后执行，失败需重试或等待 TTL。
12. **traceId 仅单进程**：没有跨服务传播、Prometheus 指标、链路采样或日志聚合；Actuator 默认暴露且未加认证，生产需限制访问。

## 7. 安全设计

- **密码**：BCrypt 哈希存储；注册、登录、当前用户响应均不包含密码字段；登录失败统一提示。
- **JWT**：HS256；密钥通过 `JWT_SECRET` 注入并强制 ≥ 32 字节；解析时校验签名、签发方和有效期。Token 过期与无效分别给出可读提示，但不暴露签名字节等信息。
- **授权**：管理端接口在 JWT 认证之后做 `ADMIN` 角色校验；角色来自 Token 声明，登录时写入数据库当前角色。抢购、订单、支付、优惠券接口从 `UserContext` 取当前用户，不接收客户端传入的用户 ID。
- **订单/优惠券隔离**：单条订单查询、支付、我的优惠券都按当前用户过滤；订单不存在或属于他人统一 `4040`。
- **输入校验**：DTO 使用 Jakarta Validation；Day 4 起 Controller 用 `@Validated` 约束分页、ID、订单号等参数，非法请求统一返回 `4001`；服务层补充跨字段规则（时间先后、结束时间晚于当前、库存 > 0、已发布活动不可改时间等）。Lua 的 userId、orderNo 均由服务端生成/从上下文取得。
- **消息安全**：JSON 转换器限制 trusted packages 为 `com.example.seckill`、`java.util`、`java.lang`；生产者设置 messageId；消费者校验字段完整性并把不合法消息送入 DLQ。消息来自内部 Broker，接口不直接接受调用方传入的 OrderMessage/OrderCloseMessage。
- **SQL 注入**：使用 MyBatis-Plus 参数绑定与 `#{}` 占位；发布、库存、支付、关单 CAS SQL 使用 `@Param` 绑定。
- **错误信息**：统一异常处理不返回 SQL、堆栈和内部异常文本。
- **当前不足**：无 Token 吊销/退出登录与刷新机制；未配置 CORS；Knife4j 与 Actuator 默认无认证；RabbitMQ 默认账号密码仅适合本地；没有 IP/全局限流与风控；模拟支付没有支付密码/二次校验。生产部署需保护文档、健康详情和管理台。

## 8. 可观测性

- Actuator 暴露 `health`、`info`、`metrics`；本地 `show-details=always`。健康检查包含 `db`、`redis`、`rabbit`、`diskSpace`、`ping`。
- 自定义 `RedisPingHealthIndicator` 替代 Boot 自动配置的 Redis 健康检查：Bean 名与自动配置的 `redisHealthIndicator` 相同，Boot 在已有同名 Bean 时退让；只发送 `PING`，避免解析旧版 Redis（如 Windows 5.0.14.1）INFO 输出中带反斜杠路径时因 Properties 转义规则误判 DOWN。
- RabbitMQ 管理台可用于观察：
  - `seckill.order.queue`（订单消费者 4）
  - `seckill.order.delay.queue`（无消费者，`x-message-ttl=pay-timeout`，DLX 指向 close exchange）
  - `seckill.order.close.queue`（关单消费者 4）
  - `seckill.order.dlx.queue`（统一死信，无消费者）
  - 绑定关系、队列深度、消息速率和消费者数。
- 关键业务日志：活动创建/发布、发布预热失败与补偿、限流与 Lua 返回、queued 快照写入失败、消息发送确认/退回/超时、回滚补偿结果、订单创建幂等/重试/进入 DLQ、支付成功/重复支付/发券、关单成功/数据库回补失败、Redis 回补结果（成功/幂等/库存键缺失/重试耗尽/被中断）、兜底扫描候选数/关闭数/失败数、未处理异常。
- 兜底扫描每 15 秒一次且无到期订单时只打 DEBUG，避免日志噪音；有候选/失败时 INFO/ERROR。
- Day 4 增加 `TraceIdFilter`：每个请求从 `X-Trace-Id` 读取（8–64 位安全字符）或生成 32 位十六进制 UUID，写入 MDC、响应头和 `Result.traceId`；日志 pattern 使用 `[traceId:%X{traceId:-}]`，`com.example.seckill` 默认级别调整为 `info`，避免 MyBatis SQL 日志刷屏。
- Actuator 暴露 `health`、`info`、`metrics`；`/actuator/metrics` 可看 `http.server.requests` 等基础指标，`info` 为 `version=0.5.0`、`stage=day5`。Day 5 还暴露 Tomcat `tomcat.threads.*` 指标，并通过 RabbitMQ 管理 API 采集队列深度用于压测；尚未接入 Prometheus、外部链路追踪、日志聚合或告警。

## 9. 测试与验证

| 层级 | 工具 | 覆盖内容 |
| --- | --- | --- |
| 单元测试（Day 1，17 个） | JUnit 5 + Mockito | JWT 生成/解析/过期/篡改/密钥长度；注册、登录、当前用户；Redis 健康检查 |
| 单元测试（Day 2，37 个） | JUnit 5 + Mockito | 秒杀服务各返回分支、限流器、订单号生成器、订单创建事务、订单查询、消息消费者、统计服务 |
| 单元测试（Day 3，35 个） | JUnit 5 + Mockito | 支付/发券幂等与异常、关单事务/afterCommit/Redis 回补重试、关单消息消费者重试与 DLQ、延迟消息生产者、afterCommit 监听器、兜底扫描任务、优惠券分页查询；`OrderCreationServiceTest` 更新事件发布 |
| 单元测试（Day 4，22 个） | JUnit 5 + Mockito | 滑动窗口限流调用与异常、活动详情缓存命中/空值/回源/损坏/写失败/失效、管理端编辑白名单字段与缓存失效、traceId 过滤器与 `Result.traceId`、统计一致性字段、活动结束竞态回滚、关单/支付既有测试更新 |
| 单元测试（Day 5，2 个） | JUnit 5 + Mockito | `OrderCreationServiceTest` 验证先插订单再库存 CAS、`rollbackFor=Exception.class` 与库存不足不发布事件；`ActivityStatsServiceTest` 验证 `@Transactional(readOnly=true, REPEATABLE_READ)` 统计快照声明 |
| Day 1 冒烟 | `scripts/day1-smoke-test.py` | 真实 HTTP + Redis 检查：注册登录、权限、活动创建/发布、缓存与库存 Key、错误码 |
| Day 2 验收 | `scripts/day2-acceptance-test.py` | 健康检查、抢购/重复/查询/统计/限流、200 并发抢 100 库存、DB/Redis 一致性、RabbitMQ 拓扑与队列检查 |
| Day 3 验收 | `scripts/day3-acceptance-test.py` | 拓扑与 health、支付幂等/并发、券发放唯一、延迟关单、关单后 DB/Redis 库存与资格保留、重复关单、并发支付/关单竞态、DLQ 非法消息 |
| Day 4 验收 | `scripts/day4-acceptance-test.py` | Actuator health/info/metrics；traceId 透传/生成与统一异常；活动编辑和缓存更新失效、空值缓存、TTL、滑动窗口、并发编辑与下单、活动结束竞态、Redis 库存 Key 缺失 fail-closed |
| Day 5 压测/超卖专项 | `scripts/day5-prepare-users.py`、`scripts/day5-run-load.py`、`jmeter/seckill.jmx` | 准备 4500 独立用户与 token；100/300/500 并发基线/优化复测、JTL 失败分类、资源监控与结算等待；库存 100 的超卖专项；结果见 [pressure-test-report.md](pressure-test-report.md) |
| 对账 | `scripts/consistency-check.sql` | 只读核对 DB 库存恒等式、越界库存、孤立订单/优惠券、活跃订单重复、用户券重复；Redis 侧通过 stats 与验收脚本比较 |
| 手工/文档 | Knife4j、curl 示例、RabbitMQ 管理台 | 接口可调试性、队列与死信观察 |

当前实际验证结果（Docker Compose：MySQL 8.0.46、Redis 7.2-alpine、RabbitMQ 3.13-management-alpine；JDK 17；v0.5.0 / day5；2026-12-26）：

- `./mvnw test`：**113 个测试全部通过**（Day 1：17，Day 2：37，Day 3：35，Day 4：22，Day 5：2）。
- Day 1 冒烟：**44/44 通过**（v0.5.0 Day 5 回归，创建活动 id=53；日志 `../.tmp/day5-final-day1.log`）。
- Day 2 验收：**47/47 通过**（Day 5 最终回归需先清掉 Day 3 故意注入的 DLQ 消息，否则“队列与 DLQ 无堆积”检查失败；清空后复跑通过，活动 id=64/65；200 并发用户抢 100 库存耗时约 0.42 秒，成功 100、售罄 100、唯一订单 100、唯一用户 100；日志 `../.tmp/day5-final-day2.log`）。
- Day 3 验收：**61/61 通过**（v0.5.0 Day 5 最终回归；支付幂等成功、并发支付/关单终态唯一、重复支付只发一张券、延迟关单最终延迟 0.0s、关单后 DB/Redis 库存各回补一次且购买资格保留、重复关单不重复回补、非法关单消息进入 DLQ；日志 `../.tmp/day5-final-day3.log`）。
- Day 4 验收：**59/59 通过**（v0.5.0 Day 5 最终回归，约 17 秒；覆盖 Actuator health/info/metrics、traceId 透传与生成、统一异常响应、参数校验、缓存命中/空值/更新失效、1 秒滑动窗口、管理端编辑与下单并发、活动结束竞态、Redis 库存 Key 缺失，以及统计一致性字段；日志 `../.tmp/day5-final-day4.log`）。
- 一致性 SQL：活动 1–65 的 `stock_identity` 与 `stock_range` 全部 OK；四类异常（无活动订单、无优惠券订单、无订单用户券、无优惠券活动）查询均为 0 行；重复活跃订单、重复用户券查询均为空（日志 `../.tmp/day5-final-consistency.txt`）。
- Day 5 同机压测（最终 v2，Tomcat max threads=800）：100/300/500 并发（每档 4500 请求）成功分别为 4500/4486/4345，HTTP 连接拒绝分别为 0/14/155，失败集中在初始突发；库存 100 的超卖专项 4500 请求恰好 100 单成功、其余 4400 个为业务售罄响应，结算后全部关闭、库存恢复 100。完整环境、方法、吞吐/P95/P99 与限制见 [pressure-test-report.md](pressure-test-report.md)（原始数据在 `seckill/.tmp/day5/`，不入库）。
- 历史复盘：首轮 Day 3 验收曾失败，延迟关单实际延迟 12.0s；根因是 `DATETIME` 秒级四舍五入导致消息提前到达、关单 CAS 返回 0 被 ACK；改为 `DATETIME(6)` 后复验 61/61，详细过程见 [day3-report.md](day3-report.md)。
- 历史复盘：Day 4 开发中曾复现并修复一次并发丢失更新：管理端编辑活动最初用整实体 `updateById`，覆盖了并发订单创建扣减后的库存。改为白名单 SQL 后，“并发编辑 + 下单”与一致性 SQL 通过；详细数据与修复过程见 Day 4 验收报告。
- 单元测试不依赖 Spring 上下文和外部中间件；真实数据库/Redis/RabbitMQ 行为由验收脚本和手工检查验证。Day 5 新增了同机一次性 JMeter 突发压测（100/300/500 并发各 4500 请求）和超卖专项，但仍没有真实 Broker 故障注入、长时间稳定性/混合场景压测、独立压测机或持续容量观测；300/500 并发仍分别有 14/155 个初始连接拒绝，消费侧仍受单活动优惠券行锁限制。

## 10. 演进方向

1. **可靠性增强**：本地消息表/Outbox、事务消息、按 orderNo 的定时对账与自动修复；DLQ 重放、告警与运维页面；关单 Redis 回补失败的补偿任务。
2. **支付与优惠券**：真实支付渠道、回调验签、退款/对账；优惠券核销、过期、折扣计算与用户券状态流转。
3. **延迟关单优化**：可选支付超时（按订单设置不同延迟）、未到期消息重投/延迟策略、时钟偏差监控、独立延迟队列参数管理。
4. **活动结束与对账**：活动结束定时任务、Redis/数据库库存与订单核对、异常修复脚本。
5. **限流与安全**：在单用户滑动窗口基础上补全局/活动级 QPS、IP/用户维度组合限流，管理端认证加固，生产关闭或保护 Knife4j/Actuator。
6. **观测与压测**：Day 5 已补同机一次性 JMeter 压测、P95/P99、失败分类与瓶颈证据（入口 Tomcat、单活动优惠券行锁）；后续接 Prometheus、独立压测机、持续/混合场景压测、外部链路追踪，并优化单行锁或拆分热点活动。
7. **交付**：部署文档、更多故障注入、复盘、简历描述与面试追问演练。

## 11. 面试可讲的八个设计点

1. **Redis + Lua 预扣与三层库存防线**：把“查库存、查一人一单、扣减、记用户、写订单映射”合成一次原子操作，避免分布式锁与多命令竞态；数据库 CAS、CHECK 和唯一索引做最终兜底。能讲清每一层解决什么问题、为什么不是只有 Redis 或只有数据库。
2. **MQ 可靠性边界**：publisher confirm/return + 超时回滚、手动 ACK、业务失败补偿、系统异常重试进 DLQ、为什么有些情况不能自动回滚 Redis。重点不是“用了 RabbitMQ”，而是知道确认超时、重复投递、DB 事务不确定时分别怎么处理。
3. **幂等与一致性**：Redis 映射快速幂等、消费端 orderNo 查询、数据库唯一键、补偿 Lua 的 NX 标记；能说明 `QUEUED` 不代表订单已落库，以及客户端需要轮询结果。
4. **延迟关单双保险**：事务提交后才发延迟消息（afterCommit）解决“消息先于订单可见”；TTL + DLX 做队列级延迟；CAS 关单保证延迟消息、重复投递与兜底扫描只生效一次；关单 DB 事务与 Redis afterCommit 回补的边界。
5. **支付/关单并发与发券幂等**：同一订单行锁串行化支付和关单，CAS 保证终态不可逆；支付成功与发券在同一事务；`t_user_coupon.order_no` 唯一约束兜底；重复支付直接幂等返回；关单不恢复购买资格的产品取舍。
6. **测试、验证与精度复盘**：113 个测试覆盖分支、200 并发抢 100 库存、Day 1/2/3/4 验收 44/47/61/59 项的实际 DB/Redis/RabbitMQ 证据，以及 Day 5 压测与一致性 SQL 活动 1–65 全 OK；`DATETIME` 精度导致延迟消息早到被 ACK、Day 5 单活动行锁的真实复盘；能主动指出没有做真实故障注入、限流仅单用户维度、DLQ 不自动回滚等限制，而不是只堆“高并发”口号。
7. **稳定性与工程化（Day 4）**：固定窗口改为 Redis ZSET + Lua 滑动窗口，并解释为何用 Redis `TIME`、为何 fail-closed；用 `TraceIdFilter` 把响应/异常/日志串起来；用请求参数校验与细分异常统一错误边界；管理端编辑用显式字段白名单 SQL 避免整实体丢失更新；用统计一致性字段和只读 SQL 对账，而不是只相信页面数字。
8. **压测方法与优化证据（Day 5）**：用同机 JMeter + CSV 独立用户 + JTL 失败分类 + 资源监控 + 结算等待，区分 HTTP 连接拒绝、业务拒绝与真实成功；用 `performance_schema` 证明瓶颈是单活动优惠券行锁而不是连接池，再据此重排订单事务、把成功日志移出事务、给统计加只读 RR 快照；同时诚实说明吞吐受同机噪声影响、剩余 14/155 个入口拒绝和无持续压测。

## 12. 源码阅读路线（配合学习手册）

1. 启动与配置：`SeckillApplication` → `application.yml` → `RedisConfig`、`RabbitConfig`、`OrderProperties`。
2. Day 1：`AuthController/AuthService/JwtAuthInterceptor` → `ActivityController/ActivityService/AdminActivityService` → `Result`、`BizException`、`GlobalExceptionHandler`。
3. Day 2：`SeckillController` → `SeckillService` → `RedisLuaScripts` + `lua/seckill.lua`、`rate_limit.lua` → `OrderMessageProducer` → `OrderMessageConsumer` → `OrderCreationService` → `OrderQueryService`。
4. Day 3：`OrderController` → `OrderPaymentService` → `OrderCreationService`（事件发布）→ `OrderCloseAfterCommitListener` → `OrderCloseMessageProducer` → `OrderCloseMessageConsumer` → `OrderCloseService` → `lua/restore_stock.lua` → `OrderTimeoutFallbackTask` → `UserCouponController/UserCouponQueryService`。
5. Day 4：`TraceIdFilter` → `TraceContext` → `Result` → `GlobalExceptionHandler` → 各 Controller 的 `@Validated` 约束；`SeckillRateLimiter` → `RedisLuaScripts` → `lua/rate_limit.lua`；`AdminActivityController` → `AdminActivityService.updateActivity` → `ActivityMapper.updateEditableFields` / `SeckillCouponMapper.updateEditableFields` → `ActivityService.evictActivityCache`；`ActivityStatsService` 的一致性字段；`scripts/consistency-check.sql` 与 `day4-acceptance-test.py`。
6. Day 5：`OrderMessageConsumer` 成功分支 → `OrderCreationService.createOrder`（先插订单后库存 CAS、事件发布、成功日志外移）→ `ActivityStatsService.getStats`（只读 `REPEATABLE_READ` 事务）→ `application.yml` 中 Tomcat 线程/接入参数 → `scripts/day5-prepare-users.py`、`scripts/day5-run-load.py` → `jmeter/seckill.jmx` → [pressure-test-report.md](pressure-test-report.md)。
7. 数据与验收：`db/init.sql` → `mapper/*Mapper.java` → `scripts/day1-smoke-test.py`、`day2-acceptance-test.py`、`day3-acceptance-test.py`、`day4-acceptance-test.py`、`day5-prepare-users.py`、`day5-run-load.py` → `src/test/java`。
