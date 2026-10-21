# Install a supplied debug APK, or build one when -ApkPath is omitted.
# -Edition prism (com.echoflow, the PRISM demo app; default) or beta (app.tryechoflow).
param([switch]$Test, [string]$ApkPath, [ValidateSet('prism', 'beta')][string]$Edition = 'prism',
    [string]$AdbPath = 'C:\Android\Sdk\platform-tools\adb.exe')
. "$PSScriptRoot\device-test.ps1"
if (-not $ApkPath) {
    # JDK 17-21: an existing JAVA_HOME wins, else the IntelliJ-downloaded JBR 21 in the user's home.
    $jbr = Join-Path $env:USERPROFILE '.jdks\jbr-21.0.11'
    if (-not $env:JAVA_HOME -and (Test-Path $jbr)) { $env:JAVA_HOME = $jbr }
    $flavor = $Edition.Substring(0, 1).ToUpper() + $Edition.Substring(1)
    $tasks = @(":app:assemble${flavor}Debug")
    if ($Test) { $tasks = @(':core:test') + $tasks }
    & .\gradlew.bat @tasks --console=plain *> "$env:TEMP\echoflow-build.log"
    if ($LASTEXITCODE -ne 0) { throw 'Build failed. Installation was not attempted.' }
    $ApkPath = "app\build\outputs\apk\$Edition\debug\app-$Edition-debug.apk"
}
if (-not (Test-Path -LiteralPath $ApkPath -PathType Leaf)) { throw 'APK file not found.' }
Assert-EchoMainDevice $AdbPath
Invoke-EchoAdb $AdbPath @('install','-r',$ApkPath) | Out-Null
Write-Output 'APK installed. If Android disabled accessibility, enable EchoFlow manually; other services and phone settings were left unchanged.'
