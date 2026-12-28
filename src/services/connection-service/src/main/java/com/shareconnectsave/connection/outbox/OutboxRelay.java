package com.shareconnectsave.connection.outbox;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.PageRequest;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

// Outbox Pattern (relay side) - this is the ONLY class in connection-service
// allowed to inject KafkaTemplate. Business code (ConnectionServiceImpl) and
// the write side (OutboxServiceImpl) both depend only on IOutboxService and
// have no idea Kafka exists; this class is where that abstraction finally
// meets the real message bus.
//
// Single Responsibility (SOLID-S): this class does not know what a
// "connection" is, what ACCEPTED vs EXPIRED means, or any state-transition
// rule - it only knows how to move rows from PENDING to PROCESSED by handing
// their payload to Kafka. That split mirrors ConnectionExpiryScheduler
// (WHEN to check) vs ConnectionServiceImpl (WHAT overdue means) elsewhere in
// this service.
//
// Push with a pull safety net (T116). Plain English first: this class used to
// walk to the parcel shelf every half second to ask "anything new?". Now the
// person who puts a parcel on the shelf presses a doorbell
// (OutboxEventRecorded), and the relay only walks to the shelf when the bell
// rings. The old half-second walk survives purely as a safety net for the
// rare case where a bell was missed (the process died between the commit and
// the bell). Why it matters: the SQL database behind this service is
// serverless and pauses when nobody talks to it; a timer that asks every
// 500 ms means it can never pause, which burns the monthly free allowance in
// days. Three things can request a drain, all funnelled through ONE
// single-thread executor so two drains can never run at once (no double
// publishing): the after-commit doorbell, the safety timer, and one drain at
// application start (catches rows left PENDING by a crash).
@Component
@Slf4j
public class OutboxRelay {

    private static final int BATCH_SIZE = 50;

    private final OutboxRepository outboxRepository;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final TransactionTemplate requiresNewTx;

    // Single-thread executor: serialises every drain (mutual exclusion
    // without locks) and keeps the blocking Kafka .get() OFF the request
    // thread, so an HTTP request that merely triggered the doorbell never
    // waits on the broker. A daemon thread so it can never block JVM exit.
    private final ExecutorService drainExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "outbox-relay-drain");
        thread.setDaemon(true);
        return thread;
    });

    // Coalescing flag: "a drain is already queued and has not started yet".
    // 20 commits in a burst flip it once and queue ONE drain, not 20. It is
    // cleared when the drain STARTS (before it reads the table), never when
    // it ends: a doorbell that rings while a drain is mid-flight must queue
    // exactly one follow-up drain, because the running one may already have
    // read its batch and would otherwise miss the new row.
    private final AtomicBoolean drainQueued = new AtomicBoolean(false);

    public OutboxRelay(OutboxRepository outboxRepository,
                       KafkaTemplate<String, String> kafkaTemplate,
                       PlatformTransactionManager transactionManager) {
        this.outboxRepository = outboxRepository;
        this.kafkaTemplate = kafkaTemplate;
        // REQUIRES_NEW, programmatically (TransactionTemplate) rather than via
        // @Transactional: the doorbell listener fires AFTER the business
        // transaction has already completed, and a drain started from the
        // executor thread has no transaction at all. A plain
        // @Transactional(REQUIRED) would "join" a transaction that no longer
        // exists, or (with self-invocation from the same class) get bypassed
        // by the Spring proxy entirely and silently run with no transaction.
        // The template has no proxy, so it cannot be bypassed.
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.requiresNewTx = template;
    }

    // The doorbell. AFTER_COMMIT: only fires once the business transaction
    // (and therefore the outbox row) is durably committed and visible.
    // fallbackExecution = true: if some future caller publishes outside any
    // transaction the row was already auto-committed, so nudge immediately
    // instead of dropping the event. Runs on the request thread, so it does
    // nothing except queue work.
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onOutboxEventRecorded(OutboxEventRecorded recorded) {
        requestDrain();
    }

    // Startup catch-up: anything left PENDING by a crash between commit and
    // doorbell is delivered as soon as the application is ready, without
    // waiting for the safety timer (which in the cloud may be 24 h away).
    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        requestDrain();
    }

    // Safety net: fixedDelayString (not a literal) so the interval is
    // environment-driven (No Hardcoded Config). Default 500 keeps the local
    // dev stack behaving exactly as before; the cloud sets a very long value
    // (OUTBOX_RELAY_SAFETY_POLL_MS) so this timer stops keeping the database
    // awake. It only requests a drain; the executor does the work.
    @Scheduled(fixedDelayString = "${outbox.relay.safety-poll-ms:500}")
    public void safetyPoll() {
        requestDrain();
    }

    private void requestDrain() {
        // compareAndSet is the coalescing step: only the caller that flips
        // false -> true queues a task; everyone else knows one is already
        // waiting that has not yet read the table, which covers them too.
        if (!drainQueued.compareAndSet(false, true)) {
            return;
        }
        try {
            drainExecutor.execute(this::drain);
        } catch (RejectedExecutionException e) {
            // Executor already shut down (application stopping). Rows stay
            // PENDING and the next start-up drain picks them up.
            drainQueued.set(false);
        }
    }

    private void drain() {
        drainQueued.set(false);
        try {
            // Keep draining while full batches keep making progress: with a
            // 24 h safety timer there is no "next tick in 500 ms" to pick up
            // the rest of a burst larger than BATCH_SIZE. Stops as soon as a
            // batch is not full, or publishes nothing (e.g. Kafka down), so
            // a failing broker cannot cause a hot loop.
            int published;
            int fetched;
            do {
                int[] counts = requiresNewTx.execute(status -> relayOneBatch());
                fetched = counts == null ? 0 : counts[0];
                published = counts == null ? 0 : counts[1];
            } while (fetched == BATCH_SIZE && published > 0);
        } catch (Exception e) {
            // Never let an exception escape the executor task (it would be
            // swallowed silently anyway); PENDING rows are the retry state.
            log.error("Outbox drain failed - rows stay PENDING for the next doorbell/safety poll", e);
        }
    }

    // One batch in ONE new transaction, same shape as the old per-tick
    // @Transactional: the PROCESSED flips become visible together when this
    // returns. Ordering (oldest PENDING first, batch of 50) is unchanged.
    // Returns {rows fetched, rows published}.
    private int[] relayOneBatch() {
        List<OutboxEvent> pendingEvents = outboxRepository
                .findByStatusOrderByCreatedAtAsc(OutboxStatus.PENDING, PageRequest.of(0, BATCH_SIZE));

        int published = 0;
        for (OutboxEvent outboxEvent : pendingEvents) {
            if (publishOne(outboxEvent)) {
                published++;
            }
        }
        return new int[]{pendingEvents.size(), published};
    }

    // Resilience, one row at a time: same discipline as
    // ConnectionExpiryScheduler's per-id try/catch - a single row that fails
    // to publish (Kafka momentarily unreachable, broker rejects it, etc.)
    // must not stop the rest of this batch from going out, and must
    // not throw out of the transaction (which would roll back
    // every row this batch already marked PROCESSED). Leaving a failed row
    // PENDING is the entire retry mechanism - no retry-count/DLQ bookkeeping
    // here by design (explicitly out of scope for T032; see the ticket's
    // "what NOT to do" section - DLQ handling belongs to Report Service).
    private boolean publishOne(OutboxEvent outboxEvent) {
        try {
            // .get() makes the send synchronous within this batch: without
            // it, kafkaTemplate.send(...) returns a in-flight Future
            // immediately and this code would mark the row PROCESSED before
            // Kafka ever acknowledged receipt - reintroducing exactly the
            // "DB says done, but the message never actually arrived" gap
            // the Outbox Pattern exists to close.
            kafkaTemplate.send(outboxEvent.getTopic(), outboxEvent.getPartitionKey(), outboxEvent.getPayload())
                    .get();

            outboxEvent.markProcessed(Instant.now());
            outboxRepository.save(outboxEvent);
            return true;
        } catch (Exception e) {
            log.error("Failed to relay outbox event {} (topic={}) to Kafka - leaving PENDING for the next drain",
                    outboxEvent.getId(), outboxEvent.getTopic(), e);
            return false;
        }
    }

    // Clean shutdown: stop accepting drains, let one in flight finish (it
    // holds an open transaction and a Kafka send), then give up. Anything
    // not delivered stays PENDING and is picked up by the next start-up.
    @PreDestroy
    public void shutdown() {
        drainExecutor.shutdown();
        try {
            if (!drainExecutor.awaitTermination(10, TimeUnit.SECONDS)) {
                drainExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            drainExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
