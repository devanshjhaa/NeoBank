package com.neobank.common.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Service;

import java.util.Map;

@Service
public class OutboxService {

    private final EntityManager em;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public OutboxService(EntityManager em) {
        this.em = em;
    }

    public void save(String eventType, Map<String, Object> payload) {
        em.createNativeQuery("""
                    INSERT INTO outbox_events (event_type, payload, published, created_at)
                    VALUES (:type, cast(:payload as jsonb), false, now())
                """)
                .setParameter("type", eventType)
                .setParameter("payload", toJson(payload))
                .executeUpdate();
    }

    private String toJson(Map<String, Object> map) {
        try {
            return objectMapper.writeValueAsString(map);
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("Unable to serialize outbox payload", ex);
        }
    }
}
