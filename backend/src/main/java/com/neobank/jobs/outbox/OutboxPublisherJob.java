package com.neobank.jobs.outbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.neobank.common.outbox.OutboxRepository;
import com.neobank.common.outbox.OutboxRepository.OutboxEvent;
import com.neobank.notification.service.NotificationService;
import com.neobank.user.entity.User;
import com.neobank.user.repository.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

@Component
public class OutboxPublisherJob {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisherJob.class);
    private static final int MAX_ATTEMPTS = 5;
    private static final int BATCH_SIZE = 10;
    private static final Duration LEASE_DURATION = Duration.ofMinutes(5);

    private final OutboxRepository outboxRepository;
    private final NotificationService notificationService;
    private final UserRepository userRepository;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public OutboxPublisherJob(
            OutboxRepository outboxRepository,
            NotificationService notificationService,
            UserRepository userRepository) {
        this.outboxRepository = outboxRepository;
        this.notificationService = notificationService;
        this.userRepository = userRepository;
    }

    @Scheduled(fixedDelayString = "${outbox.poll-interval-ms:5000}")
    public void publish() {
        String leaseOwner = UUID.randomUUID().toString();
        for (OutboxEvent event : outboxRepository.claimBatch(
                BATCH_SIZE, leaseOwner, LEASE_DURATION, MAX_ATTEMPTS)) {
            processEvent(event);
        }
    }

    private void processEvent(OutboxEvent event) {
        try {
            dispatch(event.eventType(), event.payload());
            outboxRepository.markPublished(event);
        } catch (PermanentOutboxException ex) {
            recordFailure(event, ex.errorCode(), true, ex);
        } catch (Exception ex) {
            recordFailure(event, "DISPATCH_FAILED", false, ex);
        }
    }

    private void recordFailure(OutboxEvent event, String errorCode, boolean permanent, Exception failure) {
        try {
            long retryDelaySeconds = retryDelaySeconds(event.attemptCount());
            int maxAttempts = permanent ? event.attemptCount() : MAX_ATTEMPTS;
            boolean deadLettered = outboxRepository.retryOrDeadLetter(
                    event, errorCode, maxAttempts, retryDelaySeconds);
            if (deadLettered) {
                log.error("OUTBOX_EVENT_DEAD_LETTERED id={} type={} code={}",
                        event.id(), event.eventType(), errorCode, failure);
            } else {
                log.warn("OUTBOX_DISPATCH_RETRY_SCHEDULED id={} type={} code={}",
                        event.id(), event.eventType(), errorCode, failure);
            }
        } catch (Exception stateFailure) {
            log.error("OUTBOX_FAILURE_STATE_UPDATE_FAILED id={} type={}",
                    event.id(), event.eventType(), stateFailure);
        }
    }

    private void dispatch(String type, String payload) {
        JsonNode event;
        try {
            event = objectMapper.readTree(payload);
        } catch (IOException ex) {
            throw new PermanentOutboxException("INVALID_PAYLOAD", ex);
        }

        Long userId = extractLong(event, "userId");
        String amount = extractText(event, "amount");
        if (userId == null || amount == null || amount.isBlank()) {
            throw new PermanentOutboxException("INVALID_REQUIRED_FIELDS");
        }

        User user = userRepository.findById(userId)
                .orElseThrow(() -> new PermanentOutboxException("OUTBOX_USER_NOT_FOUND"));
        String email = user.getEmail();

        switch (type) {
            case "TOPUP_COMPLETED" -> notificationService.topupSuccess(email, user.getPhone(), amount);
            case "TRANSFER_COMPLETED" -> notificationService.transferSent(email, amount);
            case "PAYOUT_REQUESTED", "PAYOUT_COMPLETED" ->
                    throw new PermanentOutboxException("RETIRED_PAYOUT_EVENT");
            default -> throw new PermanentOutboxException("UNKNOWN_EVENT_TYPE");
        }
    }

    private static Long extractLong(JsonNode event, String field) {
        JsonNode value = event.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (value.isIntegralNumber() && value.canConvertToLong()) {
            return value.longValue();
        }
        if (value.isTextual()) {
            try {
                return Long.valueOf(value.textValue());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static String extractText(JsonNode event, String field) {
        JsonNode value = event.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        return value.isTextual() || value.isNumber() ? value.asText() : null;
    }

    private static long retryDelaySeconds(int attemptCount) {
        long base = Math.min(3600L, 5L << Math.min(attemptCount - 1, 9));
        long min = Math.max(1, base * 80 / 100);
        long max = Math.max(min + 1, base * 120 / 100 + 1);
        return ThreadLocalRandom.current().nextLong(min, max);
    }

    private static final class PermanentOutboxException extends RuntimeException {
        private final String errorCode;

        private PermanentOutboxException(String errorCode) {
            super(errorCode);
            this.errorCode = errorCode;
        }

        private PermanentOutboxException(String errorCode, Throwable cause) {
            super(errorCode, cause);
            this.errorCode = errorCode;
        }

        private String errorCode() {
            return errorCode;
        }
    }
}
