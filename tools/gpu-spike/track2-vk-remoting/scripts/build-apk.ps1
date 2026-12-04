# Packages, 16KB-aligns, and signs io.github.nyzeep.orchestella.spike.vkremote APK
# using Android SDK build-tools 36.1.0 + temporary debug keystore in $env:TEMP.
param(
    [string]$HostDaemonSo = "",
    [string]$JniRunnerSo = "",
    [string]$OutDir = "$env:TEMP\w04-06-track2-apk"
)

$ErrorActionPreference = "Stop"

$Here = Split-Path -Parent $MyInvocation.MyCommand.Path
$Track2 = Split-Path -Parent $Here
$Repo = Resolve-Path (Join-Path $Track2 "..\..\..")
$WorkRoot = Resolve-Path (Join-Path $Repo "..")

$UmlKernel = Join-Path $WorkRoot "artifacts\uml-full-profile\build-a\linux-full"
$UmlStub   = Join-Path $WorkRoot "artifacts\uml-full-profile\build-a\stub_exe"
$UmlPasst  = Join-Path $Repo "app\src\main\jniLibs\arm64-v8a\libuml_passt.so"

$Sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { throw "Set ANDROID_HOME or ANDROID_SDK_ROOT" }
$Bt = Join-Path $Sdk "build-tools\36.1.0"
$AndroidJar = Join-Path $Sdk "platforms\android-36\android.jar"
$Aapt2 = Join-Path $Bt "aapt2.exe"
$D8 = Join-Path $Bt "d8.bat"
$Zipalign = Join-Path $Bt "zipalign.exe"
$Apksigner = Join-Path $Bt "apksigner.bat"
$JavaBin = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME "bin" } else { "" }
$Javac = if ($JavaBin -and (Test-Path (Join-Path $JavaBin "javac.exe"))) { Join-Path $JavaBin "javac.exe" } else { (Get-Command javac -ErrorAction Stop).Source }
$JavaExe = if ($JavaBin -and (Test-Path (Join-Path $JavaBin "java.exe"))) { Join-Path $JavaBin "java.exe" } else { (Get-Command java -ErrorAction Stop).Source }
$Keytool = if ($JavaBin -and (Test-Path (Join-Path $JavaBin "keytool.exe"))) { Join-Path $JavaBin "keytool.exe" } else { (Get-Command keytool -ErrorAction Stop).Source }

if (-not (Test-Path $OutDir)) { New-Item -ItemType Directory -Path $OutDir | Out-Null }
$ClassesDir = Join-Path $OutDir "classes"
$DexDir = Join-Path $OutDir "dex"
if (Test-Path $ClassesDir) { Remove-Item -Recurse -Force $ClassesDir }
if (Test-Path $DexDir) { Remove-Item -Recurse -Force $DexDir }
New-Item -ItemType Directory -Path $ClassesDir, $DexDir | Out-Null

# 1. Compile Java source
& $Javac --release 11 -classpath $AndroidJar -d $ClassesDir `
    (Join-Path $Track2 "apk\src\io\github\nyzeep\orchestella\spike\vkremote\SpikeActivity.java")
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

# 2. Dex
$ClassFiles = @(Get-ChildItem -Path $ClassesDir -Recurse -Filter "*.class" | ForEach-Object { $_.FullName })
& $D8 --min-api 30 --lib $AndroidJar --output $DexDir $ClassFiles
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

# 3. Link manifest
$BaseApk = Join-Path $OutDir "base.apk"
if (Test-Path $BaseApk) { Remove-Item -Force $BaseApk }
& $Aapt2 link --manifest (Join-Path $Track2 "apk\AndroidManifest.xml") `
    -I $AndroidJar -o $BaseApk --min-sdk-version 30 --target-sdk-version 36
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

# 4. Pack APK with ZIP_STORED native libs so zipalign -P 16 4 aligns all .so on 16 KB page boundaries
$UnalignedApk = Join-Path $OutDir "unaligned.apk"
if (Test-Path $UnalignedApk) { Remove-Item -Force $UnalignedApk }
$PackerJava = Join-Path $OutDir "PackApk.java"
$PackerSrc = @'
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

public class PackApk {
    static void addStored(ZipOutputStream zos, String name, byte[] data) throws IOException {
        ZipEntry e = new ZipEntry(name);
        e.setMethod(ZipEntry.STORED);
        e.setSize(data.length);
        e.setCompressedSize(data.length);
        CRC32 crc = new CRC32();
        crc.update(data);
        e.setCrc(crc.getValue());
        zos.putNextEntry(e);
        zos.write(data);
        zos.closeEntry();
    }
    static void addDeflated(ZipOutputStream zos, String name, byte[] data) throws IOException {
        ZipEntry e = new ZipEntry(name);
        e.setMethod(ZipEntry.DEFLATED);
        zos.putNextEntry(e);
        zos.write(data);
        zos.closeEntry();
    }
    public static void main(String[] args) throws Exception {
        Path baseApk = Paths.get(args[0]);
        Path dexPath = Paths.get(args[1]);
        Path outApk  = Paths.get(args[2]);
        try (ZipFile zf = new ZipFile(baseApk.toFile());
             ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(outApk))) {
            Enumeration<? extends ZipEntry> entries = zf.entries();
            while (entries.hasMoreElements()) {
                ZipEntry src = entries.nextElement();
                byte[] data = zf.getInputStream(src).readAllBytes();
                if (src.getMethod() == ZipEntry.STORED) addStored(zos, src.getName(), data);
                else addDeflated(zos, src.getName(), data);
            }
            addDeflated(zos, "classes.dex", Files.readAllBytes(dexPath));
            for (int i = 3; i + 1 < args.length; i += 2) {
                addStored(zos, args[i], Files.readAllBytes(Paths.get(args[i + 1])));
            }
        }
    }
}
'@
[System.IO.File]::WriteAllText($PackerJava, $PackerSrc, (New-Object System.Text.UTF8Encoding($false)))
& $JavaExe $PackerJava $BaseApk (Join-Path $DexDir "classes.dex") $UnalignedApk `
    "lib/arm64-v8a/libvk_remote_host.so" $HostDaemonSo `
    "lib/arm64-v8a/libspike_uml_runner.so" $JniRunnerSo `
    "lib/arm64-v8a/libuml_kernel.so" $UmlKernel `
    "lib/arm64-v8a/libuml_stub.so" $UmlStub `
    "lib/arm64-v8a/libuml_passt.so" $UmlPasst
if ($LASTEXITCODE -ne 0) { throw "PackApk.java failed" }

# 5. zipalign with 16 KB page alignment
$AlignedApk = Join-Path $OutDir "aligned.apk"
& $Zipalign -f -P 16 4 $UnalignedApk $AlignedApk
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

# 6. Ephemeral debug keystore
$Keystore = Join-Path $env:TEMP "w04-06-vkprobe-debug.keystore"
if (-not (Test-Path $Keystore)) {
    & $Keytool -genkeypair -v -keystore $Keystore -storepass android -alias androiddebugkey `
        -keypass android -keyalg RSA -keysize 2048 -validity 365 -dname "CN=SpikeDebug,O=Spike,C=US"
    if ($LASTEXITCODE -ne 0) { throw "keytool failed" }
}

# 7. Sign & verify
$SignedApk = Join-Path $OutDir "track2-spike.apk"
& $Apksigner sign --ks $Keystore --ks-pass pass:android --key-pass pass:android `
    --ks-key-alias androiddebugkey --out $SignedApk $AlignedApk
if ($LASTEXITCODE -ne 0) { throw "apksigner sign failed" }

& $Zipalign -c -P 16 4 $SignedApk
if ($LASTEXITCODE -ne 0) { throw "zipalign -c -P 16 4 verification failed" }

& $Apksigner verify --verbose $SignedApk
if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed" }

Write-Host "APK_BUILD_OK $SignedApk"
