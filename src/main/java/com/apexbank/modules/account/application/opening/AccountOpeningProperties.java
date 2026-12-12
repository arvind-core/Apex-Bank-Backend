package com.apexbank.modules.account.application.opening;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("apexbank.account")
record AccountOpeningProperties(Duration openingRetention) {}
