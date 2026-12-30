package com.apexbank.modules.statement.application;

import com.apexbank.modules.statement.domain.StatementObject;
import com.apexbank.modules.statement.domain.StatementObject.Destination;
import java.util.Optional;

public interface StatementStorage {
    Optional<Destination> destination();
    void put(StatementObject object, byte[] contents);
    /** Returns the verified bytes, or empty when the provider confirms the exact object is missing. */
    Optional<byte[]> get(StatementObject object);
    void delete(StatementObject object);

    sealed class Unavailable extends RuntimeException permits IntegrityFailure {
        public Unavailable() {
            this("Statement storage is temporarily unavailable.");
        }

        private Unavailable(String message) {
            super(message);
        }
    }

    final class IntegrityFailure extends Unavailable {
        public IntegrityFailure() {
            super("Statement content could not be verified.");
        }
    }
}
