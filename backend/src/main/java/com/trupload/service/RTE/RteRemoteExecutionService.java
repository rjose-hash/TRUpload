
package com.trupload.service.RTE;

import java.io.IOException;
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

import org.springframework.stereotype.Service;

import com.trupload.config.RteProperties;

@Service
public class RteRemoteExecutionService {

    private static final String STATUS_MARKER = "__RTE_PREFLIGHT_STATUS__=";
    private static final String DETAIL_MARKER = "__RTE_PREFLIGHT_DETAIL_B64__=";

    private static final DateTimeFormatter LOG_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    private static final DateTimeFormatter LOG_FILE_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS");

    private static final String POWERSHELL_SCRIPT = """
            $ErrorActionPreference = 'Stop'

            $remoteScript = {
                param(
                    [string] $ExecutablePath,
                    [string] $SourceRtrPath,
                    [string] $OutputDirectory
                )

                $ErrorActionPreference = 'Stop'

                if (-not (Test-Path -LiteralPath $ExecutablePath -PathType Leaf)) {
                    throw 'Configured convertfile.exe was not found.'
                }

                if (-not (Test-Path -LiteralPath $SourceRtrPath -PathType Leaf)) {
                    throw 'Source RTR file was not found.'
                }

                if (-not (Test-Path -LiteralPath $OutputDirectory -PathType Container)) {
                    New-Item -ItemType Directory -Path $OutputDirectory -Force |
                        Out-Null
                }

                $sourceFile = Get-Item -LiteralPath $SourceRtrPath

                $detail = [ordered]@{
                    ExecutablePath = $ExecutablePath
                    SourceRtrPath = $SourceRtrPath
                    SourceFileSize = $sourceFile.Length
                    SourceLastWriteUtc = $sourceFile.LastWriteTimeUtc.ToString('o')
                    OutputDirectory = $OutputDirectory
                }

                $detailJson = $detail | ConvertTo-Json -Compress
                $detailEncoded = [Convert]::ToBase64String(
                    [Text.Encoding]::UTF8.GetBytes($detailJson)
                )

                Write-Output ('__RTE_PREFLIGHT_STATUS__=SUCCESS')
                Write-Output ('__RTE_PREFLIGHT_DETAIL_B64__=' + $detailEncoded)
            }

            $timeoutMilliseconds =
                [int]$env:RTE_CONNECTION_TIMEOUT_SECONDS * 1000

            $sessionOption = New-PSSessionOption `
                -OpenTimeout $timeoutMilliseconds `
                -OperationTimeout $timeoutMilliseconds

            $invokeParameters = @{
                ComputerName = $env:RTE_REMOTE_SERVER
                ScriptBlock = $remoteScript
                ArgumentList = @(
                    $env:RTE_EXECUTABLE_PATH,
                    $env:RTE_SOURCE_RTR_PATH,
                    $env:RTE_OUTPUT_DIRECTORY
                )
                SessionOption = $sessionOption
                ErrorAction = 'Stop'
            }

            if (-not [string]::IsNullOrWhiteSpace($env:RTE_REMOTE_USERNAME)) {
                $securePassword = ConvertTo-SecureString `
                    $env:RTE_REMOTE_PASSWORD -AsPlainText -Force

                $invokeParameters.Credential =
                    [System.Management.Automation.PSCredential]::new(
                        $env:RTE_REMOTE_USERNAME,
                        $securePassword
                    )
            }

            try {
                Invoke-Command @invokeParameters
            }
            catch {
                [Console]::Error.WriteLine($_.ToString())
                exit 1
            }
            """;

    public String generateRteFile(
            RteProperties properties,
            String sourceRtrPath,
            String outputFilePath,
            String routeGroupId,
            String requestedBy) {

        LocalDateTime startedAt = LocalDateTime.now();
        LocalDateTime completedAt = null;

        String status = "FAILED";
        String detail = "";
        String failureDetail = null;

        RuntimeException executionFailure = null;

        try {
            String commandOutput = executeRemotePreflight(
                    properties,
                    sourceRtrPath
            );

            String reportedStatus = markerValue(
                    commandOutput,
                    STATUS_MARKER
            );

            if (!"SUCCESS".equals(reportedStatus)) {
                throw new IllegalStateException(
                        "Remote RTE preflight did not return success."
                );
            }

            String encodedDetail = markerValue(
                    commandOutput,
                    DETAIL_MARKER
            );

            detail = decodeBase64(encodedDetail);

            /*
             * IMPORTANT:
             * The remote executable and source RTR have been verified.
             *
             * The actual convertfile.exe invocation is intentionally
             * not implemented until its exact argument syntax is confirmed.
             *
             * Do not return outputFilePath or mark this operation successful
             * at this stage.
             */

            throw new UnsupportedOperationException(
                    "RTE preflight succeeded, but convertfile.exe command "
                    + "syntax has not yet been configured."
            );

        } catch (RuntimeException exception) {
            executionFailure = exception;
            failureDetail = safeMessage(exception.getMessage());
            throw exception;

        } finally {
            completedAt = LocalDateTime.now();

            try {
                writeAttemptLog(
                        properties,
                        startedAt,
                        completedAt,
                        requestedBy,
                        routeGroupId,
                        sourceRtrPath,
                        outputFilePath,
                        status,
                        detail,
                        failureDetail
                );

            } catch (IOException | RuntimeException logException) {
                IllegalStateException logFailure =
                        new IllegalStateException(
                                "Could not write the RTE generation attempt log.",
                                logException
                        );

                if (executionFailure != null) {
                    executionFailure.addSuppressed(logFailure);
                } else {
                    throw logFailure;
                }
            }
        }
    }

    private String executeRemotePreflight(
            RteProperties properties,
            String sourceRtrPath) {

        ProcessBuilder processBuilder = new ProcessBuilder(
                properties.getPowerShellExecutable(),
                "-NoLogo",
                "-NoProfile",
                "-NonInteractive",
                "-EncodedCommand",
                encodePowerShell(POWERSHELL_SCRIPT)
        ).redirectErrorStream(true);

        processBuilder.environment().put(
                "RTE_REMOTE_SERVER",
                properties.getRemoteServer()
        );

        processBuilder.environment().put(
                "RTE_EXECUTABLE_PATH",
                properties.getRemoteExecutablePath()
        );

        processBuilder.environment().put(
                "RTE_SOURCE_RTR_PATH",
                sourceRtrPath
        );

        processBuilder.environment().put(
                "RTE_OUTPUT_DIRECTORY",
                properties.getOutputDirectory()
        );

        processBuilder.environment().put(
                "RTE_CONNECTION_TIMEOUT_SECONDS",
                Integer.toString(properties.getConnectionTimeoutSeconds())
        );

        processBuilder.environment().put(
                "RTE_REMOTE_USERNAME",
                properties.getRemoteUsername() == null
                        ? ""
                        : properties.getRemoteUsername()
        );

        processBuilder.environment().put(
                "RTE_REMOTE_PASSWORD",
                properties.getRemotePassword() == null
                        ? ""
                        : properties.getRemotePassword()
        );

        Process process;

        try {
            process = processBuilder.start();
        } catch (IOException exception) {
            throw new IllegalStateException(
                    "Could not start the configured PowerShell client.",
                    exception
            );
        }

        CompletableFuture<String> output = CompletableFuture.supplyAsync(() -> {
            try {
                return new String(
                        process.getInputStream().readAllBytes(),
                        StandardCharsets.UTF_8
                );
            } catch (IOException exception) {
                throw new IllegalStateException(
                        "Could not read PowerShell output.",
                        exception
                );
            }
        });

        try {
            boolean completed = process.waitFor(
                    properties.getExecutionTimeoutSeconds(),
                    TimeUnit.SECONDS
            );

            if (!completed) {
                process.destroyForcibly();

                throw new IllegalStateException(
                        "Remote RTE preflight timed out."
                );
            }

            String commandOutput = output.get(10, TimeUnit.SECONDS);

            if (process.exitValue() != 0) {
                throw new IllegalStateException(
                        "Remote RTE preflight failed. "
                        + safeMessage(commandOutput)
                );
            }

            return commandOutput;

        } catch (InterruptedException exception) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();

            throw new IllegalStateException(
                    "Remote RTE preflight was interrupted.",
                    exception
            );

        } catch (java.util.concurrent.ExecutionException
                | java.util.concurrent.TimeoutException exception) {

            process.destroyForcibly();

            throw new IllegalStateException(
                    "Could not collect the remote RTE result.",
                    exception
            );
        }
    }

    private void writeAttemptLog(
            RteProperties properties,
            LocalDateTime startedAt,
            LocalDateTime completedAt,
            String requestedBy,
            String routeGroupId,
            String sourceRtrPath,
            String outputFilePath,
            String status,
            String detail,
            String failureDetail) throws IOException {

        String safeRouteGroupId =
                routeGroupId.replaceAll("[^A-Za-z0-9_-]", "_");

        String logFileName = "RTE_"
                + safeRouteGroupId
                + "_"
                + startedAt.format(LOG_FILE_TIMESTAMP)
                + "_"
                + UUID.randomUUID().toString().substring(0, 8)
                + ".log";

        Path logDirectory = Path.of(properties.getLogDirectory());

        Files.createDirectories(logDirectory);

        String report = """
                RTE GENERATION LOG

                Started At       : %s
                Requested By     : %s
                Remote Server    : %s
                Executable       : %s

                Route Group ID   : %s
                Source RTR       : %s
                Expected RTE     : %s

                Remote Details   :
                %s

                Failure Detail   : %s

                Completed At     : %s
                Final Status     : %s
                """.formatted(
                formatTimestamp(startedAt),
                singleLine(requestedBy),
                singleLine(properties.getRemoteServer()),
                singleLine(properties.getRemoteExecutablePath()),
                singleLine(routeGroupId),
                singleLine(sourceRtrPath),
                singleLine(outputFilePath),
                detail == null || detail.isBlank() ? "Not available" : detail,
                failureDetail == null ? "None" : failureDetail,
                formatTimestamp(completedAt),
                status
        );

        Files.writeString(
                logDirectory.resolve(logFileName),
                report,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE
        );
    }

    private String markerValue(String output, String marker) {
        return output.lines()
                .map(String::trim)
                .filter(line -> line.startsWith(marker))
                .map(line -> line.substring(marker.length()))
                .findFirst()
                .orElse(null);
    }

    private String decodeBase64(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }

        try {
            return new String(
                    Base64.getDecoder().decode(value),
                    StandardCharsets.UTF_8
            );
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException(
                    "Remote RTE preflight returned invalid diagnostic data.",
                    exception
            );
        }
    }

    private String encodePowerShell(String script) {
        return Base64.getEncoder().encodeToString(
                script.getBytes(StandardCharsets.UTF_16LE)
        );
    }

    private String formatTimestamp(LocalDateTime timestamp) {
        return timestamp.format(LOG_TIMESTAMP);
    }

    private String singleLine(String value) {
        return value == null
                ? "N/A"
                : value.replace('\r', ' ').replace('\n', ' ');
    }

    private String safeMessage(String value) {
        return value == null
                ? "No diagnostic information returned."
                : value.replace('\r', ' ').replace('\n', ' ');
    }
}
