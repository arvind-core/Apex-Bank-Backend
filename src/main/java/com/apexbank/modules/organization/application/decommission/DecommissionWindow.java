package com.apexbank.modules.organization.application.decommission;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;

final class DecommissionWindow {
    static final ZoneId ZONE = ZoneId.of("Asia/Kolkata");
    static final LocalTime OPEN = LocalTime.of(2, 0);
    static final LocalTime CLOSE = LocalTime.of(4, 0);

    private DecommissionWindow() {}

    static Instant end(Instant opening) {
        return opening.atZone(ZONE).toLocalDate().atTime(CLOSE).atZone(ZONE).toInstant();
    }

    static boolean isOpening(Instant instant) {
        return instant.atZone(ZONE).toLocalTime().equals(OPEN);
    }

    static Instant nextOpening(Instant after) {
        var opening = after.atZone(ZONE).toLocalDate().atTime(OPEN).atZone(ZONE);
        return (after.isBefore(opening.toInstant()) ? opening : opening.plusDays(1)).toInstant();
    }
}
