#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Day 1 验收冒烟脚本（只依赖 Python 3 标准库）。

覆盖：健康检查、注册、重复注册、登录成功/失败、JWT 鉴权、管理员权限、
活动创建、未发布不可见、发布预热 Redis、重复发布、活动列表与详情、
Redis 库存/缓存 Key 一致性。所有业务接口统一返回 HTTP 200 + 业务 code。

用法：
    python scripts/day1-smoke-test.py
    python scripts/day1-smoke-test.py --base-url http://127.0.0.1:8080
    python scripts/day1-smoke-test.py --skip-redis
    python scripts/day1-smoke-test.py --skip-health
"""

import argparse
import json
import secrets
import socket
import sys
import time
from datetime import datetime, timedelta
from urllib import error, request


class SmokeFailure(AssertionError):
    """验收断言失败。"""


class ApiClient:
    def __init__(self, base_url, timeout=15):
        self.base_url = base_url.rstrip("/")
        self.timeout = timeout

    def request(self, method, path, body=None, token=None):
        url = self.base_url + path
        headers = {"Accept": "application/json"}
        data = None
        if body is not None:
            headers["Content-Type"] = "application/json; charset=utf-8"
            data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        if token:
            headers["Authorization"] = "Bearer " + token

        req = request.Request(url, data=data, headers=headers, method=method)
        try:
            with request.urlopen(req, timeout=self.timeout) as resp:
                status = resp.status
                raw = resp.read()
        except error.HTTPError as exc:
            status = exc.code
            raw = exc.read()
        except error.URLError as exc:
            raise SmokeFailure("无法访问 {}: {}".format(url, exc.reason))

        text = raw.decode("utf-8", errors="replace") if raw else ""
        try:
            payload = json.loads(text) if text else None
        except json.JSONDecodeError:
            raise SmokeFailure("{} {} 返回的不是 JSON（HTTP {}）：{}".format(
                method, path, status, text[:300]))
        return status, payload


class MiniRedis:
    """极简 RESP 客户端，仅用于验收脚本读取 Redis Key，避免额外依赖。"""

    def __init__(self, host, port, timeout=5):
        self.host = host
        self.port = port
        self.timeout = timeout

    def command(self, *args):
        chunks = [b"*" + str(len(args)).encode() + b"\r\n"]
        for arg in args:
            data = str(arg).encode("utf-8")
            chunks.append(b"$" + str(len(data)).encode() + b"\r\n" + data + b"\r\n")

        with socket.create_connection((self.host, self.port), timeout=self.timeout) as sock:
            sock.sendall(b"".join(chunks))
            reader = sock.makefile("rb")
            return self._read(reader)

    def _read(self, reader):
        line = reader.readline()
        if not line:
            raise SmokeFailure("Redis 连接被关闭")
        line = line.rstrip(b"\r\n")
        prefix, payload = line[:1], line[1:]
        if prefix == b"+":
            return payload.decode("utf-8")
        if prefix == b"-":
            raise SmokeFailure("Redis 返回错误：" + payload.decode("utf-8", errors="replace"))
        if prefix == b":":
            return int(payload)
        if prefix == b"$":
            length = int(payload)
            if length == -1:
                return None
            data = reader.read(length)
            reader.read(2)
            return data.decode("utf-8", errors="replace")
        if prefix == b"*":
            count = int(payload)
            if count == -1:
                return None
            return [self._read(reader) for _ in range(count)]
        raise SmokeFailure("无法解析 Redis 响应：" + repr(line))


class Runner:
    def __init__(self):
        self.passed = 0

    def check(self, label, condition, detail=""):
        if not condition:
            raise SmokeFailure("{} {}{}".format(
                label, "失败", ("：" + detail) if detail else ""))
        self.passed += 1
        print("[PASS] {}".format(label))

    def expect_code(self, label, response, code):
        status, payload = response
        if status != 200:
            raise SmokeFailure("{}：期望 HTTP 200，实际 HTTP {}，响应={}".format(
                label, status, _dump(payload)))
        if not isinstance(payload, dict) or payload.get("code") != code:
            raise SmokeFailure("{}：期望业务 code={}，实际响应={}".format(
                label, code, _dump(payload)))
        self.check(label, True)
        return payload.get("data")


def _dump(payload):
    return json.dumps(payload, ensure_ascii=False)[:500]


def main():
    parser = argparse.ArgumentParser(description="秒杀系统 Day 1 验收冒烟脚本")
    parser.add_argument("--base-url", default="http://127.0.0.1:8080")
    parser.add_argument("--admin-username", default="admin")
    parser.add_argument("--admin-password", default="Admin@123456")
    parser.add_argument("--redis-host", default="127.0.0.1")
    parser.add_argument("--redis-port", type=int, default=6379)
    parser.add_argument("--skip-redis", action="store_true", help="跳过 Redis Key 一致性校验")
    parser.add_argument("--skip-health", action="store_true", help="跳过 /actuator/health 校验")
    args = parser.parse_args()

    api = ApiClient(args.base_url)
    runner = Runner()
    redis = None if args.skip_redis else MiniRedis(args.redis_host, args.redis_port)

    now = datetime.now()
    stamp = now.strftime("%m%d%H%M%S") + secrets.token_hex(1)
    username = "smoke_" + stamp
    password = "Passw0rd!"
    activity_title = "Day1自动化验收-" + stamp
    start_time = (now + timedelta(minutes=10)).strftime("%Y-%m-%d %H:%M:%S")
    end_time = (now + timedelta(hours=2)).strftime("%Y-%m-%d %H:%M:%S")
    total_stock = 10

    print("== Day 1 smoke test ==")
    print("base_url = {}".format(args.base_url))
    print("username = {}".format(username))
    print("")

    if not args.skip_health:
        response = api.request("GET", "/actuator/health")
        status, health = response
        runner.check("GET /actuator/health 返回 HTTP 200", status == 200,
                     "实际 HTTP {}，响应={}".format(status, _dump(health)))
        runner.check("整体健康状态为 UP", health.get("status") == "UP",
                     "响应={}".format(_dump(health)))
        components = health.get("components") or {}
        if "db" in components:
            runner.check("MySQL 健康检查为 UP", components["db"].get("status") == "UP",
                         "响应={}".format(_dump(health)))
        if "redis" in components:
            runner.check("Redis 健康检查为 UP", components["redis"].get("status") == "UP",
                         "响应={}".format(_dump(health)))

    created = runner.expect_code("注册新用户", api.request(
        "POST", "/api/v1/auth/register",
        body={"username": username, "password": password}), 0)
    runner.check("注册响应不返回密码", isinstance(created, dict) and "password" not in created,
                 "响应={}".format(_dump(created)))
    runner.check("新用户角色为 USER", created.get("role") == "USER",
                 "响应={}".format(_dump(created)))
    runner.check("新用户用户名一致", created.get("username") == username,
                 "响应={}".format(_dump(created)))

    runner.expect_code("重复用户名注册返回 4090", api.request(
        "POST", "/api/v1/auth/register",
        body={"username": username, "password": password}), 4090)

    runner.expect_code("错误密码登录返回 4001", api.request(
        "POST", "/api/v1/auth/login",
        body={"username": username, "password": "WrongPass1"}), 4001)

    login = runner.expect_code("正确密码登录成功", api.request(
        "POST", "/api/v1/auth/login",
        body={"username": username, "password": password}), 0)
    token = login.get("token")
    runner.check("登录返回 JWT token", isinstance(token, str) and len(token) > 20,
                 "响应={}".format(_dump(login)))
    runner.check("登录返回角色 USER", login.get("role") == "USER",
                 "响应={}".format(_dump(login)))

    me = runner.expect_code("携带 token 获取当前用户", api.request(
        "GET", "/api/v1/auth/me", token=token), 0)
    runner.check("/me 返回正确用户", me.get("username") == username,
                 "响应={}".format(_dump(me)))

    runner.expect_code("无 token 访问受保护接口返回 4010", api.request(
        "GET", "/api/v1/auth/me"), 4010)

    page = runner.expect_code("匿名获取活动列表", api.request(
        "GET", "/api/v1/activities?page=1&size=5"), 0)
    runner.check("活动列表 records 为数组", isinstance(page.get("records"), list),
                 "响应={}".format(_dump(page)))

    admin_login = runner.expect_code("管理员登录成功", api.request(
        "POST", "/api/v1/auth/login",
        body={"username": args.admin_username, "password": args.admin_password}), 0)
    admin_token = admin_login.get("token")
    runner.check("管理员角色为 ADMIN", admin_login.get("role") == "ADMIN",
                 "响应={}".format(_dump(admin_login)))

    runner.expect_code("普通用户创建活动返回 4030", api.request(
        "POST", "/api/v1/admin/activities", token=token,
        body=_activity_body("越权活动", start_time, end_time, 1)), 4030)

    runner.expect_code("非法库存创建活动返回 4001", api.request(
        "POST", "/api/v1/admin/activities", token=admin_token,
        body=_activity_body("非法库存", start_time, end_time, 0)), 4001)

    activity = runner.expect_code("管理员创建活动成功", api.request(
        "POST", "/api/v1/admin/activities", token=admin_token,
        body=_activity_body(activity_title, start_time, end_time, total_stock)), 0)
    activity_id = activity.get("id")
    runner.check("创建后为草稿状态", activity.get("status") == 0,
                 "响应={}".format(_dump(activity)))
    runner.check("创建后可用库存等于总库存",
                 activity.get("availableStock") == total_stock,
                 "响应={}".format(_dump(activity)))

    runner.expect_code("未发布活动详情返回 4040", api.request(
        "GET", "/api/v1/activities/{}".format(activity_id)), 4040)

    if redis:
        null_key = "seckill:null:activity:{}".format(activity_id)
        runner.check("详情 404 写入空值缓存", redis.command("EXISTS", null_key) == 1)

    published = runner.expect_code("管理员发布活动成功", api.request(
        "POST", "/api/v1/admin/activities/{}/publish".format(activity_id),
        token=admin_token), 0)
    runner.check("发布后状态为已发布", published.get("status") == 1,
                 "响应={}".format(_dump(published)))
    runner.check("发布后可用库存等于总库存",
                 published.get("availableStock") == total_stock,
                 "响应={}".format(_dump(published)))

    if redis:
        stock_key = "seckill:stock:{}".format(activity_id)
        activity_key = "seckill:activity:{}".format(activity_id)
        users_key = "seckill:users:{}".format(activity_id)
        runner.check("Redis 库存 Key 已预热",
                     redis.command("GET", stock_key) == str(total_stock))
        runner.check("Redis 库存 Key 已设置 TTL", redis.command("TTL", stock_key) > 0)
        runner.check("发布后清理了空值缓存", redis.command("EXISTS", null_key) == 0)
        runner.check("发布时初始化已购用户集合为空", redis.command("EXISTS", users_key) == 0)
        runner.check("发布后活动详情缓存尚未预热", redis.command("EXISTS", activity_key) == 0)

    detail = runner.expect_code("发布后匿名查看活动详情", api.request(
        "GET", "/api/v1/activities/{}".format(activity_id)), 0)
    runner.check("详情标题正确", detail.get("title") == activity_title,
                 "响应={}".format(_dump(detail)))
    runner.check("详情展示 Redis 实时库存",
                 detail.get("availableStock") == total_stock,
                 "响应={}".format(_dump(detail)))

    if redis:
        activity_key = "seckill:activity:{}".format(activity_id)
        runner.check("详情读取后预热活动缓存",
                     redis.command("EXISTS", activity_key) == 1)
        runner.check("活动详情缓存已设置 TTL",
                     redis.command("TTL", activity_key) > 0)

    listed = runner.expect_code("活动列表包含新发布活动", api.request(
        "GET", "/api/v1/activities?page=1&size=50"), 0)
    ids = [item.get("id") for item in listed.get("records", [])]
    runner.check("列表中出现活动 id={}".format(activity_id),
                 activity_id in ids, "列表 ids={}".format(ids))

    runner.expect_code("重复发布活动返回 4090", api.request(
        "POST", "/api/v1/admin/activities/{}/publish".format(activity_id),
        token=admin_token), 4090)

    runner.expect_code("无 token 发布活动返回 4010", api.request(
        "POST", "/api/v1/admin/activities/{}/publish".format(activity_id)), 4010)

    print("")
    print("全部通过：{} 项检查。".format(runner.passed))
    print("验收活动 id = {}，标题 = {}".format(activity_id, activity_title))
    if args.skip_redis:
        print("Redis Key 校验已跳过。")
    return 0


def _activity_body(title, start_time, end_time, total_stock):
    return {
        "title": title,
        "description": "Day 1 验收脚本创建",
        "startTime": start_time,
        "endTime": end_time,
        "couponName": "满100减20",
        "faceValue": 20.00,
        "price": 80.00,
        "totalStock": total_stock,
    }


if __name__ == "__main__":
    try:
        sys.exit(main())
    except SmokeFailure as exc:
        print("[FAIL] {}".format(exc), file=sys.stderr)
        sys.exit(1)
    except KeyboardInterrupt:
        print("Interrupted", file=sys.stderr)
        sys.exit(130)
