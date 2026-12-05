#!/usr/bin/env python3
"""科文智嘉 · 云端模型服务节点（函数计算 FC 版，仅标准库）。

职责：
  GET  /healthz                  健康检查（免令牌）
  POST /v1/chat/completions      OpenAI 兼容转发，支持 SSE 流式透传

环境变量：
  DASHSCOPE_KEY    上游模型密钥（只存在函数环境变量里，不进安装包）
  PROXY_TOKENS     分组令牌，格式 "teacher:tok1,student:tok2,demo:tok3"
                   （兼容旧的单一 PROXY_TOKEN，会被当作 default 组）
  GROUP_LIMITS     分组限流 JSON，可选；默认 teacher 120/20、student 60/10、demo 20/5
  ALLOW_MODELS     允许的模型名单，逗号分隔
  UPSTREAM         上游兼容端点
  MAX_CONCURRENT   单实例同时处理请求数上限（默认 30）
  QUEUE_WAIT       并发满时最多等多久（秒，默认 2）
  RATE_LIMIT       总开关，设为 0 可关闭限流（默认开启）
"""

import json
import os
import sys
import time
import threading
import urllib.request
import urllib.error
from collections import deque, defaultdict
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

UPSTREAM = os.environ.get("UPSTREAM", "https://dashscope.aliyuncs.com/compatible-mode/v1").rstrip("/")
DASHSCOPE_KEY = os.environ.get("DASHSCOPE_KEY", "")
ALLOW = [m.strip() for m in os.environ.get("ALLOW_MODELS", "").split(",") if m.strip()]
MAX_BODY = 512 * 1024
UPSTREAM_TIMEOUT = float(os.environ.get("UPSTREAM_TIMEOUT", "110"))
MAX_CONCURRENT = int(os.environ.get("MAX_CONCURRENT", "30"))
QUEUE_WAIT = float(os.environ.get("QUEUE_WAIT", "2"))
RATE_LIMIT = os.environ.get("RATE_LIMIT", "1") not in ("0", "false", "off")

DEFAULT_LIMITS = {
    "teacher": {"perMin": 120, "perIpMin": 20},
    "student": {"perMin": 60, "perIpMin": 10},
    "demo": {"perMin": 20, "perIpMin": 5},
    "default": {"perMin": 60, "perIpMin": 10},
}


def parse_tokens():
    """解析 PROXY_TOKENS → {group: token}；兼容单一 PROXY_TOKEN。"""
    raw = os.environ.get("PROXY_TOKENS", "").strip()
    tokens = {}
    if raw:
        for item in raw.split(","):
            item = item.strip()
            if not item:
                continue
            if ":" in item:
                group, tok = item.split(":", 1)
                group, tok = group.strip(), tok.strip()
            else:
                group, tok = "default", item
            if tok:
                tokens[group] = tok
    single = os.environ.get("PROXY_TOKEN", "").strip()
    if single and single not in tokens.values():
        tokens.setdefault("default", single)
    return tokens


def parse_limits(tokens):
    limits = dict(DEFAULT_LIMITS)
    raw = os.environ.get("GROUP_LIMITS", "").strip()
    if raw:
        try:
            obj = json.loads(raw)
            for group, conf in obj.items():
                if isinstance(conf, dict):
                    limits[group] = {
                        "perMin": int(conf.get("perMin", 60)),
                        "perIpMin": int(conf.get("perIpMin", 10)),
                    }
        except Exception as e:
            log("GroupLimits 解析失败，使用默认值:", type(e).__name__)
    for group in tokens:
        limits.setdefault(group, dict(DEFAULT_LIMITS["default"]))
    return limits


TOKENS = parse_tokens()
LIMITS = parse_limits(TOKENS)
TOKEN_TO_GROUP = {tok: group for group, tok in TOKENS.items()}

# 滑动窗口限流：按组、按 (组, IP)
_lock = threading.Lock()
_group_hits = defaultdict(deque)
_ip_hits = defaultdict(deque)
_slots = threading.BoundedSemaphore(MAX_CONCURRENT)

START = time.time()


def log(*parts):
    print(time.strftime("%Y-%m-%d %H:%M:%S"), *parts, flush=True)


def _allow(deque_map, key, limit, now):
    """滑动 60 秒窗口；返回是否放行。"""
    q = deque_map[key]
    cutoff = now - 60.0
    while q and q[0] < cutoff:
        q.popleft()
    if len(q) >= limit:
        return False
    q.append(now)
    # 防止长时间运行后 key 过多：空队列定期清理
    if len(deque_map) > 4096:
        for k in [k for k, v in deque_map.items() if not v]:
            deque_map.pop(k, None)
    return True


def rate_check(group, ip):
    if not RATE_LIMIT:
        return True, 0
    conf = LIMITS.get(group, DEFAULT_LIMITS["default"])
    now = time.time()
    with _lock:
        if not _allow(_group_hits, group, conf["perMin"], now):
            return False, 3
        if not _allow(_ip_hits, (group, ip), conf["perIpMin"], now):
            return False, 5
    return True, 0


def client_ip(handler):
    fwd = handler.headers.get("X-Forwarded-For", "")
    if fwd:
        return fwd.split(",")[0].strip()
    return handler.client_address[0]


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "zhijia-proxy/2.0"

    def log_message(self, fmt, *args):
        pass

    # ---------- 基础输出 ----------
    def _json(self, code, obj, extra_headers=None):
        raw = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Cache-Control", "no-store")
        if extra_headers:
            for k, v in extra_headers.items():
                self.send_header(k, v)
        self._cors()
        self.end_headers()
        self.wfile.write(raw)

    def _busy(self, retry_after):
        self._json(
            429,
            {"error": {"message": "现在问的人有点多，稍等几秒再试", "type": "busy"}},
            {"Retry-After": str(retry_after)},
        )

    def _cors(self):
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Headers", "Authorization, Content-Type")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")

    def do_OPTIONS(self):
        self.send_response(204)
        self._cors()
        self.send_header("Content-Length", "0")
        self.end_headers()

    # ---------- 健康检查 ----------
    def do_GET(self):
        if self.path.split("?")[0] != "/healthz":
            self._json(404, {"error": {"message": "not found"}})
            return
        self._json(200, {
            "ok": True,
            "service": "zhijia-proxy",
            "version": 2,
            "models": ALLOW,
            "groups": sorted(TOKENS.keys()),
            "max_concurrent": MAX_CONCURRENT,
            "rate_limit": RATE_LIMIT,
            "uptime_s": int(time.time() - START),
        })

    # ---------- 转发 ----------
    def do_POST(self):
        if self.path.split("?")[0] != "/v1/chat/completions":
            self._json(404, {"error": {"message": "not found"}})
            return

        auth = self.headers.get("Authorization", "").strip()
        token = auth[7:].strip() if auth.startswith("Bearer ") else ""
        group = TOKEN_TO_GROUP.get(token)
        if not group:
            self._json(401, {"error": {"message": "未授权的服务节点令牌", "type": "auth"}})
            return

        ip = client_ip(self)
        ok, retry = rate_check(group, ip)
        if not ok:
            log("POST", group, ip, "rate-limited")
            self._busy(retry)
            return

        if not _slots.acquire(timeout=QUEUE_WAIT):
            log("POST", group, ip, "busy")
            self._busy(3)
            return

        try:
            self._handle(group, ip)
        finally:
            _slots.release()

    def _handle(self, group, ip):
        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            length = 0
        if length <= 0 or length > MAX_BODY:
            self._json(400, {"error": {"message": "请求体为空或过大", "type": "invalid_request"}})
            return
        try:
            payload = json.loads(self.rfile.read(length).decode("utf-8"))
        except Exception:
            self._json(400, {"error": {"message": "请求体不是合法 JSON", "type": "invalid_request"}})
            return

        model = str(payload.get("model", ""))
        if ALLOW and model not in ALLOW:
            self._json(400, {"error": {"message": "模型不在服务端白名单内：" + model, "type": "invalid_request"}})
            return

        stream = bool(payload.get("stream"))
        if stream:
            self._forward_stream(payload, group)
        else:
            self._forward_json(payload, group)

    def _upstream_headers(self):
        return {
            "Content-Type": "application/json",
            "Authorization": "Bearer " + DASHSCOPE_KEY,
            "Accept-Encoding": "identity",
        }

    def _open_upstream(self, payload):
        req = urllib.request.Request(
            UPSTREAM + "/chat/completions",
            data=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
            headers=self._upstream_headers(),
            method="POST",
        )
        return urllib.request.urlopen(req, timeout=UPSTREAM_TIMEOUT)

    def _upstream_error(self, e):
        body = ""
        code = 502
        try:
            if isinstance(e, urllib.error.HTTPError):
                code = 502
                body = e.read().decode("utf-8", "replace")
            else:
                body = str(e)
        except Exception:
            body = str(e)
        try:
            msg = json.loads(body).get("error", {}).get("message", body)
        except Exception:
            msg = body
        self._json(code, {"error": {"message": "上游模型服务出错：" + str(msg)[:300], "type": "upstream"}})

    def _forward_json(self, payload, group):
        try:
            with self._open_upstream(payload) as r:
                raw = r.read()
            log("POST", group, payload.get("model"), "json", len(raw), "B")
            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.send_header("Cache-Control", "no-store")
            self._cors()
            self.end_headers()
            self.wfile.write(raw)
        except Exception as e:
            log("POST", group, payload.get("model"), "error", type(e).__name__)
            self._upstream_error(e)

    def _forward_stream(self, payload, group):
        try:
            r = self._open_upstream(payload)
        except Exception as e:
            log("POST", group, payload.get("model"), "stream-error", type(e).__name__)
            self._upstream_error(e)
            return

        try:
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream; charset=utf-8")
            self.send_header("Cache-Control", "no-cache, no-store")
            self.send_header("Connection", "keep-alive")
            self.send_header("X-Accel-Buffering", "no")
            self._cors()
            self.send_header("Transfer-Encoding", "chunked")
            self.end_headers()

            started = time.time()
            chunks = 0
            total = 0
            while True:
                line = r.readline()
                if not line:
                    break
                chunks += 1
                total += len(line)
                self.wfile.write(b"%X\r\n" % len(line))
                self.wfile.write(line)
                self.wfile.write(b"\r\n")
                self.wfile.flush()
            self.wfile.write(b"0\r\n\r\n")
            self.wfile.flush()
            log("POST", group, payload.get("model"), "stream", chunks, "ch", total, "B",
                int((time.time() - started) * 1000), "ms")
        except (BrokenPipeError, ConnectionResetError):
            log("POST", group, payload.get("model"), "stream-client-gone")
        except Exception as e:
            log("POST", group, payload.get("model"), "stream-fail", type(e).__name__)
        finally:
            try:
                r.close()
            except Exception:
                pass


def main():
    missing = [k for k in ("DASHSCOPE_KEY",) if not os.environ.get(k)]
    if not TOKENS:
        missing.append("PROXY_TOKENS/PROXY_TOKEN")
    if missing:
        log("missing env:", ",".join(missing))
        sys.exit(2)
    port = int(os.environ.get("PORT", "9000"))
    srv = ThreadingHTTPServer(("0.0.0.0", port), Handler)
    srv.daemon_threads = True
    log("listening on", port, "models:", ",".join(ALLOW), "groups:", ",".join(sorted(TOKENS.keys())))
    srv.serve_forever()


if __name__ == "__main__":
    main()
