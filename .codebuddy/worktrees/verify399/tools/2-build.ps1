[CmdletBinding()]
param(
    # Framework repo root; auto-detected from this script's repo, PW_FRAMEWORK_ROOT or the parameter
    [string]$FrameworkRoot,

    # Output directory for the four deliverables; defaults to ~\.pw\dist so nothing lands outside the user home
    [string]$OutDir,

    # Runtime home (defaults to ~\.pw)
    [string]$PwHome = "$env:USERPROFILE\.pw",

    # Remember the framework path in ~\.pw\framework.path so later runs need no argument
    [switch]$Remember,

    # Re-assemble from what is already built
    [switch]$SkipBuild
)

$ErrorActionPreference = 'Stop'

# Every artifact this script produces lives under ~\.pw: no drive-letter paths, no repo pollution.
if (-not $OutDir) { $OutDir = Join-Path $PwHome 'dist' }

function Fail([string]$message) {
    Write-Host "[pw-build] failed: $message" -ForegroundColor Red
    exit 1
}

# 0. Locate the framework repo: the parameter, the environment, the remembered path, then this repo
$rememberFile = Join-Path $PwHome 'framework.path'
if (-not $FrameworkRoot) { $FrameworkRoot = $env:PW_FRAMEWORK_ROOT }
if (-not $FrameworkRoot -and (Test-Path -LiteralPath $rememberFile)) {
    $remembered = (Get-Content -LiteralPath $rememberFile -Raw -ErrorAction SilentlyContinue)
    if ($remembered) {
        $remembered = $remembered.Trim()
        if ($remembered -and (Test-Path -LiteralPath $remembered)) { $FrameworkRoot = $remembered }
    }
}
if (-not $FrameworkRoot) {
    $candidate = Split-Path -Parent $PSScriptRoot
    if (Test-Path -LiteralPath (Join-Path $candidate 'pw-cli\pom.xml')) { $FrameworkRoot = $candidate }
}
if (-not $FrameworkRoot) {
    Fail ('framework source not found. This script packages the framework, so it runs where pw-cli lives; ' +
        'a business repo only needs 3-install.ps1 and 4-doctor.ps1. Point it once, and it sticks: ' +
        '2-build.ps1 -FrameworkRoot <path-to-framework-repo> -Remember')
}
$resolved = Resolve-Path -LiteralPath $FrameworkRoot -ErrorAction SilentlyContinue
if (-not $resolved) { Fail "framework repo not found: $FrameworkRoot" }
$FrameworkRoot = $resolved.ProviderPath
if (-not (Test-Path -LiteralPath (Join-Path $FrameworkRoot 'pw-cli\pom.xml'))) {
    Fail "$FrameworkRoot does not look like the framework repo (no pw-cli\pom.xml)"
}
if ($Remember) {
    Set-Content -LiteralPath $rememberFile -Value $FrameworkRoot -Encoding ascii -NoNewline
    Write-Host "[pw-build] remembered the framework repo: $rememberFile"
}

$signingKey = Join-Path $PwHome 'signing\pw-mcp-dist-private.key'
if (-not $SkipBuild -and -not (Test-Path -LiteralPath $signingKey)) {
    Fail "signing key not found: $signingKey; run 1-keygen.ps1 first (the build signs the manifest at packaging time)"
}

# 1. Build: install.cmd installs the modules and copies the runtime into %PW_HOME%\lib
if (-not $SkipBuild) {
    Write-Host '[pw-build] building the framework (about 9 minutes)...' -ForegroundColor Cyan
    $installCmd = Join-Path $FrameworkRoot 'install.cmd'
    if (-not (Test-Path -LiteralPath $installCmd)) { Fail "install.cmd not found in $FrameworkRoot" }
    Push-Location -LiteralPath $FrameworkRoot
    try {
        & $installCmd
        $buildCode = $LASTEXITCODE
    } finally {
        Pop-Location
    }
    if ($buildCode -ne 0) { Fail "build failed with exit code $buildCode (check the signing key at $signingKey)" }
}

# 2. Locate the distribution produced by this build
$targetDir = Join-Path $FrameworkRoot 'pw-cli\target'
$archives = @(Get-ChildItem -Path $targetDir -Filter 'pw-mcp-*-dist.zip' -File -ErrorAction SilentlyContinue)
if ($archives.Count -eq 0) { Fail "pw-mcp-*-dist.zip not found under $targetDir; run a build first" }
if ($archives.Count -gt 1) { Fail 'several distributions in target; run a clean build' }
$archive = $archives[0]

if ($archive.Name -notmatch '^pw-mcp-(?<v>\d+\.\d+\.\d+)-dist\.zip$') { Fail "unexpected package name: $($archive.Name)" }
$version = $Matches['v']

# 3. Signature files must be inside the package, otherwise it is not shippable
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [IO.Compression.ZipFile]::OpenRead($archive.FullName)
try {
    $entries = $zip.Entries | Where-Object { $_.FullName -notlike 'lib/*' -and -not $_.FullName.EndsWith('/') } |
        ForEach-Object { $_.FullName }
} finally {
    $zip.Dispose()
}
$required = @('classpath.txt', 'config/pw-mcp.config.template.json', 'manifest.json', 'manifest.json.sig', 'SHA256SUMS', 'bin/pw-mcp', 'bin/pw-mcp.cmd')
$missing = @($required | Where-Object { $entries -notcontains $_ })
if ($missing.Count -gt 0) {
    Fail ("the distribution is missing files: {0} (without manifest.json.sig it is unusable, do not ship it)" -f ($missing -join ', '))
}

# 4. Assemble the delivery directory
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$distZip = Join-Path $OutDir $archive.Name
Copy-Item -LiteralPath $archive.FullName -Destination $distZip -Force
$hash = (Get-FileHash -LiteralPath $distZip -Algorithm SHA256).Hash.ToLower()
Set-Content -LiteralPath "$distZip.sha256" -Value "$hash  $($archive.Name)" -Encoding ascii -NoNewline

$libDir = Join-Path $PwHome 'lib'
$jarCount = @(Get-ChildItem -Path $libDir -Filter '*.jar' -File -ErrorAction SilentlyContinue).Count
if ($jarCount -eq 0) { Fail "runtime is empty: $libDir; build once without -SkipBuild" }
$libZip = Join-Path $OutDir "pw-lib-$version.zip"
if (Test-Path -LiteralPath $libZip) { Remove-Item -LiteralPath $libZip -Force }
Compress-Archive -Path "$libDir\*" -DestinationPath $libZip -CompressionLevel Fastest

$publicKey = Join-Path $PwHome 'mcp-trust\pw-mcp-dist-public.key'
if (-not (Test-Path -LiteralPath $publicKey)) {
    Fail "public key missing: $publicKey (packages signed by the private key need it for verification)"
}
Copy-Item -LiteralPath $publicKey -Destination (Join-Path $OutDir 'pw-mcp-dist-public.key') -Force

# 5. Manifest
Write-Host ''
Write-Host "[pw-build] version $version is ready: $OutDir" -ForegroundColor Green
Write-Host ("  sha256={0}" -f $hash)
Get-ChildItem -LiteralPath $OutDir | ForEach-Object {
    Write-Host ("  {0,-32} {1,12:N0}  {2}" -f $_.Name, $_.Length, $_.LastWriteTime.ToString('MM-dd HH:mm'))
}
Write-Host ''
Write-Host 'These four files must ship together at the same version; leaving one out makes the package uninstallable.' -ForegroundColor Yellow
Write-Host 'Next: 3-install.ps1 in the business repo' -ForegroundColor Cyan
exit 0