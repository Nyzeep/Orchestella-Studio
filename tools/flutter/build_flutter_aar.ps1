<#
.SYNOPSIS
  Incremental build script for Orchestella Flutter Add-to-App AARs.
  Outputs to orchestella_flutter/build/host/outputs/repo for Gradle's
  FAIL_ON_PROJECT_REPOS-compatible local Maven repository.
#>
param(
    [switch]$DebugOnly,
    [switch]$NoRelease,
    [switch]$RunPigeon,
    [switch]$UseAliyunMirror
)

$ErrorActionPreference = "Stop"
$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$repoRoot = Split-Path -Parent (Split-Path -Parent $scriptDir)

# Windows impellerc crashes on non-ASCII paths (e.g. Chinese workspace directories).
# Transparently mount a per-worktree ASCII NTFS junction pointing to the exact $repoRoot.
$localRoot = if ($env:ORCHESTELLA_LOCAL_ROOT) { $env:ORCHESTELLA_LOCAL_ROOT } else { Join-Path ([System.IO.Path]::GetPathRoot($scriptDir)) "orchestella-local" }
$sha256 = [System.Security.Cryptography.SHA256]::Create()
try {
    $repoBytes = [System.Text.Encoding]::UTF8.GetBytes($repoRoot.TrimEnd('\', '/').ToLowerInvariant())
    $repoHash = ([System.BitConverter]::ToString($sha256.ComputeHash($repoBytes)) -replace '-', '').Substring(0, 8).ToLowerInvariant()
} finally {
    $sha256.Dispose()
}
$asciiJunction = Join-Path $localRoot "wt-flutter-$repoHash"
$usedAsciiJunction = $false
if ($repoRoot -match "[^\x00-\x7F]") {
    $usedAsciiJunction = $true
    $normalizedRepoRoot = [System.IO.Path]::GetFullPath($repoRoot).TrimEnd('\', '/')
    if (Test-Path -LiteralPath $asciiJunction) {
        $existingItem = Get-Item -LiteralPath $asciiJunction -Force
        $existingTarget = $existingItem.Target
        if ($existingTarget -is [array]) { $existingTarget = $existingTarget[0] }
        $normalizedTarget = if ($existingTarget) { [System.IO.Path]::GetFullPath($existingTarget).TrimEnd('\', '/') } else { "" }
        if ($normalizedTarget -ne $normalizedRepoRoot) {
            Write-Host "[orchestella-flutter] Updating stale junction $asciiJunction ($normalizedTarget -> $normalizedRepoRoot)"
            cmd /c "rmdir `"$asciiJunction`"" | Out-Null
            if (Test-Path -LiteralPath $asciiJunction) {
                throw "Failed to remove mismatched junction at $asciiJunction"
            }
        }
    }
    if (-not (Test-Path -LiteralPath $asciiJunction)) {
        New-Item -ItemType Directory -Force -Path (Split-Path -Parent $asciiJunction) | Out-Null
        cmd /c "mklink /J `"$asciiJunction`" `"$repoRoot`"" | Out-Null
        if ($LASTEXITCODE -ne 0) { throw "Failed to create ASCII junction at $asciiJunction" }
    }
    $flutterDir = Join-Path $asciiJunction "orchestella_flutter"
} else {
    $flutterDir = Join-Path $repoRoot "orchestella_flutter"
}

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

    # pub get can recreate the disposable standalone host with Flutter's logo.
    # Keep local runs branded; an AAR-only checkout need not have a host app.
    if (Test-Path -LiteralPath (Join-Path $flutterDir ".android\app\src\main\AndroidManifest.xml")) {
        & (Join-Path $scriptDir "sync_host_branding.ps1") -FlutterDir $flutterDir
    }

    # Align generated Flutter module .android/Flutter/build.gradle with Orchestella's
    # pinned compileSdk (36) and installed NDK (27.0.12077973) so Gradle never stalls
    # attempting an interactive sdkmanager NDK download.
    $flutterBuildGradle = Join-Path $flutterDir ".android\Flutter\build.gradle"
    if (Test-Path $flutterBuildGradle) {
        $gradleText = Get-Content -Raw -Path $flutterBuildGradle
        $gradleText = $gradleText -replace 'compileSdk\s*=\s*flutter\.compileSdkVersion', 'compileSdk = 36'
        $gradleText = $gradleText -replace 'ndkVersion\s*=\s*flutter\.ndkVersion', 'ndkVersion = "27.0.12077973"'
        Set-Content -Path $flutterBuildGradle -Value $gradleText -NoNewline
    }

    if ($UseAliyunMirror) {
        $rootAndroidGradle = Join-Path $flutterDir ".android\build.gradle"
        if (Test-Path $rootAndroidGradle) {
            $rootText = Get-Content -Raw -Path $rootAndroidGradle
            if ($rootText -notmatch "maven\.aliyun\.com") {
                $mirrorBlock = "repositories {`n        maven { url = uri(`"https://maven.aliyun.com/repository/google`") }`n        maven { url = uri(`"https://maven.aliyun.com/repository/public`") }"
                $rootText = $rootText -replace 'repositories\s*\{', $mirrorBlock
                Set-Content -Path $rootAndroidGradle -Value $rootText -NoNewline
            }
        }
    }

    # When building through a Windows NTFS ASCII junction, Gradle canonicalizes
    # snapshot outputs to the real non-ASCII path while flutter_assets records
    # the junction path in .dart_tool/flutter_build/<id>/outputs.json. On the
    # next incremental build after any Dart edit, flutter assemble prunes all
    # mismatched-prefix entries from the shared physical directory, leaving an
    # AAR with only isolate/vm_snapshot_data + kernel_blob.bin (the R14 w0211
    # blank circular icon bug). Clear the build_system cache before assembling.
    if ($usedAsciiJunction) {
        foreach ($staleDir in @(
            (Join-Path $flutterDir ".dart_tool\flutter_build"),
            (Join-Path $flutterDir ".android\Flutter\build\intermediates\flutter"),
            (Join-Path $flutterDir ".android\Flutter\build\intermediates\assets")
        )) {
            if (Test-Path -LiteralPath $staleDir) {
                Remove-Item -LiteralPath $staleDir -Recurse -Force
            }
        }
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

    # Guard against partial/empty flutter_assets AARs (e.g., R14 w0211 missing
    # MaterialIcons and distro SVGs, which rendered blank circular icon stubs).
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $aarBase = Join-Path $flutterDir "build\host\outputs\repo\io\github\nyzeep\orchestella\orchestella_flutter"
    $modes = if ($DebugOnly) { @("debug") } elseif ($NoRelease) { @("debug", "profile") } else { @("debug", "profile", "release") }
    $requiredAssets = @(
        "assets/flutter_assets/fonts/MaterialIcons-Regular.otf",
        "assets/flutter_assets/assets/icons/oe3_distro_archlinux.svg",
        "assets/flutter_assets/AssetManifest.bin"
    )
    foreach ($mode in $modes) {
        $aarPath = Join-Path $aarBase "flutter_$mode\1.0\flutter_${mode}-1.0.aar"
        if (-not (Test-Path -LiteralPath $aarPath)) {
            throw "Expected Flutter AAR missing after build: $aarPath"
        }
        $zip = [System.IO.Compression.ZipFile]::OpenRead($aarPath)
        try {
            $entries = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::Ordinal)
            foreach ($entry in $zip.Entries) { [void]$entries.Add($entry.FullName) }
            $missing = @($requiredAssets | Where-Object { -not $entries.Contains($_) })
            if ($missing.Count -gt 0) {
                throw "Flutter AAR $aarPath is missing required flutter_assets ($($missing -join ', ')); aborting to prevent blank icon placeholders."
            }
        } finally {
            $zip.Dispose()
        }
    }
    Write-Host "[orchestella-flutter] Verified required flutter_assets in $($modes -join ', ') AAR(s)."
} finally {
    Pop-Location
}
