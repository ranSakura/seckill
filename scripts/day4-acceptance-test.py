#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Day 4 验收脚本（只依赖 Python 3 标准库）。

覆盖：
  1. Actuator health / info / metrics。
  2. 统一异常响应、参数校验、TraceId 响应头与响应体回显、非法 TraceId 替换。
  3. 活动详情 Cache Aside：空值缓存、随机 TTL、缓存命中不刷新 TTL、更新删缓存。
  4. Redis + Lua 滑动窗口限流：同用户并发只放行 5 个请求，ZSET 键具备 TTL。
  5. 管理端并发更新与下单并发执行时，数据库库存/Redis 库存/订单数保持一致。
  6. 活动结束后的下单拒绝。
  7. Redis 库存 key 丢失时安全失败，不产生订单。

默认假设应用以 ORDER_PAY_TIMEOUT=30s 运行。脚本会创建测试用户、活动与订单，
请勿指向生产环境。需要本地 Redis 可直接访问（默认 127.0.0.1:6379，无密码）。

用法：
  python scripts/day4-acceptance-test.py
  python scripts/day4-acceptance-test.py --base-url http://127.0.0.1:8080
"""

import argparse
import json
import re
import secrets
import socket
import sys
import threading
import time
import traceback
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta
from urllib import error, request

PASSWORD = "Passw0rd!"


class AcceptanceFailure(AssertionError):
    """验收断言失败。"""


class Resp:
    def __init__(self, status, payload, headers, text):
        self.status = status
        self.payload = payload
        self.headers = headers
        self.text = text


def _dump(payload):
    if isinstance(payload, (dict, list)):
        return json.dumps(payload, ensure_ascii=False)[:1200]
    return str(payload)[:1200]


def _fmt(dt):
    return dt.strftime("%Y-%m-%d %H:%M:%S")


def _at(seconds):
    return (datetime.now() + timedelta(seconds=seconds)).replace(microsecond=0)


def _valid_trace_id(value):
    return isinstance(value, str) and re.fullmatch(r"[0-9a-f]{32}", value) is not None


class ApiClient:
    def __init__(self, base_url, timeout=30):
        self.base_url = base_url.rstrip("/")
        self.timeout = timeout

    def request(self, method, path, body=None, token=None, headers=None,
                raw_body=None, content_type=None):
        url = self.base_url + path
        request_headers = {"Accept": "application/json"}
        if headers:
            request_headers.update(headers)
        if token:
            request_headers["Authorization"] = "Bearer " + token

        data = None
        if raw_body is not None:
            data = raw_body.encode("utf-8") if isinstance(raw_body, str) else raw_body
            if content_type:
                request_headers["Content-Type"] = content_type
            elif "Content-Type" not in request_headers:
                request_headers["Content-Type"] = "application/json; charset=utf-8"
        elif body is not None:
            request_headers["Content-Type"] = "application/json; charset=utf-8"
            data = json.dumps(body, ensure_ascii=False).encode("utf-8")

        req = request.Request(url, data=data, headers=request_headers, method=method)
        try:
            with request.urlopen(req, timeout=self.timeout) as resp:
                status = resp.status
                raw = resp.read()
                response_headers = {key.lower(): value for key, value in resp.headers.items()}
        except error.HTTPError as exc:
            status = exc.code
            raw = exc.read()
            response_headers = {key.lower(): value for key, value in exc.headers.items()}
        except error.URLError as exc:
            raise AcceptanceFailure("无法访问 {}: {}".format(url, exc.reason))

        text = raw.decode("utf-8", errors="replace") if raw else ""
        try:
            payload = json.loads(text) if text else None
        except json.JSONDecodeError:
            payload = None
        return Resp(status, payload, response_headers, text)


class Runner:
    def __init__(self):
        self.passed = 0

    def check(self, label, condition, detail=""):
        if not condition:
            raise AcceptanceFailure("{} 失败{}".format(
                label, "：" + str(detail) if detail else ""))
        self.passed += 1
        print("[PASS] {}".format(label))


def _require_ok(resp, label):
    if resp.status != 200 or not isinstance(resp.payload, dict) or resp.payload.get("code") != 0:
        raise AcceptanceFailure("{}失败：HTTP {}，响应={}".format(
            label, resp.status, _dump(resp.payload if resp.payload is not None else resp.text)))
    return resp.payload


def api_expect(api, runner, method, path, expected_code, label, **kwargs):
    resp = api.request(method, path, **kwargs)
    if resp.status != 200 or not isinstance(resp.payload, dict) or resp.payload.get("code") != expected_code:
        raise AcceptanceFailure("{}失败：HTTP {}，期望 code={}，响应={}".format(
            label, resp.status, expected_code,
            _dump(resp.payload if resp.payload is not None else resp.text)))
    runner.check(label, True)
    return resp.payload


def section(title):
    print("\n== {} ==".format(title))


class RedisClient:
    def __init__(self, host, port, timeout=3):
        self.host = host
        self.port = port
        self.timeout = timeout

    def command(self, *args):
        parts = [b"*%d\r\n" % len(args)]
        for arg in args:
            data = arg if isinstance(arg, bytes) else str(arg).encode("utf-8")
            parts.append(b"$%d\r\n" % len(data))
            parts.append(data + b"\r\n")
        try:
            with socket.create_connection((self.host, self.port), timeout=self.timeout) as sock:
                sock.sendall(b"".join(parts))
                stream = sock.makefile("rb")
                return self._read(stream)
        except OSError as exc:
            raise AcceptanceFailure("无法访问 Redis {}:{}: {}".format(self.host, self.port, exc))

    def _read(self, stream):
        line = stream.readline()
        if not line:
            raise AcceptanceFailure("Redis 连接提前关闭")
        prefix = line[:1]
        body = line[1:].rstrip(b"\r\n")
        if prefix == b"+":
            return body.decode("utf-8", errors="replace")
        if prefix == b"-":
            raise AcceptanceFailure("Redis 命令失败: {}".format(body.decode("utf-8", errors="replace")))
        if prefix == b":":
            return int(body)
        if prefix == b"$":
            length = int(body)
            if length == -1:
                return None
            data = stream.read(length + 2)
            return data[:-2].decode("utf-8", errors="replace")
        if prefix == b"*":
            count = int(body)
            if count == -1:
                return None
            return [self._read(stream) for _ in range(count)]
        raise AcceptanceFailure("Redis 返回了无法识别的响应: {}".format(line[:80]))

    def get(self, key):
        return self.command("GET", key)

    def ttl(self, key):
        return self.command("TTL", key)

    def pttl(self, key):
        return self.command("PTTL", key)

    def exists(self, key):
        return self.command("EXISTS", key)

    def del_key(self, key):
        return self.command("DEL", key)

    def key_type(self, key):
        return self.command("TYPE", key)

    def zcard(self, key):
        return self.command("ZCARD", key)


def _activity_body(title, start, end, stock, description="Day 4 验收脚本创建"):
    return {
        "title": title,
        "description": description,
        "startTime": start,
        "endTime": end,
        "couponName": "Day4 验收优惠券",
        "faceValue": 10.00,
        "price": 0.01,
        "totalStock": stock,
    }


def _update_body(detail, title):
    return {
        "title": title,
        "description": detail.get("description") or "Day 4 验收脚本更新",
        "startTime": detail.get("startTime"),
        "endTime": detail.get("endTime"),
        "couponName": detail.get("couponName"),
        "faceValue": detail.get("faceValue"),
        "price": detail.get("price"),
    }


def _register_and_login(api, username):
    _require_ok(api.request("POST", "/api/v1/auth/register",
                            body={"username": username, "password": PASSWORD}),
                "注册测试用户 {}".format(username))
    payload = _require_ok(api.request("POST", "/api/v1/auth/login",
                                      body={"username": username, "password": PASSWORD}),
                          "登录测试用户 {}".format(username))
    return payload["data"]["token"]


def _user_id(api, token):
    payload = _require_ok(api.request("GET", "/api/v1/auth/me", token=token), "读取当前用户")
    return payload["data"]["id"]


def _public_detail(api, activity_id):
    payload = _require_ok(
        api.request("GET", "/api/v1/activities/{}".format(activity_id)),
        "读取活动详情 {}".format(activity_id))
    return payload.get("data") or {}


def _stats(api, admin_token, activity_id):
    payload = _require_ok(
        api.request("GET", "/api/v1/admin/activities/{}/stats".format(activity_id),
                    token=admin_token),
        "读取活动统计 {}".format(activity_id))
    return payload.get("data") or {}


def _wait_until(description, predicate, timeout=25, interval=0.25, on_timeout=None):
    deadline = time.time() + timeout
    while time.time() < deadline:
        value = predicate()
        if value:
            return value
        time.sleep(interval)
    if on_timeout:
        raise AcceptanceFailure("{} 超时（{}s）：{}".format(description, timeout, on_timeout()))
    raise AcceptanceFailure("{} 超时（{}s）".format(description, timeout))


def _wait_stats(api, admin_token, activity_id, expected, timeout=25):
    last = {}

    def predicate():
        nonlocal last
        try:
            last = _stats(api, admin_token, activity_id)
        except AcceptanceFailure:
            return None
        return last if all(last.get(key) == value for key, value in expected.items()) else None

    return _wait_until("等待统计满足 {}".format(expected), predicate, timeout=timeout,
                       on_timeout=lambda: "最后统计={}".format(_dump(last)))


def _create_published_activity(api, admin_token, title, start, end, stock):
    payload = _require_ok(
        api.request("POST", "/api/v1/admin/activities", token=admin_token,
                    body=_activity_body(title, start, end, stock)),
        "创建活动 {}".format(title))
    activity_id = payload["data"]["id"]
    _require_ok(
        api.request("POST", "/api/v1/admin/activities/{}/publish".format(activity_id),
                    token=admin_token),
        "发布活动 {}".format(title))
    return activity_id


def _simultaneous(tasks):
    barrier = threading.Barrier(len(tasks))

    def run(task):
        barrier.wait(timeout=15)
        return task()

    with ThreadPoolExecutor(max_workers=len(tasks)) as pool:
        return list(pool.map(run, tasks))


def test_actuator(api, runner):
    section("Actuator")
    health = api.request("GET", "/actuator/health")
    body = health.payload if isinstance(health.payload, dict) else {}
    runner.check("Actuator health 可访问", health.status == 200, "HTTP {}".format(health.status))
    runner.check("健康检查整体为 UP", body.get("status") == "UP", _dump(body))
    components = body.get("components") or {}
    runner.check("db/redis/rabbit 健康检查均为 UP",
                 all((components.get(name) or {}).get("status") == "UP"
                     for name in ("db", "redis", "rabbit")),
                 _dump(components))

    info = api.request("GET", "/actuator/info")
    app = (info.payload or {}).get("app") or {}
    runner.check("Actuator info 暴露版本 0.5.0 与阶段 day5",
                 info.status == 200 and app.get("version") == "0.5.0"
                 and app.get("stage") == "day5", _dump(info.payload))

    metrics = api.request("GET", "/actuator/metrics")
    names = (metrics.payload or {}).get("names") or []
    runner.check("Actuator metrics 可访问并包含 JVM 指标",
                 metrics.status == 200 and "jvm.memory.used" in names,
                 "HTTP {}，names={}".format(metrics.status, names[:5]))


def test_trace_and_errors(api, runner, admin_token):
    section("统一异常、参数校验与 TraceId")
    trace = "day4-trace-" + secrets.token_hex(4)
    resp = api.request("GET", "/api/v1/activities?page=0&size=10",
                       headers={"X-Trace-Id": trace})
    payload = resp.payload if isinstance(resp.payload, dict) else {}
    runner.check("参数校验失败统一返回 code 4001",
                 resp.status == 200 and payload.get("code") == 4001, _dump(payload))
    runner.check("业务错误响应体回显 traceId",
                 payload.get("traceId") == trace, _dump(payload))
    runner.check("响应头 X-Trace-Id 回显调用方值",
                 resp.headers.get("x-trace-id") == trace, str(resp.headers))

    resp = api.request("GET", "/api/v1/day4-no-such-endpoint", token=admin_token,
                       headers={"X-Trace-Id": "bad"})
    payload = resp.payload if isinstance(resp.payload, dict) else {}
    generated = payload.get("traceId")
    runner.check("未知接口统一返回 4040",
                 resp.status == 200 and payload.get("code") == 4040, _dump(payload))
    runner.check("非法 X-Trace-Id 被替换为 32 位十六进制",
                 _valid_trace_id(generated) and generated == resp.headers.get("x-trace-id"),
                 "traceId={} headers={}".format(generated, resp.headers))

    resp = api.request("POST", "/api/v1/admin/activities", token=admin_token,
                       raw_body='{"title":', content_type="application/json")
    payload = resp.payload if isinstance(resp.payload, dict) else {}
    runner.check("畸形 JSON 返回 4001",
                 resp.status == 200 and payload.get("code") == 4001, _dump(payload))
    runner.check("畸形 JSON 的 traceId 与响应头一致",
                 bool(payload.get("traceId")) and payload.get("traceId") == resp.headers.get("x-trace-id"),
                 _dump(payload))

    resp = api.request("POST", "/api/v1/admin/activities", token=admin_token,
                       raw_body="plain text", content_type="text/plain")
    payload = resp.payload if isinstance(resp.payload, dict) else {}
    runner.check("不支持的 Content-Type 返回 4001",
                 resp.status == 200 and payload.get("code") == 4001
                 and "不支持的请求内容类型" in (payload.get("message") or ""),
                 _dump(payload))

    resp = api.request("GET", "/api/v1/users/me/orders?page=0&size=10", token=admin_token)
    payload = resp.payload if isinstance(resp.payload, dict) else {}
    runner.check("受保护接口的分页参数校验返回 4001",
                 resp.status == 200 and payload.get("code") == 4001
                 and "页码" in (payload.get("message") or ""), _dump(payload))


def test_cache(api, redis, runner, admin_token, stamp):
    section("活动详情缓存（Cache Aside / 空值缓存 / 随机 TTL / 更新删缓存）")
    title = "Day4缓存-{}".format(stamp)
    created = api_expect(
        api, runner, "POST", "/api/v1/admin/activities", 0, "创建草稿活动",
        token=admin_token, body=_activity_body(title, _fmt(_at(-60)), _fmt(_at(3600)), 5))
    activity_id = created["data"]["id"]
    activity_key = "seckill:activity:{}".format(activity_id)
    null_key = "seckill:null:activity:{}".format(activity_id)
    stock_key = "seckill:stock:{}".format(activity_id)

    resp = api.request("GET", "/api/v1/activities/{}".format(activity_id))
    payload = resp.payload if isinstance(resp.payload, dict) else {}
    runner.check("草稿活动详情返回 4040",
                 resp.status == 200 and payload.get("code") == 4040, _dump(payload))
    runner.check("草稿查询写入 60 秒空值缓存",
                 redis.exists(null_key) == 1 and 0 < redis.ttl(null_key) <= 60,
                 "exists={} ttl={}".format(redis.exists(null_key), redis.ttl(null_key)))

    api_expect(api, runner, "POST", "/api/v1/admin/activities/{}/publish".format(activity_id),
               0, "发布活动并预热库存", token=admin_token)
    runner.check("发布后空值缓存被清理", redis.exists(null_key) == 0,
                 "ttl={}".format(redis.ttl(null_key)))
    runner.check("发布后 Redis 库存为 5", redis.get(stock_key) == "5",
                 "stock={}".format(redis.get(stock_key)))
    runner.check("发布后尚未写入详情缓存，首次读应回源", redis.exists(activity_key) == 0)

    payload = api_expect(api, runner, "GET", "/api/v1/activities/{}".format(activity_id),
                         0, "首次读取详情触发缓存回源")
    detail = payload.get("data") or {}
    runner.check("详情返回正确的活动标题", detail.get("title") == title, _dump(detail))
    ttl0 = redis.ttl(activity_key)
    runner.check("详情缓存 TTL 落在 10 分钟基础值加随机抖动区间",
                 590 <= ttl0 <= 725, "ttl={}".format(ttl0))
    cached_raw = redis.get(activity_key) or ""
    try:
        cached = json.loads(cached_raw)
    except (TypeError, ValueError):
        cached = {}
    runner.check("详情缓存内容包含活动标题与库存快照",
                 cached.get("title") == title and cached.get("availableStock") == 5,
                 "cached={}".format(cached_raw[:300]))

    time.sleep(1.2)
    api_expect(api, runner, "GET", "/api/v1/activities/{}".format(activity_id),
               0, "缓存命中时读取详情成功")
    ttl1 = redis.ttl(activity_key)
    runner.check("缓存命中不重写缓存（TTL 递减）", 0 < ttl1 < ttl0,
                 "ttl_before={} ttl_after={}".format(ttl0, ttl1))

    new_title = title + "-new"
    updated = api_expect(
        api, runner, "PUT", "/api/v1/admin/activities/{}".format(activity_id),
        0, "管理端更新活动基础信息", token=admin_token, body=_update_body(detail, new_title))
    runner.check("更新接口返回新标题",
                 (updated.get("data") or {}).get("title") == new_title, _dump(updated))
    runner.check("数据库更新后立即删除详情缓存", redis.exists(activity_key) == 0,
                 "ttl={}".format(redis.ttl(activity_key)))
    runner.check("数据库更新后空值缓存仍不存在", redis.exists(null_key) == 0)

    payload = api_expect(api, runner, "GET", "/api/v1/activities/{}".format(activity_id),
                         0, "更新后下一次详情查询成功")
    new_detail = payload.get("data") or {}
    runner.check("更新后查询回源并得到新标题", new_detail.get("title") == new_title, _dump(new_detail))
    runner.check("更新后查询重新建立详情缓存", redis.exists(activity_key) == 1,
                 "ttl={}".format(redis.ttl(activity_key)))

    bad_time_body = _update_body(new_detail, new_title + "-bad")
    bad_time_body["endTime"] = _fmt(_at(7200))
    api_expect(api, runner, "PUT", "/api/v1/admin/activities/{}".format(activity_id),
               4090, "已发布活动修改结束时间返回 4090",
               token=admin_token, body=bad_time_body)
    runner.check("时间修改被拒绝后原详情缓存保留", redis.exists(activity_key) == 1)

    missing_id = 2_000_000_000 + (int(time.time()) % 100000)
    missing_null = "seckill:null:activity:{}".format(missing_id)
    resp = api.request("GET", "/api/v1/activities/{}".format(missing_id))
    payload = resp.payload if isinstance(resp.payload, dict) else {}
    runner.check("不存在的活动详情返回 4040",
                 resp.status == 200 and payload.get("code") == 4040, _dump(payload))
    runner.check("不存在的活动写入空值缓存",
                 redis.exists(missing_null) == 1 and 0 < redis.ttl(missing_null) <= 60,
                 "exists={} ttl={}".format(redis.exists(missing_null), redis.ttl(missing_null)))
    redis.del_key(missing_null)
    resp = api.request("GET", "/api/v1/activities/{}".format(missing_id))
    payload = resp.payload if isinstance(resp.payload, dict) else {}
    runner.check("空值缓存过期删除后再次查询仍为 4040 且重新写入",
                 resp.status == 200 and payload.get("code") == 4040
                 and redis.exists(missing_null) == 1 and redis.ttl(missing_null) > 0,
                 _dump(payload))


def test_rate_limit(api, redis, runner, admin_token, stamp):
    section("Redis + Lua 滑动窗口限流")
    activity_id = _create_published_activity(
        api, admin_token, "Day4限流-{}".format(stamp),
        _fmt(_at(-60)), _fmt(_at(3600)), 10)
    token = _register_and_login(api, "d4rate_{}".format(stamp))
    user_id = _user_id(api, token)

    path = "/api/v1/seckill/{}/orders".format(activity_id)
    results = _simultaneous([
        (lambda: api.request("POST", path, token=token)) for _ in range(10)
    ])
    codes = []
    for result in results:
        code = result.payload.get("code") if isinstance(result.payload, dict) else None
        codes.append(code)
    allowed = sum(1 for code in codes if code == 0)
    limited = sum(1 for code in codes if code == 4290)
    other = [code for code in codes if code not in (0, 4290)]
    runner.check("10 个并发秒杀请求全部返回统一 JSON",
                 all(r.status == 200 and isinstance(r.payload, dict) for r in results),
                 "statuses={} codes={}".format([r.status for r in results], codes))
    runner.check("同一用户同一窗口只放行 5 个请求（code=0）",
                 allowed == 5, "codes={}".format(codes))
    runner.check("超过阈值的 5 个请求返回 4290",
                 limited == 5 and not other, "codes={}".format(codes))

    limit_key = "seckill:limit:user:{}".format(user_id)
    runner.check("限流键是 ZSET 结构（滑动窗口）",
                 redis.key_type(limit_key) == "zset",
                 "type={}".format(redis.key_type(limit_key)))
    zcard = redis.zcard(limit_key)
    pttl = redis.pttl(limit_key)
    runner.check("ZSET 中只记录 5 个放行请求且存在毫秒 TTL",
                 zcard == 5 and pttl > 0,
                 "zcard={} pttl={}".format(zcard, pttl))

    time.sleep(1.2)
    resp = api.request("POST", path, token=token)
    payload = resp.payload if isinstance(resp.payload, dict) else {}
    runner.check("窗口滑过后同一用户再次请求被放行",
                 resp.status == 200 and payload.get("code") == 0, _dump(payload))


def test_update_stock_concurrency(api, runner, admin_token, stamp):
    section("管理端更新与下单并发的库存一致性")
    title = "Day4并发-{}".format(stamp)
    activity_id = _create_published_activity(
        api, admin_token, title, _fmt(_at(-60)), _fmt(_at(3600)), 10)
    detail = _public_detail(api, activity_id)
    tokens = [_register_and_login(api, "d4c{}_{}".format(index, stamp)) for index in range(5)]

    path = "/api/v1/seckill/{}/orders".format(activity_id)
    tasks = []
    for token in tokens:
        tasks.append(lambda token=token: api.request("POST", path, token=token))
    for index in range(5):
        body = _update_body(detail, "{}-u{}".format(title, index))
        tasks.append(lambda body=body: api.request(
            "PUT", "/api/v1/admin/activities/{}".format(activity_id),
            token=admin_token, body=body))

    results = _simultaneous(tasks)
    seckill_results = results[:5]
    update_results = results[5:]
    runner.check("5 个并发下单请求均返回 code 0",
                 all(r.status == 200 and isinstance(r.payload, dict)
                     and r.payload.get("code") == 0 for r in seckill_results),
                 "responses={}".format([_dump(r.payload) for r in seckill_results]))
    runner.check("5 个并发管理端更新请求均成功",
                 all(r.status == 200 and isinstance(r.payload, dict)
                     and r.payload.get("code") == 0 for r in update_results),
                 "responses={}".format([_dump(r.payload) for r in update_results]))

    stats = _wait_stats(api, admin_token, activity_id, {
        "orderCount": 5,
        "pendingCount": 5,
        "paidCount": 0,
        "closedCount": 0,
        "totalStock": 10,
        "dbStock": 5,
        "redisStock": 5,
        "dbStockConsistent": True,
        "redisStockConsistent": True,
    }, timeout=25)
    runner.check("并发更新与下单后 5 笔订单均已落库且待支付",
                 stats.get("orderCount") == 5 and stats.get("pendingCount") == 5,
                 _dump(stats))
    runner.check("并发管理端更新未覆盖数据库库存", stats.get("dbStock") == 5, _dump(stats))
    runner.check("Redis 库存与数据库库存一致", stats.get("redisStock") == 5, _dump(stats))
    runner.check("统计接口两项一致性标记均为 true",
                 stats.get("dbStockConsistent") is True
                 and stats.get("redisStockConsistent") is True, _dump(stats))


def test_activity_end(api, runner, admin_token, stamp):
    section("活动结束边界")
    end_dt = _at(10)
    activity_id = _create_published_activity(
        api, admin_token, "Day4结束-{}".format(stamp),
        _fmt(_at(-60)), _fmt(end_dt), 3)
    token = _register_and_login(api, "d4end_{}".format(stamp))
    wait_seconds = max(0.0, (end_dt - datetime.now()).total_seconds()) + 1.0
    time.sleep(wait_seconds)

    resp = api.request("POST", "/api/v1/seckill/{}/orders".format(activity_id), token=token)
    payload = resp.payload if isinstance(resp.payload, dict) else {}
    runner.check("活动结束时间之后下单返回 6002",
                 resp.status == 200 and payload.get("code") == 6002
                 and "活动已结束" in (payload.get("message") or ""), _dump(payload))
    stats = _stats(api, admin_token, activity_id)
    runner.check("活动结束后下单不会创建订单", stats.get("orderCount") == 0, _dump(stats))


def test_redis_stock_key_missing(api, redis, runner, admin_token, stamp):
    section("Redis 库存 key 丢失边界")
    activity_id = _create_published_activity(
        api, admin_token, "Day4无库存key-{}".format(stamp),
        _fmt(_at(-60)), _fmt(_at(3600)), 2)
    token = _register_and_login(api, "d4exp_{}".format(stamp))
    stock_key = "seckill:stock:{}".format(activity_id)
    runner.check("准备删除前库存 key 值为 2", redis.get(stock_key) == "2",
                 "stock={}".format(redis.get(stock_key)))
    runner.check("删除 Redis 库存 key 模拟过期/丢失", redis.del_key(stock_key) == 1)

    resp = api.request("POST", "/api/v1/seckill/{}/orders".format(activity_id), token=token)
    payload = resp.payload if isinstance(resp.payload, dict) else {}
    runner.check("库存 key 缺失时安全失败返回 5000",
                 resp.status == 200 and payload.get("code") == 5000
                 and "库存未预热" in (payload.get("message") or ""), _dump(payload))
    stats = _stats(api, admin_token, activity_id)
    runner.check("库存 key 缺失时不会创建订单",
                 stats.get("orderCount") == 0 and stats.get("redisStock") is None, _dump(stats))

    # 恢复测试活动的库存 key，避免给后续人工检查留下无意义的缺失状态。
    redis.command("SET", stock_key, "2", "EX", 86400)
    runner.check("测试数据清理：恢复 Redis 库存 key", redis.get(stock_key) == "2")


def main():
    parser = argparse.ArgumentParser(description="秒杀系统 Day 4 验收脚本")
    parser.add_argument("--base-url", default="http://127.0.0.1:8080")
    parser.add_argument("--admin-username", default="admin")
    parser.add_argument("--admin-password", default="Admin@123456")
    parser.add_argument("--redis-host", default="127.0.0.1")
    parser.add_argument("--redis-port", type=int, default=6379)
    args = parser.parse_args()

    started = time.time()
    stamp = time.strftime("%H%M%S") + secrets.token_hex(1)
    api = ApiClient(args.base_url)
    runner = Runner()

    print("Day 4 验收开始：base_url={}, stamp={}".format(args.base_url, stamp))
    try:
        login = _require_ok(api.request(
            "POST", "/api/v1/auth/login",
            body={"username": args.admin_username, "password": args.admin_password}),
            "管理员登录")
        admin_token = login["data"]["token"]

        redis = RedisClient(args.redis_host, args.redis_port)
        runner.check("Redis 可访问", redis.command("PING") == "PONG")

        test_actuator(api, runner)
        test_trace_and_errors(api, runner, admin_token)
        test_cache(api, redis, runner, admin_token, stamp)
        test_rate_limit(api, redis, runner, admin_token, stamp)
        test_update_stock_concurrency(api, runner, admin_token, stamp)
        test_activity_end(api, runner, admin_token, stamp)
        test_redis_stock_key_missing(api, redis, runner, admin_token, stamp)

    except AcceptanceFailure as exc:
        print("\n[FAIL] {}".format(exc))
        print("Day 4 验收失败：已通过 {} 项".format(runner.passed))
        return 1
    except Exception:
        print("\n[ERROR] 验收脚本发生未预期异常：")
        traceback.print_exc()
        print("Day 4 验收失败：已通过 {} 项".format(runner.passed))
        return 1

    print("\nDay 4 acceptance passed: {} checks in {:.1f}s".format(
        runner.passed, time.time() - started))
    return 0


if __name__ == "__main__":
    sys.exit(main())
