$ErrorActionPreference = "Stop"
$parts = Get-ChildItem -LiteralPath $PSScriptRoot -Filter "Oreshnik-ubuntu-runtime.xapk.part*" -File | Sort-Object Name
if ($parts.Count -lt 2) { throw "Download all numbered XAPK parts into this folder first." }
$output = Join-Path $PSScriptRoot "Oreshnik-ubuntu-runtime.xapk"
$target = [System.IO.File]::Create($output)
try {
  foreach ($part in $parts) {
    $source = [System.IO.File]::OpenRead($part.FullName)
    try { $source.CopyTo($target) } finally { $source.Dispose() }
  }
} finally { $target.Dispose() }
$sumLine = Get-Content -LiteralPath (Join-Path $PSScriptRoot "XAPK-SHA256SUMS") |
  Where-Object { $_ -match '^[0-9a-fA-F]{64}\s+Oreshnik-ubuntu-runtime\.xapk$' } |
  Select-Object -First 1
if (-not $sumLine) { Remove-Item -LiteralPath $output -Force; throw "Expected XAPK checksum is missing." }
$expected = ($sumLine -split '\s+')[0].ToLowerInvariant()
$actual = (Get-FileHash -LiteralPath $output -Algorithm SHA256).Hash.ToLowerInvariant()
if ($actual -ne $expected) { Remove-Item -LiteralPath $output -Force; throw "XAPK SHA-256 verification failed." }
Write-Host "Created and verified: $output"
