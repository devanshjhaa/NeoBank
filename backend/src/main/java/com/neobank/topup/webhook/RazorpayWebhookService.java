package com.neobank.topup.webhook;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.neobank.common.exception.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;

@Service
public class RazorpayWebhookService {

    private static final Logger log = LoggerFactory.getLogger(RazorpayWebhookService.class);

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final WebhookInboxRepository inboxRepository;

    public RazorpayWebhookService(WebhookInboxRepository inboxRepository) {
        this.inboxRepository = inboxRepository;
    }

    public boolean accept(String eventId, byte[] rawPayload) {
        String eventType = extractEventType(rawPayload);
        WebhookInboxRepository.IngestResult result = inboxRepository.accept(eventId, eventType, rawPayload);
        if (result == WebhookInboxRepository.IngestResult.CONFLICT) {
            log.error("Razorpay webhook event ID reused with a different payload eventId={}", eventId);
            throw ApiException.conflict(
                    "WEBHOOK_EVENT_ID_CONFLICT",
                    "Webhook event ID was previously received with a different payload");
        }
        return result == WebhookInboxRepository.IngestResult.ACCEPTED;
    }

    private String extractEventType(byte[] rawPayload) {
        try {
            JsonNode root = objectMapper.readTree(rawPayload);
            if (root == null || !root.isObject()) {
                return "INVALID_JSON";
            }
            JsonNode event = root.get("event");
            if (event == null || !event.isTextual() || event.textValue().isBlank()) {
                return "UNKNOWN";
            }
            String eventType = event.textValue();
            return eventType.length() <= 128 ? eventType : "INVALID_EVENT_TYPE";
        } catch (IOException ex) {
            return "INVALID_JSON";
        }
    }
}
