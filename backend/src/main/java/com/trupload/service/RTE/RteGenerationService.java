
package com.trupload.service.RTE;

import java.util.regex.Pattern;

import org.springframework.stereotype.Service;

import com.trupload.config.RteProperties;

@Service
public class RteGenerationService {

    private static final Pattern SAFE_ROUTE_GROUP_ID =
            Pattern.compile("[A-Za-z0-9_-]+");

    private static final Pattern SAFE_FILE_EXTENSION =
            Pattern.compile("[A-Za-z0-9]+");

    private final RteProperties properties;
    private final RteRemoteExecutionService remoteExecutionService;

    public RteGenerationService(
            RteProperties properties,
            RteRemoteExecutionService remoteExecutionService) {

        this.properties = properties;
        this.remoteExecutionService = remoteExecutionService;
    }

    public String generate(
            String sourceRtrPath,
            String routeGroupId,
            String requestedBy) {

        // 1. Validate route group ID
        if (routeGroupId == null
                || !SAFE_ROUTE_GROUP_ID.matcher(routeGroupId).matches()) {
            throw new IllegalArgumentException(
                    "Invalid route group ID for RTE generation.");
        }

        // 2. Validate the source RTR path
        if (isBlank(sourceRtrPath)) {
            throw new IllegalArgumentException(
                    "Source RTR file path is required for RTE generation.");
        }

        String normalizedSourcePath = sourceRtrPath
                .trim()
                .replace('/', '\\');

        if (!normalizedSourcePath.matches("(?i)^[a-z]:\\\\.*")
                && !normalizedSourcePath.startsWith("\\\\")) {
            throw new IllegalArgumentException(
                    "Source RTR file path must be an absolute Windows path.");
        }

        if (!normalizedSourcePath.toLowerCase().endsWith(".rtr")) {
            throw new IllegalArgumentException(
                    "Source file must have an RTR extension.");
        }

        // 3. Validate RTE remote execution configuration
        if (isBlank(properties.getRemoteServer())
                || isBlank(properties.getRemoteExecutablePath())
                || isBlank(properties.getOutputDirectory())
                || isBlank(properties.getPowerShellExecutable())) {

            throw new IllegalStateException(
                    "RTE remote execution is not fully configured.");
        }

        // 4. Validate optional WinRM credentials
        if (!isBlank(properties.getRemoteUsername())
                && isBlank(properties.getRemotePassword())) {

            throw new IllegalStateException(
                    "RTE WinRM credentials are incomplete.");
        }

        // 5. Validate execution timeouts
        if (properties.getExecutionTimeoutSeconds() <= 0
                || properties.getConnectionTimeoutSeconds() <= 0) {

            throw new IllegalStateException(
                    "RTE execution timeouts must be greater than zero.");
        }

        // 6. Validate log directory
        if (isBlank(properties.getLogDirectory())) {
            throw new IllegalStateException(
                    "RTE log directory is not configured.");
        }

        // 7. Validate output file extension
        String fileExtension = properties.getFileExtension();

        if (isBlank(fileExtension)
                || !SAFE_FILE_EXTENSION.matcher(fileExtension).matches()) {

            throw new IllegalStateException(
                    "RTE file extension is invalid.");
        }

        // 8. Prepare the expected RTE output path
        String outputDirectory = properties.getOutputDirectory()
                .trim()
                .replace('/', '\\')
                .replaceAll("\\\\+$", "");

        String outputFilePath = outputDirectory
                + "\\"
                + routeGroupId
                + "."
                + fileExtension;

        // 9. Execute RTE generation remotely
        return remoteExecutionService.generateRteFile(
                properties,
                normalizedSourcePath,
                outputFilePath,
                routeGroupId,
                requestedBy);
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
