package com.apexbank.modules.auth.application.challenge;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;

/** The timing of the current challenge stage, sampled on the server. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record OtpChallengeTiming(Integer codeLength, Instant resendAvailableAt, Instant serverTime,
                                 Instant consumptionExpiresAt, ResendOutcome resendOutcome) {
    public static OtpChallengeTiming verified(Instant now, Instant consumptionExpiresAt) {
        return new OtpChallengeTiming(null, null, now, consumptionExpiresAt, null);
    }

    public OtpChallengeTiming forResend(boolean codeChanged) {
        boolean withinCooldown = !codeChanged && resendAvailableAt != null && serverTime.isBefore(resendAvailableAt);
        return new OtpChallengeTiming(codeLength, resendAvailableAt, serverTime, consumptionExpiresAt,
                withinCooldown ? ResendOutcome.REUSED : ResendOutcome.REQUESTED);
    }

    public enum ResendOutcome { REUSED, REQUESTED }
}
