# Windows per-user bootstrap. No admin privileges, no global software changes.
param([ValidateSet('update','report')][string]$Mode = 'update', [switch]$AfterUpdate)
$ErrorActionPreference = 'Stop'
$repo = $PSScriptRoot
Set-Location -LiteralPath $repo
$homeDir = if ($env:MEGASKILL_HOME) { $env:MEGASKILL_HOME } else { Join-Path $env:LOCALAPPDATA 'MegaSkill' }
$homeDir = [IO.Path]::GetFullPath($homeDir)
$env:MEGASKILL_HOME = $homeDir
if (-not $env:MEGASKILL_SKILLS) { $env:MEGASKILL_SKILLS = Join-Path ([Environment]::GetFolderPath('MyDocuments')) 'MegaSkills' }
New-Item -ItemType Directory -Force -Path $homeDir,$env:MEGASKILL_SKILLS | Out-Null

# Lock the same byte range covered by the Java FileChannel's exclusive lock.
# A stale lock file is harmless; only a currently held OS lock matters.
function Enter-AgentLock {
    while ($true) {
        $stream = $null
        try {
            $stream = [IO.File]::Open((Join-Path $homeDir 'agent.lock'), 'OpenOrCreate', 'ReadWrite', 'ReadWrite')
            $stream.Lock(0,1)
            return $stream
        } catch [IO.IOException] {
            if ($stream) { $stream.Dispose() }
            Write-Host ''
            Write-Host 'Close MegaSkill using Exit in its tray menu. Wait for it to finish saving.' -ForegroundColor Yellow
            Write-Host 'If it is already closed, check that no other setup is running and the lock file is accessible.'
            $answer = Read-Host 'Press Enter to check again, or Q to cancel'
            if ($answer -match '^(q|quit)$') { return $null }
        }
    }
}

# Stream every Maven line to the console AND the log. Windows PowerShell 5.1
# represents native stderr as ErrorRecord objects; do not stop on these.
function Invoke-LoggedMaven {
    param([string]$Executable, [string[]]$MavenArguments, [string]$LogPath)
    $writer = New-Object System.IO.StreamWriter($LogPath, $false, [System.Text.Encoding]::UTF8)
    try {
        $writer.AutoFlush = $true
        $ErrorActionPreference = 'Continue'
        & $Executable @MavenArguments 2>&1 | ForEach-Object {
            $line = $_.ToString()
            $writer.WriteLine($line)
            Write-Host $line
        }
        $code = $LASTEXITCODE
        return $code
    } finally {
        $writer.Dispose()
    }
}

# Cache only successful, self-checked builds. Fingerprint actual sources, shared
# resources, POM and JDK identity; documentation-only changes do not rebuild.
function Get-BuildInputs {
    param([string]$RepoPath, [string]$JdkPath)
    $paths = @('agent\pom.xml')
    foreach ($dir in @('agent\src','shared','agent\.mvn','.mvn')) {
        $absolute = Join-Path $RepoPath $dir
        if (Test-Path -LiteralPath $absolute) {
            $paths += Get-ChildItem -LiteralPath $absolute -Recurse -File | ForEach-Object {
                $_.FullName.Substring($RepoPath.Length + 1)
            }
        }
    }
    $entries = @($paths | Sort-Object -Unique | ForEach-Object {
        [pscustomobject]@{ path = $_; hash = (Get-FileHash -LiteralPath (Join-Path $RepoPath $_) -Algorithm SHA256).Hash }
    })
    $release = Join-Path $JdkPath 'release'
    $java = $JdkPath
    if (Test-Path -LiteralPath $release) { $java += '|' + (Get-FileHash -LiteralPath $release -Algorithm SHA256).Hash }
    return [pscustomobject]@{ schema = 1; jdk = $java; inputs = $entries }
}
function Get-BuildPlan {
    param($Current, $Previous, [bool]$OutputValid)
    if (-not $Previous -or $Previous.schema -ne $Current.schema -or $Previous.jdk -ne $Current.jdk) { return 'clean' }
    $old = @{}
    foreach ($entry in $Previous.inputs) { $old[$entry.path] = $entry.hash }
    $changed = $false
    foreach ($entry in $Current.inputs) {
        if (-not $old.ContainsKey($entry.path) -or $old[$entry.path] -ne $entry.hash) {
            if ($entry.path -eq 'agent\pom.xml' -or $entry.path -match '(^|\\)\.mvn\\') { return 'clean' }
            $changed = $true
        }
        $old.Remove($entry.path)
    }
    # Deleted/renamed source or resource files must not leave stale output.
    if ($old.Count -gt 0) { return 'clean' }
    if (-not $OutputValid) { return 'clean' }
    if ($changed) { return 'incremental' }
    return 'cached'
}
function Get-BuildOutputs {
    param([string]$TargetPath)
    $jarFile = Join-Path $TargetPath 'megaskill.jar'
    $libPath = Join-Path $TargetPath 'lib'
    if (-not (Test-Path -LiteralPath $jarFile -PathType Leaf) -or -not (Test-Path -LiteralPath $libPath -PathType Container)) { return $null }
    $libs = @(Get-ChildItem -LiteralPath $libPath -File -Filter '*.jar' | Sort-Object Name)
    if ($libs.Count -eq 0) { return $null }
    $result = @([pscustomobject]@{ path = 'megaskill.jar'; size = (Get-Item -LiteralPath $jarFile).Length; hash = (Get-FileHash -LiteralPath $jarFile -Algorithm SHA256).Hash })
    foreach ($lib in $libs) {
        $result += [pscustomobject]@{ path = 'lib/' + $lib.Name; size = $lib.Length; hash = $lib.LastWriteTimeUtc.Ticks.ToString() }
    }
    return ,$result
}
function Test-BuildOutputs {
    param($Previous, $Actual)
    if (-not $Previous -or -not $Actual -or $Previous.Count -ne $Actual.Count) { return $false }
    for ($i = 0; $i -lt $Actual.Count; $i++) {
        if ($Previous[$i].path -ne $Actual[$i].path -or $Previous[$i].size -ne $Actual[$i].size -or $Previous[$i].hash -ne $Actual[$i].hash) { return $false }
    }
    return $true
}

# Windows may keep the old JAR open after the tray has exited: e.g. a local
# MCP stdio adapter has its own JVM and does not hold agent.lock.
function Wait-BuildFiles {
    $target = Join-Path $repo 'agent\target'
    while ($true) {
        $blocked = @()
        if (Test-Path -LiteralPath $target) {
            foreach ($file in (Get-ChildItem -LiteralPath $target -Recurse -File -Filter '*.jar')) {
                $handle = $null
                try {
                    $handle = [IO.File]::Open($file.FullName, 'Open', 'ReadWrite', 'None')
                } catch [IO.IOException] {
                    $blocked += $file.FullName
                } catch [UnauthorizedAccessException] {
                    $blocked += $file.FullName
                } finally {
                    if ($handle) { $handle.Dispose() }
                }
            }
        }
        if ($blocked.Count -eq 0) { return $true }
        Write-Host ''
        Write-Host 'Cannot replace the existing JAR (in use or access denied):' -ForegroundColor Yellow
        foreach ($path in $blocked) { Write-Host "  $path" }
        Write-Host 'Exit MegaSkill and close any local MCP client using its JAR (Codex, Claude Code, IDE, etc.).'
        Write-Host 'A local MCP adapter may still be running after Exit in the tray.'
        try {
            $processes = Get-CimInstance Win32_Process -Filter "Name='java.exe' OR Name='javaw.exe'" -ErrorAction Stop
            foreach ($process in $processes) {
                $command = [string]$process.CommandLine
                if ($command -match '(?i)megaskill\.jar(?=["\s]|$)') {
                    $kind = if ($command -match '(?i)(^|\s)--stdio(\s|$)') { 'MCP stdio adapter' } elseif ($command -match '(?i)(^|\s)--desktop(\s|$)') { 'desktop agent' } else { 'MegaSkill JAR process' }
                    Write-Host ("  PID {0}: {1} ({2})" -f $process.ProcessId,$process.Name,$kind)
                }
            }
        } catch { Write-Host 'Process details unavailable; no process will be terminated.' }
        $answer = Read-Host 'Press Enter to check the JAR again, or Q to cancel'
        if ($answer -match '^(q|quit)$') { return $false }
    }
}

if ($Mode -eq 'update' -and -not $AfterUpdate) {
    $lock = Enter-AgentLock
    if (-not $lock) { return }
    try {
        $git = Get-Command git.exe -ErrorAction Stop
        $branch = & $git.Source branch --show-current
        if ($LASTEXITCODE -ne 0 -or $branch -ne 'main') { throw 'Switch this checkout to main before running setup.bat.' }
        $dirty = & $git.Source status --porcelain --untracked-files=no
        if ($LASTEXITCODE -ne 0) { throw 'Could not inspect Git working tree.' }
        if ($dirty) { throw 'Tracked local changes detected. Commit or stash them before updating; setup will not overwrite them.' }
        Write-Host 'Updating MegaSkill from origin/main...'
        & $git.Source pull --ff-only origin main
        if ($LASTEXITCODE -ne 0) { throw 'Git update failed. No build or launch performed.' }
    } finally {
        $lock.Dispose()
    }
    # Load the newly pulled bootstrap rather than rebuilding with yesterday's script.
    & (Join-Path $repo 'setup.ps1') -Mode update -AfterUpdate
    return
}

# Check again after pulling, and hold the lock throughout build and self-check.
# Report mode only reads diagnostics and deliberately does not acquire the agent lock.
$buildLock = $null
if ($Mode -eq 'update') {
    $buildLock = Enter-AgentLock
    if (-not $buildLock) { return }
}
try {
$jdk = $null
$candidates = @()
# JAVA_HOME may be stale, point at an older JDK or contain literal quotes ("C:\..."): never let it stop the search.
$javaHome = if ($env:JAVA_HOME) { $env:JAVA_HOME.Trim().Trim('"').Trim() } else { '' }
if ($javaHome) { $candidates += ($javaHome.TrimEnd('\') + '\bin\javac.exe') }
$cmd = Get-Command javac.exe -ErrorAction SilentlyContinue
if ($cmd) { $candidates += $cmd.Source }
# JDKs downloaded by IntelliJ IDEA (or placed manually) under %USERPROFILE%\.jdks, newest first.
$jdks = Join-Path $env:USERPROFILE '.jdks'
if (Test-Path -LiteralPath $jdks) { $candidates += Get-ChildItem -LiteralPath $jdks -Directory | Sort-Object Name -Descending | ForEach-Object { Join-Path $_.FullName 'bin\javac.exe' } }
foreach ($javac in $candidates) {
    try { if (-not (Test-Path -LiteralPath $javac)) { continue } } catch { continue }
    $version = (& $javac -version 2>&1 | Out-String)
    if ($LASTEXITCODE -eq 0 -and $version -match 'javac\s+(\d+)' -and [int]$Matches[1] -ge 21) {
        $bin = Split-Path -Parent $javac
        if (Test-Path (Join-Path $bin 'javaw.exe')) { $jdk = Split-Path -Parent $bin; break }
    }
}
if (-not $jdk) { throw 'Java JDK 21 or newer is required. Set JAVA_HOME to the installed JDK and run setup.bat again.' }
$env:JAVA_HOME = $jdk
$env:PATH = "$(Join-Path $jdk 'bin');$env:PATH"
$javaw = Join-Path $jdk 'bin\javaw.exe'

$jar = Join-Path $repo 'agent\target\megaskill.jar'
if ($Mode -eq 'report') {
    if (-not (Test-Path -LiteralPath $jar)) { throw 'Run setup.bat to build MegaSkill first.' }
    & (Join-Path $jdk 'bin\java.exe') -jar $jar --perf-report
    if ($LASTEXITCODE -ne 0) { throw "Performance report failed with exit code $LASTEXITCODE" }
    return
}
$targetPath = Join-Path $repo 'agent\target'
$stampPath = Join-Path $targetPath '.megaskill-build.json'
$inputs = Get-BuildInputs -RepoPath $repo -JdkPath $jdk
$previous = $null
if (Test-Path -LiteralPath $stampPath) {
    try { $previous = Get-Content -LiteralPath $stampPath -Raw | ConvertFrom-Json } catch { $previous = $null }
}
$plan = Get-BuildPlan -Current $inputs -Previous $previous -OutputValid (Test-BuildOutputs -Previous $previous.outputs -Actual (Get-BuildOutputs -TargetPath $targetPath))
Write-Host "Build plan: $plan"
if ($plan -eq 'cached') {
    Write-Host 'Java sources and dependencies unchanged. Reusing verified build.'
} else {
if (-not (Wait-BuildFiles)) { return }
# Invalidate the previous successful stamp before any build writes.
if (Test-Path -LiteralPath $stampPath) { Remove-Item -LiteralPath $stampPath -Force }
$maven = Get-Command mvn.cmd -ErrorAction SilentlyContinue
if ($maven) { $mvn = $maven.Source } else {
    # Pinned Apache Maven distribution, official SHA-512, local cache only.
    $toolsDir = Join-Path $homeDir 'tools'
    $mvnHome = Join-Path $toolsDir 'apache-maven-3.9.11'
    $mvn = Join-Path $mvnHome 'bin\mvn.cmd'
    if (-not (Test-Path -LiteralPath $mvn)) {
        New-Item -ItemType Directory -Force -Path $toolsDir | Out-Null
        $temp = Join-Path $toolsDir ("maven-download-" + [Guid]::NewGuid().ToString('N'))
        New-Item -ItemType Directory -Path $temp | Out-Null
        try {
            $zip = Join-Path $temp 'maven.zip'
            Write-Host 'Downloading Apache Maven 3.9.11...'
            [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
            Invoke-WebRequest -UseBasicParsing -Uri 'https://archive.apache.org/dist/maven/maven-3/3.9.11/binaries/apache-maven-3.9.11-bin.zip' -OutFile $zip
            $expected = '03e2d65d4483a3396980629f260e25cac0d8b6f7f2791e4dc20bc83f9514db8d0f05b0479e699a5f34679250c49c8e52e961262ded468a20de0be254d8207076'
            if ((Get-FileHash -LiteralPath $zip -Algorithm SHA512).Hash -ne $expected) { throw 'Maven checksum mismatch' }
            Expand-Archive -LiteralPath $zip -DestinationPath $temp
            if (Test-Path -LiteralPath $mvnHome) { throw 'Incomplete Maven cache. Remove the cached Maven folder and retry.' }
            Move-Item -LiteralPath (Join-Path $temp 'apache-maven-3.9.11') -Destination $mvnHome
        } finally { Remove-Item -LiteralPath $temp -Recurse -Force -ErrorAction SilentlyContinue }
    }
}
$buildLog = Join-Path $homeDir 'build.log'
# Keep only the current and previous full build logs.
if (Test-Path -LiteralPath $buildLog) {
    Move-Item -LiteralPath $buildLog -Destination (Join-Path $homeDir 'build.previous.log') -Force
}
Write-Host 'Building and testing MegaSkill...'
Write-Host "Full Maven output: $buildLog"
$buildTimer = [Diagnostics.Stopwatch]::StartNew()
$cores = [Environment]::ProcessorCount
$forks = [Math]::Max(1,[Math]::Min(4,$cores))
try {
    $freeMiB = (Get-CimInstance Win32_OperatingSystem -ErrorAction Stop).FreePhysicalMemory / 1024
    $forks = [Math]::Max(1,[Math]::Min($forks,[int][Math]::Floor($freeMiB / 768)))
} catch { $forks = [Math]::Min(2,$forks) }
$downloads = [Math]::Max(5,[Math]::Min(16,$cores))
Write-Host "Logical CPUs: $cores; test JVMs: $forks; dependency download threads: $downloads"
$mavenArgs = @('-B','-e',"-DforkCount=$forks",'-DreuseForks=true',"-Dmaven.artifact.threads=$downloads",'-f',(Join-Path $repo 'agent\pom.xml'))
if ($plan -eq 'clean') { $mavenArgs += 'clean' }
$mavenArgs += 'package'
$buildExit = Invoke-LoggedMaven -Executable $mvn -MavenArguments $mavenArgs -LogPath $buildLog
Write-Host ("Maven elapsed: {0:hh\:mm\:ss}" -f $buildTimer.Elapsed)
if ($buildExit -ne 0) {
    if (Test-Path -LiteralPath $buildLog) {
        Write-Host 'Maven error summary:'
        Get-Content -LiteralPath $buildLog | Select-String -Pattern '\[ERROR\]|Caused by:' | Select-Object -First 35 | ForEach-Object { Write-Host $_.Line }
        Write-Host 'Last lines of Maven output:'
        Get-Content -LiteralPath $buildLog -Tail 30 | Out-Host
    }
    throw "Maven failed with exit code $buildExit. Full log: $buildLog"
}
if (-not (Test-Path -LiteralPath $jar)) { throw 'Agent JAR not found after build' }
# Verify the thin JAR and its external runtime libraries before launching the tray.
Write-Host 'Checking packaged Java agent (Lucene and ONNX Runtime)...'
$checkTimer = [Diagnostics.Stopwatch]::StartNew()
& (Join-Path $jdk 'bin\java.exe') -jar $jar --check
if ($LASTEXITCODE -ne 0) { throw "Packaged agent self-check failed with exit code $LASTEXITCODE" }
Write-Host ("Self-check elapsed: {0:hh\:mm\:ss}" -f $checkTimer.Elapsed)
$outputs = Get-BuildOutputs -TargetPath $targetPath
if (-not $outputs) { throw 'Runtime libraries missing after build' }
$inputs | Add-Member -NotePropertyName outputs -NotePropertyValue $outputs
$inputs | ConvertTo-Json -Depth 6 | Set-Content -LiteralPath $stampPath -Encoding UTF8
}
} finally {
    if ($buildLock) { $buildLock.Dispose() }
}
# javaw has no console. DesktopTray owns the application lifecycle and log.
# Vector API speeds up Lucene HNSW search; incubator module ships with every JDK 21+.
Start-Process -FilePath $javaw -ArgumentList @('--add-modules', 'jdk.incubator.vector', '-jar', ('"' + $jar + '"'), '--desktop') -WorkingDirectory $repo
Write-Host 'MegaSkill launched. Look for its icon in the Windows notification area (including hidden icons).'
Write-Host "Knowledge: $env:MEGASKILL_SKILLS"
Write-Host "Log: $(Join-Path $homeDir 'agent.log')"
