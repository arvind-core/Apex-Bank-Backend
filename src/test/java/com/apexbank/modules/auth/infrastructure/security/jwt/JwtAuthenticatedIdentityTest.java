package com.apexbank.modules.auth.infrastructure.security.jwt;

import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.shared.security.AuthenticatedIdentity;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import static com.apexbank.modules.auth.infrastructure.security.jwt.JwtTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtAuthenticatedIdentityTest {

    @ParameterizedTest
    @EnumSource(UserRole.class)
    void exposesOnlyVerifiedIdentityAndBusinessRole(
            UserRole role
    ) {

        AuthenticatedIdentity identity =
                new JwtAuthenticatedIdentity(USER_ID, role);

        assertThat(identity.userId()).isEqualTo(USER_ID);

        assertThat(identity.getName())
                .isEqualTo(USER_ID.toString());

        assertThat(identity.role())
                .isEqualTo(role.name());
    }

    @ParameterizedTest
    @EnumSource(UserRole.class)
    void mapsExactlyOneBusinessAuthority(UserRole role) {

        var identity =
                new JwtAuthenticatedIdentity(USER_ID, role);

        assertThat(identity.getAuthorities())
                .extracting(GrantedAuthority::getAuthority)
                .containsExactly("ROLE_" + role.name());
    }

    @Test
    void exposesOnlyMinimalPrincipalAttributes() {

        var identity = new JwtAuthenticatedIdentity(
                USER_ID,
                UserRole.CUSTOMER
        );

        assertThat(identity.getAttributes())
                .containsOnlyKeys("sub", "role")
                .containsEntry("sub", USER_ID.toString())
                .containsEntry("role", "CUSTOMER");
    }

    @Test
    void attributesCannotBeModified() {

        var identity = new JwtAuthenticatedIdentity(
                USER_ID,
                UserRole.CUSTOMER
        );

        assertThatThrownBy(() ->
                identity.getAttributes()
                        .put("role", "ADMIN")
        ).isInstanceOf(
                UnsupportedOperationException.class
        );

        assertThat(identity.role())
                .isEqualTo("CUSTOMER");
    }

    @Test
    void authoritiesCannotBeRemoved() {

        var identity = new JwtAuthenticatedIdentity(
                USER_ID,
                UserRole.CUSTOMER
        );

        assertThatThrownBy(() ->
                identity.getAuthorities().clear()
        ).isInstanceOf(
                UnsupportedOperationException.class
        );

        assertThat(identity.getAuthorities())
                .extracting(GrantedAuthority::getAuthority)
                .containsExactly("ROLE_CUSTOMER");
    }

    @Test
    void rejectsMissingUserId() {

        assertThatThrownBy(() ->
                new JwtAuthenticatedIdentity(
                        null,
                        UserRole.CUSTOMER
                )
        ).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsNilUserId() {

        assertThatThrownBy(() ->
                new JwtAuthenticatedIdentity(
                        new UUID(0L, 0L),
                        UserRole.CUSTOMER
                )
        ).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsMissingRole() {

        assertThatThrownBy(() ->
                new JwtAuthenticatedIdentity(USER_ID, null)
        ).isInstanceOf(NullPointerException.class)
                .hasMessage("User role is required");
    }

    @Test
    void principalStringRepresentationIsRedacted() {

        var identity = new JwtAuthenticatedIdentity(
                USER_ID,
                UserRole.ADMIN
        );

        assertThat(identity.toString())
                .isEqualTo(
                        "JwtAuthenticatedIdentity[REDACTED]"
                )
                .doesNotContain(
                        USER_ID.toString(),
                        "ADMIN"
                );
    }

    @ParameterizedTest
    @EnumSource(UserRole.class)
    void springSecurityConverterCreatesExpectedAuthentication(
            UserRole role
    ) {

        String token = tokenOperations(NOW)
                .issueAccessToken(USER_ID, role)
                .tokenValue();

        var jwt = accessDecoder(NOW).decode(token);

        var authentication = new JwtCryptoConfig()
                .jwtAuthenticationConverter()
                .convert(jwt);

        assertThat(authentication).isNotNull();

        assertThat(authentication.isAuthenticated())
                .isTrue();

        assertThat(authentication.getPrincipal())
                .isInstanceOf(
                        JwtAuthenticatedIdentity.class
                );

        var identity = (AuthenticatedIdentity)
                authentication.getPrincipal();

        assertThat(identity.userId()).isEqualTo(USER_ID);

        assertThat(identity.role()).isEqualTo(role.name());

        assertThat(authentication.getName())
                .isEqualTo(USER_ID.toString());

        assertThat(authentication.getAuthorities())
                .extracting(GrantedAuthority::getAuthority)
                .containsExactlyInAnyOrder(
                        "ROLE_" + role.name(),
                        "FACTOR_BEARER"
                );
    }
}
