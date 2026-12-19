package com.apexbank.modules.organization.api.branch;

import com.apexbank.modules.organization.application.decommission.BranchDecommissioning;
import com.apexbank.modules.organization.application.decommission.BranchDecommissioning.Accepted;
import com.apexbank.modules.organization.application.decommission.BranchDecommissioning.Status;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.Collections;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping(path = BranchDecommissionController.PATH, produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(AdminBranchController.HttpEnabled.class)
class BranchDecommissionController {
    static final String PATH = "/api/v1/admin/branches/{branchId}/decommission";
    private static final int MAX_BODY_BYTES = 8192;

    private final BranchDecommissioning service;
    private final JsonMapper json;

    BranchDecommissionController(BranchDecommissioning service, JsonMapper json) {
        this.service = service;
        this.json = json;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Accepted> schedule(@AuthenticationPrincipal AuthenticatedIdentity identity, @PathVariable UUID branchId,
                                      HttpServletRequest request, InputStream input) {
        AuthBrowserOrigin.requireSameOrigin(request);
        requireNoQuery(request);
        var headers = Collections.list(request.getHeaders("Idempotency-Key"));
        var body = read(input);
        var accepted = service.schedule(identity, branchId, body.destination(), body.reason(),
                headers.size() == 1 ? headers.getFirst() : null);
        var location = URI.create(PATH.replace("{branchId}", branchId.toString()) + "/" + accepted.operationId());
        return ResponseEntity.accepted().location(location).cacheControl(CacheControl.noStore()).body(accepted);
    }

    @GetMapping("/{operationId}")
    ResponseEntity<Status> status(@AuthenticationPrincipal AuthenticatedIdentity identity, @PathVariable UUID branchId,
                                  @PathVariable UUID operationId, HttpServletRequest request) {
        requireNoQuery(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.status(identity, branchId, operationId));
    }

    private Request read(InputStream input) {
        try {
            byte[] content = input.readNBytes(MAX_BODY_BYTES + 1);
            if (content.length > MAX_BODY_BYTES) {
                throw invalid();
            }
            JsonNode body = json.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(content);
            if (body == null || !body.isObject() || body.size() != 2
                    || !body.path("destinationBranchId").isString() || !body.path("reason").isString()) {
                throw invalid();
            }
            String raw = body.path("destinationBranchId").stringValue();
            UUID destination = UUID.fromString(raw);
            if (!destination.toString().equalsIgnoreCase(raw)) {
                throw invalid();
            }
            return new Request(destination, body.path("reason").stringValue());
        } catch (IOException | JacksonException | IllegalArgumentException malformed) {
            throw invalid();
        }
    }

    private static void requireNoQuery(HttpServletRequest request) {
        if (request.getQueryString() != null) {
            throw invalid();
        }
    }

    private static ApexBankException invalid() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid decommissioning request.");
    }

    private record Request(UUID destination, String reason) {}
}
