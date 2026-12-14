
package com.trupload.service.RTR;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.trupload.config.RtrProperties;
import com.trupload.config.RteProperties;

@Service
public class RemoteExecutionService {

    private static final Logger LOGGER = LoggerFactory.getLogger(RemoteExecutionService.class);

    // ============================================================
    // COMMON LOGGING CONSTANTS
    // ============================================================

    private static final DateTimeFormatter LOG_TIMESTAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    private static final DateTimeFormatter LOG_FILE_TIMESTAMP = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS");

    // ============================================================
    // RTR MARKERS
    // ============================================================

    private static final String EXIT_CODE_MARKER = "__RTR_EXIT_CODE__=";
    private static final String OUTPUT_PATH_MARKER = "__RTR_OUTPUT_PATH__=";
    private static final String FILE_CREATED_MARKER = "__RTR_FILE_CREATED__=";
    private static final String FILE_UPDATED_MARKER = "__RTR_FILE_UPDATED__=";
    private static final String FILE_SIZE_MARKER = "__RTR_FILE_SIZE__=";
    private static final String FILE_LAST_WRITE_MARKER = "__RTR_FILE_LAST_WRITE__=";
    private static final String TOOL_OUTPUT_MARKER = "__RTR_TOOL_OUTPUT_B64__=";
    // ============================================================
    // RTE MARKERS
    // ============================================================

    private static final String RTE_EXIT_CODE_MARKER = "__RTE_EXIT_CODE__=";
    private static final String RTE_INPUT_PATH_MARKER = "__RTE_INPUT_PATH__=";
    private static final String RTE_OUTPUT_PATH_MARKER = "__RTE_OUTPUT_PATH__=";
    private static final String RTE_FILE_CREATED_MARKER = "__RTE_FILE_CREATED__=";
    private static final String RTE_FILE_UPDATED_MARKER = "__RTE_FILE_UPDATED__=";
    private static final String RTE_FILE_SIZE_MARKER = "__RTE_FILE_SIZE__=";
    private static final String RTE_FILE_LAST_WRITE_MARKER = "__RTE_FILE_LAST_WRITE__=";
    private static final String RTE_TOOL_OUTPUT_MARKER = "__RTE_TOOL_OUTPUT_B64__=";

    // ============================================================
    // EXISTING RTR POWERSHELL SCRIPT
    // ============================================================

    private static final String POWERSHELL_SCRIPT = """
            $ErrorActionPreference = 'Stop'
            $remoteScript = {
                param(
                    [string] $ExecutablePath,
                    [string] $OutputDirectory,
                    [string] $FileExtension,
                    [string] $Dsn,
                    [string] $DatabaseUsername,
                    [string] $DatabasePassword,
                    [string] $RouteGroupId
                )
                $ErrorActionPreference = 'Stop'
                if (-not (Test-Path -LiteralPath $ExecutablePath -PathType Leaf)) {
                    throw 'Configured ie.exe was not found on the RTR server.'
                }
                if (-not (Test-Path -LiteralPath $OutputDirectory -PathType Container)) {
                    New-Item -ItemType Directory -Path $OutputDirectory -Force | Out-Null
                }
                $outputPath = Join-Path $OutputDirectory ($RouteGroupId + '.' + $FileExtension)
                $priorFile = $null
                if (Test-Path -LiteralPath $outputPath -PathType Leaf) {
                    $priorFile = Get-Item -LiteralPath $outputPath
                }
                $taskId = [Guid]::NewGuid().ToString('N').Substring(0, 12)
                $taskName = 'TRUpload_RTR_' + $taskId
                $batPath = Join-Path $env:TEMP ('trupload_rtr_' + $taskId + '.bat')
                $exitCodePath = Join-Path $env:TEMP ('trupload_rtr_' + $taskId + '.exit')
                $executableDirectory = Split-Path -Parent $ExecutablePath
                $batLines = @(
                    '@echo off',
                    ('cd /d "' + $executableDirectory + '"'),
                    ('"' + $ExecutablePath + '" /e /r /oy /dsn:' + $Dsn + ' /UID:' + $DatabaseUsername + ' /PWD:' + $DatabasePassword + ' "/DATA:routegroupid = ' + $RouteGroupId + '" "' + $outputPath + '"'),
                    'set "RTR_EC=%ERRORLEVEL%"',
                    ('>"' + $exitCodePath + '" echo %RTR_EC%'),
                    'exit /b %RTR_EC%'
                )
                [System.IO.File]::WriteAllLines($batPath, $batLines, [System.Text.Encoding]::ASCII)
                $exitCode = ''
                $toolOutputText = ''
                try {
                    $createOutput = @(& schtasks /Create /TN $taskName /TR ('"' + $batPath + '"') /SC ONCE /ST 23:59 /IT /F 2>&1)
                    if ($LASTEXITCODE -ne 0) {
                        throw ('Failed to create scheduled task for ie.exe: ' + (($createOutput | ForEach-Object { $_.ToString() }) -join ' '))
                    }
                    $runOutput = @(& schtasks /Run /TN $taskName 2>&1)
                    if ($LASTEXITCODE -ne 0) {
                        throw ('Failed to start scheduled task for ie.exe: ' + (($runOutput | ForEach-Object { $_.ToString() }) -join ' '))
                    }
                    $deadline = (Get-Date).AddSeconds(240)
                    while (-not (Test-Path -LiteralPath $exitCodePath -PathType Leaf)) {
                        if ((Get-Date) -gt $deadline) {
                            throw 'Timed out waiting for ie.exe scheduled task to finish (verify an interactive user session is open on the RTR server).'
                        }
                        Start-Sleep -Milliseconds 500
                    }
                    $exitCode = (Get-Content -LiteralPath $exitCodePath -ErrorAction Stop | Select-Object -First 1).Trim()
                } finally {
                    & schtasks /Delete /TN $taskName /F 2>&1 | Out-Null
                    Remove-Item -LiteralPath $batPath -Force -ErrorAction SilentlyContinue
                    Remove-Item -LiteralPath $exitCodePath -Force -ErrorAction SilentlyContinue
                }
                $toolOutputEncoded = [Convert]::ToBase64String(
                    [Text.Encoding]::UTF8.GetBytes($toolOutputText))
                $fileCreated = Test-Path -LiteralPath $outputPath -PathType Leaf
                $fileUpdated = $false
                $fileSize = 0
                $fileLastWrite = ''
                if ($fileCreated) {
                    $file = Get-Item -LiteralPath $outputPath
                    $fileSize = $file.Length
                    $fileLastWrite = $file.LastWriteTimeUtc.ToString('o')
                    $fileUpdated = $null -eq $priorFile `
                        -or $file.Length -ne $priorFile.Length `
                        -or $file.LastWriteTimeUtc.Ticks -ne $priorFile.LastWriteTimeUtc.Ticks `
                        -or $file.CreationTimeUtc.Ticks -ne $priorFile.CreationTimeUtc.Ticks
                }
                Write-Output ('__RTR_EXIT_CODE__=' + $exitCode)
                Write-Output ('__RTR_OUTPUT_PATH__=' + $outputPath)
                Write-Output ('__RTR_FILE_CREATED__=' + $fileCreated.ToString().ToLowerInvariant())
                Write-Output ('__RTR_FILE_UPDATED__=' + $fileUpdated.ToString().ToLowerInvariant())
                Write-Output ('__RTR_FILE_SIZE__=' + $fileSize)
                Write-Output ('__RTR_FILE_LAST_WRITE__=' + $fileLastWrite)
                Write-Output ('__RTR_TOOL_OUTPUT_B64__=' + $toolOutputEncoded)
            }

            $timeoutMilliseconds = [int]$env:RTR_CONNECTION_TIMEOUT_SECONDS * 1000
            $sessionOption = New-PSSessionOption -OpenTimeout $timeoutMilliseconds -OperationTimeout $timeoutMilliseconds
            $invokeParameters = @{
                ComputerName = $env:RTR_REMOTE_SERVER
                ScriptBlock = $remoteScript
                ArgumentList = @(
                    $env:RTR_EXECUTABLE_PATH,
                    $env:RTR_OUTPUT_DIRECTORY,
                    $env:RTR_FILE_EXTENSION,
                    $env:RTR_DSN,
                    $env:RTR_DATABASE_USERNAME,
                    $env:RTR_DATABASE_PASSWORD,
                    $env:RTR_ROUTE_GROUP_ID
                )
                SessionOption = $sessionOption
                ErrorAction = 'Stop'
            }
            if (-not [string]::IsNullOrWhiteSpace($env:RTR_REMOTE_USERNAME)) {
                $securePassword = ConvertTo-SecureString $env:RTR_REMOTE_PASSWORD -AsPlainText -Force
                $invokeParameters.Credential = [System.Management.Automation.PSCredential]::new(
                    $env:RTR_REMOTE_USERNAME, $securePassword)
            }
            try {
                Invoke-Command @invokeParameters
            } catch {
                [Console]::Error.WriteLine($_.ToString())
                exit 1
            }
            """;
    // copy/combine of rtr for mainframe.
    private static final String RTR_COPY_POWERSHELL_SCRIPT = """
            $ErrorActionPreference = 'Stop'

            $remoteScript = {
                param(
                        [string] $SourceFilePaths,
                        [string] $DestinationFilePath,
                        [string] $MainframeFtpHost,
                        [string] $MainframeFtpUsername,
                        [string] $MainframeFtpPassword,
                        [int] $MainframeFtpLrecl,
                        [string] $MainframeFtpRecfm,
                        [int] $MainframeFtpBlockSize
                    )

                    $ErrorActionPreference = 'Stop'

                    $sourceList = @($SourceFilePaths -split ';' | ForEach-Object { $_.Trim() } | Where-Object { $_ -ne '' })
                    if ($sourceList.Count -eq 0) {
                        throw 'No source RTR files were provided for Mainframe RTR generation.'
                    }

                    foreach ($sourceFilePath in $sourceList) {
                        if (-not (Test-Path -LiteralPath $sourceFilePath -PathType Leaf)) {
                            throw ('Original RTR file was not found: ' + $sourceFilePath)
                        }
                    }

                    $destinationDirectory = Split-Path -Parent $DestinationFilePath

                    if (-not (Test-Path -LiteralPath $destinationDirectory -PathType Container)) {
                        New-Item -ItemType Directory -Path $destinationDirectory -Force | Out-Null
                    }

                    $outStream = [System.IO.File]::Open(
                        $DestinationFilePath,
                        [System.IO.FileMode]::Create,
                        [System.IO.FileAccess]::Write,
                        [System.IO.FileShare]::None
                    )
                    try {
                        foreach ($sourceFilePath in $sourceList) {
                            $bytes = [System.IO.File]::ReadAllBytes($sourceFilePath)
                            if ($bytes.Length -gt 0) {
                                $outStream.Write($bytes, 0, $bytes.Length)
                            }
                        }
                    } finally {
                        $outStream.Dispose()
                    }

                    if (-not (Test-Path -LiteralPath $DestinationFilePath -PathType Leaf)) {
                        throw 'Additional RTR file was not created.'
                    }

                    $file = Get-Item -LiteralPath $DestinationFilePath
                    $remoteDatasetName = [System.IO.Path]::GetFileNameWithoutExtension($file.Name)
                    $ftpScriptPath = Join-Path $env:TEMP ('trupload_mainframe_rtr_' + [Guid]::NewGuid().ToString('N') + '.txt')
                    $ftpOutputPath = Join-Path $env:TEMP ('trupload_mainframe_ftp_out_' + [Guid]::NewGuid().ToString('N') + '.txt')

                    $ftpScriptLines = @(
                        ('open ' + $MainframeFtpHost),
                        ('user ' + $MainframeFtpUsername + ' ' + $MainframeFtpPassword),
                        'binary',
                        ('quote site lrecl=' + $MainframeFtpLrecl + ' recfm=' + $MainframeFtpRecfm + ' blksize=' + $MainframeFtpBlockSize),
                        ("put " + $file.Name + " '" + $remoteDatasetName + "'"),
                        ("dir '" + $remoteDatasetName + "'"),
                        'bye'
                    )

                    try {
                        [System.IO.File]::WriteAllLines(
                            $ftpScriptPath,
                            $ftpScriptLines,
                            [System.Text.Encoding]::ASCII)

                        $ftpExecutable = @(
                            & where.exe ftp.exe 2>$null
                        ) | Select-Object -First 1

                        if ($null -eq $ftpExecutable -or $ftpExecutable.Trim().Length -eq 0) {
                            throw 'Windows FTP client (ftp.exe) was not found on the remote server PATH.'
                        }

                        $ftpExecutable = $ftpExecutable.Trim()

                        if (-not (Test-Path -LiteralPath $ftpExecutable -PathType Leaf)) {
                            throw ('FTP executable was found but does not exist: ' + $ftpExecutable)
                        }

                        Push-Location -LiteralPath $destinationDirectory
                        $previousErrorActionPreference = $ErrorActionPreference
                        $ErrorActionPreference = 'Continue'
                        try {
                            cmd /c ("`"`"" + $ftpExecutable + "`" -n -i -s:`"" + $ftpScriptPath + "`" > `"" + $ftpOutputPath + "`" 2>&1`"")
                            $ftpExitCode = $LASTEXITCODE
                            if (Test-Path -LiteralPath $ftpOutputPath -PathType Leaf) {
                                $ftpOutputText = [System.IO.File]::ReadAllText($ftpOutputPath)
                            } else {
                                $ftpOutputText = ''
                            }
                        } finally {
                            $ErrorActionPreference = $previousErrorActionPreference
                            Pop-Location
                        }

                        $transferSucceeded = $ftpOutputText.Contains('Volume Unit') -and $ftpOutputText.Contains('Dsname') -and ($ftpOutputText -notmatch '(?i)No data sets found')
                        $transferFailed = $ftpOutputText -match '(?i)(530\s|550\s|553\s|425\s|426\s|450\s|451\s|not connected|login failed|access denied|no such file|no data sets found|unknown host|connection closed|timed out|failed|refused)'

                        if ($ftpExitCode -ne 0 -or -not $transferSucceeded -or $transferFailed) {
                            throw ("Mainframe FTP transfer failed (exit=$ftpExitCode, ok=$transferSucceeded, fail=$transferFailed). FTP output: " + $ftpOutputText)
                        }
                    } finally {
                        Remove-Item -LiteralPath $ftpScriptPath -Force -ErrorAction SilentlyContinue
                        Remove-Item -LiteralPath $ftpOutputPath -Force -ErrorAction SilentlyContinue
                    }

                    Write-Output ('__RTR_COPY_SOURCE__=' + $SourceFilePaths)
                    Write-Output ('__RTR_COPY_DESTINATION__=' + $DestinationFilePath)
                    Write-Output ('__RTR_COPY_SIZE__=' + $file.Length)
                    Write-Output ('__RTR_FTP_SUCCESS__=true')
                    Write-Output ('__RTR_FTP_DATASET__=' + $remoteDatasetName)
                }

                $timeoutMilliseconds = [int]$env:RTR_CONNECTION_TIMEOUT_SECONDS * 1000

                $sessionOption = New-PSSessionOption `
                    -OpenTimeout $timeoutMilliseconds `
                    -OperationTimeout $timeoutMilliseconds

                $invokeParameters = @{
                    ComputerName = $env:RTR_REMOTE_SERVER
                    ScriptBlock = $remoteScript
                    ArgumentList = @(
                        $env:RTR_COPY_SOURCE_PATH,
                        $env:RTR_COPY_DESTINATION_PATH,
                        $env:RTR_MAINFRAME_FTP_HOST,
                        $env:RTR_MAINFRAME_FTP_USERNAME,
                        $env:RTR_MAINFRAME_FTP_PASSWORD,
                        [int]$env:RTR_MAINFRAME_FTP_LRECL,
                        $env:RTR_MAINFRAME_FTP_RECFM,
                        [int]$env:RTR_MAINFRAME_FTP_BLOCK_SIZE
                    )
                    SessionOption = $sessionOption
                    ErrorAction = 'Stop'
                }

                if (-not [string]::IsNullOrWhiteSpace($env:RTR_REMOTE_USERNAME)) {
                    $securePassword = ConvertTo-SecureString `
                        $env:RTR_REMOTE_PASSWORD -AsPlainText -Force

                    $invokeParameters.Credential = [System.Management.Automation.PSCredential]::new(
                        $env:RTR_REMOTE_USERNAME,
                        $securePassword)
                }

                try {
                    Invoke-Command @invokeParameters
                } catch {
                    [Console]::Error.WriteLine($_.ToString())
                    exit 1
                }
                """;

    // ============================================================
    // NEW RTE POWERSHELL SCRIPT
    // ============================================================

    private static final String RTE_POWERSHELL_SCRIPT = """
            $ErrorActionPreference = 'Stop'

            $remoteScript = {
                param(
                    [string] $ExecutablePath,
                    [string] $InputFilePath,
                    [string] $OutputFilePath,
                    [int] $ExecutionTimeoutSeconds
                )

                $ErrorActionPreference = 'Stop'

                if (-not (Test-Path -LiteralPath $ExecutablePath -PathType Leaf)) {
                    throw 'Configured convertfile.exe was not found on the OPTMS server.'
                }

                if (-not (Test-Path -LiteralPath $InputFilePath -PathType Leaf)) {
                    throw ('Input RTR file was not found: ' + $InputFilePath)
                }

                $outputDirectory = Split-Path -Parent $OutputFilePath

                if (-not (Test-Path -LiteralPath $outputDirectory -PathType Container)) {
                    New-Item -ItemType Directory -Path $outputDirectory -Force | Out-Null
                }

                $priorFile = $null

                if (Test-Path -LiteralPath $OutputFilePath -PathType Leaf) {
                    $priorFile = Get-Item -LiteralPath $OutputFilePath
                }

                $taskId = [Guid]::NewGuid().ToString('N').Substring(0, 12)

                $taskName = 'TRUpload_RTE_' + $taskId

                $batPath = Join-Path $env:TEMP ('trupload_rte_' + $taskId + '.bat')
                $exitCodePath = Join-Path $env:TEMP ('trupload_rte_' + $taskId + '.exit')
                $toolOutputPath = Join-Path $env:TEMP ('trupload_rte_' + $taskId + '.out')

                $batLines = @(
                    '@echo off',
                    ('"' + $ExecutablePath + '" /typeroute /sourceTR /overwriteyes "' + $InputFilePath + '" "' + $OutputFilePath + '" > "' + $toolOutputPath + '" 2>&1'),
                    'set "RTE_EC=%ERRORLEVEL%"',
                    ('>"' + $exitCodePath + '" echo %RTE_EC%'),
                    'exit /b %RTE_EC%'
                )

                [System.IO.File]::WriteAllLines(
                    $batPath,
                    $batLines,
                    [System.Text.Encoding]::ASCII
                )

                $exitCode = ''
                $toolOutputText = ''

                try {

                    $createOutput = @(
                        & schtasks /Create /TN $taskName /TR ('"' + $batPath + '"') /SC ONCE /ST 23:59 /IT /F 2>&1
                    )

                    if ($LASTEXITCODE -ne 0) {
                        throw ('Failed to create scheduled task for convertfile.exe: ' +
                            (($createOutput | ForEach-Object { $_.ToString() }) -join ' '))
                    }

                    $runOutput = @(
                        & schtasks /Run /TN $taskName 2>&1
                    )

                    if ($LASTEXITCODE -ne 0) {
                        throw ('Failed to start scheduled task for convertfile.exe: ' +
                            (($runOutput | ForEach-Object { $_.ToString() }) -join ' '))
                    }

                    $deadline = (Get-Date).AddSeconds($ExecutionTimeoutSeconds)

                    while (-not (Test-Path -LiteralPath $exitCodePath -PathType Leaf)) {

                        if ((Get-Date) -gt $deadline) {
                            throw 'Timed out waiting for convertfile.exe scheduled task to finish. Verify that an interactive user session is open on OPTMS.'
                        }

                        Start-Sleep -Milliseconds 500
                    }

                    $exitCode = (
                        Get-Content -LiteralPath $exitCodePath -ErrorAction Stop |
                        Select-Object -First 1
                    ).Trim()

                    if (Test-Path -LiteralPath $toolOutputPath -PathType Leaf) {
                        $toolOutputText = [System.IO.File]::ReadAllText($toolOutputPath)
                    }

                } finally {

                    & schtasks /Delete /TN $taskName /F 2>&1 | Out-Null

                    Remove-Item -LiteralPath $batPath -Force -ErrorAction SilentlyContinue
                    Remove-Item -LiteralPath $exitCodePath -Force -ErrorAction SilentlyContinue
                    Remove-Item -LiteralPath $toolOutputPath -Force -ErrorAction SilentlyContinue
                }

                $toolOutputEncoded = [Convert]::ToBase64String(
                    [Text.Encoding]::UTF8.GetBytes($toolOutputText)
                )

                $fileCreated = Test-Path -LiteralPath $OutputFilePath -PathType Leaf

                $fileUpdated = $false
                $fileSize = 0
                $fileLastWrite = ''

                if ($fileCreated) {

                    $file = Get-Item -LiteralPath $OutputFilePath

                    $fileSize = $file.Length

                    $fileLastWrite = $file.LastWriteTimeUtc.ToString('o')

                    $fileUpdated = $null -eq $priorFile `
                        -or $file.Length -ne $priorFile.Length `
                        -or $file.LastWriteTimeUtc.Ticks -ne $priorFile.LastWriteTimeUtc.Ticks `
                        -or $file.CreationTimeUtc.Ticks -ne $priorFile.CreationTimeUtc.Ticks
                }

                Write-Output ('__RTE_EXIT_CODE__=' + $exitCode)
                Write-Output ('__RTE_INPUT_PATH__=' + $InputFilePath)
                Write-Output ('__RTE_OUTPUT_PATH__=' + $OutputFilePath)
                Write-Output ('__RTE_FILE_CREATED__=' + $fileCreated.ToString().ToLowerInvariant())
                Write-Output ('__RTE_FILE_UPDATED__=' + $fileUpdated.ToString().ToLowerInvariant())
                Write-Output ('__RTE_FILE_SIZE__=' + $fileSize)
                Write-Output ('__RTE_FILE_LAST_WRITE__=' + $fileLastWrite)
                Write-Output ('__RTE_TOOL_OUTPUT_B64__=' + $toolOutputEncoded)
            }

            $connectionTimeoutMilliseconds = [int]$env:RTE_CONNECTION_TIMEOUT_SECONDS * 1000

            $operationTimeoutMilliseconds = ([int]$env:RTE_EXECUTION_TIMEOUT_SECONDS + 60) * 1000

            $sessionOption = New-PSSessionOption `
                -OpenTimeout $connectionTimeoutMilliseconds `
                -OperationTimeout $operationTimeoutMilliseconds

            $invokeParameters = @{
                ComputerName = $env:RTE_REMOTE_SERVER
                ScriptBlock = $remoteScript
                ArgumentList = @(
                    $env:RTE_EXECUTABLE_PATH,
                    $env:RTE_INPUT_FILE_PATH,
                    $env:RTE_OUTPUT_FILE_PATH,
                    [int]$env:RTE_EXECUTION_TIMEOUT_SECONDS
                )
                SessionOption = $sessionOption
                ErrorAction = 'Stop'
            }

            if (-not [string]::IsNullOrWhiteSpace($env:RTE_REMOTE_USERNAME)) {

                $securePassword = ConvertTo-SecureString `
                    $env:RTE_REMOTE_PASSWORD -AsPlainText -Force

                $invokeParameters.Credential = [System.Management.Automation.PSCredential]::new(
                    $env:RTE_REMOTE_USERNAME,
                    $securePassword
                )
            }

            try {

                Invoke-Command @invokeParameters

            } catch {

                [Console]::Error.WriteLine($_.ToString())
                exit 1
            }
            """;

    // ============================================================
    // EXISTING RTR GENERATION METHOD
    // ============================================================

    public String generateRtrFile(
            RtrProperties properties,
            String dsn,
            String routeGroupId,
            String outputFilePath,
            String requestedBy) {

        LocalDateTime startedAt = LocalDateTime.now();
        LocalDateTime executionStartedAt = null;
        LocalDateTime completedAt = null;

        String executionExitCode = "N/A";
        String toolOutput = "";
        String fileLastWrite = "N/A";

        boolean fileCreated = false;
        boolean fileUpdated = false;

        long fileSize = 0;

        String status = "FAILED";
        String failureDetail = null;

        RuntimeException executionFailure = null;

        try {

            ProcessBuilder processBuilder = new ProcessBuilder(
                    properties.getPowerShellExecutable(),
                    "-NoLogo",
                    "-NoProfile",
                    "-NonInteractive",
                    "-EncodedCommand",
                    encodePowerShell(POWERSHELL_SCRIPT))
                    .redirectErrorStream(true);

            processBuilder.environment().put(
                    "RTR_REMOTE_SERVER",
                    properties.getRemoteServer());

            processBuilder.environment().put(
                    "RTR_EXECUTABLE_PATH",
                    properties.getRemoteExecutablePath());

            processBuilder.environment().put(
                    "RTR_OUTPUT_DIRECTORY",
                    properties.getOutputDirectory().replace('/', '\\'));

            processBuilder.environment().put(
                    "RTR_FILE_EXTENSION",
                    properties.getFileExtension());

            processBuilder.environment().put("RTR_DSN", dsn);

            processBuilder.environment().put(
                    "RTR_DATABASE_USERNAME",
                    properties.getDatabaseUsername());

            processBuilder.environment().put(
                    "RTR_DATABASE_PASSWORD",
                    properties.getDatabasePassword());

            processBuilder.environment().put(
                    "RTR_ROUTE_GROUP_ID",
                    routeGroupId);

            processBuilder.environment().put(
                    "RTR_CONNECTION_TIMEOUT_SECONDS",
                    Integer.toString(properties.getConnectionTimeoutSeconds()));

            processBuilder.environment().put(
                    "RTR_REMOTE_USERNAME",
                    properties.getRemoteUsername() == null ? "" : properties.getRemoteUsername());

            processBuilder.environment().put(
                    "RTR_REMOTE_PASSWORD",
                    properties.getRemotePassword() == null ? "" : properties.getRemotePassword());

            executionStartedAt = LocalDateTime.now();

            Process process;

            try {
                process = processBuilder.start();
            } catch (IOException exception) {
                throw new IllegalStateException(
                        "Could not start the configured PowerShell client.",
                        exception);
            }

            CompletableFuture<String> output = CompletableFuture.supplyAsync(() -> {
                try {
                    return new String(
                            process.getInputStream().readAllBytes(),
                            StandardCharsets.UTF_8);
                } catch (IOException exception) {
                    throw new IllegalStateException(
                            "Could not read PowerShell output.",
                            exception);
                }
            });

            String commandOutput;

            try {

                boolean completed = process.waitFor(
                        properties.getExecutionTimeoutSeconds(),
                        TimeUnit.SECONDS);

                if (!completed) {
                    process.destroyForcibly();
                    throw new IllegalStateException("Remote RTR generation timed out.");
                }

                commandOutput = output.get(10, TimeUnit.SECONDS);

            } catch (InterruptedException exception) {

                process.destroyForcibly();
                Thread.currentThread().interrupt();

                throw new IllegalStateException(
                        "Remote RTR generation was interrupted.",
                        exception);

            } catch (java.util.concurrent.ExecutionException
                    | java.util.concurrent.TimeoutException exception) {

                process.destroyForcibly();

                throw new IllegalStateException(
                        "Could not collect the PowerShell result.",
                        exception);
            }

            toolOutput = decodedMarker(commandOutput, TOOL_OUTPUT_MARKER);
            toolOutput = redactSensitiveInformation(toolOutput, properties);

            if (process.exitValue() != 0) {
                throw new IllegalStateException(
                        "WinRM RTR generation failed (PowerShell exit code "
                                + process.exitValue() + "). "
                                + usefulOutput(commandOutput, toolOutput, properties));
            }

            String reportedExitCode = markerValue(commandOutput, EXIT_CODE_MARKER);

            if (reportedExitCode == null) {
                throw new IllegalStateException(
                        "WinRM completed without reporting the ie.exe exit code. "
                                + usefulOutput(commandOutput, toolOutput, properties));
            }

            executionExitCode = reportedExitCode;

            String reportedPath = markerValue(commandOutput, OUTPUT_PATH_MARKER);

            if (!outputFilePath.equals(reportedPath)) {
                throw new IllegalStateException(
                        "WinRM did not confirm the requested RTR output path. "
                                + usefulOutput(commandOutput, toolOutput, properties));
            }

            String createdMarker = markerValue(commandOutput, FILE_CREATED_MARKER);
            fileCreated = Boolean.parseBoolean(createdMarker);

            String updatedMarker = markerValue(commandOutput, FILE_UPDATED_MARKER);
            fileUpdated = Boolean.parseBoolean(updatedMarker);

            String sizeMarker = markerValue(commandOutput, FILE_SIZE_MARKER);

            if (sizeMarker != null) {
                try {
                    fileSize = Long.parseLong(sizeMarker);
                } catch (NumberFormatException exception) {
                    throw new IllegalStateException(
                            "WinRM returned an invalid RTR file size.",
                            exception);
                }
            }

            String reportedLastWrite = markerValue(commandOutput, FILE_LAST_WRITE_MARKER);

            if (reportedLastWrite != null && !reportedLastWrite.isBlank()) {
                fileLastWrite = reportedLastWrite;
            }

            if (!"0".equals(executionExitCode)) {
                throw new IllegalStateException(
                        "ie.exe failed with exit code " + executionExitCode + ". "
                                + usefulOutput(commandOutput, toolOutput, properties));
            }

            if (!fileCreated) {
                throw new IllegalStateException(
                        "ie.exe completed without creating the requested RTR file. "
                                + usefulOutput(commandOutput, toolOutput, properties));
            }

            if (!fileUpdated) {
                throw new IllegalStateException(
                        "ie.exe completed without creating or updating the requested RTR file. "
                                + usefulOutput(commandOutput, toolOutput, properties));
            }

            status = "SUCCESS";

            return outputFilePath;

        } catch (RuntimeException exception) {

            executionFailure = exception;

            failureDetail = redactSensitiveInformation(
                    exception.getMessage(),
                    properties);

            throw exception;

        } finally {

            completedAt = LocalDateTime.now();

            try {

                writeAttemptLog(
                        properties,
                        startedAt,
                        executionStartedAt,
                        completedAt,
                        requestedBy,
                        dsn,
                        routeGroupId,
                        executionExitCode,
                        toolOutput,
                        fileCreated,
                        fileUpdated,
                        outputFilePath,
                        fileSize,
                        fileLastWrite,
                        status,
                        failureDetail);

            } catch (IOException | RuntimeException logException) {

                IllegalStateException logFailure = new IllegalStateException(
                        "Could not write the RTR generation attempt log.",
                        logException);

                if (executionFailure != null) {
                    executionFailure.addSuppressed(logFailure);
                } else {
                    throw logFailure;
                }
            }
        }
    }

    // ============================================================
    // MAINFRAME RTR GENERATION METHOD
    // ============================================================

    // Generate a combined RTR file and upload it to the mainframe.
    public String GenerateMainframeRtrFile(
            RtrProperties properties,
            String sourceFilePath,
            String destinationFilePath) {
        return GenerateMainframeRtrFile(
                properties,
                java.util.List.of(sourceFilePath),
                destinationFilePath);
    }

    public String GenerateMainframeRtrFile(
            RtrProperties properties,
            java.util.List<String> sourceFilePaths,
            String destinationFilePath) {

        LocalDateTime startedAt = LocalDateTime.now();
        LocalDateTime executionStartedAt = null;
        String commandOutput = "";
        String status = "FAILED";
        String failureDetail = null;
        int processExitCode = -1;
        Process process = null;

        try {
            if (properties.getMainframeFtpHost() == null
                    || properties.getMainframeFtpHost().isBlank()
                    || properties.getMainframeFtpUsername() == null
                    || properties.getMainframeFtpUsername().isBlank()
                    || properties.getMainframeFtpPassword() == null
                    || properties.getMainframeFtpPassword().isBlank()) {
                throw new IllegalStateException(
                        "Mainframe FTP host, username, and password must be configured.");
            }

            if (properties.getMainframeFtpLrecl() <= 0
                    || properties.getMainframeFtpBlockSize() <= 0
                    || properties.getMainframeFtpRecfm() == null
                    || properties.getMainframeFtpRecfm().isBlank()) {
                throw new IllegalStateException(
                        "Mainframe FTP dataset attributes are invalid.");
            }

            if (sourceFilePaths == null || sourceFilePaths.isEmpty()) {
                throw new IllegalArgumentException(
                        "At least one source RTR file path is required for Mainframe RTR generation.");
            }

            String joinedSourcePaths = String.join(";", sourceFilePaths);

            ProcessBuilder processBuilder = new ProcessBuilder(
                    properties.getPowerShellExecutable(),
                    "-NoProfile",
                    "-NonInteractive",
                    "-ExecutionPolicy", "Bypass",
                    "-EncodedCommand",
                    encodePowerShell(RTR_COPY_POWERSHELL_SCRIPT));

            processBuilder.redirectErrorStream(true);

            var environment = processBuilder.environment();

            environment.put("RTR_REMOTE_SERVER",
                    properties.getRemoteServer());
            environment.put("RTR_CONNECTION_TIMEOUT_SECONDS",
                    String.valueOf(properties.getConnectionTimeoutSeconds()));
            environment.put("RTR_REMOTE_USERNAME",
                    properties.getRemoteUsername() == null
                            ? ""
                            : properties.getRemoteUsername());
            environment.put("RTR_REMOTE_PASSWORD",
                    properties.getRemotePassword() == null
                            ? ""
                            : properties.getRemotePassword());
            environment.put("RTR_COPY_SOURCE_PATH", joinedSourcePaths);
            environment.put("RTR_COPY_DESTINATION_PATH", destinationFilePath);
            environment.put("RTR_MAINFRAME_FTP_HOST",
                    properties.getMainframeFtpHost());
            environment.put("RTR_MAINFRAME_FTP_USERNAME",
                    properties.getMainframeFtpUsername());
            environment.put("RTR_MAINFRAME_FTP_PASSWORD",
                    properties.getMainframeFtpPassword());
            environment.put("RTR_MAINFRAME_FTP_LRECL",
                    String.valueOf(properties.getMainframeFtpLrecl()));
            environment.put("RTR_MAINFRAME_FTP_RECFM",
                    properties.getMainframeFtpRecfm());
            environment.put("RTR_MAINFRAME_FTP_BLOCK_SIZE",
                    String.valueOf(properties.getMainframeFtpBlockSize()));

            executionStartedAt = LocalDateTime.now();
            process = processBuilder.start();

            boolean completed = process.waitFor(
                    properties.getExecutionTimeoutSeconds(),
                    TimeUnit.SECONDS);

            if (!completed) {
                process.destroyForcibly();
                throw new RuntimeException(
                        "Mainframe RTR FTP transfer timed out.");
            }

            commandOutput = new String(
                    process.getInputStream().readAllBytes(),
                    StandardCharsets.UTF_8);

            processExitCode = process.exitValue();

            String copiedSource = markerValue(
                    commandOutput, "__RTR_COPY_SOURCE__=");
            String copiedDestination = markerValue(
                    commandOutput, "__RTR_COPY_DESTINATION__=");
            String copiedFileSize = markerValue(
                    commandOutput, "__RTR_COPY_SIZE__=");
            String ftpSuccess = markerValue(
                    commandOutput, "__RTR_FTP_SUCCESS__=");
            String ftpDataset = markerValue(
                    commandOutput, "__RTR_FTP_DATASET__=");
            String localFileName = destinationFilePath.substring(
                    Math.max(destinationFilePath.lastIndexOf('\\'),
                            destinationFilePath.lastIndexOf('/')) + 1);

            if (processExitCode != 0) {
                throw new RuntimeException(
                        "Mainframe RTR FTP transfer failed. "
                                + usefulOutput(commandOutput, "", properties));
            }

            if (!joinedSourcePaths.equalsIgnoreCase(copiedSource)
                    || !destinationFilePath.equalsIgnoreCase(copiedDestination)) {
                throw new RuntimeException(
                        "Mainframe RTR copy returned unexpected file paths. "
                                + usefulOutput(commandOutput, "", properties));
            }

            if (copiedFileSize == null
                    || copiedFileSize.isBlank()
                    || Long.parseLong(copiedFileSize) <= 0) {
                throw new RuntimeException(
                        "Mainframe RTR file was created with an invalid file size. "
                                + usefulOutput(commandOutput, "", properties));
            }

            if (!"true".equalsIgnoreCase(ftpSuccess)
                    || ftpDataset == null
                    || ftpDataset.isBlank()
                    || !localFileName.equalsIgnoreCase(ftpDataset + ".rtr")) {
                throw new RuntimeException(
                        "Mainframe RTR FTP transfer did not complete successfully. "
                                + usefulOutput(commandOutput, "", properties));
            }

            status = "SUCCESS";
            return destinationFilePath;

        } catch (InterruptedException e) {
            failureDetail = e.toString();
            if (process != null) {
                process.destroyForcibly();
            }

            Thread.currentThread().interrupt();

            throw new RuntimeException(
                    "Mainframe RTR copy was interrupted.", e);

        } catch (Exception e) {
            failureDetail = e.toString();
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }

            if (e instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }

            throw new RuntimeException(
                    "Unable to Create the Mainframe file.", e);
        } finally {
            try {
                writeMainframeTransferLog(
                        properties,
                        startedAt,
                        executionStartedAt,
                        sourceFilePaths,
                        destinationFilePath,
                        processExitCode,
                        commandOutput,
                        status,
                        failureDetail);
            } catch (IOException | RuntimeException logFailure) {
                LOGGER.error(
                        "Could not write the Mainframe FTP attempt log for {}.",
                        destinationFilePath,
                        logFailure);
            }
        }
    }

    public String generateRteFile(
            RteProperties properties,
            String routeGroupId,
            String inputFilePath,
            String outputFilePath,
            String requestedBy) {

        LocalDateTime startedAt = LocalDateTime.now();
        LocalDateTime executionStartedAt = null;
        LocalDateTime completedAt = null;

        String executionExitCode = "N/A";
        String toolOutput = "";
        String fileLastWrite = "N/A";

        boolean fileCreated = false;
        boolean fileUpdated = false;

        long fileSize = 0;

        String status = "FAILED";
        String failureDetail = null;

        RuntimeException executionFailure = null;

        try {

            ProcessBuilder processBuilder = new ProcessBuilder(
                    properties.getPowerShellExecutable(),
                    "-NoLogo",
                    "-NoProfile",
                    "-NonInteractive",
                    "-EncodedCommand",
                    encodePowerShell(RTE_POWERSHELL_SCRIPT))
                    .redirectErrorStream(true);

            processBuilder.environment().put(
                    "RTE_REMOTE_SERVER",
                    properties.getRemoteServer());

            processBuilder.environment().put(
                    "RTE_EXECUTABLE_PATH",
                    properties.getRemoteExecutablePath().replace('/', '\\'));

            processBuilder.environment().put(
                    "RTE_INPUT_FILE_PATH",
                    inputFilePath.replace('/', '\\'));

            processBuilder.environment().put(
                    "RTE_OUTPUT_FILE_PATH",
                    outputFilePath.replace('/', '\\'));

            processBuilder.environment().put(
                    "RTE_CONNECTION_TIMEOUT_SECONDS",
                    Integer.toString(properties.getConnectionTimeoutSeconds()));

            processBuilder.environment().put(
                    "RTE_EXECUTION_TIMEOUT_SECONDS",
                    Integer.toString(properties.getExecutionTimeoutSeconds()));

            processBuilder.environment().put(
                    "RTE_REMOTE_USERNAME",
                    properties.getRemoteUsername() == null ? "" : properties.getRemoteUsername());

            processBuilder.environment().put(
                    "RTE_REMOTE_PASSWORD",
                    properties.getRemotePassword() == null ? "" : properties.getRemotePassword());

            executionStartedAt = LocalDateTime.now();

            Process process;

            try {
                process = processBuilder.start();
            } catch (IOException exception) {
                throw new IllegalStateException(
                        "Could not start the configured PowerShell client for RTE generation.",
                        exception);
            }

            CompletableFuture<String> output = CompletableFuture.supplyAsync(() -> {
                try {
                    return new String(
                            process.getInputStream().readAllBytes(),
                            StandardCharsets.UTF_8);
                } catch (IOException exception) {
                    throw new IllegalStateException(
                            "Could not read PowerShell RTE output.",
                            exception);
                }
            });

            String commandOutput;

            try {

                boolean completed = process.waitFor(
                        properties.getExecutionTimeoutSeconds() + 60L,
                        TimeUnit.SECONDS);

                if (!completed) {
                    process.destroyForcibly();
                    throw new IllegalStateException("Remote RTE generation timed out.");
                }

                commandOutput = output.get(10, TimeUnit.SECONDS);

            } catch (InterruptedException exception) {

                process.destroyForcibly();
                Thread.currentThread().interrupt();

                throw new IllegalStateException(
                        "Remote RTE generation was interrupted.",
                        exception);

            } catch (java.util.concurrent.ExecutionException
                    | java.util.concurrent.TimeoutException exception) {

                process.destroyForcibly();

                throw new IllegalStateException(
                        "Could not collect the PowerShell RTE result.",
                        exception);
            }

            toolOutput = decodedRteMarker(commandOutput, RTE_TOOL_OUTPUT_MARKER);

            if (process.exitValue() != 0) {
                throw new IllegalStateException(
                        "WinRM RTE generation failed (PowerShell exit code "
                                + process.exitValue() + "). "
                                + usefulRteOutput(commandOutput, toolOutput));
            }

            String reportedExitCode = markerValue(commandOutput, RTE_EXIT_CODE_MARKER);

            if (reportedExitCode == null) {
                throw new IllegalStateException(
                        "WinRM completed without reporting the convertfile.exe exit code. "
                                + usefulRteOutput(commandOutput, toolOutput));
            }

            executionExitCode = reportedExitCode;

            String reportedInputPath = markerValue(commandOutput, RTE_INPUT_PATH_MARKER);

            if (!inputFilePath.equals(reportedInputPath)) {
                throw new IllegalStateException(
                        "WinRM did not confirm the requested RTE input RTR path. "
                                + usefulRteOutput(commandOutput, toolOutput));
            }

            String reportedOutputPath = markerValue(commandOutput, RTE_OUTPUT_PATH_MARKER);

            if (!outputFilePath.equals(reportedOutputPath)) {
                throw new IllegalStateException(
                        "WinRM did not confirm the requested RTE output path. "
                                + usefulRteOutput(commandOutput, toolOutput));
            }

            String createdMarker = markerValue(commandOutput, RTE_FILE_CREATED_MARKER);
            fileCreated = Boolean.parseBoolean(createdMarker);

            String updatedMarker = markerValue(commandOutput, RTE_FILE_UPDATED_MARKER);
            fileUpdated = Boolean.parseBoolean(updatedMarker);

            String sizeMarker = markerValue(commandOutput, RTE_FILE_SIZE_MARKER);

            if (sizeMarker != null) {
                try {
                    fileSize = Long.parseLong(sizeMarker);
                } catch (NumberFormatException exception) {
                    throw new IllegalStateException(
                            "WinRM returned an invalid RTE file size.",
                            exception);
                }
            }

            String reportedLastWrite = markerValue(commandOutput, RTE_FILE_LAST_WRITE_MARKER);

            if (reportedLastWrite != null && !reportedLastWrite.isBlank()) {
                fileLastWrite = reportedLastWrite;
            }

            if (!"0".equals(executionExitCode)) {
                throw new IllegalStateException(
                        "convertfile.exe failed with exit code " + executionExitCode + ". "
                                + usefulRteOutput(commandOutput, toolOutput));
            }

            if (!fileCreated) {
                throw new IllegalStateException(
                        "convertfile.exe completed without creating the requested RTE file. "
                                + usefulRteOutput(commandOutput, toolOutput));
            }

            if (!fileUpdated) {
                throw new IllegalStateException(
                        "convertfile.exe completed without creating or updating the requested RTE file. "
                                + usefulRteOutput(commandOutput, toolOutput));
            }

            if (fileSize <= 0) {
                throw new IllegalStateException(
                        "The generated RTE file is empty. "
                                + usefulRteOutput(commandOutput, toolOutput));
            }

            status = "SUCCESS";

            return outputFilePath;

        } catch (RuntimeException exception) {

            executionFailure = exception;

            failureDetail = exception.getMessage();

            throw exception;

        } finally {

            completedAt = LocalDateTime.now();

            try {

                writeRteAttemptLog(
                        properties,
                        startedAt,
                        executionStartedAt,
                        completedAt,
                        requestedBy,
                        routeGroupId,
                        executionExitCode,
                        toolOutput,
                        fileCreated,
                        fileUpdated,
                        inputFilePath,
                        outputFilePath,
                        fileSize,
                        fileLastWrite,
                        status,
                        failureDetail);

            } catch (IOException | RuntimeException logException) {

                IllegalStateException logFailure = new IllegalStateException(
                        "Could not write the RTE generation attempt log.",
                        logException);

                if (executionFailure != null) {
                    executionFailure.addSuppressed(logFailure);
                } else {
                    throw logFailure;
                }
            }
        }
    }

    // ============================================================
    // EXISTING RTR ATTEMPT LOG
    // ============================================================

    private void writeAttemptLog(
            RtrProperties properties,
            LocalDateTime startedAt,
            LocalDateTime executionStartedAt,
            LocalDateTime completedAt,
            String requestedBy,
            String dsn,
            String routeGroupId,
            String exitCode,
            String toolOutput,
            boolean fileCreated,
            boolean fileUpdated,
            String outputFilePath,
            long fileSize,
            String fileLastWrite,
            String status,
            String failureDetail) throws IOException {

        String fileRouteGroupId = routeGroupId.replaceAll("[^A-Za-z0-9_-]", "_");

        String logFileName = "RTR_" + fileRouteGroupId + "_"
                + startedAt.format(LOG_FILE_TIMESTAMP) + "_"
                + UUID.randomUUID().toString().substring(0, 8) + ".log";

        Path logDirectory = Path.of(properties.getLogDirectory());

        Files.createDirectories(logDirectory);

        String report = """
                RTR GENERATION LOG

                Started At        : %s
                Requested By      : %s
                Application Host  : %s
                Remote Server     : %s

                Database          : %s
                Route Group ID    : %s
                Executable        : %s

                Execution Started : %s
                Execution Ended   : %s
                Execution Status  : %s
                Exit Code         : %s

                IE Console Output :
                %s

                File Exists       : %s
                File Updated This Attempt: %s
                Output File       : %s
                File Size         : %d bytes
                File Last Write   : %s
                Failure Detail    : %s
                Completed At      : %s
                Final Status      : %s
                """.formatted(
                formatTimestamp(startedAt),
                singleLine(requestedBy),
                applicationHostName(),
                singleLine(properties.getRemoteServer()),
                singleLine(dsn),
                singleLine(routeGroupId),
                singleLine(properties.getRemoteExecutablePath()),
                executionStartedAt == null ? "N/A" : formatTimestamp(executionStartedAt),
                formatTimestamp(completedAt),
                status,
                singleLine(exitCode),
                toolOutput == null || toolOutput.isBlank() ? "(no output)" : toolOutput,
                fileCreated,
                fileUpdated,
                singleLine(outputFilePath),
                fileSize,
                singleLine(fileLastWrite),
                failureDetail == null || failureDetail.isBlank() ? "None" : failureDetail,
                formatTimestamp(completedAt),
                status);

        report = redactSensitiveInformation(report, properties);

        Files.writeString(
                logDirectory.resolve(logFileName),
                report,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE);
    }

    // ============================================================
    // NEW RTE ATTEMPT LOG
    // ============================================================

    private void writeRteAttemptLog(
            RteProperties properties,
            LocalDateTime startedAt,
            LocalDateTime executionStartedAt,
            LocalDateTime completedAt,
            String requestedBy,
            String routeGroupId,
            String exitCode,
            String toolOutput,
            boolean fileCreated,
            boolean fileUpdated,
            String inputFilePath,
            String outputFilePath,
            long fileSize,
            String fileLastWrite,
            String status,
            String failureDetail) throws IOException {

        String fileRouteGroupId = routeGroupId.replaceAll("[^A-Za-z0-9_-]", "_");

        String logFileName = "RTE_" + fileRouteGroupId + "_"
                + startedAt.format(LOG_FILE_TIMESTAMP) + "_"
                + UUID.randomUUID().toString().substring(0, 8) + ".log";

        Path logDirectory = Path.of(properties.getLogDirectory());

        Files.createDirectories(logDirectory);

        String report = """
                RTE GENERATION LOG

                Started At        : %s
                Requested By      : %s
                Application Host  : %s
                Remote Server     : %s

                Route Group ID    : %s
                Executable        : %s

                Input RTR File    : %s
                Output RTE File   : %s

                Execution Started : %s
                Execution Ended   : %s
                Execution Status  : %s
                Exit Code         : %s

                Convertfile Console Output:
                %s

                File Exists       : %s
                File Updated This Attempt: %s
                File Size         : %d bytes
                File Last Write   : %s

                Failure Detail    : %s
                Completed At      : %s
                Final Status      : %s
                """.formatted(
                formatTimestamp(startedAt),
                singleLine(requestedBy),
                applicationHostName(),
                singleLine(properties.getRemoteServer()),
                singleLine(routeGroupId),
                singleLine(properties.getRemoteExecutablePath()),
                singleLine(inputFilePath),
                singleLine(outputFilePath),
                executionStartedAt == null ? "N/A" : formatTimestamp(executionStartedAt),
                formatTimestamp(completedAt),
                status,
                singleLine(exitCode),
                toolOutput == null || toolOutput.isBlank() ? "(no output)" : toolOutput,
                fileCreated,
                fileUpdated,
                fileSize,
                singleLine(fileLastWrite),
                failureDetail == null || failureDetail.isBlank() ? "None" : failureDetail,
                formatTimestamp(completedAt),
                status);

        Files.writeString(
                logDirectory.resolve(logFileName),
                report,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE);
    }

    private void writeMainframeTransferLog(
            RtrProperties properties,
            LocalDateTime startedAt,
            LocalDateTime executionStartedAt,
            java.util.List<String> sourceFilePaths,
            String destinationFilePath,
            int processExitCode,
            String commandOutput,
            String status,
            String failureDetail) throws IOException {

        String fileName = destinationFilePath == null
                ? "unknown"
                : destinationFilePath.substring(
                        Math.max(destinationFilePath.lastIndexOf('\\'),
                                destinationFilePath.lastIndexOf('/')) + 1);
        fileName = fileName.replaceAll("[^A-Za-z0-9._-]", "_");
        String logFileName = "MAINFRAME_" + fileName + "_"
                + startedAt.format(LOG_FILE_TIMESTAMP) + "_"
                + UUID.randomUUID().toString().substring(0, 8) + ".log";
        Path logDirectory = Path.of(properties.getLogDirectory());
        Files.createDirectories(logDirectory);

        String report = """
                MAINFRAME FTP TRANSFER LOG

                Started At        : %s
                Application Host  : %s
                Remote Server      : %s
                FTP Host           : %s
                FTP User           : %s

                Source RTR Files   : %s
                Local Upload File  : %s

                Execution Started : %s
                Exit Code          : %d
                Final Status       : %s

                PowerShell / FTP Output:
                %s

                Failure Detail:
                %s
                Completed At       : %s
                """.formatted(
                formatTimestamp(startedAt),
                applicationHostName(),
                singleLine(properties.getRemoteServer()),
                singleLine(properties.getMainframeFtpHost()),
                singleLine(properties.getMainframeFtpUsername()),
                sourceFilePaths == null || sourceFilePaths.isEmpty()
                        ? "N/A"
                        : sourceFilePaths.stream().map(this::singleLine)
                                .collect(java.util.stream.Collectors.joining(", ")),
                singleLine(destinationFilePath),
                executionStartedAt == null ? "N/A" : formatTimestamp(executionStartedAt),
                processExitCode,
                status,
                commandOutput == null || commandOutput.isBlank() ? "(no output)" : commandOutput,
                failureDetail == null || failureDetail.isBlank() ? "None" : failureDetail,
                formatTimestamp(LocalDateTime.now()));

        report = redactSensitiveInformation(report, properties);
        report = redactValue(report, properties.getMainframeFtpPassword());
        report = redactValue(report, properties.getMainframeFtpUsername());

        Files.writeString(
                logDirectory.resolve(logFileName),
                report,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE);
    }

    // ============================================================
    // EXISTING RTR HELPER METHODS
    // ============================================================

    private String usefulOutput(
            String commandOutput,
            String toolOutput,
            RtrProperties properties) {

        if (toolOutput != null && !toolOutput.isBlank()) {
            return toolOutput;
        }

        String safeOutput = redactSensitiveInformation(commandOutput, properties);

        return safeOutput == null || safeOutput.isBlank()
                ? "No PowerShell diagnostics were returned."
                : safeOutput;
    }

    private String decodedMarker(String commandOutput, String marker) {

        String value = markerValue(commandOutput, marker);

        if (value == null || value.isBlank()) {
            return "";
        }

        try {
            return new String(
                    Base64.getDecoder().decode(value),
                    StandardCharsets.UTF_8);
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException(
                    "WinRM returned invalid encoded ie.exe output.",
                    exception);
        }
    }

    // ============================================================
    // NEW RTE HELPER METHODS
    // ============================================================

    private String usefulRteOutput(String commandOutput, String toolOutput) {

        if (toolOutput != null && !toolOutput.isBlank()) {
            return toolOutput;
        }

        return commandOutput == null || commandOutput.isBlank()
                ? "No PowerShell RTE diagnostics were returned."
                : commandOutput;
    }

    private String decodedRteMarker(String commandOutput, String marker) {

        String value = markerValue(commandOutput, marker);

        if (value == null || value.isBlank()) {
            return "";
        }

        try {
            return new String(
                    Base64.getDecoder().decode(value),
                    StandardCharsets.UTF_8);
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException(
                    "WinRM returned invalid encoded convertfile.exe output.",
                    exception);
        }
    }

    // ============================================================
    // COMMON HELPER METHODS
    // ============================================================

    private String markerValue(String commandOutput, String marker) {

        return commandOutput.lines()
                .map(String::trim)
                .filter(line -> line.startsWith(marker))
                .map(line -> line.substring(marker.length()))
                .findFirst()
                .orElse(null);
    }

    private String redactSensitiveInformation(
            String text,
            RtrProperties properties) {

        if (text == null) {
            return null;
        }

        String redacted = text;

        redacted = redactValue(redacted, properties.getDatabasePassword());
        redacted = redactValue(redacted, properties.getRemotePassword());
        redacted = redactValue(redacted, properties.getMainframeFtpPassword());
        redacted = redactValue(redacted, properties.getDatabaseUsername());
        redacted = redactValue(redacted, properties.getRemoteUsername());
        redacted = redactValue(redacted, properties.getMainframeFtpUsername());

        return redacted
                .replaceAll("(?i)(/PWD:)[^\\s\"']+", "$1[REDACTED]")
                .replaceAll("(?i)(/UID:)[^\\s\"']+", "$1[REDACTED]");
    }

    private String redactValue(String text, String value) {

        return value == null || value.isEmpty()
                ? text
                : text.replace(value, "[REDACTED]");
    }

    private String formatTimestamp(LocalDateTime timestamp) {
        return timestamp.format(LOG_TIMESTAMP);
    }

    private String singleLine(String value) {

        return value == null
                ? "N/A"
                : value.replace('\r', ' ').replace('\n', ' ');
    }

    private String applicationHostName() {

        String hostName = System.getenv("COMPUTERNAME");

        if (hostName == null || hostName.isBlank()) {
            hostName = System.getenv("HOSTNAME");
        }

        if (hostName != null && !hostName.isBlank()) {
            return singleLine(hostName);
        }

        try {
            return singleLine(InetAddress.getLocalHost().getHostName());
        } catch (UnknownHostException exception) {
            return "unavailable";
        }
    }

    private String encodePowerShell(String script) {

        return Base64.getEncoder().encodeToString(
                script.getBytes(StandardCharsets.UTF_16LE));
    }
}
