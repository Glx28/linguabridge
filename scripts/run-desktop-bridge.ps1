[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [ValidateSet('zh', 'ja', 'fr')]
    [string] $Language,

    [ValidateSet('reader', 'clipboard')]
    [string] $Receiver = 'reader',

    [string] $Python = 'python',
    [string] $KimochiPath = 'kimochi',
    [string] $DbPath,
    [string] $LogDir,

    [ValidateRange(1, 65535)]
    [int] $ReaderPort = 18765,

    [ValidateRange(0.0, 1.0)]
    [double] $MinimumConfidence = 0.65,

    [string] $Cdp = 'http://127.0.0.1:9224',
    [switch] $NoKimochiAutoOcr,
    [switch] $DryRun
)

$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot

if (-not $DbPath) {
    $stateRoot = Join-Path $env:LOCALAPPDATA 'MigakuImmersionBridge'
    $DbPath = Join-Path $stateRoot 'bridge-history.sqlite3'
} else {
    $stateRoot = Split-Path -Parent $DbPath
}
if (-not $LogDir) { $LogDir = Join-Path $stateRoot 'logs' }
$DbPath = [System.IO.Path]::GetFullPath($DbPath)
$LogDir = [System.IO.Path]::GetFullPath($LogDir)
$readerEndpoint = "http://127.0.0.1:$ReaderPort"

function ConvertTo-WindowsArgument {
    param([Parameter(Mandatory = $true)][AllowEmptyString()][string] $Value)

    if ($Value.Length -gt 0 -and $Value -notmatch '[\s"]') { return $Value }
    $builder = [System.Text.StringBuilder]::new()
    [void] $builder.Append('"')
    $slashes = 0
    foreach ($character in $Value.ToCharArray()) {
        if ($character -eq '\') {
            $slashes++
            continue
        }
        if ($character -eq '"') {
            [void] $builder.Append(('\' * (2 * $slashes + 1)))
            [void] $builder.Append('"')
            $slashes = 0
            continue
        }
        if ($slashes) { [void] $builder.Append(('\' * $slashes)) }
        [void] $builder.Append($character)
        $slashes = 0
    }
    if ($slashes) { [void] $builder.Append(('\' * (2 * $slashes))) }
    [void] $builder.Append('"')
    return $builder.ToString()
}

function Format-Command {
    param([string] $FilePath, [string[]] $ArgumentList)
    return ((@($FilePath) + @($ArgumentList) | ForEach-Object { ConvertTo-WindowsArgument ([string] $_) }) -join ' ')
}

function Format-ArgumentList {
    param([string[]] $ArgumentList)
    return (($ArgumentList | ForEach-Object { ConvertTo-WindowsArgument ([string] $_) }) -join ' ')
}

$readerArguments = @('-u', '-m', 'bridge.live_reader', '--host', '127.0.0.1', '--port', [string] $ReaderPort)
$bridgeArguments = @('-u', '-m', 'bridge.desktop_bridge', '--language', $Language,
    '--receiver', $Receiver, '--minimum-confidence', $MinimumConfidence.ToString([System.Globalization.CultureInfo]::InvariantCulture),
    '--reader-endpoint', $readerEndpoint,
    '--cdp', $Cdp, '--kimochi-path', $KimochiPath, '--db', $DbPath)
if ($NoKimochiAutoOcr) { $bridgeArguments += '--no-kimochi-auto-ocr' }

if ($DryRun) {
    Write-Output "Project: $projectRoot"
    Write-Output "Language: $Language"
    Write-Output "Receiver: $Receiver"
    if ($NoKimochiAutoOcr) { Write-Output 'Kimochi Auto OCR: unchanged' }
    else { Write-Output 'Kimochi Auto OCR: on for this session' }
    Write-Output "Database: $DbPath"
    Write-Output "Log directory: $LogDir"
    if ($Receiver -eq 'reader') { Write-Output ("Reader: " + (Format-Command $Python $readerArguments)) }
    Write-Output ("Bridge: " + (Format-Command $Python $bridgeArguments))
    exit 0
}

if (-not (Get-Command $Python -ErrorAction SilentlyContinue)) {
    throw "Python executable not found: $Python"
}
if (-not (Get-Command $KimochiPath -ErrorAction SilentlyContinue)) {
    throw "Kimochi executable not found: $KimochiPath"
}
New-Item -ItemType Directory -Force -Path (Split-Path -Parent $DbPath), $LogDir | Out-Null

$readerProcess = $null
$bridgeProcess = $null
$runTag = Get-Date -Format 'yyyyMMdd-HHmmss'
try {
    if ($Receiver -eq 'reader') {
        $probe = [System.Net.Sockets.TcpClient]::new()
        try {
            $probe.Connect('127.0.0.1', $ReaderPort)
            throw "127.0.0.1:$ReaderPort is already in use; refusing to attach to an unknown local server"
        } catch [System.Net.Sockets.SocketException] {
            # No listener is the expected state; start only our own reader.
        } finally {
            $probe.Dispose()
        }

        $readerProcess = Start-Process -FilePath $Python -ArgumentList (Format-ArgumentList $readerArguments) `
            -WorkingDirectory $projectRoot -PassThru -NoNewWindow `
            -RedirectStandardOutput (Join-Path $LogDir "live-reader-$runTag.stdout.log") `
            -RedirectStandardError (Join-Path $LogDir "live-reader-$runTag.stderr.log")

        $ready = $false
        for ($attempt = 0; $attempt -lt 50; $attempt++) {
            if ($readerProcess.HasExited) { break }
            try {
                $response = Invoke-WebRequest -Uri "$readerEndpoint/api/status" -TimeoutSec 1 -UseBasicParsing
                if ($response.StatusCode -eq 200) { $ready = $true; break }
            } catch { }
            Start-Sleep -Milliseconds 100
        }
        if (-not $ready) { throw "Reader failed to start; inspect $LogDir" }
        Write-Host "Migaku reader: $readerEndpoint/read/$Language"
    }

    $bridgeProcess = Start-Process -FilePath $Python -ArgumentList (Format-ArgumentList $bridgeArguments) `
        -WorkingDirectory $projectRoot -PassThru -NoNewWindow `
        -RedirectStandardOutput (Join-Path $LogDir "desktop-bridge-$runTag.stdout.log") `
        -RedirectStandardError (Join-Path $LogDir "desktop-bridge-$runTag.stderr.log")

    Write-Host "Migaku bridge running for $Language; logs: $LogDir"
    while (-not $bridgeProcess.HasExited) { Start-Sleep -Milliseconds 500 }
    $bridgeProcess.WaitForExit()
    exit $bridgeProcess.ExitCode
} finally {
    if ($bridgeProcess -and -not $bridgeProcess.HasExited) {
        # When Ctrl+C is sent to this shared console, Python handles it and
        # performs its own SQLite/Kimochi cleanup. Allow it to finish first.
        try { $bridgeProcess.WaitForExit(15000) | Out-Null } catch { }
        if (-not $bridgeProcess.HasExited) {
            & taskkill.exe /PID $bridgeProcess.Id /T /F *> $null
        }
    }
    if ($readerProcess -and -not $readerProcess.HasExited) {
        Stop-Process -Id $readerProcess.Id -Force -ErrorAction SilentlyContinue
        try { $readerProcess.WaitForExit(3000) | Out-Null } catch { }
    }
}
