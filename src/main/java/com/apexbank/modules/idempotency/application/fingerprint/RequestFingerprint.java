package com.apexbank.modules.idempotency.application.fingerprint;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

public final class RequestFingerprint {

    private static final String ENCODING_VERSION =
            "APEXBANK_IDEMPOTENCY_FINGERPRINT_V1";

    private static final Pattern NAME_PATTERN =
            Pattern.compile("[A-Za-z0-9_.:-]{1,128}");

    private final String digest;

    private RequestFingerprint(String digest) {
        this.digest = digest;
    }

    public String digest() {
        return digest;
    }

    public static Builder builder(String schema) {
        return new Builder(schema);
    }

    @Override
    public boolean equals(Object other) {

        return other instanceof RequestFingerprint fingerprint
                && digest.equals(fingerprint.digest);
    }

    @Override
    public int hashCode() {
        return digest.hashCode();
    }

    public static final class Builder {

        private final String schema;

        private final Map<String, Field> fields =
                new TreeMap<>();

        private Builder(String schema) {
            this.schema = requireValidName(schema);
        }

        public Builder text(String name, String value) {

            return add(
                    name,
                    (byte) 1,
                    encodeText(value)
            );
        }

        public Builder uuid(String name, UUID value) {

            Objects.requireNonNull(value, "UUID is required");

            byte[] bytes = ByteBuffer.allocate(16)
                    .putLong(value.getMostSignificantBits())
                    .putLong(value.getLeastSignificantBits())
                    .array();

            return add(name, (byte) 2, bytes);
        }

        public Builder longValue(String name, long value) {

            byte[] bytes = ByteBuffer.allocate(Long.BYTES)
                    .putLong(value)
                    .array();

            return add(name, (byte) 3, bytes);
        }

        public Builder bool(String name, boolean value) {

            return add(
                    name,
                    (byte) 4,
                    new byte[]{(byte) (value ? 1 : 0)}
            );
        }

        public Builder decimal(String name, BigDecimal value) {

            Objects.requireNonNull(
                    value,
                    "Decimal value is required"
            );

            BigDecimal normalized = value.stripTrailingZeros();

            return add(
                    name,
                    (byte) 5,
                    encodeText(normalized.toString())
            );
        }

        public Builder absent(String name) {

            return add(
                    name,
                    (byte) 6,
                    new byte[0]
            );
        }

        private Builder add(
                String name,
                byte type,
                byte[] value
        ) {

            requireValidName(name);

            if (fields.putIfAbsent(
                    name,
                    new Field(type, value)
            ) != null) {

                throw new IllegalArgumentException(
                        "Duplicate fingerprint field"
                );
            }

            return this;
        }

        public RequestFingerprint build() {

            MessageDigest digest = sha256();

            putBytes(digest, encodeText(ENCODING_VERSION));
            putBytes(digest, encodeText(schema));

            putInt(digest, fields.size());

            for (Map.Entry<String, Field> entry
                    : fields.entrySet()) {

                putBytes(
                        digest,
                        encodeText(entry.getKey())
                );

                Field field = entry.getValue();

                digest.update(field.type());

                putBytes(digest, field.value());
            }

            return new RequestFingerprint(
                    HexFormat.of().formatHex(digest.digest())
            );
        }
    }

    private record Field(
            byte type,
            byte[] value
    ) {
    }

    private static String requireValidName(String name) {

        if (name == null
                || !NAME_PATTERN.matcher(name).matches()) {

            throw new IllegalArgumentException(
                    "Invalid fingerprint schema or field name"
            );
        }

        return name;
    }

    private static byte[] encodeText(String value) {

        Objects.requireNonNull(
                value,
                "Fingerprint text is required"
        );

        try {

            ByteBuffer encoded = StandardCharsets.UTF_8
                    .newEncoder()
                    .encode(CharBuffer.wrap(value));

            byte[] bytes = new byte[encoded.remaining()];

            encoded.get(bytes);

            return bytes;

        } catch (CharacterCodingException exception) {

            throw new IllegalArgumentException(
                    "Fingerprint text contains invalid Unicode"
            );
        }
    }

    private static void putInt(
            MessageDigest digest,
            int value
    ) {

        digest.update(
                ByteBuffer.allocate(Integer.BYTES)
                        .putInt(value)
                        .array()
        );
    }

    private static void putBytes(
            MessageDigest digest,
            byte[] bytes
    ) {

        putInt(digest, bytes.length);

        digest.update(bytes);
    }

    private static MessageDigest sha256() {

        try {

            return MessageDigest.getInstance("SHA-256");

        } catch (NoSuchAlgorithmException exception) {

            throw new IllegalStateException(
                    "SHA-256 is unavailable",
                    exception
            );
        }
    }
}