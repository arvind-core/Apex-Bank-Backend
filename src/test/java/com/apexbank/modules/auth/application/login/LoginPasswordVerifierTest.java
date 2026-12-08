package com.apexbank.modules.auth.application.login;

import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.PasswordEncoderConfig;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import org.slf4j.LoggerFactory;

import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class LoginPasswordVerifierTest {

    private static final String LOGIN_ID =
            "private-customer@example.com";

    private static final String PASSWORD =
            "  private-password-😀  ";

    private static final PasswordEncoder REAL_ENCODER =
            new PasswordEncoderConfig()
                    .passwordEncoder();

    private static final String STORED_HASH =
            REAL_ENCODER.encode(PASSWORD);

    private static final String DUMMY_HASH =
            REAL_ENCODER.encode(
                    "test-only-dummy-password"
            );

    private static final LoginCredentials CREDENTIALS =
            new LoginCredentials(
                    LOGIN_ID,
                    PASSWORD
            );

    private PasswordEncoder encoder;

    private LoginPasswordVerifier verifier;

    @BeforeEach
    void setUp() {

        encoder = mock(PasswordEncoder.class);

        when(encoder.encode(anyString()))
                .thenReturn(DUMMY_HASH);

        verifier = new LoginPasswordVerifier(
                encoder
        );

        clearInvocations(encoder);
    }

    @Test
    void verifiesActualArgon2idCredentialsWithoutModification() {

        var realVerifier =
                new LoginPasswordVerifier(
                        REAL_ENCODER
                );

        assertThat(
                realVerifier.matches(
                        CREDENTIALS,
                        STORED_HASH
                )
        ).isTrue();

        assertThat(
                realVerifier.matches(

                        new LoginCredentials(
                                LOGIN_ID,
                                PASSWORD.strip()
                        ),

                        STORED_HASH
                )
        ).isFalse();

        String spaces = " ".repeat(12);

        String spacesHash =
                REAL_ENCODER.encode(spaces);

        assertThat(
                realVerifier.matches(

                        new LoginCredentials(
                                LOGIN_ID,
                                spaces
                        ),

                        spacesHash
                )
        ).isTrue();

        String shortPassword = "abc";

        String shortHash =
                REAL_ENCODER.encode(shortPassword);

        assertThat(
                realVerifier.matches(

                        new LoginCredentials(
                                LOGIN_ID,
                                shortPassword
                        ),

                        shortHash
                )
        ).isTrue();
    }

    @Test
    void knownIdentityUsesStoredHashAndPreservesMatchResult() {

        when(encoder.matches(
                PASSWORD,
                STORED_HASH
        )).thenReturn(true, false);

        assertThat(
                verifier.matches(
                        CREDENTIALS,
                        STORED_HASH
                )
        ).isTrue();

        assertThat(
                verifier.matches(
                        CREDENTIALS,
                        STORED_HASH
                )
        ).isFalse();

        verify(
                encoder,
                org.mockito.Mockito.times(2)
        ).matches(
                PASSWORD,
                STORED_HASH
        );
    }

    @Test
    void unknownIdentityPerformsDummyVerificationButNeverSucceeds() {

        when(encoder.matches(
                PASSWORD,
                DUMMY_HASH
        )).thenReturn(true);

        assertThat(
                verifier.matches(
                        CREDENTIALS,
                        null
                )
        ).isFalse();

        verify(encoder).matches(
                PASSWORD,
                DUMMY_HASH
        );
    }

    @ParameterizedTest
    @MethodSource("unsupportedHashes")
    void unsupportedStoredHashesUseDummyVerification(
            String unsupportedHash
    ) {

        when(encoder.matches(
                PASSWORD,
                DUMMY_HASH
        )).thenReturn(true);

        assertThat(
                verifier.matches(
                        CREDENTIALS,
                        unsupportedHash
                )
        ).isFalse();

        verify(encoder).matches(
                PASSWORD,
                DUMMY_HASH
        );

        org.mockito.Mockito.verifyNoMoreInteractions(
                encoder
        );
    }

    private static Stream<String> unsupportedHashes() {

        return Stream.of(

                "",

                "not-a-password-hash",

                STORED_HASH.replace(
                        "argon2id",
                        "argon2i"
                ),

                STORED_HASH.replace(
                        "v=19",
                        "v=16"
                ),

                STORED_HASH.replace(
                        "m=19456",
                        "m=2147483647"
                ),

                STORED_HASH.replace(
                        "t=2",
                        "t=1000000"
                ),

                STORED_HASH.replace(
                        "p=1",
                        "p=999"
                ),

                STORED_HASH.substring(
                        0,
                        STORED_HASH.length() - 1
                ),

                STORED_HASH + "=",

                STORED_HASH + "$unexpected"
        );
    }

    @Test
    void malformedHashAndEncoderFailuresDoNotLeakCredentials() {

        Logger logger = (Logger)
                LoggerFactory.getLogger(
                        LoginPasswordVerifier.class
                );

        Level previousLevel = logger.getLevel();

        ListAppender<ILoggingEvent> capture =
                new ListAppender<>();

        capture.setContext(
                logger.getLoggerContext()
        );

        capture.start();

        logger.addAppender(capture);
        logger.setLevel(Level.INFO);

        String malformedHash =
                "private-malformed-hash";

        String providerMessage =
                "private-encoder-diagnostic "
                        + LOGIN_ID
                        + " "
                        + PASSWORD
                        + " "
                        + STORED_HASH;

        try {

            when(encoder.matches(
                    PASSWORD,
                    DUMMY_HASH
            )).thenReturn(false);

            assertThat(
                    verifier.matches(
                            CREDENTIALS,
                            malformedHash
                    )
            ).isFalse();

            when(encoder.matches(
                    PASSWORD,
                    STORED_HASH
            )).thenThrow(
                    new IllegalArgumentException(
                            providerMessage
                    )
            );

            assertThatThrownBy(() ->
                    verifier.matches(
                            CREDENTIALS,
                            STORED_HASH
                    ))
                    .isInstanceOfSatisfying(

                            ApexBankException.class,

                            exception -> {

                                assertThat(
                                        exception.getErrorCode()
                                ).isEqualTo(
                                        "AUTHENTICATION_UNAVAILABLE"
                                );

                                assertThat(exception.getStatus())
                                        .isEqualTo(
                                                HttpStatus.SERVICE_UNAVAILABLE
                                        );

                                assertThat(exception.getCause())
                                        .isNull();

                                assertThat(exception.getDetails())
                                        .isNull();

                                assertThat(exception.getMessage())
                                        .isEqualTo(
                                                "Authentication is "
                                                        + "temporarily unavailable."
                                        );
                            }
                    );

            assertThat(capture.list)
                    .hasSize(2);

            assertThat(capture.list.get(0).getLevel())
                    .isEqualTo(Level.WARN);

            assertThat(capture.list.get(1).getLevel())
                    .isEqualTo(Level.ERROR);

            for (ILoggingEvent event : capture.list) {

                assertThat(event.getThrowableProxy())
                        .isNull();

                String fields =
                        event.getKeyValuePairs()
                                .stream()
                                .map(pair ->
                                        pair.key + "=" + pair.value
                                )
                                .collect(
                                        Collectors.joining(",")
                                );

                assertThat(
                        event.getFormattedMessage()
                                + fields
                )
                        .contains(
                                "event=",
                                "operation=LOGIN_PASSWORD_VERIFICATION",
                                "outcome="
                        )
                        .doesNotContain(

                                LOGIN_ID,

                                PASSWORD,

                                STORED_HASH,

                                DUMMY_HASH,

                                malformedHash,

                                "private-encoder-diagnostic"
                        );
            }

        } finally {

            logger.detachAppender(capture);

            capture.stop();

            logger.setLevel(previousLevel);
        }
    }

    @Test
    void rejectsPasswordMatchingInsideActualTransaction() {

        TransactionSynchronizationManager
                .setActualTransactionActive(true);

        try {

            assertThatThrownBy(() ->
                    verifier.matches(
                            CREDENTIALS,
                            STORED_HASH
                    ))
                    .isInstanceOf(
                            IllegalTransactionStateException.class
                    );

            verifyNoInteractions(encoder);

        } finally {

            TransactionSynchronizationManager
                    .setActualTransactionActive(false);
        }
    }

    @Test
    void rejectsPasswordMatchingDuringActiveSynchronization() {

        TransactionSynchronizationManager
                .initSynchronization();

        try {

            assertThatThrownBy(() ->
                    verifier.matches(
                            CREDENTIALS,
                            null
                    ))
                    .isInstanceOf(
                            IllegalTransactionStateException.class
                    );

            verifyNoInteractions(encoder);

        } finally {

            TransactionSynchronizationManager
                    .clearSynchronization();
        }
    }

    @Test
    void initializationRejectsUnsupportedDummyHash() {

        PasswordEncoder invalidEncoder =
                mock(PasswordEncoder.class);

        when(invalidEncoder.encode(anyString()))
                .thenReturn("invalid-dummy-hash");

        assertThatThrownBy(() ->
                new LoginPasswordVerifier(invalidEncoder))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage(
                        "Login password verifier initialization failed"
                )
                .hasNoCause();
    }

    @Test
    void initializationFailureDoesNotExposeProviderException() {

        PasswordEncoder failingEncoder =
                mock(PasswordEncoder.class);

        when(failingEncoder.encode(anyString()))
                .thenThrow(
                        new IllegalStateException(
                                "private-provider-diagnostic"
                        )
                );

        assertThatThrownBy(() ->
                new LoginPasswordVerifier(failingEncoder))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage(
                        "Login password verifier initialization failed"
                )
                .hasNoCause();
    }
}
