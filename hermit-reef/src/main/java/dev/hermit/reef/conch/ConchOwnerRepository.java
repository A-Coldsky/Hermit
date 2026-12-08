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

record ConchOwnerRow(
        String conch,
        String ownerUsername,
        String assignedBy,
        Instant assignedAt) {
}

@Repository
class ConchOwnerRepository {

    private static final RowMapper<ConchOwnerRow> MAPPER = ConchOwnerRepository::mapRow;

    private final JdbcTemplate jdbc;

    ConchOwnerRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Optional<ConchOwnerRow> find(String conch) {
        List<ConchOwnerRow> rows = jdbc.query(
                "SELECT conch, owner_username, assigned_by, assigned_at FROM hermit_conch_owners WHERE conch = ?",
                MAPPER,
                conch);
        return rows.stream().findFirst();
    }

    Optional<ConchOwnerRow> lock(String conch) {
        List<ConchOwnerRow> rows = jdbc.query(
                "SELECT conch, owner_username, assigned_by, assigned_at FROM hermit_conch_owners WHERE conch = ? FOR UPDATE",
                MAPPER,
                conch);
        return rows.stream().findFirst();
    }

    Map<String, String> allOwners() {
        Map<String, String> owners = new LinkedHashMap<>();
        jdbc.query("SELECT conch, owner_username FROM hermit_conch_owners", rs -> {
            owners.put(rs.getString("conch"), rs.getString("owner_username"));
        });
        return owners;
    }

    void upsert(ConchOwnerRow row) {
        int updated = update(row);
        if (updated > 0) {
            return;
        }
        try {
            jdbc.update(
                    "INSERT INTO hermit_conch_owners (conch, owner_username, assigned_by, assigned_at) "
                            + "VALUES (?, ?, ?, ?)",
                    row.conch(),
                    row.ownerUsername(),
                    row.assignedBy(),
                    Timestamp.from(row.assignedAt()));
        } catch (DataIntegrityViolationException ex) {
            if (update(row) == 0) {
                throw ex;
            }
        }
    }

    int delete(String conch) {
        return jdbc.update("DELETE FROM hermit_conch_owners WHERE conch = ?", conch);
    }

    private int update(ConchOwnerRow row) {
        return jdbc.update(
                "UPDATE hermit_conch_owners SET owner_username = ?, assigned_by = ?, assigned_at = ? WHERE conch = ?",
                row.ownerUsername(),
                row.assignedBy(),
                Timestamp.from(row.assignedAt()),
                row.conch());
    }

    private static ConchOwnerRow mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new ConchOwnerRow(
                rs.getString("conch"),
                rs.getString("owner_username"),
                rs.getString("assigned_by"),
                rs.getTimestamp("assigned_at").toInstant());
    }
}
