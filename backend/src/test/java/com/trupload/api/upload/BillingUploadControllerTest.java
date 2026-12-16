package com.trupload.api.upload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.UUID;
import java.time.LocalDate;
import java.time.LocalDateTime;

import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.web.server.ResponseStatusException;

import com.trupload.service.upload.BillingUploadService;
import com.trupload.api.access.AccountAccessService;
import com.trupload.api.upload.UploadPreflightResponse;

class BillingUploadControllerTest {

    private final BillingUploadService service = mock(BillingUploadService.class);
    private final AccountAccessService accessService = mock(AccountAccessService.class);
    private final BillingUploadController controller = new BillingUploadController(service, accessService);

    @Test
    void rejectsMissingAuthenticationWithoutCallingUploadService() {
        ResponseStatusException exception = assertThrows(ResponseStatusException.class,
                () -> controller.upload(new UploadRequest(List.of()), null, null));

        assertEquals(401, exception.getStatusCode().value());
        verify(service, never()).upload(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any());
    }

    @Test
    void passesAdminIdentityAndRoleToUploadService() {
        Authentication authentication = authenticated("admin@example.com", "ROLE_ADMIN");
        UUID operationId = UUID.randomUUID();
        UploadRequest request = new UploadRequest(List.of(new UploadSelection("CSTRAB", "0101T01")));
        UploadResponse expected = new UploadResponse(UUID.randomUUID(), 1, 0, List.of(), List.of(), List.of());
        when(service.upload(request, "admin@example.com", "ADMIN", operationId)).thenReturn(expected);

        assertEquals(expected, controller.upload(request, operationId, authentication));
        verify(service).upload(request, "admin@example.com", "ADMIN", operationId);
    }

    @Test
    void passesUserIdentityAndRoleToUploadService() {
        Authentication authentication = authenticated("user@example.com", "ROLE_USER");
        UploadRequest request = new UploadRequest(List.of(new UploadSelection("CSTRAB", "0101T01")));
        UploadResponse expected = new UploadResponse(UUID.randomUUID(), 0, 1, List.of(), List.of(), List.of());
        when(accessService.hasGroupAccess("user@example.com", "CSTRAB", "0101T01")).thenReturn(true);
        when(service.upload(request, "user@example.com", "USER", null)).thenReturn(expected);

        assertEquals(expected, controller.upload(request, null, authentication));
        verify(service).upload(request, "user@example.com", "USER", null);
    }

    @Test
    void passesAuthenticatedIdentityAndRoleToPreflightService() {
        Authentication authentication = authenticated("user@example.com", "ROLE_USER");
        UploadRequest request = new UploadRequest(List.of(new UploadSelection("CSTRAB", "0101T01")));
        List<UploadPreflightResponse> expected = List.of(new UploadPreflightResponse(
                "CSTRAB", "0101T01", 0, false, false,
                List.of("No eligible route records were found for this billing group."),
                List.of(), List.of()));
        when(accessService.hasGroupAccess("user@example.com", "CSTRAB", "0101T01")).thenReturn(true);
        when(service.preflight(request, "user@example.com", "USER")).thenReturn(expected);

        assertEquals(expected, controller.preflight(request, authentication));
        verify(service).preflight(request, "user@example.com", "USER");
    }

    @Test
    void returnsProgressForAuthenticatedUploadOwner() {
        UUID operationId = UUID.randomUUID();
        Authentication authentication = authenticated("admin@example.com", "ROLE_ADMIN");
        UploadProgressResponse expected = new UploadProgressResponse(
                false,
                new UploadProgressResponse.Stage("IN_PROGRESS", 1, 2),
                new UploadProgressResponse.Stage("PENDING", 0, 2),
                new UploadProgressResponse.Stage("PENDING", 0, 0));
        when(service.getUploadProgress(operationId, "admin@example.com")).thenReturn(expected);

        assertEquals(expected, controller.getUploadProgress(operationId, authentication));
        verify(service).getUploadProgress(operationId, "admin@example.com");
    }

    @Test
    void returnsSuccessfulUploadHistory() {
        List<SuccessfulUploadRecord> expected = List.of(new SuccessfulUploadRecord(
                7L, "CSTRMT_QA", "1016I09wave", "469323",
                LocalDate.of(2012, 10, 18), LocalDateTime.of(2026, 10, 22, 10, 8, 52),
                "admin@example.com", null));
        when(service.findRecentSuccessfulUploads("admin@example.com", true)).thenReturn(expected);

        assertEquals(expected, controller.getSuccessfulUploads(authenticated("admin@example.com", "ROLE_ADMIN")));
        verify(service).findRecentSuccessfulUploads("admin@example.com", true);
    }

    private Authentication authenticated(String username, String authority) {
        return new UsernamePasswordAuthenticationToken(
                username, "unused", List.of(new SimpleGrantedAuthority(authority)));
    }
}
