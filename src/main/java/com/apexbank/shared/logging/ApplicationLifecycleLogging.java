package com.apexbank.shared.logging;

import java.time.Duration;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Slf4j
@Component
public class ApplicationLifecycleLogging {

    @EventListener(ApplicationReadyEvent.class)
    public void onReady(ApplicationReadyEvent event) {
        Duration elapsed = event.getTimeTaken();
        var entry = log.atInfo()
                .addKeyValue("event", "APPLICATION_READY")
                .addKeyValue("operation", "APPLICATION_STARTUP")
                .addKeyValue("outcome", "SUCCEEDED");
        if (elapsed != null) {
            entry.addKeyValue("durationMs", elapsed.toMillis());
        }
        entry.log("Application context is ready");
    }
}
