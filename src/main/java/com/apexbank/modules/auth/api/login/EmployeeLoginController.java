package com.apexbank.modules.auth.api.login;

import com.apexbank.modules.auth.api.security.AuthRequestBody;
import com.apexbank.modules.auth.api.security.OtpClientIpResolver;
import com.apexbank.modules.auth.application.login.LoginHttpOperations;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.EmployeeAuthHttpEnabled;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import static com.apexbank.modules.auth.api.login.LoginController.authenticated;
import static com.apexbank.modules.auth.api.login.LoginController.reference;
import static com.apexbank.modules.auth.api.login.LoginController.requiredString;

@RestController
@RequestMapping(path = "/api/v1/auth/employee", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(EmployeeAuthHttpEnabled.class)
class EmployeeLoginController {
    private final LoginHttpOperations login;
    private final OtpClientIpResolver clientIp;

    EmployeeLoginController(LoginHttpOperations login, OtpClientIpResolver clientIp) {
        this.login = login;
        this.clientIp = clientIp;
    }

    @PostMapping(path = "/login", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<LoginHttpOperations.Challenge> initiate(@RequestBody LoginController.Credentials body,
                                                            HttpServletRequest request) {
        AuthBrowserOrigin.requireSameOrigin(request);
        var result = login.initiateEmployee(requiredString(body.loginId()), requiredString(body.password()),
                clientIp.resolve(request));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    @PostMapping(path = "/verify-second-factor", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<LoginController.AuthenticationResponse> complete(@RequestBody LoginController.SecondFactor body,
                                                                      HttpServletRequest request) {
        AuthBrowserOrigin.requireSameOrigin(request);
        return authenticated(login.completeEmployee(reference(requiredString(body.challengeId())),
                requiredString(body.code()), clientIp.resolve(request)));
    }

    @PostMapping("/challenges/{challengeId}/resend")
    ResponseEntity<LoginHttpOperations.Challenge> resend(@PathVariable("challengeId") String challengeId,
                                                          HttpServletRequest request) {
        AuthBrowserOrigin.requireSameOrigin(request);
        AuthRequestBody.requireEmpty(request, "The resend endpoint does not accept a request body.");
        var result = login.resendEmployee(reference(challengeId), clientIp.resolve(request));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }
}
