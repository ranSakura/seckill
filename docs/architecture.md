# 架构与设计说明（Day 1–Day 2）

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

### 当前明确不在范围内

- 模拟支付、超时关单、库存回补、订单完整状态机（后续迭代）。
- 活动结束定时任务、死信自动重放、定时对账与自动修复（后续迭代）。
- 全局/活动级限流、IP 限流、风控与验证码。
- 微服务拆分、注册中心、网关、分库分表、持续压测和容量规划。

## 2. 架构总览

单体分层架构，一个 Spring Boot 进程同时提供认证、活动、抢购 API 与 RabbitMQ 消费者。秒杀请求只负责限流、校验、Redis 预扣与消息发送，订单落库在消费者侧异步完成。

```mermaid
flowchart LR
    Client[客户端 / Knife4j] -->|HTTP + JSON| MVC[Spring MVC]
    MVC --> JWT[JWT 登录拦截器]
    JWT --> ADM[ADMIN 角色拦截器]
    ADM --> C[Controller]
    C --> S[Service]
    S --> M[Mapper · MyBatis-Plus]
    M --> DB[(MySQL 8.0+)]
    S --> R[(Redis<br/>缓存 / 库存 / 幂等 / 限流)]
    S --> MQ[(RabbitMQ<br/>订单 exchange / queue / DLQ)]
    MQ --> CON[OrderMessageConsumer]
    CON --> OC[OrderCreationService]
    OC --> DB
    OC --> R
    S --> H[Actuator<br/>MySQL / Redis / RabbitMQ / Disk]
```

### 2.1 为什么仍是单体

- 当前业务域是认证、活动、秒杀和订单，仍在一个团队/一个仓库内开发；拆成多个服务会先引入服务发现、远程调用、分布式事务和联调成本，却没有相应的业务收益。
- 业务边界已经在代码层按 `controller / service / mapper` 与业务域划分。未来拆分时可沿“活动/秒杀/订单/支付”切分，把 Redis 库存和 RabbitMQ 作为跨服务协作点。
- 秒杀的高并发问题已经在单体内用 Redis + Lua、数据库 CAS 和消息队列处理；是否拆分取决于团队规模、部署与扩缩容需求，而不是为了显得“高级”而堆组件。
- 面试时能说清边界和演进触发条件，比一上来堆微组件更可信：**先把一致性与失败路径做对，再按需要拆分。**

### 2.2 分层与模块职责

| 包 | 职责 | 关键类 |
| --- | --- | --- |
| `controller` | 参数接收、调用服务、组装统一响应 | `AuthController`、`ActivityController`、`AdminActivityController`、`SeckillController`、`OrderController`、`AdminStatsController` |
| `service` | 业务规则、事务、缓存、Lua 调用、订单与统计 | `AuthService`、`ActivityService`、`AdminActivityService`、`SeckillService`、`SeckillRateLimiter`、`RedisLuaScripts`、`OrderNoGenerator`、`OrderCreationService`、`OrderQueryService`、`ActivityStatsService` |
| `mq` | RabbitMQ 拓扑、消息、生产者与消费者 | `RabbitConfig`、`OrderMessage`、`OrderMessageProducer`、`OrderMessageConsumer` |
| `mapper` | 数据库访问与 SQL | `UserMapper`、`ActivityMapper`、`SeckillCouponMapper`、`OrderMapper` |
| `entity` | 数据库实体 | `User`、`Activity`、`SeckillCoupon`、`Order` |
| `dto` / `vo` | 入参校验对象 / 出参对象 | `RegisterRequest`、`CreateActivityRequest`、`ActivityVO`、`OrderVO`、`SeckillResultVO`、`ActivityStatsVO` |
| `security` | JWT 生成解析、登录上下文、拦截器 | `JwtUtil`、`JwtAuthInterceptor`、`AdminRoleInterceptor`、`UserContext` |
| `common` | 统一响应、错误码、异常处理、状态枚举 | `Result`、`ErrorCode`、`BizException`、`GlobalExceptionHandler`、`ActivityStatus`、`OrderStatus` |
| `config` | Web、MyBatis-Plus、Jackson、OpenAPI、Redis/Lua、订单/限流配置、健康检查 | `WebMvcConfig`、`RedisConfig`、`OrderProperties`、`LimiterProperties`、`RedisPingHealthIndicator` |
| `util` | Redis Key 统一命名 | `RedisKeys` |

### 2.3 技术选型决策

| 决策 | 选择 | 原因 | 代价 / 后续 |
| --- | --- | --- | --- |
| 运行基线 | Java 17 + Spring Boot 3.2.5 | LTS、Jakarta 命名空间、Knife4j 4.5.0 与 springdoc 2.3.0 匹配 | 升级 Boot 需回归 Knife4j 版本 |
| ORM | MyBatis-Plus 3.5.5 | 简单 CRUD 省样板代码；发布 CAS、库存 CAS 用显式 SQL | 复杂查询需转 XML 或 Wrapper |
| 缓存与库存 | Spring Data Redis + StringRedisTemplate + Lua | Key 结构、TTL 可控；Lua 在 Redis 单线程内原子执行多步操作 | 需要自己管理 Key 命名和脚本版本 |
| 消息队列 | RabbitMQ（spring-boot-starter-amqp） | 业务语义明确，支持 publisher confirm/return、DLX/DLQ、手动 ACK，便于讲清可靠性 | 引入最终一致与重复消费问题，需要幂等和对账 |
| 密码哈希 | `spring-security-crypto` 的 BCrypt | 不引入 Security 过滤器链，鉴权逻辑由拦截器显式控制 | 后续接入 OAuth2/方法级安全需再评估 |
| JWT | jjwt 0.11.5，HS256 | 对称密钥简单，适合单体；显式校验 issuer、过期时间 | 无法主动吊销；多服务场景需非对称密钥 |
| 接口文档 | Knife4j 4.5.0 | 中文调试界面、注解完整 | 生产环境应关闭或加访问控制 |

## 3. 请求流程

### 3.1 注册、登录与鉴权

```mermaid
sequenceDiagram
    participant U as 客户端
    participant I as JwtAuthInterceptor
    participant A as AuthController
    participant S as AuthService
    participant D as MySQL
    U->>A: POST /api/v1/auth/register
    A->>S: register(RegisterRequest)
    S->>D: 查询用户名是否存在
    S->>S: BCrypt 编码密码
    S->>D: INSERT t_user（唯一索引兜底）
    S-->>A: UserVO（不含密码）
    U->>A: POST /api/v1/auth/login
    A->>S: login(username, password)
    S->>D: 按用户名查询
    S->>S: BCrypt matches + status 校验
    S-->>A: JWT + 用户信息
    U->>I: 携带 Bearer Token 访问受保护接口
    I->>I: 解析/校验签名、issuer、过期时间
    I->>I: UserContext.set(LoginUser)
    I-->>A: 放行（管理端再经 AdminRoleInterceptor）
```

要点：

- `RegisterRequest` 没有角色字段：请求体即使附加 `role=ADMIN` 也会被忽略，服务层固定写 `USER`。
- 用户名先查重，再由数据库唯一索引 `uk_user_username` 兜底并发注册；捕获 `DuplicateKeyException` 转换为 `4090`。
- 登录时用户名不存在与密码错误使用同一提示，避免账号枚举。
- Token 载荷包含 `sub`（用户 ID）、`username`、`role`、`iss`、`iat`、`exp`；`JwtUtil` 构造时校验密钥至少 32 字节，配置不合法会启动失败。
- `JwtAuthInterceptor` 注册在 `/api/v1/**`，显式排除注册、登录、活动列表/详情；`AdminRoleInterceptor` 只拦截 `/api/v1/admin/**`，且排在 JWT 拦截器之后。
- `UserContext` 用 `ThreadLocal` 保存当前用户，`preHandle` 先清空、`afterCompletion` 再清理，避免线程复用串号。抢购与订单接口只从 `UserContext` 取用户 ID，不信任请求体中的用户 ID。
- `/api/v1/auth/me` 不信任 Token 中的角色快照，会回查数据库并确认用户仍为启用状态。

### 3.2 活动详情：Cache Aside + 空值缓存

```mermaid
flowchart TD
    A[GET /activities/id] --> B{空值缓存存在?}
    B -- 是 --> N[返回 4040 活动不存在]
    B -- 否 --> C{详情缓存命中?}
    C -- 是 --> D[反序列化并读取 Redis 库存覆盖]
    C -- 否 --> E[查数据库活动 + 优惠券]
    E --> F{活动存在且非草稿?}
    F -- 否 --> G[写空值缓存 60s<br/>返回 4040]
    F -- 是 --> H[组装 ActivityVO]
    H --> I[写详情缓存<br/>10min + 0~120s 抖动]
    I --> J[读取 Redis 库存覆盖]
    D --> K[返回 ActivityVO]
    J --> K
```

设计要点与理由：

1. **Cache Aside**：读时先查缓存，未命中查库并回填；发布操作主动删除缓存。后续新增活动编辑接口也应按“先更新数据库，再删除缓存”处理。
2. **空值缓存防穿透**：不存在或草稿活动的查询回填 60 秒空值标记，避免同一非法 ID 反复打到数据库。发布时同时删除空值缓存，保证发布后不会继续返回 404。
3. **随机 TTL 防雪崩**：基础 10 分钟叠加 0–120 秒随机抖动，避免一批活动缓存同时过期。
4. **Redis 降级**：读缓存抛出运行时异常时，记录警告并回源数据库；写缓存失败不影响本次响应。`BizException` 不会被当成缓存故障吞掉。
5. **列表不缓存**：活动列表有分页参数且需要排序，缓存收益有限、失效复杂；当前数据量小，通过 `(status, start_time)` 索引查询即可。
6. **库存快照与实时值分离**：详情 JSON 中缓存数据库库存快照，但每次响应用 `seckill:stock:{id}` 的实时值覆盖 `availableStock`。秒杀 Lua 预扣只改 Redis 库存，详情页能自然看到实时变化。
7. **损坏缓存自愈**：反序列化失败时删除损坏 Key，按缓存未命中处理，避免脏 JSON 永久阻断请求。
8. **一致性边界**：缓存与数据库是最终一致。发布时删除缓存，若删除后到回填前有并发读，可能短暂回填旧数据；由于草稿本来不可见且发布后数据库已提交，当前写操作有限，风险可控，后续写接口需要更严谨的延迟双删/版本号策略。

### 3.3 管理端创建活动

```mermaid
sequenceDiagram
    participant A as AdminActivityController
    participant S as AdminActivityService
    participant D as MySQL
    A->>S: createActivity(request)
    S->>S: 校验时间顺序与结束时间
    S->>D: INSERT t_activity（status=0）
    S->>D: INSERT t_seckill_coupon
    Note over S,D: @Transactional：任一步失败整体回滚
    S-->>A: ActivityVO（availableStock=totalStock）
```

- 活动与优惠券为 1:1 关系，必须在同一事务中创建；活动表没有优惠券时公开详情会报错。
- 创建阶段不写 Redis，避免草稿提前占用缓存/库存 Key，也避免库存预热与后续修改配置产生同步问题。

### 3.4 发布活动：CAS + Redis 预热 + 补偿

```mermaid
sequenceDiagram
    participant A as Admin
    participant S as AdminActivityService
    participant D as MySQL
    participant R as Redis
    A->>S: POST /admin/activities/{id}/publish
    S->>D: 查询活动与优惠券，做状态/时间/库存校验
    S->>D: UPDATE status=1 WHERE id=? AND status=0
    alt CAS 更新 0 行
        S-->>A: 4090 状态已变更
    else CAS 成功（已提交）
        S->>R: DEL 详情缓存 + 空值缓存
        S->>R: DEL seckill:users:{id}
        S->>R: SET seckill:stock:{id} available_stock EX ttl
        alt Redis 任一步失败
            S->>D: UPDATE status=0 WHERE id=? AND status=1（补偿）
            S-->>A: 5000 库存预热失败
        else 预热成功
            S-->>A: 200 ActivityVO(status=1)
        end
    end
```

关键设计：

- **CAS 防重复发布**：`UPDATE ... WHERE status = 0` 依赖数据库行锁和条件更新，并发请求只有一个能成功；更新行数为 0 表示活动状态已被改变，返回 `4090`。
- **先提交数据库状态，再预热 Redis**：避免在数据库事务中持锁访问 Redis，也避免“Redis 已写但数据库回滚”造成幽灵库存。
- **补偿回滚状态**：Redis 预热失败时把状态从 1 改回 0；`WHERE status=1` 保证不会误伤其他并发操作的结果。
- **库存 TTL**：`max(活动结束时间 - 当前时间 + 1 天, 60 秒)`。活动结束后仍保留一段时间便于对账；至少 60 秒避免极短活动刚写入即过期。
- **发布时初始化已参与用户集合**：删除 `seckill:users:{id}`，防止同一活动 ID 复用（数据重置/测试）时携带历史用户记录。
- **Redis 不可用时的秒杀行为**：详情可以降级查库，但抢购预扣依赖 Redis 库存 Key；Key 不存在时 Lua 返回 3，接口返回 `5000`，不会降级成数据库直接抢购。

已知一致性缺口（必须如实理解）：

1. 数据库与 Redis 没有分布式事务，进程若在数据库提交后、Redis 写入完成前崩溃，会留下 `status=1` 但 `seckill:stock:{id}` 缺失的状态；需要在后续加入启动/定时对账，检查已发布活动是否存在库存 Key。
2. Redis 命令超时并不代表服务端未执行：可能出现客户端认为写入失败而补偿回滚数据库，Redis 实际已写入库存。重新发布时会覆盖 `seckill:stock:{id}`，但残留 Key 在草稿状态期间不会被业务读取。
3. 补偿本身可能失败（数据库不可用/行数不为 1），代码会记录 error 日志并提示人工检查，不做无限重试。
4. 当前方案适合低频管理端发布；更严格的可靠性需要本地消息表（Outbox）、可靠重试任务或对账补偿，不把未实现的东西包装成“已解决”。

### 3.5 抢购主链路：限流 → Lua 预扣 → 发送订单消息

```mermaid
sequenceDiagram
    participant C as 客户端
    participant S as SeckillService
    participant R as Redis
    participant P as OrderMessageProducer
    participant Q as RabbitMQ
    C->>S: POST /api/v1/seckill/{activityId}/orders
    S->>S: 校验 activityId、userId
    S->>R: rate_limit.lua（每用户每自然秒 5 次）
    alt 限流不通过
        S-->>C: 4290
    else 放行
        S->>S: 读取活动详情并校验状态/时间窗口
        S->>S: OrderNoGenerator 生成 orderNo
        S->>R: seckill.lua（库存 + 用户集合 + 订单映射）
        alt Lua 返回 0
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
        else 返回 1 / 2 / 3
            S-->>C: 6003 / 返回原订单号 / 5000 未预热
        end
    end
```

`seckill.lua` 的返回值与行为：

| 返回值 | 含义 | 接口行为 |
| --- | --- | --- |
| `0` | 预扣成功 | 写 queued 快照、发送消息、返回 `code=0` + `QUEUED` |
| `1` | `stock <= 0` | 返回 `6003` 优惠券已抢光 |
| `2` | 用户已在 `seckill:users:{activityId}` 中 | 读 `seckill:order:{activityId}:{userId}` 返回同一订单号，提示“您已抢购过该活动，请勿重复提交” |
| `3` | 库存 Key 不存在或值不是数字 | 返回 `5000` 活动库存未预热 |

细节与原因：

- **请求顺序**：活动 ID 合法性 → 登录用户 → 限流 → 活动详情/状态/时间窗口 → 生成订单号 → Lua 预扣 → queued 快照 → MQ 发送。限流在活动校验之前，保护 Redis 和后续链路。
- **为什么用 Lua**：检查库存、检查用户、扣库存、记录用户、写订单映射必须在同一个原子操作内完成；拆成多条 Redis 命令会留下“扣了库存但未记用户”等并发窗口。没有使用分布式锁，Lua 在 Redis 单线程模型中一次执行完所有命令。
- **Lua 返回 2 时优先于售罄**：已购用户即使库存已经为 0，重复请求也返回原订单号，避免重试被误报为售罄。
- **TTL 设计**：映射 TTL = `max(60, 距活动结束秒数 + 1 天)`；`users` Set 只在首次创建（TTL < 0）时设置同一 TTL，后续请求不续期，避免个别用户映射过期后资格集合仍长期存在。
- **queued 快照是查询辅助**：写 `seckill:queued:{orderNo}`（值 `userId`，TTL 24 小时）失败只记 warn，不阻断消息发送；它只影响订单落库前能否查询到 `QUEUED`，不是最终一致性依据。
- **消息发送失败补偿**：`OrderMessageProducer.send` 返回 false（异常、confirm 超时、消息被 return）时，服务调用 `rollback.lua` 归还 Redis 库存并删除 queued 快照，再返回 `5000`。补偿是 best-effort，只记日志，不覆盖主异常。
- **状态语义**：接口返回 `QUEUED` 表示 Redis 预扣成功且消息已发出（并收到发布确认），订单此时尚未落库。订单最终态由消费者与数据库决定，客户端应轮询查询。
- **固定窗口限流**：键 `seckill:limit:user:{userId}:{epochSecond}`，Lua `INCR` 后超过阈值即拒绝，首次自增设置约 2 秒 TTL。阈值默认 5 次/自然秒；Redis 异常时 `SeckillRateLimiter` 抛 `5000`，不降级放行。固定窗口在秒边界可能允许约 2 倍瞬时突发，且只按用户维度限流，不做全局/活动总量控制。

### 3.6 RabbitMQ 投递与消费

拓扑：

| 类型 | 名称 | 说明 |
| --- | --- | --- |
| Direct Exchange | `seckill.order.exchange` | 业务交换机 |
| Queue | `seckill.order.queue` | 订单队列，routing key `seckill.order.create` |
| Direct Exchange | `seckill.order.dlx.exchange` | 死信交换机 |
| Queue | `seckill.order.dlx.queue` | 死信队列，routing key `seckill.order.dead` |

生产者 `OrderMessageProducer`：

- 使用 Jackson JSON 消息转换器，消息体包含 `orderNo`、`userId`、`activityId`、`couponId`、`amount`、`createTime`。
- 发送时设置 `messageId=orderNo` 和 `CorrelationData(orderNo)`，使用 correlated publisher confirm + returns + mandatory。
- `send` 阻塞等待最多 `seckill.order.publish-timeout`（默认 5 秒）；只有 `ack=true` 且消息未被退回才返回 true。超时、异常、returned 统一返回 false。
- pending future 按 orderNo 隔离，避免并发请求的确认结果互相覆盖；finally 清理。

消费者 `OrderMessageConsumer`（`@RabbitListener(queues = "seckill.order.queue")`）：

- **手动 ACK**，prefetch=20，concurrency=4，max-concurrency=8，`default-requeue-rejected=false`。
- 先校验消息字段完整性；不合法直接 `basicNack(requeue=false)` 进入 DLQ。
- 调用 `OrderCreationService.createOrder`（`@Transactional(rollbackFor = Exception.class)`）：
  1. 按 orderNo 查询已有订单，存在则直接返回（幂等命中）。
  2. 执行数据库 CAS：`UPDATE t_seckill_coupon SET available_stock = available_stock - 1 WHERE id = #{couponId} AND activity_id = #{activityId} AND available_stock >= 1`；返回 0 抛 `BizException(STOCK_EMPTY)`。
  3. 插入 `t_order`：`status=0`、`expire_at=now+payTimeout(默认30m)`、金额为抢购价快照；驱动校验订单号与 `(user_id, activity_id)` 唯一键。任一步异常事务回滚。
- 成功：删除 queued 快照（失败仅 warn），ACK。
- `BizException`：执行 `rollback.lua`，最多重试 `consumer-max-attempts`（默认 3，退避 `200ms * 第几次`）：
  - 返回 0 或 1 都视为补偿完成（0 是幂等已处理/映射不匹配，1 是本次回滚成功），删除 queued 并 ACK；
  - 返回其他值或 Redis 异常进入重试；耗尽后 `basicNack(requeue=false)` 进 DLQ，不 ACK。
- `DuplicateKeyException`：查询 orderNo 对应订单已存在则视为并发幂等成功 ACK；查询失败或存在其他冲突则补偿或进 DLQ。
- 其他系统异常：本地重试，耗尽或等待被中断后进 DLQ。**不在此时自动回滚 Redis 预扣**：数据库事务结果不确定，贸然归还库存可能造成超卖；留给 DLQ 重放/人工核对。
- `basicAck/basicNack` 自身抛 IOException 会记录错误，消息可能被重投；消费幂等负责接住重投。

`rollback.lua` 的关键点：

- 先 `SET seckill:compensate:{orderNo} 1 NX EX 86400`；若标记已存在返回 0，保证同一订单最多补偿一次。
- 只有 `seckill:order:{activityId}:{userId}` 仍等于该 orderNo 才执行删除映射、从 users Set 移除用户、删除 queued、在库存 Key 仍存在时 `INCR` 库存；否则删除补偿标记并返回 0，避免误删后续订单的映射。
- 全部步骤原子执行，因此消息重投、发布失败回滚、消费者补偿并发时不会重复归还库存。

幂等层次：

| 层次 | 机制 | 边界 |
| --- | --- | --- |
| 入口快速幂等 | Redis `users` Set + 订单映射 | TTL 到活动结束+1天；集合 TTL 只在首次设置 |
| 消息层 | 消息体 `orderNo`、publisher confirm/return | 重复投递可发生，业务必须幂等 |
| 事务层 | `uk_order_no`、`uk_user_activity`、`@Transactional` | 最终兜底，冲突转入幂等/补偿分支 |
| 库存层 | DB `available_stock >= 1` CAS + CHECK | 不超卖的最后一道防线 |
| 补偿层 | `compensate` NX 标记 + 映射比对 | 24 小时窗口，覆盖消息重投 |

### 3.7 订单查询与对账统计

- **单条订单查询** `GET /api/v1/orders/{orderNo}`：先从数据库按 orderNo 查，存在且属于当前用户则返回完整 VO；存在但属于他人统一 `4040`；数据库不存在时再读 `seckill:queued:{orderNo}`，值等于当前 userId 才返回 `QUEUED` 快照，否则 `4040`。Redis 读取异常抛 `5000`。
  - DB 优先保证落库订单状态是权威；queued 清理失败或异步延迟不会影响已落库订单查询。
  - queued 仅是落库前查询辅助，TTL 24 小时；若消息长期未消费且快照过期，查询可能返回 4040。
- **我的订单** `GET /api/v1/users/me/orders`：只查 `t_order` 中当前用户已落库订单，按 `created_at desc, id desc` 分页，不包含 `QUEUED`；page>0、size 1–50。
- **统计** `GET /api/v1/admin/activities/{id}/stats`（ADMIN）：读取活动、优惠券、Redis 库存、SCARD users 与数据库各状态订单数。Redis 异常时仅记录 warning，`redisStock`/`redisUsers` 为 null（若库存已解析后 SCARD 失败，已解析的库存值可能保留）；数据库计数与 Redis 是多次独立读取，不是快照，用于对账/演示而非强一致依据。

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
        datetime expire_at
        datetime paid_at
        datetime closed_at
        datetime created_at
        datetime updated_at
    }
    t_user ||--o{ t_order : "下单"
    t_activity ||--o{ t_order : "归属"
    t_seckill_coupon ||--o{ t_order : "快照"
    t_activity ||--|| t_seckill_coupon : "逻辑 1:1"
```

说明：

- 表之间没有物理外键；关联关系由业务事务、唯一索引与代码查询保证，便于测试数据准备与后续拆分。
- `t_seckill_coupon` 的 `CHECK (total_stock >= 0 AND available_stock >= 0 AND available_stock <= total_stock)` 需要 MySQL 8.0.16+；这是库存非负的最后防线。
- `t_user.role` 为 `USER` / `ADMIN`；`status` 1 正常、0 禁用。
- `t_activity.status`：0 草稿、1 已发布、2 已结束。当前有 0→1 发布流转；抢购会按开始/结束时间与状态 1/2 校验，尚无定时任务把状态自动迁移到 2。
- `t_order.status`：0 待支付、1 已支付、2 已关闭。当前只写入 0；支付/关单接口在后续迭代实现。
- `t_order.order_no` 唯一；`(user_id, activity_id) UNIQUE` 是一人一活动的最终约束；`(status, expire_at)` 为后续超时关单预留，`(user_id, created_at)` 服务我的订单排序。
- `amount` 保存抢购价快照，而不是查询时重新读取当前价格。
- 管理员种子通过 `INSERT IGNORE` 写入，`db/init.sql` 可重复执行且不删除已有数据。Day 2 在已有库上通过 `CREATE TABLE IF NOT EXISTS` 增补 `t_order`。
- 时间字段为 `DATETIME`，JVM/Jackson/MySQL 时区统一为 `Asia/Shanghai`。

初始化方式与字段定义见 [db/init.sql](../db/init.sql)。

## 5. Redis Key 与 Lua 设计

所有 Key 由 `RedisKeys` 生成，脚本在 `src/main/resources/lua/`：

| Key 模板 | 结构 | TTL | 用途 |
| --- | --- | --- | --- |
| `seckill:activity:{activityId}` | String（ActivityVO JSON） | 10 分钟 + 0~120 秒抖动 | 活动详情缓存 |
| `seckill:null:activity:{activityId}` | String `"1"` | 60 秒 | 空值缓存，防穿透 |
| `seckill:stock:{activityId}` | String（整数） | 活动结束 + 1 天，最少 60 秒 | 实时库存；发布预热，预扣/回滚修改 |
| `seckill:users:{activityId}` | Set | 首次创建时设为库存剩余 TTL，不续期 | 已参与用户，一人一单的第一层 |
| `seckill:order:{activityId}:{userId}` | String（orderNo） | 与库存 Key 相同 | 用户资格/订单映射，重复请求返回同一订单号 |
| `seckill:queued:{orderNo}` | String（userId） | 24 小时 | 落库前订单查询快照 |
| `seckill:compensate:{orderNo}` | String `"1"` | 24 小时 | 回滚幂等标记 |
| `seckill:seq:order:{yyyyMMdd}` | String（整数） | 2 天 | 订单号日序列 |
| `seckill:limit:user:{userId}:{epochSecond}` | String（整数） | 约 2 秒 | 单用户自然秒固定窗口限流计数 |

- **命名空间**：统一 `seckill:` 前缀，按业务实体分二级前缀，便于 `SCAN` 排查。
- **不让业务直接拼 Key**：全部通过 `RedisKeys` 生成。
- **过期策略**：活动缓存、空值缓存、库存、映射和限流都有 TTL；queued 与补偿标记 24 小时覆盖异步处理/重投窗口。`users` Set 不续期，避免资格长期滞留。
- **Lua 原子性**：`seckill.lua`、`rollback.lua`、`rate_limit.lua` 都通过 `DefaultRedisScript` 执行，结果为 Long；模板 execute 返回 null 统一返回 -1 由调用方视为异常。
- **发布时清理**：删除详情缓存、空值缓存与 `seckill:users:{id}`，再写入 `seckill:stock:{id}`。
- **不依赖分布式锁**：库存/资格/映射用 Lua 原子完成，避免锁超时、锁续期和误删锁问题；数据库最终一致性靠唯一索引与 CAS。

## 6. 一致性与故障处理

| 场景 | 当前行为 | 说明 / 后续 |
| --- | --- | --- |
| 并发注册同名用户 | 先查重；数据库唯一索引兜底，捕获后返回 `4090` | 查重与插入之间仍有竞态，唯一索引是最终保证 |
| 并发发布同一活动 | CAS 条件更新只有一个成功，其余返回 `4090` | 失败方不执行 Redis 预热 |
| 发布预热失败 | 尝试把状态从 1 改回 0，返回 `5000` | 极端崩溃/补偿失败窗口存在，需对账；见 3.4 |
| 并发抢购同一活动（多人） | Lua 原子扣减 Redis 库存，超卖请求返回 `6003`；数据库 CAS 兜底 | 压测 200 用户抢 100 库存，成功 100、售罄 100 |
| 同一用户并发/重复抢购 | Lua 先判用户集合，返回已有 orderNo；DB `uk_user_activity` 最终兜底 | 重复请求不扣库存 |
| Redis 限流故障 | 抛 `5000`，fail-closed | 不降级为直接查库/放行，保护后端 |
| Redis 库存 Key 缺失/格式错 | Lua 返回 3，接口 `5000` | 详情可降级查库，但抢购必须依赖已预热的 Redis 库存 |
| Redis 预扣成功、MQ 发送失败 | 调用 `rollback.lua` 归还库存、删映射/用户/queued，返回 `5000` | 补偿失败只记 error；见下方已知缺口 |
| MQ 消费重复投递 | 先按 orderNo 查库，已存在直接 ACK；唯一键冲突再做幂等/补偿判断 | 需要消费者端幂等，不依赖 Broker 只投一次 |
| DB 库存 CAS 失败（`BizException`） | 消费者调用 `rollback.lua`，补偿成功 ACK；补偿失败重试，耗尽进 DLQ | 防止 Redis 与 DB 长期不一致 |
| 消费系统异常 | 本地重试（默认 3 次），耗尽 `basicNack(requeue=false)` 进 DLQ | **不自动回滚 Redis**，避免不确定事务状态导致超卖 |
| Redis 读故障（详情） | 回源数据库；库存读取异常时展示数据库快照 | 抢购与限流不沿用该降级，fail-closed |
| Redis 读故障（订单查询） | 返回 `5000` | queued 快照不可读时不猜测订单状态 |
| Redis 缓存 JSON 损坏 | 删除缓存并按未命中回源 | 自愈，不影响接口成功 |
| 请求体字段类型/日期格式错误 | `HttpMessageNotReadableException` → `4001` | 不向前端暴露 Jackson 细节 |
| 未知 ID 与草稿活动详情 | 统一 `4040`“活动不存在”，写空值缓存 | 避免暴露草稿存在性；发布时清理空值缓存 |
| 未捕获异常 | 全局处理返回 `5000`，服务端记录 error | 不把堆栈/SQL 返回客户端 |
| 过期或签名不合法 Token | 拦截器直接写统一 JSON，`4010` | HTTP 200 约定对拦截器同样生效 |

已知可靠性缺口（面试时应主动说明）：

1. **发送确认超时的不确定性**：Broker 实际已接收消息但客户端未收到 confirm 时，服务端会回滚 Redis 预扣并返回失败；该消息仍可能被消费并创建订单。数据库 CAS 与唯一索引能防止超卖/重复订单，但客户端看到的失败与最终订单状态可能不一致，Redis 与数据库库存也可能出现需要核对的偏差。后续应加入本地消息表/Outbox 与按 orderNo 的对账任务。
2. **系统异常进入 DLQ 时保留 Redis 预扣**：消费者无法判断数据库事务是否已提交，选择不回滚以避免超卖；代价是可能少卖/库存显示偏低，需要 DLQ 重放或人工核对。
3. **发布与预热的非原子窗口**（见 3.4）没有自动对账修复。
4. **没有支付/关单**：订单创建后库存不会因超时归还；`(status, expire_at)` 索引已为后续超时关单准备，但没有实现。
5. **限流边界**：固定窗口可能在秒边界产生约两倍瞬时突发；没有全局/活动级限流，Redis 故障会直接拒绝抢购。

## 7. 安全设计

- **密码**：BCrypt 哈希存储；注册、登录、当前用户响应均不包含密码字段；登录失败统一提示。
- **JWT**：HS256；密钥通过 `JWT_SECRET` 注入并强制 ≥ 32 字节；解析时校验签名、签发方和有效期。Token 过期与无效分别给出可读提示，但不暴露签名字节等信息。
- **授权**：管理端接口在 JWT 认证之后做 `ADMIN` 角色校验；角色来自 Token 声明，登录时写入数据库当前角色。抢购、订单详情、我的订单均从 `UserContext` 取当前用户，不接收客户端传入的用户 ID。
- **订单信息隔离**：单条订单查询对“不存在/属于他人”统一返回 `4040`，避免枚举他人订单号；我的订单只按当前用户过滤。
- **输入校验**：DTO 使用 Jakarta Validation；服务层补充跨字段规则（时间先后、结束时间晚于当前、库存 > 0 等）。Lua 的 userId、orderNo 均由服务端生成/从上下文取得。
- **消息安全**：JSON 转换器限制 trusted packages 为 `com.example.seckill`、`java.util`、`java.lang`；生产者设置 messageId，消费者校验字段完整性并把不合法消息送入 DLQ。消息来自内部 Broker，接口不直接接受调用方传入的 OrderMessage。
- **SQL 注入**：使用 MyBatis-Plus 参数绑定与 `#{}` 占位；发布和库存 CAS SQL 使用 `@Param` 绑定。
- **错误信息**：统一异常处理不返回 SQL、堆栈和内部异常文本。
- **当前不足**：无 Token 吊销/退出登录与刷新机制；未配置 CORS；Knife4j 与 Actuator 默认无认证；RabbitMQ 默认账号密码仅适合本地；没有 IP/全局限流与风控。生产部署需通过网关或配置关闭/保护文档、健康详情与管理台。

## 8. 可观测性

- Actuator 暴露 `health` 与 `info`；`show-details=always` 便于本地排查。健康检查包含 `db`、`redis`、`rabbit`、`diskSpace`、`ping`。
- 自定义 `RedisPingHealthIndicator` 替代 Boot 自动配置的 Redis 健康检查：
  - Bean 名与自动配置的 `redisHealthIndicator` 相同，Boot 在已有同名 Bean 时退让。
  - 只发送 `PING`，避免解析旧版 Redis（如 Windows 5.0.14.1）INFO 输出中带反斜杠路径时，因 Properties 转义规则抛 `Malformed \uxxxx encoding` 而误判 DOWN。
- RabbitMQ 管理台可用于观察 `seckill.order.queue`、`seckill.order.dlx.queue`、绑定、消费者数与消息速率。
- 关键业务日志：活动创建/发布、发布预热失败与补偿、限流与 Lua 返回、queued 快照写入失败、消息发送确认/退回/超时、回滚补偿结果、消费者重试/幂等命中/进入 DLQ、未处理异常。
- 当前默认 `com.example.seckill: debug`，会打印较多 SQL 日志；长期运行建议改为 `info`。尚未接入 Prometheus 指标与链路追踪。

## 9. 测试与验证

| 层级 | 工具 | 覆盖内容 |
| --- | --- | --- |
| 单元测试（17 个基础） | JUnit 5 + Mockito | JWT 生成/解析/过期/篡改/密钥长度；注册、登录、当前用户；Redis 健康检查 |
| 单元测试（37 个 Day 2） | JUnit 5 + Mockito | 秒杀服务各返回分支、限流器、订单号生成器、订单创建事务、订单查询、消息消费者、统计服务 |
| Day 1 冒烟 | `scripts/day1-smoke-test.py` | 真实 HTTP + Redis 检查：注册登录、权限、活动创建/发布、缓存与库存 Key、错误码 |
| Day 2 验收 | `scripts/day2-acceptance-test.py` | 健康检查、活动未开始/抢购/重复/查询/统计/限流、200 并发抢 100 库存、DB/Redis 一致性、RabbitMQ 拓扑与队列检查 |
| 手工/文档 | Knife4j、curl 示例、RabbitMQ 管理台 | 接口可调试性、队列与死信观察 |

当前实际验证结果（Docker Compose：MySQL 8.0.46、Redis 7.2-alpine、RabbitMQ 3.13-management-alpine）：

- `./mvnw test`：54 个测试全部通过。
- Day 1 冒烟：44/44 通过（回归）。
- Day 2 验收：47/47 通过。200 并发用户抢 100 库存，耗时约 0.52 秒；成功 100、售罄 100；订单数 100、唯一订单号 100、唯一用户 100；`available_stock=0`、Redis 库存 0、负库存 0；Day 2 功能活动 1 单与压测活动 100 单合计检查一致；RabbitMQ 业务队列与 DLQ 无堆积。
- 单元测试不依赖 Spring 上下文和外部中间件，便于快速回归；真实数据库/Redis/RabbitMQ 行为由验收脚本和手工检查验证。死信重试与补偿分支主要由单元测试覆盖，验收脚本检查正常路径、并发一致性与队列状态，**没有做真实 Broker 故障注入或长时间稳定性压测**。

## 10. 演进方向

1. **可靠性增强**：本地消息表/Outbox、事务消息或按 orderNo 的对账任务；DLQ 重放与告警；发送确认超时的定时核账。
2. **支付与关单**：模拟支付、订单状态机、TTL + DLX 延迟关单、超时库存回补与幂等处理；启用 6004 `ORDER_STATUS_INVALID`。
3. **活动结束与对账**：结束定时任务、Redis/数据库库存与订单核对、异常修复脚本。
4. **限流与安全**：全局/活动级 QPS、IP/用户维度组合限流，管理端认证加固，生产关闭或保护 Knife4j/Actuator。
5. **观测与压测**：Prometheus 指标、P95/P99、持续压测与瓶颈分析（连接池、Lua、日志、消费者并发）。
6. **交付**：部署文档、复盘、简历描述与面试追问演练。

## 11. 面试可讲的四个设计点

1. **Redis + Lua 预扣与三层库存防线**：把“查库存、查一人一单、扣减、记用户、写订单映射”合成一次原子操作，避免分布式锁与多命令竞态；数据库 CAS、CHECK 和唯一索引做最终兜底。能讲清每一层解决什么问题、为什么不是只有 Redis 或只有数据库。
2. **MQ 可靠性边界**：publisher confirm/return + 超时回滚、手动 ACK、业务失败补偿、系统异常重试进 DLQ、为什么有些情况不能自动回滚 Redis。重点不是“用了 RabbitMQ”，而是知道确认超时、重复投递、DB 事务不确定时分别怎么处理。
3. **幂等与一致性**：Redis 映射快速幂等、消费端 orderNo 查询、数据库唯一键、补偿 Lua 的 NX 标记；能说明 `QUEUED` 不代表订单已落库，以及客户端需要轮询结果。
4. **测试与验证意识**：54 个测试覆盖分支、200 并发抢 100 库存的真实验收与 DB/Redis/RabbitMQ 证据；能主动指出没有做真实故障注入、固定窗口边界突发和 DLQ 不自动回滚等限制，而不是只堆“高并发”口号。
