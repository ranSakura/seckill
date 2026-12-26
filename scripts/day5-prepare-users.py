#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Day 5 压测数据准备：批量注册用户并登录，生成 JMeter CSV 数据文件。

CSV 列为 username,userId,token，供 jmeter/seckill.jmx 的 CSV Data Set Config 使用。
脚本只依赖 Python 3 标准库，默认面向本地测试环境。

用法：
  python -X utf8 scripts/day5-prepare-users.py --users 1500
  python -X utf8 scripts/day5-prepare-users.py --base-url http://127.0.0.1:8080 \\
      --users 1500 --concurrency 24 --csv jmeter/users.csv
"""

import argparse
import csv
import json
import sys
import time
from concurrent.futures import ThreadPoolExecutor, as_completed
from datetime import datetime
from pathlib import Path
from urllib import error, request

REPO_ROOT = Path(__file__).resolve().parents[1]
DEFAULT_CSV = REPO_ROOT / "jmeter" / "users.csv"
DEFAULT_META = REPO_ROOT / ".tmp" / "day5" / "users-meta.json"
PASSWORD = "Passw0rd!"


class PrepareError(RuntimeError):
    """压测数据准备失败。"""


def _post_json(base_url, path, body, timeout=30):
    data = json.dumps(body, ensure_ascii=False).encode("utf-8")
    req = request.Request(
        base_url.rstrip("/") + path,
        data=data,
        headers={"Content-Type": "application/json; charset=utf-8", "Accept": "application/json"},
        method="POST",
    )
    try:
        with request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
            status = resp.status
    except error.HTTPError as exc:
        raw = exc.read().decode("utf-8", errors="replace")
        status = exc.code
    except error.URLError as exc:
        raise PrepareError("无法访问 {}：{}".format(base_url, exc.reason))
    try:
        payload = json.loads(raw)
    except json.JSONDecodeError as exc:
        raise PrepareError("响应不是 JSON（HTTP {}）：{}".format(status, raw[:300])) from exc
    if status != 200 or not isinstance(payload, dict) or payload.get("code") != 0:
        raise PrepareError("POST {} 失败：HTTP {}，响应={}".format(path, status, raw[:500]))
    return payload


def _prepare_one(base_url, username, password):
    _post_json(base_url, "/api/v1/auth/register", {"username": username, "password": password})
    payload = _post_json(base_url, "/api/v1/auth/login", {"username": username, "password": password})
    data = payload.get("data") or {}
    token = data.get("token")
    user_id = data.get("userId")
    if not token or not user_id:
        raise PrepareError("用户 {} 登录响应缺少 token/userId：{}".format(username, payload))
    return username, user_id, token


def main():
    parser = argparse.ArgumentParser(description="批量准备 Day 5 压测用户与 token CSV")
    parser.add_argument("--base-url", default="http://127.0.0.1:8080")
    parser.add_argument("--users", type=int, default=1500, help="用户总数，需不超过 10000")
    parser.add_argument("--concurrency", type=int, default=24, help="注册/登录并发线程数")
    parser.add_argument("--prefix", default="d5")
    parser.add_argument("--password", default=PASSWORD)
    parser.add_argument("--csv", dest="csv_path", default=str(DEFAULT_CSV))
    parser.add_argument("--meta", dest="meta_path", default=str(DEFAULT_META))
    args = parser.parse_args()
    if args.users < 1 or args.users > 10000:
        raise SystemExit("--users 需在 1..10000 之间")
    if args.concurrency < 1 or args.concurrency > 128:
        raise SystemExit("--concurrency 需在 1..128 之间")

    stamp = datetime.now().strftime("%m%d%H%M%S")
    names = ["{}{}{:04d}".format(args.prefix, stamp, i) for i in range(1, args.users + 1)]
    if any(len(name) > 20 or len(name) < 4 for name in names):
        raise SystemExit("生成的用户名长度需在 4..20 之间，请调整 --prefix")
    if len(set(names)) != len(names):
        raise SystemExit("用户名生成重复，请重试")

    csv_path = Path(args.csv_path)
    meta_path = Path(args.meta_path)
    csv_path.parent.mkdir(parents=True, exist_ok=True)
    meta_path.parent.mkdir(parents=True, exist_ok=True)

    print("准备 {} 个用户，并发 {}，目标 {}".format(args.users, args.concurrency, args.base_url))
    started = time.time()
    results = [None] * args.users
    completed = 0
    error_msg = None
    with ThreadPoolExecutor(max_workers=args.concurrency) as pool:
        futures = {
            pool.submit(_prepare_one, args.base_url, names[i], args.password): i
            for i in range(args.users)
        }
        for future in as_completed(futures):
            idx = futures[future]
            try:
                results[idx] = future.result()
            except Exception as exc:  # noqa: BLE001 - 汇总展示原始错误
                error_msg = "用户 {} 准备失败：{}".format(names[idx], exc)
                for pending in futures:
                    pending.cancel()
                break
            completed += 1
            if completed % 200 == 0 or completed == args.users:
                print("已完成 {}/{}，耗时 {:.1f}s".format(completed, args.users, time.time() - started))
    if error_msg:
        raise SystemExit(error_msg)
    if any(item is None for item in results):
        raise SystemExit("存在未完成的用户准备任务")

    with csv_path.open("w", encoding="utf-8", newline="") as handle:
        writer = csv.writer(handle)
        writer.writerow(["username", "userId", "token"])
        writer.writerows(results)
    meta = {
        "generatedAt": datetime.now().isoformat(timespec="seconds"),
        "baseUrl": args.base_url,
        "users": args.users,
        "csvPath": str(csv_path.resolve()),
        "prefix": args.prefix,
        "stamp": stamp,
    }
    meta_path.write_text(json.dumps(meta, ensure_ascii=False, indent=2), encoding="utf-8")
    print("CSV 写入 {}（{} 条，含表头）".format(csv_path.resolve(), args.users + 1))
    print("元数据写入 {}".format(meta_path.resolve()))
    print("耗时 {:.1f}s".format(time.time() - started))
    print("注意：CSV 含 JWT，仅保存在本地，已通过 .gitignore 排除，请勿提交。")


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        sys.exit(130)
