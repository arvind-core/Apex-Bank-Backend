package com.apexbank.modules.auth.domain.identity;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class EmployeePasswordPolicyTest {

    @Test
    void countsUnicodeCodePointsIncludingSupplementaryCharacters() {
        assertThat(EmployeePasswordPolicy.accepts("😀".repeat(15))).isFalse();
        assertThat(EmployeePasswordPolicy.accepts("😀".repeat(16))).isTrue();
        assertThat(EmployeePasswordPolicy.accepts("😀".repeat(128))).isTrue();
        assertThat(EmployeePasswordPolicy.accepts("😀".repeat(129))).isFalse();
    }

    @Test
    void rejectsBlankMalformedAndMissingPasswords() {
        assertThat(EmployeePasswordPolicy.accepts(null)).isFalse();
        assertThat(EmployeePasswordPolicy.accepts("")).isFalse();
        assertThat(EmployeePasswordPolicy.accepts(" \u0085\u00a0\u2003".repeat(4))).isFalse();
        assertThat(EmployeePasswordPolicy.accepts("a".repeat(16) + "\uD800")).isFalse();
        assertThat(EmployeePasswordPolicy.accepts("a".repeat(16) + "\uDC00")).isFalse();
    }

    @Test
    void measuresExactInputWithoutTrimmingNormalizingOrRequiringComposition() {
        assertThat(EmployeePasswordPolicy.accepts(" " + "a".repeat(14) + " ")).isTrue();
        assertThat(EmployeePasswordPolicy.accepts("e\u0301".repeat(8))).isTrue();
        assertThat(EmployeePasswordPolicy.accepts("é".repeat(8))).isFalse();
        assertThat(EmployeePasswordPolicy.accepts(" " + "a".repeat(128))).isFalse();
        assertThat(EmployeePasswordPolicy.accepts("a".repeat(16))).isTrue();
    }
}
