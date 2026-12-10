package com.apexbank.shared.logging;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.ServletException;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.HandlerMapping;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TraceIdFilterTest {

    private final TraceIdFilter filter = new TraceIdFilter();
    private final Logger logger = (Logger) LoggerFactory.getLogger(TraceIdFilter.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>() {
        @Override
        protected void append(ILoggingEvent event) {
            event.prepareForDeferredProcessing();
            super.append(event);
        }
    };
    private Level originalLevel;
    private boolean originalAdditivity;

    @BeforeEach
    void attach() {
        originalLevel = logger.getLevel();
        originalAdditivity = logger.isAdditive();
        logger.setLevel(Level.INFO);
        logger.setAdditive(false);
        appender.setContext(logger.getLoggerContext());
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(appender);
        appender.stop();
        logger.setLevel(originalLevel);
        logger.setAdditive(originalAdditivity);
        MDC.remove(TraceIdFilter.MDC_TRACE_ID_KEY);
    }

    @Test
    void recordsSafeRouteAndTraceWithoutRequestData() throws Exception {
        var request = new MockHttpServletRequest("GET", "/api/customers/private-person");
        request.setQueryString("password=private-password");
        request.addHeader("Authorization", "Bearer private-token");
        request.addHeader("X-Trace-Id", "trace-valid_123");
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> {
            assertThat(MDC.get("traceId")).isEqualTo("trace-valid_123");
            req.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/api/customers/{id}");
        });
        assertThat(response.getHeader("X-Trace-Id")).isEqualTo("trace-valid_123");
        assertThat(MDC.get("traceId")).isNull();
        assertThat(appender.list).hasSize(1);
        var event = appender.list.getFirst();
        assertThat(event.getLevel()).isEqualTo(Level.INFO);
        assertThat(event.getMDCPropertyMap()).containsEntry("traceId", "trace-valid_123");
        assertThat(fields(event))
                .containsEntry("event", "HTTP_REQUEST_COMPLETED")
                .containsEntry("route", "/api/customers/{id}")
                .containsEntry("httpMethod", "GET")
                .containsEntry("httpStatus", 200)
                .containsEntry("outcome", "SUCCEEDED");
        assertThat((Long) fields(event).get("durationMs")).isNotNegative();
        assertThat(event.getFormattedMessage() + fields(event))
                .doesNotContain("private-person", "private-password", "private-token");
    }

    @Test
    void replacesUnsafeTraceAndUsesUnresolvedRouteForSecurityRejection() throws Exception {
        var request = new MockHttpServletRequest("POST", "/private/path");
        request.addHeader("X-Trace-Id", "bad\r\ninjected");
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> {
            RequestLogContext.markError(request, "AUTHENTICATION_REQUIRED");
            response.setStatus(401);
        });
        assertThat(response.getHeader("X-Trace-Id")).matches("[a-f0-9-]{36}");
        assertThat(appender.list).hasSize(1);
        var event = appender.list.getFirst();
        assertThat(event.getLevel()).isEqualTo(Level.WARN);
        assertThat(fields(event)).containsEntry("route", "UNRESOLVED")
                .containsEntry("errorCode", "AUTHENTICATION_REQUIRED")
                .containsEntry("httpStatus", 401)
                .containsEntry("outcome", "REJECTED");
        assertThat(event.getMDCPropertyMap().get("traceId")).isEqualTo(response.getHeader("X-Trace-Id"));
        assertThat(MDC.get("traceId")).isNull();
    }

    @Test
    void escapedExceptionCannotBeReportedAsSuccessfulOrLeakItsMessage() {
        var request = new MockHttpServletRequest("GET", "/private");
        var response = new MockHttpServletResponse();
        assertThatThrownBy(() -> filter.doFilter(request, response, (req, res) -> {
            throw new ServletException("private-sql-value");
        })).isInstanceOf(ServletException.class);
        assertThat(MDC.get("traceId")).isNull();
        assertThat(appender.list).hasSize(1);
        var event = appender.list.getFirst();
        assertThat(event.getLevel()).isEqualTo(Level.ERROR);
        assertThat(event.getThrowableProxy()).isNull();
        assertThat(fields(event)).containsEntry("outcome", "FAILED")
                .containsEntry("errorCode", "INTERNAL_SERVER_ERROR")
                .containsEntry("exceptionType", ServletException.class.getName())
                .doesNotContainKey("httpStatus");
        assertThat(event.getFormattedMessage() + fields(event)).doesNotContain("private-sql-value");
    }

    @Test
    void asyncCompletionEmitsOneEventAndRetainsTrace() throws Exception {
        var request = new MockHttpServletRequest("GET", "/async");
        request.setAsyncSupported(true);
        request.addHeader("X-Trace-Id", "async-trace");
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> request.startAsync(request, response));
        assertThat(appender.list).isEmpty();
        assertThat(MDC.get("traceId")).isNull();
        response.setStatus(202);
        request.getAsyncContext().complete();
        assertThat(appender.list).hasSize(1);
        assertThat(appender.list.getFirst().getMDCPropertyMap()).containsEntry("traceId", "async-trace");
        assertThat(fields(appender.list.getFirst())).containsEntry("httpStatus", 202);
        assertThat(MDC.get("traceId")).isNull();
    }

    @Test
    void errorRedispatchDoesNotDuplicateCompletion() throws Exception {
        var request = new MockHttpServletRequest("GET", "/missing");
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> response.setStatus(404));
        request.setDispatcherType(DispatcherType.ERROR);
        filter.doFilter(request, response, (req, res) -> response.setStatus(404));
        assertThat(appender.list).hasSize(1);
        assertThat(MDC.get("traceId")).isNull();
    }

    @Test
    void concurrentRequestsDoNotMixTraceIds() throws Exception {
        var entered = new CountDownLatch(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> invoke("trace-A", entered));
            var second = executor.submit(() -> invoke("trace-B", entered));
            assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo("trace-A");
            assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo("trace-B");
        }
        assertThat(appender.list).hasSize(2);
        assertThat(appender.list.stream().map(e -> e.getMDCPropertyMap().get("traceId")))
                .containsExactlyInAnyOrder("trace-A", "trace-B");
    }

    private String invoke(String trace, CountDownLatch entered) throws Exception {
        var request = new MockHttpServletRequest("GET", "/concurrent");
        request.addHeader("X-Trace-Id", trace);
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> {
            entered.countDown();
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new ServletException(ex);
            }
            assertThat(MDC.get("traceId")).isEqualTo(trace);
        });
        assertThat(MDC.get("traceId")).isNull();
        return response.getHeader("X-Trace-Id");
    }

    private static Map<String, Object> fields(ILoggingEvent event) {
        return event.getKeyValuePairs().stream().collect(Collectors.toMap(kv -> kv.key, kv -> kv.value));
    }
}
