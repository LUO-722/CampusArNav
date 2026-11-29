#!/usr/bin/env node
/**
 * 智嘉代理服务（零依赖，Node 18+）
 * ------------------------------------------------------------------
 * 作用：把阿里云 DASHSCOPE_KEY 留在服务端，App 里只放一个中转令牌。
 *
 *   App  ──(Authorization: Bearer <PROXY_TOKEN>)──►  本服务  ──(Bearer <DASHSCOPE_KEY>)──►  百炼兼容接口
 *
 * 只用 Node 内置模块（http / https / url），不装任何 npm 包。
 *
 * 环境变量：
 *   DASHSCOPE_KEY   必填，阿里云百炼 API Key（只在服务端出现）
 *   PROXY_TOKEN     必填，App 端使用的访问令牌（随便生成一串长的随机字符串）
 *   PORT            可选，默认 8787
 *   UPSTREAM        可选，默认 https://dashscope.aliyuncs.com/compatible-mode/v1
 *   ALLOW_MODELS    可选，逗号分隔的模型白名单；不填 = 不限制
 *
 * 路由：
 *   GET  /healthz               → {"ok":true,"upstream":"...","models":[...]}
 *   POST /v1/chat/completions   → 透传到 ${UPSTREAM}/chat/completions（流式原样透传）
 *   其它                        → 404
 *
 * 安全：
 *   - 令牌不匹配 401；不在白名单 400；同一 IP 每分钟超过 20 次 429。
 *   - 日志只打「时间 方法 路径 model tokens 耗时」，请求体与任何 Key 都不打。
 *   - 未捕获异常 / 上游错误：若还没回响应就回 502，并清理连接。
 */

import http from 'node:http'
import https from 'node:https'
import { URL } from 'node:url'

// ---------------------------------------------------------------- 配置

const PORT = Number(process.env.PORT || 8787)
const UPSTREAM = normalizeUpstream(process.env.UPSTREAM || 'https://dashscope.aliyuncs.com/compatible-mode/v1')
const DASHSCOPE_KEY = (process.env.DASHSCOPE_KEY || '').trim()
const PROXY_TOKEN = (process.env.PROXY_TOKEN || '').trim()
const ALLOW_MODELS = (process.env.ALLOW_MODELS || '')
  .split(',')
  .map((s) => s.trim())
  .filter(Boolean)

/** 去掉末尾斜杠（以及误填的 /chat/completions 后缀），避免拼出 //chat/completions */
function normalizeUpstream(raw) {
  let s = String(raw || '').trim()
  while (s.endsWith('/')) s = s.slice(0, -1)
  while (s.toLowerCase().endsWith('/chat/completions')) {
    s = s.slice(0, -'/chat/completions'.length)
    while (s.endsWith('/')) s = s.slice(0, -1)
  }
  return s
}

const LIMIT_PER_MINUTE = 20
const WINDOW_MS = 60_000
const MAX_BODY_BYTES = 4 * 1024 * 1024

if (!DASHSCOPE_KEY || !PROXY_TOKEN) {
  console.error(
    [
      '[zhijia-proxy] missing required env vars: DASHSCOPE_KEY and/or PROXY_TOKEN',
      '  Windows PowerShell:',
      "    $env:DASHSCOPE_KEY='sk-your-dashscope-key'; $env:PROXY_TOKEN='a-long-random-string'; node zhijia-proxy.mjs",
      '  Or copy .env.example to .env (fill both), then run  .\\start.ps1',
    ].join('\n')
  )
  process.exit(1)
}
if (PROXY_TOKEN.length < 16) {
  console.warn('[zhijia-proxy] warning: PROXY_TOKEN is short; use >=24 random chars (e.g. openssl rand -hex 24).')
}

// ---------------------------------------------------------------- 限流（按 IP 的 60 秒滑窗）

/** @type {Map<string, number[]>} ip -> 最近一次窗口内的请求时间戳 */
const hits = new Map()

function clientIp(req) {
  // 反向代理（Railway/Render/Nginx）会带 x-forwarded-for，取最左一个
  const xff = req.headers['x-forwarded-for']
  if (typeof xff === 'string' && xff.trim()) return xff.split(',')[0].trim()
  return req.socket?.remoteAddress || 'unknown'
}

/** 返回 true = 放行 */
function allow(ip) {
  const now = Date.now()
  const list = (hits.get(ip) || []).filter((t) => now - t < WINDOW_MS)
  if (list.length >= LIMIT_PER_MINUTE) {
    hits.set(ip, list)
    return false
  }
  list.push(now)
  hits.set(ip, list)
  return true
}

// 定期清理，避免 Map 无限长
setInterval(() => {
  const now = Date.now()
  for (const [ip, list] of hits) {
    const keep = list.filter((t) => now - t < WINDOW_MS)
    if (keep.length === 0) hits.delete(ip)
    else hits.set(ip, keep)
  }
}, WINDOW_MS).unref()

// ---------------------------------------------------------------- 小工具

function sendJson(res, status, obj) {
  if (res.headersSent || res.writableEnded) return
  const body = JSON.stringify(obj)
  res.writeHead(status, {
    'content-type': 'application/json; charset=utf-8',
    'content-length': Buffer.byteLength(body),
    'cache-control': 'no-store',
  })
  res.end(body)
}

function logLine(method, path, model, tokens, ms) {
  const t = new Date().toTimeString().slice(0, 8)
  console.log(`${t} ${method} ${path} model=${model || '-'} tokens=${tokens ?? '-'} ${ms}ms`)
}

function readBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = []
    let size = 0
    req.on('data', (c) => {
      size += c.length
      if (size > MAX_BODY_BYTES) {
        reject(Object.assign(new Error('body too large'), { code: 'TOO_LARGE' }))
        req.destroy()
        return
      }
      chunks.push(c)
    })
    req.on('end', () => resolve(Buffer.concat(chunks).toString('utf8')))
    req.on('error', reject)
  })
}

// ---------------------------------------------------------------- 转发

/**
 * 把 /v1/chat/completions 转发到上游。
 * @param {http.IncomingMessage} req
 * @param {http.ServerResponse} res
 * @param {{model:string, stream:boolean, raw:string}} parsed
 */
function forward(req, res, parsed) {
  const started = Date.now()
  const target = new URL(`${UPSTREAM}/chat/completions`)
  const transport = target.protocol === 'http:' ? http : https

  const headers = {
    'content-type': 'application/json; charset=utf-8',
    accept: parsed.stream ? 'text/event-stream' : 'application/json',
    'accept-encoding': 'identity', // 不让上游压缩，SSE 才能逐块透传
    authorization: `Bearer ${DASHSCOPE_KEY}`,
    'content-length': Buffer.byteLength(parsed.raw),
    'user-agent': 'zhijia-proxy/1.0',
  }
  // 透传 App 端的 request-id（有就带，方便对日志）
  const rid = req.headers['x-request-id']
  if (typeof rid === 'string' && rid) headers['x-request-id'] = rid

  const upReq = transport.request(
    {
      protocol: target.protocol,
      hostname: target.hostname,
      port: target.port || (target.protocol === 'http:' ? 80 : 443),
      path: `${target.pathname}${target.search}`,
      method: 'POST',
      headers,
      timeout: 120_000,
    },
    (upRes) => {
      const status = upRes.statusCode || 502
      const contentType = String(upRes.headers['content-type'] || '')
      const isStream = parsed.stream || contentType.includes('text/event-stream')

      if (isStream) {
        // 流式：头部先发出去，之后每来一块就写一块，绝不缓冲
        if (!res.headersSent) {
          res.writeHead(status, {
            'content-type': contentType || 'text/event-stream; charset=utf-8',
            'cache-control': 'no-cache, no-transform',
            connection: 'keep-alive',
            'x-accel-buffering': 'no', // 让 Nginx 等反代别缓冲
          })
          if (typeof res.flushHeaders === 'function') res.flushHeaders()
        }
        let chunks = 0
        let chars = 0
        upRes.on('data', (c) => {
          chunks += 1
          chars += c.length
          if (!res.writableEnded) res.write(c)
        })
        upRes.on('end', () => {
          if (!res.writableEnded) res.end()
          logLine(req.method, '/v1/chat/completions', parsed.model, `stream/${chunks}ch/${chars}B`, Date.now() - started)
        })
        upRes.on('error', (e) => {
          if (!res.writableEnded) res.end()
          logLine(req.method, '/v1/chat/completions', parsed.model, `stream-error:${e.message}`, Date.now() - started)
        })
        return
      }

      // 非流式：读完再一次性回给 App
      const bufs = []
      upRes.on('data', (c) => bufs.push(c))
      upRes.on('end', () => {
        const body = Buffer.concat(bufs)
        const outHeaders = {
          'content-type': contentType || 'application/json; charset=utf-8',
          'content-length': body.length,
          'cache-control': 'no-store',
        }
        if (!res.writableEnded) {
          res.writeHead(status, outHeaders)
          res.end(body)
        }
        let tokens
        try {
          tokens = JSON.parse(body.toString('utf8'))?.usage?.total_tokens
        } catch {
          /* 解析不了就算了，日志用 - */
        }
        logLine(req.method, '/v1/chat/completions', parsed.model, tokens, Date.now() - started)
      })
      upRes.on('error', (e) => {
        sendJson(res, 502, { error: { message: `upstream read failed: ${e.message}` } })
        logLine(req.method, '/v1/chat/completions', parsed.model, `error:${e.message}`, Date.now() - started)
      })
    }
  )

  upReq.on('timeout', () => {
    upReq.destroy(new Error('upstream timeout'))
  })

  upReq.on('error', (e) => {
    // 还没回过任何字节才回 502；已经流了一半就只能断开
    if (!res.headersSent) {
      sendJson(res, 502, { error: { message: `upstream request failed: ${e.message}` } })
    } else if (!res.writableEnded) {
      res.end()
    }
    logLine(req.method, '/v1/chat/completions', parsed.model, `error:${e.message}`, Date.now() - started)
  })

  // App 提前断开（取消回答）：别让上游继续烧 token
  res.on('close', () => {
    if (!upReq.destroyed) upReq.destroy()
  })

  upReq.end(parsed.raw)
}

// ---------------------------------------------------------------- HTTP 服务

const server = http.createServer(async (req, res) => {
  const path = (req.url || '/').split('?')[0]

  if (req.method === 'GET' && (path === '/healthz' || path === '/health')) {
    sendJson(res, 200, { ok: true, upstream: UPSTREAM, models: ALLOW_MODELS })
    return
  }

  if (req.method === 'POST' && path === '/v1/chat/completions') {
    const ip = clientIp(req)
    if (!allow(ip)) {
      logLine(req.method, path, '-', 'rate-limited', 0)
      sendJson(res, 429, { error: { message: 'rate limited' } })
      return
    }

    // 令牌校验：必须与 PROXY_TOKEN 完全一致
    const auth = String(req.headers['authorization'] || '')
    const m = /^Bearer\s+(.+)$/i.exec(auth.trim())
    if (!m || m[1] !== PROXY_TOKEN) {
      logLine(req.method, path, '-', 'unauthorized', 0)
      sendJson(res, 401, { error: { message: 'invalid proxy token' } })
      return
    }

    let raw
    try {
      raw = await readBody(req)
    } catch (e) {
      const tooLarge = e?.code === 'TOO_LARGE'
      sendJson(res, tooLarge ? 413 : 400, { error: { message: tooLarge ? 'body too large' : 'bad request body' } })
      return
    }

    let body
    try {
      body = JSON.parse(raw)
    } catch {
      sendJson(res, 400, { error: { message: 'invalid json body' } })
      return
    }

    const model = typeof body?.model === 'string' ? body.model.trim() : ''
    if (!model) {
      sendJson(res, 400, { error: { message: 'missing model' } })
      return
    }
    if (ALLOW_MODELS.length > 0 && !ALLOW_MODELS.includes(model)) {
      logLine(req.method, path, model, 'model-not-allowed', 0)
      sendJson(res, 400, { error: { message: 'model not allowed' } })
      return
    }

    forward(req, res, { model, stream: body?.stream === true, raw })
    return
  }

  sendJson(res, 404, { error: { message: 'not found' } })
})

server.on('clientError', (err, socket) => {
  if (socket.writable) socket.end('HTTP/1.1 400 Bad Request\r\n\r\n')
})

server.listen(PORT, '0.0.0.0', () => {
  console.log(`[zhijia-proxy] listening on http://127.0.0.1:${PORT}`)
  console.log(`[zhijia-proxy] upstream = ${UPSTREAM}`)
  console.log(`[zhijia-proxy] models   = ${ALLOW_MODELS.length ? ALLOW_MODELS.join(', ') : '(all allowed)'}`)
  console.log(`[zhijia-proxy] token    = ${PROXY_TOKEN.slice(0, 4)}...${PROXY_TOKEN.slice(-2)} (${PROXY_TOKEN.length} chars)`)
  console.log('[zhijia-proxy] the API key stays on the server; the app only carries PROXY_TOKEN.')
  console.log('[zhijia-proxy] logs contain no request body and no key/token value.')
})

// 兜底：任何没被捕获的异常都不能把进程直接打挂，能回 502 就回
process.on('uncaughtException', (e) => {
  console.error('[zhijia-proxy] uncaughtException:', e?.message || e)
})
process.on('unhandledRejection', (e) => {
  console.error('[zhijia-proxy] unhandledRejection:', e?.message || e)
})

for (const sig of ['SIGINT', 'SIGTERM']) {
  process.on(sig, () => {
    console.log(`\n[zhijia-proxy] ${sig} received, shutting down...`)
    server.close(() => process.exit(0))
    setTimeout(() => process.exit(0), 1500).unref()
  })
}