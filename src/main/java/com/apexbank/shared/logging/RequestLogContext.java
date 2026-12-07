package com.apexbank.shared.logging;

import jakarta.servlet.http.HttpServletRequest;
import java.util.regex.Pattern;

/** Safe request-scoped diagnostics, not a replacement for the API error response. */
public final class RequestLogContext {

    private static final String ERROR_CODE = "com.apexbank.logging.errorCode";
    private static final String EXCEPTION_TYPE = "com.apexbank.logging.exceptionType";
    private static final Pattern CODE_PATTERN = Pattern.compile("[A-Z][A-Z0-9_]{0,63}");

    private RequestLogContext() {
    }

    public static void markError(HttpServletRequest request, String code) {
        request.setAttribute(ERROR_CODE, safeErrorCode(code));
    }

    public static void markUnexpectedError(HttpServletRequest request, Throwable failure) {
        markError(request, "INTERNAL_SERVER_ERROR");
        if (failure != null) {
            request.setAttribute(EXCEPTION_TYPE, failure.getClass().getName());
        }
    }

    // Only application-defined error codes may be supplied by callers.
    public static String safeErrorCode(String code) {
        return code != null && CODE_PATTERN.matcher(code).matches()
                ? code : "UNCLASSIFIED_ERROR";
    }

    static String errorCode(HttpServletRequest request) {
        Object value = request.getAttribute(ERROR_CODE);
        return value instanceof String code ? safeErrorCode(code) : null;
    }

    static String exceptionType(HttpServletRequest request) {
        Object value = request.getAttribute(EXCEPTION_TYPE);
        return value instanceof String type ? type : null;
    }
}
