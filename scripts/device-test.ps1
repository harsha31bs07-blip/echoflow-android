# Preserve the edition when dot-sourced by install.ps1 without explicit arguments.
param([ValidateSet('prism', 'beta')][string]$Edition = $(if ($Edition -in @('prism', 'beta')) { $Edition } else { 'prism' }))

$ErrorActionPreference = 'Stop'
$EchoPackage = if ($Edition -eq 'beta') { 'app.tryechoflow' } else { 'com.echoflow' }

function Invoke-EchoAdb([string]$AdbPath, [string[]]$Arguments) {
    $output = @(& $AdbPath @Arguments 2>&1)
    if ($LASTEXITCODE -ne 0) { throw "ADB operation failed (exit $LASTEXITCODE)." }
    return $output
}

function Assert-EchoMainDevice([string]$AdbPath) {
    $devices = @(Invoke-EchoAdb $AdbPath @('devices') | Where-Object { $_ -match '^\S+\s+(device|offline|unauthorized)\s*$' })
    if ($devices.Count -ne 1 -or $devices[0] -notmatch '\sdevice\s*$') { throw 'Exactly one authorized device is required.' }
    $profile = (Invoke-EchoAdb $AdbPath @('shell', 'am', 'get-current-user')) -join ''
    if ($profile.Trim() -ne '0') { throw 'Only the main user profile is supported.' }
}

function Get-EchoProcessId([string]$AdbPath) {
    $processId = ((Invoke-EchoAdb $AdbPath @('shell', 'pidof', '-s', $EchoPackage)) -join '').Trim()
    if ($processId -notmatch '^\d+$') { throw 'EchoFlow must be running before verification.' }
    return $processId
}

function ConvertTo-EchoEvents([string[]]$Lines) {
    foreach ($line in $Lines) {
        if ($line -match '^\s*(?<stamp>\d+\.\d+)\s+\d+\s+\d+\s+[DIWEF]\s+EchoOrchestrator\s*:\s+command event=(?<kind>start|ask|end|run) id=(?<id>\d+)(?: status=(?<status>COMPLETED|HANDED_OFF|HALTED|CANCELLED))?\s*$') {
            if (($Matches.kind -eq 'run') -ne [bool]$Matches.status) { continue }
            [pscustomobject]@{ Key=$Matches.stamp+'|'+$Matches.kind+'|'+$Matches.id; Kind=$Matches.kind; CommandId=$Matches.id; Status=$Matches.status }
        }
    }
}

function Get-EchoEvents([string]$AdbPath, [string]$AppProcessId) {
    ConvertTo-EchoEvents @(Invoke-EchoAdb $AdbPath @('logcat', '-d', '-v', 'epoch', "--pid=$AppProcessId", 'EchoOrchestrator:I', '*:S'))
}

function Send-EchoCommand([string]$AdbPath, [string]$Text) {
    $quoted = "'" + $Text.Replace("'", "'\''") + "'"
    Invoke-EchoAdb $AdbPath @('shell', "am broadcast -a com.echoflow.DEBUG_COMMAND -p $EchoPackage --es text $quoted") | Out-Null
}
