# Copies the latest Phone NAS source code into this GitHub folder.
# Run it, then commit and push:   .\sync.ps1 ; git add -A ; git commit -m "Update" ; git push
# Secrets (signing keystore, keystore.properties, local.properties), builds and node_modules are never copied.
$ErrorActionPreference = 'Stop'
$here = $PSScriptRoot
$apps = Split-Path $here -Parent

function Copy-Tree($from, $to, $xd, $xf) {
  robocopy $from $to /MIR /NFL /NDL /NJH /NJS /NP /XD $xd /XF $xf | Out-Null
  if ($LASTEXITCODE -ge 8) { throw "Copy failed: $from" }
}

# Android app
Copy-Tree "$apps\PhoneNAS" "$here\android" `
  @('.git', '.gradle', '.kotlin', '.claude', '.idea', 'build', 'relay-worker', 'captures') `
  @('*.keystore', '*.jks', 'keystore.properties', 'local.properties', '*.bin', '*.apk', '*.aab', '*.log')

# Internet relay (Cloudflare Worker)
Copy-Tree "$apps\PhoneNAS\relay-worker" "$here\relay-worker" `
  @('node_modules', '.wrangler') @('.dev.vars', '*.log')

# Windows app (build-tools holds copied Windows SDK programs: only its README is kept)
Copy-Tree "$apps\PhoneNAS-Windows" "$here\windows" `
  @('.git', 'node_modules', 'dist', 'build-tools', '.claude') `
  @('*.exe', '*.appx', '*.msix', '*.blockmap', 'STORE-SUBMISSION.txt', '*.log')
New-Item -ItemType Directory -Force "$here\windows\build-tools" | Out-Null
Copy-Item "$apps\PhoneNAS-Windows\build-tools\README.txt" "$here\windows\build-tools\README.txt" -Force

# Safety check: refuse to continue if a secret slipped in
$bad = Get-ChildItem $here -Recurse -File -Include *.keystore, *.jks, keystore.properties, local.properties, .dev.vars -ErrorAction SilentlyContinue |
  Where-Object { $_.FullName -notmatch '\\\.git\\' }
if ($bad) { $bad | ForEach-Object { Write-Host "SECRET FOUND: $($_.FullName)" -ForegroundColor Red }; throw 'Remove these before committing.' }
Write-Host 'Synced android, relay-worker and windows.' -ForegroundColor Green
