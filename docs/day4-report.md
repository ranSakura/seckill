# Day 4 验收报告：稳定性与工程化

> 日期：2026-12-25
> 应用版本：0.4.0
> 起始提交：`eb25301`（Day 3 文档收尾）
> 结论：Day 4 计划项全部完成；全量 **111 个单元测试**通过，Day 4 验收 **59/59** 通过，Day 3 回归 **61/61**、Day 1 回归 **44/44** 通过；数据库一致性核对无异常。

## 1. 目标与完成情况

| 计划项 | 实现 | 证据 |
| --- | --- | --- |
| 正式限流：Redis + Lua 滑动窗口（用户维度） | `rate_limit.lua` 使用 Redis `TIME`、ZSET 清理窗口外成员、`ZCARD` 计数、原子写入当前请求；默认 5 次 / 1 秒，超限 `4290`，Redis 异常 fail-closed | 单元测试 + Day 4 验收；10 并发请求实测放行 5、拒绝 5，ZSET 仅 5 个成员且带毫秒 TTL |
| 活动详情缓存：Cache Aside、空值缓存、随机 TTL、更新删缓存 | 保留 Day 1 的 Cache Aside 与空值缓存；新增管理端编辑接口，提交后删除详情缓存和空值缓存；清除失败返回 `5000` | 25 项缓存验收检查；`ActivityServiceTest`、`AdminActivityServiceTest` |
| 全局异常细化、traceId 日志、Actuator、参数校验补全 | `Result` 增加 `traceId`；新增 `TraceIdFilter`/`TraceContext`；补齐方法参数校验与 JSON、媒体类型、请求绑定异常处理；Controller 使用 `@Validated`；暴露 `health/info/metrics`，日志级别调回 `info` | 9 项统一异常检查 + 5 项 Actuator 检查；`TraceIdFilterTest`、`ResultTraceIdTest`；响应头与响应体 traceId 一致 |
| 管理端统计接口 + 一致性核对 SQL 脚本 | `ActivityStatsVO` 增加 `dbStockConsistent`、`redisStockConsistent`；新增只读 `scripts/consistency-check.sql`；Redis 异常时统计中的 Redis 字段整体置空 | Day 4 验收一致性检查；SQL 对活动 1–27 全部为 `OK`，孤儿/重复检查 0 行 |
| 边界与竞态：活动结束时下单、关闭后支付、并发关单/支付、Redis key 过期 | 抢购在 Lua 预扣后再次检查结束时间，超时则补偿并返回 `6002`；保留 Day 3 的支付/关单行锁与 CAS；Redis 库存 key 缺失时安全失败 `5000` | `SeckillServiceTest`、Day 4 验收；Day 3 回归 61/61 覆盖并发支付/关单 |
| 代码重构与自审：事务边界、日志、命名、无用代码；文档草稿 | 管理端编辑改用显式 SQL 白名单更新（曾发现并修复整实体更新覆盖并发库存的缺陷）；异步响应体统一；日志级别、README/API/架构/学习手册/简历文档同步更新 | 111 个单测、59 项验收、一致性 SQL；本文第 5 节复盘 |

## 2. 验证环境

| 组件 | 版本 / 说明 |
| --- | --- |
| JDK | 17 |
| Spring Boot | 3.2.5 |
| MySQL | Docker Compose 中的 MySQL 8.0（实测 8.0.46），库 `seckill`，端口 3306 |
| Redis | Docker Compose 中的 Redis 7.2-alpine，端口 6379 |
| RabbitMQ | Docker Compose 中的 RabbitMQ 3.13-management-alpine，管理台 15672 |
| 应用 | `target/seckill-system.jar`，版本 0.4.0，端口 8080 |
| 关键配置 | 限流 5 次 / 1 秒滑动窗口；活动详情 TTL 10 分钟、空值 60 秒、随机抖动 0–120 秒；`pay-timeout=30s`；兜底扫描 15 秒 |
| 日志 | `com.example.seckill: info`，控制台格式包含 `traceId` |

## 3. 交付内容

### 3.1 核心代码

| 模块 | 位置 |
| --- | --- |
| 滑动窗口限流 | `resources/lua/rate_limit.lua`、`service/SeckillRateLimiter.java`、`service/RedisLuaScripts.java`、`config/LimiterProperties.java`、`util/RedisKeys.java` |
| traceId 与统一异常 | `config/TraceIdFilter.java`、`common/TraceContext.java`、`common/Result.java`、`common/GlobalExceptionHandler.java` |
| 参数校验 | 各 Controller 上的 `@Validated`、分页/ID 约束；`dto/UpdateActivityRequest.java` |
| 活动编辑与缓存失效 | `AdminActivityService.updateActivity`、`AdminActivityController.update`、`ActivityMapper.updateEditableFields`、`SeckillCouponMapper.updateEditableFields`、`ActivityService.evictActivityCache` |
| 活动结束竞态 | `SeckillService.seckill` 在 Lua 预扣成功后再次校验结束时间并补偿 |
| 统计一致性 | `service/ActivityStatsService.java`、`vo/ActivityStatsVO.java` |
| 运维脚本 | `scripts/consistency-check.sql`、`scripts/day4-acceptance-test.py` |
| 配置 | `application.yml`：版本 `0.4.0`、阶段 `day4`、Actuator `health/info/metrics`、日志 traceId、限流窗口、`com.example.seckill: info` |
| 测试 | 更新 `SeckillRateLimiterTest`、`ActivityStatsServiceTest`、`SeckillServiceTest`；新增 `ActivityServiceTest`、`AdminActivityServiceTest`、`TraceIdFilterTest`、`ResultTraceIdTest` |

### 3.2 接口与可观测入口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| PUT | `/api/v1/admin/activities/{id}` | 更新活动标题、描述、开始/结束时间、优惠券名称、面额、价格；已发布活动禁止修改时间；不会修改库存 |
| GET | `/api/v1/admin/activities/{id}/stats` | 增加 `dbStockConsistent`、`redisStockConsistent` |
| GET | `/actuator/health` | 聚合 db/redis/rabbit 等组件 |
| GET | `/actuator/info` | 版本与阶段信息 |
| GET | `/actuator/metrics` | 指标列表，可查看 `http.server.requests` |

所有业务接口的响应体都包含 `traceId`，响应头同时返回 `X-Trace-Id`；详细契约见 [api.md](api.md)。

## 4. 验证结果

### 4.1 单元测试

执行 `.\mvnw.cmd test`，结果：

```text
Tests run: 111, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
```

| 阶段 | 测试数 | 主要覆盖 |
| --- | --- | --- |
| Day 1 | 17 | JWT、注册登录、Redis 健康检查 |
| Day 2 | 37 | 秒杀主流程、订单查询/创建、限流、订单号、下单消费者、统计 |
| Day 3 | 35 | 支付发券幂等、关单与 Redis 回补、关单消费者、延迟生产者、afterCommit 监听、兜底任务、优惠券查询 |
| Day 4 新增/调整 | 22 | 滑动窗口、活动缓存命中/空值/失效、管理端编辑、traceId、异常处理、统计一致性、活动结束竞态 |
| 合计 | **111** | JUnit 5 + Mockito |

Day 4 的 22 个测试变化：`SeckillRateLimiterTest` +2、`ActivityStatsServiceTest` +2、`SeckillServiceTest` +1，以及新增 `ActivityServiceTest`（8）、`AdminActivityServiceTest`（6）、`TraceIdFilterTest`（2）、`ResultTraceIdTest`（1）。

### 4.2 Day 4 验收

```powershell
python -X utf8 scripts/day4-acceptance-test.py
```

最终结果：**59/59 项检查通过，约 18.0 秒**（应用版本 0.4.0）。

| 验收场景 | 结果 |
| --- | --- |
| Actuator | health 可访问且整体 UP，db/redis/rabbit 组件 UP；info 为 `0.4.0/day4`；metrics 可访问并包含 JVM 指标 |
| traceId 与统一异常 | 校验错误、业务错误、未知接口、畸形 JSON、错误 Content-Type 均返回统一 JSON；响应体 traceId 与 `X-Trace-Id` 一致；非法传入 traceId 会被替换为 32 位十六进制值 |
| 参数校验 | 公开接口分页参数、受保护接口分页参数、管理端编辑时间约束均按约定返回错误码 |
| 详情缓存 | 草稿/不存在活动返回 4040 并写入 60 秒空值缓存；发布清除空值缓存；首次读回源，TTL 位于 10 分钟 + 随机抖动区间；命中时不刷新 TTL；管理端更新后详情/空值缓存立即删除，下一次读取回源并建立新缓存；修改已发布活动时间返回 4090 且保留原缓存 |
| 滑动窗口限流 | 同一用户 10 个并发抢购请求：允许 5 个、拒绝 5 个（4290）；限流键为 ZSET、仅包含 5 个放行请求且 TTL 为毫秒级；窗口滑过后再次请求被放行 |
| 并发编辑与下单 | 5 个并发管理端更新 + 5 个并发抢购请求后，5 笔订单均落库待支付；数据库库存未被更新请求覆盖；DB/Redis 库存一致；统计两项一致性标记均为 true |
| 活动结束边界 | 结束时间之后下单返回 6002，且不创建订单 |
| Redis 库存 key 缺失 | 删除库存 key 模拟过期/丢失，下单安全失败返回 5000 且不创建订单；验收结束恢复测试 key |

### 4.3 回归与历史结果

| 验证项 | 结果 | 说明 |
| --- | --- | --- |
| 单元测试 | 111/111 | Day 4 最终构建时执行，0 失败/错误 |
| Day 4 验收 | 59/59 | 2026-12-25，v0.4.0，约 18.0 秒 |
| Day 3 验收 | 61/61 | v0.4.0 构建后回归，包含支付/关单并发与 DLQ 注入 |
| Day 1 冒烟 | 44/44 | v0.4.0 构建后回归 |
| Day 2 验收 | 47/47 | Day 2 阶段历史记录，未在 Day 4 后重新执行（30 秒支付超时会改变其“订单一直待支付”的假设） |
| 一致性 SQL | 27 个活动全部 OK | `stock_identity`、`stock_range` 全部 `OK`；孤儿订单/优惠券/活动与重复资格查询均为 0 行 |

本次验收产生的关键样本：

- 滑动窗口：10 个并发请求中 5 个 `code=0`、5 个 `code=4290`，限流 ZSET 成员数为 5。
- 并发编辑与下单：5 笔订单全部 `PENDING`，MySQL 可用库存与 Redis 库存相等，统计一致性标记均为 true。
- 活动结束边界：结束后下单返回 `6002`，订单数为 0。
- 库存 key 缺失：返回 `5000`，订单数为 0。

## 5. 缺陷复盘：管理端更新覆盖并发库存

### 5.1 现象

Day 4 联调时，管理端更新活动信息与抢购请求并发发生。订单已经创建、Redis 库存已扣减，但随后查询统计出现：

```text
dbStock=10, redisStock=9, orderCount=1, pendingCount=1
dbStockConsistent=false, redisStockConsistent=false
```

数据库可用库存被“更新活动”的操作意外覆盖回了旧值，导致数据库与 Redis 库存不一致。

### 5.2 根因

最初的活动编辑实现直接把查询出的完整 `Activity`、`SeckillCoupon` 实体交给 `updateById`。MyBatis-Plus 默认会更新实体中所有非空字段，因此把读取时的 `available_stock` 也写回了数据库。管理端更新与订单消费并发时，更新请求持有的旧库存快照覆盖了消费者刚刚完成的库存扣减，造成丢失更新。

这不是“事务没加”的问题：两个事务各自都是正常的，问题在于更新语句的字段范围过大，把不在业务修改范围内的库存字段也写入了。

### 5.3 修复

- 为 `ActivityMapper`、`SeckillCouponMapper` 增加显式的白名单更新 SQL，只更新允许编辑的字段：活动标题、描述、开始/结束时间、更新时间；优惠券名称、面额、价格、更新时间。
- 更新 SQL 明确不包含库存、状态、已售数量等字段，从语句层面杜绝覆盖。
- 保留缓存删除：只有数据库更新成功后才删除详情缓存与空值缓存；删除失败返回 `5000` 并记录错误。
- 同时意识到另一个实现层面的陷阱：曾尝试使用 MyBatis-Plus 的 `LambdaUpdateWrapper`，但纯 Mockito 单元测试没有初始化实体元数据，运行时报 `can not find lambda cache for this entity`。最终改用显式注解 SQL：白名单一眼可见，也不依赖框架的实体元数据缓存。

### 5.4 验证

- 新增并调整管理端编辑单元测试，验证白名单方法被调用、缓存失效、已发布活动时间不可改、数据库异常回滚等场景。
- Day 4 验收新增“5 个并发更新 + 5 个并发抢购”检查：5 笔订单全部落库，数据库库存未被覆盖，Redis 库存与数据库一致，统计的两个 `Consistent` 标记均为 true。
- 全量 111 个单元测试通过。

### 5.5 经验

1. 对涉及并发数据的表，**更新语句要写字段白名单**，不要让“通用 CRUD 更新”顺手把库存、状态等字段写回。
2. 全量实体更新在低并发下通常看不出问题，只有并发测试与一致性检查才能暴露。
3. 除修复业务逻辑外，还要让“异常”在统计和验收中可见：`dbStockConsistent` 与 `redisStockConsistent` 正是这次复盘后加入的。

## 6. 复现步骤

前置条件：JDK 17、Docker Compose 已启动 MySQL/Redis/RabbitMQ，本地数据卷已执行最新 `db/init.sql`（缺失时在项目根目录执行）：

```powershell
Get-Content .\db\init.sql -Raw | docker compose exec -T mysql mysql -uroot -proot123 --default-character-set=utf8mb4
```

```powershell
# 1. 单元测试（不依赖外部中间件）
.\mvnw.cmd test

# 2. 构建并启动应用
.\mvnw.cmd clean package
java -Dfile.encoding=UTF-8 -jar target\seckill-system.jar

# 3. 另一个终端执行 Day 4 验收（约 18 秒）
python -X utf8 scripts\day4-acceptance-test.py

# 4. 只读一致性核对（Windows）
cmd /c "docker compose exec -T mysql mysql -uroot -proot123 --default-character-set=utf8mb4 --table seckill < scripts\consistency-check.sql"
```

回归脚本（可选）：

```powershell
python -X utf8 scripts\day1-smoke-test.py
python -X utf8 scripts\day3-acceptance-test.py
```

验收脚本会创建测试用户、活动和订单，不清理数据；只应在本地开发库执行。

## 7. 已知限制

- **限流只有单用户维度**：当前是每用户 1 秒滑动窗口，不支持全局、IP 或活动级 QPS 限制；限流依赖 Redis 时钟，Redis 不可用时按 fail-closed 拒绝（返回 5000）。
- **缓存删除失败不自动重试**：管理端更新先提交数据库，再删缓存；若删除失败，接口返回 5000，数据库已经更新成功。剩余 TTL 内可能读到旧值，需要调用方重试或等待过期；没有延迟双删/订阅 binlog 等自动修复。
- **活动编辑边界**：不允许修改库存；已发布活动不允许修改开始/结束时间；并发修改元数据采用后写覆盖，没有乐观版本号。
- **Redis 库存 key 丢失不会自动重建**：当前安全失败（5000），需要运维根据数据库状态恢复；没有自动补库存接口。
- **一致性 SQL 只核对 MySQL**：Redis 侧库存/用户集合需通过统计接口字段或 Redis 命令手工对照，不能由 SQL 直接读取。
- **traceId 只在单服务内生效**：没有接入 OpenTelemetry 等分布式链路追踪；Actuator 仅暴露基础健康与指标，没有 Prometheus 抓取、告警或日志聚合。
- **Actuator 与 Knife4j 默认未鉴权**：只适合本地/内网开发环境，生产必须限制访问；默认管理员密码仅供本地使用。
- **测试与验收的范围有限**：Day 4 验收是确定性边界/竞态检查，不是持续压测或故障注入；没有验证每分钟/每秒吞吐、P95/P99、Broker 故障、Redis 断连等真实故障场景。

## 8. 提交与文档

Day 4 相关代码与测试提交：

```text
fbd3859 feat(seckill): 完成滑动窗口限流与稳定性工程化
9d6fd22 test(seckill): 补充 Day 4 单元测试与端到端验收脚本
```

文档：

- [README](../README.md)：Day 4 能力、启动、测试与验收命令
- [api.md](api.md)：traceId、编辑接口、统计一致性字段、Actuator、错误码与示例
- [architecture.md](architecture.md)：滑动窗口、缓存失效、统一异常、traceId、竞态与限制
- [learning-guide.md](learning-guide.md)：Day 4 逐项原理、代码位置与自测题
- [resume-project.md](resume-project.md)：简历条目、项目自述与面试问答
- [backend-fundamentals.md](backend-fundamentals.md)：后端基础知识与项目映射
- [day3-report.md](day3-report.md)：Day 3 验收与 `DATETIME(6)` 缺陷复盘
