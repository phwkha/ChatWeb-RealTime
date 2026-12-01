package com.web.backend.controller;

import com.web.backend.config.localresolverconfig.Translator;
import com.web.backend.controller.request.EmailRequest;
import com.web.backend.controller.request.BulkEmailRequest;
import com.web.backend.idempotent.Idempotent;
import com.web.backend.controller.response.ApiResponse;
import com.web.backend.service.AdminService;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import io.swagger.v3.oas.annotations.tags.Tag;
import io.swagger.v3.oas.annotations.Operation;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "Admin Email Controller")
@RestController
@RequestMapping("/api/admin/emails")
@RequiredArgsConstructor
@Slf4j(topic = "ADMIN-EMAIL-CONTROLLER")
public class AdminEmailController {

    private final AdminService adminService;

    private static final String SUCCESS_EMAIL_SENDING_STRING = "success.email.sending";
    private static final String SUCCESS_BULK_EMAIL_STRING = "success.email.bulk_sending";

    @Operation(summary = "Send email", description = "API endpoint for send email")
    @PostMapping("/send")
    @PreAuthorize("hasAuthority('ADMIN_SEND_EMAIL')")
    public ResponseEntity<ApiResponse<Void>> sendEmail(@RequestBody @Valid EmailRequest request) {
        log.debug("Email dispatch requested for recipient '{}'", request.getTo());

        adminService.sendEmail(request);

        return ResponseEntity.ok(ApiResponse.success(
                HttpStatus.OK.value(),
                Translator.tolocale(SUCCESS_EMAIL_SENDING_STRING),
                null));
    }

    @Operation(summary = "Send email to all active users")
    @PostMapping("/send-all")
    @PreAuthorize("hasAuthority('ADMIN_SEND_EMAIL')")
    @Idempotent
    public ResponseEntity<ApiResponse<Void>> sendEmailToAll(@RequestBody @Valid BulkEmailRequest request) {
        adminService.sendEmailToAll(request);
        return ResponseEntity.ok(ApiResponse.success(HttpStatus.OK.value(),
                Translator.tolocale(SUCCESS_BULK_EMAIL_STRING), null));
    }
}
