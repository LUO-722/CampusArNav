#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""loadtest_proxy.py —— 智嘉服务节点（proxy-fc/proxy.py）的并发容量压测脚本。

只依赖 Python 3 标准库，不需要装任何东西。

用法：
    python tools/loadtest_proxy.py --url https://zhijia-proxy-xxx.cn-shanghai.fcapp.run/v1 \\
        --token <App 里那个 40 位令牌> --group student --concurrency 10 --seconds 20

测什么：
    * 闭环压测：固定并发数，worker 一直发请求直到时间到，观察服务端在 429 之前能接住多少；
    * 默认用「不在白名单里的模型名」，请求会在模型校验处直接 400 返回——不消耗上游
      DashScope 额度，但服务端仍然会计入限流窗口（鉴权 → 限流 → 占并发槽 → 模型校验
      的顺序），所以 429 主要来自每分钟配额，而不是并发槽；
    * 要压「真正的并发容量」，请在本地实例上把 RATE_LIMIT=0（或调大 GROUP_LIMITS）
      再跑；线上节点建议只在低峰期、用真实模型小并发验证。

说明：
    * 令牌不会打印，也不会写进输出文件；
    * --dry-run 只发 1 次请求验证连通（状态码 401/400/429 都算「连通」，只有连不上才算失败）。

退出码：
    0  压测完成（或 --dry-run 连通）
    1  参数错误
    2  --dry-run 或压测期间连不上目标（没有任何 HTTP 响应）
"""

import argparse
import collections
import http.client
import json
import ssl
import sys
import threading
import time
import urllib.parse


def percentile(values, ratio):
    """线性插值百分位；values 需已升序。"""
    if not values:
        return None
    if len(values) == 1:
        return values[0]
    pos = (len(values) - 1) * ratio
    low = int(pos)
    high = min(low + 1, len(values) - 1)
    if low == high:
        return values[low]
    return values[low] + (values[high] - values[low]) * (pos - low)


def parse_target(url):
    """把 --url 解析成 (scheme, host, port, path)。允许只写到 /v1。"""
    parts = urllib.parse.urlsplit(url.strip())
    if parts.scheme not in ("http", "https"):
        raise ValueError("--url 必须以 http:// 或 https:// 开头")
    if not parts.hostname:
        raise ValueError("--url 里没有主机名")
    scheme = parts.scheme
    host = parts.hostname
    port = parts.port or (443 if scheme == "https" else 80)
    path = parts.path or ""
    if not path or path == "/":
        path = "/v1/chat/completions"
    elif path.rstrip("/").endswith("/v1"):
        path = path.rstrip("/") + "/chat/completions"
    elif path.rstrip("/").endswith("/v1/chat/completions"):
        path = path.rstrip("/")
    else:
        # 例如用户直接给了完整 POST 路径的根，按原样用。
        path = path if path.startswith("/") else "/" + path
    return scheme, host, port, path


class Endpoint:
    """一条可复用的 HTTP 连接；出错时丢弃，下次请求重建。"""

    def __init__(self, scheme, host, port, timeout, insecure=False):
        self.scheme = scheme
        self.host = host
        self.port = port
        self.timeout = timeout
        if scheme == "https":
            if insecure:
                self.context = ssl._create_unverified_context()
            else:
                self.context = ssl.create_default_context()
        else:
            self.context = None
        self.conn = None

    def _new(self):
        if self.scheme == "https":
            return http.client.HTTPSConnection(
                self.host, self.port, timeout=self.timeout, context=self.context)
        return http.client.HTTPConnection(self.host, self.port, timeout=self.timeout)

    def close(self):
        if self.conn is not None:
            try:
                self.conn.close()
            except Exception:
                pass
            self.conn = None

    def post(self, path, body, headers):
        """返回 (status, retry_after, body_text)；网络异常向上抛。"""
        if self.conn is None:
            self.conn = self._new()
        try:
            self.conn.request("POST", path, body=body, headers=headers)
            resp = self.conn.getresponse()
            raw = resp.read()
            return resp.status, resp.getheader("Retry-After"), raw.decode("utf-8", "replace")
        except Exception:
            self.close()
            raise


def build_headers(token):
    headers = {
        "Content-Type": "application/json",
        "Accept": "application/json",
        "Connection": "keep-alive",
        "User-Agent": "zhijia-loadtest/1.0",
    }
    if token:
        headers["Authorization"] = "Bearer " + token
    return headers


def one_request(endpoint, path, headers, payload_bytes, timeout):
    started = time.monotonic()
    try:
        status, retry_after, text = endpoint.post(path, payload_bytes, headers)
        return {
            "status": status,
            "retry_after": retry_after,
            "latency_ms": (time.monotonic() - started) * 1000.0,
            "error": None,
            "body": text,
        }
    except Exception as e:
        return {
            "status": None,
            "retry_after": None,
            "latency_ms": (time.monotonic() - started) * 1000.0,
            "error": type(e).__name__ + ": " + str(e)[:120],
            "body": "",
        }


def fmt_pct(part, total):
    if total <= 0:
        return "0.0%"
    return "%.1f%%" % (100.0 * part / total)


def dump_summary(records, wall_seconds, warm_ms=None, model="", group="", dry=False):
    """打印汇总。records 里每条是一次请求。"""
    total = len(records)
    ok = sum(1 for r in records if r["status"] is not None and 200 <= r["status"] < 300)
    limited = sum(1 for r in records if r["status"] == 429)
    auth = sum(1 for r in records if r["status"] == 401)
    bad_request = sum(1 for r in records if r["status"] == 400)
    errors = sum(1 for r in records if r["status"] is None)
    others = total - ok - limited - auth - bad_request - errors

    latencies = sorted(r["latency_ms"] for r in records if r["status"] is not None)
    first_429 = None
    for r in records:
        if r["status"] == 429:
            first_429 = r["t"]
            break

    # 429 细分：proxy.py 里 Retry-After=5 是单 IP 每分钟配额，3 是并发忙/组配额。
    limited_ip = sum(1 for r in records if r["status"] == 429 and (r["retry_after"] or "") == "5")
    limited_busy = limited - limited_ip

    print("")
    print("=" * 56)
    print("压测结果")
    print("=" * 56)
    print("请求路径   : %s" % ("（--dry-run，单次）" if dry else "POST /v1/chat/completions"))
    print("分组       : %s" % (group or "（未指定，按令牌服务端分组）"))
    print("测试模型   : %s" % (model or "-"))
    if not dry:
        print("实际时长   : %.1f s" % wall_seconds)
        print("总请求数   : %d（%.1f RPS）" % (total, total / wall_seconds if wall_seconds > 0 else 0))
        print("成功 2xx   : %d（%s）" % (ok, fmt_pct(ok, total)))
        print("429 限流   : %d（%s）%s" % (
            limited, fmt_pct(limited, total),
            "，首条出现在 %.1f s" % first_429 if first_429 is not None else ""))
        if limited:
            print("            其中 Retry-After=5（单 IP 配额）%d / 其它（并发忙或组配额）%d"
                  % (limited_ip, limited_busy))
        print("401 鉴权   : %d（%s）%s" % (
            auth, fmt_pct(auth, total),
            "（令牌不对：检查 --token 与 App 里保存的是否一致）" if auth else ""))
        print("400 请求   : %d（%s）%s" % (
            bad_request, fmt_pct(bad_request, total),
            "（默认测试模型不在白名单，属于预期）" if bad_request else ""))
        if others:
            print("其它状态   : %d（%s）" % (others, fmt_pct(others, total)))
        print("连接异常   : %d（%s）" % (errors, fmt_pct(errors, total)))
        if errors:
            kinds = collections.Counter(
                (r["error"] or "?").split(":")[0] for r in records if r["status"] is None)
            print("            异常类型：%s" % "，".join(
                "%s ×%d" % (k, v) for k, v in kinds.most_common(3)))
        if latencies:
            print("延迟(ms)   : p50 %.0f  p90 %.0f  p95 %.0f  p99 %.0f  max %.0f"
                  "（只统计拿到 HTTP 响应的）"
                  % (percentile(latencies, 0.50), percentile(latencies, 0.90),
                     percentile(latencies, 0.95), percentile(latencies, 0.99),
                     latencies[-1]))
    else:
        r = records[0] if records else None
        if r is None:
            print("没有发出请求")
        elif r["status"] is None:
            print("[bad] 连不上：%s" % r["error"])
        else:
            print("[ok] 连通：HTTP %d，耗时 %.0f ms" % (r["status"], r["latency_ms"]))
            snippet = " ".join(r["body"].split())[:160]
            if snippet:
                print("     响应片段：%s" % snippet)
            hint = {
                200: "服务节点、令牌、白名单都正常（真实模型会消耗额度）",
                400: "能连上且已通过鉴权；400 多是「模型不在白名单」——这正是只测鉴权/限流的默认用法",
                401: "能连上，但令牌不对（--token 与 App 里保存的是否一致）",
                429: "能连上，但已被限流（配额已满，脚本本身能正常压测）",
            }.get(r["status"], "能连上，状态码 %d，按服务端日志排查" % r["status"])
            print("     判读：%s" % hint)

    if warm_ms is not None:
        print("")
        print("冷启动对比")
        print("  预热请求耗时 : %.0f ms" % warm_ms)
        if latencies:
            print("  正式阶段 p50 : %.0f ms  p95 : %.0f ms"
                  % (percentile(latencies, 0.50), percentile(latencies, 0.95)))
            print("  差值         : 首请求比 p50 %s %.0f ms（FC 冷启动的一般量级）"
                  % ("多" if warm_ms >= percentile(latencies, 0.50) else "少",
                     abs(warm_ms - percentile(latencies, 0.50))))

    print("")
    print("提示：默认模型不在白名单时请求不走上游、不烧额度，但服务端仍会把它算进")
    print("      限流窗口，所以 429 主要来自「每分钟配额」而不是并发槽。要压纯并发，")
    print("      请在本地实例上设 RATE_LIMIT=0（或把 GROUP_LIMITS 调大）再跑。")
    print("")


def main(argv=None):
    parser = argparse.ArgumentParser(
        description="智嘉服务节点并发压测（只用标准库）",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog="示例：python tools/loadtest_proxy.py --url https://zhijia-proxy-xxx.fcapp.run/v1 "
               "--token $env:PROXY_TOKEN --group student --concurrency 10 --seconds 20",
    )
    parser.add_argument("--url", required=True, help="服务节点地址，如 https://zhijia-proxy-xxx.fcapp.run/v1")
    parser.add_argument("--token", default="", help="App 里保存的访问令牌（不会打印）")
    parser.add_argument("--group", default="", help="令牌所属分组（只用于标注；真正的分组由令牌决定）")
    parser.add_argument("--concurrency", type=int, default=10, help="并发数，默认 10（上限 200）")
    parser.add_argument("--seconds", type=float, default=20.0, help="压测时长秒数，默认 20")
    parser.add_argument("--model", default="loadtest-not-whitelisted",
                        help="请求里的模型名，默认一个不在白名单的名字（只测鉴权/限流，不烧额度）")
    parser.add_argument("--timeout", type=float, default=15.0, help="单请求超时秒数，默认 15")
    parser.add_argument("--warm", action="store_true",
                        help="先发 1 次预热请求（观察冷启动），再开始压测；结束时对比两者耗时")
    parser.add_argument("--dry-run", action="store_true", help="只发 1 次请求验证连通，然后退出")
    parser.add_argument("--insecure", action="store_true", help="跳过 HTTPS 证书校验（自签证书自测用）")
    args = parser.parse_args(argv)

    if args.concurrency < 1:
        print("--concurrency 至少为 1")
        return 1
    if args.concurrency > 200:
        print("[warn] --concurrency 超过 200，已按 200 处理（本机也开不了更多线程）")
        args.concurrency = 200
    if args.seconds <= 0 and not args.dry_run:
        print("--seconds 必须大于 0")
        return 1

    try:
        scheme, host, port, path = parse_target(args.url)
    except ValueError as e:
        print("--url 解析失败：%s" % e)
        return 1

    print("目标：%s://%s:%d%s" % (scheme, host, port, path))
    print("分组：%s    并发：%d    时长：%.0fs    模型：%s"
          % (args.group or "-", args.concurrency, args.seconds, args.model))
    if args.token:
        print("令牌：已提供（长度 %d，回显已关闭）" % len(args.token))
    else:
        print("[warn] 没提供 --token：请求会得到 401，只能验证鉴权拒绝；容量测试请带上令牌")

    headers = build_headers(args.token)
    payload = {
        "model": args.model,
        "messages": [{"role": "user", "content": "loadtest"}],
        "max_tokens": 8,
        "stream": False,
    }
    payload_bytes = json.dumps(payload, ensure_ascii=False).encode("utf-8")

    endpoint = Endpoint(scheme, host, port, args.timeout, insecure=args.insecure)
    try:
        # ---- dry-run ----
        if args.dry_run:
            r = one_request(endpoint, path, headers, payload_bytes, args.timeout)
            r["t"] = 0.0
            dump_summary([r], 0.0, model=args.model, group=args.group, dry=True)
            return 0 if r["status"] is not None else 2

        # ---- 可选：预热，看冷启动 ----
        warm_ms = None
        if args.warm:
            print("先发 1 次预热请求（这 1 次不计入下面的统计）…")
            r = one_request(endpoint, path, headers, payload_bytes, args.timeout)
            if r["status"] is None:
                print("[warn] 预热请求失败：%s（继续压测）" % r["error"])
            else:
                warm_ms = r["latency_ms"]
                print("预热请求：HTTP %d，%.0f ms" % (r["status"], warm_ms))

        # ---- 正式压测 ----
        records = []
        lock = threading.Lock()
        stop_at = time.monotonic() + args.seconds
        t_start = time.monotonic()

        def worker():
            endpoint = Endpoint(scheme, host, port, args.timeout, insecure=args.insecure)
            try:
                while time.monotonic() < stop_at:
                    r = one_request(endpoint, path, headers, payload_bytes, args.timeout)
                    r["t"] = time.monotonic() - t_start
                    with lock:
                        records.append(r)
            finally:
                endpoint.close()

        threads = [threading.Thread(target=worker, daemon=True) for _ in range(args.concurrency)]
        for th in threads:
            th.start()

        # 进度：每 2 秒报一行（已发 / 2xx / 429），不刷屏
        next_report = t_start + 2.0
        try:
            while any(th.is_alive() for th in threads):
                time.sleep(0.2)
                now = time.monotonic()
                if now < next_report:
                    continue
                next_report += 2.0
                with lock:
                    n = len(records)
                    ok = sum(1 for r in records
                             if r["status"] is not None and 200 <= r["status"] < 300)
                    lim = sum(1 for r in records if r["status"] == 429)
                print("  %4.1fs  已发 %d 条（2xx %d / 429 %d）"
                      % (now - t_start, n, ok, lim), flush=True)
        except KeyboardInterrupt:
            print("\n[warn] 手动中断，输出已收到的部分结果")

        for th in threads:
            th.join(timeout=args.timeout + 2)

        wall_seconds = time.monotonic() - t_start
        dump_summary(records, wall_seconds, warm_ms=warm_ms,
                     model=args.model, group=args.group)
        if not records or all(r["status"] is None for r in records):
            print("[bad] 没有任何成功的 HTTP 响应：先确认地址/网络/证书，或加 --insecure 试试")
            return 2
        return 0
    finally:
        endpoint.close()


if __name__ == "__main__":
    sys.exit(main())