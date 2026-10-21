# Debug helper for device testing (debug builds only).
#   .\scripts\echo.ps1 snap            -> print current screen elements (index, centre x,y, class, flags, id, label)
#   .\scripts\echo.ps1 say "order ..." -> send a command as if spoken
#   .\scripts\echo.ps1 done|stop       -> press Done / Stop
#   .\scripts\echo.ps1 tap X Y         -> tap the screen
#   .\scripts\echo.ps1 log             -> recent EchoFlow log lines
[CmdletBinding(PositionalBinding = $false)]
param([Parameter(Position = 0)][string]$cmd, [Parameter(Position = 1)][string]$a1,
    [Parameter(Position = 2)][string]$a2, [ValidateSet('prism', 'beta')][string]$Edition = 'prism')
. "$PSScriptRoot\device-test.ps1" -Edition $Edition
$adb = "C:\Android\Sdk\platform-tools\adb.exe"
Assert-EchoMainDevice $adb
$act = "com.echoflow.DEBUG_COMMAND"
switch ($cmd) {
    "snap" {
        & $adb shell am broadcast -a $act -p $EchoPackage --ez snap true | Out-Null
        Start-Sleep -Milliseconds 900
        & $adb shell run-as $EchoPackage cat files/debug_snap.txt
    }
    "say"  { Send-EchoCommand $adb $a1 }
    "done" { & $adb shell am broadcast -a $act -p $EchoPackage --ez done true | Out-Null }
    "stop" { & $adb shell am broadcast -a $act -p $EchoPackage --ez stop true | Out-Null }
    "tap"  { & $adb shell input tap $a1 $a2 }
    "find" {
        # Tap the first element whose view id or label contains $a1 (optionally only clickable: $a2 = "C").
        & $adb shell am broadcast -a $act -p $EchoPackage --ez snap true | Out-Null
        Start-Sleep -Milliseconds 900
        $line = & $adb shell run-as $EchoPackage cat files/debug_snap.txt | Select-Object -Skip 1 |
            Where-Object { $f = $_ -split "`t"; ($f[4] -like "*$a1*" -or $f[5] -like "*$a1*") -and (-not $a2 -or $f[3] -like "*$a2*") } |
            Select-Object -First 1
        if (-not $line) { "not found: $a1"; return }
        $xy = ($line -split "`t")[1] -split ","
        & $adb shell input tap $xy[0] $xy[1]
        "tapped: $line"
    }
    "shot" {
        $out = if ($a1) { $a1 } else { "$env:TEMP\echo_shot.png" }
        & $adb shell screencap -p /sdcard/echo_shot.png
        & $adb pull /sdcard/echo_shot.png $out | Out-Null
        & $adb shell rm /sdcard/echo_shot.png
        $out
    }
    "log"  { Get-EchoEvents $adb (Get-EchoProcessId $adb) | Select-Object -Last 25 Kind,CommandId,Status }
}
