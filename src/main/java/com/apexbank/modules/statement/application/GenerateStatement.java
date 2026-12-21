package com.apexbank.modules.statement.application;

import com.apexbank.modules.statement.domain.StatementRequest.Failure;
import com.apexbank.modules.statement.domain.StatementRequest.Format;
import com.apexbank.modules.statement.infrastructure.StatementFiles;
import com.apexbank.modules.statement.infrastructure.StatementProjection;
import com.apexbank.modules.statement.infrastructure.StatementWorkStore.Lease;
import java.time.Clock;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class GenerateStatement {
    private final StatementProjection projection;
    private final Clock clock;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 15)
    public Optional<File> generate(Lease lease) {
        return projection.report(lease, clock.instant()).map(report ->
                new File(report.format(), StatementFiles.render(report, sink -> projection.stream(report, sink))));
    }

    public record File(Format format, byte[] bytes) {
        @Override public String toString() { return "StatementFile[REDACTED]"; }
    }

    public static final class GenerationFailure extends RuntimeException {
        private final Failure failure;

        public GenerationFailure(Failure failure) {
            super(failure == Failure.STATEMENT_LIMIT_EXCEEDED
                    ? "Statement exceeds the generation limits. Request a shorter date range."
                    : "Statement generation failed.");
            this.failure = failure;
        }

        public Failure failure() {
            return failure;
        }
    }
}
