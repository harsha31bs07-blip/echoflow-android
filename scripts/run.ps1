# Debug verification: report lifecycle/status metadata without erasing saved data.
[CmdletBinding(PositionalBinding = $false)]
param(
    [Parameter(Mandatory = $true, Position = 0)][string]$Command,
    [Parameter(Position = 1)][string[]]$Answers = @(),
    [Parameter(Position = 2)][ValidateRange(1, 3600)][int]$TimeoutSec = 150,
    [Parameter(Position = 3)][switch]$NoRun,
    [Parameter(Position = 4)][switch]$KeepApp,
    [Parameter(Position = 5)][string]$AdbPath = 'C:\Android\Sdk\platform-tools\adb.exe',
    [Parameter(Position = 6)][ValidateRange(0, 10000)][int]$PollIntervalMs = 500,
    [ValidateSet('prism', 'beta')][string]$Edition = 'prism'
)
. "$PSScriptRoot\device-test.ps1" -Edition $Edition
Assert-EchoMainDevice $AdbPath
$appProcessId = Get-EchoProcessId $AdbPath
$seen = New-Object 'System.Collections.Generic.HashSet[string]'
$active = New-Object 'System.Collections.Generic.HashSet[string]'
foreach ($event in @(Get-EchoEvents $AdbPath $appProcessId)) {
    [void]$seen.Add($event.Key)
    if ($event.Kind -eq 'start') { [void]$active.Add($event.CommandId) }
    if ($event.Kind -eq 'end') { [void]$active.Remove($event.CommandId) }
}
if ($active.Count -gt 0) { throw 'A command is already in progress; verification did not interrupt it.' }
if (-not $KeepApp) { Invoke-EchoAdb $AdbPath @('shell','input','keyevent','KEYCODE_HOME') | Out-Null }
Send-EchoCommand $AdbPath $Command
$commandId = $null
$answered = 0
$runStatus = $null
$clock = [Diagnostics.Stopwatch]::StartNew()
while ($clock.Elapsed.TotalSeconds -lt $TimeoutSec) {
    foreach ($event in @(Get-EchoEvents $AdbPath $appProcessId)) {
        if (-not $seen.Add($event.Key)) { continue }
        if ($null -eq $commandId -and $event.Kind -eq 'start') { $commandId = $event.CommandId }
        if ($null -eq $commandId -or $event.CommandId -ne $commandId) { continue }
        switch ($event.Kind) {
            'ask' {
                Write-Output 'EchoFlow requested an answer (text omitted).'
                if ($answered -lt $Answers.Count) { Send-EchoCommand $AdbPath $Answers[$answered]; $answered++ }
            }
            'run' { $runStatus = $event.Status }
            'end' {
                if ($runStatus) { Write-Output "Command ended. Run status: $runStatus." }
                else { Write-Output 'Command ended; no run status recorded.' }
                return
            }
        }
    }
    if ($PollIntervalMs -gt 0) { Start-Sleep -Milliseconds $PollIntervalMs }
}
Invoke-EchoAdb $AdbPath @('shell','am','broadcast','-a','com.echoflow.DEBUG_COMMAND','-p',$EchoPackage,'--ez','stop','true') | Out-Null
throw 'Command verification timed out; Stop was requested. Completion was not verified.'
