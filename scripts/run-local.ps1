$ErrorActionPreference = 'Stop'
$serviceRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$environmentFile = Join-Path $serviceRoot '.env'
if (-not (Test-Path -LiteralPath $environmentFile)) {
    throw 'Create checkout-service/.env from .env.example first.'
}
foreach ($line in [System.IO.File]::ReadAllLines($environmentFile)) {
    $entry = $line.Trim()
    if ($entry.Length -eq 0 -or $entry.StartsWith('#')) { continue }
    if ($entry -notmatch '^([A-Z][A-Z0-9_]*)=(.*)$') {
        throw 'Invalid .env entry. Use KEY=value on each line.'
    }
    [Environment]::SetEnvironmentVariable($Matches[1], $Matches[2], 'Process')
}
Push-Location $serviceRoot
try {
    & mvn spring-boot:run
    if ($LASTEXITCODE -ne 0) { throw "Checkout exited with code $LASTEXITCODE" }
} finally {
    Pop-Location
}
