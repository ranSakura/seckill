# Day 3 验收报告：模拟支付、超时关单与补偿

> 日期：2026-12-24
> 应用版本：0.3.0
> 起始提交：`d56a29f`（Day 2 文档收尾）
> 结论：Day 3 目标全部实现；全量 89 个单元测试通过，Day 3 验收 **61/61** 通过，Day 1 冒烟回归 **44/44** 通过；首次验收暴露的 `DATETIME` 精度缺陷已修复并复验。

## 1. 目标与完成情况

| 计划项 | 实现 | 证据 |
| --- | --- | --- |
| 延迟队列（TTL + DLX），管理台可见延迟/死信流转 | `seckill.order.delay.queue` 使用队列级 `x-message-ttl`，到期死信路由到关单队列；统一 DLQ 承接处理失败与非法消息 | 验收脚本检查拓扑参数、消息积压和 DLQ 增加；管理台可见队列参数 |
| 事务提交后发送延迟消息 | 订单事务内发布 `OrderCreatedEvent`，`@TransactionalEventListener(phase = AFTER_COMMIT)` 发延迟消息；发送失败由兜底扫描接管 | 单元测试覆盖 afterCommit 监听器；验收确认关单消息在订单落库后出现 |
| 关单消费者：CAS 关单、DB 回补、Redis 回补、幂等 | `OrderCloseService` 用 CAS 关单；数据库库存回补在同一事务；`restore_stock.lua` 在提交后回补 Redis，不恢复购买资格 | 验收覆盖延迟/兜底关单、重复关单、支付后关单消息、资格保留 |
| 兜底定时扫描过期未支付订单 | `OrderTimeoutFallbackTask` 每 15 秒扫描 `status=0 AND expire_at <= now-5s`，与延迟消费者共用 `OrderCloseService` | 单元测试 + 延迟消息失败时仍可关单的链路设计；验收覆盖兜底关单 |
| 支付模拟：CAS、发券、幂等、超时后禁止支付 | `OrderPaymentService` 用 `SELECT ... FOR UPDATE`、状态 CAS 和 `t_user_coupon.order_no` 唯一约束实现 | 验收覆盖支付发券、6 路重复支付、已关闭/已过期支付 6004 |
| 补偿完善：发送失败回滚、消费业务失败补偿、补偿幂等键 | 订单消息发送失败回滚 Redis；消费业务失败调用 `rollback.lua` 后 ACK；预扣与关单共用 `seckill:compensate:{orderNo}` 幂等标记 | 单元测试与 Day 3 验收；Day 2 已有链路回归基础上保留 |
| 死信处理：本地重试、DLQ、失败日志 | 下单/关单消费者均手动 ACK、本地退避重试、耗尽后 NACK 进统一 DLQ；非法消息直接 NACK；关键路径记录 ERROR 日志 | 验收注入非法关单消息，确认 DLQ +1 且无消费者 |
| 全链路场景测试 | 下单→支付、下单→超时关单、并发支付+关单、重复消息、重复关单 | Day 3 验收 61 项检查 |

## 2. 验证环境

| 组件 | 版本 / 说明 |
| --- | --- |
| JDK | 17 |
| Spring Boot | 3.2.5 |
| MySQL | Docker Compose 中的 MySQL 8.0，库 `seckill`，端口 3306 |
| Redis | Docker Compose 中的 Redis 7.2-alpine，端口 6379 |
| RabbitMQ | Docker Compose 中的 RabbitMQ 3.13-management-alpine；管理台 15672 |
| 应用 | `target/seckill-system.jar`，版本 0.3.0，端口 8080 |
| 关键配置 | `seckill.order.pay-timeout=${ORDER_PAY_TIMEOUT:30s}`；兜底扫描 15 秒；宽限 5 秒；单批 100 笔 |

说明：默认 30 秒支付时限是为了本地演示与验收，生产场景通常会更长。延迟队列的 TTL 是队列级参数，修改 `pay-timeout` 后必须删除旧队列再重启，否则 RabbitMQ 会因队列参数不一致拒绝声明。

## 3. 交付内容

### 3.1 核心代码

| 模块 | 位置 |
| --- | --- |
| 延迟关单拓扑与消息 | `src/main/java/com/example/seckill/mq/RabbitConfig.java`、`OrderCloseMessage.java`、`OrderCloseMessageProducer.java`、`OrderCloseMessageConsumer.java` |
| 订单创建后事件 | `OrderCreatedEvent.java`、`OrderCloseAfterCommitListener.java`；`OrderCreationService` 在事务中发布事件 |
| 关单与兜底 | `service/OrderCloseService.java`、`task/OrderTimeoutFallbackTask.java`、`resources/lua/restore_stock.lua` |
| 支付与优惠券 | `service/OrderPaymentService.java`、`service/UserCouponQueryService.java`、`entity/UserCoupon.java`、`mapper/UserCouponMapper.java`、`common/UserCouponStatus.java` |
| 接口 | `controller/OrderController.java` 的 `POST /api/v1/orders/{orderNo}/pay`、`controller/UserCouponController.java` 的 `GET /api/v1/users/me/coupons` |
| 数据模型 | `db/init.sql`：新增 `t_user_coupon`，订单时间列改为 `DATETIME(6)`，并附带兼容旧库的幂等 `ALTER TABLE` |
| 配置 | `application.yml`：`pay-timeout`、兜底扫描间隔/宽限/批量、版本 `0.3.0`；`config/OrderProperties.java` 新增扫描配置；启动类新增 `@EnableScheduling` |
| 测试 | `src/test/java/...` 新增 Day 3 的支付、关单、消费者、生产者、监听器、兜底任务、优惠券查询测试；更新 `OrderCreationServiceTest` |
| 验收脚本 | `scripts/day3-acceptance-test.py` |

### 3.2 接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/api/v1/orders/{orderNo}/pay` | 仅本人待支付且未过期订单可支付；支付成功发一张用户券；重复支付幂等；关闭/过期返回 6004 |
| GET | `/api/v1/users/me/coupons` | 分页查询本人用户券，按领取时间倒序 |

接口细节见 [api.md](api.md)。

## 4. 验证结果

### 4.1 单元测试

执行 `.\mvnw.cmd test`，Surefire 结果全部为 0 失败、0 错误：

| 阶段 | 测试数 | 主要覆盖 |
| --- | --- | --- |
| Day 1 | 17 | JWT、注册登录、Redis 健康检查 |
| Day 2 | 37 | 秒杀主流程、订单查询/创建、限流、订单号、下单消费者、统计 |
| Day 3 | 35 | 支付发券幂等、关单与 Redis 回补、关单消费者、延迟生产者、afterCommit 监听、兜底任务、优惠券查询 |
| 合计 | **89** | JUnit 5 + Mockito |

Day 3 新增测试类：`OrderPaymentServiceTest`（9）、`OrderCloseServiceTest`（8）、`UserCouponQueryServiceTest`（3）、`OrderCloseMessageConsumerTest`（6）、`OrderCloseMessageProducerTest`（3）、`OrderCloseAfterCommitListenerTest`（2）、`OrderTimeoutFallbackTaskTest`（4）。

### 4.2 Day 3 验收

```powershell
python -X utf8 scripts/day3-acceptance-test.py
```

最终结果：**61/61 项检查通过**。

| 验收场景 | 结果 |
| --- | --- |
| `/actuator/health` | HTTP 200、整体 UP，db/redis/rabbit 组件均 UP |
| RabbitMQ Day 3 拓扑 | 延迟交换机和队列存在；关单队列存在；延迟队列无消费者；队列级 `x-message-ttl=30000`；死信路由正确 |
| 支付 | 支付成功 `PAID` 并生成优惠券；6 路重复支付后订单仍为 `PAID`，只存在一张用户券 |
| 超时关单 | 延迟消息到期后关单；实测关单延迟 `0.0s`；状态 `CLOSED` |
| 关单库存回补 | 数据库与 Redis 库存同时恢复 1；用户购买资格保留；重复秒杀仍返回原订单号 |
| 重复关单 / 已支付订单收到关单消息 | 状态不变、不重复回补库存 |
| 并发支付 vs 关单 | 6 路支付与关单竞争，最终状态与统计一致，不出现同时 PAID 与 CLOSED 的矛盾 |
| 优惠券一致性 | 支付成功券数量与终态一致；关单未发券 |
| 非法关单消息 | 进入统一 DLQ，DLQ 数量增加 1，DLQ 无消费者 |

本次验收的最终样本：

- 支付订单：`S2026122415012600000008`，状态 `PAID`
- 超时关单订单：`S2026122415012600000009`，状态 `CLOSED`，关单延迟 `0.0s`
- 竞态订单：`S2026122415012600000010`，最终状态 `PAID`，统计 `{totalStock:1, dbStock:0, redisStock:0, redisUsers:1, orderCount:1, pendingCount:0, paidCount:1, closedCount:0}`

### 4.3 回归与历史结果

| 验证项 | 结果 | 说明 |
| --- | --- | --- |
| Day 3 验收 | 61/61 | 2026-12-24，v0.3.0 |
| Day 1 冒烟 | 44/44 | 2026-12-24，v0.3.0 回归 |
| Day 2 验收 | 47/47 | Day 2 阶段记录；不代表 Day 3 后重新执行 |
| 单元测试 | 89/89 | Day 3 最终构建时执行 |

## 5. 缺陷复盘：延迟关单消息“早到”导致 12 秒延迟

### 5.1 现象

在 `v0.3.0` 第一次执行 Day 3 验收时，其余检查通过，但以下检查失败：

```text
[FAIL] 延迟队列在到期后 5 秒内触发关单 失败：实际延迟 12.0s
```

验收脚本期望延迟关单在到期后 5 秒内完成（给兜底扫描留出的宽限窗口之外），实际却等待了 12 秒。

### 5.2 根因

1. 原始 `t_order.expire_at` 类型是 `DATETIME`（秒精度）。Java 中 `expireAt = LocalDateTime.now().plus(payTimeout)` 带有毫秒/微秒；写入 MySQL 时被**四舍五入到秒**，数据库里的截止时间比 Java 生成的截止时间最多晚 0.5 秒。
2. 延迟消息的 TTL 从消息发送时刻开始计时（默认 30 秒）。消息到达关单消费者时，`now` 可能仍早于数据库存储的 `expire_at`，尽管已经非常接近。
3. 关单 SQL 的 CAS 条件要求 `status = 0 AND expire_at <= now`。此时更新 0 行，`OrderCloseService.closeOrder` 返回 `null` 表示“无需关闭”。
4. 关单消费者把 `null` 当作正常完成并 ACK 消息，不会重新投递。
5. 最终只能由 `OrderTimeoutFallbackTask` 在 `expire_at + 5 秒宽限` 后、下一个 15 秒扫描周期中关闭订单，于是观察到约 12 秒延迟。

### 5.3 修复

把订单时间列改为 `DATETIME(6)`，保留微秒精度；为了兼容已经初始化过的旧库，在 `db/init.sql` 末尾增加幂等 `ALTER TABLE`：

```sql
ALTER TABLE t_order
    MODIFY COLUMN expire_at DATETIME(6) NOT NULL COMMENT '支付截止时间',
    MODIFY COLUMN paid_at DATETIME(6) DEFAULT NULL COMMENT '支付时间',
    MODIFY COLUMN closed_at DATETIME(6) DEFAULT NULL COMMENT '关闭时间';
```

重新执行初始化脚本并重启应用后复跑验收，**61/61 通过，实测关单延迟 0.0s**。

### 5.4 这次缺陷带来的经验

- 跨存储类型对齐同样是正确性的一部分：Java 的 `LocalDateTime`、MySQL 的 `DATETIME(6)`、消息 TTL 的计时起点差一点，都会让“看起来是时序问题”的错误出现。
- “查不到需要处理的数据”不一定等于“无需处理”。如果业务语义是“时间未到应稍后重试”，就不能简单 ACK；当前实现用兜底扫描保证最终正确，但实时性会退化。
- 端到端验收脚本必须能观察真实时间窗口，不能只断言最终状态，否则这个缺陷会被忽略。
- 修完代码要重跑同一验收脚本，而不是只看日志。

## 6. 复现步骤

1. 启动中间件（需要 Docker Desktop 正在运行）：

   ```powershell
   docker compose up -d
   docker compose ps
   ```

2. 初始化/升级数据库（脚本可重复执行，不会删数据）：

   ```powershell
   Get-Content .\db\init.sql -Raw | docker compose exec -T mysql mysql -uroot -proot123
   ```

3. 运行单元测试（JDK 17）：

   ```powershell
   .\mvnw.cmd test
   ```

4. 启动应用（默认 30 秒支付超时）：

   ```powershell
   .\mvnw.cmd spring-boot:run
   ```

5. 确认健康检查可用（db/redis/rabbit 均为 UP），另开一个终端执行：

   ```powershell
   python -X utf8 scripts/day3-acceptance-test.py
   ```

   如果修改了 `seckill.order.pay-timeout`，需同步传入 `--delay-ttl-ms`；如果看到启动失败提示队列参数不一致，请删除旧的 `seckill.order.delay.queue` 后重启应用。

6. 可选：运行 Day 1 回归：

   ```powershell
   python -X utf8 scripts/day1-smoke-test.py
   ```

Day 2 验收脚本对“未支付订单是否仍为 PENDING”有假设，Day 3 之后默认 30 秒关单可能影响它，因此 Day 2 结果作为历史记录保留；如需复跑，建议临时以 `ORDER_PAY_TIMEOUT=30m` 启动应用或把该次运行视为历史阶段验证。

## 7. 已知限制

- 支付是模拟接口，没有真实渠道、回调验签、退款、对账；优惠券仅完成发放和查询，没有核销、使用、过期状态流转。
- 关单后的 Redis 库存回补是数据库提交后的 best-effort：失败会重试并记录 ERROR，但不会回滚数据库关单，需要人工/定时对账。
- 延迟消息若在 `expire_at` 之前极早到达，当前消费者会 ACK，之后依赖兜底任务补关；`DATETIME(6)` 修复消除的是本项目的数据库精度问题，并没有让消费者具备“提前到期重排”的能力。
- 死信队列没有自动重放、告警和运维界面；消费者重试耗尽时保留 Redis 预扣，等待人工核对，避免在事务结果不确定时重复归还库存造成超卖。
- 延迟队列 TTL 是队列级参数，不能按订单设置不同时限；修改配置需要重建队列。
- 兜底扫描按批（默认 100 笔）处理，不保证强实时；多实例下依赖 CAS 幂等，没有分布式调度锁。
- 项目没有做吞吐量/QPS 压测，验证重点是并发正确性、幂等与故障路径。

## 8. 提交与文档

Day 3 的交付拆分为三次提交：

1. `63b2327` `feat(order): 完成超时关单、模拟支付与优惠券发放`
2. `6e65597` `test(seckill): 补充 Day 3 单元测试与端到端验收脚本`
3. `docs: 补充 Day 3 文档并拆分学习手册与简历说明`（本报告及以下文档所在的提交）

相关文档：

- 架构与设计：[architecture.md](architecture.md)
- 接口文档：[api.md](api.md)
- 学习手册：[learning-guide.md](learning-guide.md)
- 简历/面试用项目说明：[resume-project.md](resume-project.md)
- 项目总览：[../README.md](../README.md)
