#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Day 3 验收脚本（只依赖 Python 3 标准库）。

覆盖：
  1. 支付：CAS 状态从 PENDING 改 PAID、发券、重复/并发支付幂等、错误订单与未登录鉴权。
  2. 延迟队列：队列级 x-message-ttl、DLX 关单流转、无消费者。
  3. 超时关单：到期后关单、数据库与 Redis 库存各回补一次、已购用户资格保留、重复关单幂等。
  4. 并发支付 + 关单竞态：订单只能是 PAID 或 CLOSED，库存/发券/计数必须与终态一致。
  5. 死信：向关单交换机注入非法消息，验证被关单消费者 NACK 后进入统一 DLQ。
  6. RabbitMQ 拓扑与关单消费者在线检查（可 --skip-rabbit 跳过）。

默认假定应用以 `ORDER_PAY_TIMEOUT=30s` 运行；若改了该值，请同步传 --delay-ttl-ms。
脚本会创建测试用户、活动和订单，请勿指向生产环境。

用法：
  python scripts/day3-acceptance-test.py
  python scripts/day3-acceptance-test.py --base-url http://127.0.0.1:8080
  python scripts/day3-acceptance-test.py --skip-rabbit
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
                label, "：" + detail if detail else ""))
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

    def post(self, path, body):
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        headers = dict(self.headers)
        headers["Content-Type"] = "application/json"
        req = request.Request(self.base_url + path, data=data, headers=headers, method="POST")
        try:
            with request.urlopen(req, timeout=self.timeout) as resp:
                raw = resp.read().decode("utf-8")
                return json.loads(raw) if raw else None
        except error.HTTPError as exc:
            raise AcceptanceFailure("RabbitMQ Management API {} 返回 HTTP {}: {}".format(
                path, exc.code, exc.read().decode("utf-8", errors="replace")[:300]))
        except error.URLError as exc:
            raise AcceptanceFailure("无法访问 RabbitMQ Management API {}: {}".format(path, exc.reason))

    def publish(self, exchange, routing_key, payload):
        return self.post(
            "/api/exchanges/%2F/{}/publish".format(exchange),
            {
                "properties": {"content_type": "application/json", "delivery_mode": 2},
                "routing_key": routing_key,
                "payload": json.dumps(payload, ensure_ascii=False),
                "payload_encoding": "string",
            })


def _dump(payload):
    return json.dumps(payload, ensure_ascii=False)[:600]


def _activity_body(title, start_time, end_time, total_stock, face_value=10.0):
    return {
        "title": title,
        "description": "Day 3 验收脚本创建",
        "startTime": start_time,
        "endTime": end_time,
        "couponName": "Day3 验收优惠券",
        "faceValue": face_value,
        "price": 0.01,
        "totalStock": total_stock,
    }


def _login(api, username, password):
    status, payload = api.request("POST", "/api/v1/auth/login",
                                  body={"username": username, "password": password})
    if status != 200 or not isinstance(payload, dict) or payload.get("code") != 0:
        raise AcceptanceFailure("登录 {} 失败: status={} response={}".format(
            username, status, _dump(payload)))
    return payload["data"]["token"]


def _register_and_login(api, username, password):
    status, payload = api.request("POST", "/api/v1/auth/register",
                                  body={"username": username, "password": password})
    if status != 200 or not isinstance(payload, dict) or payload.get("code") != 0:
        raise AcceptanceFailure("注册 {} 失败: status={} response={}".format(
            username, status, _dump(payload)))
    return _login(api, username, password)


def _parallel_map(fn, items, workers):
    with ThreadPoolExecutor(max_workers=workers) as pool:
        return list(pool.map(fn, items))


def _wait_until(description, predicate, timeout=90, interval=0.5, on_timeout=None):
    deadline = time.time() + timeout
    while time.time() < deadline:
        value = predicate()
        if value:
            return value
        time.sleep(interval)
    if on_timeout:
        raise AcceptanceFailure("{} 超时（{}s）：{}".format(description, timeout, on_timeout()))
    raise AcceptanceFailure("{} 超时（{}s）".format(description, timeout))


def _parse_dt(value):
    return datetime.strptime(value, "%Y-%m-%d %H:%M:%S")


def _valid_order_no(order_no):
    return isinstance(order_no, str) and re.fullmatch(r"S\d{22}", order_no) is not None


def _create_activity(api, runner, admin_token, title, start_time, end_time, total_stock):
    activity = runner.expect_code(
        "管理员创建活动：{}".format(title),
        api.request("POST", "/api/v1/admin/activities", token=admin_token,
                    body=_activity_body(title, start_time, end_time, total_stock)), 0)
    activity_id = activity["id"]
    runner.expect_code(
        "管理员发布活动：{}".format(title),
        api.request("POST", "/api/v1/admin/activities/{}/publish".format(activity_id),
                    token=admin_token), 0)
    return activity_id


def _seckill_order(api, runner, token, activity_id, label):
    data = runner.expect_code(
        "{}：秒杀成功返回订单".format(label),
        api.request("POST", "/api/v1/seckill/{}/orders".format(activity_id), token=token), 0)
    order_no = data.get("orderNo") if isinstance(data, dict) else None
    runner.check("{}：返回 QUEUED 且订单号格式正确".format(label),
                 isinstance(data, dict) and data.get("status") == "QUEUED"
                 and _valid_order_no(order_no), _dump(data))
    return order_no


def _order_detail(api, token, order_no):
    status, payload = api.request("GET", "/api/v1/orders/{}".format(order_no), token=token)
    if status != 200 or not isinstance(payload, dict) or payload.get("code") != 0:
        raise AcceptanceFailure("查询订单 {} 失败: status={} response={}".format(
            order_no, status, _dump(payload)))
    return payload.get("data") or {}


def _wait_order_status(api, token, order_no, statuses, timeout, description):
    def predicate():
        try:
            data = _order_detail(api, token, order_no)
        except AcceptanceFailure:
            return None
        return data if data.get("status") in statuses else None

    return _wait_until(description, predicate, timeout=timeout, interval=0.25)


def _stats(api, token, activity_id):
    status, payload = api.request(
        "GET", "/api/v1/admin/activities/{}/stats".format(activity_id), token=token)
    if status != 200 or not isinstance(payload, dict) or payload.get("code") != 0:
        raise AcceptanceFailure("查询活动统计失败: status={} response={}".format(
            status, _dump(payload)))
    return payload.get("data") or {}


def _matches(data, expected):
    return all(data.get(key) == value for key, value in expected.items())


def _wait_stats(api, admin_token, activity_id, expected, timeout, description):
    last = {}

    def predicate():
        nonlocal last
        try:
            last = _stats(api, admin_token, activity_id)
        except AcceptanceFailure:
            return None
        return last if _matches(last, expected) else None

    return _wait_until(description, predicate, timeout=timeout, interval=0.5,
                       on_timeout=lambda: "最后统计={}".format(_dump(last)))


def _coupons(api, token):
    status, payload = api.request(
        "GET", "/api/v1/users/me/coupons?page=1&size=50", token=token)
    if status != 200 or not isinstance(payload, dict) or payload.get("code") != 0:
        raise AcceptanceFailure("查询我的优惠券失败: status={} response={}".format(
            status, _dump(payload)))
    data = payload.get("data") or {}
    records = data.get("records") if isinstance(data, dict) else None
    if not isinstance(records, list):
        raise AcceptanceFailure("我的优惠券响应缺少 records: {}".format(_dump(payload)))
    return records


def _coupon_count(records, order_no):
    return sum(1 for item in records if item.get("orderNo") == order_no)


def main():
    parser = argparse.ArgumentParser(description="秒杀系统 Day 3 验收脚本")
    parser.add_argument("--base-url", default="http://127.0.0.1:8080")
    parser.add_argument("--admin-username", default="admin")
    parser.add_argument("--admin-password", default="Admin@123456")
    parser.add_argument("--rabbit-management-url", default="http://127.0.0.1:15672")
    parser.add_argument("--rabbit-user", default="seckill")
    parser.add_argument("--rabbit-password", default="seckill123")
    parser.add_argument("--delay-ttl-ms", type=int, default=30000,
                        help="应用 seckill.order.pay-timeout 对应的毫秒数，默认 30000")
    parser.add_argument("--skip-rabbit", action="store_true",
                        help="跳过 RabbitMQ 管理 API 检查，并允许由兜底扫描关单")
    args = parser.parse_args()

    api = ApiClient(args.base_url)
    runner = Runner()
    stamp = datetime.now().strftime("%m%d%H%M%S") + secrets.token_hex(1)
    password = "Passw0rd!"
    print("== Day 3 acceptance test ==")
    print("base_url = {}".format(args.base_url))
    print("测试标识 = {}".format(stamp))
    print("")

    # ---------- 基础健康检查 ----------
    status, health = api.request("GET", "/actuator/health")
    runner.check("GET /actuator/health 返回 HTTP 200", status == 200)
    runner.check("整体健康状态为 UP",
                 isinstance(health, dict) and health.get("status") == "UP", _dump(health))
    components = (health or {}).get("components") or {}
    for component_name in ("db", "redis", "rabbit"):
        if component_name in components:
            runner.check("{} 健康检查为 UP".format(component_name),
                         components[component_name].get("status") == "UP",
                         _dump(components[component_name]))

    admin_token = _login(api, args.admin_username, args.admin_password)
    runner.check("管理员登录成功", bool(admin_token))

    payer_token = _register_and_login(api, "d3pay_" + stamp, password)
    closer_token = _register_and_login(api, "d3close_" + stamp, password)
    racer_token = _register_and_login(api, "d3race_" + stamp, password)
    other_token = _register_and_login(api, "d3other_" + stamp, password)
    runner.check("四个验收用户注册并登录成功", True)
    runner.expect_code("未登录查询我的优惠券返回 4010",
                       api.request("GET", "/api/v1/users/me/coupons"), 4010)

    rabbit = None
    if not args.skip_rabbit:
        print("\n-- RabbitMQ Day 3 拓扑 --")
        rabbit = RabbitAdmin(args.rabbit_management_url, args.rabbit_user, args.rabbit_password)
        delay_queue = rabbit.get("/api/queues/%2F/seckill.order.delay.queue")
        delay_args = delay_queue.get("arguments") or {}
        runner.check("延迟队列存在且无消费者",
                     delay_queue.get("name") == "seckill.order.delay.queue"
                     and delay_queue.get("consumers", 0) == 0,
                     _dump({k: delay_queue.get(k) for k in ("name", "consumers")}))
        runner.check("延迟队列 x-message-ttl={}".format(args.delay_ttl_ms),
                     delay_args.get("x-message-ttl") == args.delay_ttl_ms, _dump(delay_args))
        runner.check("延迟队列到期死信到关单交换机/路由",
                     delay_args.get("x-dead-letter-exchange") == "seckill.order.close.exchange"
                     and delay_args.get("x-dead-letter-routing-key") == "seckill.order.close",
                     _dump(delay_args))

        close_queue = rabbit.get("/api/queues/%2F/seckill.order.close.queue")
        close_args = close_queue.get("arguments") or {}
        runner.check("关单队列存在且存在消费者",
                     close_queue.get("name") == "seckill.order.close.queue"
                     and close_queue.get("consumers", 0) > 0,
                     _dump({k: close_queue.get(k) for k in ("name", "consumers")}))
        runner.check("关单队列配置统一死信队列",
                     close_args.get("x-dead-letter-exchange") == "seckill.order.dlx.exchange"
                     and close_args.get("x-dead-letter-routing-key") == "seckill.order.dead",
                     _dump(close_args))

        delay_bindings = rabbit.get(
            "/api/bindings/%2F/e/seckill.order.delay.exchange/q/seckill.order.delay.queue")
        runner.check("延迟交换机到延迟队列绑定存在",
                     any(item.get("routing_key") == "seckill.order.delay"
                         for item in delay_bindings), _dump(delay_bindings))
        close_bindings = rabbit.get(
            "/api/bindings/%2F/e/seckill.order.close.exchange/q/seckill.order.close.queue")
        runner.check("关单交换机到关单队列绑定存在",
                     any(item.get("routing_key") == "seckill.order.close"
                         for item in close_bindings), _dump(close_bindings))

    # ---------- 创建三个验证活动 ----------
    start_dt = datetime.now() + timedelta(seconds=4)
    end_dt = datetime.now() + timedelta(hours=2)
    start_text = start_dt.strftime("%Y-%m-%d %H:%M:%S")
    end_text = end_dt.strftime("%Y-%m-%d %H:%M:%S")
    pay_activity_id = _create_activity(api, runner, admin_token, "Day3支付-" + stamp,
                                       start_text, end_text, 3)
    close_activity_id = _create_activity(api, runner, admin_token, "Day3关单-" + stamp,
                                         start_text, end_text, 2)
    race_activity_id = _create_activity(api, runner, admin_token, "Day3竞态-" + stamp,
                                        start_text, end_text, 1)

    wait_seconds = start_dt.timestamp() + 0.4 - time.time()
    if wait_seconds > 0:
        time.sleep(wait_seconds)

    # ---------- 下单（三个用户各下一单） ----------
    print("\n-- 下单 --")
    pay_no = _seckill_order(api, runner, payer_token, pay_activity_id, "支付场景")
    close_no = _seckill_order(api, runner, closer_token, close_activity_id, "关单场景")
    race_no = _seckill_order(api, runner, racer_token, race_activity_id, "竞态场景")

    pay_order = _wait_order_status(api, payer_token, pay_no, ("PENDING",), 20,
                                   "支付订单异步落库为 PENDING")
    close_order = _wait_order_status(api, closer_token, close_no, ("PENDING",), 20,
                                     "关单订单异步落库为 PENDING")
    race_order = _wait_order_status(api, racer_token, race_no, ("PENDING",), 20,
                                    "竞态订单异步落库为 PENDING")
    runner.check("三个订单均异步落库为待支付", True)

    # ---------- 支付、发券、幂等 ----------
    print("\n-- 支付与发券 --")
    pay_payload = runner.expect_payload(
        "支付待支付订单成功",
        api.request("POST", "/api/v1/orders/{}/pay".format(pay_no), token=payer_token), 0)
    paid = pay_payload.get("data") or {}
    runner.check("支付后订单状态为 PAID 且记录 paidAt",
                 paid.get("status") == "PAID" and bool(paid.get("paidAt")), _dump(paid))
    runner.check("支付成功返回发券提示",
                 "支付成功" in (pay_payload.get("message") or ""), _dump(pay_payload))

    runner.expect_code("未登录支付订单返回 4010",
                       api.request("POST", "/api/v1/orders/{}/pay".format(pay_no)), 4010)
    runner.expect_code("其他用户支付订单返回 4040",
                       api.request("POST", "/api/v1/orders/{}/pay".format(pay_no),
                                   token=other_token), 4040)

    pay_stats_expected = {
        "dbStock": 2, "redisStock": 2, "redisUsers": 1, "orderCount": 1,
        "pendingCount": 0, "paidCount": 1, "closedCount": 0,
    }
    pay_stats = _wait_stats(api, admin_token, pay_activity_id, pay_stats_expected, 10,
                            "支付后活动统计收敛")
    runner.check("支付后库存不变、已支付计数为 1",
                 _matches(pay_stats, pay_stats_expected), _dump(pay_stats))

    payer_coupons = _coupons(api, payer_token)
    payer_coupon = next((item for item in payer_coupons if item.get("orderNo") == pay_no), None)
    runner.check("支付成功后只发放一张优惠券",
                 _coupon_count(payer_coupons, pay_no) == 1 and payer_coupon is not None,
                 _dump(payer_coupons))
    runner.check("优惠券面值、状态和领取时间正确",
                 payer_coupon is not None
                 and payer_coupon.get("couponId") is not None
                 and float(payer_coupon.get("faceValue")) == 10.0
                 and payer_coupon.get("status") == 0
                 and payer_coupon.get("statusText") == "未使用"
                 and bool(payer_coupon.get("receivedAt")), _dump(payer_coupon))

    pay_barrier = threading.Barrier(6, timeout=15)

    def _repeat_pay(_index):
        pay_barrier.wait()
        return api.request("POST", "/api/v1/orders/{}/pay".format(pay_no), token=payer_token)

    repeat_responses = _parallel_map(_repeat_pay, range(6), 6)
    runner.check("并发重复支付六次均幂等成功（code=0）",
                 all(status == 200 and isinstance(payload, dict) and payload.get("code") == 0
                     for status, payload in repeat_responses), _dump(repeat_responses))
    runner.check("重复支付不会重复发券",
                 _coupon_count(_coupons(api, payer_token), pay_no) == 1,
                 "券数量应为 1")
    paid_after_repeat = _order_detail(api, payer_token, pay_no)
    runner.check("重复支付后订单保持 PAID",
                 paid_after_repeat.get("status") == "PAID"
                 and bool(paid_after_repeat.get("paidAt")), _dump(paid_after_repeat))

    # ---------- 延迟队列中应看到三个待到期消息 ----------
    if rabbit is not None:
        def _delay_messages_ready():
            queue = rabbit.get("/api/queues/%2F/seckill.order.delay.queue")
            if (queue.get("messages_ready") or 0) >= 3:
                return queue
            return None

        delay_now = _wait_until("三个订单的延迟消息进入延迟队列",
                                _delay_messages_ready, timeout=8, interval=0.5,
                                on_timeout=lambda: "延迟队列尚未积压三条消息")
        runner.check("延迟队列中可见待到期关单消息",
                     (delay_now.get("messages_ready") or 0) >= 3, _dump(delay_now))

    # ---------- 等竞态订单到期，并发支付与关单竞争 ----------
    race_expire_ts = _parse_dt(race_order["expireAt"]).timestamp()
    print("\n-- 等待订单到期（约 {:.1f}s）--".format(max(0.0, race_expire_ts - time.time())))
    wait_seconds = race_expire_ts - time.time()
    if wait_seconds > 0:
        time.sleep(wait_seconds)

    race_barrier = threading.Barrier(6, timeout=15)

    def _race_pay(_index):
        race_barrier.wait()
        return api.request("POST", "/api/v1/orders/{}/pay".format(race_no), token=racer_token)

    race_responses = _parallel_map(_race_pay, range(6), 6)
    race_pay_all_ok = all(status == 200 and isinstance(payload, dict)
                          and payload.get("code") == 0 for status, payload in race_responses)
    race_pay_all_closed = all(status == 200 and isinstance(payload, dict)
                              and payload.get("code") == 6004 for status, payload in race_responses)
    runner.check("并发支付与关单竞争只产生一种最终结果（全成功或全 6004）",
                 race_pay_all_ok or race_pay_all_closed, _dump(race_responses))
    expected_race_status = "PAID" if race_pay_all_ok else "CLOSED"

    # ---------- 校验超时关单与并发竞态终态 ----------
    closed_order = _wait_order_status(api, closer_token, close_no, ("CLOSED",), 40,
                                      "超时订单自动关闭")
    close_expire_dt = _parse_dt(close_order["expireAt"])
    close_closed_dt = _parse_dt(closed_order["closedAt"])
    close_delay = (close_closed_dt - close_expire_dt).total_seconds()
    runner.check("超时订单状态为 CLOSED 且记录 closedAt",
                 closed_order.get("status") == "CLOSED" and bool(closed_order.get("closedAt")),
                 _dump(closed_order))
    runner.check("关单时间不早于到期时间", close_delay >= 0,
                 "expireAt={} closedAt={}".format(close_order.get("expireAt"),
                                                  closed_order.get("closedAt")))
    if rabbit is not None:
        runner.check("延迟队列在到期后 5 秒内触发关单",
                     close_delay <= 5, "实际延迟 {:.1f}s".format(close_delay))

    close_stats_expected = {
        "dbStock": 2, "redisStock": 2, "redisUsers": 1, "orderCount": 1,
        "pendingCount": 0, "paidCount": 0, "closedCount": 1,
    }
    close_stats = _wait_stats(api, admin_token, close_activity_id, close_stats_expected, 15,
                              "超时关单后统计收敛")
    runner.check("超时关单后数据库库存与 Redis 库存均回补、已购用户资格保留",
                 _matches(close_stats, close_stats_expected), _dump(close_stats))

    runner.expect_code("已关闭订单支付返回 6004",
                       api.request("POST", "/api/v1/orders/{}/pay".format(close_no),
                                   token=closer_token), 6004)
    runner.check("关单用户未被发放优惠券",
                 _coupon_count(_coupons(api, closer_token), close_no) == 0,
                 "关单不应发券")

    duplicate_close_payload = runner.expect_payload(
        "关单后重复秒杀返回原订单号",
        api.request("POST", "/api/v1/seckill/{}/orders".format(close_activity_id),
                    token=closer_token), 0)
    duplicate_close_data = duplicate_close_payload.get("data") or {}
    runner.check("超时关单不恢复购买资格（重复秒杀返回同一订单号且提示重复）",
                 duplicate_close_data.get("orderNo") == close_no
                 and "重复" in (duplicate_close_payload.get("message") or ""),
                 _dump(duplicate_close_payload))
    closed_still = _order_detail(api, closer_token, close_no)
    runner.check("关单后重复秒杀不会重新进入待支付",
                 closed_still.get("status") == "CLOSED", _dump(closed_still))

    close_detail = runner.expect_code("匿名查看关单活动详情",
                                      api.request("GET", "/api/v1/activities/{}".format(
                                          close_activity_id)), 0)
    runner.check("关单活动详情实时库存为 2",
                 close_detail.get("availableStock") == 2, _dump(close_detail))

    race_final = _wait_order_status(api, racer_token, race_no, ("PAID", "CLOSED"), 40,
                                    "竞态订单收敛到 PAID 或 CLOSED")
    runner.check("竞态订单最终状态与并发支付响应一致",
                 race_final.get("status") == expected_race_status, _dump(race_final))

    if expected_race_status == "PAID":
        race_stats_expected = {
            "dbStock": 0, "redisStock": 0, "redisUsers": 1, "orderCount": 1,
            "pendingCount": 0, "paidCount": 1, "closedCount": 0,
        }
        expected_race_coupons = 1
    else:
        race_stats_expected = {
            "dbStock": 1, "redisStock": 1, "redisUsers": 1, "orderCount": 1,
            "pendingCount": 0, "paidCount": 0, "closedCount": 1,
        }
        expected_race_coupons = 0

    race_stats = _wait_stats(api, admin_token, race_activity_id, race_stats_expected, 15,
                             "竞态订单统计收敛")
    runner.check("并发支付+关单后库存、订单计数与终态一致",
                 _matches(race_stats, race_stats_expected), _dump(race_stats))
    runner.check("竞态订单发券结果与终态一致",
                 _coupon_count(_coupons(api, racer_token), race_no) == expected_race_coupons,
                 "期望券数={}".format(expected_race_coupons))

    pay_final = _order_detail(api, payer_token, pay_no)
    runner.check("已支付订单的延迟关单消息不会改变订单状态",
                 pay_final.get("status") == "PAID", _dump(pay_final))

    # ---------- 重复关单幂等与 DLQ 流转 ----------
    if rabbit is not None:
        print("\n-- 重复关单与死信 --")
        before_idempotent_close = _stats(api, admin_token, close_activity_id)
        publish_result = rabbit.publish(
            "seckill.order.close.exchange", "seckill.order.close", {"orderNo": close_no})
        runner.check("RabbitMQ 接受重复关单消息",
                     isinstance(publish_result, dict) and bool(publish_result.get("routed")),
                     _dump(publish_result))
        time.sleep(1.2)
        after_idempotent_close = _stats(api, admin_token, close_activity_id)
        runner.check("重复关单消息不重复回补库存",
                     _matches(after_idempotent_close, {
                         "dbStock": before_idempotent_close.get("dbStock"),
                         "redisStock": before_idempotent_close.get("redisStock"),
                         "closedCount": before_idempotent_close.get("closedCount"),
                         "orderCount": before_idempotent_close.get("orderCount"),
                     }), _dump(after_idempotent_close))

        dlq_before = (rabbit.get("/api/queues/%2F/seckill.order.dlx.queue")
                      .get("messages_ready") or 0)
        bad_message = rabbit.publish(
            "seckill.order.close.exchange", "seckill.order.close", {"orderNo": ""})
        runner.check("RabbitMQ 接受非法关单消息用于死信验证",
                     isinstance(bad_message, dict) and bool(bad_message.get("routed")),
                     _dump(bad_message))

        def _dlq_increased():
            queue = rabbit.get("/api/queues/%2F/seckill.order.dlx.queue")
            if (queue.get("messages_ready") or 0) >= dlq_before + 1:
                return queue
            return None

        dlq_after = _wait_until(
            "非法关单消息被 NACK 并进入死信队列", _dlq_increased, timeout=15, interval=0.5,
            on_timeout=lambda: "DLQ 消息数未增加，before={}".format(dlq_before))
        runner.check("非法关单消息进入统一死信队列（DLQ 增加 1）",
                     (dlq_after.get("messages_ready") or 0) >= dlq_before + 1, _dump(dlq_after))
        runner.check("死信队列无消费者（保留人工/对账处理）",
                     dlq_after.get("consumers", 0) == 0, _dump(dlq_after))

    print("")
    print("全部通过：{} 项检查。".format(runner.passed))
    print("支付订单 = {}，状态 = PAID".format(pay_no))
    print("超时关单订单 = {}，状态 = CLOSED，关单延迟 = {:.1f}s".format(close_no, close_delay))
    print("竞态订单 = {}，最终状态 = {}，最终统计 = {}".format(
        race_no, expected_race_status, _dump(race_stats)))
    if rabbit is not None:
        print("死信队列中保留了本次故意注入的非法关单消息。")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except AcceptanceFailure as exc:
        print("[FAIL] {}".format(exc), file=sys.stderr)
        sys.exit(1)
    except KeyboardInterrupt:
        print("Interrupted", file=sys.stderr)
        sys.exit(130)
