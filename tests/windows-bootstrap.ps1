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
    $dirtyOutput = & powershell.exe -NoProfile -ExecutionPolicy Bypass -File $child 2>&1 | Out-String
    if ($LASTEXITCODE -eq 0 -or $dirtyOutput -notmatch 'Tracked local changes detected') { throw "Dirty guard failed: $dirtyOutput" }
    if ((Get-Content $child -Raw) -notmatch '# local edits') { throw 'Local edits lost' }
    RunGit @('-C',$checkout,'restore','setup.ps1')
    # Clean checkout must pull and invoke the newly downloaded bootstrap.
    & powershell.exe -NoProfile -ExecutionPolicy Bypass -File $child
    if ($LASTEXITCODE -ne 0 -or -not (Test-Path (Join-Path $checkout 'updated.marker'))) { throw 'Update/reload failed' }
    Write-Host 'Bootstrap update and dirty guard OK'
} finally {
    $env:MEGASKILL_HOME = $oldHome
    $env:MEGASKILL_SKILLS = $oldSkills
    Remove-Item -LiteralPath $temp -Recurse -Force -ErrorAction SilentlyContinue
}
