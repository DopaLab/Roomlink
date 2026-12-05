@echo off
setlocal
set "ROOMLINK_ENCODER_DIR=%~dp0"
echo Roomlink will download its verified Windows x64 FFmpeg dependency.
echo The app uses your local network only after setup.
powershell.exe -NoProfile -NonInteractive -Command ^
  "$ErrorActionPreference='Stop'; $target=Join-Path $env:ROOMLINK_ENCODER_DIR 'ffmpeg.exe'; if (Test-Path -LiteralPath $target) { Write-Host 'ffmpeg.exe is already installed.'; exit 0 }; $archive=Join-Path ([IO.Path]::GetTempPath()) ('roomlink-ffmpeg-' + [guid]::NewGuid().ToString('N') + '.zip'); $staged=$target + '.' + [guid]::NewGuid().ToString('N'); try { $url='https://files.pythonhosted.org/packages/2c/c6/fa760e12a2483469e2bf5058c5faff664acf66cadb4df2ad6205b016a73d/imageio_ffmpeg-0.6.0-py3-none-win_amd64.whl'; & (Join-Path $env:SystemRoot 'System32/curl.exe') -fL --retry 2 --connect-timeout 15 --max-time 300 -o $archive $url; if ($LASTEXITCODE -ne 0) { throw 'FFmpeg download failed.' }; $sha=[Security.Cryptography.SHA256]::Create(); $fileStream=[IO.File]::OpenRead($archive); try { $digest=[BitConverter]::ToString($sha.ComputeHash($fileStream)).Replace('-','') } finally { $fileStream.Dispose(); $sha.Dispose() }; if ($digest -ne '02fa47c83703c37df6bfe4896aab339013f62bf02c5ebf2dce6da56af04ffc0a') { throw 'FFmpeg download failed its checksum.' }; Add-Type -AssemblyName System.IO.Compression.FileSystem; $zip=[IO.Compression.ZipFile]::OpenRead($archive); try { $entry=$zip.GetEntry('imageio_ffmpeg/binaries/ffmpeg-win-x86_64-v7.1.exe'); if ($null -eq $entry) { throw 'FFmpeg package is incomplete.' }; [IO.Compression.ZipFileExtensions]::ExtractToFile($entry,$staged) } finally { $zip.Dispose() }; [IO.File]::Move($staged,$target); Write-Host 'FFmpeg installed. Open or reopen Roomlink.exe.' } finally { foreach ($file in @($archive,$staged)) { if (Test-Path -LiteralPath $file) { Remove-Item -LiteralPath $file -Force } } }"
if errorlevel 1 (
  echo Setup did not finish. See README.md for manual installation.
  pause
  exit /b 1
)
pause
