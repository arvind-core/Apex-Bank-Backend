package com.apexbank.modules.organization.application.branch;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("apexbank.organization")
record BranchCreationProperties(Duration branchCreationRetention) {
}
