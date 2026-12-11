<#
.SYNOPSIS
  Process-scoped environment loader for project-isolated Flutter 3.50.2 (Dart 3.14.2).
  Never mutates global Windows PATH or user profile environment variables.
#>
param(
    [string]$LocalRoot = $(if ($env:ORCHESTELLA_LOCAL_ROOT) { $env:ORCHESTELLA_LOCAL_ROOT } else { Join-Path ([System.IO.Path]::GetPathRoot($PSScriptRoot)) "orchestella-local" }),
    [string]$FlutterRoot = "",
    [string]$PubCache = "",
    [string]$AsciiTemp = ""
)

if (-not $FlutterRoot) { $FlutterRoot = Join-Path $LocalRoot "flutter-3.50.2" }
if (-not $PubCache) { $PubCache = Join-Path $LocalRoot "pub-cache" }
if (-not $AsciiTemp) { $AsciiTemp = Join-Path $LocalRoot "tmp" }

if (-not (Test-Path (Join-Path $FlutterRoot "bin\flutter.bat"))) {
    throw "Project-isolated Flutter SDK not found at $FlutterRoot. Install Flutter 3.50.2 first."
}

New-Item -ItemType Directory -Force -Path $PubCache, $AsciiTemp | Out-Null

$env:FLUTTER_ROOT = $FlutterRoot
$env:PUB_CACHE = $PubCache
$env:TEMP = $AsciiTemp
$env:TMP = $AsciiTemp
$env:FLUTTER_SUPPRESS_ANALYTICS = "true"
$env:GRADLE_OPTS = "-Dhttps.protocols=TLSv1.2 -Djdk.tls.client.protocols=TLSv1.2"
$env:PATH = "$(Join-Path $FlutterRoot 'bin');$env:PATH"

Write-Host "[orchestella-flutter] Process-scoped Flutter loaded: $FlutterRoot (PUB_CACHE=$PubCache, TEMP=$AsciiTemp)"
