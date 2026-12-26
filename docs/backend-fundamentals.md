# 后端基础知识：从概念到 seckill 项目

> 这份文档写给“刚开始准备后端实习”的自己。目标不是背完八股，而是建立一张能持续往里挂知识点的地图。
> 项目专项讲解见 [learning-guide.md](learning-guide.md)，面试表达见 [resume-project.md](resume-project.md)，架构与边界见 [architecture.md](architecture.md)。

## 0. 怎么用这份文档

- 第一遍先读第 1–4 章：知道一次 HTTP 请求是怎样走完后端、Spring 各层分别做什么。
- 第二遍读第 5–8 章：数据库、Redis、MQ 是本项目面试最常被追问的三块。
- 第三遍读第 9–14 章：并发、安全、观测、测试、工程化、性能，这些决定你能不能从“会写 CRUD”进阶到“能对线上系统负责”。
- 每读完一章，回到 seckill 仓库指出对应代码；不能落地的概念不算真正掌握。
- 文末有“概念 → 项目文件”速查表和学习路线，可以直接当复习清单。

## 1. 先看懂一个后端系统在做什么

一个后端服务通常做四件事：

1. **接收请求**：解析 HTTP 请求，确定是谁在调用、要做什么。
2. **执行规则**：鉴权、参数校验、业务计算、状态判断。
3. **读写状态**：把数据存到数据库、缓存或消息队列。
4. **返回结果**：成功数据、错误信息、追踪 ID；后台还可以继续异步处理。

在 seckill 项目里，一次抢购请求大致经过：

```text
客户端
  → Tomcat / DispatcherServlet
  → TraceIdFilter（写入 traceId、MDC、响应头）
  → JWT 拦截器（登录校验）
  → Controller（接收参数、@Validated 校验）
  → SeckillService（限流、活动校验、订单编排）
  → Redis + Lua（原子预扣）
  → RabbitMQ（异步下单消息）
  → 返回 QUEUED
```

随后消费者异步完成 MySQL 落库。用户在另一条查询请求里看到 `QUEUED`、`PENDING`、`PAID` 或 `CLOSED`。

**读代码时一直问三个问题**（学习手册里也反复提到）：

1. 谁触发？HTTP、定时任务、消息消费者，还是事务提交后的回调？
2. 改了哪些状态？MySQL 哪张表、Redis 哪个 key、发了什么消息？
3. 失败了怎么办？回滚、重试、补偿、进死信队列，还是交给兜底任务？

## 2. Java 基础

### 2.1 JDK、JVM 与构建

- **JDK**：Java 开发工具包，包含编译器和运行时；**JVM** 是执行字节码的虚拟机；**JRE** 只包含运行环境。
- Java 源代码 `.java` 编译成 `.class` 字节码，由 JVM 加载执行。
- 本项目使用 **Java 17**、Spring Boot 的嵌入 Tomcat 和 Maven（仓库带 Maven Wrapper，不要求本机预装 Maven）。
- Maven 管理三件事：依赖（`pom.xml`）、编译打包（`target/`）、测试生命周期（`test → package → verify`）。
- 常用命令：`mvnw test` 跑测试，`mvnw clean package` 清理并重新打包，产物是 `target/seckill-system.jar`。

### 2.2 面向对象与常用语法

- **类与对象**：类是模板，对象是实例。`new` 在堆上创建对象。
- **封装、继承、多态**：用接口约束行为，用实现类提供细节。项目里 `OrderMessageProducer`、`SeckillService` 等都通过构造器注入依赖。
- **引用传递的错觉**：Java 的参数传递只有值传递。传对象时，传的是引用的副本，所以方法内部能修改对象内容，但不能让调用方的那份变量指向新对象。
- **String 不可变**：拼接字符串大量循环时用 `StringBuilder`；判断内容相等用 `equals` 而不是 `==`。
- **重写 `equals` 时通常要同时重写 `hashCode`**，否则对象放进 `HashMap`/`HashSet` 会出问题。
- **泛型**：`Result<T>`、`List<Order>` 在编译期约束类型，减少强转。
- **枚举**：项目里的 `OrderStatus`、`UserCouponStatus`、`ErrorCode` 都是枚举，状态值集中管理，避免魔法数字散落。
- **异常**：`Exception` 分受检异常与运行时异常（`RuntimeException`）。业务异常项目里统一用 `BizException`，由全局异常处理器转成统一响应。
- **Stream/Lambda**：用于集合转换、过滤；项目里用于消息列表、日期处理等。不要为了“函数式”把简单循环写难读。
- **注解**：注解本身只是元数据，要有框架或编译器解析它才有效，例如 `@RestController` 让 Spring 注册 Controller。
- **日期时间**：使用 `java.time`（`LocalDateTime`、`Duration`、`Instant`），不要用老的 `Date`/`SimpleDateFormat` 做并发共享。

### 2.3 集合与线程安全

- 常用集合：`ArrayList`（有序、可重复）、`HashMap`（键值对）、`HashSet`、`LinkedList`、`ArrayDeque`。
- `HashMap` 不是线程安全的；并发读写下可能结构损坏或丢数据。并发场景考虑 `ConcurrentHashMap` 或加锁设计。
- 线程安全的三类手段：
  1. 不可变（如 `String`、`final` 字段）；
  2. 互斥（`synchronized`、`ReentrantLock`）；
  3. 原子/CAS（`AtomicInteger`、`LongAdder`）。
- **Java 内存模型**：`volatile` 保证可见性和部分有序性但不保证复合操作原子性；`synchronized` 同时保证可见性与原子性。
- **线程池**：避免每次请求创建线程。核心参数是核心线程数、最大线程数、队列、拒绝策略；本项目 Web 请求线程由 Tomcat 管理，MQ 消费者并发由 Rabbit 容器管理。
- **重要边界**：Java 锁只在单个 JVM 内有效。即使单机同步方法能防止重复，部署多实例后仍会失效；因此分布式场景要靠 Redis 原子脚本、数据库约束/CAS 等外部一致性手段。本项目的库存预扣没有用分布式锁，而是用 Redis Lua + MySQL 约束兜底。

### 2.4 异常与日志

- 不要吞异常。捕获后要么处理，要么补充上下文再抛出；不要 `catch (Exception e) {}`。
- 日志用 SLF4J 门面，例如 `log.info("订单创建成功，orderNo={}", orderNo)`，不要用字符串拼接。
- 日志级别：`ERROR`（需要人处理）、`WARN`（异常但有降级/重试）、`INFO`（关键状态变化）、`DEBUG`（排查细节）。
- 高并发路径避免刷屏日志；项目里把日志级别调回 `info`，并在日志格式里统一带 `traceId`。

## 3. Spring Boot 与分层架构

### 3.1 IoC 与依赖注入

**控制反转（IoC）**：对象的创建和依赖装配交给 Spring 容器，而不是自己 `new`。**依赖注入（DI）**：容器把依赖通过构造器、字段或 setter 注入进来。

本项目统一用**构造器注入**（Lombok `@RequiredArgsConstructor` 可自动生成构造器），优点：

- 依赖关系显式，类更好测试；
- 字段可以是 `final`，避免被随意替换；
- 依赖缺失在启动时就暴露，而不是运行到一半才空指针。

常见 stereotype 注解：

| 注解 | 含义 |
| --- | --- |
| `@RestController` | Controller + 自动把返回值序列化成 JSON |
| `@Service` | 业务层组件 |
| `@Mapper`（MyBatis） | 映射接口，由 MyBatis 生成代理实现 |
| `@Configuration` + `@Bean` | 显式声明配置类与 Bean |
| `@Component` | 通用 Bean（如 `TraceIdFilter`、`RedisPingHealthIndicator`） |
| `@ConfigurationProperties` | 把 `seckill.*` 配置绑定到对象 |

### 3.2 分层与调用方向

典型分层：

```text
Controller  → Service → Mapper → Database
     ↓          ↓
    DTO/VO    领域规则
```

- **Controller**：协议层。解析请求参数、触发校验、调用 Service、包装 `Result`。不写复杂业务规则。
- **Service**：业务层。编排事务、缓存、MQ、补偿规则；一个业务动作可能跨多个存储。
- **Mapper/Repository**：数据访问层。只做 SQL/数据库访问，不判断业务。
- **Entity**：数据库行映射；**DTO**：请求体；**VO**：返回给前端的视图对象。不要直接把 Entity 暴露给前端（字段、敏感信息和契约都不受控）。
- **配置类**：Spring、Jackson、Redis、Rabbit、MyBatis-Plus、Knife4j 的装配。

一层的职责越清楚，测试越容易：Controller 测试参数和错误码，Service 用 Mockito 隔离依赖测分支，Mapper 用集成环境/验收脚本测 SQL。

### 3.3 一次 HTTP 请求在 Spring 中的路径

1. **Servlet 容器**（Tomcat）接收 TCP/HTTP 请求。
2. **Filter 链**：本项目 `TraceIdFilter` 在这里执行，写入请求 traceId、MDC 和响应头。
3. **DispatcherServlet**：根据 URL 与 HTTP 方法找到 Controller 方法。
4. **HandlerInterceptor**：JWT 拦截器、管理员角色拦截器在 Controller 前执行。
5. **参数解析与校验**：JSON → DTO、路径/查询参数 → 方法参数；`@Valid`/`@Validated` 校验失败抛出异常。
6. **Controller → Service**：业务逻辑与事务。
7. **返回序列化**：对象转 JSON，写入响应。
8. **异常处理**：任意层抛出的异常由 `@RestControllerAdvice` 统一转换；Filter 内写出的异常也要保证响应格式一致。

**Filter、Interceptor、AOP 的区别**：

| 机制 | 作用范围 | 典型用途 |
| --- | --- | --- |
| Filter | Servlet 容器层，最外层 | 编码、traceId、CORS、耗时统计 |
| Interceptor | Spring MVC 层，Controller 前后 | 登录、角色、权限、请求日志 |
| AOP | Bean 方法调用前后 | 事务、通用计时、审计 |

### 3.4 配置与自动配置

- `application.yml` 配置端口、数据源、Redis、Rabbit、MyBatis-Plus、Knife4j、Actuator、`seckill.*` 业务参数。
- 环境变量覆盖默认值：例如 `DB_URL`、`REDIS_HOST`、`ORDER_PAY_TIMEOUT`。这使同一份 jar 能运行在不同环境。
- Spring Boot 的自动配置会根据 classpath 和配置决定是否创建 Bean；自定义 Bean 可覆盖默认自动配置（本项目 `redisHealthIndicator` 用来替代会被 Redis INFO 异常影响的默认 Redis 健康指示器）。
- Profile 本来用于区分 dev/test/prod；本项目默认本地配置，生产需要再加 profile 与密钥管理。

### 3.5 参数校验

- 请求 DTO 上加 Jakarta Validation 注解：`@NotBlank`、`@NotNull`、`@Size`、`@Min`、`@DecimalMin`、`@Digits`。
- Controller 方法加 `@Valid`（请求体）或 `@Validated`（方法参数约束，如 `@Min(1) @Max(50)`）。
- 校验失败由 `GlobalExceptionHandler` 统一转为业务响应 `code=4001`。这保证错误格式一致，也避免业务代码被重复的 if 判空淹没。
- 校验只解决“格式/范围”问题；“活动是否已结束”“库存是否足够”这类规则属于业务校验。

### 3.6 统一响应与全局异常

- 统一响应 `Result{code, message, data, timestamp, traceId}`。
- HTTP 状态码在本项目里统一为 200，由业务 `code` 区分成败。这是一种接口风格取舍；它的好处是网关/前端只需解析业务码，缺点是失去 HTTP 状态码的语义，生产项目要与团队约定统一。
- `@RestControllerAdvice` 集中处理异常：业务异常 `BizException`、校验异常、绑定异常、JSON 解析异常、媒体类型异常、唯一键冲突、未知异常等。
- 未知异常不能把堆栈/SQL 细节返回给客户端；应记录带 traceId 的完整日志，对客户端只返回通用错误。
- 本项目的拦截器自己写出 JSON 错误响应，因此 `Result` 的 traceId 由 `TraceContext` 从 MDC 读取，保证 Filter → 拦截器/Controller/异常处理全链路一致。

### 3.7 事务

- `@Transactional` 通过 AOP 代理开启事务：方法正常返回提交，抛出 `RuntimeException`（含 `BizException`）回滚。受检异常默认不回滚，需显式配置 `rollbackFor`。
- **自调用陷阱**：同类内部直接调用带 `@Transactional` 的方法不会经过代理，事务不生效。
- **传播行为**：`REQUIRED`（默认，加入现有事务或新建）、`REQUIRES_NEW`、`NESTED` 等；本项目主要是 REQUIRED 和编程式 `TransactionTemplate`。
- **只读与超时**：查询可设置 `readOnly`，但不要为了加注解而加；锁等待和业务执行时间要有意识。
- **事务边界要小**：事务内不做 HTTP 调用、MQ 长等待、耗时缓存操作；项目在事务提交后才做 Redis 回补、发送延迟消息，避免“数据库回滚了但外部副作用已发生”。
- **afterCommit**：`@TransactionalEventListener(phase = AFTER_COMMIT)` 在事务成功提交后执行；这是本项目关单延迟消息的触发点。若在事务内直接发 MQ，事务回滚会导致消息已经发出；若提交后再发失败，则用兜底扫描补偿。
- **编程式事务**：`TransactionTemplate` 用于“发布活动”等需要精确控制边界的场景；相比注解，边界更显式，也更容易在单元测试中替换事务管理器。

### 3.8 Spring 的常见面试点（结合项目）

- `@Autowired` 字段注入 vs 构造器注入：后者推荐。
- Bean 生命周期：实例化 → 属性注入 → Aware 回调 → BeanPostProcessor 前置 → 初始化 → 后置 → 使用 → 销毁。
- Bean 作用域：默认 singleton；请求作用域很少用于业务 Service。
- AOP 代理类型：JDK 动态代理（接口）或 CGLIB（类）。
- Circular dependency：构造器循环依赖会直接失败，应该通过分层/抽接口解决，而不是靠 `@Lazy` 掩盖。
- `@Transactional` 失效场景：自调用、private 方法、异常被吞、非托管对象、传播行为设置错误。
- 配置优先级：命令行 > 环境变量 > 配置文件，具体按 Spring Boot 的外部化配置顺序。

## 4. HTTP、REST 与 JSON

### 4.1 HTTP 请求的组成

- 方法：GET（查询）、POST（创建/动作）、PUT（整体更新）、PATCH（局部更新）、DELETE（删除）。
- URL：协议、主机、端口、路径、查询串（`?page=1&size=10`）。
- Header：`Content-Type`、`Authorization`、`X-Trace-Id` 等。
- Body：JSON 请求体、表单等。
- 状态码：200 成功、201 创建、204 无内容、400 参数错误、401 未认证、403 无权限、404 不存在、409 冲突、429 限流、500 服务器错误。

**注意**：HTTP 方法与状态码应当是协议语义；但业务错误和限流既可以用 HTTP 状态码表达，也可以统一 HTTP 200 + 业务 `code`。本项目选择后者，必须在接口文档中说清楚，不能让调用方猜。

### 4.2 幂等性

幂等 = 同一操作执行一次或多次，最终效果相同。生活中“按一次电梯按钮”和“按十次”效果一样。

- GET、PUT、DELETE 通常应设计为幂等，POST 往往不幂等。
- 秒杀重复请求返回同一个订单号；支付重复调用不重复发券；这是业务幂等。
- 消息重投也需要幂等：消费者先按订单号查是否已处理。
- 幂等键/唯一约束是比“前端按钮防抖”更可靠的手段。

### 4.3 请求参数校验与错误响应

本项目典型错误码：

| 业务码 | 含义 | 例子 |
| --- | --- | --- |
| `0` | 成功 | 抢购成功、查询成功 |
| `4001` | 参数/校验错误 | 页码 0、标题为空、JSON 畸形 |
| `4010` | 未登录/Token 无效 | 无 Authorization 访问受保护接口 |
| `4030` | 无权限 | 普通用户访问管理端 |
| `4040` | 资源不存在/不可见 | 活动不存在、草稿活动详情、别人的订单 |
| `4090` | 冲突/状态冲突 | 重复发布、已发布活动修改时间 |
| `4290` | 请求过于频繁 | 超出用户限流窗口 |
| `5000` | 系统错误/降级 | Redis 不可用、发布缓存失败、库存未预热 |
| `6001`/`6002`/`6003`/`6004` | 业务状态错误 | 未开始/已结束/售罄/订单状态不允许 |

统一响应示例：

```json
{
  "code": 0,
  "message": "success",
  "data": {"orderNo": "S20261225150000000000001", "status": "QUEUED"},
  "timestamp": 1766646000000,
  "traceId": "7f3c1a9b2d4e6f8a0b1c2d3e4f5a6b7c"
}
```

### 4.4 DTO、VO 与时间

- **DTO** 是请求契约，只放允许客户端提交的字段；不要让客户端传库存、状态、角色等敏感字段。
- **VO** 是响应契约，不直接返回 Entity（避免泄露密码哈希、内部时间戳、数据库结构）。
- 时间统一 `yyyy-MM-dd HH:mm:ss`，明确时区（`Asia/Shanghai`）；跨时区系统建议用 `Instant`/UTC 存储与传输。
- JSON 字段增加/删除要考虑兼容性；移动端旧版本可能仍在调用。

### 4.5 分页

- 参数 `page`（从 1 开始）与 `size`（项目限制 1–50）。
- 翻页查询原则：先排序（如 `start_time DESC, id DESC`），再 `LIMIT offset, size`；深分页（offset 很大）会成为性能问题，生产常用游标分页或按 ID 范围扫描。
- 返回 `PageResult{records,total,page,size,pages}`；总数查询与数据查询在大表上可能不一致，需要接受或使用同一快照/事务。

## 5. 数据库基础（MySQL）

### 5.1 表与键

- **主键（PRIMARY KEY）**：唯一标识一行，InnoDB 聚簇索引，通常用自增 BIGINT。
- **唯一索引（UNIQUE）**：保证列/组合唯一，允许 NULL（取决于数据库实现）；本项目 `uk_user_activity`（秒杀资格）、`t_order.order_no`、`t_user_coupon.order_no` 都是幂等/防重的最后防线。
- **普通索引**：加速 WHERE/ORDER BY/JOIN；不是索引越多越好，写操作要维护索引且占空间。
- **组合索引最左前缀**：`(user_id, activity_id)` 同时支持按 `user_id` 查询和两者联合查询，但不支持仅按 `activity_id` 查询。
- **CHECK 约束**：MySQL 8.0 会真正执行；本项目库存有 `available_stock >= 0`、`available_stock <= total_stock` 等约束。

### 5.2 SQL 执行与索引

- `EXPLAIN` 查看执行计划：`type`（const/ref/range/index/ALL）、`key`、`rows`、`Extra`（Using index、Using filesort 等）。
- 避免在索引列上做函数/隐式转换；注意字符集与类型匹配。
- `LIKE '%abc'` 无法使用普通索引；深分页可用“游标/延迟关联”。
- 统计与列表查询分清：管理端统计允许扫描/聚合，用户高频接口要走索引且避免 N+1。
- **N+1 问题**：查出 100 个活动后逐个查优惠券会变成 1+100 条 SQL；本项目活动列表批量加载优惠券，避免 N+1。

### 5.3 事务与隔离级别

- **ACID**：原子性（Atomicity）、一致性（Consistency）、隔离性（Isolation）、持久性（Durability）。
- MySQL InnoDB 默认隔离级别通常是 **REPEATABLE READ**。项目没有在配置中显式改隔离级别，理解时以数据库默认与 InnoDB 行锁行为为准。
- 典型并发异常：
  - 脏读：读到别人未提交数据。
  - 不可重复读：同一事务两次读同一行结果不同。
  - 幻读：同一范围查询两次行数不同。
  - 丢失更新：两个事务读同一值、各自写回，后写覆盖前写。本项目 Day 4 的“管理端编辑覆盖库存”就是这类问题。
- **悲观锁**：`SELECT ... FOR UPDATE` 锁住相关行直到事务提交；本项目支付使用行锁串行化支付/关单。
- **乐观锁/CAS**：不在读时加锁，更新时用条件保证状态未变化：`UPDATE ... SET status=1 WHERE order_no=? AND status=0`。影响行数 0 表示竞争失败/状态不符；关单、支付、库存扣减都使用这种思想。
- **关键**：CAS 更新要检查影响行数；不能只看 SQL 报错与否。
- `SELECT FOR UPDATE` 必须走索引，否则可能锁住范围过大甚至扫表；支付用唯一索引 `order_no` 查询。

### 5.4 时间精度

本项目 Day 3 的真实坑：Java 的 `LocalDateTime` 带纳秒，写入 MySQL 默认 `DATETIME`（秒精度）会被四舍五入。`expire_at` 被进位后，延迟消息在真实到期前几毫秒到达，CAS 条件不满足，消费者把“无需关单”当成成功 ACK，最终等兜底扫描多等约 12 秒。修复是把订单时间字段改为 `DATETIME(6)`（微秒精度），并为旧库准备了幂等 `ALTER TABLE`。

**数据库层面没有“小事”**：时间精度、字符集、时区、索引、锁范围都会变成线上行为。

### 5.5 连接池与持久层

- 连接池（HikariCP）复用 TCP 连接，避免每次 SQL 重建连接；池耗尽时请求会等待/超时。
- 项目默认连接池参数在 `application.yml` 中配置；压测时要关注连接池大小与数据库 max_connections。
- MyBatis-Plus 提供单表 CRUD、条件构造器；复杂/关键 SQL 用注解或 XML 明确写出，便于评审。项目里的库存 CAS、订单状态 CAS、兜底扫描都是显式 SQL。
- 参数绑定用 `#{}`（PreparedStatement 占位符），避免 `${}` 拼接造成 SQL 注入。
- 禁止在日志里打印密码/Token；关键 SQL 失败日志要带业务标识（orderNo/activityId/traceId）。

## 6. Redis 与缓存

### 6.1 Redis 是什么

- 内存键值数据库，数据可设置过期时间；常用于缓存、分布式计数、排行榜、锁、去重和幂等辅助。
- 常用数据结构：
  - String：简单值、计数器；本项目库存、订单号映射、排队快照；
  - Set：去重集合；本项目 `seckill:users:{activityId}`（已抢用户资格）；
  - ZSet：带分数有序集合；本项目限流窗口（分数为请求时间）；
  - Hash/List：本项目未重点使用，但要了解。
- Redis 命令执行在主线程按顺序执行（Redis 6+ 的网络 I/O 可以多线程，但单条命令/脚本执行仍是串行语义）。这是 Lua 原子性的基础。
- 过期键由惰性删除 + 定期采样删除结合；CPU/内存紧张时过期键可能延迟清理，所以“TTL 到了立刻物理删除”不能作为强一致保证。

### 6.2 缓存模式

**Cache Aside（旁路缓存）**：

- 读：先读缓存；未命中查数据库，再把结果写缓存。
- 写：先更新数据库，再删除缓存（下一次读自动回填）。
- 为什么一般删缓存而不是更新缓存：更新缓存可能写旧值、并发覆盖、浪费一次写；删除后由读路径回填更简单。

**缓存三大问题**：

| 问题 | 含义 | 常用对策 | 本项目 |
| --- | --- | --- | --- |
| 穿透 | 查询根本不存在的数据，每次都打 DB | 空值缓存、布隆过滤器 | 不存在/草稿活动缓存 60 秒空值 |
| 击穿 | 热点 key 过期瞬间大量请求打 DB | 互斥重建、逻辑过期、热点永不过期 | 随机 TTL 降低同时过期概率；未实现单飞互斥 |
| 雪崩 | 大量 key 同时过期或 Redis 故障 | 随机 TTL、降级、多级缓存 | 随机 TTL 0–120 秒；读缓存异常降级查 DB |

**缓存与数据库一致性**：

- 简单方案是“写数据库后删缓存”，但仍有一致性窗口：读请求可能恰好在删除前读到旧值并回填；极端情况需延迟双删、版本号或订阅 binlog。
- 不能简单说“删缓存就强一致”；本项目将它定义为最终一致，并记录已知边界。
- **缓存删除失败**要返回错误并让调用方重试，不能假装成功；本项目 Day 4 更新活动时删除失败返回 `5000`。

### 6.3 Lua、原子性与限流

- 多条 Redis 命令之间可能穿插其他客户端命令；需要“读 + 判断 + 写”原子完成时，用 Lua 脚本。Redis 执行脚本期间不会插入其他命令。
- Lua 脚本中要注意：参数用 `ARGV`，key 用 `KEYS`（集群模式要求同一槽）；脚本要短，避免长时间阻塞 Redis。
- 本项目秒杀脚本 `seckill.lua` 原子完成：库存存在性检查、资格判重、库存扣减、资格记录、订单号映射。
- **滑动窗口限流**：用 Redis `TIME`（不用应用服务器时间，避免多实例时钟不一致）获取毫秒时间；ZSET member 为请求唯一标识，score 为毫秒时间戳。流程：
  1. 删除 `<= now - window` 的成员；
  2. `ZCARD` 如果 `>= limit`，拒绝；
  3. 否则 `ZADD` 当前请求并设置 `PEXPIRE`。
  整段放在一个 Lua 脚本里，并返回 0/1。
- 固定窗口在秒边界可能出现约两倍突发；滑动窗口用 ZSET 精确约束任意连续窗口。代价是每个用户一个 ZSET，成员数受窗口内放行请求数限制。
- 本项目限流在用户维度，默认 5 次/秒；Redis 异常时 fail-closed（拒绝而不是放行）。这是安全与可用性的取舍：宁可暂时拒绝，也不让入口失去保护。
- **幂等标记**：`SET key value NX EX` 只有 key 不存在才成功，可作为“只补偿一次”的标记；本项目补偿/回补共用 `seckill:compensate:{orderNo}` 标记，TTL 24 小时。

### 6.4 本项目 Redis key 一览

| Key 模式 | 类型 | 用途 |
| --- | --- | --- |
| `seckill:stock:{activityId}` | String | 实时库存，发布时预热 |
| `seckill:users:{activityId}` | Set | 已抢购用户资格，活动结束 + 1 天过期 |
| `seckill:order:{activityId}:{userId}` | String | 用户 → 订单号映射（幂等） |
| `seckill:activity:{activityId}` | String(JSON) | 活动详情缓存，10 分钟 + 随机抖动 |
| `seckill:activity:null:{activityId}` | String | 空值缓存，60 秒 |
| `seckill:queued:{orderNo}` | String | 排队快照，24 小时，用于 QUEUED 查询 |
| `seckill:limit:user:{userId}` | ZSet | Day 4 滑动窗口限流 |
| `seckill:seq:order:{yyyyMMdd}` | String | 按天订单号序列，2 天过期 |
| `seckill:compensate:{orderNo}` | String | 补偿/回补幂等标记，24 小时 |

## 7. 消息队列（RabbitMQ）

### 7.1 为什么用 MQ

同步下单会把“Redis 预扣 + 写 MySQL + 发券/延迟消息”都放在一个请求里，入口延迟变高且数据库瞬时压力大。异步下单把请求路径变短：入口只做 Redis 预扣和发送消息，消费者按自己的速度落库。代价是**最终一致**：接口只能返回“已受理/排队中”，要提供查询接口，消费者和生产者都要处理失败。

### 7.2 核心概念

- **Producer** 发送消息到 **Exchange**；Exchange 根据 **Routing Key** 和 **Binding** 路由到 **Queue**，**Consumer** 从 Queue 拉取。
- 常用 Exchange 类型：direct（精确匹配 routing key）、topic（通配符）、fanout（广播）、headers（少用）。
- **持久化**：exchange/queue 声明 durable、消息 deliveryMode=persistent；但持久化不等于“绝对不丢”，还要结合确认机制。
- **Publisher Confirm**：broker 收到消息后异步 ACK/NACK 给生产者；**Publisher Return**：消息无法路由时退回。
- 本项目下单消息等待 confirm 和 return 结果，只有 broker ACK 且未 return 才认为发送成功；超时则回滚 Redis 预扣并返回错误。
- 但要注意 confirm 超时可能“消息其实已到 broker”，这是已知窗口，由数据库唯一索引/CAS 和补偿兜住。

### 7.3 TTL + DLX 延迟队列

- 延迟任务的一种实现：给队列设置**队列级** `x-message-ttl`，消息到期后成为死信，经 `x-dead-letter-exchange`/`x-dead-letter-routing-key` 路由到关单队列。
- 为什么不用每条消息单独 TTL：RabbitMQ 只检查队头 TTL，长 TTL 消息阻塞后面短 TTL 消息会造成延迟；队列级 TTL 统一时限，管理台也能直观看到。
- 代价：TTL 是队列声明参数，修改后要删除旧队列重建；所有订单共享同一支付时限。
- **消费端手动 ACK**：在业务处理成功后 `basicAck`；失败时选择重投或 `basicNack(requeue=false)` 进 DLQ。
- **Prefetch/QoS**：限制消费者未确认消息数量，避免一个消费者一次拿太多导致内存/DB 压力。
- **重试**：本地重试（不立即回队列）+ 退避；重试耗尽后进 DLQ。注意重试次数、退避时间、是否需要人工处理。
- **死信队列（DLQ）**：承接非法消息、处理失败或重试耗尽的消息；要有监控/告警，不能当垃圾桶不管。
- **At-least-once vs exactly-once**：绝大多数业务消息是至少一次投递，重投是常态；消费者幂等才是业务上的“只处理一次”。不要声称 MQ 保证 exactly-once。
- **消息顺序**：多消费者/重试会破坏严格顺序；业务要靠状态机/CAS/幂等，而不是假设消息有序。

### 7.4 本项目的消息可靠性边界

- 下单消息：confirm/return、手动 ACK、业务失败补偿、系统异常重试、DLQ 和人工核对。
- 消费系统异常耗尽后**不立即补偿 Redis**：数据库事务可能已经提交但 ACK 没发出，贸然回补可能超卖；保留预扣并进 DLQ 更保守。
- 关单消息：订单事务提交后经 `@TransactionalEventListener(AFTER_COMMIT)` 发延迟消息；发送失败由每 15 秒的兜底扫描补关。
- 兜底扫描与延迟消费者共用 `OrderCloseService.closeOrder`，CAS 保证重复关单只回补一次。
- Redis 回补是 best-effort，重试/记录 ERROR，不进入同一数据库事务；这是最终一致的已知边界。

## 8. 并发与一致性

### 8.1 常见并发问题

- **竞态条件**：结果依赖线程/请求执行的相对顺序。例：库存 1，两个请求都读到 1，都减到 0，卖出两件。
- **检查后行动**：检查“库存>0”和扣减之间如果有空隙，就可能被其他线程插入。解决是把检查与扣减做成原子操作（Redis Lua / DB CAS）。
- **丢失更新**：两个写者基于旧快照更新同一行，后写覆盖前写。管理端整实体更新就是此问题。
- **双重写**：数据库和 Redis 分开写，二者之间没有事务；需要设计顺序、补偿和对账。
- **幂等**：重复请求/重复消息不能产生多次业务效果。

### 8.2 本项目的多层防线

1. **Redis Lua**：入口原子预扣，挡住并发超卖和重复下单；资格集合与订单映射同脚本写入。
2. **MySQL CAS**：`available_stock >= 1` 条件扣减；`status=0` 条件关单/支付；影响行数必须检查。
3. **MySQL 约束**：`CHECK (available_stock >= 0)`、`uk_user_activity`、订单号唯一、用户券 `order_no` 唯一。
4. **事务**：订单插入 + 库存扣减在同一事务；支付状态 + 发券在同一事务。
5. **幂等与补偿**：订单号映射、消费者按订单号查重、`rollback.lua` 幂等标记、重复关单 CAS。
6. **对账与兜底**：兜底扫描、统计一致性字段、只读 SQL 检查、Day 4 验收脚本。
7. **观测**：traceId 日志、关键 ERROR 日志、DLQ、统计接口一致性标记。

### 8.3 CAP、BASE 与工程取舍（了解即可）

- **CAP**：分布式系统在一致性（C）、可用性（A）、分区容忍性（P）之间不能同时满足；网络分区时要在 C/A 间取舍。
- **BASE**：基本可用（Basically Available）、软状态（Soft state）、最终一致（Eventually consistent）。本项目采用异步下单、缓存最终一致、补偿/兜底，属于 BASE 思路。
- 面试中不要背定义就结束，要能指出：**本项目的哪个设计放弃了强一致、为什么可以接受、如何发现和收敛不一致**。

### 8.4 常见优化/演进

- Outbox/事务消息：解决“数据库提交与消息发送原子性”。
- 对账任务：定时修复 Redis/MySQL 差异并告警。
- 分布式锁：并非热点库存扣减的必要方案；适合长事务、跨资源互斥（如定时任务选主）。
- 限流扩展：令牌桶、全局/IP/活动级限流、Sentinel/网关限流。
- 缓存一致性：删除缓存重试队列、订阅 binlog、延迟双删、版本号。
- 并发更新的字段白名单：这是 Day 4 用教训换来的实践。

## 9. 安全基础

- **认证（Authentication）**：你是谁。项目用 JWT：登录成功后服务端签发 token，后续请求带 `Authorization: Bearer <token>`，拦截器验签并解析用户 ID/角色。
- **授权（Authorization）**：你能做什么。项目用角色 `USER`/`ADMIN`，管理员接口由 `AdminRoleInterceptor` 校验 ADMIN。
- **JWT 基础**：Header（算法）、Payload（声明）、Signature（签名）三段 Base64URL，用密钥签名防篡改；不加密内容，不能放密码等敏感数据。无状态是优点，也意味着服务端不主动失效 token，需要短有效期/刷新/黑名单设计。
- **密码存储**：只能存哈希，不存明文；使用带盐慢哈希，如 BCrypt。登录比较用 `matches`，不要自己实现加密。
- **输入校验**：字段长度、类型、范围；永远不要相信客户端。业务状态与权限也要在服务端校验。
- **SQL 注入**：使用参数绑定，不拼接 SQL；MyBatis 的 `#{}` 会生成 PreparedStatement 参数。
- **XSS/CSRF/CORS**：纯 JSON API 仍有 XSS 风险；如果前端跨域，需要明确 CORS 白名单；浏览器 Cookie 认证需要 CSRF 防护；Bearer Token 主要防 XSS 窃取和传输安全（生产必须 HTTPS）。
- **敏感信息**：日志不打印密码、token、密钥、身份证等；配置密钥用环境变量/密钥管理，不入库不在仓库提交 `.env`。
- **默认值危险**：默认管理员密码、Knife4j/Actuator 未鉴权、RabbitMQ 管理台弱口令只适合本地开发，生产必须整改。
- **限流**：防暴力登录、防刷下单；但要区分用户/IP/全局维度。
- **依赖安全**：定期升级依赖、扫描漏洞，不引入来源不明的 jar。
- **错误信息**：对客户端只返回安全错误码和简短提示；堆栈、SQL、内部路径只进日志。

## 10. 可观测性：日志、指标与追踪

- **日志**：记录发生了什么，用于排障/审计。结构化日志用固定字段（traceId、userId、orderNo、activityId）。避免只打“操作失败”，要说明失败在哪个阶段、原因类别。日志级别与输出位置；生产不要把所有调试 SQL 打开。
- **指标（Metrics）**：数字的聚合，用于趋势和告警。常见类型：Counter（只增）、Gauge（瞬时值）、Histogram（分桶分布，如 HTTP 请求耗时）。Spring Boot Actuator + Micrometer 提供 `http.server.requests` 等指标。
- **追踪（Tracing）**：用 traceId/spanId 串联一次请求经过的多个服务/组件。单服务的 traceId 通过 MDC 进入日志，跨服务需要 OpenTelemetry 等标准。
- **健康检查**：`/actuator/health` 聚合数据库、Redis、RabbitMQ、磁盘等；容器编排可据此重启/摘流。健康检查实现要避免“误报”（如 Redis 健康检查因客户端库对 INFO 解析异常而误判）。
- **告警**：对 ERROR 日志、DLQ 积压、数据库连接池耗尽、5xx/4290 比例、P99 延迟设置阈值；告警要有负责人和处置手册。
- **本项目**：TraceIdFilter、MDC、`Result.traceId`、日志格式、Actuator health/info/metrics；未接 Prometheus/OpenTelemetry，Actuator 默认无鉴权（本地开发）。

## 11. 测试基础

- **测试金字塔**：单元测试（快、隔离、覆盖分支）多；集成测试（真实/容器化中间件）少而关键；端到端/验收测试更少但真实。
- **JUnit 5**：`@Test`、`@BeforeEach`、`@DisplayName`、断言 `assertEquals`/`assertTrue`/`assertThrows`；`@ExtendWith(MockitoExtension.class)` 启用 Mockito。
- **Mockito**：`mock()` 创建替身，`when(...).thenReturn(...)` 定义行为，`verify(...)` 验证调用；`@Mock`、`@InjectMocks`；`ArgumentCaptor` 捕获参数。
- 单元测试里的 mock 不能替代真实 Redis/MySQL/RabbitMQ 行为。Lua 原子性、SQL 约束、队列参数、消费者重试必须用集成/验收测试验证。
- **测试孤立性**：每个测试只验证一个行为；避免依赖执行顺序或真实时间（可注入时间/时钟，或使用可控边界）；测试数据唯一化。
- **测试断言要“能失败”**：只 assert 非空/不抛异常往往没有价值；要断言具体状态、错误码、副作用次数、顺序。
- **并发测试**：一次性并发正确性测试能暴露竞态，但不是压测；并发测试要关注线程屏障、超时、清理，避免偶发 flaky。
- **Mockito subclass mock maker**：项目测试配置使用 subclass mock maker，绕过 inline mock 在部分 JDK/环境下的限制；这是测试基础设施细节，不影响业务。
- **本项目**：113 个 Unit Tests；Day 1/2/3/4 端到端脚本；`docs/day4-report.md`、`docs/pressure-test-report.md` 等验收/压测报告记录证据。断言数字要能对应脚本/报告，不要凭记忆。

## 12. 工程化：Git、Maven、Docker 与配置

### 12.1 Git

- 工作区 → 暂存区 → 仓库；`git status`、`git diff`、`git add`、`git commit`、`git log`。
- `.gitignore` 忽略 `target/`、`.idea/`、`.env`、本地数据、日志；**密钥不能提交**。
- 提交信息写“做了什么、为什么”，例如 `feat(seckill): 完成滑动窗口限流与稳定性工程化`。
- 小步提交、一次一个主题；文档改动也提交；推送前检查 `git status` 和 `git log`。
- 远程仓库使用 SSH 或 PAT；SSH 配置好后 `git@github.com:...` 无需每次输入凭据。提交前不要 force push 共享分支。

### 12.2 Maven 与依赖

- `pom.xml` 管理依赖版本、插件、打包方式；Spring Boot parent 统一版本管理。
- 依赖会传递引入，冲突时用 `mvn dependency:tree` 排查；排除不需要的传递依赖。
- Maven Wrapper 保证团队成员用同一 Maven 版本；`./mvnw` / `.\mvnw.cmd`。
- Java 17 + Spring Boot 3.x 要求依赖匹配；Knife4j 4.5.0 与 Spring Boot 3.2 搭配，避免版本混用导致启动失败。
- 构建分层：`compile` 测编译、`test` 跑单测、`package` 打包、`verify` 集成检查；`-DskipTests` 只适合临时构建，不能代替最终测试。

### 12.3 Docker Compose

- 容器隔离进程/文件系统；镜像只读层 + 容器可写层；数据卷持久化数据库数据。
- Compose 编排多服务网络和依赖：本项目 MySQL、Redis、RabbitMQ 三个容器，应用在宿主机运行通过 localhost 端口访问。
- `docker compose up -d`、`ps`、`logs`、`down`；**`down -v` 会删除数据卷**，只在要彻底重置本地数据时使用。
- 健康检查（healthcheck）让 `depends_on` 能等待服务真正可用；本项目还单独写了 Redis PING 健康指示器避免误报。
- 环境变量从 `.env`/compose 注入；本地默认口令不能用于生产。
- Windows 下 Docker CLI 的命名管道、网络和权限问题要会排查；容器内外的 localhost 不同，容器内访问 MySQL 用服务名 `mysql`，宿主机访问用 `localhost:3306`。

### 12.4 配置与可复现

- 启动所需的前置条件、初始化 SQL、环境变量、默认账号、验证命令都写进 README；别人按步骤能跑通才算交付。
- 不把本地路径、密钥、临时日志提交到仓库；`target/` 不应入库。
- 变更数据库结构时用可重复执行的 SQL（`CREATE TABLE IF NOT EXISTS`、幂等迁移），并说明旧数据卷如何升级；不能只依赖初始化容器首次执行。
- 版本号、接口文档、验收报告保持一致；根因与限制要写成文字，而不是只存在聊天记录里。

## 13. 性能与容量基础

- **延迟（Latency）**：一次请求耗时；**吞吐（Throughput/QPS）**：单位时间处理请求数；两者不是同一件事。
- 看平均值会误导：平均值掩盖长尾。应看 **P50/P95/P99** 分位数和错误率、超时率；容量评估同时记录机器配置、数据规模、连接池、Redis/MQ 负载。
- **Little's Law**：并发数 ≈ 吞吐 × 平均延迟（单位一致）。它帮助理解“为什么加线程不一定提升吞吐”。
- 常见瓶颈：数据库锁/慢 SQL/连接池、Redis 热点 key/大 key/Lua 长脚本、MQ 积压/消费者并发、Tomcat 线程、网络带宽、GC。
- 优化顺序：先测量，再优化；加索引/减少查询、缓存、连接池、批量处理、异步化；不要凭空猜。
- 200 并发正确性测试不是压测：它验证“不超卖、不重复、状态收敛”，不能回答“每秒能处理多少请求”。Day 5 已补一次同机 JMeter 突发压测（100/300/500 并发、每档 4500 请求）：最终配置成功 4500/4486/4345（HTTP 连接拒绝 0/14/155），总吞吐 789.06/736.98/1044.08 req/s，P95 197/741/718 ms、P99 306/832/939 ms。它仍不是生产容量：压测机、应用、数据库、Redis、MQ 在同一台机器争抢 CPU，且是短时突发，非持续/混合场景，300/500 仍有初始入口拒绝。
- **失败要分类**：HTTP 连接拒绝（入口接收队列/线程饱和）、业务拒绝（如库存不足 `6003`）、限流拒绝（`4290`）和成功必须分开统计；总吞吐包含被拒绝的请求，比较优化前后必须同时看成功数、错误率与 P95/P99，不能说“QPS 提升”而忽略失败率。
- **Day 5 的瓶颈证据**：`performance_schema` 显示订单创建和关单对同一活动优惠券行的 UPDATE 平均约 52 ms / 21 ms，锁等待时间很长，而 Hikari 活跃连接只有 14–17（上限 30）——瓶颈是单活动优惠券行锁而不是连接池。据此把插订单移到库存 CAS 前、把成功日志移出事务，并给统计加只读 `REPEATABLE_READ` 快照；高并发优化不能只靠“加线程”。
- 限流是保护系统的手段，不是性能优化；过严会拒绝正常用户，过松会打垮下游。

## 14. 学习路线与自测

### 14.1 四周速通路线（可按自己时间压缩）

**第 1 周：Java + MySQL 基础**

- Java：集合、异常、泛型、流、线程、锁、线程池、JVM 内存基础。
- SQL：SELECT/JOIN/GROUP BY/UPDATE、索引、EXPLAIN、事务、隔离级别、锁。
- 练习：写 20 条 SQL 查询本项目五张表，能解释每条是否走索引。
- 对照代码：`entity`、`mapper`、`db/init.sql`。

**第 2 周：Spring Boot + HTTP + 项目骨架**

- 注解、IoC、MVC、Filter/Interceptor/AOP、参数校验、统一异常、事务、配置绑定、Actuator。
- 练习：自己从零写一个最小“用户注册/登录/查询”接口；用 curl/Postman 调通。
- 对照代码：Controller → Service → Mapper、`Result`、`GlobalExceptionHandler`、`TraceIdFilter`。

**第 3 周：Redis + MQ + 并发一致性**

- Redis 数据类型、TTL、缓存模式、Lua、ZSet、幂等键。
- RabbitMQ exchange/queue/TTL/DLX、ACK、重试、DLQ、confirm。
- 练习：手写一个分布式幂等扣库存 Demo，并用并发脚本验证；再读本项目 `seckill.lua`、`rate_limit.lua`、`OrderMessageConsumer`。
- 对照文档：`architecture.md`、`learning-guide.md`、`day2-report.md`、`day3-report.md`。

**第 4 周：测试、工程化、观测与面试表达**

- 单元测试/Mockito/集成验收/并发脚本；Git 工作流；Docker Compose；日志与指标。
- 练习：把 Day 1–4 验收脚本复跑一遍；读 `day4-report.md`，能讲出“丢失更新缺陷”的现象、根因、修复、验证；读 `pressure-test-report.md`，能解释基线/优化结果、连接拒绝与业务拒绝的区别、同机压测的噪声和单活动行锁。
- 输出：按 `resume-project.md` 准备 30 秒/90 秒自述 + 10 个问答，不看稿讲三遍。

### 14.2 自测题（基础版）

1. GET 和 POST 的区别？幂等性是什么意思？如果前端重复点“支付”，后端靠什么保证不多发券？
2. 为什么参数校验不只做在前端？Spring 的 `@Valid` 和 `@Validated` 分别用在哪里？
3. `@Transactional` 在什么情况下会失效？事务里发 MQ 和提交后发 MQ 有什么不同？
4. 联合索引 `(user_id, activity_id)` 能加速哪些查询？为什么？
5. 什么是丢失更新？本项目怎么修复的？CAS 更新为什么必须检查影响行数？
6. 缓存穿透、击穿、雪崩的区别？本项目分别用了哪些手段？
7. 为什么更新数据库后删缓存，而不是直接更新缓存？删缓存失败了怎么办？
8. Redis Lua 能保证什么？为什么滑动窗口用 ZSET 加 `TIME`，而不是应用服务器时间？
9. RabbitMQ 的 confirm、return、手动 ACK、DLQ 分别解决什么问题？消息“只消费一次”为什么很难保证？
10. 为什么消费系统异常耗尽后不直接补偿 Redis？这体现了什么取舍？
11. 数据库库存 CAS 和 Redis Lua 各防什么？如果只留一个会怎样？
12. 日志里的 traceId 怎么产生、怎么串联响应和日志？Actuator 的 health 与 metrics 有什么区别？
13. 为什么 200 并发抢 100 的正确性测试不能回答“QPS 多少”？你会怎么设计一次压测？
14. 如果让你把项目部署到生产，你会优先补哪些安全和运维项？

### 14.3 面试表达提醒

- 先说场景和约束，再说方案，最后说代价/边界；不要只报技术名词。
- 每个数字都要对应可复现的证据：113 个单元测试、Day 1/2/3/4 验收 44/47/61/59、一致性 SQL 活动 1–65 全部 OK、Day 5 压测成功 4500/4486/4345（拒绝 0/14/155）与超卖专项 100 成功/4400 业务拒绝。
- 没做过的事情明确说没做：真实支付、生产级持续/混合场景压测、真实故障注入、Prometheus/OpenTelemetry、自动对账、DLQ 自动重放。Day 5 做的是同机一次性突发压测，不能包装成生产容量结论。
- 能把“失败路径”讲清楚，比背“高并发架构”更加分。

## 15. 概念 → 本项目文件速查

| 概念 | 项目位置（`src/main/java/com/example/seckill/` 下的相对路径或仓库路径） | 说明 |
| --- | --- | --- |
| 统一响应/错误码 | `common/Result.java`、`common/ErrorCode.java`、`common/BizException.java` | code/message/data/timestamp/traceId |
| traceId | `config/TraceIdFilter.java`、`common/TraceContext.java` | 响应头、响应体、日志 MDC |
| 全局异常 | `common/GlobalExceptionHandler.java` | 业务/校验/JSON/媒体类型/未知异常 |
| 鉴权 | `security/JwtAuthInterceptor.java`、`security/AdminRoleInterceptor.java`、`security/JwtUtil.java` | JWT + 角色拦截 |
| 参数校验 | `controller/*.java`、`dto/*.java` | `@Validated`、`@NotNull` 等 |
| 活动缓存 | `service/ActivityService.java`、`service/AdminActivityService.java` | Cache Aside、空值、随机 TTL、删除缓存 |
| 滑动窗口限流 | `resources/lua/rate_limit.lua`、`service/SeckillRateLimiter.java` | ZSET + Redis TIME |
| 秒杀预扣 | `resources/lua/seckill.lua`、`service/SeckillService.java` | 判重、扣库存、映射 |
| MQ 下单 | `mq/RabbitConfig.java`、`mq/OrderMessageProducer.java`、`mq/OrderMessageConsumer.java` | confirm/ACK/重试/DLQ |
| 关单 | `service/OrderCloseService.java`、`task/OrderTimeoutFallbackTask.java`、`resources/lua/restore_stock.lua` | TTL+DLX、CAS、兜底、幂等回补 |
| 支付发券 | `service/OrderPaymentService.java`、`service/UserCouponQueryService.java` | 行锁 + CAS + 唯一索引 |
| 统计与一致性 | `service/ActivityStatsService.java`、`scripts/consistency-check.sql` | 一致性标记、SQL 对账 |
| 测试 | `src/test/java/**`、`scripts/day1~4-*.py` | 113 单测 + 端到端脚本 |
| 压测与优化 | `scripts/day5-prepare-users.py`、`scripts/day5-run-load.py`、`jmeter/seckill.jmx`、`docs/pressure-test-report.md` | 100/300/500 并发、资源监控、失败分类与超卖专项 |
| 配置与运维 | `src/main/resources/application.yml`、`pom.xml`、`docker-compose.yml`、`README.md` | 启动、Actuator、日志级别 |

## 16. 最后：学基础知识的方法

1. **用问题驱动**：每学一个概念，问“它解决什么问题？不用它会怎样？代价是什么？”
2. **在项目里找证据**：概念不能停在定义，要指出哪一行代码、哪条 SQL、哪一个测试在验证它。
3. **自己复现一次失败**：比如把库存 CAS 的 `available_stock >= 1` 条件去掉、把唯一索引删掉，用脚本看会不会超卖/重复，再恢复。
4. **用自己的话讲给别人**：画请求时序图，不看稿讲 90 秒；卡住的地方就是还没理解的地方。
5. **保持诚实**：不知道的边界写进“已知限制”，不要为了面试说“保证强一致/绝不重复/高并发”。

---

> 相关文档：[README](../README.md) · [学习手册](learning-guide.md) · [架构设计](architecture.md) · [接口文档](api.md) · [Day 4 验收报告](day4-report.md) · [Day 5 压测报告](pressure-test-report.md) · [简历与面试](resume-project.md)
