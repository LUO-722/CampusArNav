# tools/check-secrets.ps1 -- pre-delivery secret check for CampusArNav
#
# Usage (works on Windows PowerShell 5.1 and PowerShell 7+):
#   powershell -ExecutionPolicy Bypass -File tools\check-secrets.ps1
#   pwsh -File tools/check-secrets.ps1
#
# Exit codes:
#   0 = clean: no DashScope key in tracked files, and BuildConfig has no real key
#       (i.e. this is a proxy build, safe to ship)
#   1 = problem: key found in tracked files, or BuildConfig.DASHSCOPE_KEY is non-empty
#       (i.e. this is a dev_direct build, DO NOT DISTRIBUTE)
#
# Read-only: this script never modifies files.
# NOTE: keep this file ASCII-only. It is saved as UTF-8 without BOM, and
# Windows PowerShell 5.1 decodes BOM-less UTF-8 scripts as ANSI, which would
# turn any Chinese literal into mojibake and can break parsing.

$ErrorActionPreference = 'Continue'
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }

$repo = Split-Path -Parent $PSScriptRoot
if (-not $repo) { $repo = (Get-Location).Path }
Set-Location $repo

$keyPattern = 'sk-[A-Za-z0-9]{10,}'
$problems = 0

function Mask-Key([string]$s) {
    return [regex]::Replace($s, 'sk-[^\s"]+', {
        param($m)
        $t = $m.Value
        if ($t.Length -gt 10) { return $t.Substring(0, 9) + '...' } else { return $t }
    })
}

Write-Host "Repo: $repo"
Write-Host ""

# ---------------------------------------------------------------- 1. tracked files
Write-Host "[1/4] Tracked files (git grep)" -ForegroundColor Cyan
$trackedHits = @()
$gitGrep = git grep -I -En $keyPattern 2>$null
if ($gitGrep) {
    foreach ($line in $gitGrep) { $trackedHits += (Mask-Key $line) }
}
if ($trackedHits.Count -gt 0) {
    $problems++
    foreach ($h in $trackedHits) { Write-Host ("  [LEAK] " + $h) -ForegroundColor Red }
    Write-Host "  -> Key is committed to git history. Rotate it and clean the history." -ForegroundColor Red
} else {
    Write-Host "  ok: no sk- key in tracked files" -ForegroundColor Green
}

# ---------------------------------------------------------------- 2. local config files
Write-Host ""
Write-Host "[2/4] Local config files (may hold a key, must be gitignored)" -ForegroundColor Cyan
$localFiles = @('local.properties', 'keystore.properties', '.env')
foreach ($name in $localFiles) {
    if (-not (Test-Path $name)) {
        Write-Host "  - $name not present (skip)"
        continue
    }
    git check-ignore -q $name 2>$null
    if ($LASTEXITCODE -eq 0) {
        $hit = Select-String -Path $name -Pattern $keyPattern -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($hit) {
            Write-Host ("  ok: $name is gitignored and holds a key (" + (Mask-Key $hit.Line.Trim()) + ")") -ForegroundColor Green
        } else {
            Write-Host "  ok: $name is gitignored" -ForegroundColor Green
        }
    } else {
        $problems++
        Write-Host "  [RISK] $name is NOT covered by .gitignore -- credentials there would be committed." -ForegroundColor Red
    }
}

# ---------------------------------------------------------------- 3. BuildConfig in build output
Write-Host ""
Write-Host "[3/4] BuildConfig.DASHSCOPE_KEY in build output" -ForegroundColor Cyan
$buildDir = Join-Path $repo 'app\build'
$buildConfigs = @()
if (Test-Path $buildDir) {
    $buildConfigs = Get-ChildItem -Path $buildDir -Recurse -File -Filter 'BuildConfig.java' -ErrorAction SilentlyContinue
}
if ($buildConfigs.Count -eq 0) {
    Write-Host "  ok: no BuildConfig.java found (project not built yet)" -ForegroundColor Green
} else {
    foreach ($f in $buildConfigs) {
        $rel = $f.FullName.Replace($repo + '\', '')
        $m = Select-String -Path $f.FullName -Pattern 'DASHSCOPE_KEY\s*=\s*"([^"]*)"' -ErrorAction SilentlyContinue
        if (-not $m) {
            Write-Host "  ok: $rel has no DASHSCOPE_KEY field" -ForegroundColor Green
            continue
        }
        $value = $m.Matches[0].Groups[1].Value
        if ($value.Length -ge 10) {
            $problems++
            Write-Host ("  [dev_direct] $rel embeds a real key " + (Mask-Key $value)) -ForegroundColor Red
        } else {
            Write-Host "  ok: $rel DASHSCOPE_KEY is empty (proxy build)" -ForegroundColor Green
        }
    }
}

# ---------------------------------------------------------------- 4. other credential shapes
Write-Host ""
Write-Host "[4/4] Other credential shapes (gho_ / hardcoded api key)" -ForegroundColor Cyan
$otherHits = git grep -I -En 'gho_[A-Za-z0-9]{20,}|api[_-]?key\s*[=:]\s*"[A-Za-z0-9]{16,}"' 2>$null
if ($otherHits) {
    $problems++
    foreach ($h in $otherHits) { Write-Host ("  [SUSPECT] " + $h) -ForegroundColor Red }
} else {
    Write-Host "  ok: no gho_ token, no hardcoded api key" -ForegroundColor Green
}

# ---------------------------------------------------------------- verdict
Write-Host ""
if ($problems -gt 0) {
    Write-Host "VERDICT: $problems problem group(s) found." -ForegroundColor Red
    Write-Host "If you saw [dev_direct]: this is a dev_direct build (Key compiled into BuildConfig)." -ForegroundColor Yellow
    Write-Host "DO NOT DISTRIBUTE. For a shippable build set ai.proxy_base / ai.proxy_token" -ForegroundColor Yellow
    Write-Host "and leave dashscope.key empty, then rebuild." -ForegroundColor Yellow
    exit 1
}
Write-Host "VERDICT: clean (safe to ship)." -ForegroundColor Green
exit 0