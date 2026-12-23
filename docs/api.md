# 接口文档（Day 1）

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
  "timestamp": 1798000000000
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `code` | int | `0` 成功；非 `0` 为业务错误码，见第 6 节 |
| `message` | string | 成功时为 `success`；失败时为具体提示或错误码默认文案 |
| `data` | any | 业务数据；失败时为 `null` |
| `timestamp` | long | 服务端毫秒时间戳 |

> **HTTP 状态码约定**：可预期的业务失败（参数错误、未登录、无权限、资源不存在、冲突等）由全局异常处理器或拦截器写出 JSON，**HTTP 状态码统一为 200**，客户端必须读取 `code` 判断结果。框架级故障（如连接被拒绝、进程未启动）不在该约定内。

### 1.2 认证

- 请求头：`Authorization: Bearer <token>`（`Bearer` 大小写不敏感）
- Token 由登录接口返回，JWT 使用 HS256，默认有效期 24 小时。
- Token 载荷：`sub` = 用户 ID，`username`、`role`、`iss`、`iat`、`exp`。

| 访问级别 | 路径 | 说明 |
| --- | --- | --- |
| 公开 | `POST /api/v1/auth/register`、`POST /api/v1/auth/login` | 注册、登录 |
| 公开 | `GET /api/v1/activities`、`GET /api/v1/activities/{id}` | 活动列表、详情 |
| 需要登录 | 其他 `/api/v1/**` | 当前包括 `GET /api/v1/auth/me` |
| 需要 ADMIN | `/api/v1/admin/**` | 当前包括活动创建、发布 |

无 Token / Token 无效返回 `4010`；普通用户访问管理端返回 `4030`。公开接口即使携带无效的 `Authorization` 头也不会被拦截器拒绝。

### 1.3 时间格式

- 日期时间：`yyyy-MM-dd HH:mm:ss`，按 `Asia/Shanghai` 解释，例如 `2026-12-25 10:00:00`。
- 请求中的时间格式错误返回 `4001`。

### 1.4 请求约定

- 请求体和响应体均为 `application/json`，UTF-8。
- 所有金额字段单位为“元”，最多两位小数。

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

## 5. 调用示例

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
```

PowerShell 建议直接使用 Knife4j 调试，或使用 `Invoke-RestMethod` 并显式设置 `-ContentType 'application/json; charset=utf-8'`，避免 PowerShell 对引号与 JSON 的转义差异。

## 6. 错误码

| code | 名称 | 含义 | Day 1 是否触发 |
| --- | --- | --- | --- |
| 0 | SUCCESS | 成功 | 是 |
| 4001 | PARAM_ERROR | 参数校验失败 / 登录用户名或密码错误 | 是 |
| 4010 | UNAUTHORIZED | 未登录、Token 过期或无效 | 是 |
| 4030 | FORBIDDEN | 无权限 / 账号禁用 | 是 |
| 4040 | NOT_FOUND | 资源不存在 | 是 |
| 4090 | CONFLICT | 请求冲突、重复提交 | 是（重复用户名、重复发布） |
| 4290 | TOO_MANY_REQUESTS | 请求过于频繁 | 预留，Day 1 无限流 |
| 5000 | SYSTEM_ERROR | 系统异常 / 发布预热失败 | 是 |
| 6001 | ACTIVITY_NOT_STARTED | 活动未开始 | 预留，Day 2 |
| 6002 | ACTIVITY_ENDED | 活动已结束 | 是（发布校验） |
| 6003 | STOCK_EMPTY | 优惠券已抢光 | 预留，Day 2 |
| 6004 | ORDER_STATUS_INVALID | 订单状态不允许当前操作 | 预留，Day 4 |

错误响应示例：

```json
{
  "code": 4001,
  "message": "库存必须大于 0",
  "data": null,
  "timestamp": 1798000000000
}
```

## 7. 其他端点

| 路径 | 说明 |
| --- | --- |
| `GET /actuator/health` | 健康检查，包含 `db`、`redis`、`diskSpace`、`ping` 等组件；`redis` 由自定义 `RedisPingHealthIndicator` 只发送 PING，避免旧版 Redis 的 INFO 输出导致误报 |
| `GET /actuator/info` | 应用版本与阶段信息 |
| `GET /v3/api-docs` | OpenAPI 3 JSON |
| `GET /doc.html` | Knife4j 页面 |

健康检查的 `redis` 详情形如：

```json
{
  "status": "UP",
  "details": {
    "ping": "PONG"
  }
}
```

## 8. 变更记录

- **2026-12-23 · Day 1**：首次发布。认证、活动查询、管理端创建/发布、缓存与实时库存接口；统一错误码与文档。
