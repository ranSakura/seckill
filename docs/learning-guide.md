# 学习手册：把 seckill 项目真正讲明白

> 这份文档写给项目作者本人，目标不是背术语，而是能够回答三个问题：**我做了什么、为什么这样做、每一步在代码里如何落地**。
> 建议配合 [README](../README.md)、[架构文档](architecture.md)、[接口文档](api.md) 和 [Day 3 验收报告](day3-report.md) 一起阅读；面试表达稿见 [resume-project.md](resume-project.md)。
>
> 项目按 Day 1 → Day 2 → Day 3 构建：Day 1 是登录与活动基础，Day 2 是秒杀主链路，Day 3 是支付、超时关单、补偿与死信处理。下面的“为什么”比“用了什么框架”更重要。

## 1. 先用一张图建立整体印象

```text
浏览器 / 脚本
   │
   ├── 读活动 ──→ Redis 缓存 ──未命中──→ MySQL
   │
   ├── 抢购 ────→ Redis + Lua 原子预扣（库存、资格、订单号映射）
   │                    │
   │                    ├── 预扣成功 → RabbitMQ 下单消息 → 消费者 → MySQL 事务（扣库库存 + 插订单）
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
- `src/test/java/`：89 个 JUnit 5 测试。
- `scripts/`：`day1-smoke-test.py`、`day2-acceptance-test.py`、`day3-acceptance-test.py`。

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

### 4.3 限流：固定窗口与 fail-closed

`rate_limit.lua` 以“用户 + 当前 Unix 秒”为 key 计数，每秒窗口，默认 5 次：

```lua
local current = redis.call('INCR', KEYS[1])
if current == 1 then
    redis.call('EXPIRE', KEYS[1], 2)
end
if current > tonumber(ARGV[1]) then return 0 else return 1 end
```

- 技术上这是**固定窗口**限流，窗口边界可能出现约两倍突发（例如 0.9 秒和 1.1 秒各来 5 个请求）。如果需要严格速率，可以换成令牌桶或滑动窗口。
- 限流器读取 Redis 失败时按 **fail-closed** 处理（直接拒绝，返回系统错误），而不是放行。这是保护系统的保守选择，也说明这个实现假设 Redis 是核心依赖。
- 验收脚本只验证“并发请求中至少出现一次 4290”，并没有断言所有 5 次/秒以上的请求都被精确拒绝；更精确的限流正确性由 Lua 单测和设计约束说明。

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

- 单元测试：54 个（截至 Day 2）；Day 3 合计 89 个。
- 验收：200 个用户并发抢 100 库存，最终成功 100、售罄 100；MySQL 订单 100 条、100 个不同用户，无负库存；Redis 与 DB 库存一致；Rabbit 死信队列无积压。
- Day 2 验收脚本：47/47 通过（这是 Day 2 阶段记录，不代表 Day 3 后重新执行的结果）。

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

## 6. 失败路径矩阵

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

## 7. 测试与验收怎么读

### 7.1 单元测试（89 个）

- Day 1：17 个。JWT、注册登录、Redis 健康检查。
- Day 2：37 个。秒杀主流程、订单查询与创建、限流、订单号、下单消费者、统计。
- Day 3：35 个。支付、关单、优惠券查询、关单消费者、延迟生产者、afterCommit 监听、兜底任务。

单元测试使用 Mockito，重点是分支、失败路径、幂等和事务/同步回调的注册逻辑；它们**不替代**真实 Redis/MySQL/RabbitMQ 的集成验证。真实的 Lua 原子性、队列参数、消费者重试和实际 SQL 精度由端到端脚本覆盖。

### 7.2 验收脚本

| 脚本 | 检查数 | 覆盖内容 |
| --- | --- | --- |
| `scripts/day1-smoke-test.py` | 44 | 健康检查、注册登录、JWT、活动创建/发布、Redis 预热、权限 |
| `scripts/day2-acceptance-test.py` | 47 | 200 用户并发抢 100 库存、订单查询、限流、幂等、Rabbit 队列、数据一致性 |
| `scripts/day3-acceptance-test.py` | 61 | 支付发券幂等、延迟队列/关单、关单库存回补、资格保留、并发支付 vs 关单、DLQ 注入、统计 |

验收脚本本身也在仓库里，能作为集成测试复现证据。注意 Day 3 默认 30 秒支付时限会改变 Day 2 脚本对“订单一直 PENDING”的假设；复跑 Day 2 脚本时需要调整支付超时或把它当历史记录。

### 7.3 如何复现

```powershell
docker compose up -d
Get-Content .\db\init.sql -Raw | docker compose exec -T mysql mysql -uroot -proot123
.\mvnw.cmd test
.\mvnw.cmd spring-boot:run
# 另一个终端
python -X utf8 scripts/day3-acceptance-test.py
```

如果电脑上 `java` 不在 PATH，先设置 `JAVA_HOME` 到 JDK 17，再运行 Maven Wrapper。

## 8. 推荐读代码顺序

不要从 60 多个文件里随机读，按下面的顺序读，每一步都带着“三问”：

1. `docs/learning-guide.md`（本文件）、`docs/architecture.md`、`docs/api.md`：先有地图。
2. `db/init.sql`：了解世界由哪些表和约束构成。
3. `common/Result.java`、`common/ErrorCode.java`、`security/*`：理解统一协议和身份。
4. `service/ActivityService.java`、`service/AdminActivityService.java`：活动与缓存。
5. `service/SeckillService.java`、`resources/lua/seckill.lua`、`util/RedisKeys.java`：秒杀入口。
6. `mq/RabbitConfig.java`、`mq/OrderMessageProducer.java`、`mq/OrderMessageConsumer.java`、`service/OrderCreationService.java`：异步落库。
7. `mq/OrderCloseAfterCommitListener.java`、`mq/OrderCloseMessageProducer.java`、`mq/OrderCloseMessageConsumer.java`、`service/OrderCloseService.java`、`resources/lua/restore_stock.lua`、`task/OrderTimeoutFallbackTask.java`：关单闭环。
8. `service/OrderPaymentService.java`、`service/UserCouponQueryService.java`、`controller/OrderController.java`：支付和券。
9. 最后读 `src/test/java` 和 `scripts/day3-acceptance-test.py`：看每个保护点是被怎样验证的。

## 9. 自测题（能用自己的话答出来才算懂）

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

参考答案不在文末单独给出，而是分布在对应章节里；能用自己的话复述，就是理解的标志。

## 10. 可以继续做的扩展练习

- **Outbox / 本地消息表**：解决订单事务与 MQ 发送之间的原子性，替代“确认超时后补偿”的窗口。
- **对账任务**：定时扫描 Redis/MySQL 的库存、资格、订单、优惠券差异并告警或修复。
- **真实支付**：接入沙箱支付、验签、回调幂等、退款、支付超时关闭与券退回。
- **优惠券生命周期**：核销、过期、状态流转、并发核销。
- **可靠消息治理**：DLQ 重放控制台、失败消息查询、告警、指标（Prometheus）。
- **更强限流**：令牌桶/滑动窗口，精确的限流并发测试。
- **性能测试**：JMeter/wrk 压测入口 QPS、P99、瓶颈定位，而不是把 200 并发正确性测试当压测。
- **集成测试**：Testcontainers 自动拉起 MySQL/Redis/RabbitMQ，覆盖 Lua 与队列参数。
- **可观测性**：为秒杀、落库、关单、补偿增加 traceId 和指标。

> 最后提醒：面试中最有说服力的不是“我用了 Redis、RabbitMQ”，而是你能说清楚**每个组件的边界、哪里会不一致、失败了谁收口**。这份手册和验收报告里的失败复盘，正是这个项目最值钱的部分。
