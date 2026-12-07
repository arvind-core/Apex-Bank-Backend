package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.application.registration.context.RegistrationContext;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import static org.mockito.Mockito.*;

/** Test-only access to the real Redis admission spy for the registration resend race. */
public abstract class RegistrationFlowOtpTestSupport {

    @MockitoSpyBean
    private OtpAbuseProtection abuseProtection;

    protected void pauseAfterResendAdmission(
            UUID reference,
            CountDownLatch admitted,
            CountDownLatch proceed
    ) {
        doAnswer(invocation -> {

            invocation.callRealMethod();

            admitted.countDown();

            if (!proceed.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("Resend release timeout");
            }

            return null;

        }).when(abuseProtection).resendRegistration(
                any(RegistrationContext.class),
                eq(reference),
                any(OtpRequestContext.class)
        );
    }
}
