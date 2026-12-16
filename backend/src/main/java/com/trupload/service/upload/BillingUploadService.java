package com.trupload.service.upload;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.stereotype.Service;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.trupload.api.upload.FailedUploadRecord;
import com.trupload.api.upload.UploadRecordResult;
import com.trupload.api.upload.UploadRequest;
import com.trupload.api.upload.UploadResponse;
import com.trupload.api.upload.UploadProgressResponse;
import com.trupload.api.upload.UploadPreflightResponse;
import com.trupload.api.upload.UploadSelection;
import com.trupload.api.upload.SuccessfulUploadRecord;
import com.trupload.service.database.DatabaseInstanceService;
import com.trupload.service.RTR.RtRGenerationService;
import com.trupload.service.RTR.RteGenerationService;
import jakarta.annotation.PostConstruct;

@Service
public class BillingUploadService {

        private static final Logger LOGGER = LoggerFactory.getLogger(BillingUploadService.class);
        private static final Pattern SAFE_DATABASE_NAME = Pattern.compile("CSTR[A-Za-z0-9_]*");
        private static final String MAINFRAME_TRANSFER_SUCCESS_STATUS = "File Transfered To Mainframe";
        private static final String MAINFRAME_TRANSFER_FAILURE_STATUS = "Mainframe File Transfer Failed";
        private static final Duration PROGRESS_RETENTION = Duration.ofHours(1);
        private final JdbcTemplate sqlServerJdbcTemplate;
        private final DatabaseInstanceService databaseInstanceService;
        private final RtRGenerationService rtrGenerationService;
        private final RteGenerationService rteGenerationService;
        private final BillingRouteValidator routeValidator = new BillingRouteValidator();
        private final ConcurrentHashMap<UUID, UploadProgressState> uploadProgress = new ConcurrentHashMap<>();

        public BillingUploadService(
                        @Qualifier("sqlServerJdbcTemplate") JdbcTemplate sqlServerJdbcTemplate,
                        DatabaseInstanceService databaseInstanceService,
                        RtRGenerationService rtrGenerationService) {
                this(sqlServerJdbcTemplate, databaseInstanceService, rtrGenerationService, null);
        }

        @Autowired
        public BillingUploadService(
                        @Qualifier("sqlServerJdbcTemplate") JdbcTemplate sqlServerJdbcTemplate,
                        DatabaseInstanceService databaseInstanceService,
                        RtRGenerationService rtrGenerationService,
                        RteGenerationService rteGenerationService) {
                this.sqlServerJdbcTemplate = sqlServerJdbcTemplate;
                this.databaseInstanceService = databaseInstanceService;
                this.rtrGenerationService = rtrGenerationService;
                this.rteGenerationService = rteGenerationService;
        }

        @PostConstruct
        public void ensureUploadTablesExist() {

                String sql = """
                                SELECT CASE
                                    WHEN OBJECT_ID(N'TRUpload.dbo.UploadBatch', N'U') IS NOT NULL
                                    AND OBJECT_ID(N'TRUpload.dbo.UploadGroupResult', N'U') IS NOT NULL
                                    AND OBJECT_ID(N'TRUpload.dbo.UploadedBilling', N'U') IS NOT NULL
                                    AND OBJECT_ID(N'TRUpload.dbo.UploadFailedBilling', N'U') IS NOT NULL
                                    THEN 1
                                    ELSE 0
                                END
                                """;

                Integer tablesExist = sqlServerJdbcTemplate.queryForObject(
                                sql,
                                Integer.class);

                if (!Integer.valueOf(1).equals(tablesExist)) {
                        throw new IllegalStateException(
                                        "TRUpload database is missing one or more required tables: "
                                                        + "UploadBatch, UploadGroupResult, UploadedBilling, "
                                                        + "UploadFailedBilling. Please create the tables before "
                                                        + "starting the application.");
                }

                System.out.println(
                                "TRUpload database verification successful: "
                                                + "all four upload tables exist.");
        }

        public UploadResponse upload(
                        UploadRequest request,
                        String uploadedBy,
                        String userRole) {
                return upload(request, uploadedBy, userRole, null);
        }

        public UploadResponse upload(
                        UploadRequest request,
                        String uploadedBy,
                        String userRole,
                        UUID operationId) {

                if (request == null || request.selections() == null
                                || request.selections().isEmpty()) {
                        throw new ResponseStatusException(
                                        HttpStatus.BAD_REQUEST,
                                        "Select at least one billing group to upload.");
                }

                if (uploadedBy == null || uploadedBy.isBlank()) {
                        throw new ResponseStatusException(
                                        HttpStatus.UNAUTHORIZED,
                                        "Authenticated username is required.");
                }

                if (!"ADMIN".equals(userRole) && !"USER".equals(userRole)) {
                        throw new ResponseStatusException(
                                        HttpStatus.BAD_REQUEST,
                                        "Invalid user role.");
                }

                LinkedHashSet<UploadSelection> selections = new LinkedHashSet<>(request.selections());

                for (UploadSelection selection : selections) {
                        validateSelection(selection);
                }

                UUID batchId = UUID.randomUUID();
                pruneUploadProgress();
                UploadProgressState progress = operationId == null
                                ? null
                                : new UploadProgressState(
                                                uploadedBy,
                                                selections.size(),
                                                rteGenerationService != null);
                if (progress != null
                                && uploadProgress.putIfAbsent(operationId, progress) != null) {
                        throw new ResponseStatusException(
                                        HttpStatus.CONFLICT,
                                        "This upload operation is already in progress.");
                }

                try {
                        sqlServerJdbcTemplate.update("""
                                INSERT INTO [TRUpload].[dbo].[UploadBatch]
                                    (UploadBatchId, UploadedBy, UserRole, Status, RequestedCount)
                                VALUES (?, ?, ?, 'IN_PROGRESS', ?)
                                """,
                                batchId, uploadedBy, userRole, selections.size());
                } catch (RuntimeException databaseFailure) {
                        LOGGER.error(
                                        "Could not start upload batch {} for operation {}.",
                                        batchId, operationId, databaseFailure);
                        if (progress != null) {
                                uploadProgress.remove(operationId, progress);
                        }
                        throw databaseFailure;
                }

                List<UploadRecordResult> results = new ArrayList<>();
                LinkedHashSet<String> shuttleWarnings = new LinkedHashSet<>();
                List<String> generatedFiles = new ArrayList<>();
                java.util.Map<String, List<MainframeSuccessContext>> mainframeTransfers = new java.util.LinkedHashMap<>();

                int generatedCount = 0;
                int failedCount = 0;
                int warningCount = 0;
                int completedMainframeEnvironments = 0;
                long activeGroupResultId = 0;

                try {
                        for (UploadSelection selection : selections) {

                                String databaseName = selection.databaseName().trim();
                                String routeGroupId = selection.routeGroupId().trim();

                                boolean shuttle = routeGroupId.toUpperCase(Locale.ROOT).endsWith("S");

                                if (shuttle) {
                                        shuttleWarnings.add(
                                                        databaseName + " / " + routeGroupId
                                                                        + " is marked as a shuttle delivery (warehouse destination).");
                                        warningCount++;
                                }

                                // Create one group-result record for this selected group.
                                long groupResultId = sqlServerJdbcTemplate.queryForObject("""
                                                INSERT INTO [TRUpload].[dbo].[UploadGroupResult]
                                                    (UploadBatchId, DatabaseName, RouteGroupId, Status)
                                                OUTPUT INSERTED.UploadGroupResultId
                                                VALUES (?, ?, ?, 'IN_PROGRESS')
                                                """,
                                                Long.class, batchId, databaseName, routeGroupId);
                                activeGroupResultId = groupResultId;

                                if (groupExistsInUploadedTable(databaseName, routeGroupId)) {
                                        String reason = "This billing group has already been uploaded.";

                                        saveFailure(
                                                        databaseName, routeGroupId, null, null,
                                                        reason, uploadedBy, groupResultId,
                                                        null, true, false, false, shuttle);

                                        sqlServerJdbcTemplate.update("""
                                                        UPDATE [TRUpload].[dbo].[UploadGroupResult]
                                                        SET Status = 'FAILED',
                                                                CompletedAt = SYSUTCDATETIME(),
                                                                RouteCount = 0,
                                                                UploadedRouteCount = 0,
                                                                FailedRouteCount = 0,
                                                                SummaryMessage = ?
                                                        WHERE UploadGroupResultId = ?
                                                        """,
                                                        reason, groupResultId);

                                        results.add(new UploadRecordResult(
                                                        databaseName, routeGroupId, null, null,
                                                        "FAILED", List.of(reason), shuttle));

                                        failedCount++;
                                        markGroupGenerationSkipped(progress, rteGenerationService != null);
                                        activeGroupResultId = 0;
                                        continue;
                                }

                                List<RouteRecord> routes = findRoutes(databaseName, routeGroupId);

                                // No routes were found: record a group-level failure.
                                if (routes.isEmpty()) {
                                        String reason = "No eligible route records were found for this billing group.";

                                        saveFailure(
                                                        databaseName, routeGroupId, null, null,
                                                        reason, uploadedBy, groupResultId,
                                                        null, false, false, false, shuttle);

                                        sqlServerJdbcTemplate.update("""
                                                        UPDATE [TRUpload].[dbo].[UploadGroupResult]
                                                        SET Status = 'FAILED',
                                                            CompletedAt = SYSUTCDATETIME(),
                                                            RouteCount = 0,
                                                            UploadedRouteCount = 0,
                                                            FailedRouteCount = 0,
                                                            SummaryMessage = ?
                                                        WHERE UploadGroupResultId = ?
                                                        """,
                                                        reason, groupResultId);

                                        results.add(new UploadRecordResult(
                                                        databaseName, routeGroupId, null, null,
                                                        "FAILED", List.of(reason), shuttle));

                                        failedCount++;

                                        markGroupGenerationSkipped(progress, rteGenerationService != null);
                                        databaseInstanceService.invalidateRouteCache(databaseName);
                                        activeGroupResultId = 0;
                                        continue;
                                }

                                // Validate EVERY route before inserting any route from this group.
                                List<RouteCheck> checks = validateRoutes(databaseName, routeGroupId, routes);

                                boolean groupHasBlockingError = checks.stream()
                                                .anyMatch(check -> !check.reasons().isEmpty());

                                if (groupHasBlockingError) {

                                        String triggeringRoute = checks.stream()
                                                        .filter(check -> !check.reasons().isEmpty())
                                                        .map(check -> check.route().routeId())
                                                        .filter(java.util.Objects::nonNull)
                                                        .findFirst()
                                                        .orElse("an unidentified route");

                                        int groupFailedCount = 0;

                                        for (RouteCheck check : checks) {
                                                RouteRecord route = check.route();
                                                List<String> reasons = check.reasons();

                                                if (reasons.isEmpty()) {
                                                        reasons = List.of(
                                                                        "Group rejected because route "
                                                                                        + triggeringRoute
                                                                                        + " failed validation.");
                                                }

                                                String reasonText = String.join("; ", reasons);

                                                boolean weekdayValid = !reasons.stream()
                                                                .anyMatch(reason -> reason.contains("weekday")
                                                                                || reason.contains("weekday digit"));

                                                boolean pastDate = route.dispatchDate() != null
                                                                && route.dispatchDate().isBefore(LocalDate.now());

                                                boolean duplicate = check.duplicate();

                                                saveFailure(
                                                                databaseName, routeGroupId,
                                                                route.routeId(), route.dispatchDate(),
                                                                reasonText, uploadedBy, groupResultId,
                                                                weekdayValid, duplicate, pastDate,
                                                                check.dateGapWarning(), shuttle);

                                                results.add(new UploadRecordResult(
                                                                databaseName, routeGroupId, route.routeId(),
                                                                route.dispatchDate(), "FAILED",
                                                                List.copyOf(reasons), shuttle));

                                                groupFailedCount++;

                                                if (check.dateGapWarning()) {
                                                        warningCount++;
                                                }
                                        }

                                        failedCount += groupFailedCount;
                                        markGroupGenerationSkipped(progress, rteGenerationService != null);

                                        sqlServerJdbcTemplate.update("""
                                                        UPDATE [TRUpload].[dbo].[UploadGroupResult]
                                                        SET Status = 'FAILED',
                                                            CompletedAt = SYSUTCDATETIME(),
                                                            RouteCount = ?,
                                                            UploadedRouteCount = 0,
                                                            FailedRouteCount = ?,
                                                            SummaryMessage = ?
                                                        WHERE UploadGroupResultId = ?
                                                        """,
                                                        routes.size(), groupFailedCount,
                                                        "Group rejected because one or more routes failed validation.",
                                                        groupResultId);

                                        databaseInstanceService.invalidateRouteCache(databaseName);
                                        activeGroupResultId = 0;
                                        continue;
                                }

                                String outputFilePath;
                                try {
                                        outputFilePath = rtrGenerationService.generate(
                                                        databaseName, routeGroupId, uploadedBy);
                                } catch (RuntimeException generationFailure) {
                                        LOGGER.error(
                                                        "RTR generation failed for upload {} (database {}, group {}).",
                                                        batchId, databaseName, routeGroupId, generationFailure);
                                        markRtrGenerationFailure(progress, rteGenerationService != null);
                                        failedCount += recordGenerationFailure(
                                                        databaseName, routeGroupId, uploadedBy, groupResultId,
                                                        shuttle, routes.size(), checks, results,
                                                        "RTR file generation failed. Contact support with upload reference "
                                                                        + batchId + ".");
                                        activeGroupResultId = 0;
                                        continue;
                                }
                                if (progress != null) {
                                        progress.completeRtr(true);
                                }

                                String sourceFacilityCode;
                                String mainframeEnvironmentPrefix;
                                try {
                                        // Retrieve the existing billing-group details.
                                        var databaseDetails = databaseInstanceService.findRoutes(databaseName);

                                        var selectedGroup = databaseDetails.routeGroups().stream()
                                                        .filter(group -> routeGroupId
                                                                        .equalsIgnoreCase(group.routeGroupId()))
                                                        .findFirst()
                                                        .orElseThrow(() -> new IllegalStateException(
                                                                        "Could not find billing group details for Mainframe RTR generation."));

                                        // Get distinct Warehouse KeyCodes from orderFacilities.
                                        List<String> sourceFacilityCodes = selectedGroup.orderFacilities().stream()
                                                        .map(facility -> facility.sourceFacilityCode())
                                                        .filter(code -> code != null && !code.isBlank())
                                                        .map(String::trim)
                                                        .distinct()
                                                        .toList();

                                        // One Mainframe filename requires exactly one Warehouse KeyCode.
                                        if (sourceFacilityCodes.size() != 1) {
                                                throw new IllegalStateException(
                                                                "Expected exactly one source facility KeyCode for Mainframe RTR generation, "
                                                                                + "but found "
                                                                                + sourceFacilityCodes.size() + ".");
                                        }

                                        sourceFacilityCode = sourceFacilityCodes.get(0);

                                        List<String> facIdTags = selectedGroup.orderFacilities().stream()
                                                        .map(facility -> facility.facIdTag())
                                                        .filter(tag -> tag != null && !tag.isBlank())
                                                        .map(String::trim)
                                                        .distinct()
                                                        .toList();

                                        if (facIdTags.size() != 1) {
                                                throw new IllegalStateException(
                                                                "Expected exactly one FACIDTAG for Mainframe RTR generation, "
                                                                                + "but found "
                                                                                + facIdTags.size() + ".");
                                        }

                                        String facIdTag = facIdTags.get(0);
                                        if ("Prod".equalsIgnoreCase(facIdTag)) {
                                                mainframeEnvironmentPrefix = "P";
                                        } else if ("QA".equalsIgnoreCase(facIdTag)) {
                                                mainframeEnvironmentPrefix = "T";
                                        } else {
                                                throw new IllegalStateException(
                                                                "Unsupported FACIDTAG for Mainframe RTR generation: "
                                                                                + facIdTag + ".");
                                        }

                                } catch (RuntimeException mainframeFailure) {
                                        LOGGER.error(
                                                        "Mainframe file preparation failed for upload {} (database {}, group {}).",
                                                        batchId, databaseName, routeGroupId, mainframeFailure);
                                        markGroupRteSkipped(progress, rteGenerationService != null);

                                        failedCount += recordGenerationFailure(
                                                        databaseName, routeGroupId, uploadedBy, groupResultId,
                                                        shuttle, routes.size(), checks, results,
                                                        "Mainframe file generation failed. Contact support with upload reference "
                                                                        + batchId + ".");

                                        activeGroupResultId = 0;
                                        continue;
                                }
                                String rteFilePath = null;
                                if (rteGenerationService != null) {
                                        try {
                                                if (progress != null) {
                                                        progress.startRte();
                                                }
                                                rteFilePath = rteGenerationService.generateRte(
                                                                routeGroupId, uploadedBy);
                                        } catch (RuntimeException rteFailure) {
                                                LOGGER.error(
                                                                "RTE generation failed for upload {} (database {}, group {}).",
                                                                batchId, databaseName, routeGroupId, rteFailure);
                                                if (progress != null) {
                                                        progress.completeRte(false);
                                                }
                                                failedCount += recordGenerationFailure(
                                                                databaseName, routeGroupId, uploadedBy, groupResultId,
                                                                shuttle, routes.size(), checks, results,
                                                                "RTE file generation failed. Contact support with upload reference "
                                                                                + batchId + ".");
                                                activeGroupResultId = 0;
                                                continue;
                                        }
                                        if (progress != null) {
                                                progress.completeRte(true);
                                        }
                                }

                                for (RouteCheck check : checks) {
                                        RouteRecord route = check.route();
                                        List<String> warnings = new ArrayList<>();
                                        if (shuttle) {
                                                warnings.add("Shuttle delivery (warehouse destination).");
                                        }
                                        if (check.dateGapWarning()) {
                                                warnings.add(
                                                                "Dispatch date is more than 3 days after "
                                                                                + "the MMDD date in RouteGroupId.");
                                                warningCount++;
                                        }
                                        results.add(new UploadRecordResult(
                                                        databaseName, routeGroupId,
                                                        route.routeId(), route.dispatchDate(),
                                                        "RTR_GENERATED", List.copyOf(warnings), shuttle));
                                }

                                String groupStatus = "IN_PROGRESS";
                                String summaryMessage = rteFilePath == null
                                                ? "RTR generated at " + outputFilePath
                                                                + "; queued for Mainframe RTR facility "
                                                                + sourceFacilityCode
                                                                + "; billing routes were not uploaded."
                                                : "RTR generated at " + outputFilePath
                                                                + "; RTE generated at " + rteFilePath
                                                                + "; queued for Mainframe RTR facility "
                                                                + sourceFacilityCode
                                                                + "; billing routes were not uploaded.";
                                sqlServerJdbcTemplate.update("""
                                                UPDATE [TRUpload].[dbo].[UploadGroupResult]
                                                SET Status = ?,
                                                    RouteCount = ?,
                                                    UploadedRouteCount = 0,
                                                    FailedRouteCount = 0,
                                                    SummaryMessage = ?
                                                WHERE UploadGroupResultId = ?
                                                """,
                                                groupStatus, routes.size(), summaryMessage, groupResultId);
                                generatedFiles.add(outputFilePath);
                                                MainframeSuccessContext transferContext = new MainframeSuccessContext(
                                                                databaseName,
                                                                routeGroupId,
                                                                groupResultId,
                                                                uploadedBy,
                                                                shuttle,
                                                                List.copyOf(checks));
                                                mainframeTransfers
                                                .computeIfAbsent(
                                                                mainframeEnvironmentPrefix + "|" + sourceFacilityCode,
                                                                ignored -> new ArrayList<>())
                                                                .add(transferContext);

                                if (rteFilePath != null) {
                                        generatedFiles.add(rteFilePath);
                                }
                                activeGroupResultId = 0;
                        }

                        if (progress != null) {
                                progress.beginMainframe(mainframeTransfers.size());
                        }
                        for (var entry : mainframeTransfers.entrySet()) {
                                String[] mainframeKey = entry.getKey().split("\\|", 2);
                                List<MainframeSuccessContext> transferContexts = entry.getValue();
                                List<String> routeGroupIds = transferContexts.stream()
                                                .map(MainframeSuccessContext::routeGroupId)
                                                .distinct()
                                                .toList();

                                String mainframeRtrFilePath;
                                try {
                                        mainframeRtrFilePath = rtrGenerationService.generateMainframeRtrFile(
                                                        routeGroupIds,
                                                        mainframeKey[1],
                                                        mainframeKey[0]);
                                } catch (RuntimeException transferFailure) {
                                        LOGGER.error(
                                                        "Mainframe file transfer failed for upload {} (facility key {}).",
                                                        batchId, mainframeKey[1], transferFailure);
                                        String failureReason = "Mainframe FTP transfer failed. No billing records were uploaded. "
                                                        + "Contact support with upload reference " + batchId + ".";

                                        for (MainframeSuccessContext context : transferContexts) {
                                                failedCount += recordMainframeTransferFailure(
                                                                context,
                                                                failureReason,
                                                                results);
                                        }
                                        if (progress != null) {
                                                progress.completeMainframe(false);
                                        }
                                        continue;
                                }

                                generatedFiles.add(mainframeRtrFilePath);
                                for (MainframeSuccessContext context : transferContexts) {
                                        try {
                                                completeMainframeUpload(context);
                                        } catch (RuntimeException completionFailure) {
                                                LOGGER.error(
                                                                "Failed to complete DB updates after Mainframe transfer for group {} in {}.",
                                                                context.routeGroupId(),
                                                                context.databaseName(),
                                                                completionFailure);
                                                failedCount += recordMainframeTransferFailure(
                                                                context,
                                                                "Database update failed after Mainframe transfer. "
                                                                                + "Contact support with upload reference "
                                                                                + batchId + ".",
                                                                results);
                                                continue;
                                        }
                                        generatedCount += context.checks().size();
                                        updateMainframeResults(
                                                        results,
                                                        context,
                                                        MAINFRAME_TRANSFER_SUCCESS_STATUS,
                                                        null,
                                                        true);
                                }
                                completedMainframeEnvironments++;
                        }
                } catch (RuntimeException unexpectedFailure) {
                        if (progress != null) {
                                progress.finishWithFailure();
                        }
                        LOGGER.error(
                                        "Unexpected upload processing failure for batch {} and operation {}.",
                                        batchId, operationId, unexpectedFailure);
                        String failureSummary = "Upload processing failed. Contact support with upload reference "
                                        + batchId + ".";

                        if (activeGroupResultId != 0) {
                                try {
                                        sqlServerJdbcTemplate.update("""
                                                        UPDATE [TRUpload].[dbo].[UploadGroupResult]
                                                        SET Status = 'FAILED',
                                                                CompletedAt = SYSUTCDATETIME(),
                                                                SummaryMessage = ?
                                                        WHERE UploadGroupResultId = ?
                                                        """, failureSummary, activeGroupResultId);
                                } catch (RuntimeException statusFailure) {
                                        unexpectedFailure.addSuppressed(statusFailure);
                                }
                        }

                        try {
                                sqlServerJdbcTemplate.update("""
                                                UPDATE [TRUpload].[dbo].[UploadBatch]
                                                SET Status = 'FAILED',
                                                        CompletedAt = SYSUTCDATETIME(),
                                                        UploadedCount = 0,
                                                        FailedCount = ?,
                                                        WarningCount = ?
                                                WHERE UploadBatchId = ?
                                                """, failedCount, warningCount, batchId);
                        } catch (RuntimeException statusFailure) {
                                unexpectedFailure.addSuppressed(statusFailure);
                        }

                        throw unexpectedFailure;
                }

                String batchStatus;

                if (failedCount == 0) {
                        batchStatus = MAINFRAME_TRANSFER_SUCCESS_STATUS;
                } else if (generatedCount > 0) {
                        batchStatus = "PARTIALLY_FAILED";
                } else {
                        batchStatus = "FAILED";
                }

                try {
                        int updatedBatches = sqlServerJdbcTemplate.update("""
                                        UPDATE [TRUpload].[dbo].[UploadBatch]
                                        SET Status = ?,
                                            CompletedAt = SYSUTCDATETIME(),
                                            UploadedCount = ?,
                                            FailedCount = ?,
                                            WarningCount = ?
                                        WHERE UploadBatchId = ?
                                        """,
                                        batchStatus,
                                        generatedCount,
                                        failedCount,
                                        warningCount,
                                        batchId);
                        if (updatedBatches != 1) {
                                throw new IllegalStateException(
                                                "Expected to finalize one UploadBatch record, but updated "
                                                                + updatedBatches + ".");
                        }
                } catch (RuntimeException batchFinalizationFailure) {
                        if (progress != null) {
                                progress.finishWithFailure();
                        }
                        LOGGER.error(
                                        "Could not finalize upload batch {} after file processing.",
                                        batchId,
                                        batchFinalizationFailure);
                        throw batchFinalizationFailure;
                }

                if (progress != null) {
                        for (int i = 0; i < completedMainframeEnvironments; i++) {
                                progress.completeMainframe(true);
                        }
                        progress.finish();
                }

                return new UploadResponse(
                                batchId, generatedCount, failedCount,
                                List.copyOf(shuttleWarnings), List.copyOf(generatedFiles),
                                List.copyOf(results));
        }

        public UploadProgressResponse getUploadProgress(UUID operationId, String requestedBy) {
                pruneUploadProgress();
                UploadProgressState progress = uploadProgress.get(operationId);
                if (progress == null || !progress.belongsTo(requestedBy)) {
                        throw new ResponseStatusException(
                                        HttpStatus.NOT_FOUND,
                                        "Upload progress was not found.");
                }
                return progress.snapshot();
        }

        private void pruneUploadProgress() {
                Instant expiredBefore = Instant.now().minus(PROGRESS_RETENTION);
                uploadProgress.entrySet().removeIf(entry -> entry.getValue().updatedBefore(expiredBefore));
        }

        private void markGroupGenerationSkipped(UploadProgressState progress, boolean rteEnabled) {
                if (progress != null) {
                        progress.skipRtr();
                        if (rteEnabled) {
                                progress.skipRte();
                        }
                }
        }

        private void markRtrGenerationFailure(UploadProgressState progress, boolean rteEnabled) {
                if (progress != null) {
                        progress.completeRtr(false);
                        if (rteEnabled) {
                                progress.skipRte();
                        }
                }
        }

        private void markGroupRteSkipped(UploadProgressState progress, boolean rteEnabled) {
                if (progress != null && rteEnabled) {
                        progress.skipRte();
                }
        }

        private static final class UploadProgressState {
                private final String owner;
                private final int groupTotal;
                private final boolean rteEnabled;
                private int rtrCompleted;
                private int rtrFailed;
                private int rtrSkipped;
                private int rteCompleted;
                private int rteFailed;
                private int rteSkipped;
                private int mainframeTotal;
                private int mainframeCompleted;
                private int mainframeFailed;
                private boolean rtrStarted = true;
                private boolean rteStarted;
                private boolean mainframeStarted;
                private boolean complete;
                private Instant updatedAt = Instant.now();

                private UploadProgressState(
                                String owner,
                                int groupTotal,
                                boolean rteEnabled) {
                        this.owner = owner;
                        this.groupTotal = groupTotal;
                        this.rteEnabled = rteEnabled;
                }

                private synchronized void startRte() {
                        rteStarted = true;
                        updatedAt = Instant.now();
                }

                private synchronized void skipRtr() {
                        rtrSkipped++;
                        updatedAt = Instant.now();
                }

                private synchronized void skipRte() {
                        rteStarted = true;
                        rteSkipped++;
                        updatedAt = Instant.now();
                }

                private synchronized void completeRtr(boolean success) {
                        if (success) {
                                rtrCompleted++;
                        } else {
                                rtrFailed++;
                        }
                        updatedAt = Instant.now();
                }

                private synchronized void completeRte(boolean success) {
                        rteStarted = true;
                        if (success) {
                                rteCompleted++;
                        } else {
                                rteFailed++;
                        }
                        updatedAt = Instant.now();
                }

                private synchronized void beginMainframe(int transferTotal) {
                        mainframeStarted = true;
                        mainframeTotal = transferTotal;
                        updatedAt = Instant.now();
                }

                private synchronized void completeMainframe(boolean success) {
                        if (success) {
                                mainframeCompleted++;
                        } else {
                                mainframeFailed++;
                        }
                        updatedAt = Instant.now();
                }

                private synchronized void finish() {
                        complete = true;
                        updatedAt = Instant.now();
                }

                private synchronized void finishWithFailure() {
                        rtrFailed += Math.max(0, groupTotal - rtrCompleted - rtrFailed - rtrSkipped);
                        if (rteEnabled) {
                                rteStarted = true;
                                rteFailed += Math.max(0, groupTotal - rteCompleted - rteFailed - rteSkipped);
                        }
                        if (mainframeStarted) {
                                mainframeFailed += Math.max(
                                                0, mainframeTotal - mainframeCompleted - mainframeFailed);
                        }
                        complete = true;
                        updatedAt = Instant.now();
                }

                private synchronized boolean belongsTo(String username) {
                        return owner.equals(username);
                }

                private synchronized boolean updatedBefore(Instant instant) {
                        return updatedAt.isBefore(instant);
                }

                private synchronized UploadProgressResponse snapshot() {
                        UploadProgressResponse.Stage rte = rteEnabled
                                        ? stage(rteStarted, rteCompleted, rteFailed, rteSkipped, groupTotal)
                                        : new UploadProgressResponse.Stage("SKIPPED", 0, 0);
                        return new UploadProgressResponse(
                                        complete,
                                        stage(rtrStarted, rtrCompleted, rtrFailed, rtrSkipped, groupTotal),
                                        rte,
                                        stage(mainframeStarted, mainframeCompleted,
                                                        mainframeFailed, 0, mainframeTotal));
                }

                private UploadProgressResponse.Stage stage(
                                boolean started,
                                int completed,
                                int failed,
                                int skipped,
                                int total) {
                        String status;
                        int processed = completed + failed + skipped;
                        if (total == 0) {
                                status = started ? "SKIPPED" : "PENDING";
                        } else if (processed < total) {
                                status = started ? "IN_PROGRESS" : "PENDING";
                        } else if (failed == 0 && completed == 0) {
                                status = "SKIPPED";
                        } else if (failed == 0) {
                                status = "SUCCESS";
                        } else if (completed == 0 && skipped == 0) {
                                status = "FAILED";
                        } else {
                                status = "PARTIAL";
                        }
                        return new UploadProgressResponse.Stage(
                                        status, processed, total);
                }
        }

        public List<UploadPreflightResponse> preflight(UploadRequest request) {
                return evaluatePreflight(request);
        }

        @Transactional(transactionManager = "sqlServerTransactionManager", rollbackFor = Exception.class)
        public List<UploadPreflightResponse> preflight(
                        UploadRequest request,
                        String uploadedBy,
                        String userRole) {
                List<UploadPreflightResponse> previews = evaluatePreflight(request);
                if (previews.stream().anyMatch(preview -> !preview.valid())) {
                        persistFailedPreflightBatch(previews, uploadedBy, userRole);
                }
                return previews;
        }

        private List<UploadPreflightResponse> evaluatePreflight(UploadRequest request) {
                if (request == null || request.selections() == null || request.selections().isEmpty()) {
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                                        "Select at least one billing group to validate.");
                }

                LinkedHashSet<UploadSelection> selections = new LinkedHashSet<>(request.selections());
                List<UploadPreflightResponse> previews = new ArrayList<>();

                for (UploadSelection selection : selections) {
                        validateSelection(selection);
                        String databaseName = selection.databaseName().trim();
                        String routeGroupId = selection.routeGroupId().trim();
                        boolean shuttle = routeGroupId.toUpperCase(Locale.ROOT).endsWith("S");

                        if (groupExistsInUploadedTable(databaseName, routeGroupId)) {
                                previews.add(new UploadPreflightResponse(
                                                databaseName, routeGroupId, 0, false, shuttle,
                                                List.of("This billing group has already been uploaded."), List.of(),
                                                List.of()));
                                continue;
                        }

                        List<RouteRecord> routes = findRoutes(databaseName, routeGroupId);
                        if (routes.isEmpty()) {
                                previews.add(new UploadPreflightResponse(
                                                databaseName, routeGroupId, 0, false, shuttle,
                                                List.of("No eligible route records were found for this billing group."),
                                                List.of(), List.of()));
                                continue;
                        }

                        List<RouteCheck> checks = validateRoutes(databaseName, routeGroupId, routes);
                        boolean valid = checks.stream().allMatch(check -> check.reasons().isEmpty());
                        String triggeringRoute = checks.stream()
                                        .filter(check -> !check.reasons().isEmpty())
                                        .map(check -> check.route().routeId())
                                        .filter(java.util.Objects::nonNull)
                                        .findFirst()
                                        .orElse(null);
                        List<UploadRecordResult> routeResults = checks.stream().map(check -> {
                                List<String> reasons = check.reasons();
                                if (!valid && reasons.isEmpty()) {
                                        reasons = List.of("Group rejected because route " + triggeringRoute
                                                        + " failed validation.");
                                }
                                return new UploadRecordResult(
                                                databaseName,
                                                valid ? withWaveSuffix(routeGroupId) : routeGroupId,
                                                check.route().routeId(),
                                                check.route().dispatchDate(),
                                                valid ? "READY" : "FAILED",
                                                reasons,
                                                shuttle);
                        }).toList();

                        previews.add(new UploadPreflightResponse(
                                        databaseName, routeGroupId, routes.size(), valid, shuttle,
                                        valid ? List.of()
                                                        : List.of(
                                                                        "Group rejected because one or more routes failed validation."),
                                        routeResults,
                                        checks.stream().map(check -> routeValidation(routeGroupId, check)).toList()));
                }

                return List.copyOf(previews);
        }

        private void persistFailedPreflightBatch(
                        List<UploadPreflightResponse> previews,
                        String uploadedBy,
                        String userRole) {
                UUID batchId = UUID.randomUUID();
                int failedCount = previews.stream()
                                .filter(preview -> !preview.valid())
                                .mapToInt(preview -> Math.max(1, preview.routes().size()))
                                .sum();

                int insertedBatch = sqlServerJdbcTemplate.update("""
                                INSERT INTO [TRUpload].[dbo].[UploadBatch]
                                    (UploadBatchId, UploadedBy, UserRole, Status, RequestedCount,
                                     CompletedAt, UploadedCount, FailedCount, WarningCount)
                                VALUES (?, ?, ?, 'FAILED', ?, SYSUTCDATETIME(), 0, ?, 0)
                                """,
                                batchId, uploadedBy, userRole, previews.size(), failedCount);
                if (insertedBatch != 1) {
                        throw new IllegalStateException(
                                        "Could not record the failed validation batch.");
                }

                for (UploadPreflightResponse preview : previews) {
                        boolean failed = !preview.valid();
                        int groupFailedCount = failed
                                        ? preview.routes().isEmpty() ? 0 : preview.routes().size()
                                        : 0;
                        String status = failed ? "FAILED" : "SKIPPED";
                        String summary = failed
                                        ? String.join(" ", preview.groupReasons())
                                        : "Skipped because another selected group failed preflight; no files were generated.";
                        if (summary.isBlank()) {
                                summary = "One or more routes failed preflight validation.";
                        }

                        Long groupResultId = sqlServerJdbcTemplate.queryForObject("""
                                        INSERT INTO [TRUpload].[dbo].[UploadGroupResult]
                                            (UploadBatchId, DatabaseName, RouteGroupId, Status,
                                             CompletedAt, RouteCount, UploadedRouteCount,
                                             FailedRouteCount, SummaryMessage)
                                        OUTPUT INSERTED.UploadGroupResultId
                                        VALUES (?, ?, ?, ?, SYSUTCDATETIME(), ?, 0, ?, ?)
                                        """,
                                        Long.class,
                                        batchId,
                                        preview.databaseName(),
                                        preview.routeGroupId(),
                                        status,
                                        preview.routeCount(),
                                        groupFailedCount,
                                        summary);
                        if (groupResultId == null) {
                                throw new IllegalStateException(
                                                "Could not record a route-group validation result.");
                        }

                        if (failed) {
                                persistPreflightGroupFailures(preview, groupResultId, uploadedBy);
                        }
                }
        }

        private void persistPreflightGroupFailures(
                        UploadPreflightResponse preview,
                        long groupResultId,
                        String uploadedBy) {
                if (preview.routes().isEmpty()) {
                        String reason = preview.groupReasons().isEmpty()
                                        ? "Billing group failed preflight validation."
                                        : String.join("; ", preview.groupReasons());
                        boolean duplicate = reason.contains("already been uploaded");
                        saveFailure(
                                        preview.databaseName(),
                                        preview.routeGroupId(),
                                        null,
                                        null,
                                        reason,
                                        uploadedBy,
                                        groupResultId,
                                        null,
                                        duplicate,
                                        false,
                                        false,
                                        preview.shuttle());
                        return;
                }

                for (UploadRecordResult route : preview.routes()) {
                        UploadPreflightResponse.RouteValidation validation = preview.routeValidations().stream()
                                        .filter(item -> java.util.Objects.equals(item.routeId(), route.routeId())
                                                        && java.util.Objects.equals(
                                                                        item.dispatchDate(), route.dispatchDate()))
                                        .findFirst()
                                        .orElse(null);
                        List<String> reasons = route.reasons().isEmpty()
                                        ? preview.groupReasons()
                                        : route.reasons();
                        String reason = reasons.isEmpty()
                                        ? "Billing group failed preflight validation."
                                        : String.join("; ", reasons);
                        boolean weekdayValid = validation == null
                                        || validation.checks().stream()
                                                        .filter(check -> check.name().toLowerCase(Locale.ROOT)
                                                                        .contains("weekday"))
                                                        .allMatch(UploadPreflightResponse.Check::passed);
                        boolean duplicate = validation != null
                                        && validation.checks().stream()
                                                        .anyMatch(check -> check.name().equals(
                                                                        "No existing route duplicate")
                                                                        && !check.passed());
                        boolean pastDate = route.dispatchDate() != null
                                        && route.dispatchDate().isBefore(LocalDate.now());
                        boolean dateGapWarning = isDateGapWarning(
                                        new RouteRecord(route.routeId(), route.dispatchDate()),
                                        preview.routeGroupId());

                        saveFailure(
                                        preview.databaseName(),
                                        preview.routeGroupId(),
                                        route.routeId(),
                                        route.dispatchDate(),
                                        reason,
                                        uploadedBy,
                                        groupResultId,
                                        weekdayValid,
                                        duplicate,
                                        pastDate,
                                        dateGapWarning,
                                        preview.shuttle());
                }
        }

        private UploadPreflightResponse.RouteValidation routeValidation(
                        String routeGroupId,
                        RouteCheck check) {
                RouteRecord route = check.route();
                String routeId = route.routeId() == null ? "" : route.routeId().trim();
                boolean weekdayDigitValid = !routeId.isEmpty()
                                && routeId.charAt(0) >= '1' && routeId.charAt(0) <= '7';
                boolean dispatchDatePresent = route.dispatchDate() != null;
                boolean weekdayMatches = weekdayDigitValid && dispatchDatePresent
                                && routeId.charAt(0) - '0' == route.dispatchDate().getDayOfWeek().getValue();
                LocalDate referenceDate = route.dispatchDate() == null ? LocalDate.now() : route.dispatchDate();
                LocalDate groupDate = nearestGroupDate(routeGroupId, referenceDate);
                boolean groupDateValid = groupDate != null;
                boolean dispatchNotBeforeGroupDate = groupDateValid && dispatchDatePresent
                                && !route.dispatchDate().isBefore(groupDate);
                boolean dispatchWithinWindow = dispatchNotBeforeGroupDate
                                && ChronoUnit.DAYS.between(groupDate, route.dispatchDate()) <= 3;
                boolean noDuplicate = !check.duplicate();

                List<UploadPreflightResponse.Check> validationChecks = new ArrayList<>(List.of(
                                                new UploadPreflightResponse.Check("Route ID weekday digit",
                                                                weekdayDigitValid,
                                                                weekdayDigitValid ? "Route ID begins with 1-7."
                                                                                : "Route ID must begin with a weekday digit from 1 to 7."),
                                                new UploadPreflightResponse.Check("Dispatch date present",
                                                                dispatchDatePresent,
                                                                dispatchDatePresent ? "Dispatch date is available."
                                                                                : "DispatchDateTime is missing."),
                                                new UploadPreflightResponse.Check("Weekday matches dispatch date",
                                                                weekdayMatches,
                                                                weekdayMatches ? "Route weekday digit matches the dispatch date."
                                                                                : "Route weekday digit does not match the dispatch date."),
                                                new UploadPreflightResponse.Check("Route-group MMDD date",
                                                                groupDateValid,
                                                                groupDateValid ? "RouteGroupId begins with a valid MMDD date."
                                                                                : "RouteGroupId must begin with a valid MMDD date."),
                                                new UploadPreflightResponse.Check("Dispatch date is not before MMDD",
                                                                dispatchNotBeforeGroupDate,
                                                                dispatchNotBeforeGroupDate
                                                                                ? "Dispatch date is on or after the group date."
                                                                                : "Dispatch date is before the group date or cannot be checked."),
                                                new UploadPreflightResponse.Check("Dispatch date within 3 days",
                                                                dispatchWithinWindow,
                                                                dispatchWithinWindow
                                                                                ? "Dispatch date is within the allowed 3-day window."
                                                                                : "Dispatch date is more than 3 days after the group date or cannot be checked."),
                                                new UploadPreflightResponse.Check("No existing route duplicate",
                                                                noDuplicate,
                                                                noDuplicate ? "Route/date has not been uploaded already."
                                                                                : "This RouteId, RouteGroupId, and dispatch date already exist.")));

                if (routeGroupId.toUpperCase(Locale.ROOT).endsWith("S")) {
                        String shuttleCommentFailure = check.shuttleCommentFailure();
                        validationChecks.add(new UploadPreflightResponse.Check(
                                        "Shuttle route CommentField",
                                        shuttleCommentFailure == null,
                                        shuttleCommentFailure == null
                                                        ? "CommentField matches the configured warehouse code."
                                                        : shuttleCommentFailure));
                }

                return new UploadPreflightResponse.RouteValidation(
                                route.routeId(), route.dispatchDate(), List.copyOf(validationChecks));
        }

        private List<RouteCheck> validateRoutes(
                        String databaseName,
                        String routeGroupId,
                        List<RouteRecord> routes) {
                List<RouteCheck> checks = new ArrayList<>();
                for (RouteRecord route : routes) {
                        List<String> reasons = new ArrayList<>(validateRoute(route, routeGroupId));
                        String shuttleCommentFailure = validateShuttleComment(databaseName, route, routeGroupId);
                        if (shuttleCommentFailure != null) {
                                reasons.add(shuttleCommentFailure);
                        }
                        boolean duplicate = route.dispatchDate() != null
                                        && route.routeId() != null
                                        && existsInUploadedTable(new BillingDuplicateKey(
                                                        databaseName, route.routeId(), routeGroupId,
                                                        route.dispatchDate()));
                        if (duplicate) {
                                reasons.add("This RouteId, RouteGroupId, and dispatch date have already been uploaded.");
                        }
                        checks.add(new RouteCheck(route, List.copyOf(reasons), duplicate,
                                        isDateGapWarning(route, routeGroupId), shuttleCommentFailure));
                }
                return checks;
        }

        public List<FailedUploadRecord> findRecentFailures() {
                return findRecentFailures(null, true);
        }

        public List<FailedUploadRecord> findRecentFailures(String username, boolean admin) {
                return sqlServerJdbcTemplate.query("""
                                SELECT TOP (1000)
                                    UploadFailedBillingId, DatabaseName, RouteGroupId, RouteId,
                                    DispatchDate, FailureReason, AttemptedAt, AttemptedBy
                                FROM [TRUpload].[dbo].[UploadFailedBilling]
                                                                WHERE (? = 1 OR AttemptedBy = ?)
                                ORDER BY AttemptedAt DESC, UploadFailedBillingId DESC
                                                                """, (rs, rowNum) -> {
                        java.sql.Date dispatchDate = rs.getDate("DispatchDate");
                        Timestamp attemptedAt = rs.getTimestamp("AttemptedAt");
                        return new FailedUploadRecord(
                                        rs.getLong("UploadFailedBillingId"),
                                        rs.getString("DatabaseName"),
                                        rs.getString("RouteGroupId"),
                                        rs.getString("RouteId"),
                                        dispatchDate == null ? null : dispatchDate.toLocalDate(),
                                        userFacingFailureReason(rs.getString("FailureReason")),
                                        attemptedAt == null ? null : attemptedAt.toLocalDateTime(),
                                        rs.getString("AttemptedBy"));
                }, admin ? 1 : 0, username);
        }

        private String userFacingFailureReason(String reason) {
                if (reason == null || reason.isBlank()) {
                        return "Upload failed. Please contact support.";
                }

                String normalized = reason.stripLeading().toLowerCase(Locale.ROOT);
                if (normalized.startsWith("mainframe ftp transfer failed:")
                                || normalized.contains("illegal characters in path")) {
                        return "Mainframe file transfer failed. Please contact support.";
                }
                if (normalized.startsWith("rtr generation failed:")) {
                        return "RTR file generation failed. Please contact support.";
                }
                if (normalized.startsWith("rte generation failed:")) {
                        return "RTE file generation failed. Please contact support.";
                }
                if (normalized.startsWith("mainframe rtr generation failed:")) {
                        return "Mainframe file generation failed. Please contact support.";
                }
                return reason;
        }

        public List<SuccessfulUploadRecord> findRecentSuccessfulUploads() {
                return findRecentSuccessfulUploads(null, true);
        }

        public List<SuccessfulUploadRecord> findRecentSuccessfulUploads(String username, boolean admin) {
                return sqlServerJdbcTemplate.query("""
                                SELECT TOP (1000)
                                    UploadedBillingId, DatabaseName, RouteGroupId, RouteId,
                                    DispatchDate, UploadedAt, UploadedBy, Warnings
                                FROM [TRUpload].[dbo].[UploadedBilling]
                                WHERE (? = 1 OR UploadedBy = ?)
                                ORDER BY UploadedAt DESC, UploadedBillingId DESC
                                """, (rs, rowNum) -> {
                        java.sql.Date dispatchDate = rs.getDate("DispatchDate");
                        Timestamp uploadedAt = rs.getTimestamp("UploadedAt");
                        return new SuccessfulUploadRecord(
                                        rs.getLong("UploadedBillingId"),
                                        rs.getString("DatabaseName"),
                                        rs.getString("RouteGroupId"),
                                        rs.getString("RouteId"),
                                        dispatchDate == null ? null : dispatchDate.toLocalDate(),
                                        uploadedAt == null ? null : uploadedAt.toLocalDateTime(),
                                        rs.getString("UploadedBy"),
                                        rs.getString("Warnings"));
                }, admin ? 1 : 0, username);
        }

        private List<RouteRecord> findRoutes(String databaseName, String routeGroupId) {
                String query = String.format("""
                                SELECT
                                    r.ID AS RouteID,
                                    r.GroupID AS RouteGroupID,
                                    r.CommentField AS CommentField,
                                    CAST(CAST(r.DispatchDateTime AS FLOAT) AS DATETIME) AS DispatchDateTime
                                FROM [%s].[dbo].[Route] r
                                WHERE r.GroupID = ?
                                  AND r.GroupID IS NOT NULL
                                  AND LOWER(RTRIM(r.GroupID)) NOT LIKE '%%wave'
                                  AND r.GroupID LIKE '[0-9][0-9][0-9][0-9][A-Za-z][0-9][0-9]%%'
                                ORDER BY r.ID, r.DispatchDateTime
                                """, databaseName);

                return sqlServerJdbcTemplate.query(query, (rs, rowNum) -> {
                        Timestamp dispatchTimestamp = rs.getTimestamp("DispatchDateTime");
                        LocalDate dispatchDate = dispatchTimestamp == null
                                        ? null
                                        : dispatchTimestamp.toLocalDateTime().toLocalDate();
                        return new RouteRecord(rs.getString("RouteID"), dispatchDate, rs.getString("CommentField"));
                }, routeGroupId);
        }

        private List<String> validateRoute(RouteRecord route, String routeGroupId) {
                return routeValidator.validate(route.routeId(), route.dispatchDate(), routeGroupId);
        }

        private String validateShuttleComment(
                        String databaseName,
                        RouteRecord route,
                        String routeGroupId) {
                if (routeGroupId == null || !routeGroupId.toUpperCase(Locale.ROOT).endsWith("S")) {
                        return null;
                }

                List<String> codes = sqlServerJdbcTemplate.query("""
                                SELECT LTRIM(RTRIM(UploadCode)) AS UploadCode
                                FROM [TRUpload].[dbo].[Warehouses]
                                WHERE LTRIM(RTRIM([database])) = ?
                                  AND NULLIF(LTRIM(RTRIM(UploadCode)), '') IS NOT NULL
                                """, (rs, rowNum) -> rs.getString("UploadCode"), databaseName);
                String expectedComment = codes.isEmpty() ? null : "SHUTTLE TO " + codes.get(0);
                String actualComment = route.comment() == null ? "" : route.comment().trim();
                if (expectedComment == null || !expectedComment.equals(actualComment)) {
                        return "CommentField for a shuttle route must be exactly: "
                                        + (expectedComment == null
                                                        ? "SHUTTLE TO <warehouse code>"
                                                        : expectedComment)
                                        + ".";
                }
                return null;
        }

        private LocalDate nearestGroupDate(String routeGroupId, LocalDate dispatchDate) {
                return routeValidator.nearestGroupDate(routeGroupId, dispatchDate);
        }

        private int recordGenerationFailure(
                        String databaseName,
                        String routeGroupId,
                        String uploadedBy,
                        long groupResultId,
                        boolean shuttle,
                        int routeCount,
                        List<RouteCheck> checks,
                        List<UploadRecordResult> results,
                        String reason) {
                int groupFailedCount = 0;
                for (RouteCheck check : checks) {
                        RouteRecord route = check.route();
                        boolean weekdayValid = !check.reasons().stream()
                                        .anyMatch(validationReason -> validationReason.contains("weekday")
                                                        || validationReason.contains("weekday digit"));
                        boolean pastDate = route.dispatchDate() != null
                                        && route.dispatchDate().isBefore(LocalDate.now());
                        saveFailure(
                                        databaseName, routeGroupId,
                                        route.routeId(), route.dispatchDate(),
                                        reason, uploadedBy, groupResultId,
                                        weekdayValid, check.duplicate(), pastDate,
                                        check.dateGapWarning(), shuttle);
                        results.add(new UploadRecordResult(
                                        databaseName, routeGroupId,
                                        route.routeId(), route.dispatchDate(),
                                        "FAILED", List.of(reason), shuttle));
                        groupFailedCount++;
                }
                sqlServerJdbcTemplate.update("""
                                UPDATE [TRUpload].[dbo].[UploadGroupResult]
                                SET Status = 'FAILED',
                                    CompletedAt = SYSUTCDATETIME(),
                                    RouteCount = ?,
                                    UploadedRouteCount = 0,
                                    FailedRouteCount = ?,
                                    SummaryMessage = ?
                                WHERE UploadGroupResultId = ?
                                """,
                                routeCount, groupFailedCount, reason, groupResultId);
                return groupFailedCount;
        }

        private void completeMainframeUpload(MainframeSuccessContext context) {
                if (!SAFE_DATABASE_NAME.matcher(context.databaseName()).matches()) {
                        throw new IllegalArgumentException("Invalid source database name.");
                }

                String wavedRouteGroupId = withWaveSuffix(context.routeGroupId());
                boolean warningCount = false;

                for (RouteCheck check : context.checks()) {
                        RouteRecord route = check.route();
                        List<String> warnings = new ArrayList<>();

                        if (context.shuttle()) {
                                warnings.add("Shuttle delivery (warehouse destination).");
                        }
                        if (check.dateGapWarning()) {
                                warnings.add(
                                                "Dispatch date is more than 3 days after "
                                                                + "the MMDD date in RouteGroupId.");
                                warningCount = true;
                        }

                        boolean weekdayValid = !check.reasons().stream()
                                        .anyMatch(reason -> reason.contains("weekday")
                                                        || reason.contains("weekday digit"));
                        boolean pastDate = route.dispatchDate() != null
                                        && route.dispatchDate().isBefore(LocalDate.now());

                        sqlServerJdbcTemplate.update("""
                                        INSERT INTO [TRUpload].[dbo].[UploadedBilling]
                                            (UploadGroupResultId, DatabaseName, RouteId,
                                             RouteGroupId, DispatchDate, UploadedBy,
                                             IsWeekdayValid, IsDuplicate, IsPastDate,
                                             IsDateGapWarning, IsShuttle, Warnings)
                                        VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?)
                                        """,
                                        context.groupResultId(),
                                        context.databaseName(),
                                        route.routeId(),
                                        wavedRouteGroupId,
                                        route.dispatchDate(),
                                        context.uploadedBy(),
                                        weekdayValid,
                                        pastDate,
                                        check.dateGapWarning(),
                                        context.shuttle(),
                                        warnings.isEmpty() ? null : String.join(" ", warnings));
                }

                String routeSql = String.format("""
                                UPDATE [%s].[dbo].[Route]
                                SET GroupID = CONCAT(RTRIM(GroupID), 'wave')
                                WHERE RTRIM(GroupID) = ?
                                  AND LOWER(RTRIM(GroupID)) NOT LIKE '%%wave'
                                """, context.databaseName());
                sqlServerJdbcTemplate.update(routeSql, context.routeGroupId());

                String routeActivitySql = String.format("""
                                UPDATE [%s].[dbo].[RouteActivity]
                                SET RouteGroupID = CONCAT(RTRIM(RouteGroupID), 'wave')
                                WHERE RTRIM(RouteGroupID) = ?
                                  AND LOWER(RTRIM(RouteGroupID)) NOT LIKE '%%wave';
                                """, context.databaseName());
                sqlServerJdbcTemplate.update(routeActivitySql, context.routeGroupId());

                Integer hasRouteActivityGroupId = sqlServerJdbcTemplate.queryForObject(
                                "SELECT CASE WHEN COL_LENGTH(?, N'GroupID') IS NOT NULL THEN 1 ELSE 0 END",
                                Integer.class,
                                "[" + context.databaseName() + "].[dbo].[RouteActivity]");
                if (Integer.valueOf(1).equals(hasRouteActivityGroupId)) {
                        String routeActivityGroupIdSql = String.format("""
                                        UPDATE [%s].[dbo].[RouteActivity]
                                        SET GroupID = CONCAT(RTRIM(GroupID), 'wave')
                                        WHERE RTRIM(GroupID) = ?
                                          AND LOWER(RTRIM(GroupID)) NOT LIKE '%%wave';
                                        """, context.databaseName());
                        sqlServerJdbcTemplate.update(routeActivityGroupIdSql, context.routeGroupId());
                }

                String scheduledOrderSql = String.format("""
                                UPDATE [%s].[dbo].[ScheduledOrder]
                                SET RouteGroupID = CONCAT(RTRIM(RouteGroupID), 'wave')
                                WHERE RTRIM(RouteGroupID) = ?
                                  AND LOWER(RTRIM(RouteGroupID)) NOT LIKE '%%wave'
                                """, context.databaseName());
                sqlServerJdbcTemplate.update(scheduledOrderSql, context.routeGroupId());

                String groupStatus = MAINFRAME_TRANSFER_SUCCESS_STATUS;
                String summaryMessage = warningCount
                                ? "File Transfered To Mainframe; routes uploaded with warnings."
                                : MAINFRAME_TRANSFER_SUCCESS_STATUS;

                sqlServerJdbcTemplate.update("""
                                UPDATE [TRUpload].[dbo].[UploadGroupResult]
                                SET RouteGroupId = ?,
                                    Status = ?,
                                    CompletedAt = SYSUTCDATETIME(),
                                    RouteCount = ?,
                                    UploadedRouteCount = ?,
                                    FailedRouteCount = 0,
                                    SummaryMessage = ?
                                WHERE UploadGroupResultId = ?
                                """,
                                wavedRouteGroupId,
                                groupStatus,
                                context.checks().size(),
                                context.checks().size(),
                                summaryMessage,
                                context.groupResultId());
        }

        private int recordMainframeTransferFailure(
                        MainframeSuccessContext context,
                        String failureReason,
                        List<UploadRecordResult> results) {
                if (!SAFE_DATABASE_NAME.matcher(context.databaseName()).matches()) {
                        throw new IllegalArgumentException("Invalid source database name.");
                }

                for (RouteCheck check : context.checks()) {
                        RouteRecord route = check.route();
                        boolean weekdayValid = !check.reasons().stream()
                                        .anyMatch(reason -> reason.contains("weekday")
                                                        || reason.contains("weekday digit"));
                        boolean pastDate = route.dispatchDate() != null
                                        && route.dispatchDate().isBefore(LocalDate.now());

                        saveFailure(
                                        context.databaseName(),
                                        context.routeGroupId(),
                                        route.routeId(),
                                        route.dispatchDate(),
                                        failureReason,
                                        context.uploadedBy(),
                                        context.groupResultId(),
                                        weekdayValid,
                                        check.duplicate(),
                                        pastDate,
                                        check.dateGapWarning(),
                                        context.shuttle());
                }

                sqlServerJdbcTemplate.update("""
                                UPDATE [TRUpload].[dbo].[UploadGroupResult]
                                SET Status = ?,
                                    CompletedAt = SYSUTCDATETIME(),
                                    RouteCount = ?,
                                    UploadedRouteCount = 0,
                                    FailedRouteCount = ?,
                                    SummaryMessage = ?
                                WHERE UploadGroupResultId = ?
                                """,
                                MAINFRAME_TRANSFER_FAILURE_STATUS,
                                context.checks().size(),
                                context.checks().size(),
                                failureReason,
                                context.groupResultId());

                updateMainframeResults(
                                results,
                                context,
                                "FAILED",
                                failureReason,
                                false);
                return context.checks().size();
        }

        private void updateMainframeResults(
                        List<UploadRecordResult> results,
                        MainframeSuccessContext context,
                        String status,
                        String reason,
                        boolean markRouteGroupUploaded) {
                String outputRouteGroupId = markRouteGroupUploaded
                                ? withWaveSuffix(context.routeGroupId())
                                : context.routeGroupId();

                for (int index = 0; index < results.size(); index++) {
                        UploadRecordResult result = results.get(index);
                        if (!result.databaseName().equalsIgnoreCase(context.databaseName())
                                        || !result.routeGroupId().replaceFirst("(?i)wave$", "")
                                                        .equalsIgnoreCase(context.routeGroupId())
                                        || context.checks().stream()
                                                        .noneMatch(check -> check.route().routeId()
                                                                        .equalsIgnoreCase(result.routeId()))) {
                                continue;
                        }

                        List<String> reasons = reason == null || reason.isBlank()
                                        ? result.reasons()
                                        : List.of(reason);
                        results.set(index, new UploadRecordResult(
                                        result.databaseName(),
                                        outputRouteGroupId,
                                        result.routeId(),
                                        result.dispatchDate(),
                                        status,
                                        reasons,
                                        result.shuttle()));
                }
        }

        private String withWaveSuffix(String routeGroupId) {
                return routeGroupId.toLowerCase(Locale.ROOT).endsWith("wave")
                                ? routeGroupId
                                : routeGroupId + "wave";
        }

        private boolean groupExistsInUploadedTable(String databaseName, String routeGroupId) {
                String baseRouteGroupId = routeGroupId.replaceFirst("(?i)wave$", "");
                Integer exists = sqlServerJdbcTemplate.queryForObject(
                                """
                                                SELECT CASE WHEN EXISTS (
                                                    SELECT 1
                                                    FROM [TRUpload].[dbo].[UploadedBilling]
                                                    WHERE DatabaseName = ?
                                                      AND LOWER(RTRIM(RouteGroupId)) IN (LOWER(?), LOWER(?))
                                                ) THEN 1 ELSE 0 END
                                                """,
                                Integer.class,
                                databaseName, baseRouteGroupId, baseRouteGroupId + "wave");
                return Integer.valueOf(1).equals(exists);
        }

        private boolean existsInUploadedTable(BillingDuplicateKey duplicateKey) {
                Integer count = sqlServerJdbcTemplate.queryForObject(
                                """
                                                SELECT COUNT(*)
                                                FROM [TRUpload].[dbo].[UploadedBilling]
                                                                                                WHERE DatabaseName = ?
                                                                                                        AND RouteId = ?
                                                                                                        AND (RTRIM(RouteGroupId) = ?
                                                                                                                         OR LOWER(RTRIM(RouteGroupId)) = LOWER(CONCAT(?, 'wave')))
                                                                                                        AND DispatchDate = ?
                                                                """,
                                Integer.class,
                                duplicateKey.databaseName(), duplicateKey.routeId(),
                                duplicateKey.routeGroupId(), duplicateKey.routeGroupId(), duplicateKey.dispatchDate());
                return count != null && count > 0;
        }

        private void saveFailure(
                        String databaseName,
                        String routeGroupId,
                        String routeId,
                        LocalDate dispatchDate,
                        String reason,
                        String attemptedBy,
                        long groupResultId,
                        Boolean weekdayValid,
                        boolean duplicate,
                        boolean pastDate,
                        boolean dateGapWarning,
                        boolean shuttle) {

                sqlServerJdbcTemplate.update("""
                                INSERT INTO [TRUpload].[dbo].[UploadFailedBilling]
                                    (UploadGroupResultId, DatabaseName, RouteId,
                                    RouteGroupId, DispatchDate, FailureReason,
                                    AttemptedBy, IsWeekdayValid, IsDuplicate,
                                    IsPastDate, IsDateGapWarning, IsShuttle)
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                                """,
                                groupResultId,
                                databaseName,
                                routeId,
                                routeGroupId,
                                dispatchDate,
                                reason,
                                attemptedBy,
                                weekdayValid,
                                duplicate,
                                pastDate,
                                dateGapWarning,
                                shuttle);
        }

        private void validateSelection(UploadSelection selection) {
                if (selection == null || selection.databaseName() == null || selection.routeGroupId() == null
                                || !SAFE_DATABASE_NAME.matcher(selection.databaseName().trim()).matches()
                                || selection.routeGroupId().isBlank()) {
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                                        "A selected database or billing group is invalid.");
                }
        }

        private boolean isDateGapWarning(
                        RouteRecord route,
                        String routeGroupId) {

                if (route.dispatchDate() == null) {
                        return false;
                }

                LocalDate groupDate = nearestGroupDate(routeGroupId, route.dispatchDate());

                return groupDate != null
                                && ChronoUnit.DAYS.between(
                                                groupDate, route.dispatchDate()) > 3;
        }

        record RouteRecord(String routeId, LocalDate dispatchDate, String comment) {
                RouteRecord(String routeId, LocalDate dispatchDate) {
                        this(routeId, dispatchDate, null);
                }
        }

        record BillingDuplicateKey(
                        String databaseName,
                        String routeId,
                        String routeGroupId,
                        LocalDate dispatchDate) {
        }

        private record RouteCheck(
                        RouteRecord route,
                        List<String> reasons,
                        boolean duplicate,
                        boolean dateGapWarning,
                        String shuttleCommentFailure) {
        }

        private record MainframeSuccessContext(
                        String databaseName,
                        String routeGroupId,
                        long groupResultId,
                        String uploadedBy,
                        boolean shuttle,
                        List<RouteCheck> checks) {
        }
}
