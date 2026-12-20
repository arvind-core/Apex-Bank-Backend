package com.apexbank.modules.dashboard.api;

import com.apexbank.shared.security.AuthHttpActivation;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

final class CustomerDashboardHttpEnabled implements Condition {
    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        return AuthHttpActivation.customerDashboard(context.getEnvironment());
    }
}
