package dev.hermit.reef.conch;

import dev.hermit.common.validate.ConchValidator;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionSynchronizationManager;

record ConchIconRow(
        String conch,
        String sha256,
        String contentType,
        int sizeBytes,
        int width,
        int height,
        String updatedBy,
        Instant updatedAt) {
}

@Repository
class ConchIconRepository {

    private static final String COLUMNS =
            "SELECT conch, sha256, content_type, size_bytes, width, height, updated_by, updated_at "
                    + "FROM hermit_conch_icons ";

    private static final RowMapper<ConchIconRow> ROWS = (rs, rowNum) -> new ConchIconRow(
            rs.getString("conch"),
            rs.getString("sha256"),
            rs.getString("content_type"),
            rs.getInt("size_bytes"),
            rs.getInt("width"),
            rs.getInt("height"),
            rs.getString("updated_by"),
            rs.getTimestamp("updated_at").toInstant());

    private final JdbcTemplate jdbc;

    ConchIconRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Optional<ConchIconRow> find(String conch) {
        if (!ConchValidator.isConchName(conch)) {
            return Optional.empty();
        }
        return jdbc.query(COLUMNS + "WHERE conch = ?", ROWS, conch).stream()
                .filter(row -> conch.equals(row.conch()))
                .findFirst();
    }

    Optional<ConchIconRow> lock(String conch) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("icon lock requires a transaction");
        }
        if (!ConchValidator.isConchName(conch)) {
            return Optional.empty();
        }
        return jdbc.query(COLUMNS + "WHERE conch = ? FOR UPDATE", ROWS, conch).stream()
                .filter(row -> conch.equals(row.conch()))
                .findFirst();
    }

    Map<String, String> allHashes() {
        Map<String, String> map = new HashMap<>();
        jdbc.query("SELECT conch, sha256 FROM hermit_conch_icons", rs -> {
            String conch = rs.getString("conch");
            String sha256 = rs.getString("sha256");
            if (conch != null && sha256 != null) {
                map.put(conch, sha256);
            }
        });
        return map;
    }

    void upsert(ConchIconRow row) {
        int updated = updateRow(row);
        if (updated > 0) {
            return;
        }
        try {
            jdbc.update(
                    "INSERT INTO hermit_conch_icons "
                            + "(conch, sha256, content_type, size_bytes, width, height, updated_by, updated_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                    row.conch(),
                    row.sha256(),
                    row.contentType(),
                    row.sizeBytes(),
                    row.width(),
                    row.height(),
                    row.updatedBy(),
                    Timestamp.from(row.updatedAt()));
        } catch (DuplicateKeyException ex) {
            updateRow(row);
        }
    }

    int delete(String conch) {
        if (!ConchValidator.isConchName(conch)) {
            return 0;
        }
        return jdbc.update("DELETE FROM hermit_conch_icons WHERE conch = ?", conch);
    }

    private int updateRow(ConchIconRow row) {
        return jdbc.update(
                "UPDATE hermit_conch_icons "
                        + "SET sha256 = ?, content_type = ?, size_bytes = ?, width = ?, height = ?, "
                        + "updated_by = ?, updated_at = ? "
                        + "WHERE conch = ?",
                row.sha256(),
                row.contentType(),
                row.sizeBytes(),
                row.width(),
                row.height(),
                row.updatedBy(),
                Timestamp.from(row.updatedAt()),
                row.conch());
    }
}
