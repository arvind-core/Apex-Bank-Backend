package com.apexbank.shared.exception;

import com.apexbank.shared.logging.RequestLogContext;
import com.apexbank.shared.logging.TraceIdFilter;
import com.apexbank.shared.scheduling.WakeRegistrationUnavailable;

import jakarta.servlet.http.HttpServletRequest;

import java.util.List;
import java.util.UUID;

import org.slf4j.MDC;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(ApexBankException.class)
    public ResponseEntity<ApiErrorResponse> handleApexBankException(
            ApexBankException ex,
            HttpServletRequest request
    ) {

        String traceId = resolveTraceId(request);

        RequestLogContext.markError(
                request,
                ex.getErrorCode()
        );

        ApiErrorResponse body = new ApiErrorResponse(
                ex.getErrorCode(),
                ex.getMessage(),
                ex.getDetails(),
                List.of(),
                traceId
        );

        return ResponseEntity
                .status(ex.getStatus())
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    @ExceptionHandler(WakeRegistrationUnavailable.class)
    public ResponseEntity<ApiErrorResponse> handleWakeUnavailable(HttpServletRequest request) {
        return safeError(HttpStatus.SERVICE_UNAVAILABLE, "WORK_SCHEDULING_UNAVAILABLE",
                "Required work scheduling is temporarily unavailable.", request);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiErrorResponse> handleValidationException(
            MethodArgumentNotValidException ex,
            HttpServletRequest request
    ) {

        String traceId = resolveTraceId(request);

        List<FieldErrorDetail> fieldErrors =
                ex.getBindingResult()
                        .getFieldErrors()
                        .stream()
                        .map(this::toFieldErrorDetail)
                        .toList();

        RequestLogContext.markError(
                request,
                "VALIDATION_FAILED"
        );

        ApiErrorResponse body = new ApiErrorResponse(
                "VALIDATION_FAILED",
                "One or more fields are invalid.",
                null,
                fieldErrors,
                traceId
        );

        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .cacheControl(CacheControl.noStore())
                .body(body);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiErrorResponse> handleMalformedJson(
            HttpMessageNotReadableException ex,
            HttpServletRequest request
    ) {

        return safeError(
                HttpStatus.BAD_REQUEST,
                "MALFORMED_REQUEST_BODY",
                "Request body is missing or malformed.",
                request
        );
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ApiErrorResponse> handleUnsupportedMediaType(
            HttpMediaTypeNotSupportedException ex,
            HttpServletRequest request
    ) {

        return safeError(
                HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                "UNSUPPORTED_MEDIA_TYPE",
                "The request content type is not supported.",
                request
        );
    }

    @ExceptionHandler(AuthenticationException.class)
    public ResponseEntity<ApiErrorResponse> handleAuthenticationException(
            AuthenticationException ex,
            HttpServletRequest request
    ) {

        return safeError(
                HttpStatus.UNAUTHORIZED,
                "AUTHENTICATION_REQUIRED",
                "Authentication is required to access this resource.",
                request
        );
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ApiErrorResponse> handleAccessDeniedException(
            AccessDeniedException ex,
            HttpServletRequest request
    ) {

        return safeError(
                HttpStatus.FORBIDDEN,
                "ACCESS_DENIED",
                "You do not have permission to perform this operation.",
                request
        );
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiErrorResponse> handleUnexpectedException(
            Exception ex,
            HttpServletRequest request
    ) {

        String traceId = resolveTraceId(request);

        RequestLogContext.markUnexpectedError(
                request,
                ex
        );

        ApiErrorResponse body = new ApiErrorResponse(
                "INTERNAL_SERVER_ERROR",
                "An unexpected error occurred. Please try again later.",
                null,
                List.of(),
                traceId
        );

        return ResponseEntity
                .status(HttpStatus.INTERNAL_SERVER_ERROR)
                .cacheControl(CacheControl.noStore())
                .body(body);
    }

    private ResponseEntity<ApiErrorResponse> safeError(
            HttpStatus status,
            String code,
            String message,
            HttpServletRequest request
    ) {

        String traceId = resolveTraceId(request);

        RequestLogContext.markError(
                request,
                code
        );

        ApiErrorResponse body = new ApiErrorResponse(
                code,
                message,
                null,
                List.of(),
                traceId
        );

        return ResponseEntity
                .status(status)
                .cacheControl(CacheControl.noStore())
                .body(body);
    }

    private FieldErrorDetail toFieldErrorDetail(
            FieldError fieldError
    ) {

        String rawCode = fieldError.getCode();

        String normalizedCode =
                rawCode != null
                        ? rawCode.replaceAll(
                        "([a-z])([A-Z])",
                        "$1_$2"
                ).toUpperCase()
                        : "INVALID_VALUE";

        String message =
                fieldError.getDefaultMessage() != null
                        ? fieldError.getDefaultMessage()
                        : "Invalid value.";

        return new FieldErrorDetail(
                fieldError.getField(),
                normalizedCode,
                message
        );
    }

    private String resolveTraceId(
            HttpServletRequest request
    ) {

        String mdcTraceId =
                MDC.get(TraceIdFilter.MDC_TRACE_ID_KEY);

        if (mdcTraceId != null && !mdcTraceId.isBlank()) {
            return mdcTraceId;
        }

        Object attrTraceId =
                request.getAttribute(
                        TraceIdFilter.TRACE_ID_ATTRIBUTE
                );

        if (attrTraceId instanceof String traceId
                && !traceId.isBlank()) {

            return traceId;
        }

        return UUID.randomUUID().toString();
    }
}
