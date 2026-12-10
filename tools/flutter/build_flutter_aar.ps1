<#
.SYNOPSIS
  Incremental build script for Orchestella Flutter Add-to-App AARs.
  Outputs to orchestella_flutter/build/host/outputs/repo for Gradle's
  FAIL_ON_PROJECT_REPOS-compatible local Maven repository.
#>
param(
    [switch]$DebugOnly,
    [switch]$NoRelease,
    [switch]$RunPigeon
)

$ErrorActionPreference = "Stop"
$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$repoRoot = Split-Path -Parent (Split-Path -Parent $scriptDir)
$flutterDir = Join-Path $repoRoot "orchestella_flutter"

. (Join-Path $scriptDir "env.ps1")

Push-Location $flutterDir
try {
    if ($RunPigeon) {
        Write-Host "[orchestella-flutter] Running Pigeon codegen..."
        & dart run pigeon --input pigeons/orchestella_bridge.dart
        if ($LASTEXITCODE -ne 0) { throw "Pigeon codegen failed" }
    }

    & flutter pub get --offline 2>$null
    if ($LASTEXITCODE -ne 0) {
        & flutter pub get
        if ($LASTEXITCODE -ne 0) { throw "flutter pub get failed" }
    }

    $args = @("build", "aar", "--target-platform", "android-arm64", "--no-tree-shake-icons")
    if ($DebugOnly) {
        $args += @("--no-profile", "--no-release")
    } elseif ($NoRelease) {
        $args += @("--no-release")
    }
    Write-Host "[orchestella-flutter] Executing: flutter $($args -join ' ')"
    & flutter @args
    if ($LASTEXITCODE -ne 0) { throw "flutter build aar failed" }
} finally {
    Pop-Location
}
