[CmdletBinding()]
param(
    # Business repo root; defaults to the parent of this script's directory
    [string]$Repo,

    # Runtime home, defaults to ~\.pw
    [string]$PwHome = "$env:USERPROFILE\.pw",

    # Which client config to print: both = shim and java forms
    [ValidateSet('both', 'shim', 'java')]
    [string]$Format = 'both'
)

$ErrorActionPreference = 'Stop'

function Fail([string]$message) {
    Write-Host "[pw-doctor] failed: $message" -ForegroundColor Red
    exit 1
}

# Runs a pw command and keeps only stdout: the JSON stays clean, the notes on stderr are dropped.
# Redirecting native stderr to a file also avoids the PowerShell 5.1 NativeCommandError noise.
function Get-PwOutput {
    param([string]$Exe, [string[]]$Arguments)
    $errFile = [IO.Path]::GetTempFileName()
    # PowerShell 5.1 turns native stderr into an error record; with Stop in effect that throws
    # even when redirected, so relax the preference around the call and drop the file afterwards.
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        return (& $Exe @Arguments 2>$errFile)
    } finally {
        $ErrorActionPreference = $previous
        Remove-Item -LiteralPath $errFile -Force -ErrorAction SilentlyContinue
    }
}

if ([string]::IsNullOrWhiteSpace($Repo)) {
    $Repo = Split-Path -Parent $PSScriptRoot
}
$resolvedRepo = Resolve-Path -LiteralPath $Repo -ErrorAction SilentlyContinue
if (-not $resolvedRepo) { Fail "repo root not found: $Repo" }
$Repo = $resolvedRepo.ProviderPath

# Prefer the entry point inside the repo; fall back to the installed shim
$pw = Join-Path $Repo 'tools\pw.cmd'
if (-not (Test-Path -LiteralPath $pw)) {
    $pw = Join-Path $PwHome 'mcp\bin\pw-mcp.cmd'
}
if (-not (Test-Path -LiteralPath $pw)) {
    Fail "no pw entry point (looked for $Repo\tools\pw.cmd and $PwHome\mcp\bin\pw-mcp.cmd); run 3-install.ps1 first"
}

Write-Host "[pw-doctor] repo: $Repo" -ForegroundColor Cyan
Write-Host "[pw-doctor] entry: $pw"
Write-Host ''

# 1. Self-check: details go to stderr, the summary line to stdout
Push-Location -LiteralPath $Repo
try {
    & $pw mcp doctor --repo $Repo
    $doctorCode = $LASTEXITCODE
} finally {
    Pop-Location
}

# 2. Where the state lives, taken from the generated config rather than guessed
$configPath = ''
try {
    $jsonText = (Get-PwOutput -Exe $pw -Arguments @('mcp', 'print', '--repo', $Repo)) -join "`n"
    $configPath = ($jsonText | ConvertFrom-Json).mcpServers.pw.args[2]
} catch {
    $configPath = ''
}
Write-Host ''
if ($configPath) {
    Write-Host "[pw-doctor] state home: $(Split-Path -Parent $configPath)" -ForegroundColor Cyan
} else {
    Write-Host '[pw-doctor] could not read the config path; run 3-install.ps1 first' -ForegroundColor Yellow
}

# 3. Client config, ready to paste
$shimText = ''
$javaText = ''
if ($Format -eq 'both' -or $Format -eq 'shim') {
    Write-Host ''
    Write-Host '--- shim form (Cursor / Claude Desktop / VS Code) ---' -ForegroundColor Green
    $shimText = (Get-PwOutput -Exe $pw -Arguments @('mcp', 'print', '--repo', $Repo)) -join "`n"
    Write-Host $shimText
}
if ($Format -eq 'both' -or $Format -eq 'java') {
    Write-Host ''
    Write-Host '--- java form (IntelliJ IDEA / Junie: no .cmd spawning, no PATH lookup) ---' -ForegroundColor Green
    $javaText = (Get-PwOutput -Exe $pw -Arguments @('mcp', 'print', '--repo', $Repo, '--format', 'java')) -join "`n"
    Write-Host $javaText
}

# Copy the definition that fits the common case: java when it is the only form asked for, shim otherwise.
$clipboardText = if ($Format -eq 'java') { $javaText } else { $shimText }
$clipboardLabel = if ($Format -eq 'java') { 'java' } else { 'shim' }
$copied = $false
try {
    Set-Clipboard -Value $clipboardText -ErrorAction Stop
    $copied = $true
} catch {
    $copied = $false
}

Write-Host ''
if ($doctorCode -ne 0) {
    Write-Host "[pw-doctor] doctor reported errors (exit $doctorCode); fix them before connecting a client" -ForegroundColor Red
    exit $doctorCode
}
if ($copied) {
    Write-Host "[pw-doctor] errors=0; the $clipboardLabel definition is on your clipboard - paste it into your MCP client" -ForegroundColor Green
} else {
    Write-Host "[pw-doctor] errors=0; copy the $clipboardLabel definition below into your MCP client" -ForegroundColor Green
}
if ($configPath) {
    Write-Host "[pw-doctor] the same JSON is saved at $(Join-Path (Split-Path -Parent $configPath) 'mcp.json')" -ForegroundColor Cyan
}
exit 0