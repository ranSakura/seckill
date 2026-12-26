# 接口文档（Day 1–Day 5）

Base URL：`http://localhost:8080`

在线调试：启动应用后访问 [http://localhost:8080/doc.html](http://localhost:8080/doc.html)（Knife4j）。在 Knife4j 右上角“Authorize”中填入 `Bearer <token>` 即可调试受保护接口。

## 1. 通用约定

### 1.1 响应包络

所有业务接口统一返回：

```json
{
  "code": 0,
  "message": "success",
  "data": {},
  "timestamp": 1798000000000,
  "traceId": "7b2f4c1a9d3e4f6a8b0c2d4e6f8a0b1c"
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `code` | int | `0` 成功；非 `0` 为业务错误码，见第 7 节 |
| `message` | string | 成功时为 `success`；失败时为具体提示或错误码默认文案 |
| `data` | any | 业务数据；失败时为 `null` |
| `timestamp` | long | 服务端毫秒时间戳 |
| `traceId` | string | 本次请求的追踪 ID；成功与失败响应均包含，便于和日志关联 |

> **HTTP 状态码约定**：可预期的业务失败（参数错误、未登录、无权限、资源不存在、冲突等）由全局异常处理器或拦截器写出 JSON，**HTTP 状态码统一为 200**，客户端必须读取 `code` 判断结果。框架级故障（如连接被拒绝、进程未启动）不在该约定内。

### 1.2 traceId

- 每个 HTTP 请求都经过 `TraceIdFilter`。客户端可传 `X-Trace-Id` 请求头（建议 8–64 位字母、数字、下划线或短横线）；不合法或未传时服务端自动生成 32 位十六进制 ID。
- 响应头 `X-Trace-Id` 返回最终使用的 traceId，响应体顶层 `traceId` 字段与之相同。
- 服务端日志格式包含 `traceId`，排查一次请求的完整处理链路时可直接搜索该值；响应体、响应头、日志三者可互相对应。

### 1.3 认证

- 请求头：`Authorization: Bearer <token>`（`Bearer` 大小写不敏感）
- Token 由登录接口返回，JWT 使用 HS256，默认有效期 24 小时。
- Token 载荷：`sub` = 用户 ID，`username`、`role`、`iss`、`iat`、`exp`。

| 访问级别 | 路径 | 说明 |
| --- | --- | --- |
| 公开 | `POST /api/v1/auth/register`、`POST /api/v1/auth/login` | 注册、登录 |
| 公开 | `GET /api/v1/activities`、`GET /api/v1/activities/{id}` | 活动列表、详情 |
| 需要登录 | 其他 `/api/v1/**` | 当前包括 `GET /api/v1/auth/me`、抢购下单、订单查询、我的订单、模拟支付、我的优惠券 |
| 需要 ADMIN | `/api/v1/admin/**` | 当前包括活动创建、编辑、发布、活动库存与订单统计 |

无 Token / Token 无效返回 `4010`；普通用户访问管理端返回 `4030`。公开接口即使携带无效的 `Authorization` 头也不会被拦截器拒绝。

### 1.4 时间格式

- 日期时间：`yyyy-MM-dd HH:mm:ss`，按 `Asia/Shanghai` 解释，例如 `2026-12-25 10:00:00`。
- 请求中的时间格式错误返回 `4001`。

### 1.5 请求约定

- 请求体和响应体均为 `application/json`，UTF-8。
- 所有金额字段单位为“元”，最多两位小数。
- Controller 已启用参数校验（`@Validated` 与字段约束）。缺少参数、分页越界、路径 ID 非正、内容类型不支持、JSON 无法解析等均统一返回 `4001`，不会裸抛 Spring 默认错误页；请求校验失败同样带 `traceId`。
- 限流是对单用户生效的：同一用户 1 秒滑动窗口内最多 5 次抢购请求，超过返回 `4290`；限流依赖 Redis，Redis 出错时 fail-closed 返回 `5000`。具体规则见 5.9 节。

## 2. 认证模块

### 2.1 用户注册

`POST /api/v1/auth/register` · 公开

请求体：

```json
{
  "username": "alice_01",
  "password": "Passw0rd!",
  "phone": "13800000001"
}
```

| 字段 | 必填 | 规则 |
| --- | --- | --- |
| `username` | 是 | 4–20 位，仅字母、数字、下划线：`^[a-zA-Z0-9_]{4,20}$` |
| `password` | 是 | 8–32 位，必须同时包含字母和数字 |
| `phone` | 否 | 若填写，需匹配 `^1[3-9]\d{9}$`；空字符串按未填写处理 |

成功响应：

```json
{
  "code": 0,
  "message": "success",
  "data": {
    "id": 2,
    "username": "alice_01",
    "phone": "13800000001",
    "role": "USER",
    "createdAt": "2026-12-23 15:10:00"
  },
  "timestamp": 1798000000000
}
```

说明：

- 注册用户角色固定为 `USER`，不能被请求体指定为 `ADMIN`。
- 密码使用 BCrypt 哈希后存储，任何接口都不返回密码字段。
- 用户名在数据库有唯一索引 `uk_user_username`；并发注册同名用户时由唯一索引兜底，返回 `4090`“用户名已存在”。
- 该接口不自动登录，不返回 Token；注册后需调用登录接口。

### 2.2 用户登录

`POST /api/v1/auth/login` · 公开

请求体：

```json
{
  "username": "alice_01",
  "password": "Passw0rd!"
}
```

成功响应：

```json
{
  "code": 0,
  "message": "success",
  "data": {
    "token": "eyJhbGciOiJIUzI1NiJ9...",
    "tokenType": "Bearer",
    "expiresIn": 86400,
    "userId": 2,
    "username": "alice_01",
    "role": "USER"
  },
  "timestamp": 1798000000000
}
```

| 字段 | 说明 |
| --- | --- |
| `token` | JWT 字符串，后续放入 `Authorization: Bearer <token>` |
| `tokenType` | 固定 `Bearer` |
| `expiresIn` | 有效期，单位秒，默认 86400 |
| `role` | `USER` / `ADMIN` |

失败约定：

| 场景 | code | message |
| --- | --- | --- |
| 用户名不存在或密码错误 | 4001 | `用户名或密码错误`（两种情况提示一致，避免账号枚举） |
| 账号被禁用（`status != 1`） | 4030 | `账号已被禁用` |

本地默认管理员：`admin` / `Admin@123456`，由 `db/init.sql` 使用 `INSERT IGNORE` 写入；重复执行初始化脚本不会覆盖已修改的密码。

### 2.3 获取当前用户

`GET /api/v1/auth/me` · 需要登录

```bash
curl http://localhost:8080/api/v1/auth/me \
  -H "Authorization: Bearer <token>"
```

成功响应的 `data` 与注册接口的 `UserVO` 相同。服务端会再次查询数据库并校验 `status`；用户被删除或禁用后，即使 Token 未过期也返回：

```json
{
  "code": 4010,
  "message": "登录状态已失效，请重新登录",
  "data": null,
  "timestamp": 1798000000000
}
```

## 3. 活动查询（公开）

### 3.1 活动列表

`GET /api/v1/activities?page=1&size=10` · 公开

| 参数 | 默认 | 规则 |
| --- | --- | --- |
| `page` | 1 | 必须大于 0 |
| `size` | 10 | 必须在 1–50 之间 |

行为：

- 仅返回 `status != 0` 的活动（已发布 `1`、已结束 `2`），草稿对公开接口不可见。
- 按活动开始时间倒序、ID 倒序排列。
- 列表中的 `availableStock` 来自数据库优惠券表快照（不逐条查询 Redis）；详情接口才以 Redis 实时库存为准。

成功响应：

```json
{
  "code": 0,
  "message": "success",
  "data": {
    "records": [
      {
        "id": 1,
        "title": "双十二秒杀专场",
        "description": "每日 10:00 限量开抢",
        "startTime": "2026-12-25 10:00:00",
        "endTime": "2026-12-25 12:00:00",
        "status": 1,
        "statusText": "已发布",
        "couponId": 1,
        "couponName": "满 100 减 20 优惠券",
        "faceValue": 20.00,
        "price": 0.00,
        "totalStock": 100,
        "availableStock": 100
      }
    ],
    "total": 1,
    "page": 1,
    "size": 10,
    "pages": 1
  },
  "timestamp": 1798000000000
}
```

`ActivityVO` 字段：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `id` | long | 活动 ID |
| `title` / `description` | string | 标题、描述 |
| `startTime` / `endTime` | string | 活动起止时间 |
| `status` | int | 0 草稿、1 已发布、2 已结束 |
| `statusText` | string | 状态中文描述 |
| `couponId` / `couponName` | long / string | 优惠券信息 |
| `faceValue` | number | 优惠券面额（元） |
| `price` | number | 抢购价（元） |
| `totalStock` | int | 总库存 |
| `availableStock` | int | 剩余库存；详情接口优先取 Redis 的 `seckill:stock:{id}` |

参数非法（`page < 1` 或 `size` 不在 1–50）返回 `4001`。

### 3.2 活动详情

`GET /api/v1/activities/{id}` · 公开

`id` 必须为正整数，否则返回 `4001`“活动ID不合法”。

读取流程：

1. 查询空值缓存 `seckill:null:activity:{id}`，存在则返回 `4040`“活动不存在”。
2. 查询详情缓存 `seckill:activity:{id}`，命中则用 Redis 库存 `seckill:stock:{id}` 覆盖 `availableStock` 后返回。
3. 缓存未命中时查数据库；活动不存在或状态为草稿时写入 60 秒空值缓存并返回 `4040`“活动不存在”；活动没有优惠券时返回 `4040`“活动优惠券不存在”，并记录错误日志。
4. 查到后写入详情缓存（基础 10 分钟 + 0–120 秒随机抖动），并用 Redis 库存覆盖 `availableStock`。
5. Redis 读异常时降级查询数据库；Redis 写缓存异常只记录日志，不影响本次响应。

成功响应 `data` 即上面的 `ActivityVO` 结构。

缓存细节（运维/面试可讲）：

- 草稿活动被公开查询会返回 404，并写入空值缓存；发布活动时会同时删除详情缓存与空值缓存，避免发布后仍命中“不存在”。
- 详情接口的 `availableStock` 优先来自 `seckill:stock:{id}`；如果该 Key 不存在或 Redis 读失败，则展示缓存/数据库中的库存快照。
- Redis 中损坏的 JSON 会被删除并按未命中处理。

## 4. 管理端活动接口（需要 ADMIN）

调用前先用管理员账号登录并携带 Token。无 Token 返回 `4010`；角色不是 `ADMIN` 返回 `4030`“无权限，仅管理员可访问”。

### 4.1 创建活动

`POST /api/v1/admin/activities`

请求体：

```json
{
  "title": "双十二秒杀专场",
  "description": "每日 10:00 限量开抢",
  "startTime": "2026-12-25 10:00:00",
  "endTime": "2026-12-25 12:00:00",
  "couponName": "满 100 减 20 优惠券",
  "faceValue": 20.00,
  "price": 0.00,
  "totalStock": 100
}
```

| 字段 | 必填 | 规则 |
| --- | --- | --- |
| `title` | 是 | 不超过 100 字符，首尾空白会被去除 |
| `description` | 否 | 不超过 500 字符；空白字符串按 `null` 处理 |
| `startTime` | 是 | `yyyy-MM-dd HH:mm:ss` |
| `endTime` | 是 | 必须晚于 `startTime`，且必须晚于当前时间 |
| `couponName` | 是 | 不超过 100 字符 |
| `faceValue` | 是 | ≥ 0.01，最多 8 位整数、2 位小数 |
| `price` | 是 | ≥ 0，最多 8 位整数、2 位小数 |
| `totalStock` | 是 | 1–1,000,000 |

行为：

- 活动与优惠券在同一个数据库事务中创建；任一步失败整体回滚。
- 活动初始状态为草稿 `0`，`availableStock = totalStock`。
- **不写 Redis**；草稿不会出现在公开列表。

成功响应 `data` 为 `ActivityVO`，其中 `status=0`、`statusText=草稿`。

### 4.2 发布活动并预热 Redis

`POST /api/v1/admin/activities/{id}/publish`

无请求体。成功响应：

```json
{
  "code": 0,
  "message": "success",
  "data": {
    "id": 1,
    "title": "双十二秒杀专场",
    "status": 1,
    "statusText": "已发布",
    "totalStock": 100,
    "availableStock": 100
  },
  "timestamp": 1798000000000
}
```

校验与失败码：

| 场景 | code | message 示例 |
| --- | --- | --- |
| `id` 非正整数 | 4001 | `活动ID不合法` |
| 活动不存在 | 4040 | `活动不存在` |
| 活动已经发布 | 4090 | `活动已发布，请勿重复发布` |
| 状态为已结束，或结束时间不晚于当前时间 | 6002 | `活动已结束，无法发布` |
| 开始时间不早于结束时间 | 4001 | `活动时间配置错误` |
| 优惠券不存在 | 4040 | `活动优惠券不存在` |
| 库存配置 ≤ 0 | 4001 | `活动库存配置错误` |
| 并发发布导致 CAS 更新失败 | 4090 | `活动状态已变更，请刷新后重试` |
| Redis 预热失败（已尝试补偿回滚状态） | 5000 | `活动发布失败：库存预热失败，请稍后重试` |

发布步骤：

1. 校验状态必须为草稿；用 SQL `UPDATE t_activity SET status = 1 WHERE id = ? AND status = 0` 做 CAS，防止并发重复发布。
2. 数据库状态提交后，依次执行：删除详情缓存与空值缓存 → 删除 `seckill:users:{id}` → 写入 `seckill:stock:{id}`。
3. 库存 Key 的 TTL = `max(活动结束时间 - 当前时间 + 1 天, 60 秒)`，值为优惠券 `available_stock`。
4. 任一 Redis 操作抛出异常时，尝试执行 `UPDATE ... SET status = 0 WHERE id = ? AND status = 1` 补偿回滚，并返回 `5000`。

> 一致性说明：数据库与 Redis 之间没有分布式事务。上面的补偿能覆盖大部分普通异常，但进程崩溃、Redis 响应丢失或补偿本身失败时，可能出现“活动已发布但库存未预热/已被预热的库存与状态不一致”。日志会标记需要人工检查；后续迭代考虑本地消息表、重试任务或对账修复。详细分析见 [architecture.md](architecture.md)。

### 4.3 编辑活动（Day 4）

`PUT /api/v1/admin/activities/{id}`

请求体字段与创建接口相同，但**不能修改库存**：没有 `totalStock` 字段，更新 SQL 也不会写 `available_stock` / `total_stock`。

```json
{
  "title": "双十二秒杀专场（更新）",
  "description": "每日 10:00 限量开抢",
  "startTime": "2026-12-25 10:00:00",
  "endTime": "2026-12-25 12:00:00",
  "couponName": "满 100 减 20 优惠券",
  "faceValue": 20.00,
  "price": 0.00
}
```

| 字段 | 必填 | 规则 |
| --- | --- | --- |
| `title` | 是 | 不超过 100 字符，首尾空白会被去除 |
| `description` | 否 | 不超过 500 字符；空白字符串按 `null` 处理 |
| `startTime` / `endTime` | 是 | `yyyy-MM-dd HH:mm:ss`；`endTime > startTime` |
| `couponName` | 是 | 不超过 100 字符 |
| `faceValue` | 是 | ≥ 0.01，最多 8 位整数、2 位小数 |
| `price` | 是 | ≥ 0，最多 8 位整数、2 位小数 |

行为：

- 仅活动状态为草稿或已发布时可编辑；已结束活动返回 `6002`“活动已结束，无法修改”。
- 草稿可以修改开始/结束时间，但新 `endTime` 必须晚于当前时间；已发布活动不能修改开始/结束时间，尝试修改返回 `4090`“已发布活动不能修改开始或结束时间”。
- 活动与优惠券在同一个数据库事务中按字段白名单更新；库存字段不参与更新，不会覆盖并发订单对 `available_stock` 的扣减。
- 数据库提交成功后，删除 `seckill:activity:{id}` 与 `seckill:null:activity:{id}` 两个缓存键，下一次公开详情请求重建缓存。缓存删除失败时返回 `5000`“活动已更新，但缓存清理失败，请稍后重试”；此时数据库已经更新，客户端应重试编辑或等待缓存 TTL 过期。
- 成功响应 `data` 为更新后的 `ActivityVO`（`availableStock` 来自优惠券数据库当前值）。

| 场景 | code | message 示例 |
| --- | --- | --- |
| 参数不合法 / 时间关系错误 | 4001 | `活动结束时间必须晚于当前时间` |
| 活动或优惠券不存在 | 4040 | `活动不存在` / `活动优惠券不存在` |
| 活动已结束（状态 2 或已过结束时间） | 6002 | `活动已结束，无法修改` |
| 已发布活动修改时间 | 4090 | `已发布活动不能修改开始或结束时间` |
| 并发修改导致活动更新落空 | 4090 | `活动状态已变更，请刷新后重试` |
| 优惠券更新失败 | 5000 | `优惠券更新失败，请稍后重试` |
| 更新成功但删除缓存失败 | 5000 | `活动已更新，但缓存清理失败，请稍后重试` |

## 5. 秒杀、订单与支付（Day 2–Day 5）

> 秒杀下单是异步流程：`POST /api/v1/seckill/{activityId}/orders` 返回的 `QUEUED` 仅表示 Redis 预扣成功、消息已发出，此时订单尚未写入数据库。后台消费者完成库存 CAS 与订单插入后，单条订单查询会返回 `PENDING`。订单落库后，支付接口可将其从 `PENDING` 转为 `PAID`，超时关单可将其转为 `CLOSED`；状态取值见 5.2 节。

### 5.1 提交抢购订单

`POST /api/v1/seckill/{activityId}/orders` · 需要登录 · 无请求体

路径参数：

| 参数 | 类型 | 说明 |
| --- | --- | --- |
| `activityId` | long | 活动 ID，必须大于 0 |

首次提交成功：

```json
{
  "code": 0,
  "message": "抢购成功，订单处理中",
  "data": {
    "orderNo": "S2026122509300000000001",
    "status": "QUEUED"
  },
  "timestamp": 1798000000000
}
```

同一用户重复提交同一活动（幂等返回同一订单号）：

```json
{
  "code": 0,
  "message": "您已抢购过该活动，请勿重复提交",
  "data": {
    "orderNo": "S2026122509300000000001",
    "status": "QUEUED"
  },
  "timestamp": 1798000000000
}
```

失败场景：

| code | 典型 message | 触发条件 |
| --- | --- | --- |
| 4001 | 活动ID不合法 | `activityId` 小于等于 0 |
| 4010 | 未登录或登录已失效 | 未携带有效 Token |
| 4040 | 活动不存在 | 活动不存在、是草稿或未发布 |
| 4290 | 请求过于频繁，请稍后重试 | 同一用户 1 秒滑动窗口内的抢购请求超过 5 次 |
| 6001 | 活动未开始 | 当前时间早于活动开始时间 |
| 6002 | 活动已结束 | 活动状态为已结束，或当前时间已达到结束时间 |
| 6003 | 优惠券已抢光 | Redis 库存为 0 |
| 5000 | 活动库存未预热，请稍后重试 | 活动已发布但 `seckill:stock:{id}` 不存在或格式异常 |
| 5000 | 下单消息发送失败，请稍后重试 | RabbitMQ 发送异常、确认超时或消息被退回；服务端会尝试回滚 Redis 预扣 |
| 5000 | 订单状态异常，请稍后重试 | 命中重复判断但读取不到已有订单映射等异常状态 |

处理流程与语义：

1. 先按登录用户执行 1 秒滑动窗口限流（默认最多 5 次，Redis `TIME` + ZSET + Lua 原子执行）；Redis 限流失败会 fail-closed 返回 `5000`，不会降级放行。第 6 次请求在窗口内返回 `4290`。
2. 校验活动存在、已发布、处于开始/结束时间窗口内；再执行 `seckill.lua`，原子完成“库存校验、一人一单校验、库存预扣、记录已购用户、写入 `userId → orderNo` 映射”。
3. 预扣成功后立即再次检查活动结束时间：如果在“前置校验”和“Lua 执行”之间刚好到达结束时间，调用 `rollback.lua` 补偿并返回 `6002`，避免活动结束后仍受理订单。
4. 生成订单消息，发送到 RabbitMQ 并等待 publisher confirm（默认最多 5 秒）；发送失败或超时会调用 `rollback.lua` 归还库存并删除排队快照。
5. 返回 `QUEUED` 后，客户端应通过单条订单查询轮询结果。重复请求不会进入 Lua 扣库存分支，而是直接返回已存在的订单号。
6. 订单最终是否成功以数据库订单和订单查询结果为准；`QUEUED` 不是订单已创建。

### 5.2 查询单条订单

`GET /api/v1/orders/{orderNo}` · 需要登录

路径参数：

| 参数 | 类型 | 说明 |
| --- | --- | --- |
| `orderNo` | string | 订单号 |

只能查询当前登录用户自己的订单。订单不存在、属于他人、或尚未落库且没有匹配的排队快照时，统一返回 `4040`“订单不存在”，避免暴露他人订单是否存在。

已落库订单示例：

```json
{
  "code": 0,
  "message": "success",
  "data": {
    "orderNo": "S2026122509300000000001",
    "status": "PENDING",
    "statusText": "待支付",
    "activityId": 1,
    "couponId": 1,
    "amount": 0.00,
    "expireAt": "2026-12-25 10:00:00",
    "paidAt": null,
    "closedAt": null,
    "createdAt": "2026-12-25 09:30:00"
  },
  "timestamp": 1798000000000
}
```

尚未落库但排队快照存在时的响应：

```json
{
  "code": 0,
  "message": "success",
  "data": {
    "orderNo": "S2026122509300000000001",
    "status": "QUEUED",
    "statusText": "排队中"
  },
  "timestamp": 1798000000000
}
```

此时 `data` 只填充 `orderNo`、`status`、`statusText`，其余字段为空。错误码：`4010` 未登录；`4040` 订单不存在/不属于当前用户；`5000` 订单查询服务暂不可用（例如 Redis 读取排队快照失败）。

订单状态：

| status | statusText | 含义 |
| --- | --- | --- |
| `QUEUED` | 排队中 | Redis 排队快照存在，订单尚未落库 |
| `PENDING` | 待支付 | 已落库，数据库 `t_order.status = 0` |
| `PAID` | 已支付 | 支付成功后的状态（`status = 1`） |
| `CLOSED` | 已关闭 | 超时关单后的状态（`status = 2`） |

### 5.3 查询我的订单

`GET /api/v1/users/me/orders?page=1&size=10` · 需要登录

| 参数 | 默认值 | 规则 |
| --- | --- | --- |
| `page` | `1` | 必须大于 0 |
| `size` | `10` | 1–50 |

只返回当前用户已经落库的订单，按创建时间倒序、ID 倒序；不包含仍在排队的 `QUEUED` 订单。返回 `PageResult`：

```json
{
  "code": 0,
  "message": "success",
  "data": {
    "records": [
      {
        "orderNo": "S2026122509300000000001",
        "status": "PENDING",
        "statusText": "待支付",
        "activityId": 1,
        "couponId": 1,
        "amount": 0.00,
        "expireAt": "2026-12-25 10:00:00",
        "paidAt": null,
        "closedAt": null,
        "createdAt": "2026-12-25 09:30:00"
      }
    ],
    "total": 1,
    "page": 1,
    "size": 10,
    "pages": 1
  },
  "timestamp": 1798000000000
}
```

错误码：`4001` 页码或每页条数不合法；`4010` 未登录。

### 5.4 活动库存与订单统计

`GET /api/v1/admin/activities/{id}/stats` · 需要 ADMIN

返回活动总库存、数据库剩余库存、Redis 库存与已购用户数、各状态订单数量以及 Day 4 新增、Day 5 明确读取口径的一致性比较字段；用于对账验收和调试。

```json
{
  "code": 0,
  "message": "success",
  "data": {
    "totalStock": 100,
    "dbStock": 0,
    "redisStock": 0,
    "redisUsers": 100,
    "orderCount": 100,
    "pendingCount": 100,
    "paidCount": 0,
    "closedCount": 0,
    "dbStockConsistent": true,
    "redisStockConsistent": true
  },
  "timestamp": 1798000000000,
  "traceId": "7b2f4c1a9d3e4f6a8b0c2d4e6f8a0b1c"
}
```

| 字段 | 说明 |
| --- | --- |
| `totalStock` | 优惠券总库存 |
| `dbStock` | 数据库 `available_stock` |
| `redisStock` | `seckill:stock:{id}`；活动未预热或 Redis 不可用时为 `null` |
| `redisUsers` | `seckill:users:{id}` 的 SCARD；Redis 不可用时为 `null` |
| `orderCount` | 该活动全部已落库订单数 |
| `pendingCount` / `paidCount` / `closedCount` | 状态为 0 / 1 / 2 的订单数 |
| `dbStockConsistent` | 读取时刻的数据库库存恒等式：`totalStock == dbStock + pendingCount + paidCount`；关闭订单（status=2）不计入，因为其库存已回补 |
| `redisStockConsistent` | 读取时刻 Redis 库存与 DB 可用库存是否相等；`redisStock` 或 `dbStock` 为 `null` 时该字段为 `null` |

说明：Day 5 起 `getStats` 通过只读的 `REPEATABLE_READ` 事务读取数据库侧数据，活动、优惠券与四种订单计数来自同一个数据库快照，因此 `dbStockConsistent` 不会再因两次 COUNT 之间的订单状态迁移而被误判。Redis 库存与用户数仍是独立读取，且异步消费、关单回补和 queued 快照不参与数据库事务，所以在订单落库/超时关单仍在进行时，`redisStockConsistent` 仍可能短暂为 `false`；最终核对应等待 `pendingCount=0` 且补偿处理完成。`dbStockConsistent` / `redisStockConsistent` 只代表读取时刻的比较结果，该接口用于对账与演示，不应当作为强一致依据。Redis 读取异常时，`redisStock` 与 `redisUsers` 均返回 `null`，两个一致性字段为 `null`。错误码：`4001` 活动 ID 不合法；`4010` 未登录；`4030` 非管理员；`4040` 活动或优惠券不存在。

### 5.5 异步订单消息与 RabbitMQ 拓扑

创建订单消息由 `OrderMessageProducer` 发送，消费者为 `OrderMessageConsumer`。消息体字段：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `orderNo` | string | 订单号，同时作为消息 ID 与幂等键 |
| `userId` | long | 抢购用户 ID |
| `activityId` | long | 活动 ID |
| `couponId` | long | 优惠券 ID |
| `amount` | number | 抢购价快照（元） |
| `createTime` | datetime | 抢购消息创建时间，格式 `yyyy-MM-dd HH:mm:ss` |

RabbitMQ 拓扑：

| 类型 | 名称 | 说明 |
| --- | --- | --- |
| Direct Exchange | `seckill.order.exchange` | 业务交换机 |
| Queue | `seckill.order.queue` | 订单队列，routing key `seckill.order.create`，绑定业务交换机 |
| Direct Exchange | `seckill.order.delay.exchange` | 延迟关单交换机 |
| Queue | `seckill.order.delay.queue` | 延迟关单队列，routing key `seckill.order.delay`；队列级 TTL（同 `pay-timeout`，默认 30000ms），到期经 DLX 转到 close exchange |
| Direct Exchange | `seckill.order.close.exchange` | 关单交换机 |
| Queue | `seckill.order.close.queue` | 关单队列，routing key `seckill.order.close`；异常/非法消息经 DLX 进入统一 DLQ |
| Direct Exchange | `seckill.order.dlx.exchange` | 死信交换机 |
| Queue | `seckill.order.dlx.queue` | 统一死信队列，routing key `seckill.order.dead`，无自动消费者 |

消费者使用手动 ACK、prefetch 20、并发 4–8、`default-requeue-rejected=false`。`OrderMessageConsumer` 消费订单队列；`OrderCloseMessageConsumer` 消费关单队列。下单消费者遇到业务失败时先补偿 Redis 预扣再 ACK（补偿失败进入 DLQ）；关单消费者成功或无需关单时 ACK；两者遇到系统异常都本地重试（默认 3 次，退避基数 200ms），耗尽后 `nack(requeue=false)` 进入 DLQ。延迟关单消息在订单创建事务提交后发送；发送失败由定时兜底扫描补偿。可通过 RabbitMQ 管理台 <http://localhost:15672>（本地默认 `seckill` / `seckill123`）查看队列堆积、消费者数量与死信。可靠性边界见 [architecture.md](architecture.md)。

### 5.6 模拟支付

`POST /api/v1/orders/{orderNo}/pay` · 登录

- 无请求体。
- 仅订单所有者可操作；订单不存在或属于他人统一返回 `4040`（不暴露订单是否存在）。
- 同一订单的支付与关单通过数据库行锁串行化；支付成功在同一个事务中把订单从 `PENDING(0)` 改为 `PAID(1)` 并插入一张 `t_user_coupon`（`order_no` 唯一约束）。
- 已支付订单再次调用返回 `code=0`、`message="订单已支付，无需重复支付"`，不会重复发券。
- 已关闭/已过期订单、或并发状态变化导致支付落空时返回 `6004`。
- 成功 `message="支付成功，优惠券已发放"`，`data` 为订单详情（`OrderVO`，`status=PAID`、`statusText=已支付`、带 `paidAt`）。

响应示例（省略部分订单字段，完整字段见 5.2 节）：

```json
{
  "code": 0,
  "message": "支付成功，优惠券已发放",
  "data": {
    "orderNo": "S2026122414552000000001",
    "status": "PAID",
    "statusText": "已支付",
    "paidAt": "2026-12-24 14:55:20"
  },
  "timestamp": 1798000000000
}
```

### 5.7 查询我的优惠券

`GET /api/v1/users/me/coupons?page=1&size=10` · 登录

- `page` 从 1 开始，`size` 取 1–50，非法返回 `4001`。
- 按领取时间、用户券 ID 倒序；返回 `PageResult<UserCouponVO>`。

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `orderNo` | string | 发券来源订单号 |
| `couponId` | long | 优惠券模板 ID |
| `faceValue` | number | 面值快照（元） |
| `status` | int | 0 未使用、1 已使用、2 已过期 |
| `statusText` | string | 未使用 / 已使用 / 已过期 / 未知 |
| `receivedAt` | datetime | 领取时间 |

当前只实现“支付成功发券 + 查询”，优惠券核销、过期流转与退款在后续迭代。

### 5.8 超时关单与失败处理（Day 3）

- **主路径**：订单创建事务提交后由 `OrderCloseAfterCommitListener` 发送 `OrderCloseMessage`（`orderNo`、`expireAt`）到延迟队列；队列级 TTL 到期后经 DLX 进入关单队列，由 `OrderCloseMessageConsumer` 调用 `OrderCloseService`。
- **兜底路径**：`OrderTimeoutFallbackTask` 默认每 15 秒扫描 `status=0` 且 `expire_at` 已超过“当前时间 - 5 秒宽限”的订单，单批默认 100 条。两条路径共用同一 CAS SQL，重复关单消息或并发扫描不会重复关单、也不会重复回补库存。
- **关单语义**：仅 `status=0` 且 `expire_at <= now` 可关闭；关闭后订单查询返回 `CLOSED`、支付返回 `6004`，数据库与 Redis 库存各回补一次。按照产品约定，关单**不恢复** `users` 集合与 `userId → orderNo` 映射，即不恢复购买资格；重复抢购仍返回原订单号（`code=0`）。
- **失败处理**：数据库关单与库存回补在同一事务，失败回滚；消费端本地重试耗尽或消息非法进入统一 DLQ；Redis 库存回补在数据库提交后执行，失败会重试并记录 ERROR，不回滚已提交的数据库关单。
- 修改 `pay-timeout` 后需删除旧延迟队列并重启（避免队列参数不一致）；详见 README 已知限制与 [architecture.md](architecture.md)。

### 5.9 滑动窗口限流与边界行为（Day 4）

- **滑动窗口**：每个用户一个 ZSET `seckill:limit:user:{userId}`，成员为唯一请求 ID，score 为 Redis `TIME` 的毫秒时间戳。Lua 在服务端清理 1 秒窗口之前的成员，`ZCARD` 未达到 5 时写入当前请求并延长 TTL；达到 5 时返回拒绝（`4290`），不会写入成员。默认参数来自 `seckill.limiter.user-per-second: 5` 与 `window: 1s`。
- **原子性与失败策略**：清理、计数、写入在同一个 Lua 脚本内执行；Redis 限流调用异常或返回非预期值时 fail-closed 返回 `5000`，不降级放行。限流只针对单用户，不做活动级、全局或 IP 级限制。
- **库存 Key 缺失**：活动已发布但 `seckill:stock:{id}` 丢失或格式非法时，预扣 Lua 返回未预热状态，接口返回 `5000`“活动库存未预热，请稍后重试”，不会降级到数据库抢购，避免绕过 Redis 原子预扣导致超卖。
- **活动结束竞态**：时间校验在 Lua 之前，Lua 成功后还会再次检查活动结束时间；若在两步之间活动刚好结束，则回滚本次 Redis 预扣并返回 `6002`。
- **统计一致性**：见 5.4 节；DB 恒等式可用 `scripts/consistency-check.sql` 离线复核，Redis 侧需通过 stats 或验收脚本在稳定时刻比较。
- **日志与指标**：traceId 规则见 1.2 节；健康检查、应用信息与指标见第 8 节。

## 6. 调用示例

以下以 Linux/macOS/Git Bash 的 `curl` 为例（需要 `jq` 提取 Token；没有 `jq` 时可手工复制响应中的 Token）：

```bash
BASE=http://localhost:8080

# 1) 注册
curl -s -X POST "$BASE/api/v1/auth/register" \
  -H "Content-Type: application/json" \
  -d '{"username":"alice_01","password":"Passw0rd!","phone":"13800000001"}'

# 2) 登录并提取 Token
TOKEN=$(curl -s -X POST "$BASE/api/v1/auth/login" \
  -H "Content-Type: application/json" \
  -d '{"username":"alice_01","password":"Passw0rd!"}' | jq -r '.data.token')

# 3) 查询当前用户
curl -s "$BASE/api/v1/auth/me" -H "Authorization: Bearer $TOKEN"

# 4) 管理员登录
ADMIN_TOKEN=$(curl -s -X POST "$BASE/api/v1/auth/login" \
  -H "Content-Type: application/json" \
  -d '{"username":"admin","password":"Admin@123456"}' | jq -r '.data.token')

# 5) 创建活动（时间需晚于当前时间）
curl -s -X POST "$BASE/api/v1/admin/activities" \
  -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"title":"双十二秒杀专场","description":"每日 10:00 限量开抢","startTime":"2026-12-25 10:00:00","endTime":"2026-12-25 12:00:00","couponName":"满 100 减 20 优惠券","faceValue":20.00,"price":0.00,"totalStock":100}'

# 6) 发布（将 1 替换为创建接口返回的 data.id）
curl -s -X POST "$BASE/api/v1/admin/activities/1/publish" \
  -H "Authorization: Bearer $ADMIN_TOKEN"

# 7) 公开查询列表与详情
curl -s "$BASE/api/v1/activities?page=1&size=10"
curl -s "$BASE/api/v1/activities/1"

# 8) 抢购（活动需已发布、已到开始时间、未结束且有库存；把 1 替换为实际活动 ID）
curl -s -X POST "$BASE/api/v1/seckill/1/orders" \
  -H "Authorization: Bearer $TOKEN"

# 9) 查询订单（把 <orderNo> 替换为上一步返回的 data.orderNo）
# 刚提交时可能返回 QUEUED；短暂轮询后通常返回 PENDING
curl -s "$BASE/api/v1/orders/<orderNo>" \
  -H "Authorization: Bearer $TOKEN"

# 10) 我的订单（只包含已落库订单）
curl -s "$BASE/api/v1/users/me/orders?page=1&size=10" \
  -H "Authorization: Bearer $TOKEN"

# 11) 管理端库存与订单对账（把 1 替换为实际活动 ID）
curl -s "$BASE/api/v1/admin/activities/1/stats" \
  -H "Authorization: Bearer $ADMIN_TOKEN"

# 12) 模拟支付（Day 3；把 <orderNo> 替换为待支付订单号，默认需在 30 秒内调用）
curl -s -X POST "$BASE/api/v1/orders/<orderNo>/pay" \
  -H "Authorization: Bearer $TOKEN"

# 13) 查询我的优惠券（支付成功后应看到一张未使用券）
curl -s "$BASE/api/v1/users/me/coupons?page=1&size=10" \
  -H "Authorization: Bearer $TOKEN"

# 14) 管理员编辑活动（Day 4；不修改库存，成功后活动缓存失效）
curl -s -X PUT "$BASE/api/v1/admin/activities/1" \
  -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"title":"双十二秒杀专场（更新）","description":"每日 10:00 限量开抢","startTime":"2026-12-25 10:00:00","endTime":"2026-12-25 12:00:00","couponName":"满 100 减 20 优惠券","faceValue":20.00,"price":0.00}'

# 15) 指定 traceId 发起请求（响应头和响应体应返回同一个值）
curl -s -H "X-Trace-Id: demo-trace-0001" "$BASE/api/v1/activities/1"
```

> 要让上面的抢购示例成功，活动必须处于可抢购窗口内。第 5 步示例中的日期是固定示例值；实际演示时请把 `startTime` 设为当前时间之前、`endTime` 设为当前时间之后，或使用已经存在的进行中活动。重复执行第 8 步会返回 `code=0` 和同一 `orderNo`，可用于验证幂等；同一用户 1 秒滑动窗口内超过 5 次请求会返回 `4290`。
>
> Day 3 演示默认 `pay-timeout=30s`：订单在 30 秒内未支付会经延迟队列（兜底扫描约 15 秒周期）自动关闭，库存回补但购买资格保留。想留足支付时间，可设置 `ORDER_PAY_TIMEOUT=30m` 后删除旧延迟队列并重启应用。
>
> Day 4 的更新/统计示例假定活动仍为草稿或已发布；已发布活动不能通过编辑接口修改开始/结束时间。活动编辑重试前可先刷新缓存或等待 TTL。

PowerShell 建议直接使用 Knife4j 调试，或使用 `Invoke-RestMethod` 并显式设置 `-ContentType 'application/json; charset=utf-8'`，避免 PowerShell 对引号与 JSON 的转义差异。

## 7. 错误码

| code | 名称 | 含义 | 典型触发场景 |
| --- | --- | --- | --- |
| 0 | SUCCESS | 成功 | 正常响应；重复抢购也返回 0 与同一订单号 |
| 4001 | PARAM_ERROR | 参数校验失败 / 登录用户名或密码错误 | 注册登录校验、活动入参、抢购活动 ID 不合法、订单分页参数越界、Controller 参数校验失败、不支持的 Content-Type |
| 4010 | UNAUTHORIZED | 未登录、Token 过期或无效 | 所有需要登录的接口 |
| 4030 | FORBIDDEN | 无权限 / 账号禁用 | 普通用户访问管理端接口 |
| 4040 | NOT_FOUND | 资源不存在 | 活动不存在/未发布、订单不存在或不属于当前用户、统计活动/优惠券不存在 |
| 4090 | CONFLICT | 请求冲突、重复提交 | 重复用户名、重复发布活动、已发布活动修改开始/结束时间、并发编辑更新落空；重复抢购走幂等成功，不返回冲突 |
| 4290 | TOO_MANY_REQUESTS | 请求过于频繁 | 单用户 1 秒滑动窗口内抢购请求超过 5 次 |
| 5000 | SYSTEM_ERROR | 系统异常 | 发布预热失败、Redis 限流/回滚异常、库存未预热、消息发送失败、订单查询 Redis 异常、活动更新后缓存清理失败等 |
| 6001 | ACTIVITY_NOT_STARTED | 活动未开始 | 抢购接口：当前时间早于活动开始时间 |
| 6002 | ACTIVITY_ENDED | 活动已结束 | 抢购接口：活动已结束、达到结束时间或在预扣与发送之间的边界检查中发现结束；发布与编辑校验 |
| 6003 | STOCK_EMPTY | 优惠券已抢光 | 抢购接口：Redis 库存不足；消费端数据库 CAS 不足会走补偿路径，不直接返回给抢购响应 |
| 6004 | ORDER_STATUS_INVALID | 订单状态不允许当前操作 | 模拟支付：订单已关闭/已过期，或并发状态变化导致支付落空 |

错误响应示例：

```json
{
  "code": 4001,
  "message": "库存必须大于 0",
  "data": null,
  "timestamp": 1798000000000
}
```

## 8. 其他端点

| 路径 | 说明 |
| --- | --- |
| `GET /actuator/health` | 健康检查，包含 `db`、`redis`、`rabbit`、`diskSpace`、`ping` 等组件；`redis` 由自定义 `RedisPingHealthIndicator` 只发送 PING，避免旧版 Redis 的 INFO 输出导致误报；`rabbit` 由 Spring Boot AMQP 健康检查提供 |
| `GET /actuator/info` | 应用版本与阶段信息，当前为 `version=0.5.0`、`stage=day5` |
| `GET /actuator/metrics` | Actuator 指标列表，暴露 `http.server.requests` 等指标；可通过 `/actuator/metrics/http.server.requests` 查看调用次数与耗时 |
| `GET /v3/api-docs` | OpenAPI 3 JSON |
| `GET /doc.html` | Knife4j 页面 |
| `http://localhost:15672` | RabbitMQ 管理台（本地默认 `seckill` / `seckill123`），非 Spring Boot 端点 |

健康检查的 `redis` 详情形如：

```json
{
  "status": "UP",
  "details": {
    "ping": "PONG"
  }
}
```

## 9. 变更记录

- **2026-12-23 · Day 1**：首次发布。认证、活动查询、管理端创建/发布、缓存与实时库存接口；统一错误码与文档。
- **2026-12-24 · Day 2**：新增抢购下单、单条订单查询、我的订单分页、管理端活动统计接口；补充 `QUEUED` 异步语义、订单状态、幂等与限流错误码说明、RabbitMQ 消息与拓扑、调用示例；健康检查加入 RabbitMQ。
- **2026-12-24 · Day 3**：新增模拟支付 `POST /api/v1/orders/{orderNo}/pay` 与我的优惠券 `GET /api/v1/users/me/coupons`；启用 `6004`；添加 TTL + DLX 延迟关单、兜底扫描、afterCommit 发送、支付/关单并发与失败处理说明；补充延迟/关单/死信队列拓扑和 Day 3 调用示例。
- **2026-12-25 · Day 4**：新增管理端活动编辑 `PUT /api/v1/admin/activities/{id}` 与缓存失效；所有响应增加 `traceId`，支持 `X-Trace-Id`；限流升级为 1 秒滑动窗口；统计接口增加 `dbStockConsistent` / `redisStockConsistent`；补充参数校验、Actuator metrics、活动结束边界、库存 Key 缺失等行为与错误码说明；接口文档标题更新为 Day 1–Day 4。
- **2026-12-26 · Day 5**：API 契约无新增或变更；`GET /api/v1/admin/activities/{id}/stats` 的数据库侧计数改为同一只读 `REPEATABLE_READ` 事务快照，明确 DB 与 Redis 一致性字段的读取边界；`/actuator/info` 更新为 `version=0.5.0`、`stage=day5`；补充 Day 5 压测与性能报告说明。
