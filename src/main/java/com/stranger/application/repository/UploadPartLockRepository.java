package com.stranger.application.repository;

import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.util.UUID;

@Repository
public class UploadPartLockRepository {

    private final JdbcTemplate jdbcTemplate;

    public UploadPartLockRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void lockPart(UUID uploadId, int partNumber) {

        // Acquire a PostgreSQL transaction-scoped advisory lock.
        // The combination of upload ID and part number identifies
        // the individual chunk being uploaded.
        jdbcTemplate.execute((ConnectionCallback<Void>) connection -> {

            try (PreparedStatement statement = connection.prepareStatement(
                    """
                    SELECT pg_advisory_xact_lock(
                        hashtextextended(? || ':' || ?, 0)
                    )
                    """
            )) {

                // Construct a unique lock key from the upload and part IDs.
                statement.setString(1, uploadId.toString());
                statement.setString(2, Integer.toString(partNumber));

                // Execute the lock acquisition query.
                statement.execute();
            }

            return null;
        });
    }
}
