package com.apexbank.modules.organization.api.branch;

import com.apexbank.modules.organization.application.branch.CreateBranch;
import com.apexbank.modules.organization.application.branch.CreatedBranch;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;
import java.util.Collections;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping(path = "/api/v1/admin/branches", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(AdminBranchController.HttpEnabled.class)
class AdminBranchController {
    private final CreateBranch creation;
    private final JsonMapper json;

    AdminBranchController(CreateBranch creation, JsonMapper json) {
        this.creation = creation;
        this.json = json;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<CreatedBranch> create(@AuthenticationPrincipal AuthenticatedIdentity identity,
                                         HttpServletRequest request, InputStream input,
                                         @RequestParam MultiValueMap<String, String> parameters) {
        AuthBrowserOrigin.requireSameOrigin(request);
        if (!parameters.isEmpty()) {
            throw BranchCreationRequest.invalid();
        }
        var headers = Collections.list(request.getHeaders("Idempotency-Key"));
        String key = headers.size() == 1 ? headers.getFirst() : null;
        var body = BranchCreationRequest.read(json, input);
        var created = creation.create(identity, key, body.code(), body.name(), body.address(), body.managerId());
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(created);
    }

    static class HttpEnabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return AuthHttpActivation.organization(context.getEnvironment());
        }
    }
}
