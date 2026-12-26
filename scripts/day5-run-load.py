#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Day 5 压测执行器：创建活动、调用 JMeter 非 GUI 模式、汇总 JTL 并核对异步落库结果。

依赖：
  - Python 3 标准库
  - Apache JMeter 5.6.3（默认位于 workspace/.tmp/apache-jmeter-5.6.3）
  - 已通过 scripts/day5-prepare-users.py 生成的 jmeter/users.csv

用法：
  python -X utf8 scripts/day5-run-load.py --threads 100 --loops 45 --label baseline-100
  python -X utf8 scripts/day5-run-load.py --threads 300 --loops 15 --label baseline-300
  python -X utf8 scripts/day5-run-load.py --threads 500 --loops 9 --label baseline-500
  python -X utf8 scripts/day5-run-load.py --threads 500 --loops 9 --stock 100 --label oversell --settle-timeout 120

脚本默认从项目根目录执行；JMeter 默认读取 jmeter/users.csv，CSV 文件含 token，不要提交。
压测基线预算为每条场景 4500 个请求（100×45、300×15、500×9）。
"""

import argparse
import base64
import csv
import json
import math
import os
import shutil
import subprocess
import sys
import threading
import time
from datetime import datetime, timedelta
from pathlib import Path
from urllib import error, request

REPO_ROOT = Path(__file__).resolve().parents[1]
WORKSPACE_ROOT = REPO_ROOT.parent
DEFAULT_JMETER_HOME = WORKSPACE_ROOT / ".tmp" / "apache-jmeter-5.6.3"
DEFAULT_JAVA_HOME = Path(r"D:\Java\Java17")
DEFAULT_CSV = REPO_ROOT / "jmeter" / "users.csv"
DEFAULT_RESULTS_DIR = REPO_ROOT / ".tmp" / "day5"


class LoadError(RuntimeError):
    """压测执行/汇总失败。"""


def _json_request(base_url, method, path, body=None, token=None, timeout=30):
    headers = {"Accept": "application/json"}
    data = None
    if token:
        headers["Authorization"] = "Bearer " + token
    if body is not None:
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        headers["Content-Type"] = "application/json; charset=utf-8"
    req = request.Request(base_url.rstrip("/") + path, data=data, headers=headers, method=method)
    try:
        with request.urlopen(req, timeout=timeout) as resp:
            status = resp.status
            raw = resp.read().decode("utf-8", errors="replace")
    except error.HTTPError as exc:
        status = exc.code
        raw = exc.read().decode("utf-8", errors="replace")
    except error.URLError as exc:
        raise LoadError("无法访问 {}：{}".format(base_url, exc.reason))
    try:
        payload = json.loads(raw) if raw else None
    except json.JSONDecodeError as exc:
        raise LoadError("{} {} 返回非 JSON（HTTP {}）：{}".format(method, path, status, raw[:300])) from exc
    return status, payload, raw


def _require_ok(status, payload, raw, label):
    if status != 200 or not isinstance(payload, dict) or payload.get("code") != 0:
        raise LoadError("{}失败：HTTP {}，响应={}".format(label, status, raw[:500]))
    return payload


def _login(base_url, username, password):
    status, payload, raw = _json_request(
        base_url, "POST", "/api/v1/auth/login",
        body={"username": username, "password": password},
    )
    payload = _require_ok(status, payload, raw, "管理员登录")
    token = (payload.get("data") or {}).get("token")
    if not token:
        raise LoadError("管理员登录响应缺少 token")
    return token


def _create_published_activity(base_url, admin_token, title, stock):
    now = datetime.now().replace(microsecond=0)
    body = {
        "title": title,
        "description": "Day 5 JMeter pressure test activity",
        "startTime": (now - timedelta(seconds=60)).strftime("%Y-%m-%d %H:%M:%S"),
        "endTime": (now + timedelta(hours=2)).strftime("%Y-%m-%d %H:%M:%S"),
        "couponName": "Day5 压测优惠券",
        "faceValue": 10.00,
        "price": 0.01,
        "totalStock": stock,
    }
    status, payload, raw = _json_request(
        base_url, "POST", "/api/v1/admin/activities", body=body, token=admin_token,
    )
    payload = _require_ok(status, payload, raw, "创建压测活动")
    activity_id = (payload.get("data") or {}).get("id")
    if not activity_id:
        raise LoadError("创建活动响应缺少 id：{}".format(payload))
    status, payload, raw = _json_request(
        base_url, "POST", "/api/v1/admin/activities/{}/publish".format(activity_id),
        token=admin_token,
    )
    _require_ok(status, payload, raw, "发布压测活动")
    # 预热活动详情缓存，避免把首次缓存未命中算进并发测试。
    _json_request(base_url, "GET", "/api/v1/activities/{}".format(activity_id), timeout=10)
    return int(activity_id)


def _stats(base_url, admin_token, activity_id):
    status, payload, raw = _json_request(
        base_url, "GET", "/api/v1/admin/activities/{}/stats".format(activity_id),
        token=admin_token, timeout=10,
    )
    payload = _require_ok(status, payload, raw, "读取活动统计")
    return payload.get("data") or {}


def _wait_order_count(base_url, admin_token, activity_id, expected, timeout=45):
    deadline = time.time() + timeout
    last = {}
    while time.time() < deadline:
        last = _stats(base_url, admin_token, activity_id)
        if last.get("orderCount", 0) >= expected:
            return last
        time.sleep(0.25)
    return last


def _wait_settled(base_url, admin_token, activity_id, timeout=120):
    """等待所有已落库订单完成关单或支付（pendingCount 归零），用于最终库存恒等式核对。"""
    deadline = time.time() + timeout
    last = {}
    while time.time() < deadline:
        last = _stats(base_url, admin_token, activity_id)
        if last.get("pendingCount", 1) == 0:
            return last, True
        time.sleep(0.5)
    return last, False


def _actuator_metric(base_url, name, timeout=1.5):
    """读取一个 Actuator 指标；监控失败绝不影响压测主流程。"""
    try:
        status, payload, _ = _json_request(base_url, "GET", "/actuator/metrics/" + name, timeout=timeout)
    except Exception:
        return None
    if status != 200 or not isinstance(payload, dict):
        return None
    measurements = payload.get("measurements") or []
    for measurement in measurements:
        if measurement.get("statistic") in ("VALUE", "ACTIVE_TASKS"):
            return measurement.get("value")
    return measurements[0].get("value") if measurements else None


def _rabbit_queue(base_url, username, password, queue, timeout=1.5):
    """通过 RabbitMQ Management API 查询单个队列深度；失败返回 None。"""
    if not base_url:
        return None
    try:
        credentials = base64.b64encode("{}:{}".format(username, password).encode("utf-8")).decode("ascii")
        req = request.Request(
            base_url.rstrip("/") + "/api/queues/%2F/" + queue,
            headers={"Authorization": "Basic " + credentials, "Accept": "application/json"},
        )
        with request.urlopen(req, timeout=timeout) as resp:
            payload = json.loads(resp.read().decode("utf-8", errors="replace"))
        return {
            "messages": payload.get("messages"),
            "messages_ready": payload.get("messages_ready"),
            "messages_unacknowledged": payload.get("messages_unacknowledged"),
            "consumers": payload.get("consumers"),
        }
    except Exception:
        return None


class ResourceMonitor:
    """压测期间轮询 Actuator 与 RabbitMQ Management API，记录资源峰值。"""

    def __init__(self, base_url, interval, rabbit_url, rabbit_user, rabbit_password, queue):
        self.base_url = base_url
        self.interval = max(0.05, interval)
        self.rabbit_url = rabbit_url
        self.rabbit_user = rabbit_user
        self.rabbit_password = rabbit_password
        self.queue = queue
        self.samples = []
        self._stop = threading.Event()
        self._thread = threading.Thread(target=self._run, name="day5-resource-monitor", daemon=True)
        self._started_at = 0.0

    def start(self):
        self._started_at = time.monotonic()
        self._thread.start()

    def stop(self):
        self._stop.set()
        self._thread.join(timeout=max(3.0, self.interval * 4 + 2.0))

    def _run(self):
        while not self._stop.is_set():
            record = {"t": round(time.monotonic() - self._started_at, 3)}
            for field, metric in (
                ("tomcat_busy", "tomcat.threads.busy"),
                ("tomcat_current", "tomcat.threads.current"),
                ("hikari_active", "hikaricp.connections.active"),
                ("hikari_pending", "hikaricp.connections.pending"),
                ("process_cpu", "process.cpu.usage"),
                ("system_cpu", "system.cpu.usage"),
                ("heap_used_bytes", "jvm.memory.used?tag=area:heap"),
            ):
                record[field] = _actuator_metric(self.base_url, metric)
            queue = _rabbit_queue(self.rabbit_url, self.rabbit_user, self.rabbit_password, self.queue)
            record["order_queue_messages"] = queue.get("messages") if queue else None
            record["order_queue_ready"] = queue.get("messages_ready") if queue else None
            record["order_queue_unacked"] = queue.get("messages_unacknowledged") if queue else None
            record["order_queue_consumers"] = queue.get("consumers") if queue else None
            self.samples.append(record)
            self._stop.wait(self.interval)

    def peaks(self):
        fields = (
            "tomcat_busy", "tomcat_current", "hikari_active", "hikari_pending",
            "process_cpu", "system_cpu", "heap_used_bytes",
            "order_queue_messages", "order_queue_ready", "order_queue_unacked",
        )
        result = {}
        for field in fields:
            values = [sample.get(field) for sample in self.samples if isinstance(sample.get(field), (int, float))]
            if values:
                result[field] = {
                    "max": round(max(values), 3),
                    "avg": round(sum(values) / len(values), 3),
                }
            else:
                result[field] = None
        return result


def _percentile(sorted_values, pct):
    if not sorted_values:
        return None
    index = max(0, math.ceil(pct / 100.0 * len(sorted_values)) - 1)
    return round(sorted_values[index], 3)


def _parse_jtl(jtl_path):
    rows = []
    with jtl_path.open("r", encoding="utf-8", errors="replace", newline="") as handle:
        reader = csv.DictReader(handle)
        for row in reader:
            if not row.get("elapsed"):
                continue
            rows.append(row)
    if not rows:
        raise LoadError("JTL 为空或无法解析：{}".format(jtl_path))
    elapsed = sorted(float(row["elapsed"]) for row in rows)
    success = sum(1 for row in rows if str(row.get("success")).lower() == "true")
    timestamps = [int(row["timeStamp"]) for row in rows]
    finish = max(int(row["timeStamp"]) + int(float(row["elapsed"])) for row in rows)
    span_ms = max(1, finish - min(timestamps))
    duration = span_ms / 1000.0
    failures = {}
    for row in rows:
        if str(row.get("success")).lower() == "true":
            continue
        detail = "responseCode={} | responseMessage={} | failureMessage={}".format(
            row.get("responseCode", ""), row.get("responseMessage", ""), row.get("failureMessage", ""))
        failures[detail] = failures.get(detail, 0) + 1
    failure_breakdown = [
        {"detail": detail, "count": count}
        for detail, count in sorted(failures.items(), key=lambda item: (-item[1], item[0]))
    ]
    return {
        "requests": len(rows),
        "successCount": success,
        "failureCount": len(rows) - success,
        "errorPct": round((len(rows) - success) * 100.0 / len(rows), 3),
        "durationSeconds": round(duration, 3),
        "throughputPerSecond": round(len(rows) / duration, 2),
        "latencyMs": {
            "min": round(elapsed[0], 3),
            "avg": round(sum(elapsed) / len(elapsed), 3),
            "p50": _percentile(elapsed, 50),
            "p90": _percentile(elapsed, 90),
            "p95": _percentile(elapsed, 95),
            "p99": _percentile(elapsed, 99),
            "max": round(elapsed[-1], 3),
        },
        "failureBreakdown": failure_breakdown,
    }


def _count_csv_rows(csv_path):
    with csv_path.open("r", encoding="utf-8", newline="") as handle:
        reader = csv.reader(handle)
        next(reader, None)
        return sum(1 for _ in reader)


def _resolve_java_home(value):
    candidates = []
    if value:
        candidates.append(value)
    candidates.append(str(DEFAULT_JAVA_HOME))
    env_home = os.environ.get("JAVA_HOME")
    if env_home:
        candidates.append(env_home)
    for candidate in candidates:
        java_exe = Path(candidate) / "bin" / ("java.exe" if os.name == "nt" else "java")
        if java_exe.exists():
            return Path(candidate)
    raise LoadError("找不到可用的 JDK，请通过 --java-home 指定 Java 17 安装目录")


def main():
    parser = argparse.ArgumentParser(description="执行 Day 5 JMeter 压测并汇总结果")
    parser.add_argument("--base-url", default="http://127.0.0.1:8080")
    parser.add_argument("--admin-username", default="admin")
    parser.add_argument("--admin-password", default="Admin@123456")
    parser.add_argument("--threads", type=int, default=100)
    parser.add_argument("--loops", type=int, default=15, help="每个线程的循环次数；总请求数 = threads * loops")
    parser.add_argument("--ramp", type=int, default=0, help="线程启动间隔（秒），0 表示同时启动")
    parser.add_argument("--stock", type=int, default=None, help="活动库存，默认等于 threads * loops")
    parser.add_argument("--label", default=None, help="结果标签，默认 t{threads}-l{loops}")
    parser.add_argument("--users-csv", default=str(DEFAULT_CSV))
    parser.add_argument("--jmeter-home", default=str(DEFAULT_JMETER_HOME))
    parser.add_argument("--java-home", default=None)
    parser.add_argument("--results-dir", default=str(DEFAULT_RESULTS_DIR))
    parser.add_argument("--drain-timeout", type=float, default=45.0, help="等待消费落库的超时时间（秒）")
    parser.add_argument("--settle-timeout", type=float, default=0.0,
                        help="落库后等待 pendingCount 归零（订单全部关单/支付）的超时秒数；0 表示不等待")
    parser.add_argument("--monitor-interval", type=float, default=0.25, help="资源采样间隔（秒）")
    parser.add_argument("--rabbit-management-url", default="http://127.0.0.1:15672")
    parser.add_argument("--rabbit-user", default="seckill")
    parser.add_argument("--rabbit-password", default="seckill123")
    parser.add_argument("--order-queue", default="seckill.order.queue")
    parser.add_argument("--no-monitor", action="store_true", help="关闭资源监控采样")
    args = parser.parse_args()
    if args.threads < 1 or args.threads > 5000:
        raise SystemExit("--threads 需在 1..5000 之间")
    if args.loops < 1:
        raise SystemExit("--loops 必须大于 0")
    if args.ramp < 0:
        raise SystemExit("--ramp 不能为负数")

    label = args.label or "t{}-l{}".format(args.threads, args.loops)
    total_requests = args.threads * args.loops
    stock = args.stock if args.stock is not None else total_requests
    if stock < 1:
        raise SystemExit("--stock 必须大于 0")
    csv_path = Path(args.users_csv).resolve()
    if not csv_path.exists():
        raise SystemExit("未找到 {}；请先运行 scripts/day5-prepare-users.py".format(csv_path))
    rows = _count_csv_rows(csv_path)
    if rows < total_requests:
        raise SystemExit("CSV 只有 {} 行数据，少于 threads*loops={}".format(rows, total_requests))
    jmeter_home = Path(args.jmeter_home).resolve()
    jmeter_bat = jmeter_home / "bin" / ("jmeter.bat" if os.name == "nt" else "jmeter")
    if not jmeter_bat.exists():
        raise SystemExit("未找到 JMeter：{}".format(jmeter_bat))
    java_home = _resolve_java_home(args.java_home)
    results_dir = Path(args.results_dir).resolve()
    results_dir.mkdir(parents=True, exist_ok=True)
    jtl_path = results_dir / "{}.jtl".format(label)
    jmeter_log = results_dir / "{}-jmeter.log".format(label)
    summary_path = results_dir / "{}-summary.json".format(label)

    stamp = datetime.now().strftime("%m%d%H%M%S")
    title = "Day5-{}-{}".format(label, stamp)
    started = time.time()
    admin_token = _login(args.base_url, args.admin_username, args.admin_password)
    activity_id = _create_published_activity(args.base_url, admin_token, title, stock)
    print("活动已发布：id={} title={} stock={}；开始 JMeter：threads={} loops={} requests={}".format(
        activity_id, title, stock, args.threads, args.loops, total_requests))
    env = os.environ.copy()
    env["JAVA_HOME"] = str(java_home)
    env["PATH"] = str(java_home / "bin") + os.pathsep + env.get("PATH", "")
    cmd = [
        "cmd", "/c", str(jmeter_bat), "-n",
        "-t", str(REPO_ROOT / "jmeter" / "seckill.jmx"),
        "-l", str(jtl_path),
        "-j", str(jmeter_log),
        "-Jthreads={}".format(args.threads),
        "-Jloops={}".format(args.loops),
        "-Jramp={}".format(args.ramp),
        "-JactivityId={}".format(activity_id),
        "-JusersCsv={}".format(csv_path),
        "-Jhost={}".format(args.base_url.split("://")[-1].split(":")[0]),
        "-Jport={}".format(args.base_url.rsplit(":", 1)[-1].split("/")[0]),
    ]
    monitor = None
    if not args.no_monitor:
        monitor = ResourceMonitor(
            base_url=args.base_url,
            interval=args.monitor_interval,
            rabbit_url=args.rabbit_management_url,
            rabbit_user=args.rabbit_user,
            rabbit_password=args.rabbit_password,
            queue=args.order_queue,
        )
        monitor.start()
    try:
        with jmeter_log.open("w", encoding="utf-8", errors="replace") as log_handle:
            completed = subprocess.run(cmd, cwd=str(REPO_ROOT), env=env, stdout=log_handle, stderr=subprocess.STDOUT)
        if completed.returncode != 0:
            tail = "\n".join(jmeter_log.read_text(encoding="utf-8", errors="replace").splitlines()[-25:])
            raise LoadError("JMeter 退出码 {}：\n{}".format(completed.returncode, tail))
        jtl = _parse_jtl(jtl_path)
        expected_success = min(stock, total_requests)
        # 等待落库时以 JMeter 实际业务成功数为准：HTTP 连接失败时不能继续等 4500 单。
        expected_orders = min(stock, jtl["successCount"])
        stats = _wait_order_count(
            args.base_url, admin_token, activity_id, expected_orders, timeout=args.drain_timeout,
        )
    finally:
        if monitor:
            monitor.stop()

    settled = None
    settled_stats = None
    settle_seconds = None
    if args.settle_timeout > 0:
        settle_started = time.time()
        settled_stats, settled = _wait_settled(
            args.base_url, admin_token, activity_id, timeout=args.settle_timeout,
        )
        settle_seconds = round(time.time() - settle_started, 2)

    samples_path = results_dir / "{}-samples.json".format(label)
    if monitor:
        monitoring = {
            "enabled": True,
            "intervalSeconds": monitor.interval,
            "sampleCount": len(monitor.samples),
            "peaks": monitor.peaks(),
            "samplesPath": str(samples_path),
        }
        samples_path.write_text(json.dumps(monitor.samples, ensure_ascii=False, indent=2), encoding="utf-8")
    else:
        monitoring = {"enabled": False}
    summary = {
        "label": label,
        "runAt": datetime.now().isoformat(timespec="seconds"),
        "baseUrl": args.base_url,
        "activityId": activity_id,
        "title": title,
        "threads": args.threads,
        "loops": args.loops,
        "rampSeconds": args.ramp,
        "stock": stock,
        "plannedRequests": total_requests,
        "expectedSuccess": expected_success,
        "expectedOrders": expected_orders,
        "jmeter": jtl,
        "monitoring": monitoring,
        "activityStats": stats,
        "settleTimeoutSeconds": args.settle_timeout,
        "settled": settled,
        "settleSeconds": settle_seconds,
        "settledStats": settled_stats,
        "statsMatch": {
            "successCountEqualsExpected": jtl["successCount"] == expected_success,
            "orderCountReachedExpected": stats.get("orderCount", 0) >= expected_orders,
            "dbStockConsistent": stats.get("dbStockConsistent"),
            "redisStockConsistent": stats.get("redisStockConsistent"),
        },
        "jtlPath": str(jtl_path),
        "jmeterLogPath": str(jmeter_log),
        "elapsedSeconds": round(time.time() - started, 2),
    }
    summary_path.write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8")
    print("JMeter 实测请求 {}，成功 {}，失败 {}，错误率 {:.3f}%，吞吐 {:.2f} req/s，耗时 {:.3f}s".format(
        jtl["requests"], jtl["successCount"], jtl["failureCount"], jtl["errorPct"],
        jtl["throughputPerSecond"], jtl["durationSeconds"]))
    print("延迟(ms)：avg={} p50={} p95={} p99={} max={}".format(
        jtl["latencyMs"]["avg"], jtl["latencyMs"]["p50"], jtl["latencyMs"]["p95"],
        jtl["latencyMs"]["p99"], jtl["latencyMs"]["max"]))
    print("活动统计：orderCount={} dbStock={} redisStock={} redisUsers={} statsMatch={}".format(
        stats.get("orderCount"), stats.get("dbStock"), stats.get("redisStock"),
        stats.get("redisUsers"), summary["statsMatch"]))
    if settled is not None:
        print("结算核对（{}s）：settled={} orderCount={} pending={} closed={} paid={} dbStock={} redisStock={} dbStockConsistent={} redisStockConsistent={}".format(
            args.settle_timeout, settled, settled_stats.get("orderCount"), settled_stats.get("pendingCount"),
            settled_stats.get("closedCount"), settled_stats.get("paidCount"), settled_stats.get("dbStock"),
            settled_stats.get("redisStock"), settled_stats.get("dbStockConsistent"),
            settled_stats.get("redisStockConsistent")))
    if monitor:
        peaks = monitoring["peaks"]
        def peak(field):
            value = peaks.get(field)
            return value["max"] if isinstance(value, dict) else None
        heap_mb = peak("heap_used_bytes")
        print("资源峰值：Tomcat busy={} current={}，Hikari active={} pending={}，系统CPU={}，堆={}MB，订单队列消息={}".format(
            peak("tomcat_busy"), peak("tomcat_current"), peak("hikari_active"), peak("hikari_pending"),
            peak("system_cpu"), round(heap_mb / 1048576, 1) if heap_mb else None,
            peak("order_queue_messages")))
        print("资源采样：{} 条，文件 {}".format(monitoring["sampleCount"], samples_path.resolve()))
    print("结果 JSON：{}".format(summary_path.resolve()))


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        sys.exit(130)
    except LoadError as exc:
        print("ERROR: {}".format(exc), file=sys.stderr)
        sys.exit(1)
