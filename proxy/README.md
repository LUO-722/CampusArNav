# 智嘉代理服务（proxy/）

把**阿里云百炼（DashScope）API Key 留在服务端**，App 里只放一个中转令牌。
本目录是一个**零依赖的单文件 Node 服务**（只用 Node 内置 `http`/`https`），Node 18+ 可直接跑。

```
App ──Authorization: Bearer <PROXY_TOKEN>──►  zhijia-proxy.mjs ──Bearer <DASHSCOPE_KEY>──► dashscope
```

> **Key 只在服务端，App 里只有令牌。** 学生不需要申请任何 API Key，也不需要知道 Key 是什么。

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