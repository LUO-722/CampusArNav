# 智嘉代理启动脚本（Windows PowerShell）
# 用法：先复制 .env.example 为 .env 并填好两个值，然后在本目录执行  .\start.ps1
# 也可以直接在当前会话里设好 $env:DASHSCOPE_KEY / $env:PROXY_TOKEN 再运行本脚本。

$ErrorActionPreference = 'Stop'
Set-Location -Path $PSScriptRoot

# ---- 读取同目录 .env（如果存在）-----------------------------------------
$envFile = Join-Path $PSScriptRoot '.env'
if (Test-Path $envFile) {
    Get-Content -Path $envFile -Encoding UTF8 | ForEach-Object {
        $line = $_.Trim()
        if ($line -eq '' -or $line.StartsWith('#')) { return }
        $i = $line.IndexOf('=')
        if ($i -lt 1) { return }
        $k = $line.Substring(0, $i).Trim()
        $v = $line.Substring($i + 1).Trim().Trim('"').Trim("'")
        if (-not [Environment]::GetEnvironmentVariable($k, 'Process')) {
            Set-Item -Path ("env:" + $k) -Value $v
        }
    }
    Write-Host "[zhijia-proxy] loaded $envFile"
}

# ---- 必填检查 -----------------------------------------------------------
if (-not $env:DASHSCOPE_KEY) {
    Write-Host '[zhijia-proxy] DASHSCOPE_KEY is missing.' -ForegroundColor Yellow
    Write-Host '  Copy .env.example to .env and fill it, or run:' -ForegroundColor Yellow
    Write-Host "  `$env:DASHSCOPE_KEY='sk-...'; `$env:PROXY_TOKEN='...'; .\start.ps1" -ForegroundColor Yellow
    exit 1
}
if (-not $env:PROXY_TOKEN) {
    Write-Host '[zhijia-proxy] PROXY_TOKEN is missing.' -ForegroundColor Yellow
    Write-Host '  Generate one:  node -e "console.log(require(''crypto'').randomBytes(24).toString(''hex''))"' -ForegroundColor Yellow
    exit 1
}

# ---- 生成一个缺省 PORT，方便提示 ----------------------------------------
if (-not $env:PORT) { $env:PORT = '8787' }

Write-Host "[zhijia-proxy] node $(node --version)"
Write-Host "[zhijia-proxy] starting on http://127.0.0.1:$($env:PORT)/healthz"
Write-Host '[zhijia-proxy] press Ctrl+C to stop'

node .\zhijia-proxy.mjs