package com.apexbank.modules.statement.application;

import com.apexbank.modules.statement.domain.StatementObject;
import com.apexbank.modules.statement.domain.StatementObject.Destination;
import java.util.Optional;

public interface StatementStorage {
    Optional<Destination> destination();
    void put(StatementObject object, byte[] contents);
    Optional<byte[]> get(StatementObject object);
    void delete(StatementObject object);

    final class Unavailable extends RuntimeException {
        public Unavailable() {
            super("Statement storage is temporarily unavailable.");
        }
    }
}
