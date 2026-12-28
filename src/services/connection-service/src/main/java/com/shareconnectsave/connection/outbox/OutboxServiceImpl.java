package com.shareconnectsave.connection.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import java.util.UUID;

// Outbox Pattern - write side only. This class's ONLY job is: serialize the
// payload to JSON and save a PENDING row in the same transaction the caller
// is already inside (Single Responsibility, SOLID-S - same discipline the
// T032 ticket calls out for OutboxRelay: "OutboxRelay only publishes - no
// business logic"; the mirror image applies here too - this class only
// writes the outbox row, it never touches KafkaTemplate).
//
// No @Transactional on publish() itself, and that absence is deliberate:
// this method must run inside whatever transaction its caller (e.g.
// ConnectionServiceImpl.acceptConnection, itself @Transactional) already
// opened, using Spring's default REQUIRED propagation. If this method
// opened its OWN transaction instead, the outbox row could commit
// independently of the connection_requests status update it's supposed to
// be atomic with - exactly the split-brain the Outbox Pattern exists to
// prevent.
@Service
@RequiredArgsConstructor
public class OutboxServiceImpl implements IOutboxService {

    private final OutboxRepository outboxRepository;
    private final ObjectMapper objectMapper;
    private final ApplicationEventPublisher eventPublisher;

    @Override
    public void publish(String topic, String partitionKey, String eventId, Object payload) {
        String json = serialize(topic, payload);

        // Idempotency (groundwork): reuse the eventId that is already
        // embedded in the payload record (e.g. ConnectionAcceptedEvent.eventId)
        // as this outbox row's id. This ensures the same UUID is both in the
        // JSON envelope AND the outbox row, so downstream consumers can
        // deduplicate using that event_id from the Kafka message.
        OutboxEvent outboxEvent = OutboxEvent.builder()
                .id(UUID.fromString(eventId))
                .topic(topic)
                .partitionKey(partitionKey)
                .payload(json)
                .status(OutboxStatus.PENDING)
                .build();

        outboxRepository.save(outboxEvent);

        // Push-first relay (Observer + Transactional Outbox): ring the
        // doorbell, but only AFTER the caller's transaction commits. Spring
        // holds this event back until then (OutboxRelay listens with
        // @TransactionalEventListener(AFTER_COMMIT)), so the relay can never
        // look for a row that is not yet visible, and a rolled-back business
        // transaction never rings the bell at all. The row itself is still
        // written in the SAME transaction as the business data above; this
        // line only adds a wake-up hint and changes nothing about atomicity.
        // If the process dies between commit and bell, the row is still
        // PENDING and the startup drain / safety poll delivers it.
        eventPublisher.publishEvent(new OutboxEventRecorded(outboxEvent.getId()));
    }

    private String serialize(String topic, Object payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            // A payload that cannot be serialized is a programmer error
            // (the event record itself is malformed), not a transient
            // failure worth swallowing or retrying - fail the whole
            // transaction loudly so the bug surfaces immediately instead of
            // silently dropping the outbox row.
            throw new IllegalStateException("Failed to serialize outbox payload for topic " + topic, e);
        }
    }
}
