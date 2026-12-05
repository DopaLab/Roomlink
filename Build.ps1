[CmdletBinding()]
param(
    [string]$AndroidSdk = $env:ANDROID_HOME,
    [string]$JavaHome = $env:JAVA_HOME,
    [string]$FFmpeg,
    [string]$KeyStore,
    [ValidateSet('Both', 'Windows', 'Android')]
    [string]$Target = 'Both',
    [ValidateSet('win-x64','win-arm64')]
    [string]$Platform = 'win-x64'
)
$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$release = Join-Path $root 'release'
$build = Join-Path ([IO.Path]::GetTempPath()) ('roomlink-build-' + [guid]::NewGuid().ToString('N'))
[void](New-Item -ItemType Directory -Path $release, $build -Force)
function Run([string]$Command, [string[]]$Arguments) {
    & $Command @Arguments
    if ($null -ne $LASTEXITCODE -and $LASTEXITCODE -ne 0) {
        throw "$Command exited with code $LASTEXITCODE"
    }
}

if ($Target -ne 'Android') {
    $windows = Join-Path $release $Platform
    $dotnet = Get-Command 'dotnet.exe' -ErrorAction SilentlyContinue
    $dotnetPath = if ($dotnet) { $dotnet.Source } else { Join-Path $env:ProgramFiles 'dotnet/dotnet.exe' }
    Run $dotnetPath @('publish', (Join-Path $root 'source/windows/Roomlink.csproj'), '-r', $Platform,
        '--self-contained', 'false', '-c', 'Release', '-o', $windows)
    foreach ($file in @('Set up FFmpeg.cmd', 'NAudio-LICENSE.txt', 'README.md')) {
        Copy-Item -LiteralPath (Join-Path $root $file) -Destination $windows
    }
    if ($FFmpeg) {
        Copy-Item -LiteralPath $FFmpeg -Destination (Join-Path $windows 'ffmpeg.exe')
    }
}

if ($Target -ne 'Windows') {
    if (-not $AndroidSdk) { $AndroidSdk = $env:ANDROID_SDK_ROOT }
    if (-not $AndroidSdk) { $AndroidSdk = Join-Path $env:LOCALAPPDATA 'Android/Sdk' }
    if (-not $JavaHome) { throw 'Set JAVA_HOME or pass -JavaHome with a JDK 17 or newer installation.' }
    $env:JAVA_HOME = $JavaHome
    $javaBin = Join-Path $JavaHome 'bin'
    $sdk = Get-ChildItem (Join-Path $AndroidSdk 'platforms') -Directory |
        Where-Object { $_.Name -match '^android-[0-9]+$' -and [int]$_.Name.Substring(8) -ge 32 -and (Test-Path (Join-Path $_.FullName 'android.jar')) } |
        Sort-Object { [int]$_.Name.Substring(8) } -Descending | Select-Object -First 1
    $tool = Get-ChildItem (Join-Path $AndroidSdk 'build-tools') -Directory |
        Where-Object { $_.Name -match '^[0-9]+\.[0-9]+\.[0-9]+$' -and (Test-Path (Join-Path $_.FullName 'aapt.exe')) -and (Test-Path (Join-Path $_.FullName 'zipalign.exe')) } |
        Sort-Object { [version]$_.Name } -Descending | Select-Object -First 1
    if (-not $sdk -or -not $tool) { throw 'Install the Android SDK platform 32 or newer and Android Build Tools.' }
    $android = Join-Path $root 'source/android'
    $jar = Join-Path $sdk.FullName 'android.jar'
    $obj = Join-Path $build 'classes'
    $dex = Join-Path $build 'dex'
    [void](New-Item -ItemType Directory -Path $obj, $dex)
    $unsigned = Join-Path $build 'unsigned.apk'
    $aligned = Join-Path $build 'aligned.apk'
    $signed = Join-Path $release 'Roomlink-TV.apk'
    $manifest = Join-Path $android 'AndroidManifest.xml'
    $sources = @(Get-ChildItem (Join-Path $android 'java') -Filter '*.java' -File -Recurse | ForEach-Object FullName)

    Run (Join-Path $tool.FullName 'aapt.exe') @('package', '-f', '-M', $manifest, '-I', $jar,
        '-S', (Join-Path $android 'res'), '-F', $unsigned, '--version-code', '5', '--version-name', '0.6')
    Run (Join-Path $javaBin 'javac.exe') (@('--release', '8', '-classpath', $jar, '-d', $obj) + $sources)
    $classes = @(Get-ChildItem $obj -Filter '*.class' -File -Recurse | ForEach-Object FullName)
    $java = Join-Path $javaBin 'java.exe'
    Run $java (@('-cp', (Join-Path $tool.FullName 'lib/d8.jar'), 'com.android.tools.r8.D8',
        '--release', '--min-api', '21', '--lib', $jar, '--output', $dex) + $classes)
    Push-Location $dex
    try { Run (Join-Path $javaBin 'jar.exe') @('uf', $unsigned, 'classes.dex') }
    finally { Pop-Location }
    Run (Join-Path $tool.FullName 'zipalign.exe') @('-f', '4', $unsigned, $aligned)

    # Keep the sideload signing key outside the release directory so subsequent builds can update the app.
    $keyDir = Join-Path $root '.signing'
    [void](New-Item -ItemType Directory -Path $keyDir -Force)
    $key = if ($KeyStore) { (Resolve-Path -LiteralPath $KeyStore).Path } else { Join-Path $keyDir 'roomlink-local.p12' }
    if (-not (Test-Path -LiteralPath $key)) {
        Run (Join-Path $javaBin 'keytool.exe') @('-genkeypair', '-storetype', 'PKCS12', '-keystore', $key,
            '-alias', 'roomlink-local', '-keyalg', 'RSA', '-keysize', '2048', '-validity', '10000',
            '-dname', 'CN=Roomlink Local Sideload', '-storepass', 'android', '-keypass', 'android')
    }
    $signer = Join-Path $tool.FullName 'lib/apksigner.jar'
    Run $java @('-jar', $signer, 'sign', '--ks', $key, '--ks-key-alias', 'roomlink-local',
        '--ks-pass', 'pass:android', '--out', $signed, $aligned)
    Run $java @('-jar', $signer, 'verify', '--verbose', $signed)
}
Write-Host "Build artifacts: $release"
