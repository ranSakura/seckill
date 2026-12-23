# Day 2 验收报告

- 日期：2026-12-24
- 分支：`main`
- 范围：`seckill-system-plan.md` 的 Day 2“秒杀主链路打通”
- 结论：**Day 2 的 Lua 预扣、抢购接口、限流、RabbitMQ 异步下单、订单查询、并发验收和文档补充均已完成。** 在 Docker Compose（MySQL 8.0、Redis 7.2、RabbitMQ 3.13）环境完成真实启动与验收：**54 个单元测试通过，Day 2 验收脚本 47/47 通过，Day 1 冒烟回归 44/44 通过**；200 个用户并发抢 100 库存，成功 100、售罄 100，无超卖、无重复订单，数据库与 Redis 最终一致。

## 1. 验收结果总览

| 计划验收项 | 状态 | 证据 |
| --- | --- | --- |
| 编写/调试 `seckill.lua`、`rollback.lua`，配置 `DefaultRedisScript`、`StringRedisSerializer` | 完成 | 三个 Lua 脚本、`RedisConfig`、`RedisLuaScripts`；单元测试和真实 Redis 运行均覆盖 |
| 秒杀接口：登录、限流、活动时间校验、生成 orderNo、执行 Lua、幂等返回同一订单号 | 完成 | `SeckillServiceTest` 9 项；验收脚本覆盖未开始、成功、重复提交、限流和 QUEUED；200 并发结果符合预期 |
| RabbitMQ 交换机/队列/DLX/DLQ、JSON 转换、发布确认与 return 回调 | 完成 | `RabbitConfig`、`OrderMessageProducer`；真实 Broker 上拓扑、绑定、消费者、发布确认链路可用 |
| 消费者手动 ACK、幂等检查、CAS 扣库存、插订单、业务/系统异常分支 | 完成 | `OrderMessageConsumerTest` 8 项；`OrderCreationService` 事务；100 个并发订单各写入一次；DLQ 无堆积 |
| 订单查询（单条 + 我的订单分页） | 完成 | `OrderQueryServiceTest` 7 项；验收脚本覆盖 QUEUED→PENDING、归属隔离和分页 |
| 自测：库存 100 + 脚本 200 并发 | 完成 | 成功 100、售罄 100；数据库 available_stock=0、Redis 库存 0、无负库存；详见 4.3、4.4 |
| 文档补充 | 完成 | README、API 文档、架构说明、本报告；Day 1 报告保留为历史记录 |

补充交付（超出原计划但用于验证）：管理端对账统计接口、`OrderNoGenerator`、限流器、Day 2 并发验收脚本、订单状态枚举和数据库迁移脚本。

## 2. 交付物

| 交付物 | 位置 |
| --- | --- |
| 使用说明、启动方式、接口速览、当前限制 | [README.md](../README.md) |
| 接口文档（Day 1 + Day 2 全部接口与错误码） | [docs/api.md](api.md) |
| 架构说明、时序图、数据模型、一致性与可靠性边界 | [docs/architecture.md](architecture.md) |
| 本报告 | [docs/day2-report.md](day2-report.md) |
| Day 1 验收报告（历史记录） | [docs/day1-report.md](day1-report.md) |
| 建表与初始化数据（新增 `t_order`） | [db/init.sql](../db/init.sql) |
| Lua 脚本 | [lua/seckill.lua](../src/main/resources/lua/seckill.lua)、[lua/rollback.lua](../src/main/resources/lua/rollback.lua)、[lua/rate_limit.lua](../src/main/resources/lua/rate_limit.lua) |
| 秒杀主链路 | [SeckillService.java](../src/main/java/com/example/seckill/service/SeckillService.java)、[SeckillController.java](../src/main/java/com/example/seckill/controller/SeckillController.java)、[SeckillRateLimiter.java](../src/main/java/com/example/seckill/service/SeckillRateLimiter.java)、[OrderNoGenerator.java](../src/main/java/com/example/seckill/service/OrderNoGenerator.java)、[RedisLuaScripts.java](../src/main/java/com/example/seckill/service/RedisLuaScripts.java) |
| 消息队列 | [RabbitConfig.java](../src/main/java/com/example/seckill/mq/RabbitConfig.java)、[OrderMessage.java](../src/main/java/com/example/seckill/mq/OrderMessage.java)、[OrderMessageProducer.java](../src/main/java/com/example/seckill/mq/OrderMessageProducer.java)、[OrderMessageConsumer.java](../src/main/java/com/example/seckill/mq/OrderMessageConsumer.java) |
| 订单与统计 | [OrderCreationService.java](../src/main/java/com/example/seckill/service/OrderCreationService.java)、[OrderQueryService.java](../src/main/java/com/example/seckill/service/OrderQueryService.java)、[ActivityStatsService.java](../src/main/java/com/example/seckill/service/ActivityStatsService.java)、[OrderController.java](../src/main/java/com/example/seckill/controller/OrderController.java)、[AdminStatsController.java](../src/main/java/com/example/seckill/controller/AdminStatsController.java) |
| 数据访问 | [Order.java](../src/main/java/com/example/seckill/entity/Order.java)、[OrderMapper.java](../src/main/java/com/example/seckill/mapper/OrderMapper.java)、[SeckillCouponMapper.java](../src/main/java/com/example/seckill/mapper/SeckillCouponMapper.java)、[RedisKeys.java](../src/main/java/com/example/seckill/util/RedisKeys.java) |
| Day 2 单元测试 | `src/test/java/com/example/seckill/service/`、`src/test/java/com/example/seckill/mq/` 下 7 个新测试类 |
| Day 2 验收脚本 | [scripts/day2-acceptance-test.py](../scripts/day2-acceptance-test.py) |
| 订单/限流/Redis 配置 | [OrderProperties.java](../src/main/java/com/example/seckill/config/OrderProperties.java)、[LimiterProperties.java](../src/main/java/com/example/seckill/config/LimiterProperties.java)、[RedisConfig.java](../src/main/java/com/example/seckill/config/RedisConfig.java)、[application.yml](../src/main/resources/application.yml) |

代码规模：64 个主 Java 源文件、10 个测试类；`target/seckill-system.jar` 为 53,345,852 字节（约 50.9 MB）。

## 3. 技术栈与验证环境

| 项目 | 配置 | 实际验证 |
| --- | --- | --- |
| JDK | Java 17 | Java 17.0.12 LTS（`D:\Java\Java17`） |
| Spring Boot | 3.2.5 | 3.2.5 |
| Maven | Maven Wrapper 3.9.11 | Maven Wrapper 3.9.11 |
| MySQL | Compose 使用 `mysql:8.0` | Docker：MySQL 8.0.46，端口 3306，`seckill` 库 |
| Redis | Compose 使用 `redis:7.2-alpine` | Docker：Redis 7.2-alpine，端口 6379 |
| RabbitMQ | Compose 使用 `rabbitmq:3.13-management-alpine` | Docker：RabbitMQ 3.13.7（management），端口 5672 / 15672，健康检查 UP |
| 应用 | Spring Boot 可执行 jar | 端口 8080；`/actuator/info` 显示 version=0.2.0、stage=day2 |
| Python | 3.x 标准库脚本 | Python 3.13.13 |
| Docker | Docker Desktop | MySQL、Redis、RabbitMQ 三个容器均为 `healthy` |

本次验收使用仓库默认连接配置（MySQL `root/root123`、Redis `localhost:6379`、RabbitMQ `seckill/seckill123`），没有设置 DB/Redis/Rabbit 连接覆盖变量。应用由打包后的 jar 启动：

```powershell
$env:JAVA_HOME = 'D:\Java\Java17'
java -Dfile.encoding=UTF-8 -jar target\seckill-system.jar
```

> 本次开发机沙箱中 Maven 本地仓库不可写，因此构建/测试额外通过临时 `-s ..\.tmp\mvn-settings.xml` 指向 `.tmp/m2repo`；这是环境适配，不是项目必需的构建配置。仓库未提交 `.tmp/`。普通开发机直接运行 Maven Wrapper 即可。

## 4. 验证记录

### 4.1 构建与单元测试

在 `seckill/` 目录执行 Maven Wrapper 测试（本次运行带临时 settings）：

```powershell
$env:JAVA_HOME = 'D:\Java\Java17'
.\mvnw.cmd test
```

结果：

- 编译 64 个主源文件、10 个测试类。
- `Tests run: 54, Failures: 0, Errors: 0, Skipped: 0`。
- `BUILD SUCCESS`，生成 `target/seckill-system.jar`（53,345,852 字节）。

| 测试类 | 用例数 | 覆盖重点 |
| --- | ---: | --- |
| `JwtUtilTest` | 5 | 签发/解析/过期/篡改/密钥长度（Day 1 回归） |
| `AuthServiceTest` | 9 | 注册、登录、当前用户、重复用户名（Day 1 回归） |
| `RedisPingHealthIndicatorTest` | 3 | Redis 健康检查 PING（Day 1 回归） |
| `SeckillServiceTest` | 9 | 抢购成功、重复提交、限流、未开始、已结束、售罄、未预热、发布失败补偿、queued 写失败不阻断 |
| `OrderQueryServiceTest` | 7 | 本人订单、他人订单、QUEUED 快照归属、Redis 异常、我的订单分页与参数校验 |
| `OrderCreationServiceTest` | 3 | 创建订单、按订单号幂等、数据库库存 CAS 失败 |
| `OrderMessageConsumerTest` | 8 | 成功 ACK、业务失败补偿、系统异常重试/进 DLQ、重复订单幂等、唯一键冲突、补偿失败、非法消息 |
| `OrderNoGeneratorTest` | 3 | 订单号格式、日序列自增、Key TTL/日期 |
| `SeckillRateLimiterTest` | 3 | 放行、超限、Redis 异常 fail-closed |
| `ActivityStatsServiceTest` | 4 | 统计聚合、活动/优惠券不存在、Redis 异常降级 |
| **合计** | **54** | 17 个 Day 1 回归 + 37 个 Day 2 新增 |

单元测试使用 JUnit 5 + Mockito（`mock-maker-subclass`），不依赖 Spring 上下文和外部中间件，用于快速覆盖业务分支；真实数据库、Redis、RabbitMQ 的协作由 4.2、4.3 的脚本和本节末尾的容器证据覆盖。

### 4.2 Day 1 回归验证

在 Day 2 代码和真实中间件环境下运行：

```powershell
python scripts\day1-smoke-test.py
```

结果：**44 项检查全部通过，退出码 0。** 覆盖健康检查、注册/登录/JWT/角色权限、活动创建/发布/缓存与 Redis 库存、错误码等 Day 1 主流程。本次回归创建的新活动 `id=2`。

### 4.3 Day 2 验收脚本

在应用运行状态下执行：

```powershell
python scripts\day2-acceptance-test.py
```

结果：**47 项检查全部通过，退出码 0。**

脚本覆盖：

1. 健康检查：整体状态 `UP`，且存在 `rabbit` 组件时其状态为 `UP`。
2. 管理员登录，创建并发布功能验收活动（开始时间设为约 4 秒后）；在开始前抢购验证 `6001`，等待开始后再抢购。
3. 抢购成功返回 `code=0`、`status=QUEUED`；立即重复请求成功且返回同一 `orderNo`。
4. 轮询订单查询，`QUEUED` 最终变为 `PENDING`；订单号、用户、金额和归属查询正确。
5. 我的订单分页包含已落库订单；管理端统计与数据库/Redis 数据一致。
6. 单用户限流：同一用户同一自然秒并发 12 个请求，多轮尝试中观察到 `4290` 限流响应（脚本断言至少命中一次限流，精确阈值由限流 Lua 与配置保证）。
7. 并发压测：200 个新用户抢 100 库存，使用 16 个工作线程并发提交请求；成功 100、售罄 100；成功响应的 orderNo 全部唯一。
8. 压测后轮询订单最终落库，核对数量与去重；检查 RabbitMQ exchange/queue/binding/consumer 与死信队列无堆积。

本次运行生成的活动：

- 功能验收活动 `id=4`，初始库存 3；用于时间校验、单次抢购、重复提交、订单查询、限流与统计验证，结束后库存 2、订单 1。
- 并发验收活动 `id=5`，初始库存 100；200 个新用户并发抢购，结束后库存 0、订单 100。

耗时约 **0.52 秒**（200 并发请求提交阶段）为本次运行观测值，会随机器负载波动。

### 4.4 数据库、Redis 与 RabbitMQ 核对证据

验收脚本结束后直接查询 Docker 中间件：

| 检查项 | 结果 |
| --- | --- |
| `t_activity`（功能活动 id=4 / 并发活动 id=5） | 两活动均为已发布；`t_seckill_coupon` 中 id=4 total=3、available=2；id=5 total=100、available=0 |
| `t_order` 中 id=5 的订单 | 共 100 行；不同 `order_no` 100 个；不同 `user_id` 100 个 |
| `t_seckill_coupon` 负库存检查 | `available_stock < 0` 行数为 0 |
| `t_order` 总行数 | 102（验收结束时的全表统计） |
| Redis `seckill:stock:5` | 值为 `0` |
| Redis `SCARD seckill:users:5` | 100 |
| Redis `seckill:queued:*`（排队快照） | 订单全部落库后无残留（0 个） |
| Redis `TTL seckill:stock:5` | 查询时为 91137 秒（活动结束 + 1 天策略仍在生效） |
| RabbitMQ 业务队列 | `seckill.order.queue` 消费至空，无堆积 |
| RabbitMQ 死信队列 | `seckill.order.dlx.queue` 无消息 |
| RabbitMQ 消费者 | 4 个消费者在线，exchange/queue/binding 与配置一致 |

补充说明：

- 应用健康检查 `/actuator/health` 在 Day 2 应用上为 `UP`，组件包含 `db`、`diskSpace`、`ping`、`rabbit`（version 3.13.7）、`redis`（ping PONG）。
- 验收结束后应用进程保持运行一段时间用于复查；Day 2 验收没有向生产或外部环境写入数据，所有测试数据均在本地 Docker 的 `seckill` 库和 Redis 中。
- RabbitMQ 拓扑与队列状态由验收脚本通过 RabbitMQ Management HTTP API 检查；数据库和 Redis 值由本地 `docker compose exec` 查询。

## 5. 关键实现说明

完整设计、时序图、失败路径与面试表述见 [docs/architecture.md](architecture.md)，此处只列验收相关要点：

1. **Redis + Lua 预扣**：`seckill.lua` 在一个脚本内完成库存 Key 与值检查、用户集合判断、库存扣减、用户记录和订单映射写入，返回 `0` 成功 / `1` 售罄 / `2` 重复 / `3` 未预热；没有使用分布式锁。
2. **数据库三层库存防线**：Redis 预扣是第一层；消费者执行 `available_stock >= 1` 的 CAS 是第二层；`t_seckill_coupon` 的 `CHECK` 约束和 `t_order` 唯一键是最终约束。订单库存扣减与订单插入在同一 `@Transactional` 方法内。
3. **幂等**：重复抢购由 Redis 用户集合和 `userId → orderNo` 映射快速返回同一订单号；消息重复投递先按 orderNo 查库，唯一键处理并发冲突；`rollback.lua` 用 `SET seckill:compensate:{orderNo} 1 NX EX 86400` 保证最多补偿一次。
4. **限流**：`rate_limit.lua` 在 `seckill:limit:user:{userId}:{epochSecond}` 上 `INCR`，首次自增设置 TTL，超过 5 次/自然秒返回 `4290`；Redis 异常时 fail-closed，返回 `5000`。
5. **RabbitMQ 可靠性**：生产者启用 publisher confirm + returns + mandatory，发送操作等待 confirm（默认 5 秒超时）；消费者手动 ACK、业务失败触发 Redis 回滚、系统异常重试耗尽进死信队列；`OrderMessageProducer.send` 返回 false 时抢购接口补偿 Redis 预扣并返回 `5000`。
6. **订单状态**：抢购接口的 `QUEUED` 仅表示 Redis 预扣和发送确认完成，不表示订单已落库；`t_order` 落库后为 `PENDING`（status=0）。支付、超时关单和库存回补不在 Day 2 范围。
7. **订单号**：`S + yyyyMMddHHmmss + 8 位日序列`，日序列由 Redis `INCR` 生成，Key 为 `seckill:seq:order:{yyyyMMdd}`。

## 6. 已知限制与风险

1. **没有支付、关单与库存回补**：订单落库后库存不会自动恢复，`ORDER_STATUS_INVALID`（6004）为后续状态机预留。
2. **发布确认超时的不确定窗口**：Broker 可能已接收消息但客户端未收到 confirm，此时接口回滚 Redis 预扣并返回失败；消息仍可能被消费建单。数据库 CAS/唯一索引可阻止超卖和重复，但客户端状态与 Redis 库存可能需对账。
3. **消费系统异常进 DLQ 时不自动回滚 Redis**：数据库事务结果不确定，系统选择不冒超卖风险；代价是 DLQ 中消息需要人工/任务重放与核对，库存可能暂时偏低。
4. **发布预热与补偿的非原子窗口**：数据库提交状态后若进程崩溃，可能留下已发布但 Redis 库存 Key 缺失的状态；补偿失败和 Redis 超时歧义均缺少自动对账修复。
5. **固定窗口限流边界**：按自然秒固定窗口，秒边界可能放大约 2 倍瞬时请求；只做单用户限制，没有活动级/全局限流和 IP 维度。
6. **统计接口是多次独立读取**：Redis 字段与数据库计数非同一快照；Redis 不可用时返回部分 null 字段，仅用于对账展示。
7. **测试范围**：54 个单元测试主要验证分支逻辑，验收脚本验证正常路径与并发一致性；没有做真实 Broker 宕机/网络分区注入和长时间稳定性压测。DLQ、补偿失败等分支主要由 Mockito 单测覆盖。
8. **运行默认日志较多**：`application.yml` 默认 `com.example.seckill: debug`，会产生大量 MyBatis SQL 日志；长期运行建议调整为 `info`。

## 7. 提交记录

Day 2 代码、测试、脚本和文档分别在以下提交中完成（`main` 分支，基于 Day 1 最后提交 `579586b`）：

| 提交 | 说明 |
| --- | --- |
| `7d29515` | `feat(order): 增加订单模型与 Redis/Lua 基础设施`：订单表、订单实体/Mapper、Lua 脚本、Redis/Lua 配置、限流器、订单号生成器、订单相关 VO 等 |
| `999836f` | `feat(seckill): 完成 Redis 预扣与 RabbitMQ 异步下单链路`：秒杀/订单/统计服务与 Controller、RabbitMQ 配置/消息/生产者/消费者 |
| `efbed70` | `test(seckill): 补充秒杀与订单链路单元测试`：7 个新测试类（37 个用例） |
| `1d6118d` | `test(e2e): 添加 Day 2 功能与并发验收脚本`：200 并发/100 库存验收脚本 |
| 文档提交 | `docs: 完成 Day 2 接口、架构与验收报告`（本报告所在提交）：README、API、架构说明、Day 2 报告、Day 1 历史标注 |

提交粒度按“基础设施与数据模型 → 业务主链路 → 单元测试 → 验收脚本 → 文档”拆分，便于逐层 review 和回滚。

## 8. 复现步骤

前置条件：Docker Desktop 已启动，三个 Compose 服务健康；本机已安装 JDK 17；在项目根目录 `seckill/` 下操作。

```powershell
# 1. 启动中间件（如尚未启动）
docker compose up -d
docker compose ps

# 2. 构建（含单元测试）
$env:JAVA_HOME = 'D:\Java\Java17'
.\mvnw.cmd clean package

# 3. 启动应用（另开终端，保持运行）
java -Dfile.encoding=UTF-8 -jar target\seckill-system.jar

# 4. 另开终端运行回归与 Day 2 验收
python scripts\day1-smoke-test.py
python scripts\day2-acceptance-test.py
```

- 脚本默认访问 `http://127.0.0.1:8080`、RabbitMQ 管理台 `http://127.0.0.1:15672`，默认管理员 `admin / Admin@123456`（可用 `--help` 查看可覆盖参数）。
- 若 8080 已被此前启动的应用占用，请先停止旧进程；若需重建数据库，`db/init.sql` 可重复执行，测试活动/用户会保留并按时间戳新建。
- 应用启动前确认 RabbitMQ 已 healthy；Day 2 起 RabbitMQ 不可用会导致 `/actuator/health` 为 DOWN，启动日志仍可能显示应用已启动，但抢购链路不可用。
- 验收脚本会写入测试用户、活动、订单，并在 RabbitMQ 中产生并消费消息；只应在本地/测试环境运行。

## 9. 后续计划

Day 3 及以后按项目路线推进：模拟支付与订单状态机、超时关单与库存回补、活动结束定时任务、对账与 DLQ 重放、限流加固、监控指标与持续压测、部署与复盘。当前交付可作为实习简历项目的“高并发抢购 + 可靠异步下单”核心故事。
