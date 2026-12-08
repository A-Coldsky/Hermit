package dev.hermit.reef.conch;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

record ConchReadmeRow(
        String conch,
        String sha256,
        int sizeBytes,
        String updatedBy,
        Instant updatedAt) {
}

@Repository
class ConchReadmeRepository {

    private static final RowMapper<ConchReadmeRow> MAPPER = ConchReadmeRepository::mapRow;

    private final JdbcTemplate jdbc;

    ConchReadmeRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Optional<ConchReadmeRow> find(String conch) {
        List<ConchReadmeRow> rows = jdbc.query(
                "SELECT conch, sha256, size_bytes, updated_by, updated_at FROM hermit_conch_readmes WHERE conch = ?",
                MAPPER,
                conch);
        return rows.stream().findFirst();
    }

    Optional<ConchReadmeRow> lock(String conch) {
        List<ConchReadmeRow> rows = jdbc.query(
                "SELECT conch, sha256, size_bytes, updated_by, updated_at "
                        + "FROM hermit_conch_readmes WHERE conch = ? FOR UPDATE",
                MAPPER,
                conch);
        return rows.stream().findFirst();
    }

    Map<String, String> allHashes() {
        Map<String, String> hashes = new LinkedHashMap<>();
        jdbc.query("SELECT conch, sha256 FROM hermit_conch_readmes", rs -> {
            hashes.put(rs.getString("conch"), rs.getString("sha256"));
        });
        return hashes;
    }

    void upsert(ConchReadmeRow row) {
        int updated = update(row);
        if (updated > 0) {
            return;
        }
        try {
            jdbc.update(
                    "INSERT INTO hermit_conch_readmes (conch, sha256, size_bytes, updated_by, updated_at) "
                            + "VALUES (?, ?, ?, ?, ?)",
                    row.conch(),
                    row.sha256(),
                    row.sizeBytes(),
                    row.updatedBy(),
                    Timestamp.from(row.updatedAt()));
        } catch (DataIntegrityViolationException ex) {
            if (update(row) == 0) {
                throw ex;
            }
        }
    }

    int delete(String conch) {
        return jdbc.update("DELETE FROM hermit_conch_readmes WHERE conch = ?", conch);
    }

    private int update(ConchReadmeRow row) {
        return jdbc.update(
                "UPDATE hermit_conch_readmes SET sha256 = ?, size_bytes = ?, updated_by = ?, updated_at = ? "
                        + "WHERE conch = ?",
                row.sha256(),
                row.sizeBytes(),
                row.updatedBy(),
                Timestamp.from(row.updatedAt()),
                row.conch());
    }

    private static ConchReadmeRow mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new ConchReadmeRow(
                rs.getString("conch"),
                rs.getString("sha256"),
                rs.getInt("size_bytes"),
                rs.getString("updated_by"),
                rs.getTimestamp("updated_at").toInstant());
    }
}
