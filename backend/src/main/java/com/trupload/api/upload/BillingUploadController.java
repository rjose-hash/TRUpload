package com.trupload.api.upload;

import java.util.List;
import java.util.UUID;

import org.springframework.security.core.Authentication;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.trupload.service.upload.BillingUploadService;
import com.trupload.api.access.AccountAccessService;

@RestController
@RequestMapping("/api/uploads")
public class BillingUploadController {

    private final BillingUploadService billingUploadService;
    private final AccountAccessService accountAccessService;

    @Autowired
    public BillingUploadController(BillingUploadService billingUploadService,
            AccountAccessService accountAccessService) {
        this.billingUploadService = billingUploadService;
        this.accountAccessService = accountAccessService;
    }

    @PostMapping
    public UploadResponse upload(
            @RequestBody UploadRequest request,
            @RequestHeader(name = "X-Upload-Operation-Id", required = false) UUID operationId,
            Authentication authentication) {

        requireAuthenticated(authentication);
        String uploadedBy = authentication.getName();
        boolean isAdmin = isAdmin(authentication);
        validateUserSelections(request, uploadedBy, isAdmin);
        String userRole = isAdmin ? "ADMIN" : "USER";

        return billingUploadService.upload(request, uploadedBy, userRole, operationId);
    }

    @GetMapping("/{operationId}/progress")
    public UploadProgressResponse getUploadProgress(
            @PathVariable UUID operationId,
            Authentication authentication) {
        requireAuthenticated(authentication);
        return billingUploadService.getUploadProgress(operationId, authentication.getName());
    }

    @PostMapping("/preflight")
    public List<UploadPreflightResponse> preflight(
            @RequestBody UploadRequest request,
            Authentication authentication) {
        requireAuthenticated(authentication);
        boolean admin = isAdmin(authentication);
        validateUserSelections(request, authentication.getName(), admin);
        return billingUploadService.preflight(
                request,
                authentication.getName(),
                admin ? "ADMIN" : "USER");
    }

    private void requireAuthenticated(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.UNAUTHORIZED,
                    "Authentication is required to upload billings.");
        }
    }

    private boolean isAdmin(Authentication authentication) {
        return authentication.getAuthorities().stream()
                .anyMatch(authority -> authority.getAuthority().equals("ROLE_ADMIN")
                        || authority.getAuthority().equals("ADMIN"));
    }

    private void validateUserSelections(UploadRequest request, String uploadedBy, boolean isAdmin) {
        if (!isAdmin) {
            boolean hasUnauthorizedSelection = request == null || request.selections() == null
                    || request.selections().stream().anyMatch(selection -> selection == null
                            || !accountAccessService.hasGroupAccess(
                                    uploadedBy, selection.databaseName(), selection.routeGroupId()));
            if (hasUnauthorizedSelection) {
                throw new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.FORBIDDEN,
                        "One or more selected warehouses are not assigned to this account.");
            }
        }
    }

    @GetMapping("/failed")
    public List<FailedUploadRecord> getFailedUploads(Authentication authentication) {
        boolean admin = authentication.getAuthorities().stream()
                .anyMatch(authority -> "ROLE_ADMIN".equals(authority.getAuthority()));
        return billingUploadService.findRecentFailures(authentication.getName(), admin);
    }

    @GetMapping("/successful")
    public List<SuccessfulUploadRecord> getSuccessfulUploads(Authentication authentication) {
        boolean admin = authentication.getAuthorities().stream()
                .anyMatch(authority -> "ROLE_ADMIN".equals(authority.getAuthority()));
        return billingUploadService.findRecentSuccessfulUploads(authentication.getName(), admin);
    }

}
