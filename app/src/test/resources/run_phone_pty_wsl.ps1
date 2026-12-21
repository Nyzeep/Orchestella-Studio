# Compile only the phone bridge and its PTY test. Supply an existing debug
# bundleDebugClassesToRuntimeJar/classes.jar for the app's shared types.
# No Gradle execution, device access, downloads or shared build outputs.
param(
    [Parameter(Mandatory = $true)][string]$AppJar,
    [string]$AndroidHome = $env:ANDROID_HOME,
    [string]$GradleHome = $env:GRADLE_USER_HOME
)
$ErrorActionPreference = 'Stop'
if (!$GradleHome) { $GradleHome = Join-Path $HOME '.gradle' }
$cache = Join-Path $GradleHome 'caches/modules-2/files-2.1'
$app = (Resolve-Path -LiteralPath $AppJar).Path
$android = (Resolve-Path -LiteralPath (Join-Path $AndroidHome 'platforms/android-36/android.jar')).Path

function Get-PhoneTestJar([string]$Group, [string]$Module, [string]$Version) {
    $folder = Join-Path $cache "$Group/$Module/$Version"
    $jar = Get-ChildItem -LiteralPath $folder -Recurse -File -Filter "$Module-$Version.jar" |
        Select-Object -First 1
    if (!$jar) { throw "Missing cached $Module-$Version.jar" }
    return $jar.FullName
}

$stdlib = Get-PhoneTestJar org.jetbrains.kotlin kotlin-stdlib 2.2.21
$compiler = @(
    $stdlib
    Get-PhoneTestJar org.jetbrains.kotlin kotlin-compiler-embeddable 2.2.21
    Get-PhoneTestJar org.jetbrains.kotlin kotlin-script-runtime 2.2.21
    Get-PhoneTestJar org.jetbrains.kotlin kotlin-reflect 1.6.10
    Get-PhoneTestJar org.jetbrains.kotlin kotlin-daemon-embeddable 2.2.21
    Get-PhoneTestJar org.jetbrains.kotlinx kotlinx-coroutines-core-jvm 1.8.0
    Get-PhoneTestJar org.jetbrains annotations '13.0'
)
$deps = @(
    $stdlib
    $app
    Get-PhoneTestJar junit junit 4.13.2
    Get-PhoneTestJar org.hamcrest hamcrest-core 1.3
)

Push-Location -LiteralPath (Join-Path $PSScriptRoot '../../../..')
try {
    $main = 'app/src/main/java/io/github/nyzeep/orchestella'
    $test = 'app/src/test/java/io/github/nyzeep/orchestella'
    $out = "app/build/phone-pty-$([guid]::NewGuid().ToString('N')).jar"
    New-Item -ItemType Directory -Path 'app/build' -Force | Out-Null
    java -cp ($compiler -join ';') org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 17 `
        "-Xfriend-paths=$app" -classpath (($deps + $android) -join ';') -d $out `
        "$main/GuestFolderBridge.kt" "$main/PhoneFolder.kt" "$test/GuestFolderBridgeTest.kt"
    if ($LASTEXITCODE) { throw 'Kotlin compilation failed' }
    $linuxDeps = foreach ($file in $deps) {
        wsl.exe -u nobody --exec /usr/bin/wslpath -a -u $file
        if ($LASTEXITCODE) { throw 'WSL cannot resolve a classpath entry' }
    }
    $classpath = (@($out) + $linuxDeps) -join ':'
    foreach ($mode in 'fallback', '1') {
        $command = @('/usr/bin/env', 'SHELL=/bin/sh', "ORCHESTELLA_TEST_PHONE_MOUNT=$mode")
        if ($mode -eq '1') {
            Write-Output 'Testing the private PTY and FUSE mount in an isolated namespace'
            $command += @('/usr/bin/unshare', '-Urm')
        } else {
            Write-Output 'Testing the private PTY with mounting denied'
        }
        $command += @('/usr/bin/java', '-cp', $classpath, 'org.junit.runner.JUnitCore',
            'io.github.nyzeep.orchestella.GuestFolderBridgeTest')
        wsl.exe -u nobody --exec @command
        if ($LASTEXITCODE) { throw "Phone PTY test failed in mode $mode" }
    }
} finally {
    if ($out -and (Test-Path -LiteralPath $out)) { Remove-Item -LiteralPath $out }
    Pop-Location
}
