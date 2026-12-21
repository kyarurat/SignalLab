#Requires -Version 7.2
# Offline regression for the APK built from this checkout. No Android SDK or phone needed.
param([string]$Apk = (Join-Path $PSScriptRoot 'out/module.apk'))
$ErrorActionPreference = 'Stop'

function Read-ApkEntry([string]$Name, [int]$Limit = [int]::MaxValue) {
    $entry = $zip.GetEntry($Name)
    if (!$entry -or !$entry.Length) { throw "Missing or empty APK entry: $Name" }
    $reader = [IO.BinaryReader]::new($entry.Open())
    try { return ,$reader.ReadBytes([Math]::Min($Limit, [int]$entry.Length)) }
    finally { $reader.Dispose() }
}

# Follow class_defs -> type_ids -> string_ids. References alone do not count as packaged classes.
function Add-DexClasses([byte[]]$Dex) {
    $strings = [BitConverter]::ToInt32($Dex, 60)
    $types = [BitConverter]::ToInt32($Dex, 68)
    $count = [BitConverter]::ToInt32($Dex, 96)
    $offset = [BitConverter]::ToInt32($Dex, 100)
    $text = [Text.Encoding]::ASCII.GetString($Dex)
    for ($i = 0; $i -lt $count; $i++) {
        $type = [BitConverter]::ToInt32($Dex, ($offset + 32 * $i))
        $id = [BitConverter]::ToInt32($Dex, ($types + 4 * $type))
        $start = [BitConverter]::ToInt32($Dex, ($strings + 4 * $id))
        while ($Dex[$start++] -ge 128) {} # skip ULEB128 length
        $end = $text.IndexOf([char]0, $start)
        [void]$classes.Add($text.Substring($start, ($end - $start)))
    }
}

$zip = [IO.Compression.ZipFile]::OpenRead((Resolve-Path -LiteralPath $Apk).Path)
try {
    foreach ($asset in 'xposed_init','panel/index.html','panel/app.js','panel/style.css') {
        $source = [IO.File]::ReadAllBytes((Join-Path $PSScriptRoot "module/assets/$asset"))
        $actual = Read-ApkEntry "assets/$asset"
        if (![Linq.Enumerable]::SequenceEqual($source, $actual)) { throw "Stale or changed asset: $asset" }
    }
    if ([Text.Encoding]::UTF8.GetString((Read-ApkEntry 'assets/xposed_init')).Trim() -cne 'top.kyarurat.signallab.Hooks') {
        throw 'Unexpected Xposed entry point'
    }

    $files = @($zip.Entries | Where-Object Length -gt 0 | ForEach-Object FullName)
    foreach ($pattern in '^assets/ae/res\.zip$', '^assets/ae/GNaviConfig\.xml$', '^assets/map_assets/style_.+\.data$',
                          '^assets/map_assets/icons_.+\.data$', '^assets/icons_assets/icons_.+\.png$') {
        if (!($files -cmatch $pattern)) { throw "Missing map resources: $pattern" }
    }
    $machines = @{'armeabi-v7a'=40; 'arm64-v8a'=183}
    foreach ($abi in $machines.Keys) {
        foreach ($pattern in 'libapssdk\.so','libAMapSDK_MAP_v[0-9_]+\.so') {
            $names = @($files -cmatch "^lib/$abi/$pattern$")
            if ($names.Count -ne 1) { throw "Expected one $pattern for $abi" }
            $elf = Read-ApkEntry $names[0] 20
            if ([BitConverter]::ToUInt32($elf, 0) -ne 0x464c457f -or [BitConverter]::ToUInt16($elf, 18) -ne $machines[$abi]) {
                throw "Invalid ELF or wrong architecture for $abi"
            }
        }
    }

    $classes = [Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    foreach ($name in $files -cmatch '^classes[0-9]*\.dex$') { Add-DexClasses (Read-ApkEntry $name) }
    $pages = 'PanelActivity','CaptureActivity','PermissionsActivity','LocationSettingsActivity','SimulationMapActivity'
    $required = @('com/amap/api/location/AMapLocationClient','com/amap/api/location/APSService',
                  'com/amap/api/maps/MapView','com/amap/api/maps/AMap')
    foreach ($name in $pages + 'Hooks' + 'AmapSettings') { $required += "top/kyarurat/signallab/$name" }
    foreach ($name in $required) {
        if (!$classes.Contains("L$name;")) { throw "Missing class: $name" }
    }
    if ($classes.Contains('Lde/robv/android/xposed/XposedBridge;')) { throw 'Bundled Xposed API stubs' }

    # AXML stores ASCII names in either UTF-8 or UTF-16LE. Do not dump the manifest or Key values.
    $manifest = [Text.Encoding]::ASCII.GetString((Read-ApkEntry 'AndroidManifest.xml')).Replace([string][char]0, '')
    if ($manifest -match 'com\.amap\.api\.v2\.apikey') { throw 'Static AMap API Key metadata' }
    foreach ($name in $pages + 'com.amap.api.location.APSService') {
        if (!$manifest.Contains($name)) { throw "Missing manifest component: $name" }
    }
} finally { $zip.Dispose() }

# Guard the current Web/JS bridge and IPC entry points against adding a Key interface.
$java = 'module/src/top/kyarurat/signallab'
foreach ($file in 'web.mjs','module/assets/panel/app.js','module/assets/panel/index.html',"$java/PanelActivity.java","$java/PanelProvider.java") {
    $source = Get-Content -LiteralPath (Join-Path $PSScriptRoot $file) -Raw -Encoding utf8
    if ($source -match 'amap_private|AmapSettings\s*\.\s*(save|clear)|keyIf(Map)?Enabled|(?:api|amap|set|save|clear|location)[_.-]?key') {
        throw "Unexpected Key access in $file"
    }
}
Write-Host 'PASS: APK assets, ARM binaries, DEX classes, manifest and Web Key checks'
