package com.neobank.common.outbox;

import com.neobank.admin.dto.OutboxReplayRequest;
import com.neobank.admin.service.OutboxAdminService;
import com.neobank.auth.security.JwtProvider;
import com.neobank.common.outbox.OutboxRepository.OutboxEvent;
import com.neobank.user.entity.User;
import com.neobank.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Testcontainers
@SpringBootTest(properties = "outbox.poll-interval-ms=3600000")
@AutoConfigureMockMvc
class OutboxReliabilityTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7").withExposedPorts(6379);

    @Autowired
    JdbcTemplate jdbcTemplate;
    @Autowired
    OutboxRepository outboxRepository;
    @Autowired
    OutboxAdminService outboxAdminService;
    @Autowired
    UserRepository userRepository;
    @Autowired
    JwtProvider jwtProvider;
    @Autowired
    MockMvc mvc;

    @BeforeEach
    void isolatePendingTestEvents() {
        jdbcTemplate.update("""
                UPDATE outbox_events
                   SET status = 'PUBLISHED',
                       published = true,
                       published_at = COALESCE(published_at, now()),
                       lease_owner = NULL,
                       lease_until = NULL
                 WHERE status IN ('PENDING', 'RETRY_WAIT', 'CLAIMED')
                """);
    }

    @Test
    void claimsAreExclusiveAndExpiredLeasesAreRecovered() throws Exception {
        insertEvent("OUTBOX_TEST_A");
        insertEvent("OUTBOX_TEST_B");
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);

        try {
            Future<List<OutboxEvent>> first = executor.submit(() -> {
                if (!start.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Outbox claim start timed out");
                }
                return outboxRepository.claimBatch(2, "worker-a", Duration.ofMinutes(5), 5);
            });
            Future<List<OutboxEvent>> second = executor.submit(() -> {
                if (!start.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Outbox claim start timed out");
                }
                return outboxRepository.claimBatch(2, "worker-b", Duration.ofMinutes(5), 5);
            });
            start.countDown();
            List<OutboxEvent> claims = new ArrayList<>(first.get(20, TimeUnit.SECONDS));
            claims.addAll(second.get(20, TimeUnit.SECONDS));

            Set<UUID> eventIds = new HashSet<>();
            claims.forEach(event -> eventIds.add(event.eventId()));
            assertThat(claims).hasSize(2);
            assertThat(eventIds).hasSize(2);

            OutboxEvent expired = claims.get(0);
            jdbcTemplate.update("""
                    UPDATE outbox_events
                       SET lease_until = now() - INTERVAL '1 second'
                     WHERE event_id = ?
                    """, expired.eventId());

            List<OutboxEvent> recovered = outboxRepository.claimBatch(
                    1, "recovery-worker", Duration.ofMinutes(5), 5);
            assertThat(recovered).singleElement().satisfies(event -> {
                assertThat(event.eventId()).isEqualTo(expired.eventId());
                assertThat(event.attemptCount()).isEqualTo(2);
                assertThat(event.leaseOwner()).isEqualTo("recovery-worker");
            });
            assertThatThrownBy(() -> outboxRepository.markPublished(expired))
                    .hasRootCauseInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("lease was lost");
            outboxRepository.markPublished(recovered.get(0));
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void deadLetterReplayRequiresOperatorReasonAndPersistsAudit() {
        UUID eventId = insertEvent("OUTBOX_TEST_REPLAY");
        OutboxEvent claimed = outboxRepository.claimBatch(
                1, "worker-replay", Duration.ofMinutes(5), 5).get(0);
        assertThat(claimed.eventId()).isEqualTo(eventId);
        assertThat(outboxRepository.retryOrDeadLetter(
                claimed, "INVALID_REQUIRED_FIELDS", 1, 10)).isTrue();

        User admin = User.createWithEmail("outbox-admin@example.com", "hash");
        userRepository.save(admin);
        outboxAdminService.replay(
                eventId, admin.getId(), new OutboxReplayRequest("Corrected source data; retry requested"));

        var state = jdbcTemplate.queryForMap("""
                SELECT status, attempt_count, replay_count
                  FROM outbox_events
                 WHERE event_id = ?
                """, eventId);
        assertThat(state.get("status")).isEqualTo("PENDING");
        assertThat(state.get("attempt_count")).isEqualTo(0);
        assertThat(state.get("replay_count")).isEqualTo(1);
        assertThat(outboxAdminService.listEvents(eventId))
                .singleElement()
                .satisfies(audit -> {
                    assertThat(audit.actorUserId()).isEqualTo(admin.getId());
                    assertThat(audit.action()).isEqualTo("REPLAY_REQUESTED");
                    assertThat(audit.reason()).isEqualTo("Corrected source data; retry requested");
                    assertThat(audit.previousErrorCode()).isEqualTo("INVALID_REQUIRED_FIELDS");
                    assertThat(audit.previousAttemptCount()).isEqualTo(1);
                });
    }

    @Test
    void failedDeliveryWaitsForBackoffAndDeadLettersAtAttemptLimit() {
        UUID eventId = insertEvent("OUTBOX_TEST_RETRY");
        OutboxEvent firstAttempt = outboxRepository.claimBatch(
                1, "retry-worker", Duration.ofMinutes(5), 5).get(0);
        assertThat(firstAttempt.eventId()).isEqualTo(eventId);
        assertThat(outboxRepository.retryOrDeadLetter(
                firstAttempt, "DISPATCH_FAILED", 5, 60)).isFalse();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM outbox_events WHERE event_id = ?", String.class, eventId))
                .isEqualTo("RETRY_WAIT");
        assertThat(outboxRepository.claimBatch(
                1, "retry-worker", Duration.ofMinutes(5), 5)).isEmpty();

        jdbcTemplate.update("""
                UPDATE outbox_events
                   SET next_attempt_at = now() - INTERVAL '1 second'
                 WHERE event_id = ?
                """, eventId);
        OutboxEvent secondAttempt = outboxRepository.claimBatch(
                1, "retry-worker", Duration.ofMinutes(5), 5).get(0);
        assertThat(secondAttempt.attemptCount()).isEqualTo(2);
        assertThat(outboxRepository.retryOrDeadLetter(
                secondAttempt, "DISPATCH_FAILED", 2, 60)).isTrue();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM outbox_events WHERE event_id = ?", String.class, eventId))
                .isEqualTo("DEAD_LETTER");
    }

    @Test
    void adminEndpointsExposeDeadLettersAndRequireAuditedReplay() throws Exception {
        UUID eventId = insertEvent("OUTBOX_TEST_ADMIN");
        OutboxEvent claimed = outboxRepository.claimBatch(
                1, "admin-worker", Duration.ofMinutes(5), 5).get(0);
        assertThat(outboxRepository.retryOrDeadLetter(
                claimed, "INVALID_REQUIRED_FIELDS", 1, 10)).isTrue();

        User admin = User.createWithEmail("outbox-api-admin@example.com", "hash");
        userRepository.save(admin);
        jdbcTemplate.update(
                """
                INSERT INTO user_roles (user_id, role, grant_reason)
                VALUES (?, 'ADMIN', 'Test-only seeded administrator role')
                """, admin.getId());
        String token = jwtProvider.createToken(admin.getId(), admin.getEmail(), admin.getTier());

        mvc.perform(get("/admin/outbox/dead-letters?limit=10")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].eventId").value(eventId.toString()))
                .andExpect(jsonPath("$[0].lastErrorCode").value("INVALID_REQUIRED_FIELDS"));

        mvc.perform(post("/admin/outbox/{eventId}/replay", eventId)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reason":"Verified notification data and requested replay"}
                                """))
                .andExpect(status().isOk());

        assertThat(jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM outbox_admin_events
                 WHERE event_id = ? AND actor_user_id = ? AND action = 'REPLAY_REQUESTED'
                """, Long.class, eventId, admin.getId())).isEqualTo(1);
    }

    private UUID insertEvent(String type) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO outbox_events (event_type, payload)
                VALUES (?, CAST(? AS jsonb))
                RETURNING event_id
                """, UUID.class, type, "{\"userId\":1,\"amount\":\"1\"}");
    }
}
