package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.domain.otp.OtpChallenge;

import java.util.UUID;

import org.springframework.context.ApplicationContext;

public final class OtpConsumerTestAccess {

    private final OtpChallengeConsumer consumer;

    public OtpConsumerTestAccess(
            ApplicationContext applicationContext
    ) {

        this.consumer = applicationContext.getBean(
                OtpChallengeConsumer.class
        );
    }

    public OtpChallenge lockVerifiedRegistration(
            UUID reference
    ) {

        return consumer.lockVerifiedRegistration(
                reference
        );
    }

    public void bindRegistrationCompletion(
            UUID reference,
            String expectedFingerprint,
            String completionKeyDigest
    ) {

        consumer.bindRegistrationCompletion(
                reference,
                expectedFingerprint,
                completionKeyDigest
        );
    }

    public void consumeBoundRegistration(
            UUID reference,
            String expectedFingerprint,
            String completionKeyDigest
    ) {

        consumer.consumeBoundRegistration(
                reference,
                expectedFingerprint,
                completionKeyDigest
        );
    }
}