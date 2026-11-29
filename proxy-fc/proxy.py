#!/usr/bin/env python3
"""科文智嘉 · 云端模型服务节点（函数计算 FC 版，仅标准库）。

职责：
  GET  /healthz                  健康检查（免令牌）
  POST /v1/chat/completions      OpenAI 兼容转发，支持 SSE 流式透传

环境变量：
  DASHSCOPE_KEY   上游模型密钥（只存在函数环境变量里，不进安装包）
  PROXY_TOKEN     客户端令牌（App 里带这个）
  UPSTREAM        上游兼容端点
  ALLOW_MODELS    允许的模型名单，逗号分隔
"""

import json
import os
import sys
import time
import urllib.request
import urllib.error
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

UPSTREAM = os.environ.get("UPSTREAM", "https://dashscope.aliyuncs.com/compatible-mode/v1").rstrip("/")
DASHSCOPE_KEY = os.environ.get("DASHSCOPE_KEY", "")
PROXY_TOKEN = os.environ.get("PROXY_TOKEN", "")
ALLOW = [m.strip() for m in os.environ.get("ALLOW_MODELS", "").split(",") if m.strip()]
MAX_BODY = 512 * 1024
UPSTREAM_TIMEOUT = float(os.environ.get("UPSTREAM_TIMEOUT", "110"))

START = time.time()
LOG_LIMIT = None


def log(*parts):
    print(time.strftime("%Y-%m-%d %H:%M:%S"), *parts, flush=True)


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "zhijia-proxy/1.0"

    def log_message(self, fmt, *args):
        pass

    # ---------- 基础输出 ----------
    def _json(self, code, obj):
        raw = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(raw)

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
            "models": ALLOW,
            "uptime_s": int(time.time() - START),
        })

    # ---------- 转发 ----------
    def do_POST(self):
        if self.path.split("?")[0] != "/v1/chat/completions":
            self._json(404, {"error": {"message": "not found"}})
            return

        auth = self.headers.get("Authorization", "")
        if not PROXY_TOKEN or auth.strip() != "Bearer " + PROXY_TOKEN:
            self._json(401, {"error": {"message": "未授权的服务节点令牌", "type": "auth"}})
            return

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
            self._forward_stream(payload)
        else:
            self._forward_json(payload)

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

    def _forward_json(self, payload):
        try:
            with self._open_upstream(payload) as r:
                raw = r.read()
            log("POST", payload.get("model"), "json", len(raw), "B")
            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.send_header("Cache-Control", "no-store")
            self._cors()
            self.end_headers()
            self.wfile.write(raw)
        except Exception as e:
            log("POST", payload.get("model"), "error", type(e).__name__)
            self._upstream_error(e)

    def _forward_stream(self, payload):
        try:
            r = self._open_upstream(payload)
        except Exception as e:
            log("POST", payload.get("model"), "stream-error", type(e).__name__)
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
            log("POST", payload.get("model"), "stream", chunks, "ch", total, "B", int((time.time() - started) * 1000), "ms")
        except (BrokenPipeError, ConnectionResetError):
            log("POST", payload.get("model"), "stream-client-gone")
        except Exception as e:
            log("POST", payload.get("model"), "stream-fail", type(e).__name__)
        finally:
            try:
                r.close()
            except Exception:
                pass


def main():
    missing = [k for k in ("DASHSCOPE_KEY", "PROXY_TOKEN") if not os.environ.get(k)]
    if missing:
        log("missing env:", ",".join(missing))
        sys.exit(2)
    port = int(os.environ.get("PORT", "9000"))
    srv = ThreadingHTTPServer(("0.0.0.0", port), Handler)
    srv.daemon_threads = True
    log("listening on", port, "models:", ",".join(ALLOW))
    srv.serve_forever()


if __name__ == "__main__":
    main()
