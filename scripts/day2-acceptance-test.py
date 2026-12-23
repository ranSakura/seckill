#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Day 2 验收脚本（只依赖 Python 3 标准库）。

覆盖：
  1. 活动未开始拦截、单人秒杀成功、重复请求返回同一订单号、下单消息异步落库；
  2. 订单查询鉴权（本人/他人/未登录）、我的订单分页、管理端统计、普通用户越权；
  3. 限流：同一用户同一秒并发超过 5 次，至少部分请求返回 4290；
  4. 并发压测：200 个用户并发抢 100 库存，恰好 100 个成功、100 个售罄；
  5. 数据一致性：Redis 库存=0、DB 库存=0、订单 100 条、无重复订单号；
  6. RabbitMQ 拓扑、队列积压、死信队列、消费者数量检查（可 --skip-rabbit 跳过）。

注意：脚本会创建测试用户和活动，请不要指向生产环境。

用法：
    python scripts/day2-acceptance-test.py
    python scripts/day2-acceptance-test.py --base-url http://127.0.0.1:8080
    python scripts/day2-acceptance-test.py --users 200 --stock 100
    python scripts/day2-acceptance-test.py --skip-rabbit
"""

import argparse
import base64
import json
import re
import secrets
import sys
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta
from urllib import error, request


class AcceptanceFailure(AssertionError):
    """验收断言失败。"""


class ApiClient:
    def __init__(self, base_url, timeout=30):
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
            raise AcceptanceFailure("无法访问 {}: {}".format(url, exc.reason))

        text = raw.decode("utf-8", errors="replace") if raw else ""
        try:
            payload = json.loads(text) if text else None
        except json.JSONDecodeError:
            raise AcceptanceFailure("{} {} 返回的不是 JSON（HTTP {}）：{}".format(
                method, path, status, text[:300]))
        return status, payload


class Runner:
    def __init__(self):
        self.passed = 0

    def check(self, label, condition, detail=""):
        if not condition:
            raise AcceptanceFailure("{} 失败{}".format(
                label, ("：" + detail) if detail else ""))
        self.passed += 1
        print("[PASS] {}".format(label))

    def expect_payload(self, label, response, code):
        status, payload = response
        if status != 200:
            raise AcceptanceFailure("{}：期望 HTTP 200，实际 HTTP {}，响应={}".format(
                label, status, _dump(payload)))
        if not isinstance(payload, dict) or payload.get("code") != code:
            raise AcceptanceFailure("{}：期望业务 code={}，实际响应={}".format(
                label, code, _dump(payload)))
        self.check(label, True)
        return payload

    def expect_code(self, label, response, code):
        return self.expect_payload(label, response, code).get("data")


class RabbitAdmin:
    def __init__(self, base_url, username, password, timeout=5):
        self.base_url = base_url.rstrip("/")
        self.timeout = timeout
        token = base64.b64encode("{}:{}".format(username, password).encode("utf-8")).decode("ascii")
        self.headers = {"Accept": "application/json", "Authorization": "Basic " + token}

    def get(self, path):
        req = request.Request(self.base_url + path, headers=self.headers)
        try:
            with request.urlopen(req, timeout=self.timeout) as resp:
                return json.loads(resp.read().decode("utf-8"))
        except error.HTTPError as exc:
            raise AcceptanceFailure("RabbitMQ Management API {} 返回 HTTP {}: {}".format(
                path, exc.code, exc.read().decode("utf-8", errors="replace")[:300]))
        except error.URLError as exc:
            raise AcceptanceFailure("无法访问 RabbitMQ Management API {}: {}".format(path, exc.reason))


def _dump(payload):
    return json.dumps(payload, ensure_ascii=False)[:500]


def _activity_body(title, start_time, end_time, total_stock):
    return {
        "title": title,
        "description": "Day 2 验收脚本创建",
        "startTime": start_time,
        "endTime": end_time,
        "couponName": "Day2 验收优惠券",
        "faceValue": 20.00,
        "price": 0.01,
        "totalStock": total_stock,
    }


def _login(api, username, password):
    status, payload = api.request("POST", "/api/v1/auth/login",
                                  body={"username": username, "password": password})
    if status != 200 or payload.get("code") != 0:
        raise AcceptanceFailure("登录 {} 失败: status={} response={}".format(
            username, status, _dump(payload)))
    return payload["data"]["token"]


def _register_and_login(api, username, password):
    status, payload = api.request("POST", "/api/v1/auth/register",
                                  body={"username": username, "password": password})
    if status != 200 or payload.get("code") != 0:
        raise AcceptanceFailure("注册 {} 失败: status={} response={}".format(
            username, status, _dump(payload)))
    return _login(api, username, password)


def _parallel_map(fn, items, workers):
    with ThreadPoolExecutor(max_workers=workers) as pool:
        return list(pool.map(fn, items))


def _align_next_second(lead=0.05):
    now = time.time()
    time.sleep((1.0 - (now % 1.0)) % 1.0 + lead)


def _wait_until(description, predicate, timeout=90, interval=0.5, on_timeout=None):
    deadline = time.time() + timeout
    last = None
    while time.time() < deadline:
        last = predicate()
        if last:
            return last
        time.sleep(interval)
    if on_timeout:
        raise AcceptanceFailure("{} 超时（{}s）：{}".format(
            description, timeout, on_timeout()))
    raise AcceptanceFailure("{} 超时（{}s）".format(description, timeout))


def main():
    parser = argparse.ArgumentParser(description="秒杀系统 Day 2 验收脚本")
    parser.add_argument("--base-url", default="http://127.0.0.1:8080")
    parser.add_argument("--admin-username", default="admin")
    parser.add_argument("--admin-password", default="Admin@123456")
    parser.add_argument("--users", type=int, default=200, help="并发用户数，默认 200")
    parser.add_argument("--stock", type=int, default=100, help="压测活动库存，默认 100")
    parser.add_argument("--worker-threads", type=int, default=16,
                        help="注册/登录并发线程数，默认 16")
    parser.add_argument("--rabbit-management-url", default="http://127.0.0.1:15672")
    parser.add_argument("--rabbit-user", default="seckill")
    parser.add_argument("--rabbit-password", default="seckill123")
    parser.add_argument("--skip-rabbit", action="store_true", help="跳过 RabbitMQ 管理 API 检查")
    args = parser.parse_args()

    if args.users < 1 or args.stock < 1:
        parser.error("--users 和 --stock 必须为正整数")
    if args.stock > args.users:
        parser.error("--stock 不能大于 --users，否则无法验证售罄分支")

    api = ApiClient(args.base_url)
    runner = Runner()
    now = datetime.now()
    stamp = now.strftime("%m%d%H%M%S") + secrets.token_hex(1)
    password = "Passw0rd!"
    print("== Day 2 acceptance test ==")
    print("base_url = {}".format(args.base_url))
    print("concurrent users = {}, stock = {}".format(args.users, args.stock))
    print("")

    # ---------- 基础健康检查 ----------
    status, health = api.request("GET", "/actuator/health")
    runner.check("GET /actuator/health 返回 HTTP 200", status == 200)
    runner.check("整体健康状态为 UP", health.get("status") == "UP", _dump(health))
    components = health.get("components") or {}
    if "rabbit" in components:
        runner.check("RabbitMQ 健康检查为 UP", components["rabbit"].get("status") == "UP",
                     _dump(health))

    admin_token = _login(api, args.admin_username, args.admin_password)
    runner.check("管理员登录成功", bool(admin_token))

    # ---------- 场景一：功能验收（小库存，单人成功/重复/查询/鉴权） ----------
    print("\n-- 场景一：功能验收 --")
    buyer_name = "d2buyer_" + stamp
    other_name = "d2other_" + stamp
    buyer_token = _register_and_login(api, buyer_name, password)
    other_token = _register_and_login(api, other_name, password)
    runner.check("功能验收用户注册并登录成功", True)

    start_dt = datetime.now() + timedelta(seconds=4)
    end_dt = datetime.now() + timedelta(hours=2)
    activity = runner.expect_code("管理员创建功能验收活动", api.request(
        "POST", "/api/v1/admin/activities", token=admin_token,
        body=_activity_body("Day2功能验收-" + stamp,
                            start_dt.strftime("%Y-%m-%d %H:%M:%S"),
                            end_dt.strftime("%Y-%m-%d %H:%M:%S"), 3)), 0)
    activity_id = activity["id"]
    runner.expect_code("管理员发布功能验收活动", api.request(
        "POST", "/api/v1/admin/activities/{}/publish".format(activity_id),
        token=admin_token), 0)

    runner.expect_code("活动开始前下单返回 6001", api.request(
        "POST", "/api/v1/seckill/{}/orders".format(activity_id), token=buyer_token), 6001)

    wait_seconds = start_dt.timestamp() + 0.3 - time.time()
    if wait_seconds > 0:
        time.sleep(wait_seconds)

    seckill = runner.expect_code("秒杀接口返回成功（QUEUED）", api.request(
        "POST", "/api/v1/seckill/{}/orders".format(activity_id), token=buyer_token), 0)
    order_no = seckill.get("orderNo")
    runner.check("秒杀响应 status=QUEUED", seckill.get("status") == "QUEUED",
                 _dump(seckill))
    runner.check("订单号格式为 S+22位数字",
                 isinstance(order_no, str) and re.fullmatch(r"S\d{22}", order_no) is not None,
                 "orderNo={}".format(order_no))

    initial_status = runner.expect_code("下单后可查询订单", api.request(
        "GET", "/api/v1/orders/{}".format(order_no), token=buyer_token), 0)
    runner.check("订单初始状态为 QUEUED 或 PENDING",
                 initial_status.get("status") in ("QUEUED", "PENDING"),
                 _dump(initial_status))

    _align_next_second()
    duplicate_payload = runner.expect_payload("重复请求返回成功", api.request(
        "POST", "/api/v1/seckill/{}/orders".format(activity_id), token=buyer_token), 0)
    duplicate = duplicate_payload.get("data") or {}
    runner.check("重复请求返回同一订单号", duplicate.get("orderNo") == order_no,
                 "first={} duplicate={}".format(order_no, _dump(duplicate)))
    runner.check("重复请求响应包含重复提示",
                 "重复" in (duplicate_payload.get("message") or ""), _dump(duplicate_payload))

    owner_order = _wait_until(
        "功能订单异步落库",
        lambda: _first_order(api, runner, buyer_token, activity_id, order_no),
        timeout=30)
    runner.check("异步落库后订单状态为 PENDING", owner_order.get("status") == "PENDING",
                 _dump(owner_order))
    runner.check("订单金额为活动价格快照", str(owner_order.get("amount")) == "0.01",
                 _dump(owner_order))

    runner.expect_code("他人查询订单返回 4040", api.request(
        "GET", "/api/v1/orders/{}".format(order_no), token=other_token), 4040)
    runner.expect_code("未登录查询订单返回 4010", api.request(
        "GET", "/api/v1/orders/{}".format(order_no)), 4010)

    my_orders = runner.expect_code("查询我的订单分页", api.request(
        "GET", "/api/v1/users/me/orders?page=1&size=10", token=buyer_token), 0)
    records = my_orders.get("records") if isinstance(my_orders, dict) else None
    runner.check("我的订单包含刚创建的订单",
                 isinstance(records, list) and any(item.get("orderNo") == order_no for item in records),
                 _dump(my_orders))

    runner.expect_code("普通用户查询统计返回 4030", api.request(
        "GET", "/api/v1/admin/activities/{}/stats".format(activity_id), token=buyer_token), 4030)
    stats = runner.expect_code("管理员查询功能活动统计", api.request(
        "GET", "/api/v1/admin/activities/{}/stats".format(activity_id), token=admin_token), 0)
    runner.check("功能活动库存与订单数正确",
                 stats.get("dbStock") == 2 and stats.get("redisStock") == 2
                 and stats.get("redisUsers") == 1 and stats.get("orderCount") == 1
                 and stats.get("pendingCount") == 1,
                 _dump(stats))

    # 同一用户同一秒内并发 12 次，固定窗口 5 次/秒，至少应有一部分返回 4290。
    rate_limited = 0
    for _ in range(3):
        _align_next_second()
        barrier = threading.Barrier(12, timeout=15)

        def _same_user_request(_index):
            barrier.wait()
            return api.request("POST", "/api/v1/seckill/{}/orders".format(activity_id),
                               token=buyer_token)

        responses = _parallel_map(_same_user_request, range(12), 12)
        rate_limited = sum(1 for _, payload in responses
                           if isinstance(payload, dict) and payload.get("code") == 4290)
        if rate_limited > 0:
            break
        time.sleep(0.2)
    runner.check("同一用户超过 5 次/秒被限流（4290）", rate_limited > 0,
                 "未观察到 4290，请检查限流配置")

    # ---------- 场景二：200 并发抢 100 库存 ----------
    print("\n-- 场景二：{} 并发抢 {} 库存 --".format(args.users, args.stock))
    # 用户名上限 20 字符：d2l + 12 位时间戳 + 3 位序号 = 18 位。
    names = ["d2l{}{:03d}".format(stamp, i) for i in range(args.users)]

    def _register(name):
        return api.request("POST", "/api/v1/auth/register",
                           body={"username": name, "password": password})

    register_responses = _parallel_map(_register, names, args.worker_threads)
    bad_register = [(name, resp) for name, resp in zip(names, register_responses)
                    if resp[0] != 200 or not isinstance(resp[1], dict) or resp[1].get("code") != 0]
    runner.check("{} 个压测用户全部注册成功".format(args.users), not bad_register,
                 _dump(bad_register[:2]) if bad_register else "")

    login_responses = _parallel_map(
        lambda name: api.request("POST", "/api/v1/auth/login",
                                 body={"username": name, "password": password}),
        names, args.worker_threads)
    tokens = []
    bad_login = []
    for name, (status, payload) in zip(names, login_responses):
        if status == 200 and isinstance(payload, dict) and payload.get("code") == 0:
            tokens.append(payload["data"]["token"])
        else:
            bad_login.append((name, status, payload))
    runner.check("{} 个压测用户全部登录成功".format(args.users), not bad_login,
                 _dump(bad_login[:2]) if bad_login else "")

    load_start = datetime.now() + timedelta(seconds=3)
    load_end = datetime.now() + timedelta(hours=2)
    load_activity = runner.expect_code("管理员创建并发压测活动", api.request(
        "POST", "/api/v1/admin/activities", token=admin_token,
        body=_activity_body("Day2并发验收-" + stamp,
                            load_start.strftime("%Y-%m-%d %H:%M:%S"),
                            load_end.strftime("%Y-%m-%d %H:%M:%S"), args.stock)), 0)
    load_activity_id = load_activity["id"]
    runner.expect_code("管理员发布并发压测活动", api.request(
        "POST", "/api/v1/admin/activities/{}/publish".format(load_activity_id),
        token=admin_token), 0)
    _wait_until("等待压测活动开始",
                lambda: time.time() >= load_start.timestamp() + 0.3,
                timeout=15)

    barrier = threading.Barrier(args.users, timeout=60)
    start_at = time.time()

    def _fire(token):
        barrier.wait()
        return api.request("POST", "/api/v1/seckill/{}/orders".format(load_activity_id),
                           token=token)

    load_responses = _parallel_map(_fire, tokens, args.users)
    elapsed = time.time() - start_at
    print("并发请求耗时：{:.2f}s".format(elapsed))

    successes = []
    sold_out = 0
    other_codes = {}
    for token, (status, payload) in zip(tokens, load_responses):
        code = payload.get("code") if isinstance(payload, dict) else None
        if status == 200 and code == 0:
            successes.append((token, payload.get("data") or {}))
        elif status == 200 and code == 6003:
            sold_out += 1
        else:
            other_codes[str(code)] = other_codes.get(str(code), 0) + 1

    runner.check("并发成功订单数等于库存（{}）".format(args.stock),
                 len(successes) == args.stock,
                 "成功={} 售罄={} 其他={}".format(len(successes), sold_out, other_codes))
    runner.check("并发售罄响应数等于剩余请求数（{}）".format(args.users - args.stock),
                 sold_out == args.users - args.stock,
                 "成功={} 售罄={} 其他={}".format(len(successes), sold_out, other_codes))
    runner.check("无 5xx/异常业务码", not other_codes,
                 "其他业务码统计={}".format(other_codes))

    order_nos = [item.get("orderNo") for _, item in successes]
    runner.check("成功订单号全部唯一", len(set(order_nos)) == len(order_nos))
    runner.check("并发成功响应均为 QUEUED 且订单号格式正确",
                 all(item.get("status") == "QUEUED"
                     and isinstance(item.get("orderNo"), str)
                     and re.fullmatch(r"S\d{22}", item["orderNo"]) for _, item in successes))

    def _converged():
        status_, payload = api.request(
            "GET", "/api/v1/admin/activities/{}/stats".format(load_activity_id),
            token=admin_token)
        if status_ != 200 or not isinstance(payload, dict) or payload.get("code") != 0:
            return None
        data = payload["data"]
        if (data.get("redisStock") == 0 and data.get("dbStock") == 0
                and data.get("orderCount") == args.stock
                and data.get("pendingCount") == args.stock
                and data.get("redisUsers") == args.stock
                and data.get("paidCount") == 0 and data.get("closedCount") == 0):
            return data
        return None

    final_stats = _wait_until(
        "等待 200 并发订单异步消费与库存收敛",
        _converged, timeout=90,
        on_timeout=lambda: "最后统计={}".format(_last_stats(api, admin_token, load_activity_id)))
    runner.check("Redis 库存、DB 库存、订单数、已购用户数完全一致",
                 final_stats.get("redisStock") == 0
                 and final_stats.get("dbStock") == 0
                 and final_stats.get("orderCount") == args.stock
                 and final_stats.get("pendingCount") == args.stock
                 and final_stats.get("redisUsers") == args.stock, _dump(final_stats))

    detail = runner.expect_code("查看并发活动详情", api.request(
        "GET", "/api/v1/activities/{}".format(load_activity_id)), 0)
    runner.check("活动详情实时库存为 0", detail.get("availableStock") == 0, _dump(detail))

    winner_token, winner_data = successes[0]
    _align_next_second()
    duplicate_after_payload = runner.expect_payload("压测后赢家重复请求返回成功", api.request(
        "POST", "/api/v1/seckill/{}/orders".format(load_activity_id), token=winner_token), 0)
    duplicate_after_load = duplicate_after_payload.get("data") or {}
    runner.check("压测后重复请求仍返回原订单号",
                 duplicate_after_load.get("orderNo") == winner_data.get("orderNo"),
                 _dump(duplicate_after_payload))

    winner_orders = runner.expect_code("赢家查询我的订单", api.request(
        "GET", "/api/v1/users/me/orders?page=1&size=10", token=winner_token), 0)
    winner_records = winner_orders.get("records") if isinstance(winner_orders, dict) else None
    runner.check("赢家订单列表包含异步落库订单",
                 isinstance(winner_records, list)
                 and any(item.get("orderNo") == winner_data.get("orderNo")
                         and item.get("status") == "PENDING" for item in winner_records),
                 _dump(winner_orders))

    # ---------- 场景三：RabbitMQ 拓扑与消费结果 ----------
    if not args.skip_rabbit:
        print("\n-- 场景三：RabbitMQ 检查 --")
        rabbit = RabbitAdmin(args.rabbit_management_url, args.rabbit_user, args.rabbit_password)
        order_queue = rabbit.get("/api/queues/%2F/seckill.order.queue")
        dlq = rabbit.get("/api/queues/%2F/seckill.order.dlx.queue")
        runner.check("订单队列存在且存在消费者",
                     order_queue.get("consumers", 0) > 0,
                     _dump({k: order_queue.get(k) for k in ("name", "consumers")}))
        runner.check("订单队列配置死信交换机",
                     (order_queue.get("arguments") or {}).get("x-dead-letter-exchange")
                     == "seckill.order.dlx.exchange",
                     _dump(order_queue.get("arguments")))
        runner.check("订单队列与死信队列均已消费完",
                     order_queue.get("messages_ready") == 0
                     and order_queue.get("messages_unacknowledged") == 0
                     and dlq.get("messages_ready") == 0
                     and dlq.get("messages_unacknowledged") == 0,
                     _dump({
                         "order_ready": order_queue.get("messages_ready"),
                         "order_unacked": order_queue.get("messages_unacknowledged"),
                         "dlq_ready": dlq.get("messages_ready"),
                         "dlq_unacked": dlq.get("messages_unacknowledged"),
                     }))
        bindings = rabbit.get(
            "/api/bindings/%2F/e/seckill.order.exchange/q/seckill.order.queue")
        runner.check("订单交换机到订单队列的绑定存在",
                     any(item.get("routing_key") == "seckill.order.create" for item in bindings),
                     _dump(bindings))
        dlq_bindings = rabbit.get(
            "/api/bindings/%2F/e/seckill.order.dlx.exchange/q/seckill.order.dlx.queue")
        runner.check("死信交换机到死信队列的绑定存在",
                     any(item.get("routing_key") == "seckill.order.dead" for item in dlq_bindings),
                     _dump(dlq_bindings))

    print("")
    print("全部通过：{} 项检查。".format(runner.passed))
    print("功能验收活动 id = {}".format(activity_id))
    print("并发验收活动 id = {}，成功 {}，售罄 {}".format(
        load_activity_id, len(successes), sold_out))
    print("并发请求耗时 = {:.2f}s".format(elapsed))
    return 0


def _first_order(api, runner, token, activity_id, order_no):
    """轮询本人订单详情，返回已落库（PENDING）的订单或发现 QUEUED 时重试。"""
    status, payload = api.request("GET", "/api/v1/orders/{}".format(order_no), token=token)
    if status != 200 or not isinstance(payload, dict) or payload.get("code") != 0:
        raise AcceptanceFailure("查询订单失败: status={} response={}".format(status, _dump(payload)))
    data = payload.get("data") or {}
    if data.get("status") == "PENDING" and data.get("activityId") == activity_id:
        return data
    return None


def _last_stats(api, token, activity_id):
    status, payload = api.request(
        "GET", "/api/v1/admin/activities/{}/stats".format(activity_id), token=token)
    return "HTTP {} {}".format(status, _dump(payload))


if __name__ == "__main__":
    try:
        sys.exit(main())
    except AcceptanceFailure as exc:
        print("[FAIL] {}".format(exc), file=sys.stderr)
        sys.exit(1)
    except KeyboardInterrupt:
        print("Interrupted", file=sys.stderr)
        sys.exit(130)
