# Seckill System · 秒杀系统

一个面向校招/实习后端岗位的完整秒杀项目：采用 Spring Boot 单体分层架构，聚焦高并发场景下的库存一致性、幂等与可靠性设计。

> 当前进度：**Day 1–Day 3 已完成**。Day 2 接入 Redis + Lua 原子预扣、一人一单、幂等下单映射、单用户限流、RabbitMQ 异步创建订单与订单查询；Day 3 加入模拟支付与发券、TTL + DLX 延迟关单、关单后的 DB/Redis 库存回补、兜底扫描和死信处理。项目已在 Docker Compose（MySQL 8.0 + Redis 7.2 + RabbitMQ 3.13）下完成真实验收：**89 个单元测试通过、Day 3 验收 61/61 通过、Day 1 冒烟回归 44/44 通过**（Day 2 验收 47/47 为 Day 2 阶段记录）；Day 3 首轮发现 `DATETIME` 秒级精度会让延迟关单消息早到并被 ACK，已改为 `DATETIME(6)` 后复验通过。Day 3 详细记录见 [docs/day3-report.md](docs/day3-report.md)。

## 文档怎么读

文档按读者分为两类，并保留每日验收记录与技术参考：

| 文档 | 适合谁 | 内容 |
| --- | --- | --- |
| [docs/learning-guide.md](docs/learning-guide.md) | **给我自己看** | 从业务问题到代码实现的学习手册：每个设计为什么这样做、怎么做到、如何验证、面试怎么讲 |
| [docs/resume-project.md](docs/resume-project.md) | **简历 / 面试官** | PROJECT 经历写法、核心亮点、量化结果、面试讲述提纲 |
| [docs/architecture.md](docs/architecture.md) | 技术参考 | 架构图、请求流程、数据模型、Redis/Lua、一致性与失败处理 |
| [docs/api.md](docs/api.md) | 技术参考 / 联调 | 全部接口、参数、响应、错误码与调用示例 |
| [docs/day3-report.md](docs/day3-report.md) | 验收记录 | Day 3 验收证据、延迟关单精度问题复盘、复现步骤 |
| [docs/day2-report.md](docs/day2-report.md) | 验收记录 | Day 2 并发与异步订单验收（历史） |
| [docs/day1-report.md](docs/day1-report.md) | 验收记录 | Day 1 基础工程与缓存验收（历史） |

## 已实现能力

### Day 1 基础能力

- 统一响应 `Result{code, message, data, timestamp}`、全局异常处理、Jakarta Validation 参数校验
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
- **单用户限流**：Lua 实现按自然秒的固定窗口限流，默认每用户每秒最多 5 次抢购请求（4290）
- **RabbitMQ 异步下单**：发布确认 + return 回调 + 等待确认超时；业务队列配置 DLX/DLQ；消息 JSON 序列化
- **手动 ACK 消费者**：字段校验、业务失败触发 Redis 补偿、系统异常本地退避重试、耗尽转死信队列
- **订单号生成**：`S + yyyyMMddHHmmss + 8 位日序列`，日序列由 Redis `INCR` 生成
- **订单查询**：单条订单查询（未落库时可返回 `QUEUED` 排队快照）与我的订单分页查询；只允许查看本人订单
- **管理端对账统计**：返回 DB/Redis 库存、Redis 已购人数与各状态订单数
- **订单表与初始化 SQL**：新增 `t_order`，初始化脚本支持重复执行
- **测试与验收（Day 2 阶段记录）**：当时 54 个测试（JUnit 5 + Mockito）+ Day 2 并发验收脚本（47 项检查）+ Day 1 冒烟回归；Day 3 加入后全量单测为 89 个，见下文“当前验证结果”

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
- **测试与验收**：89 个单元测试（Day 1 17 + Day 2 37 + Day 3 35）、Day 3 全链路验收脚本 61 项检查、Day 1 冒烟回归 44 项

## 技术栈

| 类别 | 选型 | 说明 |
| --- | --- | --- |
| 语言 / 运行时 | Java 17 | Spring Boot 3 的最低 LTS 基线 |
| 框架 | Spring Boot 3.2.5 | Web、Validation、Actuator、AMQP |
| 持久层 | MyBatis-Plus 3.5.5 + MySQL 8.0.16+ | 分页插件；发布 CAS、库存 CAS 使用显式 SQL |
| 缓存 | Redis 6+（Compose 用 7.2） | StringRedisTemplate + Lua 脚本 |
| 消息队列 | RabbitMQ 3.13（Compose） | Publisher Confirm、Return、DLX/DLQ、手动 ACK |
| 认证 | 手写 JWT 拦截器 + jjwt 0.11.5 | 仅引入 spring-security-crypto 做 BCrypt |
| 接口文档 | Knife4j 4.5.0（OpenAPI 3） | 访问 `/doc.html` |
| 构建 | Maven Wrapper（Maven 3.9.11） | 无需预装 Maven |
| 本地编排 | Docker Compose | MySQL 8.0、Redis 7.2、RabbitMQ 3.13 |
| 测试 | JUnit 5 + Mockito；Python 3 验收脚本 | 脚本只使用标准库 |

> Day 2 起秒杀链路依赖 RabbitMQ。启动应用前请确认 `seckill-rabbitmq` 为 `healthy`；应用健康检查会包含 `db`、`redis`、`rabbit`、`diskSpace`、`ping` 等组件。

## 架构速览

```text
客户端 / Knife4j
      │ HTTP + JSON
      ▼
JWT 登录拦截器 ──▶ ADMIN 角色拦截器（仅 /api/v1/admin/**）
      │
      ▼
Controller ──▶ Service ──▶ Mapper ──▶ MySQL
   │              │
   │              ├──▶ Redis：活动/空值缓存、实时库存、users Set、
   │              │           幂等映射、QUEUED 快照、订单号序列、限流计数、补偿标记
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
   └──▶ OrderTimeoutFallbackTask（定时兜底）──▶ OrderCloseService
   └──▶ Actuator：MySQL / Redis / RabbitMQ / Disk 健康检查
```

完整的目标、流程、数据模型与一致性边界见 [docs/architecture.md](docs/architecture.md)。

## 快速开始

### 环境要求

- JDK 17+
- Docker + Docker Compose v2（也可使用本机 MySQL 8.0.16+、Redis 6+ 与 RabbitMQ）
- Python 3.8+（仅验收脚本需要；可选）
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

默认连接 `localhost:3306`（用户 `root`、密码 `root123`）、`localhost:6379` 和 RabbitMQ `localhost:5672`（`seckill` / `seckill123`），与 Compose 默认值一致。启动成功后：

| 入口 | 地址 |
| --- | --- |
| Knife4j 接口文档 | http://localhost:8080/doc.html |
| OpenAPI JSON | http://localhost:8080/v3/api-docs |
| 健康检查 | http://localhost:8080/actuator/health |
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
7. 需要跑验收时，在项目根目录执行 `python scripts/day2-acceptance-test.py` 或 `python scripts/day3-acceptance-test.py`（应用需已启动）。脚本会写测试数据，详细参数见下文。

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
| POST | `/api/v1/admin/activities/{id}/publish` | ADMIN | 发布活动并预热 Redis 库存 |
| POST | `/api/v1/seckill/{activityId}/orders` | 登录 | 提交抢购请求，Redis 预扣后异步落库，返回 `QUEUED` |
| GET | `/api/v1/orders/{orderNo}` | 登录 | 查询本人订单；未落库且排队快照存在时返回 `QUEUED` |
| POST | `/api/v1/orders/{orderNo}/pay` | 登录 | 模拟支付；幂等成功，成功发一张优惠券；已关闭/已过期返回 `6004` |
| GET | `/api/v1/users/me/orders` | 登录 | 分页查询本人已落库订单，不含 `QUEUED` |
| GET | `/api/v1/users/me/coupons` | 登录 | 分页查询本人优惠券，按领取时间倒序 |
| GET | `/api/v1/admin/activities/{id}/stats` | ADMIN | 查看 DB/Redis 库存与订单统计，用于对账验收 |

- 业务结果统一返回 HTTP 200，由响应体 `code` 判断成功与否（`0` 为成功）。
- 受保护接口请求头：`Authorization: Bearer <token>`。
- 抢购首次成功与重复提交均返回 `code=0`、`data.status=QUEUED`；重复提交返回同一订单号并带不同 `message`。抢购后请轮询订单查询接口等待落库。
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
| `seckill:limit:user:{userId}:{epochSecond}` | String（整数） | 约 2 秒 | 单用户自然秒固定窗口限流计数 |

- 所有 Key 统一通过 `RedisKeys` 生成。
- 发布活动时会清理 `seckill:activity:{id}`、`seckill:null:activity:{id}` 和 `seckill:users:{id}`，再写入库存。
- `seckill:order:{activityId}:{userId}` 是幂等与一人一单的第一层；数据库 `uk_user_activity` 是最终兜底。`seckill:queued:{orderNo}` 只服务于“已受理未落库”的查询体验，不参与最终一致性判断。
- `restore_stock.lua` 只增加库存并写补偿幂等标记，**不删除** `users` 集合和订单映射：超时关单回补库存，但不恢复购买资格。支付成功与库存/优惠券发放不再改动 Redis 库存。

## 测试与验收

```bash
# 测试（不依赖外部 MySQL / Redis / RabbitMQ）
./mvnw test

# Day 1 端到端冒烟（需要应用已启动，默认访问 localhost:8080 和 localhost:6379）
python scripts/day1-smoke-test.py

# Day 2 端到端与并发验收（需要应用已启动，默认访问 localhost:8080、
# MySQL 3306、Redis 6379，以及 RabbitMQ 管理 API http://localhost:15672）
python scripts/day2-acceptance-test.py

# Day 3 支付、发券、超时关单、并发支付/关单与死信验收（约 35 秒，含一次 30 秒等待）
python scripts/day3-acceptance-test.py
```

Windows 下将 `./mvnw` 替换为 `.\mvnw.cmd`。Day 2 脚本常用参数：

```bash
python scripts/day2-acceptance-test.py --help
python scripts/day2-acceptance-test.py --users 200 --stock 100
python scripts/day2-acceptance-test.py --skip-rabbit
```

`--base-url`、`--admin-username`、`--admin-password`、`--users`（默认 200）、`--stock`（默认 100）、`--worker-threads`（默认 16）、`--rabbit-management-url`（默认 `http://127.0.0.1:15672`）、`--rabbit-user`、`--rabbit-password`、`--skip-rabbit`。`--users` 必须大于等于 `--stock`；脚本会写入测试用户和活动，且不做数据清理。

Day 3 脚本常用参数（同样默认访问 8080、MySQL 3306、Redis 6379、RabbitMQ 管理台；完整参数见 `--help`）：

```bash
python scripts/day3-acceptance-test.py --help
python scripts/day3-acceptance-test.py --delay-ttl-ms 30000
python scripts/day3-acceptance-test.py --skip-rabbit
```

脚本会创建测试用户、活动与订单，等待订单接近 `expire_at` 后并发触发支付/关单，并轮询订单终态（关单等待最长约 40 秒，整个脚本通常约 35 秒），最后向死信队列故意注入一条非法消息（不做数据清理）。若修改 `pay-timeout`，需要同步传入 `--delay-ttl-ms`。

当前验证结果：

- **测试**：`89` 个 JUnit 测试全部通过（Day 1 基础 17 + Day 2 37 + Day 3 35：支付、关单、库存回补、优惠券查询、延迟关单生产者/消费者/提交后监听器/兜底任务）。
- **Day 3 验收**：`61/61` 项检查通过（2026-12-24，v0.3.0）。覆盖支付成功发券、重复支付幂等、并发支付/关单竞争只有一种终态、延迟关单在到期后 5 秒内触发（实测延迟 0.0s）、关单后 DB/Redis 库存同时回补且购买资格保留、重复关单不重复回补、非法关单消息进入统一 DLQ；首次运行暴露的 `DATETIME` 精度问题与修复经过见验收报告。
- **Day 1 回归**：`44/44` 项冒烟检查通过（v0.3.0）。
- **Day 2 验收**：`47/47` 项检查通过（Day 2 阶段记录）。默认场景 200 并发用户抢 100 库存，耗时约 0.52 秒，成功 100、售罄 100；100 个订单号与用户均唯一，数据库 `available_stock=0`，无负库存。
- **环境**：Windows + Docker Compose，MySQL 8.0.46、Redis 7.2-alpine、RabbitMQ 3.13-management-alpine，三个容器均为 `healthy`；应用使用默认连接参数启动，健康检查所有组件为 `UP`。
- 详细证据、消息拓扑检查、复现命令与已知限制见 [docs/day3-report.md](docs/day3-report.md)；Day 2 见 [docs/day2-report.md](docs/day2-report.md)；Day 1 历史记录见 [docs/day1-report.md](docs/day1-report.md)。

> 说明：`day1-smoke-test.py` 与 `day2-acceptance-test.py` 是验收脚本，不是持续压测工具；Day 2 脚本的 200 并发场景用于验证/演练并发一致性，不能替代长期压测与容量评估。

## 项目结构

```text
seckill/
├── docker-compose.yml        # MySQL + Redis + RabbitMQ 本地编排
├── db/init.sql               # 建库建表 + 管理员种子（可重复执行）
├── pom.xml                   # Maven 工程
├── mvnw / mvnw.cmd / .mvn/   # Maven Wrapper
├── scripts/
│   ├── day1-smoke-test.py    # Day 1 端到端冒烟脚本
│   ├── day2-acceptance-test.py # Day 2 功能 + 并发 + RabbitMQ 验收脚本
│   └── day3-acceptance-test.py # Day 3 支付/发券/延迟关单/并发与死信验收脚本
├── src/main/java/com/example/seckill/
│   ├── SeckillApplication.java
│   ├── common/               # Result、ErrorCode、ActivityStatus、OrderStatus、UserCouponStatus、BizException、全局异常处理
│   ├── config/               # Web、MyBatis-Plus、Jackson、OpenAPI、Redis/Lua、订单/限流配置、健康检查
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
├── src/test/java/            # JUnit 5 + Mockito 测试（89 个）
└── docs/
    ├── learning-guide.md     # 给自己看的详细学习手册
    ├── resume-project.md     # 简历项目描述与面试表达
    ├── api.md                # 接口文档
    ├── architecture.md       # 架构与设计说明
    ├── day1-report.md        # Day 1 验收报告（历史）
    ├── day2-report.md        # Day 2 验收报告（历史）
    └── day3-report.md        # Day 3 验收报告
```

## 关键设计取舍

- **单体分层，不拆微服务**：秒杀、订单、活动都在一个进程内，通过 `controller / service / mapper` 与业务域划分模块；一个进程内事务边界清晰、本地调试成本低。当前数据量下拆微服务带来的是分布式事务、链路追踪与联调成本，而不是业务收益；未来可沿“活动、秒杀、订单”拆分，但需要先补上消息可靠性、对账与链路追踪。
- **JWT 校验不用 Spring Security 全家桶**：拦截器显式列出公开路径与管理端 `/api/v1/admin/**`，调试成本低；只使用 `spring-security-crypto` 的 `BCryptPasswordEncoder`。
- **详情缓存 Cache Aside + 空值缓存 + 随机 TTL**：缓存不存在时回源数据库并短 TTL 缓存空值；TTL 加随机抖动；Redis 异常时降级查库，读链路不因缓存故障整体不可用。
- **库存三层防线**：Redis+Lua 做高并发预扣，数据库 CAS 扣减与 `CHECK` 约束兜底，`uk_user_activity` 唯一索引保证一人一单最终一致。竞态路径是 Redis 先扣、异步落库，因此系统正常时看到的 `QUEUED` 不是订单已创建，而是请求已受理。
- **写订单异步化**：抢购接口只做限流、时间校验、Lua 预扣与消息发送，不在 HTTP 线程里直接写订单库；RabbitMQ 消费者在消费线程中异步完成库存 CAS 与订单插入。这样能削峰，但必须同时处理确认超时、消费失败、重复消费与死信。
- **发布不是 DB 与 Redis 的原子事务**：先把状态 CAS 从草稿改为已发布并提交，再预热 Redis；Redis 异常时补偿回滚状态。极端进程崩溃窗口、补偿失败会留下需要人工核对的状态，日志中已明确标记；更可靠的本地消息表/对账方案放在后续迭代。这一取舍会在 [docs/architecture.md](docs/architecture.md) 中展开。
- **限流简单可解释**：单用户按自然秒固定窗口，Lua 原子执行；它防止单个用户刷接口，但不做全局限流、IP 限流或活动总 QPS 控制，秒边界附近可能产生约两倍瞬时突发。
- **延迟关单做“双保险”**：订单事务提交后发送 TTL + DLX 延迟消息作为主路径；定时兜底扫描处理消息发送失败或丢失。两者共用 `OrderCloseService` 的 CAS 关单，数据库保证只会关闭一次。代价是支付时限由队列 TTL 决定、修改配置要重建队列，且数据量增长后扫描表需要合适索引/分片。
- **关单的 DB 与 Redis 回补不做分布式事务**：DB 中“CAS 关单 + 库存回补”在同一事务；Redis 回补放到 `afterCommit`，用补偿标记防重。这样不会出现 DB 未关单但 Redis 先加库存的不可逆错误；Redis 失败时宁可让 Redis 库存偏低并记录待对账，也不把已提交的关单回滚。
- **支付与关单用数据库行锁 + CAS 串行化**：支付入口先 `SELECT ... FOR UPDATE` 再按状态与 `expire_at` 判断；关单入口直接执行 `UPDATE ... WHERE status=0 AND expire_at <= now`。两者都会锁定同一订单行，因此并发时只会产生一个终态；已支付订单重复支付直接幂等返回，不在事务中重复插券；`t_user_coupon.order_no` 唯一索引是发券幂等的最后防线。

## 已知限制

- **支付是模拟实现**：没有接入真实支付渠道、回调验签、对账与退款；优惠券只完成“支付成功发一张、幂等查询”，没有核销/使用、过期、折扣计算与按活动退款。订单列表仍不包含还在排队的 `QUEUED` 订单。
- 发送确认超时存在经典的不确定窗口：客户端认为发送失败并回滚 Redis，但 Broker 实际可能已收消息；当前依靠消费幂等、订单唯一索引与库存 CAS 防止重复订单/超卖，但不保证 Redis 库存与订单数量绝对一致，后续需要本地消息表/Outbox 与对账修复。
- 消费者遇到系统异常会本地重试，耗尽后进入 DLQ，且不自动回滚 Redis 预扣（数据库事务状态不确定）；延迟关单消息重试耗尽或字段非法也会进入统一 DLQ，但当前没有死信自动重放、告警与运维页面。
- 关单后的 Redis 库存回补在数据库事务提交后执行，是 best-effort：失败会按配置重试并记录 ERROR，但不会回滚已提交的数据库关单，也不会自动补齐；Redis 库存键不存在或 Redis 长时间不可用时需要人工/定时对账（数据库库存已正确回补）。
- `seckill.order.delay.queue` 的 TTL 是**队列级参数**（不是每条消息单独设置）；`pay-timeout` 是全局配置，修改后需要停止应用并删除旧队列再重启，否则 RabbitMQ 会因队列参数不一致拒绝声明。所有订单使用同一支付时限，不能按订单设置不同的延迟时间。
- 兜底扫描任务每 15 秒扫描一次（可配置），最小关闭延迟 = 到期时间 + 宽限期（默认 5 秒）。多实例部署时每个实例都会扫描，依赖关单 CAS 保证同一订单只关闭/回补一次，没有额外的分布式调度锁。
- 活动状态 2（已结束）尚无定时任务自动迁移，目前只体现为枚举、发布校验与抢购时的时间/状态判断；也没有活动结束后的自动对账。
- 无退出登录、Token 刷新/吊销机制；JWT 在有效期内有效。无 CORS 配置；Knife4j 与 Actuator 默认无认证，仅适合本地/内网开发环境。
- 管理端仅有创建、发布与统计，无活动编辑、下架、库存调整接口。
- 活动详情缓存与数据库之间是最终一致；Redis 不可用时详情展示数据库库存快照，但抢购与限流会 fail-closed 返回 5000，不降级到数据库抢购。若 Redis 数据丢失，`users`/`order` 幂等键也可能丢失，最终仍由数据库唯一索引与库存 CAS 兜底。
- 限流为单用户固定窗口，不是全局/活动级限流；秒边界附近可能出现约两倍瞬时突发。
- 日志级别默认 `com.example.seckill: debug`，本地联调 SQL 日志较多；长期运行时建议调整为 `info`。
- 验收脚本不是持续压测/故障注入工具：Day 2 并发场景只验证一次性并发一致性；Day 3 脚本验证了超时关单、并发支付/关单、重复关单和非法关单进 DLQ，但没有断网、杀 Broker、杀数据库等真实故障注入，也没有长时间稳定性与容量拐点测试；尚未接入 Prometheus 指标与链路追踪。

## 后续迭代

- **可靠性增强**：本地消息表/Outbox（覆盖订单落库、延迟消息发送）、消息确认超时核账、DLQ 重放与管理页面、Redis/数据库库存与优惠券对账修复任务。
- **支付与优惠券**：接入真实支付渠道与回调验签、退款/关单对账；优惠券核销、过期、折扣计算与用户券状态流转。
- **结束与对账**：活动结束定时任务、Redis/数据库库存与订单对账、异常修复脚本；多实例下的调度与告警。
- **限流与安全**：全局/活动级 QPS、IP/用户维度组合限流；生产环境关闭或保护 Knife4j、Actuator 与 RabbitMQ 管理台。
- **观测与压测**：Prometheus 指标、链路追踪、P95/P99、真实故障注入、持续压测与瓶颈分析（连接池、Lua、日志、消费者并发）。
- **交付与面试准备**：部署说明、项目复盘、简历描述与追问演练（详见 [docs/learning-guide.md](docs/learning-guide.md) 与 [docs/resume-project.md](docs/resume-project.md)）。
