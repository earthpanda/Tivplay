param([switch]$Offline, [switch]$Release, [switch]$SmbTest, [switch]$UseExistingSdk)

$ErrorActionPreference = 'Stop'
if ($Release -and $SmbTest) { throw 'SMB testing is available only in debug builds.' }
$projectDir = $PSScriptRoot
$sdkRepository = Join-Path $projectDir 'sdk-maven'
$sdkManifest = Join-Path $sdkRepository 'playback-sdk.json'
$logDir = Join-Path $projectDir 'build\verification\packaging'
New-Item -ItemType Directory -Force -Path $logDir | Out-Null
$runId = [DateTime]::UtcNow.ToString('yyyyMMddHHmmssfff')

function Get-ConflictingGradle([object[]]$processes, [hashtable]$owned) {
    $roots = @($projectDir)
    foreach ($process in $processes) {
        if ($process.Name -notmatch '^java(w)?\.exe$' -or
            $process.CommandLine -notmatch 'GradleWrapperMain|org\.gradle\.launcher\.GradleMain' -or
            $owned.ContainsKey([int]$process.ProcessId)) { continue }
        $command = $process.CommandLine.Replace('\', '/')
        $conflict = $false
        foreach ($root in $roots) {
            $normalized = [IO.Path]::GetFullPath($root).Replace('\', '/').TrimEnd('/')
            $pattern = '(?i)(?<![A-Za-z0-9_./-])' + [regex]::Escape($normalized) + '(?=[/\s"'';]|$)'
            if ($command -match $pattern) { $conflict = $true; break }
        }
        # Without an absolute wrapper or project path the process could share our outputs.
        $identified = $command -match '(?i)[a-z]:/[^";]*?/+gradle/+wrapper/+gradle-wrapper\.jar' -or
            $command -match '(?i)(?:--project-dir|-p)(?:=|\s+)"?[a-z]:/'
        if ($conflict -or -not $identified) { $process }
    }
}

function Wait-GradleIdle {
    do {
        $active = @(Get-ConflictingGradle @(Get-CimInstance Win32_Process) @{})
        if ($active.Count -gt 0) {
            Write-Host "Waiting for a build using the same inputs (PID $($active.ProcessId -join ', '))"
            Start-Sleep -Seconds 5
        }
    } while ($active.Count -gt 0)
}

function Invoke-CheckedGradle([string]$directory, [string[]]$arguments, [string]$label) {
    Wait-GradleIdle
    # Do not create a reusable Kotlin daemon that another concurrent build could adopt.
    $arguments += '-Pkotlin.compiler.execution.strategy=in-process'
    $wrapper = Join-Path $directory 'gradlew.bat'
    if (-not (Test-Path -LiteralPath $wrapper)) { throw "Missing Gradle wrapper: $wrapper" }
    $outLog = Join-Path $logDir "$runId-$label.log"
    $errLog = Join-Path $logDir "$runId-$label-error.log"
    $argumentLine = '/d /c ""' + $wrapper + '" ' + ($arguments -join ' ') + '"'
    $process = Start-Process -FilePath $env:ComSpec -ArgumentList $argumentLine -WorkingDirectory $directory `
        -WindowStyle Hidden -RedirectStandardOutput $outLog -RedirectStandardError $errLog -PassThru
    # Retain the process handle so Windows PowerShell can read ExitCode after exit.
    $null = $process.Handle
    $owned = @{}
    $owned[[int]$process.Id] = $true
    $observed = @{}
    $completed = $false
    $retry = $false
    try {
        while (-not $process.HasExited) {
            $all = @(Get-CimInstance Win32_Process)
            do {
                $found = $false
                foreach ($child in $all) {
                    if ($owned.ContainsKey([int]$child.ParentProcessId) -and -not $owned.ContainsKey([int]$child.ProcessId)) {
                        $owned[[int]$child.ProcessId] = $true
                        $observed[[int]$child.ProcessId] = $child
                        $found = $true
                    }
                }
            } while ($found)
            $other = @(Get-ConflictingGradle $all $owned)
            if ($other.Count -gt 0) {
                Write-Host "A build using the same inputs started (PID $($other.ProcessId -join ', ')); stopping this build and waiting."
                $retry = $true
                break
            }
            Start-Sleep -Milliseconds 500
            $process.Refresh()
        }
        if (-not $retry) { $process.WaitForExit() }
        if (-not $retry -and $process.ExitCode -ne 0) {
            Get-Content -LiteralPath $outLog -Tail 80
            Get-Content -LiteralPath $errLog -Tail 80
            throw "$label failed with exit code $($process.ExitCode). Logs: $outLog"
        }
        $completed = -not $retry
    } finally {
        foreach ($id in $observed.Keys) {
            $previous = $observed[$id]
            if ($completed -and ($previous.Name -notmatch '^java(w)?\.exe$' -or $previous.CommandLine -notmatch 'GradleDaemon|GradleWrapperMain')) { continue }
            $current = Get-CimInstance Win32_Process -Filter "ProcessId=$id"
            if ($current -and $current.CreationDate -eq $previous.CreationDate -and
                $current.ParentProcessId -eq $previous.ParentProcessId -and $current.CommandLine -eq $previous.CommandLine) {
                Stop-Process -Id $id
                Wait-Process -Id $id -ErrorAction SilentlyContinue
            }
        }
        if (-not $completed -and -not $process.HasExited) {
            $process.Kill()
            $process.WaitForExit()
        }
    }
    if ($retry) {
        Invoke-CheckedGradle $directory $arguments $label
        return
    }
    Write-Host "$label completed. Log: $outLog"
}

$offlineArgs = if ($Offline) { @('--offline') } else { @() }
if (-not (Test-Path -LiteralPath $sdkManifest)) { throw 'Missing repository publication.' }
$manifest = Get-Content -Raw -LiteralPath $sdkManifest | ConvertFrom-Json
if (-not [bool]$manifest.smbEnabled) { throw 'The repository publication does not include SMB support.' }
$version = [string]$manifest.version
if ($version -notmatch '^[A-Za-z0-9.-]+$') { throw 'Invalid SDK publication version.' }
$publicationDir = Join-Path $sdkRepository "com\ai\media\playback-android\$version"
foreach ($suffix in @('aar', 'pom', 'module')) {
    $required = "playback-android-$version.$suffix"
    if (-not $manifest.files.PSObject.Properties[$required]) { throw "Incomplete SDK publication: $required" }
}
foreach ($item in $manifest.files.PSObject.Properties) {
    if ([IO.Path]::GetFileName($item.Name) -ne $item.Name) { throw 'Invalid SDK publication file name.' }
    $file = Join-Path $publicationDir $item.Name
    if (-not (Test-Path -LiteralPath $file -PathType Leaf) -or (Get-FileHash -Algorithm SHA256 -LiteralPath $file).Hash -ne $item.Value) {
        throw "SDK publication missing or changed: $($item.Name)"
    }
}
if ($Release) {
    Write-Host 'Building Tivplay release'
    Invoke-CheckedGradle $projectDir (@(':app:assembleRelease', '--no-daemon', '-DTest=true', '-PtestWebmCandidate=true', "-PplaybackSdkBuildVersion=$version") + $offlineArgs) 'app'
    $apkPath = Join-Path $projectDir 'app\build\outputs\apk\release\app-release.apk'
} else {
    Write-Host 'Building Tivplay with -DTest=true'
    $smbFlag = "-PplaybackSmbTest=$($SmbTest.IsPresent.ToString().ToLowerInvariant())"
    $appArgs = @(':app:assembleDebug', '--no-daemon', '-DTest=true', '-PtestWebmCandidate=true', "-PplaybackSdkBuildVersion=$version", $smbFlag)
    if ($SmbTest) {
        $smbBuildRoot = Join-Path ([IO.Path]::GetTempPath()) 'PlayTV-SMB-build'
        $appArgs += ('"-PplaybackSmbBuildRoot={0}"' -f $smbBuildRoot.Replace('\','/'))
    }
    Invoke-CheckedGradle $projectDir ($appArgs + $offlineArgs) 'app'
    $appOutput = if ($SmbTest) { Join-Path $smbBuildRoot 'app\outputs\apk\debug' } else { Join-Path $projectDir 'app\build\outputs\apk\debug' }
    $apkPath = Join-Path $appOutput 'app-debug.apk'
    $metadata = Get-Content -Raw -LiteralPath (Join-Path $appOutput 'output-metadata.json') | ConvertFrom-Json
    $expectedPackage = if ($SmbTest) { 'com.ai.playtv.smbtest' } else { 'com.ai.playtv' }
    if ($metadata.applicationId -ne $expectedPackage) { throw "Unexpected APK package: $($metadata.applicationId)" }
}

Add-Type -AssemblyName System.IO.Compression.FileSystem
$aarPath = Join-Path $publicationDir "playback-android-$version.aar"
$aar = [IO.Compression.ZipFile]::OpenRead($aarPath)
$apk = [IO.Compression.ZipFile]::OpenRead($apkPath)
try {
    foreach ($abi in @('arm64-v8a', 'armeabi-v7a')) {
        $required = @('libc++_shared.so', 'libgstreamer_android.so', 'libplayback_native.so', 'libplayback_smb2.so')
        foreach ($name in $required) {
            if (-not $aar.GetEntry("jni/$abi/$name")) { throw "Missing $abi/$name in SDK" }
        }
        $names = @($aar.Entries | Where-Object { $_.FullName -match "^jni/$abi/[^/]+\.so$" } |
            ForEach-Object { [IO.Path]::GetFileName($_.FullName) })
        foreach ($name in $names) {
            $source = $aar.GetEntry("jni/$abi/$name")
            $target = $apk.GetEntry("lib/$abi/$name")
            if (-not $source -or -not $target) { throw "Missing $abi/$name in SDK or APK" }
            $hash = [Security.Cryptography.SHA256]::Create()
            try {
                $s = $source.Open(); try { $a = [BitConverter]::ToString($hash.ComputeHash($s)) } finally { $s.Dispose() }
                $s = $target.Open(); try { $b = [BitConverter]::ToString($hash.ComputeHash($s)) } finally { $s.Dispose() }
                if ($a -ne $b) { throw "SDK/APK mismatch for $abi/$name" }
            } finally { $hash.Dispose() }
        }
    }
} finally { $aar.Dispose(); $apk.Dispose() }
Write-Host "Verified SDK $version in $apkPath"
$distributionName = if ($Release) { 'Tivplay-release.apk' } elseif ($SmbTest) { 'Tivplay-smb-test-debug.apk' } else { 'Tivplay-debug.apk' }
$distributionPath = Join-Path (Split-Path -Parent $apkPath) $distributionName
Copy-Item -LiteralPath $apkPath -Destination $distributionPath -Force
Write-Host "Tivplay APK: $distributionPath"
