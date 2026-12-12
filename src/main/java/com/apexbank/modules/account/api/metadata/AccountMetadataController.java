package com.apexbank.modules.account.api.metadata;

import com.apexbank.modules.account.api.AccountHttpEnabled;
import com.apexbank.modules.account.application.metadata.ReadAccountMetadata;
import com.apexbank.modules.account.application.metadata.ReadAccountMetadata.AccountTypes;
import com.apexbank.modules.account.application.metadata.ReadAccountMetadata.BranchOptions;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
@RequestMapping(path = "/api/v1", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(AccountHttpEnabled.class)
class AccountMetadataController {
    private final ReadAccountMetadata metadata;

    @GetMapping("/account-types")
    ResponseEntity<AccountTypes> accountTypes(@AuthenticationPrincipal AuthenticatedIdentity identity,
            HttpServletRequest request, @RequestParam MultiValueMap<String, String> query) {
        AuthBrowserOrigin.requireSameOrigin(request);
        if (!query.isEmpty()) {
            throw invalidQuery();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(metadata.accountTypes(identity));
    }

    @GetMapping("/branches")
    ResponseEntity<BranchOptions> activeBranches(@AuthenticationPrincipal AuthenticatedIdentity identity,
            HttpServletRequest request, @RequestParam MultiValueMap<String, String> query) {
        AuthBrowserOrigin.requireSameOrigin(request);
        if (query.size() != 1 || !List.of("ACTIVE").equals(query.get("status"))) {
            throw invalidQuery();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(metadata.activeBranches(identity));
    }

    private static ApexBankException invalidQuery() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid account metadata query.");
    }
}
