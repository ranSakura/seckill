# 架构与设计说明（Day 1）

## 1. 目标与非目标

### Day 1 目标

1. 搭出可运行的 Spring Boot 工程骨架：统一返回、异常处理、参数校验、配置与日志。
2. 完成用户注册、登录、JWT 认证和 ADMIN 角色校验。
3. 完成活动列表/详情、管理端创建与发布；用 Redis 承载活动详情缓存和实时库存。
4. 把数据模型、Redis Key、错误码和接口文档定下来，为 Day 2 的秒杀主链路留好扩展点。
5. 交付可复现的验证方式：单元测试 + 冒烟脚本 + 验收报告。

### 明确不在 Day 1 范围

- 秒杀下单、库存原子预扣、一人一单、订单/支付/关单（Day 2–4）。
- RabbitMQ 异步消息（Day 3；Compose 中的 RabbitMQ 容器只是提前准备好）。
- 压测与性能调优（Day 6）。
- 微服务拆分、注册中心、网关、分库分表。

## 2. 架构总览

单体分层架构，一个 Spring Boot 进程同时提供认证、活动查询、管理端接口。

```mermaid
flowchart LR
    Client[客户端 / Knife4j] -->|HTTP + JSON| MV[Spring MVC]
    MV --> JWT[JWT 登录拦截器]
    JWT --> ADM[ADMIN 角色拦截器<br/>仅 /api/v1/admin/**]
    ADM --> C[Controller]
    C --> S[Service]
    S --> M[Mapper · MyBatis-Plus]
    M --> DB[(MySQL 8.0+)]
    S --> R[(Redis)]
    S --> H[Actuator 健康检查]
    S -.-> MQ[RabbitMQ<br/>Day 3 接入]
```

### 2.1 为什么是单体

- 当前只有认证和活动两个业务域，拆成多个服务会带来服务发现、远程调用、分布式事务和联调成本，却没有对应的业务收益。
- 模块边界已经在代码层面按业务域和层划分，秒杀链路（Day 2 起）可以作为一个独立模块演进；未来拆分时可沿“活动/秒杀/订单/支付”切，并把 Redis 库存和消息队列作为跨服务协作点。
- 面试时能够说明取舍边界，比为了显得“高级”而堆叠组件更可信：**Day 1 选择单体是为了把一致性、幂等和边界条件做对；需要扩缩容时再拆。**

### 2.2 分层与模块职责

| 包 | 职责 | 关键类 |
| --- | --- | --- |
| `controller` | 参数接收、调用服务、组装统一响应 | `AuthController`、`ActivityController`、`AdminActivityController` |
| `service` | 业务规则、事务、缓存流程 | `AuthService`、`ActivityService`、`AdminActivityService` |
| `mapper` | 数据库访问与 SQL | `UserMapper`、`ActivityMapper`、`SeckillCouponMapper` |
| `entity` | 数据库实体 | `User`、`Activity`、`SeckillCoupon` |
| `dto` / `vo` | 入参校验对象 / 出参对象 | `RegisterRequest`、`CreateActivityRequest`、`ActivityVO` |
| `security` | JWT 生成解析、登录上下文、拦截器 | `JwtUtil`、`JwtAuthInterceptor`、`AdminRoleInterceptor` |
| `common` | 统一响应、错误码、异常处理、活动状态 | `Result`、`ErrorCode`、`GlobalExceptionHandler` |
| `config` | Web、MyBatis-Plus、Jackson、OpenAPI、缓存配置、健康检查 | `WebMvcConfig`、`RedisPingHealthIndicator` |
| `util` | Redis Key 统一命名 | `RedisKeys` |

### 2.3 技术选型决策

| 决策 | 选择 | 原因 | 代价 / 后续 |
| --- | --- | --- | --- |
| 运行基线 | Java 17 + Spring Boot 3.2.5 | LTS、Jakarta 命名空间、Knife4j 4.5.0 对应 springdoc 2.3.0 和 Boot 3.2.x | 升级 Boot 需回归 Knife4j 版本 |
| ORM | MyBatis-Plus 3.5.5 | 简单 CRUD 省样板代码；发布 CAS 用 `@Update` 显式 SQL | 复杂查询需转 XML 或 Wrapper |
| 密码哈希 | `spring-security-crypto` 的 BCrypt | 不引入 Security 过滤器链，鉴权逻辑由拦截器显式控制、便于讲解 | 后续如接入 OAuth2/方法级安全需再评估 |
| JWT | jjwt 0.11.5，HS256 | 对称密钥简单，适合单体；显式校验 issuer、过期时间 | 无法主动吊销；多服务场景需非对称密钥 |
| 缓存 | Spring Data Redis + StringRedisTemplate | 直接控制 Key 结构、TTL 与 Lua（Day 2） | 需要自己管理序列化与 Key 命名 |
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

- `RegisterRequest` 的角色字段不存在：即使请求体附加 `role=ADMIN` 也会被忽略，服务层固定写 `USER`。
- 用户名先查重，再由数据库唯一索引 `uk_user_username` 兜底并发注册；捕获 `DuplicateKeyException` 转换为 `4090`。
- 登录时用户名不存在与密码错误使用同一提示，避免账号枚举。
- Token 载荷包含 `sub`（用户 ID）、`username`、`role`、`iss`、`iat`、`exp`；`JwtUtil` 构造时校验密钥至少 32 字节，配置不合法会启动失败。
- `JwtAuthInterceptor` 注册在 `/api/v1/**`，显式排除注册、登录、活动列表/详情；`AdminRoleInterceptor` 只拦截 `/api/v1/admin/**`，且必须排在 JWT 拦截器之后。
- `UserContext` 用 `ThreadLocal` 保存当前用户，`preHandle` 先清空、`afterCompletion` 再清理，避免线程复用串号；当前未使用异步请求，后续接入 `@Async` 时需要注意上下文传播。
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

1. **Cache Aside（旁路缓存）**：读时先查缓存，未命中查库并回填；写时发布操作主动删除缓存。后续新增活动编辑接口时也按“先更新数据库，再删除缓存”处理。
2. **空值缓存防穿透**：不存在或草稿活动的查询回填 60 秒空值标记，避免同一非法 ID 反复打到数据库。发布时同时删除空值缓存，保证发布后不会继续返回 404。
3. **随机 TTL 防雪崩**：基础 10 分钟叠加 0–120 秒随机抖动，避免一批活动缓存同时过期。
4. **Redis 降级**：读缓存抛出运行时异常时，记录警告并回源数据库；写缓存失败不影响本次响应。`BizException`（例如命中空值缓存）不会被当成缓存故障吞掉。
5. **列表不缓存**：活动列表有分页参数且需要排序，缓存收益有限、失效复杂；当前数据量小，通过 `(status, start_time)` 索引查询即可。
6. **库存快照与实时值分离**：详情 JSON 中缓存了数据库库存快照，但每次响应都用 `seckill:stock:{id}` 的实时值覆盖 `availableStock`。这样详情缓存不必因每次扣库存而失效；Day 2 的 Lua 扣减只改 Redis 库存，详情页能自然看到实时变化。
7. **损坏缓存自愈**：反序列化失败时删除损坏 Key，按缓存未命中处理，避免脏 JSON 永久阻断请求。
8. **一致性边界**：缓存与数据库是最终一致。发布时删除缓存，若删除后到回填前有并发读，可能短暂回填旧数据；由于草稿本来不可见且发布后数据库已提交，当前场景风险主要在其他写操作上（Day 1 没有编辑接口），后续写接口需要更严谨的延迟双删/版本号策略。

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

- **CAS 防重复发布**：`UPDATE ... WHERE status = 0` 依赖数据库行锁和条件更新，并发请求只有一个能成功；更新的行数 0 表示活动状态已被改变，直接返回 `4090`。
- **先提交数据库状态，再预热 Redis**：避免在数据库事务中持锁访问 Redis，也避免“Redis 已写但数据库回滚”造成幽灵库存。
- **补偿回滚状态**：Redis 预热失败时把状态从 1 改回 0；`WHERE status=1` 保证不会误伤其他并发操作的结果。
- **库存 TTL**：`max(活动结束时间 - 当前时间 + 1 天, 60 秒)`。活动结束后仍保留一段时间，便于对账和复盘；至少 60 秒避免极短活动刚写入即过期。
- **发布时初始化已参与用户集合**：删除 `seckill:users:{id}`，防止同一活动 ID 复用（数据重置/测试）时携带历史用户记录。

已知一致性缺口（必须如实理解）：

1. 数据库与 Redis 没有分布式事务，进程若在数据库提交后、Redis 写入完成前崩溃，会留下 `status=1` 但 `seckill:stock:{id}` 缺失的状态；此时详情会退回展示数据库库存快照，公开展示正常，但 Day 2 的下单预热依赖 Redis 库存。需要在后续加入启动/定时对账，检查已发布活动是否存在库存 Key。
2. Redis 命令超时并不代表服务端未执行：可能出现客户端认为写入失败而补偿回滚数据库，Redis 实际已写入库存。重新发布时会覆盖 `seckill:stock:{id}`，但残留 Key 在草稿状态期间不会被业务读取。
3. 补偿本身可能失败（数据库不可用/行数不为 1），代码会记录 error 日志并提示人工检查，不做无限重试。
4. 当前方案适合 Day 1 的低频管理端发布；更严格的可靠性需要本地消息表（Outbox）、可靠重试任务或对账补偿，这些作为后续迭代项，不把未实现的东西包装成“已解决”。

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
    t_activity ||--|| t_seckill_coupon : "逻辑 1:1"
```

说明：

- 表之间没有物理外键；关联关系由业务事务、`uk_coupon_activity` 唯一索引与代码查询保证。这样便于后续分库分表和测试数据准备。
- `t_seckill_coupon` 的 `CHECK (total_stock >= 0 AND available_stock >= 0 AND available_stock <= total_stock)` 需要 MySQL 8.0.16+；这是库存非负的最后一道防线。
- `t_user.role` 为字符串 `USER` / `ADMIN`；`status` 1 正常、0 禁用。
- `t_activity.status`：0 草稿、1 已发布、2 已结束；Day 1 只有 0→1 的发布流转，2 为后续结束任务预留。
- 管理员种子通过 `INSERT IGNORE` 写入，`db/init.sql` 可重复执行且不删除已有数据。
- 时间字段为 `DATETIME`，JVM/Jackson/MySQL 时区统一为 `Asia/Shanghai`。

初始化方式与字段定义见 [db/init.sql](../db/init.sql)。

## 5. Redis Key 设计

统一由 `RedisKeys` 生成，避免模块间拼写不一致：

| Key 模板 | 结构 | TTL | 状态 | 用途 |
| --- | --- | --- | --- | --- |
| `seckill:activity:{activityId}` | String（ActivityVO JSON） | 10 分钟 + 0~120 秒抖动 | Day 1 使用 | 活动详情缓存 |
| `seckill:null:activity:{activityId}` | String `"1"` | 60 秒 | Day 1 使用 | 空值缓存，防穿透 |
| `seckill:stock:{activityId}` | String（整数） | 活动结束 + 1 天，最少 60 秒 | Day 1 使用（发布时写入，详情读取） | 实时库存 |
| `seckill:users:{activityId}` | Set | 无（发布时清理） | Day 1 预留，Day 2 使用 | 已参与用户，一人一单 |
| `seckill:order:{activityId}:{userId}` | String | Day 2 设计 | 预留 | 用户资格/订单映射，幂等键 |
| `seckill:compensate:{orderNo}` | String | 短期 | 预留 | 回滚补偿幂等键 |

- **命名空间**：统一 `seckill:` 前缀，按业务实体分二级前缀，便于 `SCAN` 排查与后续隔离。
- **不让业务直接操作字符串 Key**：所有 Key 都通过 `RedisKeys` 静态方法生成。
- **过期策略**：活动缓存和库存都有 TTL，不依赖手动清理兜底；空值缓存短 TTL，降低新活动发布后的 404 窗口。
- **Day 2 预扣方案预留**：库存 Key 的值设计为可直接被 Lua `GET/DECR` 操作的数字字符串；用户集合和下单映射 Key 已在 `RedisKeys` 中定义，但 Day 1 不写入（除发布时清理外）。

## 6. 一致性与故障处理

| 场景 | 当前行为 | 说明 / 后续 |
| --- | --- | --- |
| 并发注册同名用户 | 先查重；数据库唯一索引兜底，捕获后返回 `4090` | 查重与插入之间仍有竞态，唯一索引是最终保证 |
| 并发发布同一活动 | CAS 条件更新只有一个成功，其余返回 `4090` | 失败方不会执行 Redis 预热 |
| Redis 预热失败 | 尝试把状态从 1 改回 0，返回 `5000` | 极端崩溃/补偿失败窗口存在，需对账；见 3.4 |
| Redis 读故障 | 活动详情降级查数据库；库存读取异常时展示数据库快照 | Day 2 抢购链路不能依赖这种降级，需单独设计 |
| Redis 中缓存 JSON 损坏 | 删除缓存并按未命中回源 | 自愈，不影响接口成功 |
| 请求体字段类型/日期格式错误 | `HttpMessageNotReadableException` → `4001` | 不向前端暴露 Jackson 细节 |
| 未知 ID 与草稿活动详情 | 统一返回 `4040`“活动不存在”，写空值缓存 | 避免暴露草稿存在性；发布时清理空值缓存 |
| 未捕获异常 | 全局处理返回 `5000`，服务端记录 error 日志 | 不把堆栈/SQL 返回给客户端 |
| 过期或签名不合法 Token | 拦截器直接写统一 JSON，`4010` | HTTP 200 约定对拦截器同样生效 |

## 7. 安全设计

- **密码**：BCrypt 哈希存储；注册响应、登录响应、当前用户响应均不包含密码字段；登录失败统一提示。
- **JWT**：HS256；密钥通过 `JWT_SECRET` 注入并强制 ≥ 32 字节；解析时校验签名、签发方和有效期。Token 过期与无效分别给出可读提示，但不暴露签名字节等信息。
- **授权**：管理端接口在 JWT 认证之后再做 `ADMIN` 角色校验；角色来自 Token 声明，且登录时写入的是数据库当前角色。
- **输入校验**：DTO 上使用 Jakarta Validation；服务层再补充跨字段规则（时间先后、结束时间晚于当前、库存 > 0 等）。
- **SQL 注入**：使用 MyBatis-Plus 参数绑定与 `#{}` 占位；`ActivityMapper` 的 CAS SQL 使用 `@Param` 绑定 ID。
- **错误信息**：统一异常处理不返回 SQL、堆栈和内部异常文本。
- **当前不足**：无 Token 吊销/退出登录；JWT 无刷新机制；未配置 CORS；Knife4j 与 Actuator 默认无认证。仅建议在本地/内网开发环境直接暴露；生产部署时需通过网关或配置关闭/保护文档与健康详情。

## 8. 可观测性

- Actuator 暴露 `health` 与 `info`；`management.endpoint.health.show-details=always` 便于本地排查。
- 自定义 `RedisPingHealthIndicator` 替代 Boot 自动配置的 Redis 健康检查：
  - Bean 名与自动配置的 `redisHealthIndicator` 相同，Boot 3.2.5 的 `RedisHealthContributorAutoConfiguration` 在已有同名 Bean 时退让。
  - 只发送 `PING`，避免解析 Windows 旧版 Redis（如 5.0.14.1）INFO 输出中带反斜杠的路径时，因 Properties 转义规则抛出 `Malformed \uxxxx encoding` 而把健康状态误判为 DOWN。
- 关键业务日志：创建活动、发布成功（含 activityId、stock、TTL）、Redis 预热失败与补偿结果、未处理异常。
- 当前未接入 Prometheus 指标与链路追踪；Day 6 压测时再补充 QPS、P95/P99、错误率等观测。

## 9. 测试策略

| 层级 | 工具 | 覆盖内容 |
| --- | --- | --- |
| 单元测试 | JUnit 5 + Mockito | JWT 生成/解析/过期/篡改/密钥长度；注册、登录、当前用户服务的成功与异常分支；Redis 健康检查 |
| 端到端冒烟 | `scripts/day1-smoke-test.py` | 真实 HTTP 调用 + Redis 协议检查：注册、登录、权限、活动创建/发布、缓存与库存 Key、错误码 |
| 手工/文档 | Knife4j、curl 示例 | 接口字段与示例的可读性、可调试性 |

自动化测试不依赖 Spring 上下文和外部数据库，便于快速回归；真正的数据库和 Redis 行为由冒烟脚本验证。并发发布、Redis 故障与补偿路径目前主要依赖代码审查与手工演练，尚未自动化，后续可以配合 Testcontainers 补充集成测试。

## 10. 演进方向

1. **Day 2 秒杀主链路**：使用 Redis + Lua 原子完成“校验库存、校验一人一单、预扣库存、写入 userId→订单映射”；数据库侧保留 `available_stock >= 1` 的 CAS 扣减与 CHECK 约束作为兜底。具体脚本与表结构在 Day 2 实现，不在本文档中伪装为已完成。
2. **Day 3 异步下单**：引入 RabbitMQ，把订单创建异步化；设计消费幂等、失败重试与死信队列；必要时用本地消息表保证“扣库存成功但消息发送失败”的可补偿性。
3. **Day 4 关单与支付**：延迟队列（TTL + DLX 或插件）+ 定时任务兜底，超时关单并回补库存；注意回补的幂等性。
4. **Day 5 对账**：核对 Redis 库存、数据库库存、有效订单数量；提供修复任务与运营接口。
5. **Day 6 压测**：JMeter/wrk 压测抢购接口，观察 QPS、P95/P99、错误率、超卖与少卖；根据瓶颈做连接池、日志级别、Lua 脚本和缓存优化。
6. **Day 7 交付**：部署文档、架构图、项目复盘、简历与面试追问准备。

## 11. 面试可讲的三个设计点

1. **缓存三问**：详情接口用 Cache Aside + 空值缓存（防穿透）+ 随机 TTL（防雪崩），并考虑 Redis 故障降级；库存实时值单独放 `seckill:stock:{id}`，避免每次扣库存去删活动详情缓存。
2. **发布状态与 Redis 预热**：用 CAS 防并发重复发布；数据库提交后再写 Redis，失败回滚状态并明确非原子风险，不夸大成“强一致”。
3. **分层和边界**：Day 1 用单体 + 清晰分层，先保证业务规则和可验证性；Day 2 再引入 Lua 和消息队列解决并发与异步，架构随问题演进，而不是一开始堆组件。
