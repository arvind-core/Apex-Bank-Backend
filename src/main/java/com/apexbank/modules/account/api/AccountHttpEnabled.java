package com.apexbank.modules.account.api;

import com.apexbank.shared.security.AuthHttpActivation;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

public class AccountHttpEnabled implements Condition {
    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        return AuthHttpActivation.customerAccounts(context.getEnvironment());
    }
}
