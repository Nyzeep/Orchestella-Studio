<#
.SYNOPSIS
  Replace the Flutter template launcher in the generated standalone Android host.
  This is NOT the native Orchestella application or the embedded Flutter AAR.
.EXAMPLE
  # From orchestella_flutter, after generating or refreshing .android:
  flutter pub get
  ../tools/flutter/sync_host_branding.ps1
  flutter run --no-pub
#>
param(
    [string]$FlutterDir = "$PSScriptRoot\..\..\orchestella_flutter",
    [switch]$Check
)

$ErrorActionPreference = "Stop"
$source = Join-Path $PSScriptRoot "..\..\app\src\main\res"
$hostMain = Join-Path $FlutterDir ".android\app\src\main"
$manifestFile = Join-Path $hostMain "AndroidManifest.xml"
if (-not (Test-Path -LiteralPath $manifestFile -PathType Leaf)) {
    throw "Generated standalone host not found. Run flutter pub get in the module first."
}
[xml]$manifest = Get-Content -LiteralPath $manifestFile -Raw -Encoding UTF8
if ($manifest.manifest.package -ne "io.github.nyzeep.orchestella.orchestella_flutter.host" -or
    $manifest.manifest.application.GetAttribute("icon", "http://schemas.android.com/apk/res/android") -ne "@mipmap/ic_launcher") {
    throw "Unexpected standalone host or launcher resource; refusing to change it."
}

# Android 12+ uses the launcher on its system splash. Keep the adaptive icon and
# all its layers together; the legacy icon covers older standalone API levels.
$resources = @("mipmap-anydpi-v26/ic_launcher.xml")
foreach ($density in "mdpi", "hdpi", "xhdpi", "xxhdpi", "xxxhdpi") {
    foreach ($layer in "ic_launcher", "ic_launcher_foreground", "ic_launcher_background", "ic_launcher_monochrome") {
        $resources += "mipmap-$density/$layer.png"
    }
}
$destination = Join-Path $hostMain "res"
foreach ($relative in $resources) {
    $asset = Join-Path $source $relative
    $target = Join-Path $destination $relative
    $hash = (Get-FileHash -LiteralPath $asset -Algorithm SHA256).Hash
    if ((Test-Path -LiteralPath $target -PathType Leaf) -and
        (Get-FileHash -LiteralPath $target -Algorithm SHA256).Hash -eq $hash) {
        continue
    }
    if ($Check) { throw "Missing or stale standalone launcher resource: $relative" }
    [IO.Directory]::CreateDirectory((Split-Path -Parent $target)) | Out-Null
    Copy-Item -LiteralPath $asset -Destination $target -Force
    if ((Get-FileHash -LiteralPath $target -Algorithm SHA256).Hash -ne $hash) {
        throw "Standalone launcher verification failed: $relative"
    }
}
Write-Host "[orchestella-flutter] Verified $($resources.Count) standalone launcher resources."
