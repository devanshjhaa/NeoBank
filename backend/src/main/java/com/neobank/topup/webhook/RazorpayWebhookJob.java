package com.neobank.topup.webhook;

import com.neobank.common.exception.ApiException;
import com.neobank.topup.provider.RazorpayGateway;
import com.neobank.topup.provider.RazorpayGatewayException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.UUID;

@Component
public class RazorpayWebhookJob {

    private static final Logger log = LoggerFactory.getLogger(RazorpayWebhookJob.class);

    private final WebhookInboxRepository inboxRepository;
    private final RazorpayWebhookProcessor processor;
    private final RazorpayGateway razorpay;
    private final int batchSize;
    private final int maxAttempts;

    public RazorpayWebhookJob(
            WebhookInboxRepository inboxRepository,
            RazorpayWebhookProcessor processor,
            RazorpayGateway razorpay,
            @Value("${razorpay.webhook.batch-size:20}") int batchSize,
            @Value("${razorpay.webhook.max-attempts:8}") int maxAttempts) {
        this.inboxRepository = inboxRepository;
        this.processor = processor;
        this.razorpay = razorpay;
        this.batchSize = batchSize;
        this.maxAttempts = maxAttempts;
        if (batchSize < 1 || maxAttempts < 1) {
            throw new IllegalArgumentException("Webhook batch size and max attempts must be positive");
        }
    }

    @Scheduled(fixedDelayString = "${razorpay.webhook.poll-interval-ms:5000}")
    public void processBatch() {
        if (!razorpay.isEnabled()) {
            return;
        }

        String leaseOwner = UUID.randomUUID().toString();
        var events = inboxRepository.claimBatch(batchSize, leaseOwner, Duration.ofMinutes(2));
        for (WebhookInboxRepository.InboxEvent event : events) {
            process(event);
        }
    }

    private void process(WebhookInboxRepository.InboxEvent event) {
        try {
            processor.process(event);
            inboxRepository.markProcessed(event);
        } catch (WebhookProcessingException ex) {
            if (ex.retryable()) {
                boolean deadLettered = inboxRepository.retryOrDeadLetter(event, ex.errorCode(), maxAttempts);
                log.warn("Razorpay webhook processing deferred eventId={} errorCode={} deadLettered={}",
                        event.eventId(), ex.errorCode(), deadLettered);
            } else {
                inboxRepository.deadLetter(event, ex.errorCode());
                log.error("Razorpay webhook sent to dead letter eventId={} errorCode={}",
                        event.eventId(), ex.errorCode());
            }
        } catch (RazorpayGatewayException ex) {
            boolean deadLettered = inboxRepository.retryOrDeadLetter(
                    event, "PROVIDER_STATUS_UNAVAILABLE", maxAttempts);
            log.warn("Razorpay webhook provider lookup failed eventId={} deadLettered={}",
                    event.eventId(), deadLettered, ex);
        } catch (ApiException ex) {
            inboxRepository.deadLetter(event, ex.getCode());
            log.error("Razorpay webhook requires review eventId={} errorCode={}",
                    event.eventId(), ex.getCode());
        }
    }
}
