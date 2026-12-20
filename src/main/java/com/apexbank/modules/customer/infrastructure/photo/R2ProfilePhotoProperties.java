package com.apexbank.modules.customer.infrastructure.photo;

import java.util.regex.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "apexbank.customer.profile.r2", ignoreInvalidFields = true)
record R2ProfilePhotoProperties(boolean enabled, String accountId, String bucket,
                                String accessKeyId, String secretAccessKey) {
    private static final Pattern ACCOUNT = Pattern.compile("[0-9a-f]{32}");
    private static final Pattern BUCKET = Pattern.compile("[a-z0-9][a-z0-9-]{1,61}[a-z0-9]");
    private static final Pattern ACCESS_KEY = Pattern.compile("[0-9a-fA-F]{32}");
    private static final Pattern SECRET = Pattern.compile("[0-9a-fA-F]{64}");

    boolean usable() {
        return enabled && matches(ACCOUNT, accountId) && matches(BUCKET, bucket)
                && matches(ACCESS_KEY, accessKeyId) && matches(SECRET, secretAccessKey);
    }

    private static boolean matches(Pattern pattern, String value) {
        return value != null && pattern.matcher(value).matches();
    }

    @Override
    public String toString() {
        return "R2ProfilePhotoProperties[REDACTED]";
    }
}
