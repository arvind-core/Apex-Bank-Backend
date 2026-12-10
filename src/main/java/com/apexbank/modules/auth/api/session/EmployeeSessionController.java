package com.apexbank.modules.auth.api.session;

import com.apexbank.modules.auth.api.security.OtpClientIpResolver;
import com.apexbank.modules.auth.application.session.SessionService;
import com.apexbank.shared.security.AuthenticatedIdentity;
import com.apexbank.shared.security.EmployeeAuthHttpEnabled;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import static com.apexbank.modules.auth.api.session.SessionController.expectedUserId;
import static com.apexbank.modules.auth.api.session.SessionController.logoutResponse;
import static com.apexbank.modules.auth.api.session.SessionController.readCredential;
import static com.apexbank.modules.auth.api.session.SessionController.rotationResponse;

@RestController
@RequestMapping("/api/v1/auth/employee")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(EmployeeAuthHttpEnabled.class)
class EmployeeSessionController {
    private final SessionService sessions;
    private final OtpClientIpResolver clientIp;

    EmployeeSessionController(SessionService sessions, OtpClientIpResolver clientIp) {
        this.sessions = sessions;
        this.clientIp = clientIp;
    }

    @PostMapping(path = "/refresh", produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<SessionController.AccessResponse> refresh(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                               HttpServletRequest request) {
        var rotated = sessions.rotateEmployee(readCredential(request), expectedUserId(actor), clientIp.resolve(request));
        return rotationResponse(rotated);
    }

    @PostMapping("/logout")
    ResponseEntity<Void> logout(@AuthenticationPrincipal AuthenticatedIdentity actor, HttpServletRequest request) {
        sessions.revokeEmployee(readCredential(request), expectedUserId(actor), clientIp.resolve(request));
        return logoutResponse();
    }
}
