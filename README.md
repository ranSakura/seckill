# Seckill System · 秒杀系统

一个面向校招/实习后端岗位的完整秒杀项目：采用 Spring Boot 单体分层架构，聚焦高并发场景下的库存一致性、幂等与可靠性设计。

> 当前进度：**Day 1 已完成**——工程骨架、认证、活动查询与管理、缓存预热、接口文档、单元测试与端到端验收脚本均已就绪。该版本已在 Docker Compose（MySQL 8.0 + Redis 7.2 + RabbitMQ 3.13）环境下完成实际验收：17 个单元测试与 44 项冒烟检查全部通过。Day 2 起接入 Redis + Lua 秒杀主链路。

## Day 1 能力清单

- 统一响应 `Result{code, message, data, timestamp}`、全局异常处理、Jakarta Validation 参数校验
- 用户注册（BCrypt 哈希）、登录（JWT，HS256）、获取当前用户
- JWT 登录拦截器 + 管理端 ADMIN 角色拦截器，公开接口显式放行
- 活动列表（分页、仅已发布/已结束）与活动详情
- 活动详情 Cache Aside：空值缓存防穿透、随机 TTL 防雪崩、Redis 异常时降级查库
- 管理端创建活动（活动 + 优惠券同事务）与发布预热（CAS 状态迁移 + Redis 库存写入 + 失败补偿）
- Redis 库存 `seckill:stock:{id}` 作为详情页实时库存来源
- Spring Boot Actuator 健康检查、Knife4j/OpenAPI 接口文档
- MySQL 初始化脚本（可重复执行）、Docker Compose 本地编排、Maven Wrapper
- 17 个单元测试 + Day 1 全流程冒烟脚本

## 技术栈

| 类别 | 选型 | 说明 |
| --- | --- | --- |
| 语言 / 运行时 | Java 17 | Spring Boot 3 的最低 LTS 基线 |
| 框架 | Spring Boot 3.2.5 | Web、Validation、Actuator |
| 持久层 | MyBatis-Plus 3.5.5 + MySQL 8.0+ | 分页插件；复杂 SQL 可落 XML |
| 缓存 | Redis 6+（Compose 用 7.2） | StringRedisTemplate 直接操作 Key |
| 认证 | 手写 JWT 拦截器 + jjwt 0.11.5 | 仅引入 spring-security-crypto 做 BCrypt |
| 接口文档 | Knife4j 4.5.0（OpenAPI 3） | 访问 `/doc.html` |
| 构建 | Maven Wrapper（Maven 3.9.11） | 无需预装 Maven |
| 本地编排 | Docker Compose | MySQL 8.0、Redis 7.2、RabbitMQ 3.13 |
| 测试 | JUnit 5 + Mockito；Python 3 冒烟脚本 | 冒烟脚本只用标准库 |

> Day 1 **不**依赖 RabbitMQ；Compose 中仍提供 RabbitMQ 容器，供 Day 3 异步下单使用。

## 架构速览

```text
客户端 / Knife4j
      │ HTTP + JSON
      ▼
JWT 登录拦截器 ──▶ ADMIN 角色拦截器（仅 /api/v1/admin/**）
      │
      ▼
Controller ──▶ Service ──▶ Mapper ──▶ MySQL
                  │
                  ├──▶ Redis：活动详情缓存、空值缓存、实时库存
                  └──▶ Actuator：MySQL / Redis / Disk 健康检查
```

设计目标与取舍见 [docs/architecture.md](docs/architecture.md)。

## 快速开始

### 环境要求

- JDK 17+
- Docker + Docker Compose v2（也可使用本机 MySQL 8.0.16+ 与 Redis 6+）
- Python 3.8+（仅冒烟脚本需要；可选）
- 不需要预装 Maven，仓库自带 Maven Wrapper

### 1. 启动中间件（Docker Compose）

```bash
cp .env.example .env          # PowerShell: if (-not (Test-Path .env)) { Copy-Item .env.example .env }
docker compose up -d
docker compose ps             # 等待 mysql、redis、rabbitmq 变为 healthy
```

首次初始化 MySQL 数据卷时会自动执行 [db/init.sql](db/init.sql)，创建 `seckill` 库、三张业务表和默认管理员。

如果数据卷已经存在但缺少表（例如重建过数据卷以外的情况），手动执行初始化脚本：

```bash
# Linux / macOS / Git Bash
docker compose exec -T mysql mysql -uroot -proot123 --default-character-set=utf8mb4 < db/init.sql

# PowerShell
Get-Content .\db\init.sql -Raw | docker compose exec -T mysql mysql -uroot -proot123 --default-character-set=utf8mb4
```

> 需要彻底重置本地数据时执行 `docker compose down -v && docker compose up -d`（会清空数据）。冒烟脚本会写入测试用户与活动，请只在本地开发库运行。
>
> 本仓库已在 Docker Compose 环境实测：`seckill-mysql`、`seckill-redis`、`seckill-rabbitmq` 三个容器均为 `healthy`，应用使用默认连接参数启动成功，44 项冒烟检查全部通过。详细记录见 [docs/day1-report.md](docs/day1-report.md)。

### 2. 启动应用

```bash
./mvnw spring-boot:run
```

Windows PowerShell：

```powershell
.\mvnw.cmd spring-boot:run
```

默认连接 `localhost:3306`（用户 `root`、密码 `root123`）和 `localhost:6379`，与 Compose 默认值一致。启动成功后：

| 入口 | 地址 |
| --- | --- |
| Knife4j 接口文档 | http://localhost:8080/doc.html |
| OpenAPI JSON | http://localhost:8080/v3/api-docs |
| 健康检查 | http://localhost:8080/actuator/health |

默认管理员（仅本地开发使用）：`admin` / `Admin@123456`。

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
5. 打开 `src/main/java/com/example/seckill/SeckillApplication.java`，点击 `main` 方法左侧的绿色运行按钮。默认配置会直接连接 Docker Compose 的 MySQL（`localhost:3306`）与 Redis（`localhost:6379`），不需要设置 `DB_URL` 等环境变量。
6. 看到日志 `Started SeckillApplication` 后，访问 <http://localhost:8080/doc.html>。如果 Windows 控制台中文日志乱码，在运行配置的 VM options 中加入 `-Dfile.encoding=UTF-8`。

> IDEA 生成的 `.idea/` 目录和 `*.iml` 文件已在 `.gitignore` 中忽略，不会进入 Git。运行前确认没有其他进程占用 8080 端口。

### 4. 使用本机 MySQL / Redis（不用 Docker）

先创建库表并启动 Redis：

```bash
mysql -uroot -p < db/init.sql
redis-server
```

系统通过环境变量读取连接配置，`.env` 文件只供 Docker Compose 使用，Spring Boot **不会**自动加载它。可在终端显式设置：

```powershell
$env:DB_URL = 'jdbc:mysql://127.0.0.1:3307/seckill?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true'
$env:DB_USERNAME = 'seckill'
$env:DB_PASSWORD = 'seckill123'
$env:REDIS_HOST = '127.0.0.1'
$env:REDIS_PORT = '6379'
.\mvnw.cmd spring-boot:run
```

| 环境变量 | 默认值 | 说明 |
| --- | --- | --- |
| `DB_URL` | `jdbc:mysql://localhost:3306/seckill?...` | JDBC 连接串 |
| `DB_USERNAME` | `root` | 数据库用户 |
| `DB_PASSWORD` | `root123` | 数据库密码 |
| `REDIS_HOST` | `localhost` | Redis 地址 |
| `REDIS_PORT` | `6379` | Redis 端口 |
| `JWT_SECRET` | `change-me-seckill-dev-secret-key-2026-at-least-32-bytes` | HS256 签名密钥，**至少 32 字节**；生产环境必须覆盖 |
| `JWT_EXPIRE` | `24h` | Token 有效期 |

如果修改了 Compose 的 `MYSQL_ROOT_PASSWORD`，请同步设置应用的 `DB_PASSWORD`。

## 接口速览

| 方法 | 路径 | 权限 | 说明 |
| --- | --- | --- | --- |
| POST | `/api/v1/auth/register` | 公开 | 用户注册，角色固定为 USER |
| POST | `/api/v1/auth/login` | 公开 | 登录，返回 JWT |
| GET | `/api/v1/auth/me` | 登录 | 当前用户信息 |
| GET | `/api/v1/activities` | 公开 | 分页查询已发布/已结束活动 |
| GET | `/api/v1/activities/{id}` | 公开 | 活动详情（Redis 缓存 + 实时库存） |
| POST | `/api/v1/admin/activities` | ADMIN | 创建活动与优惠券 |
| POST | `/api/v1/admin/activities/{id}/publish` | ADMIN | 发布活动并预热 Redis 库存 |

- 业务结果统一返回 HTTP 200，由响应体 `code` 判断成功与否（`0` 为成功）。
- 受保护接口请求头：`Authorization: Bearer <token>`。
- 完整字段、校验规则、错误码与 curl 示例见 [docs/api.md](docs/api.md)。

## Redis Key 设计（Day 1 生效部分）

| Key | 类型 | TTL | 用途 |
| --- | --- | --- | --- |
| `seckill:activity:{activityId}` | String（JSON） | 10 分钟 + 0~120 秒随机抖动 | 活动详情缓存 |
| `seckill:null:activity:{activityId}` | String | 60 秒 | 不存在活动的空值缓存，防穿透 |
| `seckill:stock:{activityId}` | String（整数） | 活动结束时间 - 当前时间 + 1 天，最少 60 秒 | 已发布活动的实时库存 |

`seckill:users:{activityId}`、`seckill:order:{activityId}:{userId}`、`seckill:compensate:{orderNo}` 已在 `RedisKeys` 中预留，Day 2 起用于一人一单、幂等下单与库存回滚补偿。发布活动时会清理 `seckill:users:{id}`。

## 测试与验收

```bash
# 单元测试（不依赖外部 MySQL / Redis）
./mvnw test

# 端到端冒烟（需要应用已启动，默认访问 localhost:8080 和 localhost:6379）
python scripts/day1-smoke-test.py
```

Windows 下将 `./mvnw` 替换为 `.\mvnw.cmd`。冒烟脚本参数：

```bash
python scripts/day1-smoke-test.py --help
```

常用参数：`--base-url`、`--admin-username`、`--admin-password`、`--redis-host`、`--redis-port`、`--skip-redis`、`--skip-health`。脚本会用随机用户名注册并创建一个活动，不做数据清理。

本次交付先后在 Windows + 本机 MySQL 9.2 + Redis 5.0.14.1，以及 Windows + Docker Compose（MySQL 8.0.46 + Redis 7.2-alpine + RabbitMQ 3.13-management-alpine）上完成了真实启动、单元测试与全流程冒烟验收；Docker 环境下三个容器均为 `healthy`、应用使用默认配置启动、44 项冒烟检查全部通过。过程、证据与已知限制记录在 [docs/day1-report.md](docs/day1-report.md)。

## 项目结构

```text
seckill/
├── docker-compose.yml        # MySQL + Redis + RabbitMQ 本地编排
├── db/init.sql               # 建库建表 + 管理员种子（可重复执行）
├── pom.xml                   # Maven 工程
├── mvnw / mvnw.cmd / .mvn/   # Maven Wrapper
├── scripts/
│   └── day1-smoke-test.py    # Day 1 端到端验收脚本
├── src/main/java/com/example/seckill/
│   ├── SeckillApplication.java
│   ├── common/               # Result、ErrorCode、BizException、全局异常处理
│   ├── config/               # Web、MyBatis-Plus、Jackson、OpenAPI、健康检查
│   ├── controller/           # 认证、活动查询、管理端活动接口
│   ├── dto/                  # 请求对象与参数校验
│   ├── entity/               # t_user / t_activity / t_seckill_coupon
│   ├── mapper/               # MyBatis-Plus Mapper（含发布 CAS SQL）
│   ├── security/             # JWT 工具、上下文、拦截器
│   ├── service/              # 认证、活动查询、管理端活动写服务
│   ├── util/                 # Redis Key 统一定义
│   └── vo/                   # 响应对象
├── src/test/java/            # JWT、认证、Redis 健康检查单元测试
├── src/main/resources/application.yml
└── docs/
    ├── api.md                # 接口文档
    ├── architecture.md       # 架构与设计说明
    └── day1-report.md        # Day 1 验收报告
```

## 关键设计取舍

- **单体分层，不拆微服务**：Day 1 只有活动与认证两个业务域，拆分会增加运维和调试成本；模块边界按 `controller / service / mapper` 与业务域划分，后续可独立拆出秒杀链路。面试时能讲清“何时拆、按什么边界拆”比堆组件更有价值。
- **JWT 校验不用 Spring Security 全家桶**：拦截器显式列出公开路径与管理端 `/api/v1/admin/**`，调试成本低；只使用 `spring-security-crypto` 的 `BCryptPasswordEncoder`。
- **详情缓存 Cache Aside + 空值缓存 + 随机 TTL**：缓存不存在时回源数据库并短 TTL 缓存空值；TTL 加随机抖动；Redis 异常时降级查库，读链路不因缓存故障整体不可用。
- **库存以 Redis 为准，但数据库有约束兜底**：详情页显示 Redis 中的实时库存；`t_seckill_coupon` 通过 `CHECK (available_stock >= 0 ...)` 防止负数；Day 2 的抢购链路再把 Lua 预扣与数据库 CAS 扣减接上。
- **发布不是 DB 与 Redis 的原子事务**：先把状态 CAS 从草稿改为已发布并提交，再预热 Redis；Redis 异常时补偿回滚状态。极端进程崩溃窗口、补偿失败会留下需要人工核对的状态，日志中已明确标记；更可靠的本地消息表/对账方案放在后续迭代。这一取舍会在 [docs/architecture.md](docs/architecture.md) 中展开。

## 已知限制

- Day 1 尚未实现秒杀下单、支付、关单、订单查询；RabbitMQ 容器已提供但代码未接入。
- 活动状态 2（已结束）尚无定时任务自动迁移，目前只体现为枚举和发布校验。
- 无退出登录、Token 刷新/吊销机制；JWT 在有效期内有效。
- 管理端仅有创建与发布，无活动编辑、下架、库存调整接口。
- 活动详情缓存与数据库之间是最终一致，详情读取的实时库存依赖 Redis；Redis 不可用时展示数据库快照。
- 冒烟脚本不是压测工具，不能代表并发能力；压测与一致性核对在后续 Day 6 进行。

## 后续路线

- **Day 2**：Redis + Lua 原子库存预扣、一人一单、幂等下单映射、数据库 CAS 兜底。
- **Day 3**：RabbitMQ 异步创建订单、消息幂等与重试/死信。
- **Day 4**：订单查询、模拟支付、超时关单（TTL + DLX）与库存回补。
- **Day 5**：活动结束对账、缓存与库存一致性校验。
- **Day 6**：压测脚本、指标采集、性能与一致性报告。
- **Day 7**：部署说明、项目复盘、简历描述与面试追问演练。
