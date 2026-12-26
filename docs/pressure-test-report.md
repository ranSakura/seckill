# Day 5 压测与性能优化报告

> 日期：2026-12-26
> 项目版本：`0.5.0 / day5`
> 起始提交：`8899d02`（Day 4 收尾，Day 5 代码见后续提交）
> 范围：JMeter 100 / 300 / 500 并发压测、瓶颈定位、优化前后对比、正确性回归、复现方式与限制

## 1. 目标与完成情况

Day 5 的目标不是把 QPS 数字做大，而是**建立一套可复现的测量方法，找到系统在突发并发下的真实瓶颈，并让每次修改都有前后对比和正确性证据**。本次完成了：

| 目标 | 结果 | 证据 |
| --- | --- | --- |
| JMeter 压测脚本与批量 token 数据 | 完成 `jmeter/seckill.jmx`、`scripts/day5-prepare-users.py`、`scripts/day5-run-load.py` | 4500 个压测用户；每轮 100×45、300×15、500×9 共 4500 请求 |
| 100 / 300 / 500 基线 | 完成 Day 4 代码在 Tomcat 默认 200 线程下的三轮基线 | `seckill/.tmp/day5/baseline-100/300/500-summary.json` |
| 瓶颈分析 | 区分了入口连接拒绝、消费者单行锁、统计快照非原子、同机测试噪声四类问题 | JTL 失败时间分布、Actuator 采样、MySQL `performance_schema`、最终 SQL 核对 |
| 针对性优化与复测 | 订单事务顺序与日志位置、统计只读事务、Tomcat 参数；两轮优化复测 | `optimized-*`、`optimized-v2-*` 结果 |
| 正确性 | 超卖验证、四套回归验收、一致性 SQL 全部通过 | 113 个单测；验收 44/47/61/59；活动 1–65 一致性全部 OK |
| 文档 | 本报告 + README / 学习手册 / 架构 / 接口 / 简历 / 基础知识文档更新 | 见仓库提交记录 |

**一句话结论**：本轮最有把握的收益是 **300/500 并发下的连接拒绝减少、统计快照语义修正和业务正确性保持**；吞吐量在共享测试机上波动明显，**不能声称 QPS 全面提升**。消费者侧的单活动优惠券行锁仍是主要瓶颈，尚未通过架构改造解决。

## 2. 验证环境与测试方法

### 2.1 环境

| 项目 | 值 |
| --- | --- |
| 主机 | Windows 本机（单机测试）；Intel Core i7-13700H，14 核 20 线程；约 15.7 GB 内存 |
| JDK | Eclipse Temurin/本机 JDK 17（`D:\Java\Java17`） |
| 应用 | Spring Boot 3.2.5，Spring Boot jar（`target/seckill-system.jar`，50.9 MB） |
| 压测工具 | Apache JMeter 5.6.3（非 GUI） |
| 数据库 | MySQL 8.0.46（Docker） |
| 缓存 | Redis 7.2（Docker，单实例） |
| 消息队列 | RabbitMQ 3.13-management（Docker，单实例） |
| 应用端口 | 8080 |
| 本地中间件端口 | MySQL 3306；Redis 16379→6379；RabbitMQ AMQP 35672→5672；管理台 15672 |

> 本机 Windows 保留了部分端口区段，Redis 6379、RabbitMQ 5672 无法直接发布，因此本次使用 Compose 端口覆盖（`REDIS_PORT=16379`、`RABBITMQ_PORT=35672`）。仓库默认仍是 6379 / 5672；验收脚本在这台机器上使用 `--redis-port 16379`，RabbitMQ 管理台仍为 15672。报告中的压力数据应按“同机测试机”理解，不代表独立压测机或生产容量。

### 2.2 应用配置（最终版）

- Tomcat：启用 MBean registry 以开放 `tomcat.threads.*`；`max=800`、`min-spare=100`、`accept-count=1000`、`acceptor-thread-count=4`。
- HikariCP：最大连接 30、最小空闲 10、连接超时 3000 ms。
- RabbitMQ：订单/关单消费者手动 ACK，prefetch 20，concurrency 4、max-concurrency 8。
- 支付超时：30 s（本地演示值）；队列级 TTL + DLX 延迟关单；超时兜底扫描每 15 s、宽限 5 s、每批 100。
- 单用户限流：Redis ZSET + Lua 滑动窗口，5 次/1 秒。
- Actuator：`health`、`info`、`metrics`；`info` 为 `0.5.0 / day5`。

### 2.3 数据与场景

- 压测用户：`day5-prepare-users.py` 批量注册并登录 **4500** 个用户（并发 32，约 62.5 s），生成 `jmeter/users.csv`；该文件含 token，已被 `.gitignore` 忽略，不进入仓库。
- JMeter 使用 CSV 取用户；每轮 4500 个请求，**每个请求使用不同用户**。每轮创建新活动并预热库存 4500，保证同一轮内是“4500 人在抢 4500 件库存”。
- 场景：零 ramp-up 的突发请求；100 线程 × 45 次、300 线程 × 15 次、500 线程 × 9 次，均为 4500 请求。三档对比有相同请求总量、相同用户规模、相同库存规模。
- 超卖专项：库存 100、100 线程 × 45 次，4500 请求；因每请求取不同用户，本场景主要验证“库存只有 100 时不会有超过 100 个成功订单”；“同一用户并发重复下单/一人一单”由 Day 2 验收脚本和唯一索引覆盖（见第 7 节）。
- 每次压测的三项输出：JMeter JTL（原始样本）、执行器 `*-summary.json`（秒级汇总、监控峰值、统计、结算结果）、`*-samples.json`（约 0.25 s 一次的资源采样）。
- 资源监控由 `day5-run-load.py` 的 `ResourceMonitor` 完成：调用 Actuator health/metrics（Tomcat 线程、Hikari、进程/系统 CPU、JVM 已用堆）以及 RabbitMQ Management API（订单队列长度）。JMeter 与应用、数据库、Redis、RabbitMQ 都在同一台主机上。

### 2.4 阶段划分

1. **baseline**：Day 4 代码（8899d02），Tomcat 默认 200 线程；测量 100/300/500。
2. **optimized（v1）**：订单插入/扣库存顺序调整、成功日志移到事务提交后、统计只读事务；Tomcat `max=500`、`min-spare=50`、`accept-count=1000`；重新构建后测 100（冷启动）/ 100 repeat / 300 / 500。
3. **optimized-v2（最终）**：Tomcat 提高到 `max=800`、`min-spare=100`、`acceptor-thread-count=4`；测 100（冷启动）/ 100 repeat / 300 / 500。
4. **正确性专项**：库存 100 的超卖验证；最终版本四套验收脚本与一致性 SQL。

> 冷启动说明：v1 和 v2 的 `optimized-*-100` 是应用重启后第一次压测，明显比后续 repeat 慢（Java/JVM、连接池、缓存与 JIT 预热影响）；对比时不能把它当作稳定结果。主对比使用 v2 的 `optimized-v2-100-repeat`、300、500。

## 3. 基线结果（Day 4 代码，Tomcat 默认 200 线程）

| 场景 | 成功/总数 | 错误率 | JMeter 吞吐（含失败样本） | 成功请求/耗时 | 平均 / P50 / P95 / P99 / 最大（ms） |
| --- | --- | --- | --- | --- | --- |
| baseline-100 | 4500/4500 | 0% | 778.95 req/s | 778.95 req/s | 125.218 / 118 / 219 / 304 / 383 |
| baseline-300 | 4396/4500 | 2.311% | 973.82 req/s | 951.31 req/s | 252.189 / 236 / 383 / 598 / 666 |
| baseline-500 | 4087/4500 | 9.178% | 984.47 req/s | 894.12 req/s | 439.763 / 443 / 663 / 772 / 842 |

基线现象：

- 100 并发没有任何失败，但订单队列瞬时堆积到 **3845** 条；接口 5.8 s 内返回了 4500 个 QUEUED，消费者需要约 46 秒才把 4500 单全部落库（SQL 的 `created_at` 跨度），随后在 30 秒支付超时后全部关闭并回补库存。
- 300 并发时 Tomcat `busy=200`，104 个请求在 0–33 ms 内被 **TCP 连接拒绝**（`HttpHostConnectException`）；业务本身没有报库存或订单错误。订单队列峰值 4218，消费完成耗时约 43 秒。
- 500 并发时 Tomcat `busy=200`，413 个请求在 0–411 ms 内被连接拒绝；订单队列峰值 3890，消费完成耗时约 39 秒。
- 三档基线结束后，统计接口立即出现 `dbStockConsistent=false`（多次 `COUNT`/库存读取不在同一快照）；`redisStockConsistent` 在 300/500 为 true、100 为 false，说明它是跨存储读取，不能当成强一致判断。

监控峰值：

| 基线场景 | Tomcat busy 峰值 | Hikari active 峰值 | 进程 CPU 峰值 | 系统 CPU 峰值 | JVM 已用堆峰值 | 订单队列峰值 |
| --- | --- | --- | --- | --- | --- | --- |
| 100 | 101 | 14 | 0.65 | 0.989 | 189.8 MB | 3845 |
| 300 | 200 | 15 | 0.372 | 0.993 | 270.0 MB | 4218 |
| 500 | 200 | 16 | 0.243 | 0.957 | 272.8 MB | 3890 |

> CPU 是 Actuator 暴露的 0–1 比例值；测试机同时跑 JMeter、MySQL、Redis、RabbitMQ，系统 CPU 峰值接近 1 说明主机本身是共享瓶颈之一，不能把全部 CPU 归因于应用进程。

## 4. 瓶颈分析

### 4.1 入口：Tomcat 线程打满与突发连接被拒绝

- 300/500 基线的 `tomcat.threads.busy` 峰值都恰好是 200（Day 4 的默认最大线程数），JMeter 的失败全部是 TCP 连接拒绝，且时间窗口集中在请求开始后的极短时间内。
- 这说明瓶颈首先出现在**连接接入/线程池队列**，不是库存或业务响应。50 并发余量下，REST 客户端收到的拒绝在业务处理之前就发生了。
- 优化手段是提高最大线程、最小空闲线程、accept-count 并增加 acceptor 线程；这不是“队列里多排队”的免费扩容，仍需接受 300/500 下仍存在少量拒绝的事实（见第 6 节）。

### 4.2 消费者：单活动优惠券行锁把订单落库串行化

- JMeter 在 4–6 秒内就返回完 4500 个请求，但订单队列峰值达到 3800–4200，SQL 显示订单 `created_at` 从第一单到最后一单跨越 **39–46 秒**（基线）。也就是说 HTTP 入口的“快”并不等于订单已经完成。
- 基线压测期间 MySQL `performance_schema` 的核心 SQL 汇总（当时共 13,183 笔已创建订单：2 次 100 冒烟 + baseline 4500/4396/4087）：

  | SQL 类型（摘要） | 执行次数 | 平均耗时 | 最大耗时 | 锁等待汇总 |
  | --- | --- | --- | --- | --- |
  | `UPDATE t_seckill_coupon ... available_stock = available_stock - ? ...`（下单扣减） | 13,183 | 52.45 ms | 649.65 ms | 686,133.06 ms |
  | `UPDATE t_seckill_coupon SET available_stock = available_stock + ? ...`（关单回补） | 13,183 | 20.98 ms | 407.29 ms | 271,966.30 ms |
  | `COMMIT` | 26,381 | 4.74 ms | 206.33 ms | — |
  | `INSERT t_order` | 13,183 | 0.34 ms | 34.32 ms | — |

  扣减与回补都是**同一活动同一个优惠券行**上的 `UPDATE`，同一活动的高并发消费者会在这里排成单行锁队列；关单消费者也在同一行上回补库存，进一步竞争。
- 订单消费者的创建事务原来包含“扣库存 → 插订单 → 记录成功日志”。日志 I/O 和插入操作都延长了持有热点行锁的时间；Day 5 把订单插入移到扣库存之前、把成功日志移到事务提交后的消费者回调，目的就是缩短单次行锁持有窗口（见第 5 节）。
- Hikari 活跃连接峰值 14–17（上限 30），不是连接池耗尽：即使把消费者并发或连接池继续调大，主要竞争仍是同一行锁。关单回补与下单扣减锁同一行，单靠增加消费者线程不会提高落库吞吐。

### 4.3 对账统计：多次读取不在同一快照

- `ActivityStatsService.getStats` 原来分别在 autocommit 下执行多个 `COUNT(*)` 和读取库存；在订单创建/关闭并发发生时，`dbStockConsistent` 会出现“假不一致”。这是测量与表达问题，不是数据库库存真实坏掉。
- Day 5 将统计查询包在只读 `REPEATABLE_READ` 事务中，使数据库侧多个计数处于同一快照；`redisStockConsistent` 仍然是把 Redis 读取值与 DB 比较，Redis 回补在 `afterCommit` 异步执行，跨存储瞬时差异仍可能存在。要判断最终状态需在订单全部关闭/支付并 settle 后再核对。

### 4.4 测试噪声

- baseline 的 100 场景吞吐 778.95，v1 repeat 964.84，v2 repeat 789.06，差异很大；同机 JMeter、MySQL、Redis、RabbitMQ 同时占用 CPU，冷启动也影响首轮。报告保留所有轮次与失败证据，没有只取最好看的一次。
- 300/500 时系统 CPU 峰值 0.955–0.998；应用进程 CPU 峰值只有 0.243–0.65，说明主机上的压测客户端和中间件也很忙。绝对 QPS 和 P99 只能作为这组环境内的对照，不是可移植的容量承诺。

## 5. 优化内容

### 5.1 订单创建事务顺序与成功日志

- `OrderCreationService.createOrder`（`src/main/java/com/example/seckill/service/OrderCreationService.java`）仍在一个 `@Transactional(rollbackFor = Exception.class)` 中完成订单插入与优惠券库存 CAS 扣减。
- 调整顺序：**先 `INSERT` 订单，再执行 `decreaseStock` CAS**。CAS 影响 0 行时抛出 `BizException`，整个事务回滚，包括刚插入的订单；并发重复消息仍受订单号唯一索引保护。
- 原来在事务内、持有行锁期间打的 `订单创建成功` INFO 日志，移到消费者 `OrderMessageConsumer.onSuccess` 中、事务已经返回之后打印；它仍然发生在 ACK 之前，因此异常时不会错误地 ACK。
- 结果：优惠券热点行锁只覆盖扣库存之后的少量写操作，插入订单和成功日志不再延长锁持有时间。该优化不能消除热点行本身；验证仍以事务回滚语义和所有验收为准。

### 5.2 统计只读事务

- `ActivityStatsService.getStats` 增加 `@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)`。
- 验证：原有单元测试断言 mock 调用；新增测试检查方法上的 `@Transactional`（`readOnly=true`、`REPEATABLE_READ`），防止以后误删。对账接口和一致性 SQL 的语义见接口文档 5.4 节。

### 5.3 Tomcat 接入参数

- `src/main/resources/application.yml` 新增：

  ```yaml
  server:
    tomcat:
      mbeanregistry:
        enabled: true
      threads:
        max: 800
        min-spare: 100
      accept-count: 1000
      acceptor-thread-count: 4
  ```

- v1 曾用 `max=500`、`min-spare=50`、`accept-count=1000`；v2 提高线程和 acceptor。开启 MBean registry 是为了能在优化期间读取 `tomcat.threads.busy` 等指标，优化结束后保留。
- 这些参数提高突发连接接纳能力和排队深度，但不会提高 MySQL 热点行的串行处理能力；在报告中也必须与“300/500 下仍有少量连接拒绝”一起表述。

### 5.4 压测执行器与测试完善

- `day5-run-load.py`：
  - JTL 汇总增加失败原因分类（例如 `HttpHostConnectException` 与 HTTP 200 但业务码非 0），方便区分入口拒绝和业务拒绝。
  - 期望落库订单数改为 `min(库存, JMeter 成功请求数)`，避免“客户端已经失败、执行器还等 4500 单”的误判。
  - 新增 `--settle-timeout`：落库后继续等待 `pendingCount` 归零（订单全部关闭或支付），在 `summary.json` 中记录 `settled` / `settleSeconds` / `settledStats`；报告中的最终库存与订单状态优先用结算后的 stats 和 SQL 验证。
- 单元测试新增 2 个（订单事务顺序/回滚测试更新、统计快照注解测试），全量 113 个。
- `day4-acceptance-test.py` 的 Actuator info 断言更新为 `0.5.0 / day5`；pom 与 `application.yml` 版本升到 0.5.0/day5。

## 6. 优化后结果与对比

### 6.1 主结果表

主对比使用相同请求数（4500）、相同库存（4500）与 v2 已预热后的 100 并发结果。JMeter 吞吐包含失败样本；成功请求吞吐 = 成功数 / 耗时，仅供参考。

| 场景 | 成功/总数 | 错误率 | JMeter 吞吐 | 成功请求/耗时 | 平均 / P50 / P95 / P99 / 最大（ms） |
| --- | --- | --- | --- | --- | --- |
| baseline-100 | 4500/4500 | 0% | 778.95 | 778.95 | 125.218 / 118 / 219 / 304 / 383 |
| baseline-300 | 4396/4500 | 2.311% | 973.82 | 951.31 | 252.189 / 236 / 383 / 598 / 666 |
| baseline-500 | 4087/4500 | 9.178% | 984.47 | 894.12 | 439.763 / 443 / 663 / 772 / 842 |
| optimized-v2-100-repeat（最终配置） | 4500/4500 | 0% | 789.06 | 789.06 | 122.122 / 114 / 197 / 306 / 362 |
| optimized-v2-300（最终配置） | 4486/4500 | 0.311% | 736.98 | 734.69 | 385.561 / 358 / 741 / 832 / 913 |
| optimized-v2-500（最终配置） | 4345/4500 | 3.444% | 1044.08 | 1008.12 | 446.588 / 427 / 718 / 939 / 1155 |

最终配置 v2 的连接拒绝：300 为 14 次（0.004–0.045 s 内），500 为 155 次（0–0.136 s 内）；与基线 300 的 104 次、500 的 413 次相比明显减少，但**没有清零**。

### 6.2 中间配置与冷启动（附录对照）

| 场景 | 成功/总数 | 错误率 | JMeter 吞吐 | 说明 |
| --- | --- | --- | --- | --- |
| optimized-100（v1，冷启动） | 4500/4500 | 0% | 629.55 | 应用刚重启后的第一轮，仅作冷启动记录 |
| optimized-100-repeat（v1） | 4500/4500 | 0% | 964.84 | 预热后结果 |
| optimized-300（v1） | 4439/4500 | 1.356% | 956.23 | 61 次连接拒绝 |
| optimized-500（v1） | 4229/4500 | 6.022% | 1115.79 | 271 次连接拒绝 |
| optimized-v2-100（最终配置，冷启动） | 4500/4500 | 0% | 577.44 | 应用刚重启后的第一轮 |
| optimized-v2-100-repeat | 4500/4500 | 0% | 789.06 | 预热后结果 |
| optimized-v2-300 | 4486/4500 | 0.311% | 736.98 | 14 次连接拒绝 |
| optimized-v2-500 | 4345/4500 | 3.444% | 1044.08 | 155 次连接拒绝 |

可支持的结论与不能支持的结论：

- 能支持：v2 在 300/500 下的连接拒绝数量显著低于 baseline，成功请求数提高（300：4396→4486；500：4087→4345）；100 并发稳定无错误。
- 不能支持：“QPS 全面提升”。100 并发 warmed 与 baseline 接近（789 vs 779），300 并发吞吐低于 baseline（737 vs 974）且 P99 更高（832 vs 598），500 并发吞吐更高（1044 vs 984）但 P99 也更高（939 vs 772）。同机资源竞争、失败请求快速返回和线程配置改变都会影响吞吐；v2 的选择依据是更低的连接拒绝数和更高的成功请求数，而不是最高瞬时 QPS。
- 中间配置 v1 的某些指标（如 100 repeat 964.84、500 的 1115.79）看起来更高，但 v1 的 300/500 拒绝更多；最终保留 v2 是基于错误率和接入余量做的取舍。两轮都受共享主机噪声影响，没有进行更多重复测量，因此不把差异解释为纯粹由某项代码改动造成。

### 6.3 优化后的监控

| 场景（最终配置） | Tomcat busy 峰值 | Hikari active 峰值 | 进程 CPU 峰值 | 系统 CPU 峰值 | JVM 已用堆峰值 | 订单队列峰值 |
| --- | --- | --- | --- | --- | --- | --- |
| optimized-v2-100-repeat | 101 | 17 | 0.334 | 0.997 | 244.3 MB | 3803 |
| optimized-v2-300 | 301 | 17 | 0.308 | 0.997 | 305.8 MB | 3842 |
| optimized-v2-500 | 501 | 9 | 0.337 | 0.991 | 389.9 MB | 3937 |

- Tomcat 最大线程 800，压测 500 并发时 busy=501，没有达到上限；剩余连接拒绝集中在初始 0.136 s 的突发窗口，说明线程池不是唯一原因，操作系统/监听队列或客户端突发接入都可能是限制因素，需进一步用独立压测机和 OS 侧指标定位。
- Hikari 活跃连接最高 17（上限 30），仍不是连接池瓶颈。
- 订单队列峰值仍在 3800–4000，订单创建时间跨度：v2 100-repeat 40 s、300 39 s、500 30 s（活动 37/38/39/40 的 SQL `created_at` 跨度分别为 46/40/39/30 秒；首轮含冷启动为 46 s）。消费者热点仍是系统吞吐的主要瓶颈。
- 优化后所有压测轮次的订单最终都变为 `CLOSED` 且 DB/Redis 库存恢复为总库存；这是 30 s 支付超时后的最终状态，不代表 30 s 内完成落库。

## 7. 正确性验证

### 7.1 超卖专项（库存 100，4500 次请求）

- 场景：`correctness-oversell-stock100`，100 线程 × 45 次，库存 100；活动 41。
- JMeter：100 次成功，4400 次业务拒绝（HTTP 200，但响应业务码不是 0，`failureMessage=expected response business code 0`）；没有连接拒绝。
- 订单落库后立即核对：总库存 100、DB 可用库存 0、Redis 库存 0、Redis 购买用户数 100、订单数 100；`dbStockConsistent=true`、`redisStockConsistent=true`。
- 结算后：100 单全部 CLOSED、pending 0、DB 与 Redis 库存都恢复为 100，两个一致性字段均为 true。没有超过库存创建订单。
- 边界：该脚本使用 4500 个不同用户（CSV 顺序取用户），主要证明“高并发下不超卖”；同一用户的并发重复请求/一人一单由 Day 2 验收脚本的 200 用户与重复抢购检查覆盖，不能把本专项当成一人一单测试。

### 7.2 回归验收（最终版本 0.5.0/day5）

| 验证 | 结果 | 说明 |
| --- | --- | --- |
| 单元测试 | **113 个，0 失败/错误** | Day 5 新增 2 个；21 个测试类 |
| Day 1 冒烟 | 44/44 | 真实 HTTP + Redis 检查（`--redis-port 16379`） |
| Day 2 验收 | 47/47 | 200 并发抢 100 库存；100 成功、100 售罄；重跑前清理了 Day 3 有意注入的 DLQ 测试消息 |
| Day 3 验收 | 61/61 | 延迟关单、支付幂等/并发、重复发券防护、DLQ；关单最终延迟 0.0 s |
| Day 4 验收 | 59/59 | Actuator 0.5.0/day5、traceId、缓存、滑动窗口、竞态、统计；约 17 秒 |
| 一致性 SQL | 65 个活动全部 OK | 活动 1–65：`stock_identity=OK`、`stock_range=OK`；孤立订单/券、重复活跃订单、重复用户券查询均为 0 行 |

说明：Day 2 的最终一次执行在清空 RabbitMQ 死信队列（`seckill.order.dlx.queue`）后通过；Day 3 验收会故意向 DLQ 注入一条非法消息，所以回归时应先跑 Day 2 或先清理 DLQ。Day 3 的历史测试注入消息会在该轮产生一条 DLQ 记录，属于测试约定，不是业务失败。

## 8. 已知限制与下一步

1. **单机同跑、短突发**：JMeter + 应用 + MySQL + Redis + RabbitMQ 全在一台笔记本/主机上；每轮只有 4500 个请求、零 ramp-up。没有独立压测机、持续稳态、尖峰/阶梯增压、网络延迟与带宽控制，也没有长时间稳定性/Memory/GC 观测。绝对 QPS/P99 不具备生产容量参考意义。
2. **连接拒绝没有完全消除**：v2 的 300/500 剩余拒绝集中在首个 0.136 s 内；可能是 OS 监听队列、客户端并发建连、Tomcat 接入或主机 CPU 共同作用，本轮没有进一步隔离。500 并发为单次结果，噪声较大。
3. **消费者行锁未解决**：订单队列峰值仍为 3800–4000，单活动优惠券行的扣减与关单回补在同一行上串行。下一步可以评估按活动/库存分片、批量扣减、或在保证不超卖和不重复的前提下重构库存扣减路径；没有实测前不能宣称已解决。
4. **缺少重复轮次统计**：100 有 v2 repeat，300/500 各只有一轮最终结果；v1 与 v2 的差异不能脱离测试噪声做因果归因。后续应在独立压测机、固定预热、每档多轮取中位数/P95 区间。
5. **统计快照的边界**：`ActivityStatsService.getStats` 的 DB 读取是同一只读事务快照，但 Redis 是独立读；`redisStockConsistent` 在关单回补 afterCommit 异步执行时仍可能短暂为 false。它是对账辅助，不是强一致保证。
6. **压测数据保留**：JTL、summary JSON、samples 在 `seckill/.tmp/day5`（已被 `.gitignore` 忽略）；CSV token 不进入仓库。本报告中的数字来自这些文件，重新压测应重新生成 CSV 并记录机器配置。
7. **测试范围仍是单活动、单实例**：没有多活动同时抢购、多实例应用、MQ 故障、Redis/MySQL 断连等真实故障注入；这些是下一步压测与可靠性验证方向。

## 9. 复现方式

以下命令在项目根目录 `seckill/` 执行；Windows 用 PowerShell，并使用 JDK 17。

```powershell
# 1) 启动中间件（若端口可用，标准端口即可；本机用覆盖端口）
docker compose up -d

# 2) 启动应用（本机示例：Redis 16379、RabbitMQ 35672）
$env:JAVA_HOME = 'D:\Java\Java17'
$env:REDIS_PORT = '16379'
$env:RABBITMQ_PORT = '35672'
.\mvnw.cmd -s ..\.tmp\mvn-settings.xml -DskipTests package
java -jar target\seckill-system.jar

# 3) 准备压测用户与 CSV（需要应用已启动；默认 4500 用户）
python -X utf8 scripts\day5-prepare-users.py --users 4500 --concurrency 32

# 4) 运行 100 / 300 / 500 三档（每档 4500 个请求；等待全部订单落库并进入终态）
python -X utf8 scripts\day5-run-load.py --threads 100 --loops 45 --label baseline-100 --settle-timeout 120
python -X utf8 scripts\day5-run-load.py --threads 300 --loops 15 --label optimized-v2-300 --settle-timeout 120
python -X utf8 scripts\day5-run-load.py --threads 500 --loops 9 --label optimized-v2-500 --settle-timeout 120

# 5) 超卖专项（库存 100）
python -X utf8 scripts\day5-run-load.py --threads 100 --loops 45 --stock 100 --label correctness-oversell-stock100 --settle-timeout 120

# 6) 需要时指定 JMeter/JDK 路径
python -X utf8 scripts\day5-run-load.py --help
```

说明：

- `day5-run-load.py` 会创建活动、预热 Redis 并调用 JMeter；默认 JMeter 位于 `../.tmp/apache-jmeter-5.6.3`，JDK 默认探测本机 JDK 17。换机器时用 `--jmeter-home`、`--java-home`、`--users-csv` 覆盖。
- 上述标签中的 `baseline-*`、`optimized-v2-*` 代表阶段，不是脚本会切换代码版本；**基线数据是在 Day 4 代码（8899d02）+ Tomcat 默认 200 线程时采集的**。要重跑基线版本，需要先检出/构建 8899d02（或临时还原 Day 5 的事务顺序与 Tomcat 配置），再使用同一 CSV 和压测执行器；当前仓库版本复现的是优化后结果。
- 回归验收命令（本机以 Redis 16379 为例）：

  ```powershell
  python -X utf8 scripts\day1-smoke-test.py --redis-port 16379
  python -X utf8 scripts\day2-acceptance-test.py --rabbit-management-url http://127.0.0.1:15672
  python -X utf8 scripts\day3-acceptance-test.py --delay-ttl-ms 30000
  python -X utf8 scripts\day4-acceptance-test.py --redis-port 16379
  # 注意：先跑 Day 2 再跑 Day 3；Day 3 会留下一条故意注入的 DLQ 测试消息
  ```

- 一致性 SQL（Windows 可使用 `cmd /c` 重定向输入，或 PowerShell 管道）：

  ```powershell
  cmd /c "docker compose exec -T mysql mysql -uroot -proot123 --default-character-set=utf8mb4 seckill < scripts\consistency-check.sql"
  ```

- 结果位置：`seckill/.tmp/day5/<label>-summary.json`、同标签的 `.jtl`；日志位于工作区 `.tmp/day5-app-final.log` 等（这些目录不提交到 Git）。

## 10. 相关文件与提交

- JMeter 脚本：`jmeter/seckill.jmx`（线程组参数、CSV 数据、业务码断言）
- 压测数据准备：`scripts/day5-prepare-users.py`
- 压测执行与监控：`scripts/day5-run-load.py`
- 代码变更：
  - `src/main/java/com/example/seckill/service/OrderCreationService.java`（订单插入/库存 CAS 顺序、事务内日志移除）
  - `src/main/java/com/example/seckill/mq/OrderMessageConsumer.java`（成功日志移到事务提交后的回调）
  - `src/main/java/com/example/seckill/service/ActivityStatsService.java`（只读 REPEATABLE_READ 统计快照）
  - `src/main/resources/application.yml`（Tomcat 线程/接入参数、版本阶段 `0.5.0/day5`）
- 测试：`src/test/java/com/example/seckill/service/OrderCreationServiceTest.java`、`ActivityStatsServiceTest.java`；`scripts/day4-acceptance-test.py` 的版本断言更新
- 相关文档：[README](../README.md)、[学习手册](learning-guide.md)、[架构说明](architecture.md)、[接口文档](api.md)、[简历说明](resume-project.md)、[后端基础](backend-fundamentals.md)

Day 5 的完整验收与压测结果已体现在本文；如需核对原始数据，优先看 `.tmp/day5/*-summary.json` 以及 `.tmp` 下对应日志。
