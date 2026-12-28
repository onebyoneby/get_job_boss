# Start the local application with its Java and database prerequisites.
$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

if (-not $env:JAVA_HOME -or -not (Test-Path "$env:JAVA_HOME/bin/java.exe")) {
    $jdk = Get-ChildItem "$env:USERPROFILE/.gradle/jdks" -Directory -ErrorAction SilentlyContinue |
        Where-Object { Test-Path "$($_.FullName)/bin/java.exe" } | Select-Object -First 1
    if (-not $jdk) { throw 'Please install JDK 21 and configure JAVA_HOME (see INSTALL.md).' }
    $env:JAVA_HOME = $jdk.FullName
}
$env:Path = "$env:JAVA_HOME/bin;$env:Path"
$env:SERVER_ADDRESS = '127.0.0.1'
if ($env:JAVA_TOOL_OPTIONS -notmatch 'jdk.net.unixdomain.tmpdir') {
    $env:JAVA_TOOL_OPTIONS = "$env:JAVA_TOOL_OPTIONS -Djdk.net.unixdomain.tmpdir=$env:SystemRoot\Temp".Trim()
}
if (-not (Test-Path 'db')) {
    New-Item -ItemType Directory -Path 'db' | Out-Null
}
if (-not (Test-Path 'db/getjobs.db')) {
    if (Test-Path 'db/getjobs.db.template') {
        Copy-Item 'db/getjobs.db.template' 'db/getjobs.db'
        Write-Host '已从 db/getjobs.db.template 初始化本地数据库: db/getjobs.db'
    } else {
        throw 'Missing db/getjobs.db. Copy db/getjobs.db.template to db/getjobs.db first (see INSTALL.md).'
    }
}
& ./gradlew.bat bootRun @args
exit $LASTEXITCODE
