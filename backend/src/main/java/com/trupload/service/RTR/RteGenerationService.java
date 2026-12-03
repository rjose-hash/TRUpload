
package com.trupload.service.RTR;

import com.trupload.config.RteProperties;
import org.springframework.stereotype.Service;

import java.nio.file.Paths;
import java.util.regex.Pattern;

@Service
public class RteGenerationService {

    private static final Pattern ROUTE_GROUP_ID_PATTERN = Pattern.compile("[A-Za-z0-9_-]+");

    private final RteProperties rteProperties;
    private final RemoteExecutionService remoteExecutionService;

    public RteGenerationService(
            RteProperties rteProperties,
            RemoteExecutionService remoteExecutionService) {

        this.rteProperties = rteProperties;
        this.remoteExecutionService = remoteExecutionService;
    }

    public String generateRte(String routeGroupId, String requestedBy) {

        if (routeGroupId == null || routeGroupId.trim().isEmpty()) {
            throw new IllegalArgumentException("RouteGroupID cannot be empty.");
        }

        routeGroupId = routeGroupId.trim();

        if (!ROUTE_GROUP_ID_PATTERN.matcher(routeGroupId).matches()) {
            throw new IllegalArgumentException(
                    "Invalid RouteGroupID. Only letters, numbers, hyphens and underscores are allowed.");
        }

        String inputFilePath = Paths.get(
                rteProperties.getInputDirectory(),
                routeGroupId + ".rtr").toString();

        String outputFilePath = Paths.get(
                rteProperties.getOutputDirectory(),
                routeGroupId + "." + rteProperties.getFileExtension()).toString();

        return remoteExecutionService.generateRteFile(
                rteProperties,
                routeGroupId,
                inputFilePath,
                outputFilePath,
                requestedBy);
    }
}
