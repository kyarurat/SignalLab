#Requires -Version 7.2
# Windows / JDK 17. No Gradle cache, installed Android SDK or connected phone is needed.
[CmdletBinding()]
param(
    [string] $ToolsDir = (Join-Path $PSScriptRoot '.tools'),
    [string] $DebugKeystore = $env:SIGNALLAB_DEBUG_KEYSTORE,
    [switch] $Legacy,
    [switch] $PrepareOnly
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
$tools = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($ToolsDir)
$outputDir = Join-Path $PSScriptRoot 'out'
foreach ($dir in @($tools, $outputDir)) {
    [void][IO.Directory]::CreateDirectory($dir)
}

function Invoke-BuildTool([string] $Program, [string[]] $Arguments) {
    & $Program @Arguments
    if ($LASTEXITCODE -ne 0) {
        throw "Build step failed ($LASTEXITCODE) -- $Program $($Arguments[0])"
    }
}

function Get-VerifiedTool([string] $Url, [string] $Hash) {
    $file = Join-Path $tools ([IO.Path]::GetFileName($Url))
    if (!(Test-Path -LiteralPath $file -PathType Leaf)) {
        Write-Host "Downloading $Url"
        $temp = "$file.$([guid]::NewGuid().ToString('N')).part"
        Invoke-BuildTool 'curl.exe' @('--proto', '=https', '--proto-redir', '=https', '--retry', '2',
            '--fail', '--silent', '--show-error', '--location', '--output', $temp, $Url)
        if ((Get-FileHash -LiteralPath $temp).Hash -ne $Hash) { throw "Bad SHA-256 for $temp" }
        [IO.File]::Move($temp, $file)
    }
    if ((Get-FileHash -LiteralPath $file).Hash -ne $Hash) { throw "Bad SHA-256 for $file" }
    return $file
}

function Expand-ToolFiles([string] $File, [string] $Prefix, [string[]] $Names, [string] $ArchiveDir = $Prefix) {
    $zip = [IO.Compression.ZipFile]::OpenRead($File)
    try {
        foreach ($name in $Names) {
            $entry = if ($ArchiveDir) { $zip.GetEntry("$ArchiveDir/$name") } else { $zip.GetEntry($name) }
            if (!$entry) { throw "Missing $name in $File" }
            $path = Join-Path $tools "$Prefix/$name"
            [void][IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($path))
            if (Test-Path -LiteralPath $path -PathType Leaf) {
                $stream = $entry.Open()
                try { $expected = (Get-FileHash -InputStream $stream).Hash } finally { $stream.Dispose() }
                if ((Get-FileHash -LiteralPath $path).Hash -eq $expected) { continue }
            }
            [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $path, $true)
        }
    } finally {
        $zip.Dispose()
    }
}

function Get-LibXposedJar([string] $Artifact, [string] $Hash) {
    $version = '102.0.0'
    $path = "$Artifact/$version/$Artifact-$version.aar"
    $aar = Get-VerifiedTool "https://repo.maven.apache.org/maven2/io/github/libxposed/$path" $Hash
    $folder = "libxposed/$version/$Artifact"
    Expand-ToolFiles $aar $folder @('classes.jar') ''
    return Join-Path $tools "$folder/classes.jar"
}

$jdk = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin' } else { Split-Path (Get-Command javac.exe).Source }
foreach ($name in @('java', 'javac', 'jar', 'keytool')) {
    if (!(Test-Path -LiteralPath "$jdk\$name.exe")) { throw "JDK 17 is required. Check JAVA_HOME. Missing $jdk\$name.exe" }
}
$sdkRepo = 'https://dl.google.com/android/repository'
$serviceJars = @()
if ($Legacy) {
    $flavor = 'legacy'
    $compileSdk = '36'
    $platform = Get-VerifiedTool "$sdkRepo/platform-36_r02.zip" '37607369A28C5B640B3A7998868D45898EBCB777565A0E85F9ACF36F29631D2E'
    $xposedJar = Get-VerifiedTool 'https://api.xposed.info/de/robv/android/xposed/api/82/api-82.jar' 'F48C635F1C7469FDEC0E00AD2EA0B7A6B2F5B55065784A35B7CA3A84615E8E25'
} else {
    $flavor = 'modern'
    # The API 102 AARs declare minCompileSdk=37. App minSdk/targetSdk stay in the manifest.
    $compileSdk = '37.0'
    $platform = Get-VerifiedTool "$sdkRepo/platform-37.0_r02.zip" '840B23E827F96E64AEA4C89A1194AAC3DC5F6BAD37EDB231C5C795D890330E8D'
    $xposedJar = Get-LibXposedJar 'api' '423484A6E1807E7A423C4B88FCD8176D104318259D91791877FED88FE91479D0'
    $serviceJars = @(
        Get-LibXposedJar 'service' 'A665E4AF4638924047F5D5CB610553E15BC2C0EA2CE64A27AFB6DEE257FF014C'
        Get-LibXposedJar 'interface' '4E0B76D6050BE1D3DC0D35525180AD7D9B60A47FD8D8FE1D18C2BDC840BE9DDB'
    )
}
$buildTools = Get-VerifiedTool "$sdkRepo/build-tools_r36_windows.zip" 'AA1095CB14D83E483818A748A2C06FAAEB8E601561B06A356A119A1B2CA280D3'
Expand-ToolFiles $platform "android-$compileSdk" @('android.jar')
Expand-ToolFiles $buildTools 'android-16' @('aapt2.exe', 'lib/d8.jar', 'lib/apksigner.jar',
    'zipalign.exe', 'core-lambda-stubs.jar', 'libwinpthread-1.dll', 'NOTICE.txt')
$androidJar = Join-Path $tools "android-$compileSdk/android.jar"
$bt = Join-Path $tools 'android-16'
# The combined Android SDK supplies one copy of the common libraries, assets and native code.
# Credentials are entered on the phone and never passed to this build.
$amapVersion = '11.3.100_loc11.3.101_sea9.8.1'
$amapJar = Get-VerifiedTool "https://repo.maven.apache.org/maven2/com/amap/api/3dmap-location-search/$amapVersion/3dmap-location-search-$amapVersion.jar" '4A3BF1C9863A8853908CB8A5C9D0BF274D894DC3AFFCF0E38009402C8C2387A6'

if ($PrepareOnly) { Write-Host 'Build tools ready.'; return }

# Use the same user-local debug identity for SignalLab and SignalProbe.
# Keep private keys independent from the tool cache and the SDK's default debug key.
if ([string]::IsNullOrWhiteSpace($DebugKeystore)) {
    $DebugKeystore = Join-Path $HOME '.android/kyarurat-signals-debug.p12'
}
$keystore = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($DebugKeystore)
[void][IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($keystore))
# The two projects can be built concurrently, including on a clean machine.
$lock = [Threading.Mutex]::new($false, 'Local\KyaruRatSignalsDebugKey')
try {
    try { $acquired = $lock.WaitOne(60000) } catch [Threading.AbandonedMutexException] { $acquired = $true }
    if (!$acquired) { throw 'Timed out waiting for the shared debug key.' }
    try {
        if (!(Test-Path -LiteralPath $keystore)) {
            Invoke-BuildTool "$jdk\keytool.exe" @('-genkeypair', '-storetype', 'PKCS12', '-keystore', $keystore,
                '-alias', 'androiddebugkey', '-storepass', 'android', '-keypass', 'android', '-keyalg', 'RSA',
                '-keysize', '2048', '-validity', '10000', '-dname', 'CN=KyaruRat Signals Local Debug,O=SignalLab,C=CN')
        }
    } finally { $lock.ReleaseMutex() }
} finally { $lock.Dispose() }

function Build-SignalApk {
    $Name = 'module'
    $sourceDir = Join-Path $PSScriptRoot $Name
    $manifest = Join-Path $sourceDir 'AndroidManifest.xml'
    if (!(Test-Path -LiteralPath $manifest)) { throw "Missing $manifest" }
    [xml] $xml = Get-Content -LiteralPath $manifest -Raw -Encoding UTF8
    if ($xml.DocumentElement.GetAttribute('package') -cne 'top.kyarurat.signallab') {
        throw 'Expected package top.kyarurat.signallab in module/AndroidManifest.xml'
    }
    $sdk = $xml.SelectSingleNode('/manifest/uses-sdk')
    $minApi = if ($sdk -and $sdk.HasAttribute('android:minSdkVersion')) { [int]$sdk.GetAttribute('android:minSdkVersion') } else { 21 }

    # Isolate each invocation so deleted Java classes can never leak into the next APK.
    $work = Join-Path $PSScriptRoot ".build/$Name/$([guid]::NewGuid().ToString('N'))"
    foreach ($sub in @('generated', 'classes', 'dex')) {
        [void][IO.Directory]::CreateDirectory((Join-Path $work $sub))
    }
    if (!$Legacy) {
        # This script does not run Gradle's manifest merger. Use the libxposed
        # service authority but expose only our sender-checking provider.
        $app = $xml.SelectSingleNode('/manifest/application')
        foreach ($node in @($app.SelectNodes('meta-data'))) {
            if ($node.GetAttribute('android:name') -in 'xposedmodule','xposeddescription','xposedminversion','xposedscope') {
                [void]$app.RemoveChild($node)
            }
        }
        $android = 'http://schemas.android.com/apk/res/android'
        [void]$app.SetAttribute('label', $android, '@string/module_name')
        [void]$app.SetAttribute('description', $android, '@string/module_description')
        $provider = $xml.CreateElement('provider')
        [void]$provider.SetAttribute('name', $android, 'top.kyarurat.signallab.ScopeProvider')
        [void]$provider.SetAttribute('authorities', $android, 'top.kyarurat.signallab.XposedService')
        [void]$provider.SetAttribute('exported', $android, 'true')
        [void]$app.AppendChild($provider)
        $manifest = Join-Path $work 'AndroidManifest.xml'
        $xml.Save($manifest)
    }
    Write-Host "Building $Name ($flavor, Android $compileSdk, minSdk $minApi)"
    $aapt = Join-Path $bt 'aapt2.exe'
    $linkArgs = @('link', '--manifest', $manifest, '-I', $androidJar, '--java', "$work\generated", '-o', "$work\base.apk")
    if (Test-Path -LiteralPath "$sourceDir\res" -PathType Container) {
        Invoke-BuildTool $aapt @('compile', '--dir', "$sourceDir\res", '-o', "$work\resources.zip")
        $linkArgs += "$work\resources.zip"
    }
    Invoke-BuildTool $aapt $linkArgs

    $sources = @(Get-ChildItem -LiteralPath "$sourceDir\src", "$sourceDir\$flavor", "$work\generated" -Recurse -File -Filter '*.java' |
        Select-Object -ExpandProperty FullName)
    $javacArgs = @('-J-Duser.language=en', '-J-Dfile.encoding=UTF-8', '-encoding', 'UTF-8', '-source', '8', '-target', '8', '-proc:none',
        '-bootclasspath', "$androidJar;$bt\core-lambda-stubs.jar", '-d', "$work\classes")
    $dexArgs = @('-cp', "$bt\lib\d8.jar", 'com.android.tools.r8.D8', '--release', '--min-api', "$minApi",
        '--lib', $androidJar, '--output', "$work\dex")
    # Xposed is supplied by LSPosed at runtime. Never include API stubs in classes.jar.
    $javacArgs += @('-classpath', ((@($xposedJar,$amapJar) + $serviceJars) -join ';'))
    $dexArgs += @('--classpath', $xposedJar)
    Invoke-BuildTool "$jdk\javac.exe" ($javacArgs + $sources)
    Invoke-BuildTool "$jdk\jar.exe" @('cf', "$work\classes.jar", '-C', "$work\classes", '.')
    Invoke-BuildTool "$jdk\java.exe" ($dexArgs + @("$work\classes.jar", $amapJar) + $serviceJars)
    if (!(Test-Path -LiteralPath "$work\dex\classes.dex")) { throw 'D8 produced no classes.dex' }
    # AAPT2 on Windows can use backslashes for nested assets. jar preserves APK-style slashes.
    Push-Location -LiteralPath $work
    try {
        Invoke-BuildTool "$jdk\jar.exe" @('xf', $amapJar, 'assets/', 'lib/')
        Copy-Item -LiteralPath "$sourceDir\assets\panel" -Destination "$work\assets" -Recurse -Force
        if ($Legacy) { Copy-Item -LiteralPath "$sourceDir\assets\xposed_init" -Destination "$work\assets" }
    } finally { Pop-Location }
    $packArgs = @('uf', "$work\base.apk", '-C', "$work\dex", '.', '-C', $work, 'assets', '-C', $work, 'lib')
    if (!$Legacy) { $packArgs += @('-C', "$sourceDir\modern", 'META-INF/xposed') }
    Invoke-BuildTool "$jdk\jar.exe" $packArgs
    Invoke-BuildTool "$bt\zipalign.exe" @('4', "$work\base.apk", "$work\aligned.apk")
    $signer = @('-jar', "$bt\lib\apksigner.jar")
    Invoke-BuildTool "$jdk\java.exe" ($signer + @('sign', '--ks', $keystore, '--ks-key-alias', 'androiddebugkey',
        '--ks-pass', 'pass:android', '--v4-signing-enabled', 'false', '--out', "$work\signed.apk", "$work\aligned.apk"))
    Invoke-BuildTool "$jdk\java.exe" ($signer + @('verify', "$work\signed.apk"))
    Invoke-BuildTool "$bt\zipalign.exe" @('-c', '4', "$work\signed.apk")
    $dest = Join-Path $outputDir $(if ($Legacy) { 'module-legacy.apk' } else { 'module.apk' })
    [IO.File]::Copy("$work\signed.apk", $dest, $true)
    Write-Host "Verified $dest"
}

Build-SignalApk
