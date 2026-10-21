$ErrorActionPreference = 'Stop'
$repo = Split-Path (Split-Path $PSScriptRoot -Parent) -Parent
$script:passed = 0
$script:failed = 0
function Check([string]$Name, [scriptblock]$Body) {
    try { & $Body; $script:passed++; Write-Output "PASS $Name" }
    catch { $script:failed++; Write-Output "FAIL $Name" }
}
function Assert([bool]$Condition) { if (-not $Condition) { throw 'Assertion failed' } }

$deviceScripts = @('scripts/run.ps1', 'scripts/install.ps1', 'scripts/echo.ps1', 'scripts/emptycart.ps1',
    'demo-production/final-v8/scripts/take.ps1', 'demo-production/final-v8/scripts/v8drive.ps1')
$source = ($deviceScripts | ForEach-Object { Get-Content -LiteralPath (Join-Path $repo $_) -Raw }) -join "`n"
Check 'device helpers never erase saved records or clear logcat' {
    Assert (-not ($source -match 'logcat\s+-c|files/(runs|flows).*?(?:-delete|rm)|rm\s+-r\s+files/(runs|flows)'))
}
Check 'installation leaves accessibility and other phone settings alone' {
    Assert (-not ($source -match 'settings\s+(put|delete)|pm\s+grant|svc\s+power|\buninstall\b|pm\s+clear'))
}
Check 'runner never extracts speech text slot values or screen dumps' {
    $runner = Get-Content -LiteralPath (Join-Path $repo 'scripts/run.ps1') -Raw
    Assert (-not ($runner -match 'say:|ask:|candidates:|debug_snap|cat files/runs|"slots"|Q:|A:'))
}
Check 'obsolete cart and demo entry points stop before using adb' {
    foreach ($path in @('scripts/emptycart.ps1','demo-production/final-v8/scripts/take.ps1','demo-production/final-v8/scripts/v8drive.ps1')) {
        $body = Get-Content -LiteralPath (Join-Path $repo $path) -Raw
        Assert ($body -match '(?m)^throw ')
        Assert (-not ($body -match '&.*adb|Start-Process|edge_tts'))
    }
}
Check 'all device helper files parse as PowerShell' {
    foreach ($path in $deviceScripts + @('scripts/device-test.ps1')) {
        $parseTokens = $null; $parseErrors = $null
        [void][System.Management.Automation.Language.Parser]::ParseFile((Join-Path $repo $path), [ref]$parseTokens, [ref]$parseErrors)
        Assert ($parseErrors.Count -eq 0)
    }
}

. (Join-Path $repo 'scripts/device-test.ps1')
$testRoot = Join-Path $env:TEMP ('echoflow-script-tests-' + [guid]::NewGuid().ToString('N'))
[void](New-Item -ItemType Directory -Path $testRoot)
$fakeAdb = Join-Path $testRoot 'fake-adb.ps1'
@'
$global:EchoFakeCalls.Add(($args -join ' '))
$global:LASTEXITCODE = 0
switch ($args[0]) {
    'devices' { 'List of devices attached'; "FAKE_LOCAL`tdevice"; if ($global:EchoFakeMultiple) { "FAKE_OTHER`tdevice" } }
    'shell' {
        if ($args -contains 'get-current-user') { $global:EchoFakeUser }
        elseif ($args -contains 'pidof') { '101' }
    }
    'install' {
        if ($global:EchoFakeInstallFailure) { $global:LASTEXITCODE = 1; 'synthetic private failure text' }
        else { 'Success' }
    }
    'logcat' {
        $global:EchoFakePoll++
        '1000.000 101 101 I EchoOrchestrator: command event=start id=1'
        if (-not $global:EchoFakeBusy) { '1000.001 101 101 I EchoOrchestrator: command event=end id=1' }
        if ($global:EchoFakeTimeout -or $global:EchoFakePoll -eq 1) { return }
        '1001.000 101 101 I EchoOrchestrator: command event=start id=7'
        '1001.001 101 101 I EchoOrchestrator: command event=ask id=7'
        '1001.002 101 101 I EchoVoice: tts event=done owner=VoiceIO id=u12'
        '1001.003 101 101 I EchoOrchestrator: command event=end id=2'
        '1001.004 101 101 I EchoOrchestrator: say: synthetic private reply'
        if ($global:EchoFakePoll -ge 4) {
            '1002.000 101 101 I EchoOrchestrator: command event=run id=7 status=HANDED_OFF'
            '1002.001 101 101 I EchoOrchestrator: command event=end id=7'
        }
    }
}
'@ | Set-Content -LiteralPath $fakeAdb -Encoding UTF8
function Reset-Fake {
    $global:EchoFakeCalls = New-Object 'System.Collections.Generic.List[string]'
    $global:EchoFakePoll = 0
    $global:EchoFakeUser = '0'
    $global:EchoFakeMultiple = $false
    $global:EchoFakeTimeout = $false
    $global:EchoFakeInstallFailure = $false
    $global:EchoFakeBusy = $false
}

Check 'event parser excludes content malformed statuses and other tags' {
    $events = @(ConvertTo-EchoEvents @(
        '1000.0 101 101 I EchoOrchestrator: command event=run id=7 status=HALTED',
        '1000.1 101 101 I EchoOrchestrator: command event=run id=7 status=private',
        '1000.2 101 101 I EchoOrchestrator: command event=run id=7',
        '1000.3 101 101 I EchoOrchestrator: command event=end id=7 status=HALTED',
        '1000.4 101 101 I EchoOrchestrator: command event=end id=7 private content',
        '1000.5 101 101 I OtherApp: command event=end id=7'))
    Assert ($events.Count -eq 1 -and $events[0].Status -eq 'HALTED')
}
Check 'command broadcasting quotes shell metacharacters without printing input' {
    Reset-Fake
    $output = @(Send-EchoCommand $fakeAdb 'synthetic quote '' ; $(synthetic)')
    Assert ($output.Count -eq 0)
    Assert ($global:EchoFakeCalls[0].EndsWith("--es text 'synthetic quote '\'' ; `$(synthetic)'"))
}
Check 'runner ignores old records and stale replies and answers each question once' {
    Reset-Fake
    $output = @(& (Join-Path $repo 'scripts/run.ps1') -Command 'synthetic private command' -Answers @('synthetic private answer') -KeepApp -AdbPath $fakeAdb -PollIntervalMs 0 -TimeoutSec 3)
    Assert ($global:EchoFakePoll -eq 4)
    Assert (@($global:EchoFakeCalls | Where-Object { $_ -match '--es text' }).Count -eq 2)
    Assert (($output -join ' ') -match 'Run status: HANDED_OFF')
    Assert (-not (($output -join ' ') -match 'synthetic private'))
    $logs = @($global:EchoFakeCalls | Where-Object { $_.StartsWith('logcat ') })
    Assert (@($logs | Where-Object { $_ -notmatch '--pid=101.*EchoOrchestrator:I \*:S' }).Count -eq 0)
    Assert (@($global:EchoFakeCalls | Where-Object { $_ -match 'run-as|logcat -c|snap|settings' }).Count -eq 0)
}
Check 'NoRun waits for this command to end rather than the first TTS callback' {
    Reset-Fake
    [void]@(& (Join-Path $repo 'scripts/run.ps1') -Command 'synthetic report' -NoRun -KeepApp -AdbPath $fakeAdb -PollIntervalMs 0 -TimeoutSec 3)
    Assert ($global:EchoFakePoll -eq 4)
}
Check 'runner timeout requests Stop and never claims completion' {
    Reset-Fake; $global:EchoFakeTimeout = $true
    $caught = $false
    try { & (Join-Path $repo 'scripts/run.ps1') -Command 'synthetic timeout' -KeepApp -AdbPath $fakeAdb -PollIntervalMs 20 -TimeoutSec 1 | Out-Null }
    catch { $caught = $_.Exception.Message -match 'timed out.*Completion was not verified' }
    Assert $caught
    Assert ($global:EchoFakeCalls[-1] -match '--ez stop true$')
}
Check 'secondary profiles are rejected before a command is sent' {
    Reset-Fake; $global:EchoFakeUser = '10'; $caught = $false
    try { & (Join-Path $repo 'scripts/run.ps1') -Command 'synthetic' -AdbPath $fakeAdb | Out-Null }
    catch { $caught = $_.Exception.Message -match 'main user profile' }
    Assert $caught
    Assert (@($global:EchoFakeCalls | Where-Object { $_ -match 'broadcast' }).Count -eq 0)
}
Check 'multiple connected devices are rejected' {
    Reset-Fake; $global:EchoFakeMultiple = $true; $caught = $false
    try { Assert-EchoMainDevice $fakeAdb } catch { $caught = $_.Exception.Message -match 'Exactly one' }
    Assert $caught
}
Check 'an existing command is left alone rather than interrupted by verification' {
    Reset-Fake; $global:EchoFakeBusy = $true; $caught = $false
    try { & (Join-Path $repo 'scripts/run.ps1') -Command 'synthetic' -KeepApp -AdbPath $fakeAdb -PollIntervalMs 0 -TimeoutSec 3 | Out-Null }
    catch { $caught = $_.Exception.Message -match 'already in progress' }
    Assert $caught
    Assert (@($global:EchoFakeCalls | Where-Object { $_ -match 'broadcast|keyevent' }).Count -eq 0)
}
$fakeApk = Join-Path $testRoot 'fake.apk'
[IO.File]::WriteAllBytes($fakeApk, [byte[]]@())
Check 'signature or install failures stop without changing data or settings' {
    Reset-Fake; $global:EchoFakeInstallFailure = $true; $caught = $false
    try { & (Join-Path $repo 'scripts/install.ps1') -ApkPath $fakeApk -AdbPath $fakeAdb | Out-Null }
    catch { $caught = $_.Exception.Message -eq 'ADB operation failed (exit 1).' }
    Assert $caught
    Assert ($global:EchoFakeCalls.Count -eq 3 -and $global:EchoFakeCalls[-1].StartsWith('install -r '))
}
Check 'successful APK replacement changes no accessibility or phone settings' {
    Reset-Fake
    [void]@(& (Join-Path $repo 'scripts/install.ps1') -ApkPath $fakeApk -AdbPath $fakeAdb)
    Assert ($global:EchoFakeCalls.Count -eq 3 -and $global:EchoFakeCalls[-1].StartsWith('install -r '))
}
Write-Output "Script checks: $script:passed passed, $script:failed failed"
if ($script:failed -gt 0) { exit 1 }
