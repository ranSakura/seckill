# Seckill System · 秒杀系统

一个面向校招/实习后端岗位的完整秒杀项目：采用 Spring Boot 单体分层架构，聚焦高并发场景下的库存一致性、幂等、可靠性与可观测性设计。

> 当前进度：**Day 1–Day 5 已完成**（`v0.5.0 / day5`）。Day 1–Day 4 完成了登录与活动基础、Redis + Lua 原子预扣与 RabbitMQ 异步下单、TTL + DLX 延迟关单/支付发券/补偿与死信、滑动窗口限流、缓存失效、traceId/统一异常/参数校验与统计一致性；Day 5 建立 JMeter 压测、失败分类与资源监控流程，完成 100/300/500 并发基线、瓶颈分析、订单事务与统计快照优化、Tomcat 接入参数调整和超卖专项验证。最终版本：**113 个单元测试通过；Day 1/2/3/4 验收 44/47/61/59 全部通过；一致性 SQL 检查活动 1–65 全部 OK；最终配置在 300/500 并发下的连接拒绝从基线 104/413 次降到 14/155 次**。Day 5 的实测数据、吞吐波动与未解决瓶颈见 [docs/pressure-test-report.md](docs/pressure-test-report.md)；Day 4 记录见 [docs/day4-report.md](docs/day4-report.md)，Day 3 的 `DATETIME(6)` 精度问题复盘见 [docs/day3-report.md](docs/day3-report.md)。

## 文档怎么读

文档按读者分为两类，并保留每日验收记录与技术参考：

| 文档 | 适合谁 | 内容 |
| --- | --- | --- |
| [docs/learning-guide.md](docs/learning-guide.md) | **给我自己看** | 从业务问题到代码实现的学习手册：每个设计为什么这样做、怎么做到、如何验证、面试怎么讲 |
| [docs/backend-fundamentals.md](docs/backend-fundamentals.md) | **给我自己补基础** | 后端基础知识入门：HTTP、Spring、数据库、Redis、MQ、并发、可观测性，以及它们在项目中的对应位置 |
| [docs/resume-project.md](docs/resume-project.md) | **简历 / 面试官** | PROJECT 经历写法、核心亮点、量化结果、面试讲述提纲 |
| [docs/architecture.md](docs/architecture.md) | 技术参考 | 架构图、请求流程、数据模型、Redis/Lua、一致性与失败处理 |
| [docs/api.md](docs/api.md) | 技术参考 / 联调 | 全部接口、参数、响应、错误码与调用示例 |
| [docs/pressure-test-report.md](docs/pressure-test-report.md) | 验收记录 | Day 5 压测方法、100/300/500 基线、瓶颈分析、优化对比、正确性验证与复现 |
| [docs/day4-report.md](docs/day4-report.md) | 验收记录 | Day 4 稳定性与工程化验收、缺陷复盘、复现步骤 |
| [docs/day3-report.md](docs/day3-report.md) | 验收记录 | Day 3 验收证据、延迟关单精度问题复盘、复现步骤 |
| [docs/day2-report.md](docs/day2-report.md) | 验收记录 | Day 2 并发与异步订单验收（历史） |
| [docs/day1-report.md](docs/day1-report.md) | 验收记录 | Day 1 基础工程与缓存验收（历史） |

## 已实现能力

### Day 1 基础能力

- 统一响应 `Result{code, message, data, timestamp, traceId}`、全局异常处理、Jakarta Validation 参数校验（traceId 字段在 Day 4 加入）
- 用户注册（BCrypt 哈希）、登录（JWT，HS256）、获取当前用户
- JWT 登录拦截器 + 管理端 ADMIN 角色拦截器，公开接口显式放行
- 活动列表（分页、非草稿）与活动详情
- 活动详情 Cache Aside：空值缓存防穿透、随机 TTL 防雪崩、Redis 异常时降级查库
- 管理端创建活动（活动 + 优惠券同事务）与发布预热（CAS 状态迁移 + Redis 库存写入 + 失败补偿）
- Redis 库存 `seckill:stock:{id}` 作为详情页实时库存来源
- Spring Boot Actuator 健康检查、Knife4j/OpenAPI 接口文档
- MySQL 初始化脚本（可重复执行）、Docker Compose 本地编排、Maven Wrapper
- 17 个基础单元测试 + Day 1 全流程冒烟脚本

### Day 2 秒杀主链路

- **Redis + Lua 原子预扣**：一次脚本调用完成库存校验、一人一单校验、库存扣减、已购用户记录与 `userId → orderNo` 幂等映射
- **数据库最终兜底**：消费订单时使用 `available_stock >= 1` 的 CAS 扣减，配合 CHECK 约束与 `(user_id, activity_id)` 唯一索引，防止超卖与重复订单
- **幂等提交**：同一用户重复抢同一活动返回同一个 `orderNo`；重复投递的消息按订单号幂等跳过
- **单用户限流**：Day 2 先实现按自然秒的固定窗口限流；Day 4 已升级为 Redis + Lua 滑动窗口（默认每用户每 1 秒最多 5 次，4290），详见下文
- **RabbitMQ 异步下单**：发布确认 + return 回调 + 等待确认超时；业务队列配置 DLX/DLQ；消息 JSON 序列化
- **手动 ACK 消费者**：字段校验、业务失败触发 Redis 补偿、系统异常本地退避重试、耗尽转死信队列
- **订单号生成**：`S + yyyyMMddHHmmss + 8 位日序列`，日序列由 Redis `INCR` 生成
- **订单查询**：单条订单查询（未落库时可返回 `QUEUED` 排队快照）与我的订单分页查询；只允许查看本人订单
- **管理端对账统计**：返回 DB/Redis 库存、Redis 已购人数与各状态订单数
- **订单表与初始化 SQL**：新增 `t_order`，初始化脚本支持重复执行
- **测试与验收（Day 2 阶段记录）**：当时 54 个测试（JUnit 5 + Mockito）+ Day 2 并发验收脚本（47 项检查）+ Day 1 冒烟回归；Day 5 后全量单测为 113 个，见下文“当前验证结果”

### Day 3 支付、关单与补偿

- **延迟关单队列（TTL + DLX）**：`seckill.order.delay.queue` 设置队列级 `x-message-ttl`（与 `pay-timeout` 一致），消息到期后经 DLX 路由到 `seckill.order.close.queue`
- **事务提交后发延迟消息**：订单创建成功后在 `afterCommit` 阶段发送延迟关单消息，避免消费者在订单事务提交前查不到订单；发送失败只记录日志，由兜底扫描托底
- **关单消费者**：手动 ACK；非法消息直接 NACK 到统一死信队列；关单异常本地退避重试，耗尽后进入死信队列
- **CAS 超时关单**：`status=0 AND expire_at <= now` 才允许关闭；同一数据库事务中回补 `t_seckill_coupon.available_stock`，失败则整体回滚
- **关单库存回补**：事务提交后执行 `restore_stock.lua`，通过 `seckill:compensate:{orderNo}` 幂等标记保证只回补一次；只恢复库存，不恢复 `users` 集合和 `userId → orderNo` 映射，即“回补库存但不恢复购买资格”
- **兜底扫描任务**：`OrderTimeoutFallbackTask` 每 15 秒扫描已过宽限期（默认 5 秒）的待支付订单，按批处理（默认 100 笔）；与延迟消息消费者的关单操作通过 CAS 保证只生效一次
- **模拟支付与发券**：支付入口用 `SELECT ... FOR UPDATE` 锁定订单行，关单入口用 CAS 更新；两者由 InnoDB 行锁串行化。支付成功在同一事务中更新订单状态并插入一张 `t_user_coupon`；重复支付幂等返回成功且不重复发券；已关闭/已过期支付返回 `6004`
- **我的优惠券**：分页查询本人优惠券（面值、状态、领取时间），支持 `UNUSED/USED/EXPIRED` 状态展示
- **时间精度修复**：`t_order.expire_at/paid_at/closed_at` 使用 `DATETIME(6)`；旧库初始化脚本包含可重复执行的 `ALTER TABLE` 升级语句，避免延迟消息早到时被误判为“无需关单”而丢消息
- **测试与验收（Day 3 阶段记录）**：当时 89 个单元测试（Day 1 17 + Day 2 37 + Day 3 35）、Day 3 全链路验收脚本 61 项检查、Day 1 冒烟回归 44 项；Day 5 后全量 113 个测试（Day 5 新增 2 个事务/快照测试）

### Day 4 稳定性与工程化

- **滑动窗口限流**：Lua 在 Redis 服务端取 `TIME`，以 `seckill:limit:user:{userId}` 的 ZSET 记录请求时间戳，先清理窗口外的成员，再按 `ZCARD` 判断是否达到阈值（默认 5 次 / 1 秒），最后一并写入成员与 `PEXPIRE`。判断和写入原子执行，不存在固定窗口的秒边界双倍突发；Redis 异常仍 fail-closed 返回 `5000`
- **活动管理与缓存失效**：管理端新增 `PUT /api/v1/admin/activities/{id}`，只允许修改标题、描述、时间、券名、面值与价格；公开查询仍走 Cache Aside（空值缓存 + 随机 TTL）。更新后删除活动缓存与空值缓存；缓存删除失败返回 `5000` 并记录 ERROR
- **防止更新覆盖库存**：活动更新改用显式 SQL 字段白名单，只更新可编辑字段，避免全实体 `updateById` 把并发消费者已扣减的 `available_stock` 写回旧值
- **traceId 贯穿请求**：`TraceIdFilter` 读取合法的 `X-Trace-Id` 或生成 32 位十六进制 ID，写入 MDC 与响应头；所有 `Result` 响应体携带 `traceId`，日志格式统一附加（控制台 pattern 中显示）
- **统一异常与参数校验**：补齐方法参数校验、媒体类型不支持、请求参数绑定等异常分支；Controller 增加 `@Validated` 与 `@Min/@Max/@Positive` 约束，异常统一为 `Result` JSON
- **Actuator 可观测性**：暴露 `health / info / metrics`；`/actuator/health` 汇总 db、redis、rabbit 等组件，`/actuator/metrics/http.server.requests` 可查看调用指标
- **统计对账增强**：`GET /api/v1/admin/activities/{id}/stats` 增加 `dbStockConsistent`（`total_stock == available_stock + pending + paid`）与 `redisStockConsistent`（Redis 库存 == DB 可用库存）；新增只读 SQL 脚本 `scripts/consistency-check.sql` 核对库存恒等式、孤儿数据与重复订单
- **竞态与边界**：抢购在 Lua 预扣成功后再次检查活动是否刚刚结束，若结束则回滚 Redis 预扣并返回 `6002`；Redis 库存键缺失时返回 `5000` 而非降级到数据库；Day 3 的支付/关单并发、关单后支付等场景继续由回归验收覆盖
- **测试与验收**：Day 4 新增/调整 22 个单测，当时全量 111 个（Day 5 新增 2 个后为 113 个）；`scripts/day4-acceptance-test.py` 59 项检查通过；数据库一致性 SQL 所有活动库存恒等式检查通过

### Day 5 压测、瓶颈分析与优化

- **压测工具链**：新增 `jmeter/seckill.jmx`、`scripts/day5-prepare-users.py`（批量准备独立用户与 token）和 `scripts/day5-run-load.py`（创建/预热活动、驱动 JMeter、解析 JTL、按失败类型分类、等待订单落库与 `pending` 归零、采样 Tomcat/Hikari/CPU/堆/RabbitMQ 队列）；`jmeter/users.csv` 含登录 token，已被 `.gitignore` 忽略
- **基线（Day 4 代码，Tomcat 默认 200 线程）**：100/300/500 并发各 4500 个请求；300/500 并发分别有 104/413 个请求因连接拒绝失败，失败集中在突发开始后的几十到几百毫秒；订单消息消费落库时间跨度约 39–46 秒，订单队列峰值约 3.8k–4.2k
- **瓶颈结论**：入口侧是 Tomcat 线程池/接入队列打满；消费侧是同一活动优惠券单行的库存扣减与关单回补行锁把订单落库串行化（`performance_schema` 显示扣减 UPDATE 平均约 52ms、锁等待累计约 686s）；统计接口多次独立读取不能构成一致快照；同时存在同机压测噪声
- **优化**：`OrderCreationService` 调整为先插入订单、再做库存 CAS 扣减（失败抛出业务异常整体回滚），成功日志从事务内移到 `OrderMessageConsumer` 事务提交后的成功分支；`ActivityStatsService.getStats` 增加只读 `REPEATABLE_READ` 事务；Tomcat 调整为 `max=800 / min-spare=100 / accept-count=1000 / acceptor-thread-count=4`；压测脚本增加失败分类与 `--settle-timeout` 结算核对
- **最终结果（v0.5.0/day5）**：100/300/500 并发成功率为 100%、99.69%（4486/4500，14 个连接拒绝）、96.56%（4345/4500，155 个连接拒绝），基线为 100%、97.69%（104 个拒绝）、90.82%（413 个拒绝）；吞吐与延迟受同机共享噪声影响（100 warm 约 789 req/s、300 约 737 req/s、500 约 1044 req/s），不宣称全面提升，也不代表生产容量
- **超卖专项**：库存 100、4500 次不同用户请求，恰好 100 个成功，其余 4400 个是业务售罄响应（无连接拒绝）；100 个订单最终全部关闭、库存恢复到 100
- **回归与验证**：`113` 个单测通过；Day 1/2/3/4 验收 44/47/61/59 全通过；一致性 SQL 覆盖活动 1–65 无异常；覆盖范围与限制（剩余连接拒绝、单行锁、单机短突发、无持续压测/故障注入）见 [docs/pressure-test-report.md](docs/pressure-test-report.md)

## 技术栈

| 类别 | 选型 | 说明 |
| --- | --- | --- |
| 语言 / 运行时 | Java 17 | Spring Boot 3 的最低 LTS 基线 |
| 框架 | Spring Boot 3.2.5 | Web、Validation、Actuator、AMQP |
| 持久层 | MyBatis-Plus 3.5.5 + MySQL 8.0.16+ | 分页插件；发布 CAS、库存 CAS 使用显式 SQL |
| 缓存 | Redis 6+（Compose 用 7.2） | StringRedisTemplate + Lua 脚本 |
| 消息队列 | RabbitMQ 3.13（Compose） | Publisher Confirm、Return、DLX/DLQ、手动 ACK |
| 认证 | 手写 JWT 拦截器 + jjwt 0.11.5 | 仅引入 spring-security-crypto 做 BCrypt |
| 可观测性 | Spring Boot Actuator + TraceIdFilter（MDC） | 健康检查、metrics、响应体/日志统一 traceId |
| 接口文档 | Knife4j 4.5.0（OpenAPI 3） | 访问 `/doc.html` |
| 构建 | Maven Wrapper（Maven 3.9.11） | 无需预装 Maven |
| 本地编排 | Docker Compose | MySQL 8.0、Redis 7.2、RabbitMQ 3.13 |
| 测试 | JUnit 5 + Mockito；Python 3 验收脚本；JMeter 5.6.3 | Python 验收脚本只使用标准库；Day 5 压测使用 JMeter |

> Day 2 起秒杀链路依赖 RabbitMQ。启动应用前请确认 `seckill-rabbitmq` 为 `healthy`；应用健康检查会包含 `db`、`redis`、`rabbit`、`diskSpace`、`ping` 等组件。Day 4 额外暴露 `/actuator/info` 与 `/actuator/metrics`，并支持通过 `X-Trace-Id` 客户端传入或自动生成请求 traceId。

## 架构速览

```text
客户端 / Knife4j / Actuator                 X-Trace-Id / 自动生成
      │ HTTP + JSON                              │
      ▼                                           ▼
TraceIdFilter（MDC + 响应头 + Result.traceId） ──▶ 访问日志
JWT 登录拦截器 ──▶ ADMIN 角色拦截器（仅 /api/v1/admin/**）
      │
      ▼
Controller ──▶ Service ──▶ Mapper ──▶ MySQL
   │              │
   │              ├──▶ Redis：活动/空值缓存、实时库存、users Set、
   │              │           幂等映射、QUEUED 快照、订单号序列、
   │              │           滑动窗口限流 ZSET、补偿标记
   │              │
   │              └──▶ RabbitMQ：
   │                   seckill.order.exchange → order.queue → OrderMessageConsumer
   │                                                        → OrderCreationService（库存 CAS + 订单落库）
   │
   │                   OrderCreationService ──afterCommit──▶ delay.exchange
   │                                                        → delay.queue（TTL）
   │                                                        → close.exchange → close.queue
   │                                                        → OrderCloseMessageConsumer
   │                                                        → OrderCloseService（关单 + DB 库存回补）
   │                                                                  │
   │                                                                  └─afterCommit─▶ restore_stock.lua（Redis 回补）
   │                   重试耗尽/非法消息 → dlx.exchange → dlq.queue
   │
   ├──▶ OrderTimeoutFallbackTask（定时兜底）──▶ OrderCloseService
   ├──▶ AdminActivityController：活动编辑 → 删除缓存 → 下次读取重建缓存
   └──▶ Actuator：health / info / metrics（http.server.requests 等）
```

完整的目标、流程、数据模型与一致性边界见 [docs/architecture.md](docs/architecture.md)。

## 快速开始

### 环境要求

- JDK 17+
- Docker + Docker Compose v2（也可使用本机 MySQL 8.0.16+、Redis 6+ 与 RabbitMQ）
- Python 3.8+（仅验收脚本和 Day 5 压测准备/执行脚本需要；可选）
- JMeter 5.6.3（可选，仅 Day 5 压测需要；`day5-run-load.py` 可用 `--jmeter-home` 指定）
- 不需要预装 Maven，仓库自带 Maven Wrapper

### 1. 启动中间件（Docker Compose）

```bash
cp .env.example .env          # PowerShell: if (-not (Test-Path .env)) { Copy-Item .env.example .env }
docker compose up -d
docker compose ps             # 等待 mysql、redis、rabbitmq 变为 healthy
```

RabbitMQ 管理台：<http://localhost:15672>，默认账号 `seckill` / `seckill123`（仅用于本地开发）。

首次初始化 MySQL 数据卷时会自动执行 [db/init.sql](db/init.sql)，创建 `seckill` 库、`t_user`、`t_activity`、`t_seckill_coupon`、`t_order`、`t_user_coupon` 五张业务表和默认管理员。

如果数据卷已经存在但缺少表（例如从 Day 1/Day 2 升级到 Day 3，需要补 `t_user_coupon` 表或把 `t_order` 时间列升级为 `DATETIME(6)`），手动执行初始化脚本：

```bash
# Linux / macOS / Git Bash
docker compose exec -T mysql mysql -uroot -proot123 --default-character-set=utf8mb4 < db/init.sql

# PowerShell
Get-Content .\db\init.sql -Raw | docker compose exec -T mysql mysql -uroot -proot123 --default-character-set=utf8mb4
```

> 需要彻底重置本地数据时执行 `docker compose down -v && docker compose up -d`（会清空数据）。验收脚本会写入测试用户与活动，请只在本地开发库运行。

### 2. 启动应用

```bash
./mvnw spring-boot:run
```

Windows PowerShell：

```powershell
.\mvnw.cmd spring-boot:run
```

默认连接 `localhost:3306`（用户 `root`、密码 `root123`）、`localhost:6379` 和 RabbitMQ `localhost:5672`（`seckill` / `seckill123`），与 Compose 默认值一致。如果本机端口被占用（例如 Windows 保留了某些端口段），可以用 `REDIS_PORT`、`RABBITMQ_PORT` 等环境变量覆盖；本文档的 Day 5 实测环境使用 Redis 16379、RabbitMQ 35672，验收脚本通过 `--redis-port 16379` 适配，RabbitMQ 管理台仍为 15672。启动成功后：

| 入口 | 地址 |
| --- | --- |
| Knife4j 接口文档 | http://localhost:8080/doc.html |
| OpenAPI JSON | http://localhost:8080/v3/api-docs |
| 健康检查 | http://localhost:8080/actuator/health |
| 应用信息 | http://localhost:8080/actuator/info |
| 指标 | http://localhost:8080/actuator/metrics |
| RabbitMQ 管理台 | http://localhost:15672 |

默认管理员（仅本地开发使用）：`admin` / `Admin@123456`。

> Day 3 的支付超时默认是 **30 秒**（`seckill.order.pay-timeout`，可用 `ORDER_PAY_TIMEOUT` 覆盖），方便本地观察延迟关单；生产环境建议设为 `30m`。该值同时是延迟队列的 `x-message-ttl`，修改后需要删除旧的 `seckill.order.delay.queue` 再重启（RabbitMQ 拒绝声明参数不同的同名队列）。

### 3. 在 IntelliJ IDEA 中打开并运行

本仓库可以直接作为 Maven 项目在 IntelliJ IDEA 中打开。

1. 先按上面的步骤启动 Docker Compose 中间件，确认三个容器均为 `healthy`。
2. 在 IDEA 中选择 **File > Open**，打开 `seckill` 文件夹（项目根目录，不是它的上级目录）。也可以从命令行启动 IDEA 并打开项目：

   ```powershell
   & 'D:\program\IntelliJ IDEA\bin\idea64.exe' 'C:\Users\31902\Documents\deepseek-harness\default-workspace\seckill'
   ```

   `idea64.exe` 的路径以本机实际安装位置为准。
3. 首次打开时如果提示信任项目，选择信任。若 Maven 项目没有自动导入，在项目视图中右键 `pom.xml` → **Add as Maven Project**，等待右下角依赖下载完成。
4. 配置 JDK 17：**File > Project Structure > Project**，SDK 选择 JDK 17（本机已有 `D:\Java\Java17`），Language level 选择 17；Maven 设置中保持使用项目自带的 Maven Wrapper（`Use Maven wrapper`）。
5. 打开 `src/main/java/com/example/seckill/SeckillApplication.java`，点击 `main` 方法左侧的绿色运行按钮。默认配置会直接连接 Docker Compose 的 MySQL（`localhost:3306`）、Redis（`localhost:6379`）与 RabbitMQ（`localhost:5672`），不需要设置 `DB_URL` 等环境变量。
6. 看到日志 `Started SeckillApplication` 后，访问 <http://localhost:8080/doc.html>。如果 Windows 控制台中文日志乱码，在运行配置的 VM options 中加入 `-Dfile.encoding=UTF-8`。
7. 需要跑验收时，在项目根目录执行 `python scripts/day2-acceptance-test.py`、`python scripts/day3-acceptance-test.py` 或 `python scripts/day4-acceptance-test.py`（应用需已启动）。脚本会写测试数据，详细参数见下文。

> IDEA 生成的 `.idea/` 目录和 `*.iml` 文件已在 `.gitignore` 中忽略，不会进入 Git。运行前确认没有其他进程占用 8080 端口。

### 4. 使用本机中间件（不用 Docker）

先创建库表并启动 MySQL、Redis、RabbitMQ：

```bash
mysql -uroot -p < db/init.sql
redis-server
# 另开终端启动 RabbitMQ，并按需创建带权限的本地账号
rabbitmq-server
```

系统通过环境变量读取连接配置，`.env` 文件只供 Docker Compose 使用，Spring Boot **不会**自动加载它。可在终端显式设置：

```powershell
$env:DB_URL = 'jdbc:mysql://127.0.0.1:3306/seckill?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true'
$env:DB_USERNAME = 'root'
$env:DB_PASSWORD = '<你的本机密码>'
$env:REDIS_HOST = '127.0.0.1'
$env:REDIS_PORT = '6379'
$env:RABBITMQ_HOST = '127.0.0.1'
$env:RABBITMQ_PORT = '5672'
$env:RABBITMQ_USERNAME = 'seckill'
$env:RABBITMQ_PASSWORD = 'seckill123'
$env:RABBITMQ_VHOST = '/'
.\mvnw.cmd spring-boot:run
```

| 环境变量 | 默认值 | 说明 |
| --- | --- | --- |
| `DB_URL` | `jdbc:mysql://localhost:3306/seckill?...` | JDBC 连接串 |
| `DB_USERNAME` | `root` | 数据库用户 |
| `DB_PASSWORD` | `root123` | 数据库密码 |
| `REDIS_HOST` | `localhost` | Redis 地址 |
| `REDIS_PORT` | `6379` | Redis 端口 |
| `RABBITMQ_HOST` | `localhost` | RabbitMQ 地址 |
| `RABBITMQ_PORT` | `5672` | AMQP 端口 |
| `RABBITMQ_USERNAME` | `seckill` | 应用连接的 RabbitMQ 用户 |
| `RABBITMQ_PASSWORD` | `seckill123` | 应用连接的 RabbitMQ 密码 |
| `RABBITMQ_VHOST` | `/` | vhost |
| `JWT_SECRET` | `change-me-seckill-dev-secret-key-2026-at-least-32-bytes` | HS256 签名密钥，**至少 32 字节**；生产环境必须覆盖 |
| `JWT_EXPIRE` | `24h` | Token 有效期 |
| `ORDER_PAY_TIMEOUT` | `30s` | 待支付截止时间，也是延迟关单队列 TTL；本地演示用 30s，生产建议 30m |

> Compose 通过 `RABBITMQ_DEFAULT_USER` / `RABBITMQ_DEFAULT_PASS` 创建 RabbitMQ 初始账号，应用读取的是 `RABBITMQ_USERNAME` / `RABBITMQ_PASSWORD`。使用本机 RabbitMQ 时，请确认这两个账号一致；如果修改了 Compose 的 MySQL 密码，也请同步设置应用的 `DB_PASSWORD`。

## 接口速览

| 方法 | 路径 | 权限 | 说明 |
| --- | --- | --- | --- |
| POST | `/api/v1/auth/register` | 公开 | 用户注册，角色固定为 USER |
| POST | `/api/v1/auth/login` | 公开 | 登录，返回 JWT |
| GET | `/api/v1/auth/me` | 登录 | 当前用户信息 |
| GET | `/api/v1/activities` | 公开 | 分页查询非草稿活动 |
| GET | `/api/v1/activities/{id}` | 公开 | 活动详情（Redis 缓存 + 实时库存） |
| POST | `/api/v1/admin/activities` | ADMIN | 创建活动与优惠券 |
| PUT | `/api/v1/admin/activities/{id}` | ADMIN | 编辑活动可编辑字段，更新后删除缓存（不修改库存） |
| POST | `/api/v1/admin/activities/{id}/publish` | ADMIN | 发布活动并预热 Redis 库存 |
| POST | `/api/v1/seckill/{activityId}/orders` | 登录 | 提交抢购请求，Redis 预扣后异步落库，返回 `QUEUED` |
| GET | `/api/v1/orders/{orderNo}` | 登录 | 查询本人订单；未落库且排队快照存在时返回 `QUEUED` |
| POST | `/api/v1/orders/{orderNo}/pay` | 登录 | 模拟支付；幂等成功，成功发一张优惠券；已关闭/已过期返回 `6004` |
| GET | `/api/v1/users/me/orders` | 登录 | 分页查询本人已落库订单，不含 `QUEUED` |
| GET | `/api/v1/users/me/coupons` | 登录 | 分页查询本人优惠券，按领取时间倒序 |
| GET | `/api/v1/admin/activities/{id}/stats` | ADMIN | 查看 DB/Redis 库存、订单统计及 `dbStockConsistent` / `redisStockConsistent` 一致性字段 |

- 业务结果统一返回 HTTP 200，由响应体 `code` 判断成功与否（`0` 为成功）；响应体额外包含 `traceId`，响应头同步返回 `X-Trace-Id`。
- 受保护接口请求头：`Authorization: Bearer <token>`。
- 抢购首次成功与重复提交均返回 `code=0`、`data.status=QUEUED`；重复提交返回同一订单号并带不同 `message`。抢购后请轮询订单查询接口等待落库。
- 单用户第 6 次抢购请求（1 秒滑动窗口内）返回 `4290`；Redis 限流失败时返回 `5000`（fail-closed）。
- Day 3 超时关单默认 30 秒；订单关闭后支付返回 `6004`，库存回补但用户购买资格保留，重复抢购仍返回原订单号。完整字段、校验规则、错误码与 curl 示例见 [docs/api.md](docs/api.md)。

## Redis Key 设计

| Key | 类型 | TTL | 用途 |
| --- | --- | --- | --- |
| `seckill:activity:{activityId}` | String（JSON） | 10 分钟 + 0~120 秒随机抖动 | 活动详情缓存 |
| `seckill:null:activity:{activityId}` | String | 60 秒 | 不存在活动的空值缓存，防穿透 |
| `seckill:stock:{activityId}` | String（整数） | 活动结束时间 - 当前时间 + 1 天，最少 60 秒 | 实时库存；发布时预热，Lua 预扣与回滚 |
| `seckill:users:{activityId}` | Set | 首次写入时设为库存 Key 的剩余 TTL，不续期 | 已购用户集合，一人一单 |
| `seckill:order:{activityId}:{userId}` | String | 与库存 Key 相同 | 用户资格/订单映射，幂等重复请求返回同一订单号 |
| `seckill:queued:{orderNo}` | String（userId） | 24 小时 | 抢购成功但订单尚未落库的排队快照，用于订单查询返回 `QUEUED` |
| `seckill:compensate:{orderNo}` | String | 24 小时 | 回滚/关单库存补回的共用幂等键，防止同一订单重复回补库存 |
| `seckill:seq:order:{yyyyMMdd}` | String（整数） | 2 天 | 订单号日序列，`INCR` 生成 |
| `seckill:limit:user:{userId}` | ZSET（成员为唯一请求 ID，score 为毫秒时间戳） | 1 秒窗口 + 1 秒余量 | 单用户滑动窗口限流，默认 5 次/秒 |

- 所有 Key 统一通过 `RedisKeys` 生成。
- 发布活动时会清理 `seckill:activity:{id}`、`seckill:null:activity:{id}` 和 `seckill:users:{id}`，再写入库存。
- 管理端编辑活动成功后会清理 `seckill:activity:{id}` 与 `seckill:null:activity:{id}`，下一次公开详情请求重建缓存；编辑不会修改库存字段。
- `seckill:order:{activityId}:{userId}` 是幂等与一人一单的第一层；数据库 `uk_user_activity` 是最终兜底。`seckill:queued:{orderNo}` 只服务于“已受理未落库”的查询体验，不参与最终一致性判断。
- `restore_stock.lua` 只增加库存并写补偿幂等标记，**不删除** `users` 集合和订单映射：超时关单回补库存，但不恢复购买资格。支付成功与库存/优惠券发放不再改动 Redis 库存。
- 限流 Lua 使用 Redis `TIME` 的毫秒时间，窗口外成员由 `ZREMRANGEBYSCORE` 清理，再以 `ZCARD` 判断是否达到阈值；判定与写入原子执行。

## 测试与验收

```bash
# 测试（不依赖外部 MySQL / Redis / RabbitMQ）
./mvnw test

# Day 1 端到端冒烟（需要应用已启动，默认访问 localhost:8080 和 localhost:6379）
python scripts/day1-smoke-test.py
python scripts/day1-smoke-test.py --redis-port 16379   # Redis 映射到 16379 时

# Day 2 端到端与并发验收（需要应用已启动；只访问 HTTP API 和
# RabbitMQ 管理 API http://localhost:15672，不直连 MySQL/Redis）
python scripts/day2-acceptance-test.py

# Day 3 支付、发券、超时关单、并发支付/关单与死信验收（约 35 秒，含一次 30 秒等待）
python scripts/day3-acceptance-test.py

# Day 4 稳定性与工程化验收（Actuator、traceId、缓存失效、滑动窗口、竞态）
python scripts/day4-acceptance-test.py
python scripts/day4-acceptance-test.py --redis-port 16379  # Redis 映射到 16379 时

# Day 5 压测（需要应用已启动、JMeter 5.6.3、JDK 17；先生成一次用户 CSV）
python -X utf8 scripts/day5-prepare-users.py --users 4500 --concurrency 32
python -X utf8 scripts/day5-run-load.py --threads 100 --loops 45 --label baseline-100 --settle-timeout 120
python -X utf8 scripts/day5-run-load.py --threads 300 --loops 15 --label optimized-v2-300 --settle-timeout 120
python -X utf8 scripts/day5-run-load.py --threads 500 --loops 9 --label optimized-v2-500 --settle-timeout 120

# Day 5 超卖专项（库存 100、4500 次不同用户请求）
python -X utf8 scripts/day5-run-load.py --threads 100 --loops 45 --stock 100 --label correctness-oversell-stock100 --settle-timeout 120
```

Day 5 压测报告、环境（本机端口映射、JDK 17）和完整复现步骤见 [docs/pressure-test-report.md](docs/pressure-test-report.md)。`day5-run-load.py` 会自动探测 `../.tmp/apache-jmeter-5.6.3` 与 JDK 17，也可用 `--jmeter-home`、`--java-home`、`--users-csv` 覆盖；`jmeter/users.csv` 含 token，不进入仓库。

Day 4 验收结束后可执行只读 SQL 核对库存恒等式与孤儿数据（Windows 可加 `--table` 查看表格；脚本只读，不会修改数据）：

```bash
docker compose exec -T mysql mysql -uroot -proot123 --default-character-set=utf8mb4 --table seckill < scripts/consistency-check.sql
```

Windows 下将 `./mvnw` 替换为 `.\mvnw.cmd`。Day 2 脚本常用参数：

```bash
python scripts/day2-acceptance-test.py --help
python scripts/day2-acceptance-test.py --users 200 --stock 100
python scripts/day2-acceptance-test.py --skip-rabbit
```

`--base-url`、`--admin-username`、`--admin-password`、`--users`（默认 200）、`--stock`（默认 100）、`--worker-threads`（默认 16）、`--rabbit-management-url`（默认 `http://127.0.0.1:15672`）、`--rabbit-user`、`--rabbit-password`、`--skip-rabbit`。`--users` 必须大于等于 `--stock`；脚本会写入测试用户和活动，且不做数据清理。

Day 3 脚本常用参数（同样默认访问 8080 和 RabbitMQ 管理台，不直连 MySQL/Redis；完整参数见 `--help`）：

```bash
python scripts/day3-acceptance-test.py --help
python scripts/day3-acceptance-test.py --delay-ttl-ms 30000
python scripts/day3-acceptance-test.py --skip-rabbit
```

脚本会创建测试用户、活动与订单，等待订单接近 `expire_at` 后并发触发支付/关单，并轮询订单终态（关单等待最长约 40 秒，整个脚本通常约 35 秒），最后向死信队列故意注入一条非法消息（不做数据清理）。若修改 `pay-timeout`，需要同步传入 `--delay-ttl-ms`。

> Day 2 脚本会检查订单队列和死信队列均为空。若刚跑过 Day 3，请先清空管理台中的 `seckill.order.dlx.queue`（或先跑 Day 2 再跑 Day 3）；否则 Day 2 会在队列检查项失败。这是验收脚本的测试约定，不是业务缺陷。

Day 4 脚本默认通过 API 与 Redis TCP 端口完成验收，可用 `--base-url`、`--redis-host`、`--redis-port`、`--admin-username`、`--admin-password` 等参数覆盖，不需要 RabbitMQ 管理 API。若应用使用了非默认 `pay-timeout`，请同步传入 `--pay-timeout-seconds`。

当前验证结果（2026-12-26，v0.5.0/day5）：

- **测试**：`113` 个 JUnit 测试全部通过（Day 1 基础 17 + Day 2 37 + Day 3 35 + Day 4 22 + Day 5 2：事务顺序/回滚注解与统计只读事务快照）。
- **Day 4 验收**：`59/59` 项检查通过（约 17 秒）。覆盖健康检查/info/metrics、traceId 与统一异常、参数校验、空值缓存与随机 TTL、缓存命中/失效、管理端编辑活动、滑动窗口 4290、并发编辑与抢购库存一致、活动结束边界、Redis 库存键缺失安全失败。
- **Day 3 回归**：`61/61` 项检查通过，支付幂等/并发、延迟关单（0.0s）、资格保留与 DLQ 均通过。
- **Day 2 验收**：`47/47` 项检查通过（清理 Day 3 故意注入的 DLQ 消息后复跑）。200 并发用户抢 100 库存，成功 100、售罄 100，订单号与用户均唯一；Day 2 历史记录见 [docs/day2-report.md](docs/day2-report.md)。
- **Day 1 回归**：`44/44` 项冒烟检查通过（本机 Redis 端口 16379 下运行）。
- **一致性核对**：`scripts/consistency-check.sql` 对活动 1–65 核对，所有活动 `stock_identity=OK`、`stock_range=OK`，孤儿订单/优惠券/活动、重复活跃订单、重复发券检查均 0 行。
- **Day 5 压测**：100/300/500 并发各 4500 个请求，v0.5.0 最终配置成功率为 100% / 99.69% / 96.56%；超卖专项库存 100 最终恰好 100 个成功；详细数据、吞吐波动与未解决瓶颈见 [docs/pressure-test-report.md](docs/pressure-test-report.md)。
- **环境**：Windows 单机（JMeter、应用、MySQL、Redis、RabbitMQ 同机），MySQL 8.0.46、Redis 7.2、RabbitMQ 3.13；本机端口映射 Redis 16379、RabbitMQ 35672、管理台 15672，应用使用 JDK 17，健康检查所有组件为 `UP`。
- 详细证据、复现命令与已知限制见 [docs/pressure-test-report.md](docs/pressure-test-report.md)、[docs/day4-report.md](docs/day4-report.md)、[docs/day3-report.md](docs/day3-report.md) 和 [docs/day1-report.md](docs/day1-report.md)。

> 说明：Day 1–Day 4 脚本是功能/并发正确性验收脚本，不是持续压测工具；Day 5 用 JMeter 增加了一次性 100/300/500 并发突发压测、资源监控和压测报告，但仍是单机短时测试，不能替代长时间稳定性压测、容量规划或真实故障注入。

## 项目结构

```text
seckill/
├── docker-compose.yml        # MySQL + Redis + RabbitMQ 本地编排
├── db/init.sql               # 建库建表 + 管理员种子（可重复执行）
├── pom.xml                   # Maven 工程
├── mvnw / mvnw.cmd / .mvn/   # Maven Wrapper
├── jmeter/
│   └── seckill.jmx            # Day 5 JMeter 压测计划（jmeter/users.csv 不入库）
├── scripts/
│   ├── day1-smoke-test.py    # Day 1 端到端冒烟脚本
│   ├── day2-acceptance-test.py # Day 2 功能 + 并发 + RabbitMQ 验收脚本
│   ├── day3-acceptance-test.py # Day 3 支付/发券/延迟关单/并发与死信验收脚本
│   ├── day4-acceptance-test.py # Day 4 稳定性、缓存、限流与竞态验收脚本
│   ├── day5-prepare-users.py # Day 5 批量注册/登录并生成压测用户 CSV
│   ├── day5-run-load.py      # Day 5 创建活动、执行 JMeter、监控与结算核对
│   └── consistency-check.sql # DB 库存恒等式、孤儿数据与重复订单只读核对
├── src/main/java/com/example/seckill/
│   ├── SeckillApplication.java
│   ├── common/               # Result、ErrorCode、状态枚举、BizException、全局异常处理、TraceContext
│   ├── config/               # Web、MyBatis-Plus、Jackson、OpenAPI、Redis/Lua、订单/限流配置、健康检查、TraceIdFilter
│   ├── controller/           # 认证、活动、秒杀、订单/支付、优惠券、管理端活动与统计接口
│   ├── dto/                  # 请求对象与参数校验
│   ├── entity/               # User / Activity / SeckillCoupon / Order / UserCoupon
│   ├── mapper/               # MyBatis-Plus Mapper（发布 CAS、库存 CAS、订单 CAS/支付/过期查询）
│   ├── mq/                   # RabbitMQ 拓扑、订单与延迟关单消息、生产者、消费者、afterCommit 监听器
│   ├── security/             # JWT 工具、上下文、拦截器
│   ├── service/              # 认证、活动、Lua 秒杀、限流、订单号、订单创建/支付/关单/查询、统计、优惠券查询
│   ├── task/                 # OrderTimeoutFallbackTask（超时关单兜底扫描）
│   ├── util/                 # Redis Key 统一定义
│   └── vo/                   # 响应对象
├── src/main/resources/
│   ├── application.yml
│   └── lua/                  # seckill.lua、rollback.lua、rate_limit.lua、restore_stock.lua
├── src/test/java/            # JUnit 5 + Mockito 测试（113 个）
└── docs/
    ├── learning-guide.md     # 给自己看的详细学习手册
    ├── backend-fundamentals.md # 后端基础知识与项目映射
    ├── resume-project.md     # 简历项目描述与面试表达
    ├── api.md                # 接口文档
    ├── architecture.md       # 架构与设计说明
    ├── pressure-test-report.md # Day 5 压测、瓶颈分析、优化对比与正确性验证
    ├── day1-report.md        # Day 1 验收报告（历史）
    ├── day2-report.md        # Day 2 验收报告（历史）
    ├── day3-report.md        # Day 3 验收报告
    └── day4-report.md        # Day 4 验收报告
```

## 关键设计取舍

- **单体分层，不拆微服务**：秒杀、订单、活动都在一个进程内，通过 `controller / service / mapper` 与业务域划分模块；一个进程内事务边界清晰、本地调试成本低。当前数据量下拆微服务带来的是分布式事务、链路追踪与联调成本，而不是业务收益；未来可沿“活动、秒杀、订单”拆分，但需要先补上消息可靠性、对账与链路追踪。
- **JWT 校验不用 Spring Security 全家桶**：拦截器显式列出公开路径与管理端 `/api/v1/admin/**`，调试成本低；只使用 `spring-security-crypto` 的 `BCryptPasswordEncoder`。
- **详情缓存 Cache Aside + 空值缓存 + 随机 TTL**：缓存不存在时回源数据库并短 TTL 缓存空值；TTL 加随机抖动；Redis 异常时降级查库，读链路不因缓存故障整体不可用。Day 4 的活动编辑走“先写数据库、成功后删除缓存”，删除失败返回 `5000` 并记录错误，不会用更新缓存代替删除。
- **活动更新只写白名单字段**：`updateActivity` 使用显式 SQL 只更新标题/描述/时间/券名/面值/价格，不写 `available_stock`、`total_stock` 等库存字段。此前测试发现全实体 `updateById` 会把并发消费已扣减的库存覆盖回旧值，最终改为 mapper 字段白名单更新，并用单测锁定。
- **库存三层防线**：Redis+Lua 做高并发预扣，数据库 CAS 扣减与 `CHECK` 约束兜底，`uk_user_activity` 唯一索引保证一人一单最终一致。竞态路径是 Redis 先扣、异步落库，因此系统正常时看到的 `QUEUED` 不是订单已创建，而是请求已受理。
- **写订单异步化**：抢购接口只做限流、时间校验、Lua 预扣与消息发送，不在 HTTP 线程里直接写订单库；RabbitMQ 消费者在消费线程中异步完成库存 CAS 与订单插入。这样能削峰，但必须同时处理确认超时、消费失败、重复消费与死信。
- **发布不是 DB 与 Redis 的原子事务**：先把状态 CAS 从草稿改为已发布并提交，再预热 Redis；Redis 异常时补偿回滚状态。极端进程崩溃窗口、补偿失败会留下需要人工核对的状态，日志中已明确标记；更可靠的本地消息表/对账方案放在后续迭代。这一取舍会在 [docs/architecture.md](docs/architecture.md) 中展开。
- **滑动窗口限流**：单用户以 1 秒滑动窗口限制请求次数，Lua 用 Redis `TIME`、ZSET 清理窗口外成员并检查基数，判断与记录在同一个原子脚本内完成；相比固定窗口没有秒边界双倍突发。代价是每个用户一个 ZSET，成员数量受窗口内请求数限制，且仍不做全局限流、IP 限流或活动总 QPS 控制。
- **traceId + 可观测性**：所有 HTTP 请求经过 `TraceIdFilter`，客户端可传入合法 `X-Trace-Id` 或自动生成；traceId 注入 MDC 与响应头，响应体 `Result.traceId` 和日志行都能关联同一次请求。健康检查已包含 db/redis/rabbit，Actuator metrics 提供 HTTP 请求计数与耗时。
- **延迟关单做“双保险”**：订单事务提交后发送 TTL + DLX 延迟消息作为主路径；定时兜底扫描处理消息发送失败或丢失。两者共用 `OrderCloseService` 的 CAS 关单，数据库保证只会关闭一次。代价是支付时限由队列 TTL 决定、修改配置要重建队列，且数据量增长后扫描表需要合适索引/分片。
- **关单的 DB 与 Redis 回补不做分布式事务**：DB 中“CAS 关单 + 库存回补”在同一事务；Redis 回补放到 `afterCommit`，用补偿标记防重。这样不会出现 DB 未关单但 Redis 先加库存的不可逆错误；Redis 失败时宁可让 Redis 库存偏低并记录待对账，也不把已提交的关单回滚。
- **支付与关单用数据库行锁 + CAS 串行化**：支付入口先 `SELECT ... FOR UPDATE` 再按状态与 `expire_at` 判断；关单入口直接执行 `UPDATE ... WHERE status=0 AND expire_at <= now`。两者都会锁定同一订单行，因此并发时只会产生一个终态；已支付订单重复支付直接幂等返回，不在事务中重复插券；`t_user_coupon.order_no` 唯一索引是发券幂等的最后防线。
- **Day 5 的订单事务顺序与统计快照**：`OrderCreationService.createOrder` 仍在一个 `@Transactional(rollbackFor = Exception.class)` 中完成“插入订单 + 库存 CAS 扣减”，先插订单再扣库存，库存不足仍由业务异常回滚全部写入；成功日志移到消费者事务返回之后，避免在事务内做日志 IO。`ActivityStatsService.getStats` 用只读 `REPEATABLE_READ` 事务读取 DB 库存与各状态订单数，修复了基线压测中统计数字因多次独立读取而出现“瞬时不一致”；Redis 仍是一个独立存储，跨存储比较仍需 `settled` 等待或对账。
- **Day 5 的 Tomcat 接入参数与单行锁取舍**：基线 100 并发时 Tomcat 200 线程打满、300/500 并发出现突发连接拒绝，最终将 `threads.max` 调到 800、`min-spare` 100、`accept-count` 1000、`acceptor-thread-count` 4；拒绝数下降但没有清零，说明仅加线程不是根治。消费侧真正的串行点是同一活动优惠券行的库存扣减/关单回补锁，压测显示它比连接池更早成为瓶颈，因此没有盲目加大连接池或消费者并发，而是在报告中明确列为后续优化方向（批量/分片/更短锁持有时间）。

## 已知限制

- **支付是模拟实现**：没有接入真实支付渠道、回调验签、对账与退款；优惠券只完成“支付成功发一张、幂等查询”，没有核销/使用、过期、折扣计算与按活动退款。订单列表仍不包含还在排队的 `QUEUED` 订单。
- 发送确认超时存在经典的不确定窗口：客户端认为发送失败并回滚 Redis，但 Broker 实际可能已收消息；当前依靠消费幂等、订单唯一索引与库存 CAS 防止重复订单/超卖，但不保证 Redis 库存与订单数量绝对一致，后续需要本地消息表/Outbox 与对账修复。
- 消费者遇到系统异常会本地重试，耗尽后进入 DLQ，且不自动回滚 Redis 预扣（数据库事务状态不确定）；延迟关单消息重试耗尽或字段非法也会进入统一 DLQ，但当前没有死信自动重放、告警与运维页面。
- 关单后的 Redis 库存回补在数据库事务提交后执行，是 best-effort：失败会按配置重试并记录 ERROR，但不会回滚已提交的数据库关单，也不会自动补齐；Redis 库存键不存在或 Redis 长时间不可用时需要人工/定时对账（数据库库存已正确回补）。
- `seckill.order.delay.queue` 的 TTL 是**队列级参数**（不是每条消息单独设置）；`pay-timeout` 是全局配置，修改后需要停止应用并删除旧队列再重启，否则 RabbitMQ 会因队列参数不一致拒绝声明。所有订单使用同一支付时限，不能按订单设置不同的延迟时间。
- 兜底扫描任务每 15 秒扫描一次（可配置），最小关闭延迟 = 到期时间 + 宽限期（默认 5 秒）。多实例部署时每个实例都会扫描，依赖关单 CAS 保证同一订单只关闭/回补一次，没有额外的分布式调度锁。
- 活动状态 2（已结束）尚无定时任务自动迁移，目前只体现为枚举、发布校验与抢购时的时间/状态判断；也没有活动结束后的自动对账。
- 无退出登录、Token 刷新/吊销机制；JWT 在有效期内有效。无 CORS 配置；Knife4j 与 Actuator 默认无认证，仅适合本地/内网开发环境。
- 管理端支持创建、编辑、发布与统计；编辑仅允许标题、描述、时间、券名、面值和价格，不支持库存调整、下架、删除或历史版本。已发布活动不能修改开始/结束时间；编辑不修改订单、优惠券库存与用户券。
- 活动详情缓存与数据库之间是最终一致；Redis 不可用时详情展示数据库库存快照，但抢购与限流会 fail-closed 返回 5000，不降级到数据库抢购。若 Redis 数据丢失，`users`/`order` 幂等键也可能丢失，最终仍由数据库唯一索引与库存 CAS 兜底。
- 更新活动后删除缓存失败会返回 `5000`，但数据库已经提交；此时缓存可能在 TTL 到期前保持旧值，需要重试编辑或等待过期。该行为已在文档中注明，没有引入删除重试队列。
- 限流为单用户 1 秒滑动窗口，不是全局/活动级或 IP 级限流；统计接口的 DB 计数在只读 `REPEATABLE_READ` 事务中读取，但 Redis 库存仍是一次独立读取，`dbStockConsistent`/`redisStockConsistent` 只表示读取时刻的比较结果：在途消息、关单 `afterCommit` 回补等跨存储时序下仍可能短暂为 `false`。
- `scripts/consistency-check.sql` 只能核对数据库内部恒等式，无法读取 Redis；Redis 与数据库的库存一致性需结合 stats 接口或验收脚本按快照比较。
- 日志默认 `com.example.seckill: info`；本地需要排查时可临时调回 `debug` 查看 SQL。traceId 仅用于单服务日志关联，尚未接入 Prometheus 指标抓取、分布式链路追踪（如 OpenTelemetry）。
- 验收脚本不是持续压测/故障注入工具：Day 2 并发场景只验证一次性并发一致性；Day 3 脚本验证了超时关单、并发支付/关单、重复关单和非法关单进 DLQ；Day 4 脚本验证了异常、缓存、滑动窗口与竞态边界；Day 5 新增同机一次性 JMeter 100/300/500 突发压测和超卖专项，但仍然是单机短时测试：300/500 并发仍分别有 14/155 个初始连接拒绝，消费侧受单活动优惠券行锁限制，吞吐波动大且没有多轮统计；没有断网、杀 Broker、杀数据库等真实故障注入，也没有长时间稳定性与容量拐点测试。

## 后续迭代

- **可靠性增强**：本地消息表/Outbox（覆盖订单落库、延迟消息发送）、消息确认超时核账、DLQ 重放与管理页面、Redis/数据库库存与优惠券对账修复任务。
- **支付与优惠券**：接入真实支付渠道与回调验签、退款/关单对账；优惠券核销、过期、折扣计算与用户券状态流转。
- **结束与对账**：活动结束定时任务、Redis/数据库库存与订单对账、异常修复脚本；多实例下的调度与告警。
- **限流与安全**：全局/活动级 QPS、IP/用户维度组合限流；生产环境关闭或保护 Knife4j、Actuator 与 RabbitMQ 管理台。
- **观测与压测**：接入 Prometheus 指标抓取和基于 traceId 的完整链路追踪；在 Day 5 已完成同机一次性突发压测和 P95/P99 观测的基础上，补持续/混合场景压测、独立压测机、多轮统计、真实故障注入，并继续优化接入层拒绝和单活动优惠券行锁（批量扣减/分片/更短事务）。
- **交付与面试准备**：部署说明、项目复盘、简历描述与追问演练（详见 [docs/learning-guide.md](docs/learning-guide.md) 与 [docs/resume-project.md](docs/resume-project.md)）。
