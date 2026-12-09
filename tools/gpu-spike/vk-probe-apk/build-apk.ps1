# Packages, 16KB-aligns, and signs io.github.nyzeep.orchestella.spike.vkprobe APK
# using Android SDK build-tools 36.1.0 + temporary debug keystore in $env:TEMP.
param(
    [string]$NativeSoPath = "",
    [string]$OutDir = "$env:TEMP\w04-06-vk-probe-apk"
)

$ErrorActionPreference = "Stop"

$Here = Split-Path -Parent $MyInvocation.MyCommand.Path
$Sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { throw "Set ANDROID_HOME or ANDROID_SDK_ROOT" }
$Bt = Join-Path $Sdk "build-tools\36.1.0"
$AndroidJar = Join-Path $Sdk "platforms\android-36\android.jar"

$Aapt2 = Join-Path $Bt "aapt2.exe"
$D8 = Join-Path $Bt "d8.bat"
$Zipalign = Join-Path $Bt "zipalign.exe"
$Apksigner = Join-Path $Bt "apksigner.bat"
$JavaBin = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME "bin" } else { "" }
$Javac = if ($JavaBin -and (Test-Path (Join-Path $JavaBin "javac.exe"))) { Join-Path $JavaBin "javac.exe" } else { (Get-Command javac -ErrorAction Stop).Source }
$Keytool = if ($JavaBin -and (Test-Path (Join-Path $JavaBin "keytool.exe"))) { Join-Path $JavaBin "keytool.exe" } else { (Get-Command keytool -ErrorAction Stop).Source }

if (-not (Test-Path $OutDir)) { New-Item -ItemType Directory -Path $OutDir | Out-Null }
$ClassesDir = Join-Path $OutDir "classes"
$DexDir = Join-Path $OutDir "dex"
if (Test-Path $ClassesDir) { Remove-Item -Recurse -Force $ClassesDir }
if (Test-Path $DexDir) { Remove-Item -Recurse -Force $DexDir }
New-Item -ItemType Directory -Path $ClassesDir, $DexDir | Out-Null

# 1. Compile Java source
& $Javac --release 11 -classpath $AndroidJar -d $ClassesDir `
    (Join-Path $Here "src\io\github\nyzeep\orchestella\spike\vkprobe\ProbeActivity.java")
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

# 2. Convert class -> classes.dex
$ClassFiles = @(Get-ChildItem -Path $ClassesDir -Recurse -Filter "*.class" | ForEach-Object { $_.FullName })
& $D8 --min-api 30 --lib $AndroidJar --output $DexDir $ClassFiles
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

# 3. Link manifest into base APK
$BaseApk = Join-Path $OutDir "base.apk"
if (Test-Path $BaseApk) { Remove-Item -Force $BaseApk }
& $Aapt2 link --manifest (Join-Path $Here "AndroidManifest.xml") `
    -I $AndroidJar -o $BaseApk --min-sdk-version 30 --target-sdk-version 36
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

# 4. Assemble unaligned APK (store libvk_probe.so with ZIP_STORED for extractNativeLibs=false + 16KB align)
$UnalignedApk = Join-Path $OutDir "unaligned.apk"
if (Test-Path $UnalignedApk) { Remove-Item -Force $UnalignedApk }
$JavaExe = if ($JavaBin -and (Test-Path (Join-Path $JavaBin "java.exe"))) { Join-Path $JavaBin "java.exe" } else { (Get-Command java -ErrorAction Stop).Source }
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
        Path soPath = Paths.get(args[2]);
        Path outApk = Paths.get(args[3]);
        try (ZipFile zf = new ZipFile(baseApk.toFile());
             ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(outApk))) {
            Enumeration<? extends ZipEntry> entries = zf.entries();
            while (entries.hasMoreElements()) {
                ZipEntry src = entries.nextElement();
                byte[] data = zf.getInputStream(src).readAllBytes();
                if (src.getMethod() == ZipEntry.STORED) {
                    addStored(zos, src.getName(), data);
                } else {
                    addDeflated(zos, src.getName(), data);
                }
            }
            addDeflated(zos, "classes.dex", Files.readAllBytes(dexPath));
            addStored(zos, "lib/arm64-v8a/libvk_probe.so", Files.readAllBytes(soPath));
        }
    }
}
'@
[System.IO.File]::WriteAllText($PackerJava, $PackerSrc, (New-Object System.Text.UTF8Encoding($false)))
& $JavaExe $PackerJava $BaseApk (Join-Path $DexDir "classes.dex") $NativeSoPath $UnalignedApk
if ($LASTEXITCODE -ne 0) { throw "PackApk.java failed" }

# 5. zipalign with 16 KB page alignment for uncompressed .so
$AlignedApk = Join-Path $OutDir "aligned.apk"
& $Zipalign -f -P 16 4 $UnalignedApk $AlignedApk
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

# 6. Create ephemeral debug keystore in TEMP (never committed to git)
$Keystore = Join-Path $env:TEMP "w04-06-vkprobe-debug.keystore"
if (-not (Test-Path $Keystore)) {
    & $Keytool -genkeypair -v -keystore $Keystore -storepass android -alias androiddebugkey `
        -keypass android -keyalg RSA -keysize 2048 -validity 365 -dname "CN=SpikeDebug,O=Spike,C=US"
    if ($LASTEXITCODE -ne 0) { throw "keytool failed" }
}

# 7. Sign APK
$SignedApk = Join-Path $OutDir "vk-probe.apk"
& $Apksigner sign --ks $Keystore --ks-pass pass:android --key-pass pass:android `
    --ks-key-alias androiddebugkey --out $SignedApk $AlignedApk
if ($LASTEXITCODE -ne 0) { throw "apksigner sign failed" }

# 8. Verify 16 KB zipalign AND apksigner
& $Zipalign -c -P 16 4 $SignedApk
if ($LASTEXITCODE -ne 0) { throw "zipalign -c -P 16 4 verification failed" }

& $Apksigner verify --verbose $SignedApk
if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed" }

Write-Host "APK_BUILD_OK $SignedApk"
