# 智嘉代理服务（proxy/）

把**阿里云百炼（DashScope）API Key 留在服务端**，App 里只放一个中转令牌。
本目录是一个**零依赖的单文件 Node 服务**（只用 Node 内置 `http`/`https`），Node 18+ 可直接跑。

```
App ──Authorization: Bearer <PROXY_TOKEN>──►  zhijia-proxy.mjs ──Bearer <DASHSCOPE_KEY>──► dashscope
```

> **Key 只在服务端，App 里只有令牌。** 学生不需要申请任何 API Key，也不需要知道 Key 是什么。

> **注意：线上用的是 `proxy-fc/proxy.py`（阿里云函数计算 + Python 标准库），不是本目录的 Node 服务。**
> 本文第 1–6 节讲 Node 版本机调试（单令牌、每分钟 20 次）；三组令牌、并发闸门、429 与轮换流程见 [§7](#7-生产节点三组令牌限流与并发)。

## 1. 本机三步跑起来（Windows PowerShell）

```powershell
cd E:\AndroidProjects\CampusArNav\proxy
$env:DASHSCOPE_KEY='sk-你的百炼Key'
$env:PROXY_TOKEN='自己生成的一长串随机字符'   # 例如：node -e "console.log(require('crypto').randomBytes(24).toString('hex'))"
node .\zhijia-proxy.mjs
```

看到这几行就是起来了：

```
[zhijia-proxy] listening on http://127.0.0.1:8787
[zhijia-proxy] upstream = https://dashscope.aliyuncs.com/compatible-mode/v1
[zhijia-proxy] models   = (不限)
```

也可以把变量写进 `.env`（复制 `.env.example` 改名），然后：

```powershell
cd E:\AndroidProjects\CampusArNav\proxy
.\start.ps1
```

可用环境变量：

| 变量 | 必填 | 默认 | 说明 |
|---|---|---|---|
| `DASHSCOPE_KEY` | ✅ | — | 阿里云百炼 API Key，只在服务端 |
| `PROXY_TOKEN` | ✅ | — | App 携带的中转令牌（建议 ≥24 位随机串） |
| `PORT` | | `8787` | 监听端口 |
| `UPSTREAM` | | `https://dashscope.aliyuncs.com/compatible-mode/v1` | 上游兼容接口根地址 |
| `ALLOW_MODELS` | | 空（不限） | 逗号分隔的模型白名单，例如 `qwen-plus,qwen-turbo` |

## 2. 用 curl 自测（不打真 Key 也能测前两条）

```powershell
# 健康检查（不需要令牌）
curl.exe http://127.0.0.1:8787/healthz
# → {"ok":true,"upstream":"https://dashscope.aliyuncs.com/compatible-mode/v1","models":[]}

# 不带令牌 → 401
curl.exe -i -X POST http://127.0.0.1:8787/v1/chat/completions `
  -H "Content-Type: application/json" `
  -d "{\"model\":\"qwen-plus\",\"messages\":[{\"role\":\"user\",\"content\":\"在吗\"}]}"
# → HTTP/1.1 401  {"error":{"message":"invalid proxy token"}}

# 带令牌（会真的消耗 Key 额度）
curl.exe -X POST http://127.0.0.1:8787/v1/chat/completions `
  -H "Content-Type: application/json" `
  -H "Authorization: Bearer 你的PROXY_TOKEN" `
  -d "{\"model\":\"qwen-plus\",\"messages\":[{\"role\":\"user\",\"content\":\"只回复两个字：正常\"}]}"

# 流式（逐块返回，SSE 原样透传）
curl.exe -N -X POST http://127.0.0.1:8787/v1/chat/completions `
  -H "Content-Type: application/json" `
  -H "Authorization: Bearer 你的PROXY_TOKEN" `
  -d "{\"model\":\"qwen-plus\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"数到五\"}]}"
```

## 3. 让手机用上（同一 Wi-Fi）

1. 电脑查内网 IP：

   ```powershell
   ipconfig | Select-String -Pattern "IPv4"
   # 例如 192.168.1.23
   ```

2. Windows 防火墙放行 8787 端口（管理员 PowerShell，只需一次）：

   ```powershell
   New-NetFirewallRule -DisplayName "zhijia-proxy 8787" -Direction Inbound -Protocol TCP -LocalPort 8787 -Action Allow
   ```

3. 手机浏览器先访问 `http://192.168.1.23:8787/healthz`，能看到 JSON 就通了。

4. App 里打开「设置 → AI 服务」，填：

   - **代理地址**：`http://192.168.1.23:8787/v1`
   - **访问令牌**：`PROXY_TOKEN` 的值

   点「测试代理」→ 成功后保存。之后对话/识图都走这台电脑，App 里不需要 API Key。

> 注意：`ai.proxy_base` 要填到 `/v1` 这一级，App 会自己拼 `/chat/completions`。
> 电脑重启/路由器换网后内网 IP 会变，改一下代理地址即可。

## 4. 放到公网（可选）

任何能跑 Node 18+ 的地方都行，**只部署本目录**（不需要 App 源码）：

- **Railway / Render**：新建服务 → 指向本仓库或上传 `proxy/` → Start Command 填 `node zhijia-proxy.mjs` → 在环境变量里配 `DASHSCOPE_KEY`、`PROXY_TOKEN`、`ALLOW_MODELS` → 平台会自动注入 `PORT`。
- **一台云主机**：装 Node 18+，`node zhijia-proxy.mjs`，用 `systemd`/`pm2` 守护；前面挂 Nginx 时记得关掉响应缓冲（SSE 需要），并配 HTTPS。

公网部署请务必：

1. `PROXY_TOKEN` 用长随机串（≥24 位），不要用 `123456`；
2. `ALLOW_MODELS` 写成白名单（例如 `qwen-plus,qwen-turbo`），避免别人拿你的 Key 跑贵的模型；
3. 前面套 HTTPS，`ai.proxy_base` 填 `https://你的域名/v1`；
4. 关注日志里的 `rate limited`——同 IP 每分钟超过 20 次会被 429。

## 5. 内置的安全策略

| 行为 | 结果 |
|---|---|
| 没有 `Authorization: Bearer <PROXY_TOKEN>` 或令牌不对 | `401 {"error":{"message":"invalid proxy token"}}` |
| `model` 不在 `ALLOW_MODELS` 白名单 | `400 {"error":{"message":"model not allowed"}}` |
| 同一 IP 每分钟超过 20 次 | `429 {"error":{"message":"rate limited"}}` |
| 请求体 > 4 MB | `413 {"error":{"message":"body too large"}}` |
| 上游超时（120 秒）/ 连接失败 | `502 {"error":{"message":"upstream ... failed: ..."}}` |
| 未知路径 | `404 {"error":{"message":"not found"}}` |

日志只打一行：`时间 方法 路径 model tokens 耗时`。**不打请求体，不打 Key，不打令牌**。
流式请求在日志里记成 `stream/<块数>ch/<字节数>B`；非流式记上游返回的 `usage.total_tokens`。

## 6. 排查

- **App 提示连不上**：确认电脑没睡、服务还在跑、防火墙放行了 8787、手机和电脑在同一 Wi-Fi。
- **502 upstream ... failed**：服务端连不上 dashscope，常见是服务器没外网或 `UPSTREAM` 写错。
- **401**：App 里的令牌和 `PROXY_TOKEN` 不一致（改完令牌要在 App 里点「保存设置」）。
- **429**：同一 IP 每分钟最多 20 次；多人共用一个出口 IP（比如同一个校园网 NAT）时会更容易触发，按需改 `LIMIT_PER_MINUTE`。

## 7 生产节点：三组令牌、限流与并发

线上节点是 `proxy-fc/proxy.py`（Python 标准库实现，跑在阿里云函数计算上），在令牌校验与转发之外多了「分组 + 两道闸门 + 并发排队」。

### 7.1 三组令牌

环境变量 `PROXY_TOKENS` 用逗号分隔，每项 `组名:令牌`：

```text
PROXY_TOKENS=teacher:<40 位>,student:<40 位>,demo:<40 位>
```

令牌值只在服务端 `.env` / 函数计算环境变量里；每个安装包只带自己那一组的那一枚（当前交付包是 `student`）。只写单个 `PROXY_TOKEN` 仍兼容，按 `default` 组处理。

| 组 | 给谁用 | 每组每分钟 | 单 IP 每分钟 | 日配额 |
| --- | --- | --- | --- | --- |
| `teacher` | 老师 / 助教、演示机 | 120 | 20 | 无 |
| `student` | 学生日常（当前交付包） | 60 | 10 | 无 |
| `demo` | 临时试用、外部分发 | 20 | 5 | 无 |

限流是滑动 60 秒窗口，两个闸门都要过：该组整分钟总次数、同一 IP 在该组内的分钟次数。额度每分钟自动恢复，**没有日配额**。想调整额度用可选变量 `GROUP_LIMITS`：

```text
GROUP_LIMITS={"teacher":{"perMin":120,"perIpMin":20},"student":{"perMin":60,"perIpMin":10},"demo":{"perMin":20,"perIpMin":5}}
```

### 7.2 并发闸门

| 变量 | 默认 | 含义 |
| --- | --- | --- |
| `MAX_CONCURRENT` | `30` | 单实例同时处理的请求数上限 |
| `QUEUE_WAIT` | `2` | 并发满时最多排队几秒，排不到就 429 |
| `RATE_LIMIT` | `1` | 限流总开关，设 `0` 临时关闭（压测用） |

函数计算控制台建议把 `instance_concurrency` 设为 `20`，这样单实例实际同时在跑的请求不超过 20；可开预留实例（部署时 `--warm 2`）降低冷启动。多个实例内存状态不共享，**限流是按实例近似的**，集群总吞吐 ≈ 实例数 × 单实例限额。

### 7.3 429 与客户端行为

超限返回：

```http
HTTP/1.1 429
Retry-After: 3

{"error":{"message":"现在问的人有点多，稍等几秒再试","type":"busy"}}
```

`Retry-After` 为 3 秒（组额度 / 并发满）或 5 秒（单 IP 超限）。App 收到 429 后提示「现在问的人有点多，稍等几秒再问」，按 `Retry-After`（上限 5 秒）等待后换下一个模型重试；所有模型都被限流时回落离线知识库，供学生继续查知识性问题。

### 7.4 轮换与撤回

1. 生成新随机串，改 `proxy/.env` 与函数计算环境变量的 `PROXY_TOKENS`，发布新版本。
2. 对应组的 `ai.proxy_token`（`local.properties`）换成新值 → 重新打包分发。
3. 撤回某组：从 `PROXY_TOKENS` 里删掉 `<组>:<令牌>` 并发布，该组旧包立刻 `401 未授权的服务节点令牌`，其它两组不受影响。
4. 只换令牌不用动 `DASHSCOPE_KEY`；`/healthz` 会返回 `groups`、`max_concurrent`、`rate_limit` 便于核对线上配置。