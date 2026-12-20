[CmdletBinding()]
param(
    [string]$EnvironmentFile = (Join-Path $PSScriptRoot 'production.env')
)

$ErrorActionPreference = 'Stop'
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$allowedKeys = @(
    'CARAPPSTORE_CATALOG_PROD_URL',
    'CARAPPSTORE_DOWNLOAD_PROD_BASE_URL',
    'CARAPPSTORE_CATALOG_AUTH_MODE',
    'CARAPPSTORE_DOWNLOAD_AUTH_MODE',
    'CARAPPSTORE_RELEASE_STORE_FILE',
    'CARAPPSTORE_RELEASE_STORE_PASSWORD',
    'CARAPPSTORE_RELEASE_KEY_ALIAS',
    'CARAPPSTORE_RELEASE_KEY_PASSWORD'
)

function Import-ProductionEnvironment {
    param([string]$Path)

    if (-not (Test-Path -LiteralPath $Path)) {
        Write-Host "Environment file not found; using existing process environment: $Path"
        return
    }

    foreach ($line in Get-Content -LiteralPath $Path -Encoding UTF8) {
        $trimmed = $line.Trim()
        if (-not $trimmed -or $trimmed.StartsWith('#')) {
            continue
        }
        $separator = $trimmed.IndexOf('=')
        if ($separator -le 0) {
            throw "Invalid environment line; expected KEY=VALUE."
        }
        $name = $trimmed.Substring(0, $separator).Trim()
        $value = $trimmed.Substring($separator + 1).Trim()
        if ($name -notin $allowedKeys) {
            throw "Unsupported production environment key: $name"
        }
        if (
            ($value.StartsWith('"') -and $value.EndsWith('"')) -or
            ($value.StartsWith("'") -and $value.EndsWith("'"))
        ) {
            $value = $value.Substring(1, $value.Length - 2)
        }
        [Environment]::SetEnvironmentVariable($name, $value, 'Process')
    }
    Write-Host "Loaded production configuration keys from $Path (values redacted)."
}

function Resolve-JavaExecutable {
    # gradlew.bat 按 JAVA_HOME 定位 Java，这里保持同一口径；PATH 未暴露 java 时不应误报不可用。
    $javaHome = $env:JAVA_HOME
    if ($javaHome) {
        $candidate = Join-Path (Join-Path $javaHome 'bin') 'java.exe'
        if (Test-Path -LiteralPath $candidate -PathType Leaf) {
            return $candidate
        }
    }
    return 'java'
}

function Assert-JavaSupportedByGradle {
    $previousErrorActionPreference = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $javaExecutable = Resolve-JavaExecutable
        $versionOutput = (& $javaExecutable -version 2>&1 | Out-String)
        $javaExitCode = $LASTEXITCODE
    }
    catch {
        # 找不到可执行文件时 PowerShell 直接抛 CommandNotFound，需转成带修复指引的提示。
        throw 'Java is unavailable. Configure JAVA_HOME to JDK 21-24 (baseline: JDK 21).'
    }
    finally {
        $ErrorActionPreference = $previousErrorActionPreference
    }
    if ($javaExitCode -ne 0) {
        throw 'Java is unavailable. Configure JAVA_HOME to JDK 21-24 (baseline: JDK 21).'
    }
    $match = [regex]::Match($versionOutput, 'version\s+"(?<major>\d+)')
    if (-not $match.Success -or [int]$match.Groups['major'].Value -lt 21) {
        throw 'Production build requires JDK 21-24 (baseline: JDK 21). Configure JAVA_HOME before running this script.'
    }
    if ([int]$match.Groups['major'].Value -gt 24) {
        throw 'Gradle 8.14 does not support JDK 25 or newer. Configure JAVA_HOME to JDK 21-24 before running this script.'
    }
}

function Find-ApkSigner {
    # 与 AGP 和 tools/verification/check_build_env.py 保持同一顺序：ANDROID_HOME 优先，ANDROID_SDK_ROOT 只作兼容兜底。
    $sdkRoot = $env:ANDROID_HOME
    if (-not $sdkRoot) {
        $sdkRoot = $env:ANDROID_SDK_ROOT
    }
    if (-not $sdkRoot) {
        $localProperties = Join-Path $repoRoot 'local.properties'
        if (Test-Path -LiteralPath $localProperties) {
            $sdkLine = Get-Content -LiteralPath $localProperties -Encoding UTF8 |
                Where-Object { $_ -match '^sdk\.dir=' } |
                Select-Object -First 1
            if ($sdkLine) {
                $sdkRoot = $sdkLine.Substring($sdkLine.IndexOf('=') + 1).Replace('\:', ':').Replace('\\', '\')
            }
        }
    }
    if (-not $sdkRoot -or -not (Test-Path -LiteralPath $sdkRoot)) {
        throw 'Android SDK path is unavailable. Configure ANDROID_HOME or local.properties.'
    }
    # 预览版目录名（如 36.2.0-rc1）无法转换成 [version]：排序会报错且顺序不可靠，只考虑稳定版本号的目录。
    $candidate = Get-ChildItem -LiteralPath (Join-Path $sdkRoot 'build-tools') -Directory |
        Where-Object { $_.Name -match '^\d+\.\d+\.\d+$' } |
        Sort-Object { [version]$_.Name } -Descending |
        ForEach-Object { Join-Path $_.FullName 'apksigner.bat' } |
        Where-Object { Test-Path -LiteralPath $_ } |
        Select-Object -First 1
    if (-not $candidate) {
        throw 'apksigner.bat was not found in Android SDK build-tools.'
    }
    return $candidate
}

Push-Location $repoRoot
try {
    Import-ProductionEnvironment -Path $EnvironmentFile
    Assert-JavaSupportedByGradle
    & (Join-Path $repoRoot 'gradlew.bat') assembleProductionRelease --no-daemon --stacktrace
    if ($LASTEXITCODE -ne 0) {
        throw "Production Gradle build failed with exit code $LASTEXITCODE."
    }

    $apkPath = Join-Path $repoRoot 'app\build\outputs\apk\release\app-release.apk'
    if (-not (Test-Path -LiteralPath $apkPath)) {
        throw "Signed release APK was not found: $apkPath"
    }
    $apkSigner = Find-ApkSigner
    & $apkSigner verify --verbose --print-certs $apkPath
    if ($LASTEXITCODE -ne 0) {
        throw "APK signature verification failed with exit code $LASTEXITCODE."
    }
    Write-Host "Production release readiness passed: $apkPath"
}
finally {
    Pop-Location
}
