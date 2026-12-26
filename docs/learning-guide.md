# 学习手册：把 seckill 项目真正讲明白

> 这份文档写给项目作者本人，目标不是背术语，而是能够回答三个问题：**我做了什么、为什么这样做、每一步在代码里如何落地**。
> 建议配合 [README](../README.md)、[架构文档](architecture.md)、[接口文档](api.md)、[Day 3 验收报告](day3-report.md)、[Day 4 验收报告](day4-report.md)、[Day 5 压测报告](pressure-test-report.md) 和 [后端基础知识](backend-fundamentals.md) 一起阅读；面试表达稿见 [resume-project.md](resume-project.md)。
>
> 项目按 Day 1 → Day 2 → Day 3 → Day 4 → Day 5 构建：Day 1 是登录与活动基础，Day 2 是秒杀主链路，Day 3 是支付、超时关单、补偿与死信处理，Day 4 是滑动窗口限流、缓存失效、统一异常与 traceId、统计一致性核对，Day 5 是 JMeter 压测、瓶颈分析、订单事务与统计快照优化、Tomcat 接入参数调整。下面的“为什么”比“用了什么框架”更重要。

## 1. 先用一张图建立整体印象

```text
浏览器 / 脚本
   │
   ├── 读活动 ──→ Redis 缓存 ──未命中──→ MySQL
   │
   ├── 抢购 ────→ Redis + Lua 原子预扣（库存、资格、订单号映射）
   │                    │
   │                    ├── 预扣成功 → RabbitMQ 下单消息 → 消费者 → MySQL 事务（插订单 + 库存 CAS 扣减）
   │                    │                                      │
   │                    │                                      └── 事务提交后发延迟消息
   │                    │                                                   │
   │                    │                                  TTL 到期 → DLX → 关单队列
   │                    │                                                   │
   │                    │                                             关单消费者 → CAS 关单 → DB 回补 → 提交后 Redis 回补
   │                    │
   │                    └── 失败/业务失败 → rollback.lua 补偿预扣（幂等）
   │
   ├── 查询订单 ─→ 已落库：MySQL；排队中：Redis 排队快照
   │
   ├── 支付 ────→ 行锁 + 状态 CAS + 发券（同一事务）
   │
   └── 兜底任务 ─→ 每 15 秒扫描过期未支付订单 → 走同一套关单逻辑
```

Day 4 的 `TraceIdFilter` 包在整条链路最外层：请求进入时生成或透传 traceId，写入 MDC 与响应头；响应体 `Result` 和日志共享同一个值，便于把一次请求的多个步骤串起来。

### 1.1 三个存储，各管一件事

| 存储 | 主要职责 | 不要把它当成什么 |
| --- | --- | --- |
| Redis | 高并发入口的快速预扣、活动缓存、排队快照、幂等辅助、限流 | 不是最终账本；Redis 里的库存只是“预扣视图” |
| MySQL | 订单、库存、优惠券的最终事实；唯一索引与事务保证不变量 | 不在秒杀入口承担高并发扣减 |
| RabbitMQ | 把“抢到预扣资格”与“落数据库”解耦；承担异步重试和死信隔离 | 不是“绝对只消费一次”的保证，业务仍然要幂等 |

因此，一份正确性的答案通常不是“Redis 扣库存不会超卖”，而是：

> Redis 负责挡住绝大多数无效请求并保证预扣原子性；MySQL 用库存 CAS、唯一索引和事务做最终一致性兜底；MQ 把异步失败显式化；补偿脚本和兜底扫描负责最终收口。

### 1.2 三个贯穿全程的问题

读任何一段代码时都问这三个问题：

1. **谁触发？** HTTP 请求、MQ 消费者、事务提交后事件，还是定时任务？
2. **改了哪些状态？** Redis 的哪个 key、MySQL 的哪张表、有没有发消息？
3. **失败了怎么办？** 返回错误、回滚、重试、进 DLQ，还是交给兜底任务？

这三问适用于后面所有模块，也是面试时把细节串成故事的方法。

## 2. 项目结构与数据模型

### 2.1 代码目录怎么找

所有业务代码在 `src/main/java/com/example/seckill/` 下：

| 包 | 职责 |
| --- | --- |
| `common` | 统一返回 `Result`、错误码 `ErrorCode`、业务异常、状态枚举 |
| `config` | Spring 配置、Rabbit 拓扑、Redis/Jackson/MyBatis 配置、参数属性 |
| `security` | JWT 工具、登录用户上下文、鉴权拦截器、管理员拦截器 |
| `controller` | 认证、活动、秒杀、订单、优惠券、运营统计接口 |
| `service` | 认证、活动读写与缓存、秒杀编排、订单创建/查询/支付/关单、优惠券查询、统计 |
| `mapper` | MyBatis-Plus Mapper；关键 CAS/扫描 SQL 用注解写在 Mapper 方法上 |
| `mq` | Rabbit 拓扑、消息体、生产者、消费者、事务提交后监听器 |
| `task` | 超时关单兜底扫描任务 |
| `entity` / `dto` / `vo` | 数据库实体、请求体、返回体 |
| `util` | Redis key 生成规则 |

其他关键位置：

- `db/init.sql`：建表、索引、初始管理员，以及 Day 3 的兼容性 `ALTER TABLE`。
- `src/main/resources/lua/`：`seckill.lua`、`rollback.lua`、`rate_limit.lua`、`restore_stock.lua`。
- `src/test/java/`：113 个 JUnit 5 测试。
- `scripts/`：`day1-smoke-test.py`、`day2-acceptance-test.py`、`day3-acceptance-test.py`、`day4-acceptance-test.py`、`day5-prepare-users.py`、`day5-run-load.py`、`consistency-check.sql`。
- `jmeter/`：`seckill.jmx` 压测计划（`jmeter/users.csv` 含 token，不提交）。

### 2.2 五张表各自在约束什么

```mermaid
erDiagram
    T_USER ||--o{ T_ORDER : places
    T_ACTIVITY ||--|| T_SECKILL_COUPON : owns
    T_SECKILL_COUPON ||--o{ T_ORDER : referenced_by
    T_ORDER ||--o| T_USER_COUPON : grants

    T_USER {
        bigint id PK
        varchar username UK
        varchar password
        varchar role
    }
    T_ACTIVITY {
        bigint id PK
        bigint coupon_id
        tinyint status
        datetime start_time
        datetime end_time
    }
    T_SECKILL_COUPON {
        bigint id PK
        bigint activity_id UK
        int total_stock
        int available_stock
        decimal face_value
    }
    T_ORDER {
        bigint id PK
        varchar order_no UK
        bigint user_id
        bigint activity_id
        bigint coupon_id
        decimal amount
        tinyint status
        datetime6 expire_at
    }
    T_USER_COUPON {
        bigint id PK
        varchar order_no UK
        bigint user_id
        bigint coupon_id
        decimal face_value
        tinyint status
        datetime received_at
    }
```

几个设计要点：

1. **`t_order` 有两个唯一索引**：`order_no` 唯一；`(user_id, activity_id)` 唯一。即使 Redis 资格键丢失、消息重复或生产者超时后用户重试，数据库也能保证同一用户在同一活动最多一笔订单。
2. **`t_user_coupon.order_no` 唯一**：支付成功必然发一张券；重复支付即使绕过 Java 层检查，数据库也不允许第二张券。
3. **库存约束**：`t_seckill_coupon` 有 `available_stock >= 0` 和 `available_stock <= total_stock` 的检查，Mapper 层的扣减/回补都带条件；
   - 扣减：`available_stock >= 1` 才更新；
   - 回补：`available_stock < total_stock` 才更新。
4. **`t_order(status, expire_at)` 索引**：服务 Day 3 的兜底扫描（待支付且已过期）。
5. **时间列用 `DATETIME(6)`**：这是 Day 3 踩坑后的修复，原因见第 5.5 节。

### 2.3 三个“库存”和“资格”到底在哪

- **MySQL 库存**：`t_seckill_coupon.available_stock`，是最终事实。
- **Redis 库存**：`seckill:stock:{activityId}`，是入口预扣余额；活动发布预热时写入，TTL = 距离活动结束 + 1 天，最少 60 秒。
- **MQ 中的在途请求**：已经预扣 Redis、但尚未落库的订单。它解释了为什么“Redis 库存 + 数据库待支付订单数”在某一瞬间看起来对不上。

**资格**（用户是否还能抢）由两层保证：

- Redis `seckill:users:{activityId}` 集合；
- MySQL `(user_id, activity_id)` 唯一索引。

**一人一单的资格在“关单”时不恢复**：订单关闭只恢复库存，不把用户从资格集合移除，也不删除用户 → 订单号映射。用户再次请求同一个活动会拿到原订单号，而不是重新下一单。这是有意设计的产品规则，也是面试时常被追问的点。

## 3. Day 1：认证、活动与缓存（基础设施）

### 3.1 做了什么

- 统一返回体 `Result<T>`：HTTP 状态统一为 200，靠业务 `code` 区分结果；参数错误、未登录、无权限、冲突、系统错误都有固定错误码（完整表见 `ErrorCode` 和接口文档）。
- 注册/登录：BCrypt 存密码；JWT HS256 携带 `userId`、`username`、`role`；登录拦截器把用户放入 `UserContext`；管理端路径有单独的管理员拦截器。
- 活动管理：草稿 → 发布；活动列表/详情；发布时把库存预热到 Redis，并清理活动缓存和资格 key。
- 缓存：手工 Cache-Aside，读活动先查 `seckill:activity:{id}`，未命中查 MySQL 并回填；不存在的活动也有短空值缓存，防止穿透。
- 数据库初始管理员：`admin / Admin@123456`（仅演示用途）。

### 3.2 发布时为什么这样排顺序

发布逻辑的要点是**先完成数据库状态变更，再提交缓存/预热副作用；失败时补偿**：

1. 事务中把活动状态从草稿改为已发布（CAS）。
2. 删除活动缓存和空值缓存。
3. 删除资格 key（防止上一次测试/回滚残留）。
4. 写入 Redis 库存，设置 TTL。

如果步骤 2–4 失败，代码会把活动状态改回草稿并抛出系统错误。这样不会出现“数据库里已发布，但 Redis 没有库存，用户一抢就报未预热”的可见不一致。更强的做法（后续可扩展）是本地消息表/Outbox，把“状态发布”和“预热”放进可靠事件流程。

### 3.3 为什么用 `UserContext` 和拦截器

控制器不直接从请求头解析 token；鉴权在 Web 层统一完成后，Service 只接收 `userId`。这样：

- 业务层不依赖 HTTP 细节；
- 权限判断集中；
- 用户身份不会在业务代码中被随意伪造。

Day 1 的价值不是功能多，而是为后面设定了清晰的边界：**统一错误协议、统一的身份来源、干净的数据库与缓存访问入口**。

## 4. Day 2：秒杀主链路

### 4.1 完整时序

```mermaid
sequenceDiagram
    participant U as 用户
    participant C as SeckillController
    participant S as SeckillService
    participant R as Redis+Lua
    participant P as OrderMessageProducer
    participant M as RabbitMQ
    participant K as OrderMessageConsumer
    participant D as MySQL

    U->>C: POST /api/v1/seckill/{activityId}/orders
    C->>S: seckill(activityId, userId)
    S->>R: 限流 Lua（用户每秒 5 次）
    S->>S: 活动状态/时间校验
    S->>S: 生成 orderNo
    S->>R: seckill.lua（库存、资格、订单映射）
    R-->>S: 0 成功 / 1 售罄 / 2 重复 / 3 未预热
    S->>P: 发送 OrderMessage 并等待 confirm
    P->>M: convertAndSend（带 messageId=orderNo）
    P-->>S: ack && 未 return → 成功
    S-->>U: 200 + {orderNo, status:"QUEUED"}
    M->>K: 投递下单消息
    K->>D: 事务：再次扣库存（CAS）+ 插入订单
    D-->>K: 成功
    K-->>M: 手动 ACK；删除排队快照
```

注意：接口返回 `QUEUED` **不代表订单已经写入 MySQL**，只代表 Redis 预扣成功、消息已交给 MQ（并且生产者收到了确认）。页面要轮询订单查询接口，直到状态变成 `PENDING` 等落库状态。

### 4.2 `seckill.lua` 逐行理解

脚本接收：

- `KEYS[1]` = 库存 key
- `KEYS[2]` = 用户集合 key
- `KEYS[3]` = `用户 → 订单号` 映射 key
- `ARGV[1]` = userId
- `ARGV[2]` = orderNo
- `ARGV[3]` = 资格/映射 TTL（秒）

逻辑顺序可以抽象为：

```lua
-- 1. 库存 key 是否存在；不存在时还要先判断用户是否已经抢到过
if redis.call('EXISTS', stockKey) == 0 then
    if redis.call('SISMEMBER', usersKey, userId) == 1 then return 2 end
    return 3
end

-- 2. 校验库存能否解析
local stock = tonumber(redis.call('GET', stockKey))
if stock == nil then return 3 end

-- 3. 先查重复，再查库存
if redis.call('SISMEMBER', usersKey, userId) == 1 then return 2 end
if stock <= 0 then return 1 end

-- 4. 原子扣减并记录资格、订单映射
redis.call('DECR', stockKey)
redis.call('SADD', usersKey, userId)
if redis.call('TTL', usersKey) < 0 then
    redis.call('EXPIRE', usersKey, ttl)
end
redis.call('SET', orderKey, orderNo, 'EX', ttl)
return 0
```

几个容易被忽略的细节：

- **为什么先查重复再查库存？** 用户已经抢到过时，即使库存为 0，我们也希望返回“已抢到”的同一个订单号，而不是“已售罄”。脚本顺序体现了业务优先级。反过来，如果库存 key 根本不存在（活动未预热/未发布），会优先返回 3；只有能确认用户资格时才返回 2。
- **为什么需要 Lua？** “读库存 → 判重 → 扣减 → 写资格 → 写映射”如果是多条单独 Redis 命令，在并发下会交错。Lua 在 Redis 单线程内一次性执行，整段逻辑要么全部生效，要么完全没发生。
- **为什么要有订单号映射？** 重复点击或网络重试时，同一个用户会得到同一个订单号，避免产生多个业务订单；它也解决了“客户端超时后不知道订单是否成功”的问题。
- **`users` 的 TTL 只在第一次创建时设置**：之后不刷新。这样资格不会因为不断有人访问而无限延长。映射 key 的 TTL 和它一致（活动结束 + 1 天，至少 60 秒），保证资格和映射的工作时间窗一致。
- **为什么不在 Lua 里做限流？** 限流是独立脚本，先于业务执行；限流失败不应该改变库存。这样限流策略可以独立调整，也不用把业务脚本变得更复杂。

### 4.3 限流：Day 2 的固定窗口（Day 4 已升级）

Day 2 的初版用 `INCR` 按“用户 + 当前 Unix 秒”计数，每秒窗口、默认 5 次，Redis 异常时 fail-closed。它很直观，但有**固定窗口**问题：窗口边界（例如 0.9 秒和 1.1 秒）可能各放行 5 个请求，瞬时突发约两倍。Day 2 的验收也只断言“并发请求中至少出现一次 4290”，没有精确验证阈值。

Day 4 已把 `rate_limit.lua` 升级为 **ZSET 滑动窗口**：使用 Redis 服务端 `TIME` 的毫秒时间，先清理窗口外成员，再按 `ZCARD` 判断，并在同一个 Lua 脚本内原子写入当前请求。当前实现、key 结构和 10 并发精确放行 5 个的验收结果见第 6.1 节；这里保留固定窗口的演进背景，提醒自己为什么不能停在“计数器 + EXPIRE”。

### 4.4 订单号生成

`OrderNoGenerator` 使用 Redis 按天自增序列：格式是 `S + yyyyMMddHHmmss + 8 位序号`。每天第一次使用时设置两天过期的序列 key（`seckill:seq:order:{yyyyMMdd}`）。

为什么不用数据库自增或 UUID？订单号要在“预扣成功、订单尚未落库”时就返回给前端，所以必须在 Redis 阶段就产生；同时要求人能看出大致时间、全局唯一、长度可控。

### 4.5 生产者与消费者：confirm 到底解决什么问题

**生产者**：

- 发送消息时带上 `messageId = orderNo` 和 `CorrelationData`；
- 等待 `publishTimeout`（默认 5 秒）；
- 只有 broker ACK 且消息没有被 return（无法路由）时，才认为发送成功；
- 失败时抛错，触发 `SeckillService` 的补偿逻辑。

**需要诚实看的边界**：生产者等待 confirm 超时，并不等于 broker 一定没收到消息。可能 broker 已接受但确认慢了。此时应用会走补偿并返回失败，而消息之后仍可能被消费。数据库的库存 CAS 和唯一索引仍能防止超卖/重复订单，但 Redis 预扣与 MySQL 事实会短暂偏离，后续需要通过幂等补偿/对账处理。这是当前项目已知的可靠性边界，不要在面试中说成“绝不丢消息、绝不重复”。

**消费者（下单消息）**的关键分支：

| 情况 | 行为 |
| --- | --- |
| 成功插入订单 | 删除排队快照，手动 ACK |
| 订单号已存在 | 幂等处理，ACK |
| 业务失败（如 DB 库存不足） | 补偿 Redis 预扣后 ACK；补偿失败则进入 DLQ |
| 唯一键冲突（同用户另一个订单号） | 查询已有订单，做一致性判断后补偿并 ACK，或进 DLQ |
| 系统异常 | 本地按次数和退避重试，耗尽后 NACK 到 DLQ |
| 字段非法 | 直接 NACK 到 DLQ |

“本地重试”不等于无限重试。重试次数和退避时间由 `seckill.order.consumer-max-attempts`（默认 3）与 `consumer-retry-backoff`（默认 200ms，线性递增）控制。ACK 在数据库事务提交后发生；如果消费者在提交后、ACK 前崩溃，消息会重新投递，因此消费者必须以订单号幂等。

**为什么系统异常耗尽后不立即补偿 Redis？** 因为数据库事务可能已经提交但消费者还没确认，或者失败发生在不确定的时刻。此时贸然归还 Redis 库存，可能与其他订单叠加造成超卖；保留预扣、转入 DLQ、由人核对是更保守的策略。这在文档和面试里应当主动说明。

### 4.6 订单查询与排队快照

- 查询订单时，先查 MySQL。已落库的订单直接返回，并校验归属（不是本人则 4040，避免泄露订单存在性）。
- 查不到时再读 `seckill:queued:{orderNo}`。它只保存 userId 和短暂 TTL（24 小时），用于让刚抢到、尚未落库的用户看到 `QUEUED`；归属校验同样生效。
- 订单落库成功或补偿完成后，消费者尽力删除该快照。快照删除失败不影响主流程。
- “我的订单”分页只查询已落库订单，因此不会展示排队中的记录；排队状态通过单条查询获得。

### 4.7 为什么不用 Redisson 分布式锁扣库存

“查库存加锁 → 更新库存”的分布式锁方案会把并发串行化，且锁本身可能带来性能、超时、续期问题，还要在数据库事务中处理锁释放顺序。库存预扣本质是一个**单点原子判定与递减**，Redis Lua 已经能原子完成；数据库层再用带条件的 UPDATE 和约束兜底，没必要在热点路径再加一层锁。分布式锁更适合锁的范围很大、内部包含多步 IO 的场景。

### 4.8 验证结果（Day 2）

- 单元测试：Day 2 阶段 54 个；截至 Day 5 全量 113 个。
- 验收：200 个用户并发抢 100 库存，最终成功 100、售罄 100；MySQL 订单 100 条、100 个不同用户，无负库存；Redis 与 DB 库存一致；Rabbit 死信队列无积压。
- Day 2 验收脚本：47/47 通过。Day 5 最终回归时在清理 Day 3 故意注入的 DLQ 消息后复跑通过；脚本对订单队列和死信队列的“为空”检查是测试约定，若先跑过 Day 3，需要先清空 `seckill.order.dlx.queue`，或先跑 Day 2。

## 5. Day 3：支付、超时关单、补偿与死信

### 5.1 延迟关单：TTL + DLX，而不是每条消息单独设 TTL

Day 3 的拓扑：

```text
订单事务提交
   └─ OrderCreatedEvent
        └─ AFTER_COMMIT 监听器 → 发送到 delay exchange
                                   │
                          seckill.order.delay.queue
                          （队列级 x-message-ttl = 30000ms，无消费者）
                                   │ TTL 到期成为死信
                                   ▼
                          seckill.order.close.exchange
                                   │
                          seckill.order.close.queue（消费者）
                                   │
                              关单成功或失败 NACK
                                   ▼
                          seckill.order.dlx.exchange → seckill.order.dlx.queue
```

为什么用队列级 TTL + DLX：

- 不需要安装 RabbitMQ 延迟插件；
- 同一队列的订单支付时限相同，天然适合队列级 TTL；
- 延迟期间消息不占用消费者；
- DLX 把“到期”变成一次普通投递，消费者逻辑和兜底扫描可以复用同一个 Service。

代价是：TTL 是队列声明参数，修改 `pay-timeout` 后旧队列参数不兼容，必须删除 `seckill.order.delay.queue` 再重启。默认改为 30 秒只为了本地演示和验收；生产上应按真实业务设置（例如 15 分钟或 30 分钟），并明确“队列 TTL 是固定值”。

**为什么必须在事务提交后发送？** 如果订单事务还没提交就发消息，消费者可能先于提交去查订单/改订单，产生乱序；`@TransactionalEventListener(phase = AFTER_COMMIT)` 保证只有订单真正落库后才发延迟消息。发送失败时，兜底扫描保证过期订单仍能关闭。

**兜底任务**：`OrderTimeoutFallbackTask` 每 15 秒扫描一次，条件是 `status = 0 AND expire_at <= now - 5 秒`，每批最多 100 条；它直接调用 `OrderCloseService`，不经过 MQ。它覆盖两种风险：延迟消息发送失败、延迟消息提前到达后被消费者忽略。

### 5.2 关单为什么要 CAS，为什么 Redis 回补在提交后

关单的核心是：

```sql
UPDATE t_order
SET status = 2, closed_at = #{now}
WHERE order_no = #{orderNo}
  AND status = 0
  AND expire_at <= #{now}
```

只有真正命中这一行，才做后续的库存回补。这样重复关单、关单消费者与支付并发、兜底扫描与消费者并发，都不会重复回补。

数据库事务中的步骤：

1. 执行 CAS 关单；0 行表示无需处理（可能已支付、已关闭或还没过期）。
2. 回补 `t_seckill_coupon.available_stock`，条件要求 `available_stock < total_stock`；如果更新 0 行，说明数据异常/重复，抛异常回滚整个事务。
3. 事务提交成功后，再通过 `TransactionSynchronization.afterCommit` 调用 `restore_stock.lua` 回补 Redis。

为什么 Redis 回补必须放在提交后？如果先改 Redis 再提交数据库，数据库回滚时 Redis 已经恢复库存，会出现“库存变多”的假象；反过来，提交后 Redis 失败最多导致 Redis 库存偏低，后续可以重试和对账，不会超卖（因为 MySQL 才是事实）。Redis 回补失败会重试并记录 ERROR，但不会把已提交的关单回滚；这是已知的 best-effort 边界。

**不恢复资格**：关单时不执行 `SREM`，也不删除 `user → orderNo` 映射。库存回来了，但该用户不能再次抢购同一活动。

**幂等标记**：`rollback.lua` 与 `restore_stock.lua` 共用 `seckill:compensate:{orderNo}`（`SET NX EX 86400`）。同一订单无论经历“消费业务失败补偿”还是“关单库存回补”，最多归还一次库存。这个标记的 TTL 是 24 小时，极端情况下超过 TTL 的重复补偿存在理论上窗口，文档中未宣称永久幂等；数据库库存上限约束仍是最后防线。

### 5.3 关单消息消费者

`OrderCloseMessageConsumer` 和下单消费者共享同一套可靠性约定：

- 手动 ACK；`orderNo` 缺失的消息直接 NACK 到 DLQ；
- 调用 `OrderCloseService.closeOrder(orderNo, now)`；
- 关单成功或无需关单（已关/已付/未到期）→ ACK；
- 系统异常 → 本地重试（默认 3 次，线性退避）；耗尽后 NACK 到 DLQ；
- 业务无需补偿，因为关单的 Redis 回补已在 Service 里处理。

**重要边界**：如果延迟消息在 `expire_at` 之前到达，`closeOrder` 会返回“无需处理”，消费者会 ACK 这条消息；之后由兜底扫描补关。这个设计换取了消费者逻辑简单，但牺牲了“消息早到”时的实时性。Day 3 的精度缺陷正是暴露了这个窗口（见 5.5 节）。

### 5.4 支付与发券

`POST /api/v1/orders/{orderNo}/pay` 的流程：

1. 参数和归属校验；用 `SELECT ... FOR UPDATE` 锁定该订单行。
2. 若已是 `PAID`：直接返回成功（`alreadyPaid=true`），**不再发券**，实现重复支付幂等。
3. 若订单不是 `PENDING`（例如 `CLOSED`），或 `expire_at <= now`：返回业务码 6004（订单已关闭或已过期，无法支付）。
4. 使用 `payIfPending` 做状态 CAS（`status=0 AND expire_at>now`）；更新失败返回 6004。
5. 读取优惠券模板，取面值快照；
6. 向 `t_user_coupon` 插入一张用户券（`order_no` 唯一、状态未使用），与订单状态更新在同一事务中；
7. 返回更新后的订单 VO。

为什么加行锁：支付和关单可能同时发生。`SELECT FOR UPDATE` 和关单的 CAS 更新会按 InnoDB 行锁顺序串行化，同一订单只会出现一种终态。关单服务本身没有显式 `SELECT FOR UPDATE`，但它依赖带 `status=0` 条件的 CAS；支付路径的锁保证读到稳定状态并让发券与支付同事务。

**为什么重复支付不重复发券？** 三重保证：

- 订单状态先判 `PAID` 直接返回；
- 同一事务里状态 CAS 只允许一次成功；
- `t_user_coupon.order_no` 唯一索引作为数据库最终防线。

**超时后禁止支付**由状态检查和 `expire_at > now` 条件共同保证。若订单被第三方关单后用户才支付，会得到 6004。

### 5.5 一次真实缺陷复盘：为什么延迟关单实际等了 12 秒

这是项目里非常有价值的“真实性证据”。

**现象**：Day 3 第一次验收时，61 项中有一项失败：

```text
[FAIL] 延迟队列在到期后 5 秒内触发关单 失败：实际延迟 12.0s
```

**根因链**：

1. `t_order.expire_at` 原来是 `DATETIME`（秒精度）。Java 计算出的 `expireAt` 带毫秒/微秒，写入 MySQL 时被四舍五入到秒，数据库里的截止时间最多比预期晚 0.5 秒。
2. RabbitMQ 延迟队列 TTL 从消息发送时开始计时（30 秒）。消息被关单消费者消费时，实际时间可能仍早于 MySQL 里四舍五入后的 `expire_at`。
3. 关单 CAS 条件要求 `expire_at <= now`，此时更新 0 行；Service 将这种情况视为“无需关闭”，返回 `null`。
4. 消费者把“无需关闭”当作正常完成并 ACK，消息不会再次投递。
5. 订单只能等到兜底扫描：`expire_at + 5 秒宽限`，再等下一个 15 秒扫描周期，于是观察到约 12 秒延迟。

**修复**：将三个时间列改为 `DATETIME(6)`，并在 `db/init.sql` 中增加幂等的 `ALTER TABLE` 兼容旧库。重新初始化、重启应用后，验收 61/61 通过，实测关单延迟回到 `0.0s`。

**经验**：

- 数据库列精度、Java 时间和消息计时之间的边界，会以“时序问题”的形式暴露；
- “没有可处理的数据”不等于“无需任何后续动作”，关单消费者遇到未到期的消息时 ACK 是一种取舍，实时性由兜底任务兜底；
- 端到端验收要测量真实延迟，不能只断言最终状态；
- 这次修复没有改动任何 Java 业务逻辑，说明问题可能出在数据契约/存储精度上。

### 5.6 状态机与库存恒等式

订单状态：

```text
PENDING(0, 待支付) --支付成功--> PAID(1, 已支付)
PENDING(0, 待支付) --超时/关单--> CLOSED(2, 已关闭)
```

支付和关单竞争时，终态只能有一个。

在“消息均已处理完毕、没有死信、没有 Redis 回补失败、Redis 与数据库同步”的前提下：

```text
DB available_stock + (PENDING 订单数 + PAID 订单数) = total_stock
Redis stock = DB available_stock
PAID 订单数 = 已发用户券数（每单一张）
```

注意几个前提条件，否则扫描/验收瞬间会看到不一致：

- 存在预扣成功但还没落库的在途订单时，Redis 库存会暂时低于 DB 可用库存；
- 存在 DLQ 或补偿失败时，Redis 与 DB 的库存可能暂时偏离；
- 并发支付和关单期间，读到的统计快照不是事务一致的。

## 6. Day 4：稳定性与工程化

Day 4 的重点不是再加一个业务接口，而是让系统从“能跑”变成**可限流、可追踪、可核对、可解释**：

- 把固定窗口限流换成真正的滑动窗口限流；
- 给活动编辑补上“更新后删缓存”，并修掉一次全字段更新覆盖库存的真实并发缺陷；
- 用 `traceId` 串起请求日志与响应体，统一参数校验和异常出口；
- 让管理端统计明确指出“DB 库存恒等式”和“Redis/DB 库存是否一致”；
- 把 Day 1–Day 3 的边界、竞态和过期场景再验证一遍，并补齐工程化细节。

### 6.1 滑动窗口限流

Day 2 的限流 key 是“用户 + 当前 Unix 秒”，窗口在整秒边界重置，所以 0.9 秒和 1.1 秒的请求可能分别放行 5 个，瞬时突发约两倍。这种固定窗口实现很短，但不符合“任意连续 1 秒最多 5 次”的直觉。

Day 4 改为 **ZSET 滑动窗口**，核心在 `src/main/resources/lua/rate_limit.lua`：

```lua
local now = redis.call('TIME')
local nowMicros = tonumber(now[1]) * 1000000 + tonumber(now[2])
local windowStart = nowMicros - tonumber(ARGV[2]) * 1000

redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', windowStart)

if redis.call('ZCARD', KEYS[1]) >= tonumber(ARGV[1]) then
    return 0
end

redis.call('ZADD', KEYS[1], nowMicros, ARGV[3])
redis.call('PEXPIRE', KEYS[1], ARGV[4])
return 1
```

读这段脚本时重点理解四件事：

1. `KEYS[1]` 是 `seckill:limit:user:{userId}`，类型是 ZSET；score 是请求时间（微秒），member 是每次请求的 UUID。
2. 窗口每次读取 Redis 服务端 `TIME` 来算，不依赖应用服务器本地时钟，避免多实例部署时时钟漂移。
3. “清理窗口外记录 → 数 ZCARD → 判断 → 写入”是**同一段 Lua**，Redis 单线程原子执行，不存在两个请求同时看到 `ZCARD = 4` 然后都放行的竞态。
4. 被拒绝的请求**不写入新 member**，不会挤占后续窗口的配额；ZSET 的过期时间设为窗口 + 1 秒缓冲，避免 key 永久残留。

Java 侧依次是 `SeckillRateLimiter.tryAcquire()` → `RedisLuaScripts.executeRateLimit()` → 上述 Lua。`LimiterProperties` 的默认配置是每用户每秒 5 次、窗口 1 秒；Redis 不可用或脚本返回意外值时 **fail-closed**，直接返回系统错误，不能悄悄放行。限流发生在活动校验之前：好处是高频请求尽早被廉价拒绝，代价是访问不存在活动的请求也会占用配额。

验收用 10 个并发请求验证精确阈值：5 个通过、5 个 `4290`，并检查 ZSET 成员数不超过 5。这个结果说明了“限流正确”，但**不**代表系统整体吞吐，因为这是单用户限流的并发正确性测试，不是压测。

### 6.2 活动详情缓存与更新失效

读取路径沿用 Day 1 的 Cache Aside：

```text
请求 → 先查 seckill:activity:{id}
       命中有效缓存 → 直接转成 VO（但库存字段从 Redis 实时覆盖）
       Redis 不可用 → 降级查 DB，并且本次不写缓存
       未命中 → 查 DB
                 不存在/DRAFT 活动 → 写空值缓存 seckill:activity:null:{id}，60 秒
                 存在 → 写活动缓存，TTL = 10 分钟 + 0~120 秒随机抖动
```

几个容易忽略的点：

- **空值缓存**用来挡住对不存在/草稿活动的重复穿透；如果后续活动被发布，发布流程会删掉这个空值 key。
- **随机抖动**让同一批活动的 key 不会在同一秒同时过期。
- 详情返回的库存不是缓存里的旧快照，而是从 `seckill:stock:{id}` 实时读出的；缓存里只保存活动描述、时间和价格等相对稳定的字段。
- 命中缓存时**不会重置 TTL**，所以反复读取不会把缓存变成“永不过期”。Day 4 测试通过比较两次读取后的 TTL 确认了这一点。

Day 4 新增管理端 `PUT /api/v1/admin/activities/{id}`（`UpdateActivityRequest`）。更新允许字段是标题、描述、时间、券名称、面值、价格；**不能改库存**。规则如下：

- 草稿活动可改时间，但结束时间必须在未来；
- 已发布活动改时间会被拒绝（`4090`），因为库存 key 的 TTL、延迟关单链路都以结束时间为依据，运行中改时间会破坏一致性；
- 已结束活动不能编辑（`6002`）；
- 编辑成功后调用 `ActivityService.evictActivityCache()` 删除活动缓存和空值缓存。

为什么是“删除”而不是“写入新值”？删除更简单，下一次读取会重新走缓存加载路径，不容易构造出不一致的快照。代价是删除后的第一批请求可能回源数据库；对活动详情这种读远比写多的场景可以接受。

这里还有一个真实的并发问题值得背下来：最初的编辑实现直接加载完整 `Activity` 和 `SeckillCoupon` 实体，改字段后调用 MyBatis-Plus 的 `updateById()`。这会生成更新所有非空字段的 SQL，把读取时拿到的 `available_stock` 旧值写回去。如果期间消费者刚好扣了库存，这次编辑就会**覆盖扣减，造成超卖**。最终改为 Mapper 中显式的白名单 SQL（`ActivityMapper.updateEditableFields()`、`SeckillCouponMapper.updateEditableFields()`），SQL 里根本没有库存列；活动更新还带 `WHERE id = ? AND status = ?`，防止和发布操作竞争。并发验收在编辑期间同时下单，看到 `dbStock` 与 `redisStock` 始终一致，说明修复生效。

缓存删除失败时，数据库事务已经提交：接口返回 `5000` 并记录 ERROR 日志，但“数据已更新、缓存可能暂时是旧值直到 TTL 到期”是已知边界。更完善的做法是订阅 binlog、延迟双删或缓存删除重试队列。

### 6.3 traceId、异常与参数校验

`TraceIdFilter`（`config/TraceIdFilter.java`）在请求最外层执行：

1. 读取 `X-Trace-Id` 请求头；不合法（必须匹配 `[A-Za-z0-9_-]{8,64}`）就生成 32 位十六进制 UUID；
2. 写入 MDC 的 `traceId`、响应头 `X-Trace-Id`；
3. `Result` 的静态工厂方法把当前 MDC 值填进响应体的 `traceId` 字段；
4. 日志 pattern 带上 `[traceId:%X{traceId:-}]`；
5. finally 中移除 MDC，避免线程池复用导致下一次请求拿到别人的 traceId。

这样一次请求的响应体、响应头和日志可以使用同一个值，排查问题时用 `grep traceId` 就能串起来。注意：MDC 是**线程本地**的，HTTP 线程里的 traceId 不会自动传到 RabbitMQ 消费者或定时任务线程；本项目没有实现跨消息的全链路 trace 传播，这是可继续做的方向。

异常统一由 `GlobalExceptionHandler` 转成 HTTP 200 + 业务码 + JSON。它覆盖业务异常、Bean Validation、方法参数校验、路径/查询参数类型错误、缺失参数、不支持的 Content-Type、404 静态资源、唯一键冲突、数据完整性异常和兜底 Exception；兜底只记 ERROR 日志，不把堆栈暴露给客户端。Day 4 给 Controller 加了 `@Validated` 与 `@Min/@Max/@Positive/@NotBlank` 等约束，所以非法分页、非法 ID 在进入 Service 之前就返回 `4001`，且响应同样带 `traceId`。

可观测性方面，Actuator 暴露 `health`、`info`、`metrics`，健康检查包含 DB、Redis、RabbitMQ、磁盘等组件；`/actuator/info` 当前返回 `0.5.0 / day5`（Day 4 阶段为 `0.4.0 / day4`）；`/actuator/metrics` 可以查看 `http.server.requests` 等指标，Day 5 又开启了 `server.tomcat.mbeanregistry.enabled` 以读取 `tomcat.threads.*`。生产环境应将 Actuator 端点限制在内网或加鉴权，本项目目前为了方便验收直接暴露。

### 6.4 管理端统计与一致性核对

`GET /api/v1/admin/activities/{id}/stats` 原来只展示数字，Day 4 增加两个由服务端计算的一致性标记：

- `dbStockConsistent = (totalStock == dbStock + pendingCount + paidCount)`；
- `redisStockConsistent`：当 Redis 和 DB 库存都读取成功时，比较两者是否相等；Redis 读取失败时为 `null`，表示“无法判断”，不能当成一致。

注意公式里只加待支付和已支付订单：已关闭订单在关单时已经把库存还回 `available_stock`，不能再算一次。`redisUsers` 是 `seckill:users` 集合的 `SCARD`，它表示“成功预扣过资格的用户数”；因为 Day 3 的产品规则是关单不恢复资格，这个数字不会随着关单变小。

`scripts/consistency-check.sql` 是只读对账 SQL，DBA 可直接在 MySQL 运行，输出：

- 每个活动的库存恒等式（`stock_identity`）和库存范围（`stock_range`）；
- 活动/优惠券/订单之间的孤儿引用；
- 同一用户同一活动是否有多条未关闭订单；
- 同一订单是否发了多张用户券。

它无法直接读取 Redis，因此只能核对 DB 侧恒等式与异常；Redis/DB 的库存一致性仍要看统计接口的 `redisStockConsistent` 或手工对比 `GET seckill:stock:{id}`。Day 4 时这些 DB 查询是多次独立读取；Day 5 已在 `ActivityStatsService.getStats` 上加 `@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)`，使同一活动的库存与各状态订单数来自同一个数据库快照，修复压测中“刚结束瞬间 `dbStockConsistent=false`”的假不一致。Redis 仍是一个独立存储的读取（在途消息、关单 `afterCommit` 回补都可能造成瞬时差异），因此跨存储判断仍应等待结算（`pendingCount=0`）后再核对，见第 7 节与第 9.8 节。

### 6.5 边界与竞态

Day 4 重点复核了这些边界：

1. **活动结束瞬间下单**：`SeckillService` 在 Lua 预扣成功之后、发送 MQ 之前再次检查当前时间与活动结束时间；如果此时已结束，就调用 `rollback.lua` 补偿 Redis 预扣并返回 `6002`，不生成消息。它缩小了“校验通过后活动恰好结束”的窗口，但不能消灭所有边界；更晚的跨界请求仍会落到 Day 2/3 的兜底链路。
2. **关单后支付**：`payOrder()` 行锁读取订单，状态不是 PENDING 或 `expireAt <= now` 就返回 `6004`；已支付返回幂等成功。
3. **支付与关单并发**：两者都先锁订单行，再由 `payIfPending` / `closeIfUnpaid` 的 CAS 条件决定终态，只有一个能成功。
4. **Redis 库存 key 过期/丢失**：用新用户抢购，Lua 返回库存未预热，Service 返回 `5000`，**不会回退去数据库扣库存**。这是 fail-closed；运维需要从 DB 重建 Redis 库存 key（项目目前没有自动修复入口）。
5. **空值缓存与缓存删除**：请求不存在的活动会生成空值 key；发布或编辑后空值 key 被删除；再次读取要么命中新缓存，要么重新回源。
6. **参数/输入异常**：非法分页、非法 ID、畸形 JSON、错误 Content-Type、未知路径都能得到统一 JSON 响应并带 traceId。

### 6.6 工程化收尾与验证

- 修复了全字段更新覆盖库存的缺陷：更新 SQL 使用白名单字段，不触碰 `available_stock`；
- 业务日志级别从 DEBUG 调回 INFO，避免 MyBatis SQL 刷屏，同时保留 `traceId` pattern；
- `pom.xml` 和 `application.yml` 的版本/阶段在 Day 4 更新为 `0.4.0 / day4`（Day 5 已继续升到 `0.5.0 / day5`，见第 7 节）；
- 新增 `TraceIdFilterTest`、`ResultTraceIdTest`、`ActivityServiceTest`、`AdminActivityServiceTest`，并扩充限流、统计、秒杀结束竞态测试；
- 单元测试从 89 个增至 **111 个**（Day 4 新增 22 个），全部通过（Day 5 后为 113 个）；
- 端到端 Day 4 脚本 59/59 通过；Day 3 回归 61/61、Day 1 回归 44/44 通过；一致性 SQL 覆盖 27 个活动，无异常（Day 5 最终回归时为活动 1–65，全部 OK）；
- 这一步没有做真正的全链路 trace、Prometheus 指标或持续压测，文档里明确写成后续方向；Day 5 已补第一版单机一次性突发压测与资源观测，但仍无持续压测/Prometheus，见第 7 节。

自测时如果能回答“为什么滑动窗口必须用 ZSET+Redis TIME”“为什么全字段更新会覆盖库存”“为什么统计的一致性字段在 Redis 不可用时是 null 而不是 true”，Day 4 就不只是背代码了。

## 7. Day 5：压测、瓶颈分析与优化

前面几天回答的是“并发下如何正确”，Day 5 开始回答“压力从哪里来、哪里先成为瓶颈、优化是否真的有效”。这一章不把一次本地压测包装成生产容量，而是记录可复现的测量口径、证据和局限。

### 7.1 目标、口径与测试环境

Day 5 的目标是建立一条可复现的压测链路，并在同一台机器上对比优化前后：

- 用 JMeter 5.6.3 执行 `jmeter/seckill.jmx`，配合 `scripts/day5-prepare-users.py` 生成 4500 个账号和带 JWT 的 CSV（每个请求一个独立用户，`users.csv` 不入库）；
- 三档突发：100 线程 × 45 轮、300 × 15、500 × 9，每档都是 4500 次抢购；每档新建活动，库存设为 4500；无 ramp-up；
- 成功判定以业务响应 `code == 0` 为准，HTTP 连接失败与业务拒绝分开统计；
- 用 `scripts/day5-run-load.py` 调用 JMeter、解析 JTL、记录失败分类，并以 0.25 秒间隔采集 Tomcat、Hikari、进程/系统 CPU、堆与 RabbitMQ order 队列深度（Actuator 没有队列深度指标时走 RabbitMQ 管理 API）；
- 每次先跑接单和消费，再通过 `--settle-timeout 120` 等待 `pendingCount` 归零，确保 30 秒支付超时后的关单全部结算完，才做最终库存/订单数对账。`pendingCount > 0` 时得到的 `dbStockConsistent` 只是过程快照，不能当作最终不一致。

环境（2026-12-26，全部进程同机）：

| 项 | 值 |
| --- | --- |
| 主机 | Windows 单机，13th Gen Intel Core i7-13700H（14 核 20 线程），约 15.7 GB 内存 |
| 应用 | Spring Boot 3.2.5 / JDK 17，最终版本 `0.5.0 / day5` |
| 压测与中间件 | JMeter 5.6.3、MySQL 8.0.46、Redis 7.2、RabbitMQ 3.13.7，均在本机 |
| 端口 | 应用 8080；为避开 Windows 保留端口，Redis 映射到 16379、RabbitMQ 映射到 35672（管理台 15672） |

因为应用、JMeter、MySQL、Redis、RabbitMQ 共享同一台机器的 CPU/内存/IO，而且没有独立压测机，这组数字只用于本机前后对比与瓶颈定位，不能当成“生产能扛多少 QPS”的结论。刚重启后的第一次运行还会明显偏慢，所以 100 线程做了预热后的重复测试。

### 7.2 基线：先看清楚失败在哪里

改造前的基线（旧业务代码 + Day 4 的 Actuator/Tomcat MBean 配置，Tomcat 默认 max threads=200）：

| 并发（4500 请求） | 成功 / HTTP 连接拒绝 | 总吞吐（req/s） | P95（ms） | P99（ms） |
| --- | --- | --- | --- | --- |
| 100 × 45 | 4500 / 0 | 778.95 | 219 | 304 |
| 300 × 15 | 4396 / 104（失败率 2.311%） | 973.82 | 383 | 598 |
| 500 × 9 | 4087 / 413（失败率 9.178%） | 984.47 | 663 | 830 |

这些失败都是 JMeter 的 `HttpHostConnectException: Connection refused`，不是业务错误码。结合监控与 SQL 统计，基线暴露了四个问题：

1. **入口接入层先被打满。** 300/500 并发时 `tomcat.threads.current` 触到 200，拒绝集中在突发开始阶段；与此同时 Hikari 活跃连接峰值为 14–16（池上限 30），说明连接池不是第一现场。总吞吐在 300/500 反而高于 100，部分原因是失败请求很快返回，因此不能把吞吐数字直接当作成功处理能力。
2. **消费者被单活动优惠券行锁拖慢。** MySQL `performance_schema` 在全部 Day 5 实验（累计 13,183 条订单）上的摘要显示：下单扣库存的 `UPDATE t_seckill_coupon SET available_stock = available_stock - ? ...` 平均耗时 52.45 ms、最大 649.65 ms，累计锁等待 686,133.06 ms；关单回补的 `... + ? ...` 平均 20.98 ms、最大 407.29 ms，累计锁等待 271,966.3 ms。`INSERT t_order` 平均仅 0.34 ms，`COMMIT` 平均 4.74 ms。所有并发消费者都在串行执行同一行优惠券的库存更新，这就是消费速度上不去、RabbitMQ order 队列峰值堆到约 3,800–4,200 条的原因。4500 条订单从首条到最后一条落库跨度为 39–46 秒，远超订单入队完成的 5–8 秒。
3. **统计接口的“不一致”有口径成分。** 基线结束时曾看到 `orderCount=4500` 而 `pendingCount+closedCount=4501`、`dbStockConsistent=false`；`getStats` 当时是多次独立 SELECT，跨 PENDING→CLOSED 的并发变化会让各状态计数不在同一快照。等 30 秒支付超时和消费全部结束后，数据库实际是 4500 单全部 CLOSED、库存恢复 4500。
4. **测试器本身也有口径问题。** 原脚本按“计划 4500 单”等待落库并直接算一致性，一旦有 HTTP 拒绝，成功数不足 4500，就会在错误的假设下等待和误报。Day 5 把 `expectedOrders` 改为 `min(库存, JTL 成功请求数)`，并把 JTL 失败按 `responseCode / responseMessage / failureMessage` 分类输出。

### 7.3 改造了什么，为什么

按证据对应的改造如下（不是“把参数都调大”）：

- **订单事务重排与日志外移**（`OrderCreationService.createOrder`、`OrderMessageConsumer.onSuccess`）：事务内先插入订单，再执行 `decreaseStock` 的库存 CAS；成功日志移到消费者提交事务之后。原因是原来在事务内打 INFO 日志，会延长事务持有优惠券行锁的时间；把插入提前则让扣库存这一步尽可能接近提交。事务仍覆盖“插订单 + 库存 CAS + 发布 `OrderCreatedEvent`”，任一步失败整笔回滚；新增单测锁定操作顺序、`rollbackFor=Exception.class`、库存不足不发布事件。
- **统计读取改为同一数据库快照**：`ActivityStatsService.getStats` 加 `@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)`，让活动、优惠券、四种订单计数在同一次只读事务里读；这样 `dbStockConsistent` 不会再被两次 COUNT 之间的状态迁移误伤。Redis 库存/用户数仍是独立读取，所以 `redisStockConsistent` 仍可能受在途消息、`afterCommit` 回补影响，最终核对要等 `pendingCount=0`。
- **Tomcat 接入参数**：第一轮改为 `threads.max=500`、`min-spare=50`、`accept-count=1000`，仍出现拒绝；最终采用 `threads.max=800`、`min-spare=100`、`accept-count=1000`、`acceptor-thread-count=4`。同时保持 Hikari `maximum-pool-size=30`、RabbitMQ 消费者并发 4–8 不变：证据显示瓶颈在单行锁，而不是连接池或消费者并发数，盲目加并发只会让更多事务在行锁上排队。
- **版本与测试收口**：版本升到 `0.5.0 / day5`，Day 5 新增 2 个单测（总数 113），Day 4 验收脚本的版本断言同步更新。

### 7.4 优化后的结果：哪些变好，哪些没有

最终配置（v2：Tomcat 800 线程、Hikari 30、消费者并发 4–8/prefetch 20）的结果：

| 场景（4500 请求） | 成功 / HTTP 连接拒绝 | 总吞吐（req/s） | P95（ms） | P99（ms） |
| --- | --- | --- | --- | --- |
| 100 × 45（预热后） | 4500 / 0 | 789.06 | 197 | 306 |
| 300 × 15 | 4486 / 14（0.311%） | 736.98 | 741 | 832 |
| 500 × 9 | 4345 / 155（3.444%） | 1044.08 | 718 | 939 |

中间版本 v1（Tomcat 500 线程）在 300/500 下分别是 4439 成功/61 拒绝、4229 成功/271 拒绝，说明调大接入能力确实减少了突发拒绝；最终选择 v2 是因为 300/500 的拒绝进一步降到 14/155。但优化没有让所有指标单调变好：

- 300 线程的总吞吐从基线 973.82 降到 736.98，原因很可能是基线中大量快失败被计入吞吐、而 v2 接受了更多请求导致排队/延迟增加；500 线程则相反（984.47 → 1044.08）。这是“吞吐含失败请求 + 同机噪声”的典型陷阱，比较时必须同时看成功数、拒绝数和业务成功率。
- 100 线程的同机可变性也很大：服务刚重启时的 v1/v2 首轮分别是 629.55/577.44 req/s，预热后才是上表的 789.06（v2；v1 预热后为 964.84）。不能挑一个好看的数字代表全部。
- 单活动优惠券行锁仍是主要瓶颈：优化后 order 队列仍可堆到约 3,800–4,100 条，订单落库跨度仍有约 30–46 秒；在 300/500 下仍有 14/155 个入口连接拒绝，失败集中在初始突发。也就是说，Tomcat 调整改善了“入口接纳”，但没有解决消费者的数据库热点。
- 资源观测显示 Hikari 活跃连接峰值仍只有 9–17（上限 30）；系统 CPU 峰值接近 0.99，但 app 的 process CPU 峰值并不高，说明同一台机器上 JMeter、MySQL、Redis、RabbitMQ 与 app 在争用资源，不能把 system CPU 当作纯 app CPU。
- 统计口径修复后，`dbStockConsistent` 在同一数据库快照下不再出现基线那种假性 false；`redisStockConsistent` 在刚落库但关单/消息还在途中时仍可能短暂为 false。结算等待结束后，所有优化轮次都达到库存恒等式，最终 DB 库存恢复为 4500。

### 7.5 正确性与回归

- **超卖专项**：库存 100、4500 个不同用户请求 4500 次。JMeter 看到 100 次 `code=0`、4400 次业务拒绝（`expected response business code 0`，不是连接拒绝）。即时统计：订单 100、DB 库存 0、Redis 库存 0、Redis 用户集合 100；结算后 100 单全部 CLOSED、DB/Redis 库存恢复 100，无超卖、无重复订单。
- **回归**：113 个单测通过；Day 1/2/3/4 验收脚本分别 44/47/61/59 通过（Day 2 需先清掉 Day 3 故意注入的 DLQ 消息）；一致性 SQL 覆盖活动 1–65 全部 OK。
- **数据来源**：压测原始结果在 `seckill/.tmp/day5/`（不入库），汇总见 [pressure-test-report.md](pressure-test-report.md)；`jmeter/users.csv` 含 JWT，不提交。

### 7.6 这一轮的边界

Day 5 做到的是：一套可复现的压测脚本/监控/结算核对、同机基线与两轮优化、真实瓶颈证据、超卖专项与回归。没做到、也不该声称的是：独立压测机、持续/混合场景压测（详情、查询、支付并发）、生产级容量结论、Prometheus/Grafana、故障注入、把单活动行锁彻底拆开。后续方向在 §14 和压力测试报告里列出。

## 8. 完整业务流程（端到端详细串联）

前六天分别讲了各个部件；这一节把它们按真实时间顺序连起来。阅读时始终带着第 1.2 节的三个问题：谁触发、改了什么状态、失败了怎么办。

### 8.1 角色、入口和状态

- **角色**：游客、普通用户（USER）、管理员（ADMIN）。注册登录后 JWT 被拦截器解析进 `UserContext`，接口层再校验角色。
- **主要入口**：认证 `/api/v1/auth/*`；公开活动 `/api/v1/activities`、`/api/v1/activities/{id}`；管理端活动 `/api/v1/admin/activities`（创建/编辑/发布/统计）；抢购 `POST /api/v1/seckill/{activityId}/orders`；订单 `/api/v1/orders/{orderNo}`、`/api/v1/users/me/orders`；支付 `POST /api/v1/orders/{orderNo}/pay`；我的优惠券 `/api/v1/users/me/coupons`。
- **活动状态**：`DRAFT`、`PUBLISHED`、`ENDED`。创建时一定是 DRAFT；发布是 `publish` 的 CAS 操作；即使状态还是 PUBLISHED，运行期是否结束仍以 `endTime` 判断。
- **订单状态**：`PENDING(0)` → `PAID(1)` 或 `CLOSED(2)`，到达终态后不再流转。订单表 `(user_id, activity_id)` 唯一，`order_no` 唯一；关单后用户资格不恢复，这是业务规则而不是遗漏。

### 8.2 端到端主流程

1. **初始化**：应用启动后由 `db/init.sql` 保证表、索引和管理员种子存在；发布活动时才会写 Redis 库存。排查任何问题时，先分清楚“数据库事实”和“Redis 预扣视图”分别是什么。
2. **注册与登录**：用户注册后密码以 BCrypt 存储；登录返回 JWT，客户端在后续请求带 Bearer token。鉴权拦截器解析用户名、用户 ID、角色，管理员接口还会校验 ADMIN。登录本身不触碰 Redis 秒杀 key。
3. **管理员创建活动**：`POST /api/v1/admin/activities`。`AdminActivityService.createActivity` 在同一个事务里写 `t_activity`（DRAFT）和 `t_seckill_coupon`（`available_stock = total_stock`）。创建时只校验时间基本合法性（`startTime < endTime`）且 `endTime` 必须在未来；活动状态是 DRAFT，列表和详情对用户不可见，抢购会被活动校验拦截为 4040。Redis 中还没有库存，必须先发布预热；若已发布活动后来丢失库存 key，Lua 返回 3，最终按 5000 处理。
4. **发布活动**：`POST /api/v1/admin/activities/{id}/publish`。先对活动状态做 CAS（草稿 0 → 已发布 1，防止并发重复发布），再清除旧详情/空值缓存和历史 users 集合，最后把 `available_stock` 写成 `seckill:stock:{id}`，TTL 取“距结束时间 + 1 天”与 60 秒的较大值。任一步 Redis 预热失败都会把活动状态改回草稿并返回 5000；Redis 的几步写入本身不是原子事务，极端情况下需要用重新发布清理残留。
5. **用户查看活动**：列表只查非草稿活动，按开始时间倒序，装配优惠券信息；详情走 Cache Aside：先查 `seckill:null:activity:{id}` 空值 key，再查 `seckill:activity:{id}` 缓存，未命中回源 DB，写缓存时带 10 分钟基础 TTL + 0–120 秒随机抖动；返回前用 Redis 的 `seckill:stock:{id}` 覆盖实时可用库存。Redis 读取失败时详情降级到数据库，但抢购链路不会降级到 DB 扣库存。
6. **抢购请求的限流**：`POST /api/v1/seckill/{activityId}/orders`。第一关是 `SeckillRateLimiter` 的单用户滑动窗口（默认 1 秒内 5 次）。`rate_limit.lua` 用 Redis 服务端 `TIME` 清理窗口外成员、统计、判断并把本次请求的唯一 member 写入 ZSET；被限流请求不会写入，避免挤占后续配额。限流异常 fail-closed 返回 5000；超限返回 4290。
7. **活动业务校验**：`SeckillService` 调 `ActivityService.getActivityDetail` 读取活动（含实时库存）并校验：草稿/不存在 4040，未到开始时间 6001，已结束 6002，非已发布 4040，时间配置异常 5000。注意限流发生在活动校验之前。
8. **订单号与 Redis 预扣**：`OrderNoGenerator` 生成订单号，映射 TTL 为 `max(60s, 距结束时间 + 1 天)`。`seckill.lua` 原子完成：
   - 库存 key 不存在时，若用户在 `seckill:users:{id}` 中则返回 2（返回原订单号），否则返回 3（未预热）；
   - 用户已在集合中返回 2（保证重复请求即使售罄也能拿到原订单号）；
   - 库存 ≤ 0 返回 1（售罄）；
   - 否则 `DECR` 库存、`SADD` 用户集合（只在集合没有 TTL 时设置一次 TTL，不刷新）、`SET seckill:order:{activityId}:{userId}` 订单映射并设置 TTL，返回 0。
   对应服务返回：成功继续；2 查询订单映射并返回同一订单号的 QUEUED；1 → 6003；3 → 5000。Lua 成功后若 `LocalDateTime.now()` 已到结束时间，必须立即 `rollback.lua` 补偿并返回 6002。
9. **排队快照与订单消息**：预扣成功后先写 `seckill:queued:{orderNo}`（值为 userId，24 小时，写入失败只告警，不阻断），构造 `OrderMessage`（orderNo、userId、activityId、couponId、amount、createTime）并通过 `OrderMessageProducer` 发送。生产者等待 publisher confirm；发送返回 false 或抛异常时，`SeckillService` 调用 `rollback.lua` 归还预扣并删除 queued，再返回 5000。发送成功接口返回订单号和 `QUEUED`——“已受理”，不是“已落库”。
10. **消费者落库建单**：`OrderMessageConsumer` 监听 `seckill.order.queue`，手工 ACK。先校验字段，非法则 NACK 进 DLQ。合法消息调用 `OrderCreationService.createOrder`：
    - 先按 `order_no` 查重，存在则幂等返回；
    - 在同一事务中 **先插入订单**（status=0、expireAt=当前+支付超时），再执行 `decreaseStock` 的 CAS（`available_stock >= 1`），0 行抛 6003 类型的业务异常使事务回滚，最后发布 `OrderCreatedEvent`；
    - 消费成功后由消费者记录成功日志、删除 queued 快照并 ACK；成功日志不再放在事务里，避免日志 I/O 延长行锁；
    - 业务异常或重复键且不是同一订单时，调用 `rollback.lua` 补偿并 ACK；系统异常按配置退避重试，耗尽后 NACK 进 DLQ，且 **不自动补偿**（因为事务结果未知，必须人工核对）；重复键若对应同一 orderNo 则按幂等成功处理。
11. **订单查询**：`GET /api/v1/orders/{orderNo}` 先查 MySQL，查出后校验归属；查不到再读 queued 快照，只有属于当前用户才返回 QUEUED，否则 4040。我的订单分页只查已落库订单，不包含 queued。
12. **支付**：`POST /api/v1/orders/{orderNo}/pay`。`OrderPaymentService` 对订单行做 `SELECT ... FOR UPDATE` 行锁；已支付直接幂等返回成功（不发新券）；非 PENDING 或 `expireAt <= now` 返回 6004；否则用 `payIfPending` CAS 把状态改为 PAID，再在同一事务插入 `t_user_coupon`（`order_no` 唯一）。所以支付成功必定只有一张券，重复支付不会重复发券。
13. **超时关单与兜底**：订单创建事务提交后，`@TransactionalEventListener(phase = AFTER_COMMIT)` 的监听器发送延迟关单消息：消息进入 `seckill.order.delay.queue`，队列级 TTL 等于 30 秒支付超时，到期死信路由到 `seckill.order.close.queue`。关单消费者 `OrderCloseService.closeOrder` 用 `closeIfUnpaid` CAS 将 PENDING 且已过期的订单改为 CLOSED，并在同一事务中 `increaseStock` 归还 DB 库存；事务提交后再通过 `restore_stock.lua` 归还 Redis 库存（`seckill:compensate:{orderNo}` 幂等，24 小时），失败重试并记录 ERROR；它**不恢复** Redis 用户集合和订单映射资格，所以用户不能再次抢购同一活动。提前到达的关单消息 CAS 0 行直接忽略；延迟消息丢失由每 15 秒一次、5 秒宽限、最多 100 条的兜底任务扫描补齐。支付和关单同时到达时，二者都先锁订单行，再由 CAS 决定唯一终态：支付输掉则 6004，关单输给已支付订单则 CAS 0 行。
14. **对账与观测**：管理端统计 `GET /api/v1/admin/activities/{id}/stats` 返回总库存、DB/Redis 库存、Redis 用户数、各状态订单数和一致性标志。Day 5 后数据库侧在同一个只读 `REPEATABLE_READ` 事务里读取，`dbStockConsistent = (dbStock + pendingCount + paidCount == totalStock)`；Redis 仍是独立存储读取，最终核对要等 `pendingCount=0`。`traceId` 贯穿请求/日志/响应，`/actuator` 提供健康、指标与版本；`scripts/consistency-check.sql` 从数据库侧独立校验库存范围、库存恒等式、孤儿记录和重复记录。

这条链路中 Day 5 只改变了第 10 步的事务内写入顺序与第 14 步的统计读取快照，以及 Tomcat 接入参数；业务状态机和接口契约不变。

## 9. 各部分核心内容

这一节把项目拆成可独立复述的模块：每块只留“解决什么问题、核心实现、最容易错的地方”。需要展开时回到前面对应章节。

### 9.1 认证、权限与统一响应

- 密码用 BCrypt 存哈希；登录返回 JWT（HS256，24 小时）；拦截器解析 token 写入 `UserContext`，管理端再校验 ADMIN 角色；未登录 4010，越权 4030。
- 所有接口统一 HTTP 200 + `Result` JSON，业务结果看 `code`；`traceId` 在请求最外层生成或透传，写入 MDC、响应头和日志 pattern，异常处理器保证错误响应也带它。
- 参数校验用 Bean Validation；`@Validated` 配合全局异常处理器覆盖参数、JSON、Content-Type、404 等，统一返回 4001/4040/5000 等业务码。

### 9.2 活动、发布与缓存

- 活动创建和优惠券创建在同一事务；发布是状态 CAS + Redis 预热（库存 key 的 TTL 至少 60 秒，覆盖活动结束后 1 天）；预热失败把活动状态补偿回草稿。
- 活动详情用 Cache Aside：10 分钟基础 TTL + 0–120 秒抖动，空值缓存 60 秒防穿透，返回前用 Redis 实时库存覆盖；Redis 异常时查询降级到 DB，但秒杀预扣不降级（fail-closed）。
- 更新接口只更新白名单字段，明确不写 `available_stock`；已发布活动不允许改时间（会破坏库存 TTL 与关单语义）；数据库提交后删除活动和空值缓存，删缓存失败返回 5000。
- 缓存里存的是活动详情快照，库存/用户资格在 Redis 独立 key；不要把“缓存里的库存”和“可预扣库存”混为一谈。

### 9.3 秒杀入口与限流

- 顺序固定：参数校验 → 单用户滑动窗口限流 → 活动详情校验 → 订单号生成 → Lua 预扣 → 二次结束时间检查 → 入队。
- 限流用 ZSET + Redis TIME 的 Lua 滑动窗口（5 次/1 秒，TTL 窗口+1 秒），解决了固定窗口临界双倍突发；Redis 不可用时限流异常按系统错误处理，不能放行。
- `OrderNoGenerator` 生成订单号；`SeckillResultVO` 的 `QUEUED` 只表示异步受理。预扣成功后的二次结束检查与入队消息发送失败都会调用补偿，避免“Redis 已扣但永不落库”。

### 9.4 Redis + Lua 预扣与补偿

- `seckill.lua` 的返回：0 成功、1 售罄、2 已抢购（幂等返回原订单号）、3 未预热；检查顺序保证“已抢购用户”即使库存为 0 也能查到原订单。
- 库存 key 丢失时直接返回未预热，**不回源 DB 扣库存**；这牺牲可用性换取不会绕过预扣。
- 用户集合只在首次创建时设置 TTL，避免集合与用户映射 TTL 不一致；订单映射 key 用于重复请求返回同一订单号。
- `rollback.lua` 用 `seckill:compensate:{orderNo}`（NX，24 小时）保证补偿幂等；只有映射仍指向当前订单号时才归还库存和用户资格；`restore_stock.lua` 与预扣补偿共用幂等标记，但关单只归还库存、不恢复资格。
- 关键边界：Redis 预扣无法与 MySQL 事务原子提交，必须靠 MQ confirm、补偿、DB CAS/唯一索引和兜底对账组合保证最终正确。

### 9.5 RabbitMQ 与订单创建

- 三个主交换机/队列：order（下单）、delay（延迟 30 秒）、close（关单）；统一死信交换机/队列 `seckill.order.dlx.exchange` / `seckill.order.dlx.queue`。order 成功后的事务后置事件发送延迟消息，延迟队列 TTL 到期路由到 close 队列。
- 消费者手工 ACK；业务异常补偿后 ACK，系统异常本地退避重试，耗尽再 NACK 到 DLQ。DLQ 不是自动修复机制，需人工对账。
- Day 5 后 `OrderCreationService` 在事务内先插入订单再库存 CAS，并发布 `OrderCreatedEvent`；成功日志移到消费者提交后的 `onSuccess`。事务任一步失败整笔回滚，库存不足不会留下孤儿订单。
- RabbitMQ 的“至少一次投递”叠加消费幂等才是实际语义；重复消息靠订单号查重、订单号唯一和 `(user_id, activity_id)` 唯一兜底。

### 9.6 关单、支付与状态机

- 支付：订单行锁 → 幂等检查 → 状态/过期校验 → CAS 改 PAID → 唯一 `order_no` 发券；支付与关单竞争时，先到先得，另一个目标状态失败。
- 关单：TTL+DLX 延迟队列是主路径，15 秒/5 秒宽限/100 条上限的兜底任务是保险丝；`closeIfUnpaid` CAS 防止重复关单和关单覆盖已支付订单；DB 回补在事务内，Redis 回补在 afterCommit，失败重试并记录 ERROR，需对账而不是回滚已提交关单。
- 延迟关单消息到达时活动可能已结束：消费仍按订单过期时间关单；关单后不恢复用户购买资格，这是当前人为选定的业务规则，避免“关单后马上再抢”造成重复占库存。
- 曾经的真实 bug：订单 `expire_at` 的 `DATETIME` 四舍五入导致延迟消息提前到达，`closeIfUnpaid` 返回 0 行，订单只能等兜底扫描；改为 `DATETIME(6)` 后延迟 0.0 秒生效。这说明“精度/边界”是业务链路的一部分。

### 9.7 数据模型、不变量与异常处理

- 五张表：`t_user`、`t_activity`、`t_seckill_coupon`、`t_order`、`t_user_coupon`。关键唯一键：`t_order.order_no`、`t_order(user_id, activity_id)`、`t_user_coupon.order_no`；关单只恢复库存，不恢复购买资格。
- 库存恒等式：对非关闭订单，`总库存 = DB 可用库存 + pending + paid`；CLOSED 订单的库存已回补，所以不计入。`available_stock` 必须通过 CAS/增量 SQL 更新，禁止用读取到的旧实体全字段覆盖。
- 错误码分段：0 成功；4001 参数、4010 未登录、4030 无权限、4040 不存在、4090 冲突、4290 限流、5000 系统；6001 未开始、6002 已结束、6003 已抢光、6004 状态不允许。
- 异常处理要区分：预期业务分支用 `BizException` 和明确错误码；未知异常统一 5000；MQ 消费者把“业务失败”和“系统失败”分开走不同补偿路径。
- 记住三个非显然点：Redis 是预扣视图不是账本；MySQL 是最终事实但扣减必须 CAS；消息队列不是“只投递一次”，幂等永远在业务侧。

### 9.8 统计、对账与可观测性

- 统计字段：`totalStock`、`dbStock`、`redisStock`、`redisUsers`、`orderCount`、`pendingCount`、`paidCount`、`closedCount`、`dbStockConsistent`、`redisStockConsistent`。
- Day 5 的 `getStats` 加了 `@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)`，DB 库存与订单计数来自同一快照；Redis 依然独立读，所以只读事务不能消灭跨存储的瞬时不一致，最终判断要等 `pendingCount=0`。Redis 不可用时库存/用户数返回 null，一致性字段为 null 而不是 false。
- `scripts/consistency-check.sql` 只查 DB：库存恒等式（含 `stock_identity`/`stock_range`）、孤儿引用、同用户同活动重复记录、同订单重复券；它看不到 Redis，Redis 侧靠统计接口、`GET` key 和结算等待核对。
- 可观测性：Actuator 的 health/info/metrics、Tomcat 线程指标、Hikari 连接池指标、`rabbitmq.published/consumed`、traceId 日志；Day 5 压测额外通过 RabbitMQ 管理 API 采样队列深度，因为 Actuator 没有 `rabbitmq.queued`（返回 404）。
- 排障顺序：先看业务三问，再看状态机，再看错误码/补偿/重试，最后才看性能参数；性能问题要先分入口拒绝还是业务拒绝，再分连接池、线程池、DB 锁、CPU。

### 9.9 Day 5 压测与性能优化

- 压测不是正确性测试的替代品：200 用户并发抢 100 库存回答“会不会超卖”，4500 用户 500 线程突发回答“入口在哪拒绝、消费者能处理多快”。
- 两个不同瓶颈要分开看：入口层是 Tomcat 线程/接入队列，异步层是单活动优惠券行锁；Hikari 未饱和时把连接池或消费者并发继续调大，只会增加锁等待。
- 指标口径要统一：成功/业务拒绝/HTTP 拒绝分开；吞吐包含失败请求，不能只看 req/s；要同时看 P95/P99、成功数、队列积压和结算后的最终库存。
- 优化后的核心结论：连接拒绝显著减少（300 线程 104→14，500 线程 413→155），数据库统计口径更可靠，订单事务顺序/日志位置更合理；但单行锁仍是主要瓶颈，且本机结果不具生产代表性。面试中应主动讲边界，而不是只报数字。

### 9.10 测试与工程化

- 113 个 JUnit 测试分层保护：认证/JWT、秒杀主流程、Lua 结果分支、订单/关单消费者、支付、限流、缓存、traceId/异常处理、统计快照、Day 5 订单事务顺序与统计事务声明。
- 验收脚本 44/47/61/59 分别覆盖冒烟、抢购并发与幂等、关单/支付/补偿、限流/缓存/边界；Day 2 在 Day 3 之后重跑前必须先清理 DLQ 中的人为消息；一致性 SQL 是独立证据。
- 工程化取舍：单机单体、不引入 Redisson、不自动重建 Redis 库存 key、关单不恢复资格、行锁优先保证正确性；这些是明确的取舍，面试时可以说明代价和下一版如何改。
- 复现顺序和命令见第 11 节；当前版本 `0.5.0 / day5`，历史验收报告（`day1-report.md`–`day4-report.md`）保留当时版本，不随 Day 5 改写。

## 10. 失败路径矩阵

| 场景 | 结果 | 谁负责收口 |
| --- | --- | --- |
| 未登录/普通用户访问管理端 | 4010/4030 | 鉴权拦截器 |
| 重复请求同一活动 | Redis 映射返回同一订单号；不会重复扣库存 | Lua 映射 + 数据库唯一索引 |
| 活动未开始/已结束/售罄 | 6001/6002/6003，不扣库存 | Service 校验 + Lua |
| Lua 返回库存未预热 | 5000，不扣库存 | 发布预热 + 系统错误 |
| MQ 发送失败 | 回滚 Redis 预扣，返回 5000 | `SeckillService.enqueue` 补偿 |
| MQ confirm 超时但消息已到达 | 存在短暂不一致可能；DB CAS/唯一索引防超卖 | 后续消费与对账；已知边界 |
| 消费者业务失败（如 DB 库存不足） | 补偿 Redis 后 ACK，或补偿失败进 DLQ | 消费者 + rollback.lua |
| 消费者系统异常 | 本地重试；耗尽后 NACK 进 DLQ，**不补偿** | 消费者 + DLQ + 人工核对 |
| 支付已关闭/已过期订单 | 6004 | 支付状态检查/CAS |
| 支付并发重复请求 | 仅一次状态成功和一张券 | 行锁 + CAS + 唯一索引 |
| 支付与关单并发 | 行锁/CAS 串行，终态唯一 | InnoDB 行锁 + CAS |
| 延迟关单消息提前到达 | 消费者 ACK，随后兜底扫描关闭 | `OrderCloseService` + 兜底任务 |
| 延迟关单消息丢失 | 兜底扫描关闭 | 兜底任务 |
| 关单后 Redis 回补失败 | 数据库已关单，Redis 库存可能偏低；重试/ERROR 日志 | best-effort + 对账（尚未自动化） |
| 非法 MQ 消息 | 直接 NACK 到 DLQ | 消费者 |
| 重复关单/已支付收到关单消息 | CAS 更新 0 行，不重复回补 | `closeIfUnpaid` |
| 单用户高频请求 | 返回 4290，不进入活动校验和 Lua 预扣 | 滑动窗口限流 + fail-closed |
| 抢购校验后、Lua 执行前活动恰好结束 | Lua 预扣成功后再次检查，补偿 Redis 并返回 6002 | `SeckillService` 二次边界检查 |
| 编辑活动时与下单消费者并发 | 白名单 SQL 不更新库存，另用状态条件防止与发布竞争 | `updateEditableFields` + CAS 状态条件 |
| 编辑已发布活动的时间 | 返回 4090，不修改活动 | 编辑规则（库存 TTL / 延迟关单依赖结束时间） |
| 更新后删除缓存失败 | 数据库已更新，返回 5000；旧缓存最多保留到 TTL 到期 | 数据库提交后删缓存 + 已知边界 |
| Redis 库存 key 丢失/过期 | 新用户抢购返回 5000，不扣 DB 库存（fail-closed） | Lua 返回未预热 + 运维重建 key |
| 参数校验失败/畸形 JSON/错误 Content-Type | 返回 4001 统一 JSON，响应带 traceId | `@Validated` + `GlobalExceptionHandler` |
| 未知接口（已登录） | 返回 4040 统一 JSON | 无资源异常处理 |
| Redis 统计读取失败 | 统计接口的 Redis 字段为 null，DB 统计仍返回 | `ActivityStatsService` 降级 |

## 11. 测试与验收怎么读

### 11.1 单元测试（113 个）

- Day 1：17 个。JWT、注册登录、Redis 健康检查。
- Day 2：37 个。秒杀主流程、订单查询与创建、限流、订单号、下单消费者、统计。
- Day 3：35 个。支付、关单、优惠券查询、关单消费者、延迟生产者、afterCommit 监听、兜底任务。
- Day 4：22 个。滑动窗口、活动缓存命中/空值/失效、管理端编辑、traceId、异常处理、统计一致性、活动结束竞态。
- Day 5：2 个。`OrderCreationServiceTest` 锁定“先 insert 订单、再 CAS 扣库存”的事务顺序、`rollbackFor=Exception.class` 以及库存不足时抛业务异常且不发布事件；`ActivityStatsServiceTest` 锁定 `getStats` 的只读 `REPEATABLE_READ` 事务声明。

单元测试使用 Mockito，重点是分支、失败路径、幂等和事务/同步回调的注册逻辑；它们**不替代**真实 Redis/MySQL/RabbitMQ 的集成验证。真实的 Lua 原子性、队列参数、消费者重试和实际 SQL 精度由端到端脚本覆盖。

### 11.2 验收脚本与压测脚本

| 脚本 | 报告结果/检查数 | 覆盖内容 |
| --- | --- | --- |
| `scripts/day1-smoke-test.py` | 44 | 健康检查、注册登录、JWT、活动创建/发布、Redis 预热、权限 |
| `scripts/day2-acceptance-test.py` | 47 | 200 用户并发抢 100 库存、订单查询、限流、幂等、Rabbit 队列、数据一致性 |
| `scripts/day3-acceptance-test.py` | 61 | 支付发券幂等、延迟队列/关单、关单库存回补、资格保留、并发支付 vs 关单、DLQ 注入、统计 |
| `scripts/day4-acceptance-test.py` | 59 | traceId/统一异常、滑动窗口限流、缓存命中与空值、更新失效、编辑与下单并发、活动结束边界、统计一致性 |
| `scripts/day5-prepare-users.py` + `day5-run-load.py` + `jmeter/seckill.jmx` | 基线/优化 100/300/500 各 4500 请求 | 批量用户、压测执行、失败分类、资源监控、结算核对、超卖专项；结果见 [pressure-test-report.md](pressure-test-report.md) |
| `scripts/consistency-check.sql` | 只读核对 | 库存恒等式、库存范围、孤儿记录、重复活动订单、重复发券 |

验收脚本本身也在仓库里，能作为集成测试复现证据。Day 3 默认 30 秒支付时限在 Day 5 并不影响 Day 2 的复跑：实际在清理 Day 3 故意注入的 DLQ 消息后，Day 2 脚本 47/47 通过；复跑时如队列检查失败，先清空 `seckill.order.dlx.queue` 或先跑 Day 2。Day 4 脚本会创建测试活动与用户，默认约 17 秒完成一次；Day 5 脚本会生成 4500 个压测用户和一个新活动，重复运行会累积测试数据，需要时可用一致性 SQL 核对。压测数据在 `seckill/.tmp/day5`（已被 `.gitignore` 忽略）。

### 11.3 如何复现

```powershell
docker compose up -d
# 初始化/升级数据库（Windows PowerShell）
cmd /c "docker compose exec -T mysql mysql -uroot -proot123 --default-character-set=utf8mb4 < db\init.sql"
.\mvnw.cmd test
.\mvnw.cmd spring-boot:run
# 另一个终端：按需跑回归与 Day 4 验收；若本机 Redis 映射到 16379，day1/day4 加 --redis-port 16379
python -X utf8 scripts/day1-smoke-test.py
python -X utf8 scripts/day3-acceptance-test.py
python -X utf8 scripts/day4-acceptance-test.py
# 只读对账
cmd /c "docker compose exec -T mysql mysql -uroot -proot123 --default-character-set=utf8mb4 --table seckill < scripts\consistency-check.sql"
# Day 5 压测（先准备一次 4500 个用户，再按需跑某档并发；JMeter 路径可用 --jmeter-home 指定）
python -X utf8 scripts/day5-prepare-users.py --users 4500 --concurrency 32
python -X utf8 scripts/day5-run-load.py --threads 100 --loops 45 --label baseline-100 --settle-timeout 120
python -X utf8 scripts/day5-run-load.py --threads 300 --loops 15 --label optimized-v2-300 --settle-timeout 120
python -X utf8 scripts/day5-run-load.py --threads 500 --loops 9 --label optimized-v2-500 --settle-timeout 120
```

如果电脑上 `java` 不在 PATH，先设置 `JAVA_HOME` 到 JDK 17，再运行 Maven Wrapper。Day 4 脚本默认运行时长为十几秒，且会创建测试活动与用户；Day 3 脚本需要约 30 秒的支付超时等待。Day 5 压测的 `--settle-timeout 120` 会等待订单落库后的 30 秒支付时限全部结算完（订单变为 CLOSED/PAID，`pendingCount` 归零），这样最终库存与订单数才可以做严格核对。完整环境、端口覆盖和结果表见 [pressure-test-report.md](pressure-test-report.md)。

## 12. 推荐读代码顺序

不要从几十个文件里随机读，按下面的顺序读，每一步都带着“三问”：

以下 Java 路径默认位于 `src/main/java/com/example/seckill/`，资源路径和测试路径单独写出。

1. 先读 `docs/backend-fundamentals.md`（后端基础薄弱时）、`docs/learning-guide.md`（本文件）、`docs/architecture.md`、`docs/api.md`、`docs/day4-report.md`：先有地图和验收证据。
2. `db/init.sql`、`scripts/consistency-check.sql`：了解世界由哪些表、约束和一致性核对构成。
3. `common/Result.java`、`common/ErrorCode.java`、`common/TraceContext.java`、`config/TraceIdFilter.java`、`config/GlobalExceptionHandler.java`、`security/*`：统一协议、traceId、异常与身份。
4. `service/ActivityService.java`、`service/AdminActivityService.java`、`dto/UpdateActivityRequest.java`、`config/CacheProperties.java`：活动与缓存；重点看更新时为什么删除缓存、为什么用白名单 SQL。
5. `service/SeckillService.java`、`service/SeckillRateLimiter.java`、`service/RedisLuaScripts.java`、`util/RedisKeys.java`、`config/RedisConfig.java`、`config/LimiterProperties.java`、`src/main/resources/lua/seckill.lua`、`src/main/resources/lua/rate_limit.lua`：秒杀入口与滑动窗口限流。
6. `mq/RabbitConfig.java`、`mq/OrderMessageProducer.java`、`mq/OrderMessageConsumer.java`、`service/OrderCreationService.java`：异步落库。
7. `mq/OrderCloseAfterCommitListener.java`、`mq/OrderCloseMessageProducer.java`、`mq/OrderCloseMessageConsumer.java`、`service/OrderCloseService.java`、`src/main/resources/lua/restore_stock.lua`、`task/OrderTimeoutFallbackTask.java`：关单闭环。
8. `service/OrderPaymentService.java`、`service/UserCouponQueryService.java`、`controller/OrderController.java`：支付和券。
9. `service/ActivityStatsService.java`、`vo/ActivityStatsVO.java`、`controller/AdminStatsController.java`：统计与两个一致性字段；再看 `application.yml` 的 Actuator 与日志配置。
10. 测试资产：`src/test/java` 和 `scripts/day1-smoke-test.py`、`day2-acceptance-test.py`、`day3-acceptance-test.py`、`day4-acceptance-test.py`、`day5-prepare-users.py`、`day5-run-load.py`、`scripts/consistency-check.sql`：看每个保护点是被怎样验证的。
11. Day 5 压测：`jmeter/seckill.jmx` → `scripts/day5-run-load.py` 的 `ResourceMonitor` 与结算等待 → `docs/pressure-test-report.md` 的基线/优化对比与瓶颈结论；再读 `OrderCreationService.createOrder`、`OrderMessageConsumer.onSuccess`、`ActivityStatsService.getStats` 和 `application.yml` 的 Tomcat/Hikari/Rabbit 配置。

## 13. 自测题（能用自己的话答出来才算懂）

1. 为什么重复请求在库存为 0 时仍然能拿到原订单号？
2. Redis Lua 的 0/1/2/3 四个返回值分别代表什么？如果库存 key 不存在但用户已在资格集合中，返回什么？为什么？
3. 为什么资格集合的 TTL 只在第一次创建时设置？如果不这样会怎样？
4. 为什么要同时有 Redis 资格集合和数据库唯一索引？只保留一个行不行？
5. 订单返回 `QUEUED` 时，订单一定已经在 MySQL 里了吗？用户应该怎么查询？
6. 为什么下单消费者在系统异常重试耗尽后不立即归还 Redis 库存？
7. 生产者 confirm 超时可能意味着什么？为什么数据库约束仍然能防超卖？
8. 为什么关单的 Redis 回补必须放在数据库事务提交之后？如果先回补 Redis 再提交会怎样？
9. 关单之后为什么不恢复用户资格？如果产品要求恢复，修改范围有哪些？
10. 支付与关单并发时，为什么不会同时出现 PAID 和 CLOSED 两个终态？
11. 重复支付为什么不会重复发券？列出三层保证。
12. 延迟关单为什么使用队列级 TTL 而不是每条消息单独设置 TTL？有什么代价？
13. `DATETIME` 精度问题为什么会造成 12 秒的关单延迟？修复是哪一类改动？
14. 如果 Redis 里没有 `seckill:users`，但 MySQL 里已有该用户订单，会发生什么？谁能兜住？
15. 如果面试官问“这个项目能支持多少 QPS”，你应当怎么诚实回答？
16. 固定窗口限流为什么会漏掉边界上的突发？ZSET 滑动窗口为什么必须配合 Redis `TIME` 和 Lua？
17. 管理端编辑活动时为什么不能“查出来改字段再 `updateById`”？白名单 SQL 防的是哪类并发缺陷？
18. traceId 是如何从请求头进入响应头和响应体的？为什么 MDC 必须在 finally 清理？它为什么不会自动传到 MQ 消费线程？
19. 参数校验失败、畸形 JSON、不支持的 Content-Type、未知路径分别由哪段代码转成统一响应？
20. 统计接口的 `dbStockConsistent` 和 `redisStockConsistent` 怎么计算？为什么 Redis 不可用时后者是 null？
21. 活动结束瞬间下单为什么要在 Lua 成功后再查一次时间？如果 Redis 库存 key 丢失，为什么返回 5000 而不是直接查 DB 补库存？
22. Day 4 新增的 22 个测试里，挑一个你觉得最能体现“工程思维”的，说明它保护了什么失败路径。
23. Day 5 压测中，为什么 300 并发下优化后的吞吐反而低于基线，仍然可以认为优化有价值？测吞吐时失败请求算不算进去？
24. `OrderCreationService` 为什么把“插入订单”放到“库存 CAS”之前？如果库存 CAS 失败，如何保证不会留下孤儿订单？成功日志为什么移到消费者？
25. `ActivityStatsService.getStats` 为什么加 `REPEATABLE_READ`？它能让 `redisStockConsistent` 也变成严格一致吗？为什么？
26. 压测时为什么 `dbStockConsistent` 在订单刚消费完时会瞬间为 false？`--settle-timeout` 等待 `pendingCount` 归零解决了什么验证问题？
27. 如果继续优化单活动优惠券行锁，你有什么方案？每个方案会引入什么新问题（提示：批量、库存分片、异步回补、锁粒度）？

参考答案不在文末单独给出，而是分布在对应章节里；能用自己的话复述，就是理解的标志。

## 14. 可以继续做的扩展练习

- **Outbox / 本地消息表**：解决订单事务与 MQ 发送之间的原子性，替代“确认超时后补偿”的窗口。
- **自动对账与修复**：把 Day 4 的只读 SQL 变成定时任务，自动扫描 Redis/MySQL 的库存、资格、订单、优惠券差异并告警或修复（包括 Redis 库存 key 丢失时的安全重建）。
- **真实支付**：接入沙箱支付、验签、回调幂等、退款、支付超时关闭与券退回。
- **优惠券生命周期**：核销、过期、状态流转、并发核销。
- **可靠消息治理**：DLQ 重放控制台、失败消息查询、告警、Prometheus 指标。
- **更强限流**：在滑动窗口之外增加活动级/IP 级限流、令牌桶或网关限流；本项目当前只做了用户维度。
- **性能测试进阶**：Day 5 已完成一次同机 JMeter 100/300/500 突发压测和 P95/P99/瓶颈定位；下一步是独立压测机、多轮统计、持续/混合场景（详情、查询、支付并发）、故障注入，并验证行锁优化效果，而不是把 200 并发正确性测试当压测。
- **集成测试**：Testcontainers 自动拉起 MySQL/Redis/RabbitMQ，覆盖 Lua 与队列参数；目前验收脚本是手工启动服务后的集成验证。
- **全链路可观测性**：把 traceId 传播到 RabbitMQ 消息、消费者和定时任务线程，接入 OpenTelemetry、Prometheus 和日志聚合；目前 traceId 只覆盖 HTTP 入口，Actuator 的 metrics 也还没有接 Prometheus。
- **缓存一致性增强**：缓存删除失败时重试、延迟双删、基于 binlog 的缓存失效订阅。

> 最后提醒：面试中最有说服力的不是“我用了 Redis、RabbitMQ”，而是你能说清楚**每个组件的边界、哪里会不一致、失败了谁收口**。这份手册和验收报告里的失败复盘，正是这个项目最值钱的部分。
