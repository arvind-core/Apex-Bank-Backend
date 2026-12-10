package com.apexbank.modules.organization.api.management;

import com.apexbank.modules.organization.application.management.ManagerDeactivation;
import com.apexbank.modules.organization.application.management.ReplaceBranchManager;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping(path = "/api/v1/admin", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(AdminManagerManagementController.HttpEnabled.class)
class AdminManagerManagementController {
    private final ReplaceBranchManager replacement;
    private final ManagerDeactivation deactivation;
    private final JsonMapper json;

    AdminManagerManagementController(ReplaceBranchManager replacement, ManagerDeactivation deactivation, JsonMapper json) {
        this.replacement = replacement;
        this.deactivation = deactivation;
        this.json = json;
    }

    @PostMapping(path = "/branches/{branchId}/manager", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<ReplaceBranchManager.Result> replace(@AuthenticationPrincipal AuthenticatedIdentity identity,
            @PathVariable String branchId, HttpServletRequest request, InputStream input) {
        authorizeOrigin(request);
        var body = ManagerManagementRequest.read(json, input, "managerId");
        var result = replacement.replace(identity, ManagerManagementRequest.uuid(branchId),
                ManagerManagementRequest.uuid(body.operation()), body.reason());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    @PostMapping(path = "/managers/{managerId}/deactivation", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<ManagerDeactivation.Scheduled> schedule(@AuthenticationPrincipal AuthenticatedIdentity identity,
            @PathVariable String managerId, HttpServletRequest request, InputStream input) {
        authorizeOrigin(request);
        var body = ManagerManagementRequest.read(json, input, "action");
        if (!"SCHEDULE".equals(body.operation())) {
            throw ManagerManagementRequest.invalid();
        }
        var result = deactivation.schedule(identity, ManagerManagementRequest.uuid(managerId), body.reason());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    private static void authorizeOrigin(HttpServletRequest request) {
        AuthBrowserOrigin.requireSameOrigin(request);
        if (request.getQueryString() != null) {
            throw ManagerManagementRequest.invalid();
        }
    }

    static class HttpEnabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return AuthHttpActivation.organization(context.getEnvironment());
        }
    }
}
