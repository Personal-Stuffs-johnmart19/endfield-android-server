[CmdletBinding()]
param(
    [Parameter(Mandatory)] [string] $NativeBinDirectory,
    [Parameter(Mandatory)] [string] $NdkRoot,
    [switch] $Offline
)

$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
$nativeBin = (Resolve-Path -LiteralPath $NativeBinDirectory).ProviderPath
$clang = (Resolve-Path -LiteralPath (
    Join-Path $NdkRoot 'toolchains/llvm/prebuilt/windows-x86_64/bin/aarch64-linux-android28-clang.cmd'
)).ProviderPath
$executables = @{
    'lr-confsv' = 'libconfsv_exec.so'
    'lr-gamesv' = 'libgamesv_exec.so'
    'lr-asset-preflight' = 'libpreflight_exec.so'
}

foreach ($executable in $executables.Keys) {
    $source = Join-Path $nativeBin $executable
    $header = [byte[]]::new(20)
    $stream = [IO.File]::OpenRead($source)
    try {
        $size = $stream.Read($header, 0, $header.Length)
        if ($size -ne $header.Length -or
            $header[0] -ne 0x7f -or $header[1] -ne 0x45 -or
            $header[2] -ne 0x4c -or $header[3] -ne 0x46 -or
            $header[4] -ne 2 -or $header[5] -ne 1 -or
            $header[18] -ne 0xb7 -or $header[19] -ne 0) {
            throw "$source is not an ARM64 ELF executable."
        }
    } finally {
        $stream.Dispose()
    }
}

$packageDir = Join-Path $projectRoot 'app/packaged-native/arm64-v8a'
New-Item -ItemType Directory -Path $packageDir -Force | Out-Null
foreach ($executable in $executables.Keys) {
    Copy-Item -LiteralPath (Join-Path $nativeBin $executable) -Destination (
        Join-Path $packageDir $executables[$executable]
    )
}
& $clang -std=c17 -D_POSIX_C_SOURCE=200809L -O2 -Wall -Wextra -Werror '-Wl,--strip-all' (
    Join-Path $projectRoot 'native/supervisor.c'
) -o (Join-Path $packageDir 'libsupervisor_exec.so')
if ($LASTEXITCODE -ne 0) { throw "Supervisor compilation failed ($LASTEXITCODE)." }

$gradleArgs = @('--console=plain', ':app:assembleDebug')
if ($Offline) { $gradleArgs += '--offline' }
Push-Location -LiteralPath $projectRoot
try {
    & '.\gradlew.bat' @gradleArgs
    if ($LASTEXITCODE -ne 0) { throw "APK build failed ($LASTEXITCODE)." }
} finally {
    Pop-Location
}

$dist = Join-Path $projectRoot 'dist'
New-Item -ItemType Directory -Path $dist -Force | Out-Null
$apk = Join-Path $dist 'endfield-android-server-arm64-debug.apk'
Copy-Item -LiteralPath (Join-Path $projectRoot 'app/build/outputs/apk/debug/app-debug.apk') -Destination $apk
Get-FileHash -LiteralPath $apk -Algorithm SHA256
