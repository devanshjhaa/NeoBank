package com.neobank.ledger;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
class TransferIdempotencyMigrationTest {

    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @Test
    void upgradesV16Data_preservesLegacyRowsAndScopesNewKeysToSender() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                postgres.getJdbcUrl(),
                postgres.getUsername(),
                postgres.getPassword());
        Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion("16"))
                .load()
                .migrate();

        JdbcTemplate jdbcTemplate = new JdbcTemplate(dataSource);
        Long firstUserId = createUser(jdbcTemplate, "migration-first@example.com");
        Long secondUserId = createUser(jdbcTemplate, "migration-second@example.com");
        jdbcTemplate.update("""
                INSERT INTO transactions (sender_id, receiver_id, amount, status, idempotency_key)
                VALUES (?, ?, 25.00, 'SUCCESS', 'legacy-key')
                """, firstUserId, secondUserId);

        Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .load()
                .migrate();

        assertThat(jdbcTemplate.queryForObject(
                "SELECT request_hash FROM transactions WHERE sender_id = ? AND idempotency_key = 'legacy-key'",
                String.class,
                firstUserId)).isNull();

        jdbcTemplate.update("""
                INSERT INTO transactions (
                    sender_id, receiver_id, amount, status, idempotency_key, request_hash
                )
                VALUES (?, ?, 10.00, 'SUCCESS', 'legacy-key', repeat('a', 64))
                """, secondUserId, firstUserId);

        assertThatThrownBy(() -> jdbcTemplate.update("""
                        INSERT INTO transactions (
                            sender_id, receiver_id, amount, status, idempotency_key, request_hash
                        )
                        VALUES (?, ?, 10.00, 'SUCCESS', 'legacy-key', repeat('b', 64))
                        """, firstUserId, secondUserId))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM transactions WHERE idempotency_key = 'legacy-key'",
                Long.class)).isEqualTo(2);
    }

    private static Long createUser(JdbcTemplate jdbcTemplate, String email) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO users (email, password_hash)
                VALUES (?, 'test-hash')
                RETURNING id
                """, Long.class, email);
    }
}
