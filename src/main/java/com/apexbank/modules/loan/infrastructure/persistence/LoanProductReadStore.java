package com.apexbank.modules.loan.infrastructure.persistence;

import com.apexbank.modules.loan.domain.LoanProductDetails;
import com.apexbank.modules.loan.domain.LoanTerms;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class LoanProductReadStore {
    private static final String COLUMNS = """
            id, code, name, description, active, version, created_at, updated_at, minimum_amount, maximum_amount,
            annual_interest_rate, minimum_tenure_months, maximum_tenure_months, processing_fee_rate,
            early_closure_fee_rate, minimum_age, maximum_age, minimum_trust_score, overdue_fee
            """;
    private final JdbcClient jdbc;

    public Optional<LoanProductDetails> find(UUID id) {
        return jdbc.sql("select " + COLUMNS + " from loan_product where id = :id")
                .param("id", id).query(LoanProductReadStore::details).optional();
    }

    public List<LoanProductDetails> list(Boolean active, int limit, long offset) {
        String where = active == null ? "" : " where active = :active";
        var query = jdbc.sql("select " + COLUMNS + " from loan_product" + where
                + " order by code limit :limit offset :offset").param("limit", limit).param("offset", offset);
        if (active != null) {
            query.param("active", active);
        }
        return query.query(LoanProductReadStore::details).list();
    }

    private static LoanProductDetails details(ResultSet row, int index) throws SQLException {
        var terms = terms(row);
        return new LoanProductDetails(row.getObject("id", UUID.class), row.getString("code"), row.getString("name"),
                row.getString("description"), row.getBoolean("active"), row.getLong("version"), terms,
                row.getTimestamp("created_at").toInstant(), row.getTimestamp("updated_at").toInstant());
    }

    static LoanTerms terms(ResultSet row) throws SQLException {
        return new LoanTerms(row.getBigDecimal("minimum_amount"), row.getBigDecimal("maximum_amount"),
                row.getBigDecimal("annual_interest_rate"), row.getInt("minimum_tenure_months"),
                row.getInt("maximum_tenure_months"), row.getBigDecimal("processing_fee_rate"),
                row.getBigDecimal("early_closure_fee_rate"), row.getInt("minimum_age"), row.getInt("maximum_age"),
                row.getInt("minimum_trust_score"), row.getBigDecimal("overdue_fee"));
    }
}
