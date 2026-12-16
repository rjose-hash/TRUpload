package com.trupload.service.RTR;

import java.util.List;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;

import com.trupload.config.RtrProperties;

@Service
public class RtRGenerationService {

    private static final Pattern SAFE_DATABASE_NAME = Pattern.compile("CSTR[A-Za-z0-9_]*");

    private static final Pattern SAFE_ROUTE_GROUP_ID = Pattern.compile("[A-Za-z0-9_-]+");

    private static final Pattern SAFE_FILE_EXTENSION = Pattern.compile("[A-Za-z0-9]+");

    private final RtrProperties properties;
    private final RemoteExecutionService remoteExecutionService;

    public RtRGenerationService(
            RtrProperties properties,
            RemoteExecutionService remoteExecutionService) {
        this.properties = properties;
        this.remoteExecutionService = remoteExecutionService;
    }

    public String generate(String databaseName, String routeGroupId, String requestedBy) {
        if (databaseName == null || !SAFE_DATABASE_NAME.matcher(databaseName).matches()) {
            throw new IllegalArgumentException("Invalid RTR data source name.");
        }
        if (routeGroupId == null || !SAFE_ROUTE_GROUP_ID.matcher(routeGroupId).matches()) {
            throw new IllegalArgumentException("Invalid route group ID for RTR generation.");
        }
        if (isBlank(properties.getRemoteServer())
                || isBlank(properties.getRemoteExecutablePath())
                || isBlank(properties.getOutputDirectory())
                || isBlank(properties.getPowerShellExecutable())) {
            throw new IllegalStateException("RTR remote execution is not fully configured.");
        }
        if (isBlank(properties.getDatabaseUsername()) || isBlank(properties.getDatabasePassword())) {
            throw new IllegalStateException("RTR database credentials are not configured.");
        }
        if (properties.getRemoteUsername() != null
                && !properties.getRemoteUsername().isBlank()
                && isBlank(properties.getRemotePassword())) {
            throw new IllegalStateException("RTR WinRM credentials are incomplete.");
        }
        if (properties.getConnectionTimeoutSeconds() <= 0) {
            throw new IllegalStateException("RTR connection timeout must be greater than zero.");
        }
        if (isBlank(properties.getLogDirectory())) {
            throw new IllegalStateException("RTR log directory is not configured.");
        }

        String fileExtension = properties.getFileExtension();
        if (isBlank(fileExtension) || !SAFE_FILE_EXTENSION.matcher(fileExtension).matches()) {
            throw new IllegalStateException("RTR file extension is invalid.");
        }

        String outputDirectory = properties.getOutputDirectory()
                .trim()
                .replace('/', '\\')
                .replaceAll("\\\\+$", "");
        String outputFilePath = outputDirectory + "\\" + routeGroupId + "." + fileExtension;
        return remoteExecutionService.generateRtrFile(
                properties, databaseName, routeGroupId, outputFilePath, requestedBy);
    }

    public String generateMainframeRtrFile(
            String routeGroupId,
            String sourceFacilityCode) {
        return generateMainframeRtrFile(List.of(routeGroupId), sourceFacilityCode, "P");
    }

    public String generateMainframeRtrFile(
            String routeGroupId,
            String sourceFacilityCode,
            String environmentPrefix) {
        return generateMainframeRtrFile(
                List.of(routeGroupId),
                sourceFacilityCode,
                environmentPrefix);
    }

    public String generateMainframeRtrFile(
            List<String> routeGroupIds,
            String sourceFacilityCode) {
        return generateMainframeRtrFile(routeGroupIds, sourceFacilityCode, "P");
    }

    public String generateMainframeRtrFile(
            List<String> routeGroupIds,
            String sourceFacilityCode,
            String environmentPrefix) {

        if (routeGroupIds == null || routeGroupIds.isEmpty()) {
            throw new IllegalArgumentException(
                    "At least one route group ID is required for Mainframe RTR generation.");
        }

        for (String routeGroupId : routeGroupIds) {
            if (routeGroupId == null
                    || !SAFE_ROUTE_GROUP_ID.matcher(routeGroupId).matches()) {
                throw new IllegalArgumentException(
                        "Invalid route group ID for Mainframe RTR generation.");
            }
        }

        if (sourceFacilityCode == null
                || !sourceFacilityCode.matches("[A-Za-z0-9]+")) {
            throw new IllegalArgumentException(
                    "Invalid source facility code for Mainframe RTR generation.");
        }

        if (environmentPrefix == null
                || (!environmentPrefix.equalsIgnoreCase("P")
                        && !environmentPrefix.equalsIgnoreCase("T"))) {
            throw new IllegalArgumentException(
                    "Mainframe RTR environment prefix must be P or T.");
        }
        String normalizedEnvironmentPrefix = environmentPrefix.toUpperCase();

        if (isBlank(properties.getRemoteServer())
                || isBlank(properties.getOutputDirectory())
                || isBlank(properties.getPowerShellExecutable())) {
            throw new IllegalStateException(
                    "Mainframe RTR remote execution is not fully configured.");
        }

        if (properties.getExecutionTimeoutSeconds() <= 0
                || properties.getConnectionTimeoutSeconds() <= 0) {
            throw new IllegalStateException(
                    "Mainframe RTR execution timeouts must be greater than zero.");
        }

        if (isBlank(properties.getMainframeFtpHost())
                || isBlank(properties.getMainframeFtpUsername())
                || isBlank(properties.getMainframeFtpPassword())) {
            throw new IllegalStateException(
                    "Mainframe FTP host, username, and password must be configured.");
        }

        if (properties.getMainframeFtpLrecl() <= 0
                || properties.getMainframeFtpBlockSize() <= 0
                || isBlank(properties.getMainframeFtpRecfm())) {
            throw new IllegalStateException(
                    "Mainframe FTP dataset attributes are invalid.");
        }

        String fileExtension = properties.getFileExtension();

        if (isBlank(fileExtension)
                || !SAFE_FILE_EXTENSION.matcher(fileExtension).matches()) {
            throw new IllegalStateException("RTR file extension is invalid.");
        }

        String outputDirectory = properties.getOutputDirectory()
                .trim()
                .replace('/', '\\')
                .replaceAll("\\\\+$", "");

        // Original RTR files generated by the existing process.
        List<String> originalRtrFilePaths = routeGroupIds.stream()
                .map(routeGroupId -> outputDirectory
                        + "\\"
                        + routeGroupId
                        + "."
                        + fileExtension)
                .toList();

        // Combined Mainframe RTR filename.
        String mainframeUploadFilePath = outputDirectory
                + "\\" + normalizedEnvironmentPrefix + ".CS.WH.WVTRK"
                + sourceFacilityCode
                + ".UPLOAD."
                + fileExtension;

        return remoteExecutionService.GenerateMainframeRtrFile(
                properties,
                originalRtrFilePaths,
                mainframeUploadFilePath);
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
