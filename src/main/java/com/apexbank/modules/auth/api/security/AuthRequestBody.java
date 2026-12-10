package com.apexbank.modules.auth.api.security;

import com.apexbank.shared.exception.ApexBankException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.springframework.http.HttpStatus;

public final class AuthRequestBody {
    private AuthRequestBody() { }

    public static void requireEmpty(HttpServletRequest request, String errorMessage) {
        try {
            if (request.getContentLengthLong() > 0 || request.getInputStream().read() != -1) {
                throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, errorMessage);
            }
        } catch (IOException failure) {
            throw new ApexBankException("MALFORMED_REQUEST_BODY", HttpStatus.BAD_REQUEST,
                    "Request body could not be read.");
        }
    }
}
