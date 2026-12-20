[CmdletBinding()]
param(
    # Distribution zip handed to you (pw-mcp-<version>-dist.zip); when omitted, the newest one found is used
    [string]$Zip,

    # Runtime zip, used only when ~\.pw\lib is still empty
    [string]$LibZip,

    # Business repo root; defaults to the parent of this script's directory
    [string]$Repo,

    # Version, parsed from the file name by default
    [string]$Version,

    # Runtime home, defaults to ~\.pw
    [string]$PwHome = "$env:USERPROFILE\.pw",

    # Overwrite an already installed version of the same number
    [switch]$Force
)

$ErrorActionPreference = 'Stop'

function Fail([string]$message) {
    Write-Host "[pw-install] failed: $message" -ForegroundColor Red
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

# Puts text on the clipboard so nobody has to select output by hand; silent when the session has no clipboard.
function Set-PwClipboard {
    param([string]$Text)
    if (-not $Text) { return $false }
    try {
        Set-Clipboard -Value $Text -ErrorAction Stop
        return $true
    } catch {
        return $false
    }
}

# 0. Resolve the repo root from the script location, never from the caller's working directory:
#    running this from tools\ must not turn tools\ into the repo.
if ([string]::IsNullOrWhiteSpace($Repo)) {
    $Repo = Split-Path -Parent $PSScriptRoot
}
$resolvedRepo = Resolve-Path -LiteralPath $Repo -ErrorAction SilentlyContinue
if (-not $resolvedRepo) { Fail "repo root not found: $Repo" }
$Repo = $resolvedRepo.ProviderPath
if (-not (Test-Path -LiteralPath (Join-Path $Repo '.git'))) {
    Write-Host "[pw-install] note: $Repo has no .git entry; install state will be created under $PwHome anyway" -ForegroundColor Yellow
}

# 1. Distribution package and version
if ($Zip) {
    $resolvedZip = Resolve-Path -LiteralPath $Zip -ErrorAction SilentlyContinue
    if (-not $resolvedZip) { Fail "distribution not found: $Zip" }
    $Zip = $resolvedZip.ProviderPath
} else {
    # Copying tools\ into a new repo must be enough: look where the build writes and where the scripts sit
    $searchDirs = @((Join-Path $PwHome 'dist'), $PSScriptRoot)
    $candidates = @()
    foreach ($dir in $searchDirs) {
        if ($dir -and (Test-Path -LiteralPath $dir)) {
            $candidates += @(Get-ChildItem -Path $dir -Filter 'pw-mcp-*-dist.zip' -File -ErrorAction SilentlyContinue)
        }
    }
    if ($candidates.Count -eq 0) {
        Fail 'no distribution found; pass -Zip <pw-mcp-<version>-dist.zip> (searched ~\.pw\dist and tools\)'
    }
    $Zip = ($candidates | Sort-Object LastWriteTime -Descending | Select-Object -First 1).FullName
    Write-Host "[pw-install] newest distribution found: $Zip"
}
$name = Split-Path -Leaf $Zip
if (-not $Version) {
    if ($name -match '^pw-mcp-(?<v>\d+\.\d+\.\d+)-dist\.zip$') { $Version = $Matches['v'] }
    else { Fail "cannot parse the version from the file name: $name; pass -Version explicitly" }
}

# The runtime archive normally sits next to the distribution under the same version
if (-not $LibZip) {
    $libCandidate = Join-Path (Split-Path -Parent $Zip) "pw-lib-$Version.zip"
    if (Test-Path -LiteralPath $libCandidate) { $LibZip = $libCandidate }
}

# 2. Check the signature files up front, so we do not fail halfway through install
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zipHandle = [IO.Compression.ZipFile]::OpenRead($Zip)
try {
    $names = $zipHandle.Entries | ForEach-Object { $_.FullName }
} finally {
    $zipHandle.Dispose()
}
foreach ($need in 'manifest.json', 'manifest.json.sig', 'SHA256SUMS') {
    if ($names -notcontains $need) { Fail "the distribution is missing $need and cannot be installed" }
}

# 3. Public key: shipped next to this script, copied into the trust dir
$keySource = Join-Path $PSScriptRoot 'pw-mcp-dist-public.key'
$keyTarget = Join-Path $PwHome 'mcp-trust\pw-mcp-dist-public.key'
New-Item -ItemType Directory -Force -Path (Split-Path -Parent $keyTarget) | Out-Null
if (Test-Path -LiteralPath $keySource) {
    $same = (Test-Path -LiteralPath $keyTarget) -and
        ((Get-FileHash -LiteralPath $keySource).Hash -eq (Get-FileHash -LiteralPath $keyTarget).Hash)
    if ($same) {
        Write-Host '[pw-install] public key already in place'
    } else {
        if ((Test-Path -LiteralPath $keyTarget) -and -not $Force) {
            Fail "a different public key is already trusted: $keyTarget. Replacing it breaks older packages; add -Force if that is intended"
        }
        Copy-Item -LiteralPath $keySource -Destination $keyTarget -Force
        Write-Host "[pw-install] public key written to $keyTarget"
    }
} elseif (-not (Test-Path -LiteralPath $keyTarget)) {
    Fail "public key not found: $keySource, and $keyTarget does not exist. Put pw-mcp-dist-public.key next to this script"
}

# 4. Runtime: unpack when it is not there yet
$libDir = Join-Path $PwHome 'lib'
$jarCount = @(Get-ChildItem -Path $libDir -Filter '*.jar' -File -ErrorAction SilentlyContinue).Count
if ($jarCount -eq 0) {
    if (-not $LibZip) { Fail "no runtime found ($libDir is empty); -LibZip must point at pw-lib-$Version.zip" }
    $resolvedLib = Resolve-Path -LiteralPath $LibZip -ErrorAction SilentlyContinue
    if (-not $resolvedLib) { Fail "runtime package not found: $LibZip" }
    $LibZip = $resolvedLib.ProviderPath
    Write-Host "[pw-install] unpacking the runtime into $libDir (about 300 MB, please wait)"
    New-Item -ItemType Directory -Force -Path $libDir | Out-Null
    Expand-Archive -LiteralPath $LibZip -DestinationPath $libDir -Force
} else {
    Write-Host "[pw-install] runtime already present ($jarCount jars)"
}

# 5. Command entry point inside the business repo (only this file lands in the repo)
$pw = Join-Path $Repo 'tools\pw.cmd'
if (-not (Test-Path -LiteralPath $pw)) {
    $template = Join-Path $PSScriptRoot 'pw.cmd'
    if (-not (Test-Path -LiteralPath $template)) { Fail "missing $template; cannot generate the repo entry point" }
    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $pw) | Out-Null
    Copy-Item -LiteralPath $template -Destination $pw -Force
    Write-Host "[pw-install] generated $pw"
}

# 6. Install + generate config + self-check
$env:PW_HOME = $PwHome
Write-Host ''
Write-Host "[pw-install] repo:  $Repo"
Write-Host "[pw-install] state: $PwHome\projects (config, audit and approvals stay out of the repo)"
Write-Host "[pw-install] wiring up version $Version" -ForegroundColor Cyan
Push-Location -LiteralPath $Repo
try {
    $params = @('mcp', 'setup', $Version, '--from', $Zip, '--ide', 'none')
    if ($Force) { $params += '--force' }
    & $pw @params
    $code = $LASTEXITCODE
} finally {
    Pop-Location
}

if ($code -ne 0) { Fail "setup failed with exit code $code (read the first ERROR line above, then run 4-doctor.ps1)" }

Write-Host ''
Write-Host '[pw-install] this is your client config; it is saved as mcp.json next to config.json:' -ForegroundColor Cyan
$clientConfig = (Get-PwOutput -Exe $pw -Arguments @('mcp', 'print', '--repo', $Repo)) -join "`n"
$clientConfig -split "`n" | ForEach-Object { Write-Host $_ }
Write-Host ''
if (Set-PwClipboard $clientConfig) {
    Write-Host 'It is already on your clipboard: paste it into the client, no need to select text here.' -ForegroundColor Green
}
Write-Host 'Where it goes: Cursor / Claude Desktop use the outer mcpServers key; VS Code renames it to servers.' -ForegroundColor Green
Write-Host 'IntelliJ IDEA / Junie cannot spawn .cmd files, run instead: 4-doctor.ps1 -Format java (also copied)' -ForegroundColor Green
Write-Host 'Restart the client after pasting; the tool list should show 17 tools.' -ForegroundColor Green

# 7. Old layout left behind by earlier versions: report, never delete on the user's behalf
foreach ($legacy in '.pw-mcp', '.pw') {
    $path = Join-Path $Repo $legacy
    if (Test-Path -LiteralPath $path) {
        Write-Host "[pw-install] legacy $path is no longer used; it can be deleted" -ForegroundColor Yellow
    }
}
Write-Host ''
Write-Host 'Next: 4-doctor.ps1' -ForegroundColor Cyan
exit 0