package com.apexbank.modules.auth.application.login;

import com.apexbank.modules.auth.application.identity.VerifiedLoginState;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.shared.exception.ApexBankException;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "apexbank.auth.login.enabled", havingValue = "true")
public class EmployeeCurrentPasswordVerification {
    private final LoginService login;

    EmployeeCurrentPasswordVerification(LoginService login) {
        this.login = login;
    }

    public Evidence reverify(UUID actorId, UserRole role, String loginId, String password, String trustedIp) {
        try {
            return new Evidence(login.verifyEmployeePassword(actorId, role, loginId, password, trustedIp));
        } catch (ApexBankException failure) {
            if ("AUTHENTICATION_FAILED".equals(failure.getErrorCode()) || "VALIDATION_FAILED".equals(failure.getErrorCode())) {
                throw new ApexBankException("CURRENT_PASSWORD_INVALID", HttpStatus.BAD_REQUEST, "The current password is invalid.");
            }
            throw failure;
        }
    }

    public static final class Evidence {
        private final VerifiedLoginState credential;

        private Evidence(VerifiedLoginState credential) {
            this.credential = credential;
        }

        public boolean matches(UserAccount account) { return credential.matches(account); }

        @Override public String toString() { return "EmployeeCurrentPasswordEvidence[REDACTED]"; }
    }
}
