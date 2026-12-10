package com.apexbank.modules.organization.api.query;

import com.apexbank.shared.security.AuthHttpActivation;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

class OrganizationReadHttpEnabled implements Condition {
    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        return AuthHttpActivation.organization(context.getEnvironment());
    }
}
