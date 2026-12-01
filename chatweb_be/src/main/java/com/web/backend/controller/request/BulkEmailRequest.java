package com.web.backend.controller.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
public class BulkEmailRequest {
    @NotBlank(message = "{valid.subject_empty}")
    @Size(max = 255, message = "{valid.email.subject_size}")
    private String subject;

    @NotBlank(message = "{valid.text_empty}")
    @Size(max = 50000, message = "{valid.email.text_size}")
    private String text;
}
