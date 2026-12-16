package com.trupload.service.upload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import org.mockito.ArgumentMatchers;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.web.server.ResponseStatusException;

import com.trupload.api.upload.UploadRequest;
import com.trupload.api.upload.UploadSelection;
import com.trupload.api.upload.FailedUploadRecord;
import com.trupload.api.database.DatabaseInstanceResponse;
import com.trupload.api.database.OrderFacilityResponse;
import com.trupload.api.database.RouteGroupResponse;
import com.trupload.service.database.DatabaseInstanceService;
import com.trupload.service.RTR.RtRGenerationService;

@ExtendWith(MockitoExtension.class)
class BillingUploadServiceTest {

        @Mock
        private JdbcTemplate jdbcTemplate;

        @Mock
        private RtRGenerationService rtrGenerationService;

        @Mock
        private DatabaseInstanceService databaseInstanceService;

        private BillingUploadService service;

        @BeforeEach
        void setUp() {
                service = new BillingUploadService(jdbcTemplate, databaseInstanceService, rtrGenerationService);
                lenient().when(jdbcTemplate.queryForObject(
                                contains("SELECT CASE WHEN EXISTS"), eq(Integer.class),
                                any(), any(), any()))
                                .thenReturn(0);
                lenient().when(jdbcTemplate.update(
                                contains("UPDATE [TRUpload].[dbo].[UploadBatch]"),
                                any(), any(), any(), any(), any()))
                                .thenReturn(1);
                lenient().when(databaseInstanceService.findRoutes("CSTRAB"))
                                .thenReturn(new DatabaseInstanceResponse(
                                                "CSTRAB",
                                                List.of(
                                                                routeGroup("0101T01"),
                                                                routeGroup("0102T01")),
                                                Instant.now()));
                lenient().when(rtrGenerationService.generateMainframeRtrFile(
                                anyList(), eq("WL"), eq("P")))
                                .thenReturn("D:\\RTE\\P.CS.WH.WVTRKWL.UPLOAD.rtr");
        }

        private RouteGroupResponse routeGroup(String routeGroupId) {
                return new RouteGroupResponse(
                                routeGroupId,
                                null,
                                1,
                                1,
                                1,
                                null,
                                null,
                                null,
                                null,
                                List.of(),
                                List.of(new OrderFacilityResponse(
                                                "1",
                                                "WL",
                                                "WL",
                                                "Warehouse WL",
                                                "2",
                                                null,
                                                "Prod")),
                                List.of());
        }

        @Test
        void rejectsNullRequestAndEmptySelectionsBeforeDatabaseWrites() {
                assertThrows(ResponseStatusException.class, () -> service.upload(null, "user@example.com", "USER"));
                assertThrows(ResponseStatusException.class,
                                () -> service.upload(new UploadRequest(List.of()), "user@example.com", "USER"));
                verifyNoInteractions(jdbcTemplate, rtrGenerationService, databaseInstanceService);
        }

        @Test
        void preflightReportsMissingRoutesWithoutWritingUploadRecords() {
                doReturn(List.of()).when(jdbcTemplate).query(
                                anyString(),
                                ArgumentMatchers.<RowMapper<BillingUploadService.RouteRecord>>any(),
                                ArgumentMatchers.<Object[]>any());

                var response = service.preflight(request("CSTRAB", "0101T01"));

                assertEquals(1, response.size());
                assertEquals("CSTRAB", response.get(0).databaseName());
                assertEquals("0101T01", response.get(0).routeGroupId());
                assertEquals(0, response.get(0).routeCount());
                assertFalse(response.get(0).valid());
                assertTrue(response.get(0).groupReasons().get(0)
                                .contains("No eligible route records"));
                verify(jdbcTemplate, org.mockito.Mockito.never()).update(
                                anyString(), ArgumentMatchers.<Object[]>any());
                verifyNoInteractions(rtrGenerationService, databaseInstanceService);
        }

        @Test
        void preflightReportsShuttleCommentFailuresAsFailedChecks() {
                doAnswer(invocation -> {
                        String sql = invocation.getArgument(0);
                        if (sql.contains("[TRUpload].[dbo].[Warehouses]")) {
                                return List.of("WH");
                        }
                        return List.of(new BillingUploadService.RouteRecord(
                                        "437500",
                                        LocalDate.of(2025, 6, 12),
                                        "SHUTTLE TO WRONG"));
                }).when(jdbcTemplate).query(
                                anyString(),
                                ArgumentMatchers.<RowMapper<Object>>any(),
                                ArgumentMatchers.<Object[]>any());
                when(jdbcTemplate.queryForObject(
                                contains("SELECT COUNT(*)"),
                                eq(Integer.class),
                                any(), any(), any(), any(), any()))
                                .thenReturn(0);

                var response = service.preflight(request("CSTRAB", "0610T14S"));

                assertFalse(response.get(0).valid());
                var shuttleCheck = response.get(0).routeValidations().get(0).checks().stream()
                                .filter(check -> check.name().equals("Shuttle route CommentField"))
                                .findFirst()
                                .orElseThrow();
                assertFalse(shuttleCheck.passed());
                assertTrue(shuttleCheck.message().contains("SHUTTLE TO WH"));
        }

        @Test
        void persistsFailedPreflightBatchAndGroupRecordsWithoutGeneratingFiles() {
                doReturn(List.of()).when(jdbcTemplate).query(
                                anyString(),
                                ArgumentMatchers.<RowMapper<BillingUploadService.RouteRecord>>any(),
                                ArgumentMatchers.<Object[]>any());
                when(jdbcTemplate.update(
                                contains("INSERT INTO [TRUpload].[dbo].[UploadBatch]"),
                                any(), any(), any(), any(), any()))
                                .thenReturn(1);
                when(jdbcTemplate.queryForObject(
                                contains("OUTPUT INSERTED.UploadGroupResultId"),
                                eq(Long.class),
                                any(), any(), any(), any(), any(), any(), any()))
                                .thenReturn(902L);

                var response = service.preflight(
                                request("CSTRAB", "0101T01"),
                                "user@example.com",
                                "USER");

                assertEquals(false, response.get(0).valid());
                verify(jdbcTemplate).update(
                                contains("INSERT INTO [TRUpload].[dbo].[UploadBatch]"),
                                any(), eq("user@example.com"), eq("USER"), eq(1), eq(1));
                verify(jdbcTemplate).queryForObject(
                                contains("INSERT INTO [TRUpload].[dbo].[UploadGroupResult]"),
                                eq(Long.class), any(), eq("CSTRAB"), eq("0101T01"),
                                eq("FAILED"), eq(0), eq(0),
                                contains("No eligible route records"));
                verify(jdbcTemplate).update(
                                contains("INSERT INTO [TRUpload].[dbo].[UploadFailedBilling]"),
                                eq(902L), eq("CSTRAB"), ArgumentMatchers.isNull(), eq("0101T01"),
                                ArgumentMatchers.isNull(), contains("No eligible route records"),
                                eq("user@example.com"), ArgumentMatchers.isNull(),
                                eq(false), eq(false), eq(false), eq(false));
                verifyNoInteractions(rtrGenerationService, databaseInstanceService);
        }

        @Test
        void hidesLegacyTechnicalFtpDetailsFromFailedUploadHistory() throws Exception {
                doAnswer(invocation -> {
                        RowMapper<FailedUploadRecord> mapper = invocation.getArgument(1);
                        java.sql.ResultSet row = org.mockito.Mockito.mock(java.sql.ResultSet.class);
                        when(row.getString("DatabaseName")).thenReturn("CSTRAB");
                        when(row.getString("RouteGroupId")).thenReturn("0101T01");
                        when(row.getString("RouteId")).thenReturn("212345");
                        when(row.getString("FailureReason")).thenReturn(
                                        "Mainframe FTP transfer failed: Illegal characters in path.");
                        return List.of(mapper.mapRow(row, 0));
                }).when(jdbcTemplate).query(
                                anyString(),
                                ArgumentMatchers.<RowMapper<FailedUploadRecord>>any(),
                                any(),
                                any());

                var records = service.findRecentFailures("user@example.com", false);

                assertEquals(1, records.size());
                assertEquals(
                                "Mainframe file transfer failed. Please contact support.",
                                records.get(0).failureReason());
        }

        @Test
        void rejectsMissingUsernameAndUnsupportedRoleBeforeDatabaseWrites() {
                UploadRequest request = request("CSTRAB", "0101T01");

                assertThrows(ResponseStatusException.class, () -> service.upload(request, " ", "USER"));
                assertThrows(ResponseStatusException.class,
                                () -> service.upload(request, "user@example.com", "OPERATOR"));

                verifyNoInteractions(jdbcTemplate, rtrGenerationService, databaseInstanceService);
        }

        @Test
        void rejectsDatabaseNamesOutsideTheAllowedPattern() {
                UploadRequest request = request("master", "0101T01");

                assertThrows(ResponseStatusException.class, () -> service.upload(request, "user@example.com", "USER"));

                verifyNoInteractions(jdbcTemplate, rtrGenerationService, databaseInstanceService);
        }

        @Test
        void deduplicatesRepeatedIdenticalGroupSelectionsInOneRequest() {
                when(jdbcTemplate.queryForObject(contains("OUTPUT INSERTED.UploadGroupResultId"), eq(Long.class),
                                any(), any(), any()))
                                .thenReturn(91L);
                doReturn(List.of()).when(jdbcTemplate).query(
                                anyString(), ArgumentMatchers.<RowMapper<BillingUploadService.RouteRecord>>any(),
                                ArgumentMatchers.<Object[]>any());

                UploadSelection selection = new UploadSelection("CSTRAB", "0101T01");
                var response = service.upload(new UploadRequest(List.of(selection, selection)), "user@example.com",
                                "USER");

                assertEquals(1, response.failedCount());
                assertEquals(1, response.results().size());
                verify(jdbcTemplate, times(1)).queryForObject(
                                contains("INSERT INTO [TRUpload].[dbo].[UploadGroupResult]"),
                                eq(Long.class), any(), any(), any());
        }

        @Test
        void rejectsPreviouslyUploadedGroupBeforeLookingUpSourceRoutes() {
                when(jdbcTemplate.queryForObject(
                                contains("SELECT CASE WHEN EXISTS"), eq(Integer.class),
                                eq("CSTRAB"), eq("0216Y16"), eq("0216Y16wave")))
                                .thenReturn(1);
                when(jdbcTemplate.queryForObject(contains("OUTPUT INSERTED.UploadGroupResultId"),
                                eq(Long.class), any(), any(), any()))
                                .thenReturn(401L);

                var response = service.upload(request("CSTRAB", "0216Y16"), "user@example.com", "USER");

                assertEquals(0, response.generatedCount());
                assertEquals(1, response.failedCount());
                assertEquals(1, response.results().size());
                assertEquals("0216Y16", response.results().get(0).routeGroupId());
                assertEquals("FAILED", response.results().get(0).status());
                assertEquals("This billing group has already been uploaded.",
                                response.results().get(0).reasons().get(0));

                verify(jdbcTemplate).queryForObject(
                                contains("SELECT CASE WHEN EXISTS"), eq(Integer.class),
                                eq("CSTRAB"), eq("0216Y16"), eq("0216Y16wave"));
                verify(jdbcTemplate, org.mockito.Mockito.never()).query(
                                anyString(),
                                ArgumentMatchers.<RowMapper<BillingUploadService.RouteRecord>>any(),
                                ArgumentMatchers.<Object[]>any());
                verifyNoInteractions(rtrGenerationService);
        }

        @Test
        void combinesValidationAndDuplicateReasonsInResponseAndFailurePersistence() {
                LocalDate dispatchDate = LocalDate.of(2024, 1, 1);
                doReturn(List.of(new BillingUploadService.RouteRecord("0ROUTE", dispatchDate)))
                                .when(jdbcTemplate).query(
                                                anyString(),
                                                ArgumentMatchers.<RowMapper<BillingUploadService.RouteRecord>>any(),
                                                ArgumentMatchers.<Object[]>any());
                when(jdbcTemplate.queryForObject(contains("OUTPUT INSERTED.UploadGroupResultId"), eq(Long.class),
                                any(), any(), any()))
                                .thenReturn(92L);
                when(jdbcTemplate.queryForObject(contains("SELECT COUNT(*)"), eq(Integer.class),
                                any(), any(), any(), any(), any()))
                                .thenReturn(1);

                var response = service.upload(request("CSTRAB", "0101T01"), "user@example.com", "USER");

                assertEquals(1, response.failedCount());
                assertEquals(2, response.results().get(0).reasons().size());
                assertTrue(response.results().get(0).reasons().get(0).contains("weekday digit"));
                assertTrue(response.results().get(0).reasons().get(1).contains("already been uploaded"));
                verify(jdbcTemplate).queryForObject(
                                contains("LOWER(RTRIM(RouteGroupId)) = LOWER(CONCAT(?, 'wave'))"),
                                eq(Integer.class), eq("CSTRAB"), eq("0ROUTE"), eq("0101T01"),
                                eq("0101T01"), eq(dispatchDate));

                ArgumentCaptor<Object[]> persistedParameters = ArgumentCaptor.forClass(Object[].class);
                verify(jdbcTemplate).update(contains("INSERT INTO [TRUpload].[dbo].[UploadFailedBilling]"),
                                persistedParameters.capture());
                assertEquals(String.join("; ", response.results().get(0).reasons()), persistedParameters.getValue()[5]);
                verifyNoInteractions(rtrGenerationService);
        }

        @Test
        void rejectsEntireGroupWhenOneRouteFailsValidation() {
                LocalDate dispatchDate = LocalDate.of(2024, 1, 1);
                UUID operationId = UUID.randomUUID();

                // Route 1 is invalid: 0 is not a valid weekday digit.
                // Route 2 is valid: 1 represents Monday.
                doReturn(List.of(
                                new BillingUploadService.RouteRecord("012345", dispatchDate),
                                new BillingUploadService.RouteRecord("112346", dispatchDate)))
                                .when(jdbcTemplate).query(
                                                anyString(),
                                                ArgumentMatchers.<RowMapper<BillingUploadService.RouteRecord>>any(),
                                                ArgumentMatchers.<Object[]>any());

                when(jdbcTemplate.queryForObject(
                                contains("OUTPUT INSERTED.UploadGroupResultId"),
                                eq(Long.class), any(), any(), any()))
                                .thenReturn(101L);

                // Neither route is already uploaded.
                when(jdbcTemplate.queryForObject(
                                contains("SELECT COUNT(*)"),
                                eq(Integer.class), any(), any(), any(), any(), any()))
                                .thenReturn(0);

                var response = service.upload(
                                request("CSTRAB", "0101T01"),
                                "admin@example.com",
                                "ADMIN",
                                operationId);

                // Both routes must fail because the group is rejected as a whole.
                assertEquals(0, response.generatedCount());
                assertEquals(2, response.failedCount());
                assertEquals(2, response.results().size());

                assertEquals("FAILED", response.results().get(0).status());
                assertTrue(response.results().get(0).reasons().stream()
                                .anyMatch(reason -> reason.contains("weekday digit")));

                assertEquals("FAILED", response.results().get(1).status());
                assertTrue(response.results().get(1).reasons().stream()
                                .anyMatch(reason -> reason.contains("Group rejected")));
                var progress = service.getUploadProgress(operationId, "admin@example.com");
                assertEquals("SKIPPED", progress.rtr().status());
                assertEquals("SKIPPED", progress.mainframe().status());

                // No successful billing transaction should be attempted.
                verifyNoInteractions(rtrGenerationService);

                // Both routes should have failure records persisted.
                verify(jdbcTemplate, times(2)).update(
                                contains("INSERT INTO [TRUpload].[dbo].[UploadFailedBilling]"),
                                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());

                // The group and batch should both be marked FAILED.
                verify(jdbcTemplate).update(
                                contains("SET Status = 'FAILED'"),
                                eq(2), eq(2), any(), eq(101L));

                verify(jdbcTemplate).update(
                                contains("UPDATE [TRUpload].[dbo].[UploadBatch]"),
                                eq("FAILED"), eq(0), eq(2), eq(0), any());
        }

        @Test
        void marksMainframeProgressSuccessfulOnlyAfterBatchFinalization() {
                UUID operationId = UUID.randomUUID();
                String[] mainframeStatusDuringBatchUpdate = new String[1];
                when(jdbcTemplate.queryForObject(
                                contains("OUTPUT INSERTED.UploadGroupResultId"),
                                eq(Long.class), any(), any(), any()))
                                .thenReturn(805L);
                when(jdbcTemplate.queryForObject(
                                contains("SELECT COUNT(*)"),
                                eq(Integer.class), any(), any(), any(), any(), any()))
                                .thenReturn(0);
                doReturn(List.of(new BillingUploadService.RouteRecord(
                                "212346", LocalDate.of(2024, 1, 2))))
                                .when(jdbcTemplate).query(anyString(),
                                                ArgumentMatchers.<RowMapper<BillingUploadService.RouteRecord>>any(),
                                                ArgumentMatchers.<Object[]>any());
                when(rtrGenerationService.generate("CSTRAB", "0102T01", "admin@example.com"))
                                .thenReturn("D:\\RTE\\0102T01.rtr");
                lenient().doAnswer(invocation -> {
                        mainframeStatusDuringBatchUpdate[0] = service.getUploadProgress(
                                        operationId, "admin@example.com").mainframe().status();
                        return 1;
                }).when(jdbcTemplate).update(
                                contains("UPDATE [TRUpload].[dbo].[UploadBatch]"),
                                any(), any(), any(), any(), any());

                service.upload(
                                request("CSTRAB", "0102T01"),
                                "admin@example.com",
                                "ADMIN",
                                operationId);

                assertEquals("IN_PROGRESS", mainframeStatusDuringBatchUpdate[0]);
                assertEquals("SUCCESS",
                                service.getUploadProgress(operationId, "admin@example.com").mainframe().status());
        }

        @Test
        void recordsGroupFailuresWhenRemoteRtrGenerationFails() {
                LocalDate dispatchDate = LocalDate.of(2024, 1, 1);

                doReturn(List.of(
                                new BillingUploadService.RouteRecord("112345", dispatchDate),
                                new BillingUploadService.RouteRecord("112346", dispatchDate)))
                                .when(jdbcTemplate).query(
                                                anyString(),
                                                ArgumentMatchers.<RowMapper<BillingUploadService.RouteRecord>>any(),
                                                ArgumentMatchers.<Object[]>any());

                when(jdbcTemplate.queryForObject(
                                contains("OUTPUT INSERTED.UploadGroupResultId"),
                                eq(Long.class), any(), any(), any()))
                                .thenReturn(102L);

                when(jdbcTemplate.queryForObject(
                                contains("SELECT COUNT(*)"),
                                eq(Integer.class), any(), any(), any(), any(), any()))
                                .thenReturn(0);

                when(rtrGenerationService.generate("CSTRAB", "0101T01", "admin@example.com"))
                                .thenThrow(new IllegalStateException("WinRM is unavailable."));

                var response = service.upload(
                                request("CSTRAB", "0101T01"),
                                "admin@example.com",
                                "ADMIN");

                assertEquals(0, response.generatedCount());
                assertEquals(2, response.failedCount());
                assertEquals(2, response.results().size());

                assertTrue(response.results().stream()
                                .allMatch(result -> "FAILED".equals(result.status())));

                assertTrue(response.results().stream()
                                .allMatch(result -> result.reasons().stream()
                                                .anyMatch(reason -> reason.contains("RTR file generation failed")
                                                                && !reason.contains("WinRM is unavailable"))));

                verify(rtrGenerationService).generate("CSTRAB", "0101T01", "admin@example.com");

                verify(jdbcTemplate, times(2)).update(
                                contains("INSERT INTO [TRUpload].[dbo].[UploadFailedBilling]"),
                                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());

                verify(jdbcTemplate).update(
                                contains("SET Status = 'FAILED'"),
                                eq(2), eq(2), any(), eq(102L));

                verify(jdbcTemplate).update(
                                contains("UPDATE [TRUpload].[dbo].[UploadBatch]"),
                                eq("FAILED"), eq(0), eq(2), eq(0), any());
        }

        @Test
        void reportsMixedGroupOutcomesAndPartiallyFailedBatchCounts() {
                when(jdbcTemplate.queryForObject(contains("OUTPUT INSERTED.UploadGroupResultId"), eq(Long.class),
                                any(), any(), any()))
                                .thenReturn(201L, 202L);
                when(jdbcTemplate.queryForObject(contains("SELECT COUNT(*)"), eq(Integer.class),
                                any(), any(), any(), any(), any()))
                                .thenReturn(0);
                doAnswer(invocation -> {
                        String groupId = invocation.getArgument(2, String.class);
                        LocalDate routeDate = groupId.equals("0101T01")
                                        ? LocalDate.of(2024, 1, 1)
                                        : LocalDate.of(2024, 1, 2);
                        String routeId = groupId.equals("0101T01") ? "212345" : "212346";
                        return List.of(new BillingUploadService.RouteRecord(routeId, routeDate));
                }).when(jdbcTemplate).query(anyString(),
                                ArgumentMatchers.<RowMapper<BillingUploadService.RouteRecord>>any(),
                                ArgumentMatchers.<Object[]>any());
                when(rtrGenerationService.generate("CSTRAB", "0102T01", "admin@example.com"))
                                .thenReturn("D:\\RTE\\0102T01.rtr");

                var response = service.upload(
                                new UploadRequest(List.of(
                                                new UploadSelection("CSTRAB", "0101T01"),
                                                new UploadSelection("CSTRAB", "0102T01"))),
                                "admin@example.com", "ADMIN");

                assertEquals(1, response.generatedCount());
                assertEquals(1, response.failedCount());
                assertEquals(2, response.results().size());
                assertEquals("FAILED", response.results().get(0).status());
                assertEquals("File Transfered To Mainframe", response.results().get(1).status());
                assertEquals("0102T01wave", response.results().get(1).routeGroupId());
                assertEquals(List.of(
                                "D:\\RTE\\0102T01.rtr",
                                "D:\\RTE\\P.CS.WH.WVTRKWL.UPLOAD.rtr"),
                                response.generatedFiles());

                verify(jdbcTemplate).update(contains("UPDATE [TRUpload].[dbo].[UploadBatch]"),
                                eq("PARTIALLY_FAILED"), eq(1), eq(1), any(), any());
                verify(rtrGenerationService).generate("CSTRAB", "0102T01", "admin@example.com");
                verify(jdbcTemplate).update(
                                contains("INSERT INTO [TRUpload].[dbo].[UploadedBilling]"),
                                any(), any(), any(), any(), any(), any(),
                                any(), any(), any(), any(), any());
                verify(jdbcTemplate).update(
                                contains("SET GroupID = CONCAT"),
                                any(), eq("0102T01"));
                verify(jdbcTemplate).update(
                                contains("[dbo].[RouteActivity]"),
                                eq("0102T01"), eq("0102T01"));
                verify(jdbcTemplate).update(
                                contains("SET RouteGroupId = ?"),
                                eq("0102T01wave"),
                                eq("File Transfered To Mainframe"),
                                eq(1),
                                eq(1),
                                any(),
                                eq(202L));
        }

        @Test
        void recordsMainframeTransferFailureWithoutStampingSourceTables() {
                when(jdbcTemplate.queryForObject(contains("OUTPUT INSERTED.UploadGroupResultId"), eq(Long.class),
                                any(), any(), any()))
                                .thenReturn(203L);
                when(jdbcTemplate.queryForObject(contains("SELECT COUNT(*)"), eq(Integer.class),
                                any(), any(), any(), any(), any()))
                                .thenReturn(0);
                doAnswer(invocation -> List.of(new BillingUploadService.RouteRecord(
                                "212346",
                                LocalDate.of(2024, 1, 2))))
                                .when(jdbcTemplate).query(
                                                anyString(),
                                                ArgumentMatchers.<RowMapper<BillingUploadService.RouteRecord>>any(),
                                                ArgumentMatchers.<Object[]>any());
                when(rtrGenerationService.generate("CSTRAB", "0102T01", "admin@example.com"))
                                .thenReturn("D:\\RTE\\0102T01.rtr");
                when(rtrGenerationService.generateMainframeRtrFile(
                                anyList(), eq("WL"), eq("P")))
                                .thenThrow(new IllegalStateException("FTP server returned 550."));

                UUID operationId = UUID.randomUUID();
                var response = service.upload(
                                new UploadRequest(List.of(
                                                new UploadSelection("CSTRAB", "0102T01"))),
                                "admin@example.com",
                                "ADMIN",
                                operationId);

                assertEquals(0, response.generatedCount());
                assertEquals(1, response.failedCount());
                assertEquals("FAILED", response.results().get(0).status());
                assertTrue(response.results().get(0).reasons().get(0)
                                .contains("Mainframe FTP transfer failed"));
                assertFalse(response.results().get(0).reasons().get(0)
                                .contains("FTP server returned 550"));
                assertEquals(List.of("D:\\RTE\\0102T01.rtr"), response.generatedFiles());

                var progress = service.getUploadProgress(operationId, "admin@example.com");
                assertTrue(progress.complete());
                assertEquals("SUCCESS", progress.rtr().status());
                assertEquals("SKIPPED", progress.rte().status());
                assertEquals("FAILED", progress.mainframe().status());

                verify(jdbcTemplate).update(
                                contains("INSERT INTO [TRUpload].[dbo].[UploadFailedBilling]"),
                                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
                ArgumentCaptor<String> summaryMessage = ArgumentCaptor.forClass(String.class);
                verify(jdbcTemplate).update(
                                contains("SET Status = ?"),
                                eq("Mainframe File Transfer Failed"),
                                eq(1),
                                eq(1),
                                summaryMessage.capture(),
                                eq(203L));
                assertFalse(summaryMessage.getValue().contains("FTP server returned 550"));
                assertTrue(summaryMessage.getValue().contains("Contact support with upload reference"));
                verify(jdbcTemplate, never()).update(
                                contains("INSERT INTO [TRUpload].[dbo].[UploadedBilling]"),
                                ArgumentMatchers.<Object[]>any());
                verify(jdbcTemplate, never()).update(
                                contains("SET GroupID = CONCAT"),
                                ArgumentMatchers.<Object[]>any());
                verify(jdbcTemplate, never()).update(
                                contains("SET RouteGroupID = CONCAT"),
                                ArgumentMatchers.<Object[]>any());
        }

        @Test
        void duplicateIdentityUsesDatabaseRouteGroupAndCalendarDateOnly() {
                LocalDate date = LocalDate.of(2024, 10, 14);
                LocalDateTime dispatchAtMorning = date.atTime(1, 0);
                LocalDateTime dispatchAtNight = date.atTime(23, 59);
                BillingUploadService.BillingDuplicateKey original = new BillingUploadService.BillingDuplicateKey(
                                "CSTRAB", "412345", "1014T22", dispatchAtMorning.toLocalDate());
                BillingUploadService.BillingDuplicateKey sameBusinessDate = new BillingUploadService.BillingDuplicateKey(
                                "CSTRAB", "412345", "1014T22", dispatchAtNight.toLocalDate());

                assertEquals(original, sameBusinessDate);
                assertNotEquals(original, new BillingUploadService.BillingDuplicateKey(
                                "CSTRAB", "512345", "1014T22", date));
                assertNotEquals(original, new BillingUploadService.BillingDuplicateKey(
                                "CSTRAB", "412345", "1015T22", date));
                assertNotEquals(original, new BillingUploadService.BillingDuplicateKey(
                                "CSTRBE", "412345", "1014T22", date));
                assertNotEquals(original, new BillingUploadService.BillingDuplicateKey(
                                "CSTRAB", "412345", "1014T22", date.plusDays(1)));
        }

        @Test
        void unexpectedDatabaseFailureMarksCurrentGroupAndBatchFailedThenRethrows() {
                DataAccessResourceFailureException databaseFailure = new DataAccessResourceFailureException(
                                "simulated SQL Server connection failure");
                when(jdbcTemplate.queryForObject(contains("OUTPUT INSERTED.UploadGroupResultId"), eq(Long.class),
                                any(), any(), any()))
                                .thenReturn(301L);
                doAnswer(invocation -> {
                        throw databaseFailure;
                }).when(jdbcTemplate).query(anyString(),
                                ArgumentMatchers.<RowMapper<BillingUploadService.RouteRecord>>any(),
                                ArgumentMatchers.<Object[]>any());

                DataAccessResourceFailureException thrown = assertThrows(
                                DataAccessResourceFailureException.class,
                                () -> service.upload(request("CSTRAB", "0101T01"), "user@example.com", "USER"));

                assertEquals(databaseFailure, thrown);
                verify(jdbcTemplate).update(contains("UPDATE [TRUpload].[dbo].[UploadGroupResult]"),
                                contains("Upload processing failed. Contact support"), eq(301L));
                verify(jdbcTemplate).update(contains("UPDATE [TRUpload].[dbo].[UploadBatch]"),
                                eq(0), eq(0), any());
                verifyNoInteractions(rtrGenerationService);
        }

        @Test
        void allowsAdminAndUserRoleValuesToReachGroupProcessing() {
                when(jdbcTemplate.queryForObject(contains("OUTPUT INSERTED.UploadGroupResultId"), eq(Long.class),
                                any(), any(), any()))
                                .thenReturn(93L);
                doReturn(List.of()).when(jdbcTemplate).query(
                                anyString(), ArgumentMatchers.<RowMapper<BillingUploadService.RouteRecord>>any(),
                                ArgumentMatchers.<Object[]>any());

                assertTrue(service.upload(request("CSTRAB", "0101T01"), "admin@example.com", "ADMIN")
                                .results().get(0).reasons().get(0).contains("No eligible route"));
                assertTrue(service.upload(request("CSTRAB", "0101T01"), "user@example.com", "USER")
                                .results().get(0).reasons().get(0).contains("No eligible route"));
        }

        private UploadRequest request(String databaseName, String routeGroupId) {
                return new UploadRequest(List.of(new UploadSelection(databaseName, routeGroupId)));
        }
}
