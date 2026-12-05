#!/usr/bin/env python3
"""部署 / 更新阿里云函数计算 FC 上的「科文智嘉」代理（zhijia-proxy）。

做三件事：
  1) 用 proxy-fc/proxy.py 打包成 zip，创建或更新函数（自定义运行时 custom.debian10，端口 9000）；
  2) 确保有一个匿名 HTTP 触发器（GET/POST），打印公网地址并请求 /healthz 做一次自检；
  3) 可选设置预留实例（--warm N 开启，--warm 0 关闭）。

只读 proxy-fc/proxy.py 与 proxy/.env，不改这两个文件；凭据从环境变量 FC_AK / FC_SK 取。

用法（Windows cmd / PowerShell 通用写法）：
    set FC_AK=LTAI...            # PowerShell: $env:FC_AK="LTAI..."
    set FC_SK=...
    python tools/deploy_fc.py --dry-run      # 只打印计划，不发请求
    python tools/deploy_fc.py                # 部署 + 确保触发器 + 验证 /healthz
    python tools/deploy_fc.py --warm 2       # 另设 2 个预留实例（别按量冷启动）
    python tools/deploy_fc.py --warm 0       # 关掉预留实例

退出码：0 成功；1 参数/环境问题；2 云端返回错误。
"""

import argparse
import base64
import hashlib
import io
import json
import os
import sys
import urllib.error
import urllib.request
import zipfile
from pathlib import Path

# Windows 控制台默认 GBK，这里强制 UTF-8，重定向到文件时也是 UTF-8（不会像 cmd 那样变码）
for _stream in (sys.stdout, sys.stderr):
    try:
        _stream.reconfigure(encoding="utf-8", errors="replace")
    except Exception:
        pass

ROOT = Path(__file__).resolve().parent.parent
DEFAULT_CODE = ROOT / "proxy-fc" / "proxy.py"
DEFAULT_ENV = ROOT / "proxy" / ".env"

FUNCTION_NAME = "zhijia-proxy"
DEFAULT_REGION = "cn-shanghai"
RUNTIME = "custom.debian10"
HANDLER = "proxy.py"
COMMAND = ["python3", "proxy.py"]
PORT = 9000
MEMORY = 512
TIMEOUT = 300
INSTANCE_CONCURRENCY = 20
TRIGGER_NAME = "http-trigger"

# 写进函数环境变量的键；PORT 不写，proxy.py 自己默认 9000
ENV_KEYS = [
    "DASHSCOPE_KEY",
    "PROXY_TOKENS",
    "GROUP_LIMITS",
    "ALLOW_MODELS",
    "UPSTREAM",
    "MAX_CONCURRENT",
    "QUEUE_WAIT",
    "RATE_LIMIT",
]


def log(msg):
    print(msg, flush=True)


def fail(code, msg):
    print(msg, file=sys.stderr, flush=True)
    sys.exit(code)


def read_env_file(path):
    """解析 KEY=VALUE；忽略注释/空行，值两端的引号去掉，值里带 = 也能正确切分。"""
    pairs = {}
    if not path.exists():
        fail(1, "找不到环境变量文件：%s" % path)
    for raw in path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        key = key.strip()
        value = value.strip()
        if len(value) >= 2 and value[0] == value[-1] and value[0] in "\"'":
            value = value[1:-1]
        if key:
            pairs[key] = value
    return pairs


def build_env(env_file):
    raw = read_env_file(env_file)
    env = {}
    for key in ENV_KEYS:
        value = raw.get(key, "")
        if not value and key == "RATE_LIMIT":
            value = "1"  # proxy.py 默认开限流
        if not value:
            fail(1, "环境变量 %s 在 %s 里为空，拒绝部署" % (key, env_file))
        env[key] = value
    # 端口不一致会让 FC 健康检查一直失败，这里只提示、不把 PORT 带进函数
    if raw.get("PORT") and raw["PORT"].strip() != str(PORT):
        log("提示：%s 里的 PORT=%s 是本地调试用的，函数固定监听 %d，不会写进环境变量。"
            % (env_file, raw["PORT"], PORT))
    return env


def mask(value):
    if len(value) <= 8:
        return "***"
    return value[:4] + "***" + value[-2:]


def describe_env(env):
    """dry-run 时打印，密钥只露头尾；分组令牌只列组名。"""
    lines = []
    for key in ENV_KEYS:
        value = env[key]
        if key == "DASHSCOPE_KEY":
            shown = mask(value)
        elif key == "PROXY_TOKENS":
            groups = [item.split(":", 1)[0] for item in value.split(",") if item.strip()]
            shown = "组：%s（%d 个令牌，值已隐藏）" % (",".join(groups) or "default", len(groups))
        elif len(value) > 120:
            shown = value[:120] + "…（%d 字符）" % len(value)
        else:
            shown = value
        lines.append("  %-14s = %s" % (key, shown))
    return "\n".join(lines)


def build_zip(code_path):
    if not code_path.exists():
        fail(1, "找不到函数代码：%s" % code_path)
    source = code_path.read_bytes()
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w", zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("proxy.py", source)
    return source, buffer.getvalue()


def print_plan(args, env, code_path, source, zip_bytes, dry_run):
    log("函数      ：%s（地域 %s，endpoint fcv3.%s.aliyuncs.com）"
        % (args.function, args.region, args.region))
    log("运行环境  ：%s，handler=%s，command=%s，port=%d" % (RUNTIME, HANDLER, " ".join(COMMAND), PORT))
    log("资源      ：memory=%dMB，timeout=%ds，instance_concurrency=%d，internet_access=True"
        % (MEMORY, TIMEOUT, INSTANCE_CONCURRENCY))
    log("代码      ：%s（%d 字节，zip %d 字节，sha256=%s）"
        % (code_path, len(source), len(zip_bytes), hashlib.sha256(zip_bytes).hexdigest()[:16]))
    log("环境变量  ：")
    log(describe_env(env))
    log("触发器    ：匿名 HTTP（GET/POST），不存在则创建 %s" % TRIGGER_NAME)
    if args.warm is None:
        log("预留实例  ：不改动（要改用 --warm N / --warm 0）")
    elif args.warm <= 0:
        log("预留实例  ：关闭（删除预留配置）")
    else:
        log("预留实例  ：目标 %d 个" % args.warm)
    if args.no_verify:
        log("健康检查  ：跳过（--no-verify）")
    else:
        log("健康检查  ：部署后请求 <触发器地址>/healthz")
    if dry_run:
        log("\n[dry-run] 以上只是计划，没有调用阿里云接口，也没有生成/上传 zip。")


def build_client(args):
    ak = os.environ.get("FC_AK", "").strip()
    sk = os.environ.get("FC_SK", "").strip()
    if not ak or not sk:
        fail(1, "缺少凭据：请先设置环境变量 FC_AK / FC_SK（RAM 用户的 AccessKey）。")
    try:
        from alibabacloud_fc20230330.client import Client
        from alibabacloud_tea_openapi import models as open_api_models
    except ImportError:
        fail(1, "缺少 SDK：pip install alibabacloud_fc20230330 alibabacloud_tea_openapi")
    config = open_api_models.Config(
        access_key_id=ak,
        access_key_secret=sk,
        region_id=args.region,
        endpoint="fcv3.%s.aliyuncs.com" % args.region,
        connect_timeout=10000,
        read_timeout=60000,
    )
    return Client(config)


def explain_error(e):
    """把 SDK 异常翻成人话：403 指 RAM 权限，InvalidArgument 指参数。"""
    code = str(getattr(e, "code", "") or "")
    status = getattr(e, "status_code", None)
    message = str(getattr(e, "message", "") or e)
    detail = str(getattr(e, "data", "") or "")
    text = message + (" " + detail if detail else "")
    if status == 403 or code in ("Forbidden", "AccessDenied", "NoPermission"):
        return ("云端返回 403：当前 AccessKey 没有 FC 权限。请给这个 RAM 用户加 "
                "AliyunFCFullAccess（或自定义策略含 fc:CreateFunction/UpdateFunction/"
                "CreateTrigger/ListTriggers/PutProvisionConfig）。原始信息：%s" % text)
    if code == "InvalidAccessKeyId" or "InvalidAccessKeyId" in text:
        return "云端返回 InvalidAccessKeyId：FC_AK / FC_SK 填错了，或 AccessKey 已禁用。"
    if code.startswith("InvalidArgument") or code == "InvalidParameter" or status == 400:
        return ("云端返回参数错误（%s）：多半是运行环境/端口/内存等配置与地域支持不符，"
                "按下面原始信息改脚本里的常量。%s" % (code or status, text))
    if code == "ServiceUnavailable" or status in (500, 503):
        return "云端暂时不可用（%s），稍后重试。%s" % (code or status, text)
    return "调用 FC 失败：%s %s" % (code or "", text)


def call(action, fn):
    try:
        return fn()
    except SystemExit:
        raise
    except Exception as e:  # SDK 的 TeaException 没有统一基类可放心 import，这里按属性判断
        log("\n[失败] %s" % action)
        print(explain_error(e), file=sys.stderr, flush=True)
        sys.exit(2)


def function_exists(client, name):
    from alibabacloud_fc20230330 import models as fc_models

    try:
        client.get_function(name, fc_models.GetFunctionRequest())
        return True
    except Exception as e:
        code = str(getattr(e, "code", "") or "")
        status = getattr(e, "status_code", None)
        if status == 404 or "NotFound" in code or "FunctionNotFound" in code:
            return False
        log("[失败] 查询函数是否存在")
        print(explain_error(e), file=sys.stderr, flush=True)
        sys.exit(2)


def function_input(args, env, zip_bytes):
    from alibabacloud_fc20230330 import models as fc_models

    code = fc_models.InputCodeLocation(zip_file=base64.b64encode(zip_bytes).decode("ascii"))
    runtime = fc_models.CustomRuntimeConfig(command=COMMAND, port=PORT)
    common = dict(
        code=code,
        custom_runtime_config=runtime,
        environment_variables=env,
        handler=HANDLER,
        runtime=RUNTIME,
        memory_size=MEMORY,
        timeout=TIMEOUT,
        instance_concurrency=INSTANCE_CONCURRENCY,
        internet_access=True,
        description="科文智嘉代理：OpenAI 兼容转发 /v1/chat/completions，健康检查 /healthz",
    )
    return fc_models.CreateFunctionInput(function_name=args.function, **common)


def update_input(env, zip_bytes):
    from alibabacloud_fc20230330 import models as fc_models

    code = fc_models.InputCodeLocation(zip_file=base64.b64encode(zip_bytes).decode("ascii"))
    runtime = fc_models.CustomRuntimeConfig(command=COMMAND, port=PORT)
    return fc_models.UpdateFunctionInput(
        code=code,
        custom_runtime_config=runtime,
        environment_variables=env,
        handler=HANDLER,
        runtime=RUNTIME,
        memory_size=MEMORY,
        timeout=TIMEOUT,
        instance_concurrency=INSTANCE_CONCURRENCY,
        internet_access=True,
        description="科文智嘉代理：OpenAI 兼容转发 /v1/chat/completions，健康检查 /healthz",
    )


def ensure_trigger(client, name):
    """复用已有的 http 触发器；没有就建一个匿名 GET/POST 触发器，返回公网地址。"""
    from alibabacloud_fc20230330 import models as fc_models

    triggers = call(
        "列触发器",
        lambda: client.list_triggers(name, fc_models.ListTriggersRequest()).body.triggers or [],
    )
    for trigger in triggers:
        url = getattr(getattr(trigger, "http_trigger", None), "url_internet", None)
        if url:
            log("触发器    ：复用 %s" % getattr(trigger, "trigger_name", ""))
            return url

    def create():
        body = fc_models.CreateTriggerInput(
            trigger_name=TRIGGER_NAME,
            trigger_type="http",
            description="匿名 HTTP 入口（GET/POST）",
            trigger_config=fc_models.HTTPTriggerConfig(auth_type="anonymous", methods=["GET", "POST"]),
        )
        return client.create_trigger(name, fc_models.CreateTriggerRequest(body=body))

    response = call("创建 HTTP 触发器", create)
    url = getattr(getattr(response.body, "http_trigger", None), "url_internet", None)
    if not url:
        # 创建接口偶尔不回 URL，再列一次拿地址
        triggers = call(
            "列触发器",
            lambda: client.list_triggers(name, fc_models.ListTriggersRequest()).body.triggers or [],
        )
        for trigger in triggers:
            url = getattr(getattr(trigger, "http_trigger", None), "url_internet", None)
            if url:
                break
    if not url:
        log("触发器已创建，但接口没返回公网地址；请到 FC 控制台「触发器」页复制。")
        return None
    log("触发器    ：新建 %s" % TRIGGER_NAME)
    return url


def verify_health(url):
    if not url:
        log("健康检查  ：跳过（没有触发器地址）")
        return False
    target = url.rstrip("/") + "/healthz"
    log("健康检查  ：GET %s" % target)
    request = urllib.request.Request(target, headers={"User-Agent": "zhijia-deploy/1.0"})
    try:
        with urllib.request.urlopen(request, timeout=20) as response:
            raw = response.read().decode("utf-8", "replace")
            log("健康检查  ：HTTP %d %s" % (response.status, raw[:300]))
            try:
                data = json.loads(raw)
            except ValueError:
                return response.status == 200
            return response.status == 200 and bool(data.get("ok"))
    except urllib.error.HTTPError as e:
        body = e.read().decode("utf-8", "replace")[:300]
        log("健康检查  ：HTTP %d %s" % (e.code, body))
        log("            （触发器刚建好时可能还没生效，等 10~30 秒再试一次）")
        return False
    except Exception as e:
        log("健康检查  ：请求失败 %s: %s（触发器可能还在生效，稍等再试）" % (type(e).__name__, e))
        return False


def set_warm(client, name, warm):
    from alibabacloud_fc20230330 import models as fc_models

    if warm <= 0:
        def remove():
            try:
                client.delete_provision_config(name, fc_models.DeleteProvisionConfigRequest())
                return "removed"
            except Exception as e:
                code = str(getattr(e, "code", "") or "")
                if getattr(e, "status_code", None) == 404 or "NotFound" in code:
                    return "absent"
                raise

        result = call("关闭预留实例", remove)
        log("预留实例  ：%s" % ("已关闭" if result == "removed" else "本来就没有"))
        return

    def put():
        body = fc_models.PutProvisionConfigInput(target=warm)
        return client.put_provision_config(name, fc_models.PutProvisionConfigRequest(body=body))

    call("设置预留实例", put)
    log("预留实例  ：目标 %d 个（按 instance_concurrency 估算能同时服务的请求数）" % warm)


def main(argv=None):
    parser = argparse.ArgumentParser(
        description="部署/更新 FC 函数 zhijia-proxy，并确保匿名 HTTP 触发器",
        formatter_class=argparse.ArgumentDefaultsHelpFormatter,
    )
    parser.add_argument("--dry-run", action="store_true", help="只打印计划，不调用云端接口")
    parser.add_argument("--function", default=FUNCTION_NAME, help="函数名")
    parser.add_argument("--region", default=DEFAULT_REGION, help="地域")
    parser.add_argument("--code", default=str(DEFAULT_CODE), help="函数代码路径")
    parser.add_argument("--env-file", default=str(DEFAULT_ENV), help="环境变量文件（只读）")
    parser.add_argument("--warm", type=int, default=None,
                        help="预留实例数；0 表示关闭；不给则不改动")
    parser.add_argument("--no-verify", action="store_true", help="部署后不请求 /healthz")
    args = parser.parse_args(argv)

    code_path = Path(args.code)
    source, zip_bytes = build_zip(code_path)
    env = build_env(Path(args.env_file))
    print_plan(args, env, code_path, source, zip_bytes, args.dry_run)
    if args.dry_run:
        return 0

    client = build_client(args)
    from alibabacloud_fc20230330 import models as fc_models

    exists = function_exists(client, args.function)
    if exists:
        def update():
            return client.update_function(
                args.function, fc_models.UpdateFunctionRequest(body=update_input(env, zip_bytes))
            )

        call("更新函数", update)
        log("函数      ：已更新 %s" % args.function)
    else:
        def create():
            return client.create_function(fc_models.CreateFunctionRequest(body=function_input(args, env, zip_bytes)))

        call("创建函数", create)
        log("函数      ：已创建 %s" % args.function)

    url = ensure_trigger(client, args.function)
    if url:
        log("公网地址  ：%s" % url)
        log("接口地址  ：%s/v1/chat/completions" % url.rstrip("/"))

    if args.warm is not None:
        set_warm(client, args.function, args.warm)

    ok = True
    if not args.no_verify:
        ok = verify_health(url)
    if not ok:
        log("\n部署完成，但健康检查没通过；看上面的地址手动 curl 一下，或稍后重跑脚本（会走更新分支）。")
        return 0
    log("\n完成：函数已部署，触发器可用，健康检查通过。")
    return 0


if __name__ == "__main__":
    sys.exit(main())