package com.apexbank.modules.statement.domain;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Optional;

public final class StatementChecksum {
    private static final int LENGTH = 32;
    private final byte[] digest;

    private StatementChecksum(byte[] digest) {
        this.digest = digest;
    }

    public static Optional<StatementChecksum> read(byte[] persisted) {
        if (persisted == null || persisted.length != LENGTH) {
            return Optional.empty();
        }
        return Optional.of(new StatementChecksum(persisted.clone()));
    }

    public static StatementChecksum compute(byte[] contents) {
        return new StatementChecksum(hash(contents));
    }

    public byte[] bytes() {
        return digest.clone();
    }

    public boolean matches(byte[] contents) {
        return MessageDigest.isEqual(digest, hash(contents));
    }

    private static byte[] hash(byte[] contents) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(contents);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is unavailable", unavailable);
        }
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof StatementChecksum checksum && MessageDigest.isEqual(digest, checksum.digest);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(digest);
    }

    @Override
    public String toString() {
        return "StatementChecksum[REDACTED]";
    }
}
