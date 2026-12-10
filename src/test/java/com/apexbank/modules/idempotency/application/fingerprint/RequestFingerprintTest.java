package com.apexbank.modules.idempotency.application.fingerprint;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RequestFingerprintTest {

    private static final String SCHEMA = "TEST_OPERATION:v1";

    private static final UUID REFERENCE = UUID.fromString(
            "12345678-1234-5678-9abc-def012345678"
    );

    @Test
    void identicalInputsProduceIdenticalFingerprints() {
        RequestFingerprint first = RequestFingerprint.builder(SCHEMA)
                .uuid("reference", REFERENCE)
                .longValue("amount", 100)
                .bool("enabled", true)
                .build();

        RequestFingerprint second = RequestFingerprint.builder(SCHEMA)
                .uuid("reference", REFERENCE)
                .longValue("amount", 100)
                .bool("enabled", true)
                .build();

        assertThat(first).isEqualTo(second);
        assertThat(first.hashCode()).isEqualTo(second.hashCode());
        assertThat(first.digest()).matches("[0-9a-f]{64}");
    }

    @Test
    void registrationFingerprintMatchesVersionOneContract() {
        RequestFingerprint fingerprint = RequestFingerprint
                .builder("REGISTRATION_COMPLETION:v1")
                .uuid("verificationChallengeId", REFERENCE)
                .build();

        assertThat(fingerprint.digest()).isEqualTo(
                "6c525f953efbd4f2bccacde0911443526"
                        + "3f4c4f498cfbd34ecbed9505b4d8aaa"
        );
    }

    @Test
    void fieldInsertionOrderDoesNotAffectFingerprint() {
        RequestFingerprint first = RequestFingerprint.builder(SCHEMA)
                .text("description", "sample")
                .uuid("reference", REFERENCE)
                .longValue("amount", 100)
                .build();

        RequestFingerprint second = RequestFingerprint.builder(SCHEMA)
                .longValue("amount", 100)
                .uuid("reference", REFERENCE)
                .text("description", "sample")
                .build();

        assertThat(first).isEqualTo(second);
    }

    @Test
    void changedFieldValueChangesFingerprint() {
        RequestFingerprint first = RequestFingerprint.builder(SCHEMA)
                .longValue("amount", 100)
                .build();

        RequestFingerprint second = RequestFingerprint.builder(SCHEMA)
                .longValue("amount", 101)
                .build();

        assertThat(first.digest()).isNotEqualTo(second.digest());
    }

    @Test
    void schemaVersionSeparatesFingerprints() {
        RequestFingerprint first = RequestFingerprint
                .builder("TEST_OPERATION:v1")
                .uuid("reference", REFERENCE)
                .build();

        RequestFingerprint second = RequestFingerprint
                .builder("TEST_OPERATION:v2")
                .uuid("reference", REFERENCE)
                .build();

        assertThat(first.digest()).isNotEqualTo(second.digest());
    }

    @Test
    void differentFieldNamesProduceDifferentFingerprints() {
        RequestFingerprint first = RequestFingerprint.builder(SCHEMA)
                .uuid("source", REFERENCE)
                .build();

        RequestFingerprint second = RequestFingerprint.builder(SCHEMA)
                .uuid("destination", REFERENCE)
                .build();

        assertThat(first.digest()).isNotEqualTo(second.digest());
    }

    @Test
    void fieldTypesAreNotInterchangeable() {
        RequestFingerprint text = RequestFingerprint.builder(SCHEMA)
                .text("value", "100")
                .build();

        RequestFingerprint integer = RequestFingerprint.builder(SCHEMA)
                .longValue("value", 100)
                .build();

        RequestFingerprint decimal = RequestFingerprint.builder(SCHEMA)
                .decimal("value", new BigDecimal("100"))
                .build();

        assertThat(text.digest()).isNotEqualTo(integer.digest());
        assertThat(text.digest()).isNotEqualTo(decimal.digest());
        assertThat(integer.digest()).isNotEqualTo(decimal.digest());
    }

    @Test
    void fieldBoundariesPreventAmbiguousEncoding() {
        RequestFingerprint first = RequestFingerprint.builder(SCHEMA)
                .text("first", "ab")
                .text("second", "c")
                .build();

        RequestFingerprint second = RequestFingerprint.builder(SCHEMA)
                .text("first", "a")
                .text("second", "bc")
                .build();

        assertThat(first.digest()).isNotEqualTo(second.digest());
    }

    @Test
    void equivalentDecimalValuesProduceSameFingerprint() {
        RequestFingerprint first = RequestFingerprint.builder(SCHEMA)
                .decimal("amount", new BigDecimal("100.00"))
                .build();

        RequestFingerprint second = RequestFingerprint.builder(SCHEMA)
                .decimal("amount", new BigDecimal("100.0000"))
                .build();

        RequestFingerprint third = RequestFingerprint.builder(SCHEMA)
                .decimal("amount", new BigDecimal("1E+2"))
                .build();

        assertThat(first).isEqualTo(second);
        assertThat(first).isEqualTo(third);
    }

    @Test
    void absentEmptyAndOmittedFieldsAreDifferent() {
        RequestFingerprint absent = RequestFingerprint.builder(SCHEMA)
                .absent("description")
                .build();

        RequestFingerprint empty = RequestFingerprint.builder(SCHEMA)
                .text("description", "")
                .build();

        RequestFingerprint omitted = RequestFingerprint.builder(SCHEMA)
                .build();

        assertThat(absent.digest()).isNotEqualTo(empty.digest());
        assertThat(absent.digest()).isNotEqualTo(omitted.digest());
        assertThat(empty.digest()).isNotEqualTo(omitted.digest());
    }

    @Test
    void duplicateFieldNamesAreRejected() {
        assertThatThrownBy(() -> RequestFingerprint.builder(SCHEMA)
                .text("value", "first")
                .longValue("value", 100)
                .build())
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void malformedUnicodeIsRejected() {
        String malformed = String.valueOf((char) 0xD800);

        assertThatThrownBy(() -> RequestFingerprint.builder(SCHEMA)
                .text("value", malformed)
                .build())
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void invalidSchemaAndFieldNamesAreRejected() {
        assertThatThrownBy(() -> RequestFingerprint.builder(" ")
                .build())
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> RequestFingerprint.builder(SCHEMA)
                .text("invalid field name", "value")
                .build())
                .isInstanceOf(IllegalArgumentException.class);
    }
}