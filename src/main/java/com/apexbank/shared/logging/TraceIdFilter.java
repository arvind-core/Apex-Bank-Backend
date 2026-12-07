package com.apexbank.shared.logging;

import java.io.IOException;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import java.util.Enumeration;

import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.util.pattern.PathPattern;

@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TraceIdFilter extends OncePerRequestFilter {

    public static final String TRACE_ID_HEADER = "X-Trace-Id";
    public static final String MDC_TRACE_ID_KEY = "traceId";
    public static final String TRACE_ID_ATTRIBUTE = "com.apexbank.traceId";

    private static final String REQUEST_STATE = "com.apexbank.logging.requestState";
    private static final Pattern SAFE_TRACE_ID_PATTERN = Pattern.compile("^[a-zA-Z0-9-_]{1,64}$");
    private static final Set<String> METHODS = Set.of(
            "GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "TRACE", "CONNECT");

    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        return false;
    }

    @Override
    protected boolean shouldNotFilterErrorDispatch() {
        return false;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        RequestState state;
        Object existing = request.getAttribute(REQUEST_STATE);
        if (existing instanceof RequestState current) {
            state = current;
        } else {
            state = new RequestState(
                    resolveOrGenerateTraceId(request)
            );
            request.setAttribute(REQUEST_STATE, state);
        }

        MDC.put(MDC_TRACE_ID_KEY, state.traceId);
        try {
            request.setAttribute(TRACE_ID_ATTRIBUTE, state.traceId);
            if (!response.isCommitted()) {
                response.setHeader(TRACE_ID_HEADER, state.traceId);
            }
            filterChain.doFilter(request, response);
        } catch (IOException | ServletException | RuntimeException | Error failure) {
            state.escapedFailure = true;
            RequestLogContext.markUnexpectedError(request, failure);
            throw failure;
        } finally {
            try {
                if (request.isAsyncStarted()) {
                    registerCompletionListener(request, response, state);
                } else {
                    finish(request, response, state);
                }
            } finally {
                MDC.remove(MDC_TRACE_ID_KEY);
            }
        }
    }

    private void registerCompletionListener(HttpServletRequest request,
                                            HttpServletResponse response,
                                            RequestState state) {
        if (!state.listenerRegistered.compareAndSet(false, true)) {
            return;
        }
        try {
            request.getAsyncContext().addListener(new AsyncListener() {
                @Override
                public void onComplete(AsyncEvent event) {
                    String previous = MDC.get(MDC_TRACE_ID_KEY);
                    MDC.put(MDC_TRACE_ID_KEY, state.traceId);
                    try {
                        finish(request, response, state);
                    } finally {
                        if (previous == null) {
                            MDC.remove(MDC_TRACE_ID_KEY);
                        } else {
                            MDC.put(MDC_TRACE_ID_KEY, previous);
                        }
                    }
                }

                @Override
                public void onTimeout(AsyncEvent event) {
                    state.escapedFailure = true;
                    RequestLogContext.markError(request, "ASYNC_REQUEST_TIMEOUT");
                }

                @Override
                public void onError(AsyncEvent event) {
                    state.escapedFailure = true;
                    RequestLogContext.markUnexpectedError(request, event.getThrowable());
                }

                @Override
                public void onStartAsync(AsyncEvent event) {
                    event.getAsyncContext().addListener(this);
                }
            });
        } catch (IllegalStateException alreadyCompleted) {
            // The async lifecycle can finish before listener attachment.
            finish(request, response, state);
        }
    }

    private void finish(HttpServletRequest request, HttpServletResponse response, RequestState state) {
        if (!state.completed.compareAndSet(false, true)) {
            return;
        }
        int status = response.getStatus();
        boolean failed = state.escapedFailure || status >= 500;
        boolean rejected = !failed && status >= 400;
        String errorCode = RequestLogContext.errorCode(request);
        if (errorCode == null && (failed || rejected)) {
            errorCode = switch (status) {
                case 400 -> "BAD_REQUEST";
                case 401 -> "AUTHENTICATION_REQUIRED";
                case 403 -> "ACCESS_DENIED";
                case 404 -> "NOT_FOUND";
                case 405 -> "METHOD_NOT_ALLOWED";
                case 429 -> "RATE_LIMIT_EXCEEDED";
                default -> failed ? "INTERNAL_SERVER_ERROR" : "HTTP_REQUEST_REJECTED";
            };
        }
        var entry = (failed ? log.atError() : rejected ? log.atWarn() : log.atInfo())
                .addKeyValue("event", "HTTP_REQUEST_COMPLETED")
                .addKeyValue("operation", "HTTP_REQUEST")
                .addKeyValue("outcome", failed ? "FAILED" : rejected ? "REJECTED" : "SUCCEEDED")
                .addKeyValue("httpMethod", safeMethod(request.getMethod()))
                .addKeyValue("route", safeRoute(request))
                .addKeyValue("durationMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - state.started));
        // An exception escaping the servlet chain can precede the container's error dispatch.
        // Do not claim a successful HTTP status before that status is known.
        if (!state.escapedFailure || response.isCommitted() || status >= 400) {
            entry.addKeyValue("httpStatus", status);
        }
        if (errorCode != null) {
            entry.addKeyValue("errorCode", errorCode);
        }
        String exceptionType = RequestLogContext.exceptionType(request);
        if (exceptionType != null) {
            entry.addKeyValue("exceptionType", exceptionType);
        }
        entry.log("HTTP request completed");
    }

    private static String safeRoute(HttpServletRequest request) {
        Object value = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        String pattern = value instanceof PathPattern pathPattern ? pathPattern.getPatternString()
                : value instanceof String route ? route : null;
        if (pattern == null || pattern.isBlank() || pattern.length() > 256
                || pattern.chars().anyMatch(Character::isISOControl)) {
            return "UNRESOLVED";
        }
        return pattern;
    }

    private static String safeMethod(String method) {
        return method != null && METHODS.contains(method) ? method : "OTHER";
    }

    private String resolveOrGenerateTraceId(
            HttpServletRequest request
    ) {

        Enumeration<String> values =
                request.getHeaders(TRACE_ID_HEADER);

        if (values == null || !values.hasMoreElements()) {
            return UUID.randomUUID().toString();
        }

        String candidate = values.nextElement();

        if (values.hasMoreElements()) {
            return UUID.randomUUID().toString();
        }

        if (candidate != null
                && SAFE_TRACE_ID_PATTERN.matcher(candidate).matches()) {

            return candidate;
        }

        return UUID.randomUUID().toString();
    }

    private static final class RequestState {
        private final String traceId;
        private final long started = System.nanoTime();
        private final AtomicBoolean completed = new AtomicBoolean();
        private final AtomicBoolean listenerRegistered = new AtomicBoolean();
        private volatile boolean escapedFailure;

        private RequestState(String traceId) {
            this.traceId = traceId;
        }
    }
}
