# No real MegaSkill instance, Maven build, network, or deployment in this test.
$ErrorActionPreference = 'Stop'
$temp = Join-Path ([IO.Path]::GetTempPath()) ('megaskill-bootstrap-' + [Guid]::NewGuid())
$oldHome = $env:MEGASKILL_HOME
$oldSkills = $env:MEGASKILL_SKILLS
$bootstrap = Join-Path (Split-Path -Parent $PSScriptRoot) 'setup.ps1'
function RunGit([string[]]$Arguments) {
    & git @Arguments | Out-Host
    if ($LASTEXITCODE -ne 0) { throw "Fixture git failed: $Arguments" }
}
try {
    New-Item -ItemType Directory -Path $temp | Out-Null
    $env:MEGASKILL_HOME = Join-Path $temp 'home'
    $env:MEGASKILL_SKILLS = Join-Path $temp 'skills'
    $remote = Join-Path $temp 'remote'
    $checkout = Join-Path $temp 'checkout'
    RunGit @('init','-b','main',$remote)
    RunGit @('-C',$remote,'config','user.email','fixture@example.invalid')
    RunGit @('-C',$remote,'config','user.name','Fixture')
    Copy-Item $bootstrap (Join-Path $remote 'setup.ps1')
    RunGit @('-C',$remote,'add','setup.ps1')
    RunGit @('-C',$remote,'commit','-m','old')
    RunGit @('clone',$remote,$checkout)
    # The refreshed script is a stub proving that the old bootstrap actually pulled
    # and reloaded the new script instead of starting a Maven build from the old one.
    @'
param([string]$Mode,[switch]$AfterUpdate)
if ($Mode -ne 'update' -or -not $AfterUpdate) { throw 'Incorrect updated bootstrap invocation' }
Set-Content -LiteralPath (Join-Path $PSScriptRoot 'updated.marker') -Value 'ok'
'@ | Set-Content -LiteralPath (Join-Path $remote 'setup.ps1') -Encoding UTF8
    RunGit @('-C',$remote,'add','setup.ps1')
    RunGit @('-C',$remote,'commit','-m','new')
    Add-Content -LiteralPath (Join-Path $checkout 'setup.ps1') -Value '# local edits'
    $child = Join-Path $checkout 'setup.ps1'
    # Dirty tracked source must abort before pulling or overwriting it.
    $stdout = Join-Path $temp 'stdout.txt'
    $stderr = Join-Path $temp 'stderr.txt'
    $stdin = Join-Path $temp 'stdin.txt'
    Set-Content -LiteralPath $stdin -Value 'Q'
    function InvokeBootstrap {
        $p = Start-Process -FilePath powershell.exe -ArgumentList @('-NoProfile','-ExecutionPolicy','Bypass','-File',('"' + $child + '"')) -RedirectStandardOutput $stdout -RedirectStandardError $stderr -RedirectStandardInput $stdin -PassThru
        try {
            $null = $p.Handle # retain process handle before exit (Windows PowerShell 5.1)
            if (-not $p.WaitForExit(15000)) { $p.Kill(); throw 'Fixture bootstrap timed out' }
            $code = $p.ExitCode
            if ($null -eq $code) { throw 'Fixture process exit code unavailable' }
            return $code
        } finally { $p.Dispose() }
    }
    $code = InvokeBootstrap
    $dirtyOutput = (Get-Content $stdout -Raw) + (Get-Content $stderr -Raw)
    if ($code -eq 0 -or $dirtyOutput -notmatch 'Tracked local changes detected') { throw "Dirty guard failed: $dirtyOutput" }
    if ((Get-Content $child -Raw) -notmatch '# local edits') { throw 'Local edits lost' }
    RunGit @('-C',$checkout,'restore','setup.ps1')
    # A second process holding the same byte lock must block updates. Q cancels
    # instead of killing the holder or pulling new code.
    $held = [IO.File]::Open((Join-Path $env:MEGASKILL_HOME 'agent.lock'),'OpenOrCreate','ReadWrite','ReadWrite')
    try {
        $held.Lock(0,1)
        $code = InvokeBootstrap
        $busyOutput = (Get-Content $stdout -Raw) + (Get-Content $stderr -Raw)
        if ($code -ne 0 -or $busyOutput -notmatch 'Close MegaSkill using Exit') { throw "Busy guard failed (exit $code): $busyOutput" }
        if (Test-Path (Join-Path $checkout 'updated.marker')) { throw 'Update ran while the agent lock was held' }
        if ((Get-Content $child -Raw) -notmatch 'Enter-AgentLock') { throw 'Source was pulled while the agent lock was held' }
    } finally { $held.Dispose() }
    # Clean checkout must pull and invoke the newly downloaded bootstrap.
    & powershell.exe -NoProfile -ExecutionPolicy Bypass -File $child
    if ($LASTEXITCODE -ne 0 -or -not (Test-Path (Join-Path $checkout 'updated.marker'))) { throw 'Update/reload failed' }
    # Test the case where the serving-agent lock is free but another process
    # still has the JAR open. No Maven or real JAR is needed.
    Copy-Item -LiteralPath $bootstrap -Destination $child -Force
    $target = Join-Path $checkout 'agent\target'
    New-Item -ItemType Directory -Force -Path $target | Out-Null
    $jar = Join-Path $target 'megaskill.jar'
    Set-Content -LiteralPath $jar -Value 'fixture'
    $heldJar = [IO.File]::Open($jar,'Open','Read','Read')
    try {
        $p = Start-Process -FilePath powershell.exe -ArgumentList @('-NoProfile','-ExecutionPolicy','Bypass','-File',('"' + $child + '"'),'-AfterUpdate') -RedirectStandardOutput $stdout -RedirectStandardError $stderr -RedirectStandardInput $stdin -PassThru
        try {
            $null = $p.Handle
            if (-not $p.WaitForExit(30000)) { $p.Kill(); throw 'JAR guard fixture timed out' }
            $code = $p.ExitCode
        } finally { $p.Dispose() }
        $output = (Get-Content $stdout -Raw) + (Get-Content $stderr -Raw)
        if ($code -ne 0 -or $output -notmatch 'Cannot replace the existing JAR') { throw "JAR guard failed (exit $code): $output" }
    } finally { $heldJar.Dispose() }
    if ((Get-Content $jar -Raw).Trim() -ne 'fixture') { throw 'Locked JAR was modified' }
    # Exercise the real output helper using a tiny fake native command.
    # No Maven package/build is performed in CI.
    $tokens = $null
    $parseErrors = $null
    $ast = [System.Management.Automation.Language.Parser]::ParseFile($bootstrap,[ref]$tokens,[ref]$parseErrors)
    if ($parseErrors.Count -ne 0) { throw 'Bootstrap syntax invalid' }
    $fn = $ast.Find({param($node) $node -is [System.Management.Automation.Language.FunctionDefinitionAst] -and $node.Name -eq 'Invoke-LoggedMaven'},$true)
    if (-not $fn) { throw 'Maven logging helper missing' }
    . ([scriptblock]::Create($fn.Extent.Text))
    $fake = Join-Path $temp 'fake-maven.cmd'
    @('@echo off','echo [INFO] compile','echo [ERROR] native stderr 1>&2','echo [INFO] final output','exit /b 7') | Set-Content -LiteralPath $fake -Encoding ASCII
    $log = Join-Path $temp 'fake-build.log'
    $code = Invoke-LoggedMaven -Executable $fake -MavenArguments @() -LogPath $log
    $logged = Get-Content -LiteralPath $log -Raw
    if ($code -ne 7 -or $logged -notmatch '\[INFO\] compile' -or $logged -notmatch '\[ERROR\] native stderr' -or $logged -notmatch '\[INFO\] final output') { throw "Maven output/exit code capture failed: $code / $logged" }
    Write-Host 'Bootstrap update, dirty guard, agent lock, JAR lock and Maven logging OK'
} finally {
    $env:MEGASKILL_HOME = $oldHome
    $env:MEGASKILL_SKILLS = $oldSkills
    Remove-Item -LiteralPath $temp -Recurse -Force -ErrorAction SilentlyContinue
}
