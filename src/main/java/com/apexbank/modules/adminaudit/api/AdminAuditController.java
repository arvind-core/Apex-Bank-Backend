package com.apexbank.modules.adminaudit.api;

import com.apexbank.modules.adminaudit.application.AuditEvent;
import com.apexbank.modules.adminaudit.application.AuditExports;
import com.apexbank.modules.adminaudit.application.AuditFilters;
import com.apexbank.modules.adminaudit.application.ReadAuditLogs;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping(path = "/api/v1/admin/audit-logs", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(AdminAuditController.HttpEnabled.class)
@RequiredArgsConstructor
class AdminAuditController {
    private static final String EXPORT_PATH = "/api/v1/admin/audit-logs/exports/";
    private static final int MAX_REQUEST_BYTES = 8192;
    private static final MediaType CSV = new MediaType("text", "csv", StandardCharsets.UTF_8);

    private final ReadAuditLogs logs;
    private final AuditExports exports;
    private final JsonMapper json;

    @GetMapping
    ResponseEntity<ReadAuditLogs.Page> search(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                             HttpServletRequest request,
                                             @RequestParam MultiValueMap<String, String> query) {
        AuthBrowserOrigin.requireSameOrigin(request);
        AuditParameters.validateQuery(query, true);
        var page = logs.search(actor, AuditParameters.filters(query::getFirst),
                AuditParameters.pageNumber(query.getFirst("page"), 0),
                AuditParameters.pageNumber(query.getFirst("pageSize"), 20));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(page);
    }

    @GetMapping("/{auditLogId:[0-9a-fA-F-]+}")
    ResponseEntity<AuditEvent.Detail> detail(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                            @PathVariable String auditLogId, HttpServletRequest request,
                                            @RequestParam MultiValueMap<String, String> query) {
        AuthBrowserOrigin.requireSameOrigin(request);
        AuditParameters.validateQuery(query, false);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(logs.detail(actor, AuditParameters.id(auditLogId)));
    }

    @PostMapping(path = "/export", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Receipt> requestExport(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                          HttpServletRequest request, InputStream input,
                                          @RequestParam MultiValueMap<String, String> query) {
        AuthBrowserOrigin.requireSameOrigin(request);
        AuditParameters.validateQuery(query, false);
        var keys = Collections.list(request.getHeaders("Idempotency-Key"));
        if (keys.size() != 1) {
            throw AuditFilters.invalid();
        }

        JsonNode body = readExportBody(input);
        if (!"CSV".equals(body.path("format").asText())) {
            throw AuditFilters.invalid();
        }
        var accepted = exports.request(actor, AuditParameters.filters(name -> {
            var node = body.get(name);
            return node == null ? null : node.asText();
        }), keys.getFirst());
        String path = EXPORT_PATH + accepted.exportId();
        return ResponseEntity.accepted().location(URI.create(path)).cacheControl(CacheControl.noStore())
                .body(new Receipt(accepted.exportId(), accepted.status(), path));
    }

    @GetMapping("/exports/{exportId:[0-9a-fA-F-]+}")
    ResponseEntity<AuditExports.Status> exportStatus(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                     @PathVariable String exportId, HttpServletRequest request,
                                                     @RequestParam MultiValueMap<String, String> query) {
        AuthBrowserOrigin.requireSameOrigin(request);
        AuditParameters.validateQuery(query, false);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(exports.status(actor, AuditParameters.id(exportId)));
    }

    @GetMapping(path = "/exports/{exportId:[0-9a-fA-F-]+}/download", produces = "text/csv")
    ResponseEntity<StreamingResponseBody> download(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                    @PathVariable String exportId, HttpServletRequest request,
                                                    @RequestParam MultiValueMap<String, String> query) {
        AuthBrowserOrigin.requireSameOrigin(request);
        AuditParameters.validateQuery(query, false);
        var download = exports.authorizeDownload(actor, AuditParameters.id(exportId));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(CSV)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename("audit-logs.csv")
                        .build().toString())
                .body(download::writeTo);
    }

    private JsonNode readExportBody(InputStream input) {
        JsonNode body;
        try {
            byte[] bytes = input.readNBytes(MAX_REQUEST_BYTES + 1);
            if (bytes.length > MAX_REQUEST_BYTES) {
                throw AuditFilters.invalid();
            }
            body = json.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(bytes);
        } catch (JacksonException | IOException malformed) {
            throw new ApexBankException("MALFORMED_REQUEST_BODY", HttpStatus.BAD_REQUEST,
                    "Request body is missing or malformed.");
        }
        if (body == null || !body.isObject()) {
            throw AuditFilters.invalid();
        }
        for (var field : body.properties()) {
            if (!(AuditParameters.FILTERS.contains(field.getKey()) || "format".equals(field.getKey()))
                    || !field.getValue().isString() || field.getValue().asText().isBlank()) {
                throw AuditFilters.invalid();
            }
        }
        return body;
    }

    record Receipt(UUID exportId, AuditExports.State status, String statusPath) {}

    static class HttpEnabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return AuthHttpActivation.organization(context.getEnvironment());
        }
    }
}
