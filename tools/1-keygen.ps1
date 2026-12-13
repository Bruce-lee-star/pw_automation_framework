[CmdletBinding()]
param(
    # Runtime home that holds the signing material (defaults to ~\.pw)
    [string]$PwHome = "$env:USERPROFILE\.pw",

    # Where to drop a copy of the public key (defaults to this script's directory)
    [string]$CopyPublicKeyTo,

    # Regenerate even when a pair already exists (invalidates every shipped package)
    [switch]$Force
)

$ErrorActionPreference = 'Stop'

function Fail([string]$message) {
    Write-Host "[pw-keygen] failed: $message" -ForegroundColor Red
    exit 1
}

$signingDir = Join-Path $PwHome 'signing'
$trustDir = Join-Path $PwHome 'mcp-trust'
$privateKey = Join-Path $signingDir 'pw-mcp-dist-private.key'
$publicKey = Join-Path $trustDir 'pw-mcp-dist-public.key'

New-Item -ItemType Directory -Force -Path $signingDir, $trustDir | Out-Null

if ((Test-Path -LiteralPath $privateKey) -and -not $Force) {
    Write-Host "[pw-keygen] a signing key is already in place, keeping it: $privateKey" -ForegroundColor Yellow
    if (-not (Test-Path -LiteralPath $publicKey)) {
        Fail "the public key is missing while the private key exists ($publicKey). Restore it from a backup, or pass -Force to create a new pair - every package then has to be re-signed and re-published"
    }
} else {
    Write-Host '[pw-keygen] generating a 3072-bit RSA key pair...' -ForegroundColor Cyan
    $rsa = [System.Security.Cryptography.RSA]::Create(3072)
    try {
        if (-not $rsa.PSObject.Methods['ExportPkcs8PrivateKey']) {
            Fail 'this PowerShell host cannot export PKCS#8 (needs PowerShell 7 / .NET 6+); run the script with pwsh'
        }
        [Convert]::ToBase64String($rsa.ExportPkcs8PrivateKey()) |
            Set-Content -LiteralPath $privateKey -NoNewline -Encoding ascii
        [Convert]::ToBase64String($rsa.ExportSubjectPublicKeyInfo()) |
            Set-Content -LiteralPath $publicKey -NoNewline -Encoding ascii
    } finally {
        $rsa.Dispose()
    }
    Write-Host '[pw-keygen] key pair written' -ForegroundColor Green
}

# The setup script ships the public key next to itself, so a copy belongs in tools\
if (-not $CopyPublicKeyTo) { $CopyPublicKeyTo = $PSScriptRoot }
$targetCopy = Join-Path $CopyPublicKeyTo 'pw-mcp-dist-public.key'
if ((Resolve-Path -LiteralPath $CopyPublicKeyTo).ProviderPath -ne (Resolve-Path -LiteralPath $trustDir).ProviderPath) {
    $same = (Test-Path -LiteralPath $targetCopy) -and
        ((Get-FileHash -LiteralPath $targetCopy).Hash -eq (Get-FileHash -LiteralPath $publicKey).Hash)
    if ($same) {
        Write-Host "[pw-keygen] public key copy is already current: $targetCopy"
    } else {
        Copy-Item -LiteralPath $publicKey -Destination $targetCopy -Force
        Write-Host "[pw-keygen] public key copied to $targetCopy"
    }
}

$privateSize = (Get-Item -LiteralPath $privateKey).Length
$publicSize = (Get-Item -LiteralPath $publicKey).Length
Write-Host ''
Write-Host 'Signing material:'
Write-Host ("  private  {0,-64} {1,6:N0} B  (never commit, never ship)" -f $privateKey, $privateSize)
Write-Host ("  public   {0,-64} {1,6:N0} B  (safe to ship)" -f $publicKey, $publicSize)
Write-Host ''
Write-Host 'Next: 2-build.ps1' -ForegroundColor Cyan
exit 0