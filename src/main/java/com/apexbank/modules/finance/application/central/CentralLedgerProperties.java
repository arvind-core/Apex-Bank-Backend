package com.apexbank.modules.finance.application.central;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("apexbank.finance.central-ledger")
record CentralLedgerProperties(Duration injectionRetention) {
}
