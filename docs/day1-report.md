# Day 1 验收报告

- 日期：2026-12-23
- 分支：`main`
- 范围：`seckill-system-plan.md` 的 Day 1
- 结论：**Day 1 的代码、文档、本地 Git 仓库和端到端验收已完成。** 已在 Docker Compose 环境（MySQL 8.0、Redis 7.2、RabbitMQ 3.13）完成真实启动与全流程验收；此前在本机独立 MySQL/Redis 上的验收记录保留，作为第二种环境验证。

> **历史说明（2026-12-24 更新）**：本报告记录 Day 1 完成时的验收结果，保留当时的测试数量和提交状态（17 个单元测试、3 个测试类、7 个提交）。Day 2 的接口、行为、最新验证结果与提交记录见 [day2-report.md](day2-report.md) 和 [architecture.md](architecture.md)。

## 1. 验收结果总览

| 验收项 | 状态 | 证据 |
| --- | --- | --- |
| Git 仓库、目录、`.gitignore`、README | 完成 | 本地仓库已初始化，共 7 个提交，工作区干净；README 已由初稿更新为最终版，并包含 IntelliJ IDEA 打开说明 |
| Docker Compose 启 MySQL/Redis/RabbitMQ | 完成 | 三个容器均启动并为 `healthy`；应用使用默认连接配置启动成功，44 项冒烟全部通过（见 4.5 节） |
| Maven 工程、依赖、包结构、`application.yml` | 完成 | `mvnw clean package` 构建成功，生成可执行 jar |
| 统一返回、错误码、异常处理、参数校验、Knife4j | 完成 | 单元测试与冒烟测试通过；`/doc.html`、`/v3/api-docs` 可访问 |
| `init.sql` 建表、注册登录、BCrypt + JWT、拦截器 | 完成 | 17 个单元测试通过；冒烟测试覆盖注册、登录、`/me`、401 与 403 |
| 活动列表/详情；管理端创建活动、发布预热 | 完成 | 冒烟测试检查了 Redis 库存 Key、TTL、已购用户集合和缓存预热 |
| curl/Postman 全流程验收并提交 | 完成（等价脚本） | 使用 Python 标准库验收脚本跑完整流程，44 项全部通过；接口文档提供 curl 示例 |

说明：没有使用 Postman，而是用无第三方依赖的 `scripts/day1-smoke-test.py` 做可重复的端到端验收，覆盖范围与 curl 全流程等价。

## 2. 交付物

| 交付物 | 位置 |
| --- | --- |
| 使用说明、启动方式、接口速览、Day 2–7 路线 | [README.md](../README.md) |
| 接口文档、请求/响应示例、错误码、curl 示例 | [docs/api.md](api.md) |
| 架构说明、流程图、缓存与一致性边界、面试设计点 | [docs/architecture.md](architecture.md) |
| 本报告 | [docs/day1-report.md](day1-report.md) |
| 端到端验收脚本 | [scripts/day1-smoke-test.py](../scripts/day1-smoke-test.py) |
| 建表与初始化数据 | [db/init.sql](../db/init.sql) |
| 本地中间件编排 | [docker-compose.yml](../docker-compose.yml) |
| 环境变量示例 | [.env.example](../.env.example) |

代码结构：`controller / service / mapper / entity / dto / vo / security / config / common / util` 共 41 个主 Java 源文件，3 个测试类。

## 3. 技术栈与验证环境

| 项目 | 仓库配置 | 实际验证 |
| --- | --- | --- |
| JDK | Java 17 | Java 17.0.12 LTS |
| Spring Boot | 3.2.5 | 3.2.5 |
| Maven | Maven Wrapper 3.9.11 | Maven Wrapper 3.9.11 |
| MySQL | Compose 使用 `mysql:8.0` | Docker：MySQL 8.0.46（端口 3306）；另在本机 MySQL 9.2.0（端口 3307）上验证过 |
| Redis | Compose 使用 `redis:7.2-alpine` | Docker：Redis 7.2-alpine（端口 6379）；另在本机 Redis 5.0.14.1 上验证过 |
| RabbitMQ | Compose 使用 `rabbitmq:3.13-management-alpine` | Docker：`rabbitmq:3.13-management-alpine`，`rabbitmq-diagnostics ping` 成功；Day 1 代码未接入 |
| Docker | 提供 Compose 文件 | Docker Desktop 4.103.0 / Engine 29.10.2 / Compose v5.8.1；三个服务均为 `healthy` |
| IntelliJ IDEA | 可选 IDE | 本机已安装 IntelliJ IDEA Ultimate 2025.2.4（build IU-252.27397.103）；打开与运行步骤见 README 第 3 节 |
| 验收脚本 | Python 3 | Python 3.13.13 |

Docker 最终验收时，应用使用仓库默认配置直接连接 Compose 暴露的 `localhost:3306`（`root` / `root123`）和 `localhost:6379`，没有设置 `DB_URL`、`DB_USERNAME`、`DB_PASSWORD`、`REDIS_HOST` 等覆盖变量。更早的本机独立实例验证使用了独立数据目录和 3307 端口，通过环境变量覆盖连接配置；两种方式均已实际运行完成。

## 4. 验证记录

### 4.1 构建与单元测试

在 `seckill/` 目录执行：

```powershell
$env:JAVA_HOME = 'D:\Java\Java17'
.\mvnw.cmd clean package
```

结果：

- 编译 41 个主源文件、3 个测试类。
- `Tests run: 17, Failures: 0, Errors: 0, Skipped: 0`。
  - `RedisPingHealthIndicatorTest`：3 个。
  - `JwtUtilTest`：5 个。
  - `AuthServiceTest`：9 个。
- `BUILD SUCCESS`，生成 `target/seckill-system.jar`（51,037,841 字节）。

> 本机 Maven 本地仓库在沙箱内不可写，因此本次验收额外通过临时 `settings.xml` 指定 `.tmp/m2repo`；这是环境适配，不是项目必需的构建配置。普通开发机直接运行 Maven Wrapper 即可，项目仓库未提交 `.tmp/`。

### 4.2 启动与可观测性

在 Docker Compose 环境下，使用打包后的 `target/seckill-system.jar` 启动，未依赖 IDE，也未覆盖任何数据库/Redis 连接环境变量：

- 启动成功，日志：`Started SeckillApplication in 13.136 seconds`。
- `GET /actuator/health` 返回 HTTP 200，整体状态 `UP`，健康组件为 `db`、`diskSpace`、`ping`、`redis`。
- `GET /v3/api-docs` 返回 HTTP 200（10,311 字节）。
- `GET /doc.html` 返回 HTTP 200。
- `GET /swagger-ui.html` 返回 HTTP 200（跟随重定向后）。

### 4.3 端到端冒烟测试

在应用运行状态下执行：

```powershell
python scripts\day1-smoke-test.py
```

结果：**44 项检查全部通过，退出码 0。**

覆盖流程：

1. 健康检查：整体、MySQL、Redis。
2. 用户注册、重复用户名冲突、密码错误、登录、`/me`、未登录访问返回 4010。
3. 管理员登录；普通用户访问管理接口返回 4030。
4. 活动参数校验（非法库存）；管理员创建活动，默认 DRAFT，可用库存等于总库存。
5. 草稿活动详情返回 4040，并写入空值缓存。
6. 发布活动：状态变更、`seckill:stock:{id}` 预热、TTL 设置、空值缓存清理、`seckill:users:{id}` 初始化为空集合。
7. 发布后详情可读、实时库存来自 Redis、首次详情读取后缓存预热、列表包含新活动。
8. 重复发布返回 4090；无 token 发布返回 4010。

本次 Docker 验收生成的活动：`id=1`，标题 `Day1自动化验收-12231658524e`；测试用户为 `smoke_12231658524e`。脚本每次运行会创建新的时间戳用户和活动，便于重复验收。

### 4.4 初始化 SQL 幂等性

重复执行 `db/init.sql` 成功：管理员种子行仍为 1 行，已有验收用户和活动保留。说明建表/种子数据脚本可以重复用于开发环境初始化。

### 4.5 Docker Compose 环境验收

本机 Docker 环境就绪后，使用仓库默认连接配置在 Compose 环境重新完成了一次验收，不再使用本机独立 MySQL/Redis 的 3307 端口或手工覆盖环境变量。

```powershell
docker compose config --quiet
docker compose up -d
docker compose ps
```

容器状态（验收结束时再次确认）：

| 容器 | 镜像 | 状态 | 端口 |
| --- | --- | --- | --- |
| `seckill-mysql` | `mysql:8.0` | Up (healthy) | 3306 |
| `seckill-redis` | `redis:7.2-alpine` | Up (healthy) | 6379 |
| `seckill-rabbitmq` | `rabbitmq:3.13-management-alpine` | Up (healthy) | 5672 / 15672 |

容器内检查结果：

- MySQL 版本 `8.0.46`，`seckill` 库存在，初始化后管理员种子为 1 行；`rabbitmq-diagnostics ping` 返回 `Ping succeeded`。
- 冒烟脚本运行后，Docker MySQL 中 `t_user` 为 2 行（管理员 + 冒烟测试用户），`t_activity` 为 1 行且活动 `id=1`、`status=1`（已发布）。
- Docker Redis 中存在 `seckill:activity:1` 与 `seckill:stock:1`；查询时 `TTL seckill:stock:1` 为 93584 秒，`SCARD seckill:users:1` 为 0（新发布活动的一人一单集合为空）。
- `GET /actuator/health` 返回 `UP`，组件为 `db`、`diskSpace`、`ping`、`redis`；`/v3/api-docs`、`/doc.html`、`/swagger-ui.html` 均返回 HTTP 200（`/swagger-ui.html` 跟随重定向）。
- 本次验收使用打包后的 jar 启动应用，应用进程不在 Docker 中；Day 1 的 RabbitMQ 仅验证了容器健康与连通性，业务代码尚未接入。

## 5. 关键实现说明

- 注册：参数校验（用户名 4–20 位字母/数字/下划线，密码 8–32 位且同时包含字母和数字），`BCryptPasswordEncoder` 加密，数据库唯一索引兜底并发重复注册。
- 登录：统一返回“用户名或密码错误”，避免枚举；JWT 使用 HS256，包含 `sub`、`username`、`role`，校验 issuer 和密钥长度，默认 24 小时过期。
- 鉴权：JWT 拦截器负责登录态，管理端在同一路径前缀下叠加管理员角色拦截器；未登录返回 4010，非管理员返回 4030。
- 活动详情：Cache Aside；活动详情缓存带抖动 TTL，不存在活动使用短 TTL 空值缓存；发布后清理详情和空值缓存。详情实时库存优先读取 `seckill:stock:{id}`，Redis 读取失败时降级数据库查询。
- 创建与发布：创建活动使用事务保证 `t_activity` 与 `t_seckill_coupon` 一致；发布以 CAS 更新状态，提交后预热 Redis。Redis 预热异常时把状态回滚为 DRAFT，并把原始异常包装为统一业务错误。
- Redis 健康检查：本机便携 Redis 5.0 的 `INFO` 输出中 Windows 路径反斜杠会被默认 Lettuce 健康检查解析为非法转义，导致误报 DOWN。新增 `RedisPingHealthIndicator` 以 `PING` 结果作为 Redis 健康依据；它覆盖 Boot 默认的 `redisHealthIndicator`，避免为了本机环境修改业务代码。

## 6. Git 提交记录

| 提交 | 内容 |
| --- | --- |
| `6f706ee` | `chore: 初始化仓库结构与项目说明` |
| `422f3e6` | `build: 添加 Maven 工程与本地中间件编排` |
| `e87f40a` | `feat(common): 统一响应、异常处理与基础设施配置` |
| `ac2981d` | `feat(auth): 完成注册登录、JWT 鉴权与角色拦截` |
| `d293604` | `feat(activity): 完成活动查询、管理端创建发布与缓存预热` |
| `c21c9de` | `docs: 完成 Day1 文档与端到端验收脚本` |
| 本报告所在提交 | `docs: 补充 Docker Compose 验证与 IDEA 使用说明` |

仓库已完成本地提交；未配置远程仓库，也未推送。需要发布时，在 GitHub/GitLab 新建空仓库后执行：

```powershell
git remote add origin <repository-url>
git push -u origin main
```

## 7. 问题与处理

| 问题 | 处理 | 影响 |
| --- | --- | --- |
| 默认 `java` 指向损坏的 JDK 8 安装 | 验收时显式使用 Java 17 的 `JAVA_HOME` | 仅影响本机验收命令；项目要求 JDK 17 |
| Maven 默认本地仓库不可写 | 临时 `settings.xml` 把本地仓库指向 `.tmp/m2repo` | 仓库配置无需变化 |
| 首次验收时本机没有 Docker | 先用本机独立 MySQL 9.2 与 Redis 5.0 完成验收；Docker 环境就绪后，使用 Compose 的 MySQL 8.0.46、Redis 7.2、RabbitMQ 3.13 重新构建、启动并通过 44 项冒烟 | 两种环境均已验证通过，Compose 不再是未验证项 |
| 自动化验收终端无法直接访问 Docker Desktop 的 named pipe | 在获得权限的终端中执行 Docker 命令完成验证 | 仅影响本次验收工具环境，不影响项目运行 |
| 默认 Redis 健康检查误报 DOWN | 新增基于 `PING` 的 `RedisPingHealthIndicator` 并补单元测试 | 健康状态能正确反映 Redis 连通性 |
| Mockito 默认 mock maker 在当前 JDK 环境受限 | 测试资源使用 `mock-maker-subclass` | 只影响测试运行方式，不影响生产代码 |

## 8. 已知限制与风险

1. **RabbitMQ 仅验证了连通性**：Compose 的 RabbitMQ 容器为 `healthy`，`rabbitmq-diagnostics ping` 成功，但 Day 1 代码没有生产或消费消息。消息幂等、重试、死信等可靠性要等 Day 3 接入后验证。
2. **发布不是数据库与 Redis 的原子事务**：发布流程为“CAS 更新数据库并提交 → 删除缓存 → 预热库存与用户集合”。预热失败会补偿回滚状态，但若进程在提交后、补偿前崩溃，仍可能短暂出现状态与 Redis 不一致。生产级方案需要本地消息表/outbox 与定时对账；Day 1 只实现补偿和文档化边界。
3. **活动结束状态不会自动迁移**：当前活动列表/详情只排除 DRAFT，不会在 `end_time` 后自动把状态改为 ENDED，也不会自动过滤已过期的已发布活动。秒杀下单链路必须校验活动时间；后续可增加定时任务或查询条件。
4. **JWT 无吊销与刷新机制**：未实现登出黑名单、refresh token 和密钥轮换；演示项目可接受，生产需补全。
5. **管理端能力有限**：Day 1 只有创建和发布；编辑、下架、删除活动未实现。管理员种子账号 `admin / Admin@123456` 仅用于本地演示，部署前必须修改。
6. **未实现 CORS、限流、防重放**：当前验收使用脚本和后端接口，不涉及浏览器跨域；上线前需按前端域名配置并增加限流。
7. **自动化测试范围有限**：单元测试覆盖 JWT、注册登录和 Redis 健康检查；Redis 故障降级、发布补偿失败、并发发布等路径尚未自动化测试。冒烟测试是串行功能验收，不是性能/并发测试。
8. **未配置远程仓库**：本次只创建本地 Git 仓库，未推送代码。

## 9. Day 2 交接

1. 使用仓库自带的 Docker Compose 启动 MySQL 8.0、Redis 7.2、RabbitMQ 3.13，按 README 默认配置启动应用；本次已在该环境完成构建、17 个单元测试、应用启动和 44 项冒烟，Day 2 可直接沿用。
2. 执行一次构建、单元测试和冒烟测试，确认从干净状态可复现。
3. 进入 `seckill-system-plan.md` 的 Day 2：秒杀下单主链路，重点是 Redis + Lua 原子预扣库存、一人一单和幂等下单；MQ 异步化及后续关单/对账按原计划推进。
4. 在实现秒杀链路前，保留本报告第 8 节的限制清单，避免把 Day 1 的演示级实现误当成生产级一致性保证。

## 10. 复现命令

标准 Compose 方式（需要 Docker 与 JDK 17）：

```powershell
if (-not (Test-Path .env)) { Copy-Item .env.example .env }
docker compose up -d
.\mvnw.cmd spring-boot:run
python scripts\day1-smoke-test.py
```

仅运行测试：

```powershell
.\mvnw.cmd test
```

本次 Docker 验收实际执行的是以下步骤：`docker compose config --quiet` 校验通过，`docker compose up -d` 后三个容器均为 `healthy`；`.\mvnw.cmd clean package` 构建成功、17 个单元测试通过；以默认连接配置执行 `java -jar target\seckill-system.jar` 启动成功，44 项冒烟检查全部通过。上面的 `.\mvnw.cmd spring-boot:run` 与 jar 启动加载同一份 `application.yml`，同样连接这套 Compose 服务；也可以从 IntelliJ IDEA 启动，打开步骤见 README 第 3 节。此前在本机独立 MySQL（3307）/Redis（6379）环境中的验证记录已在第 3 节说明，保留作为第二种环境验证。
