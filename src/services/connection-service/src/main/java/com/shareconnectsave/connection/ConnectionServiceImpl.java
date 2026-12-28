package com.shareconnectsave.connection;

import com.shareconnectsave.connection.cache.IRequestLimitCache;
import com.shareconnectsave.connection.domain.ConnectionCreatedResponse;
import com.shareconnectsave.connection.domain.ConnectionRequest;
import com.shareconnectsave.connection.domain.ConnectionResponse;
import com.shareconnectsave.connection.domain.ConnectionStatus;
import com.shareconnectsave.connection.domain.CreateConnectionDto;
import com.shareconnectsave.connection.exception.ActiveConnectionExistsException;
import com.shareconnectsave.connection.exception.ConnectionNotFoundException;
import com.shareconnectsave.connection.exception.ForbiddenConnectionActionException;
import com.shareconnectsave.connection.exception.InvalidStateTransitionException;
import com.shareconnectsave.connection.exception.RequestLimitExceededException;
import com.shareconnectsave.connection.exception.SelfConnectionRequestException;
import com.shareconnectsave.connection.kafka.event.ConnectionAcceptedEvent;
import com.shareconnectsave.connection.kafka.event.ConnectionExpiredEvent;
import com.shareconnectsave.connection.kafka.event.ConnectionRequestedEvent;
import com.shareconnectsave.connection.mapper.ConnectionMapper;
import com.shareconnectsave.connection.outbox.IOutboxService;
import com.shareconnectsave.connection.saga.SagaStateRepository;
import com.shareconnectsave.connection.saga.SagaState;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

// Single Responsibility (SOLID-S): every state-transition rule, limit
// check, and exception decision for the connection-request lifecycle lives
// HERE — ConnectionController only translates HTTP <-> DTOs and never
// contains an if/else of its own.
//
// Dependency Inversion (SOLID-D): every collaborator below is an interface
// (ConnectionRequestRepository, IRequestLimitCache, IOutboxService,
// SagaStateRepository, ConnectionMapper's generated bean) — none of them
// care whether the limit cache is in-memory today or Redis-backed later,
// and a unit test of this class can substitute any of the five without
// touching a single line of production wiring.
@Service
@RequiredArgsConstructor
@Slf4j
public class ConnectionServiceImpl implements ConnectionService {

    private static final int PENDING_REQUEST_EXPIRY_MINUTES = 10;
    private static final String SAGA_TYPE_CONNECTION_LIFECYCLE = "ConnectionLifecycle";
    private static final String SAGA_STATUS_IN_PROGRESS = "in_progress";
    private static final String SAGA_STEP_ACCEPTED = "ACCEPTED";
    private static final String SAGA_STEP_COMPLETED = "COMPLETED";
    private static final String SAGA_STATUS_COMPLETED = "completed";

    // Open/Closed (SOLID-O): the state machine is DATA, not a chain of
    // if/else branches inside accept()/decline(). Loosening or tightening
    // which transitions are legal later — e.g. adding a user-triggered
    // CANCELLED path — is a change to this map's contents, never a new
    // conditional branch in the guard-clause code below.
    private static final Map<ConnectionStatus, Set<ConnectionStatus>> VALID_TRANSITIONS = Map.of(
            ConnectionStatus.PENDING, Set.of(ConnectionStatus.ACCEPTED, ConnectionStatus.DECLINED),
            // One new row of DATA, no new branch in any guard clause - this is
            // the Open/Closed payoff the comment above describes. ACCEPTED used
            // to be a dead end in this map; now it has exactly one way out.
            ConnectionStatus.ACCEPTED, Set.of(ConnectionStatus.COMPLETED)
    );

    private final ConnectionRequestRepository connectionRequestRepository;
    private final IRequestLimitCache requestLimitCache;
    private final IOutboxService outboxService;
    private final SagaStateRepository sagaStateRepository;
    private final ConnectionMapper connectionMapper;

    // @Transactional: the pending-count read, the active-connection read,
    // and the final INSERT must be seen by the DB as one unit of work — not
    // three separate auto-committed round trips — otherwise a concurrent
    // request from the same user could slip between "read" and "write" and
    // bypass both the request-limit and one-active-connection rules. The
    // filtered unique index from V001 is the last line of defense for the
    // duplicate-PENDING race specifically (see
    // ConnectionExceptionHandler.handleDataIntegrityViolation); this
    // annotation closes the wider window around every guard in this method.
    @Override
    @Transactional
    public ConnectionCreatedResponse createConnection(Long requesterId, CreateConnectionDto dto) {
        // Guard 0: no self-connections. Checked first and without touching
        // the DB at all — a user requesting themselves is never valid,
        // regardless of their current pending count or active-connection
        // state.
        if (requesterId.equals(dto.recipientId())) {
            throw new SelfConnectionRequestException(requesterId);
        }

        // Guard 1: request-limit throttle. Cache-Aside Pattern (T045) — on a
        // cache miss, getLimit() synchronously calls Rating Service via
        // RatingServiceClient; on a cache hit or circuit-breaker fallback, it
        // returns the cached/default value. Event-driven updates from
        // TrustScoreUpdatedConsumer (T033) still refresh the cache
        // independently. This eliminates silent resets on restart and
        // scale-out misses, while RatingServiceClient's circuit breaker
        // ensures this request never blocks indefinitely on Rating Service
        // outages.
        //
        // Lazy expiry (T116): only requests still inside their deadline count
        // against the limit. A request that has timed out but has not yet been
        // swept to EXPIRED (the cloud sweep runs once a night) is already dead
        // to the user and must not keep throttling them.
        Instant now = Instant.now();
        long pendingOutboundCount = connectionRequestRepository
                .countByRequesterIdAndStatusAndExpiresAtAfter(requesterId, ConnectionStatus.PENDING, now);
        int limit = requestLimitCache.getLimit(requesterId);
        if (pendingOutboundCount >= limit) {
            throw new RequestLimitExceededException(requesterId, limit);
        }

        // Guard 2: one active connection at a time. Checked before insert
        // so a requester already occupied by an ACCEPTED connection never
        // accumulates a second PENDING request pointed at someone else.
        if (connectionRequestRepository.findByStatusAndEitherParty(ConnectionStatus.ACCEPTED, requesterId).isPresent()) {
            throw new ActiveConnectionExistsException(requesterId);
        }

        // Lazy expiry (T116): if this exact pair still has a PENDING row that
        // is past its deadline but not yet swept, settle it now, through the
        // same expireConnectionRequest path (and the same connection.expired
        // outbox event) the sweep would have used. Otherwise the filtered
        // unique index on PENDING (requester, recipient) rejects the INSERT
        // below with a 409 until the nightly sweep runs. flush() forces the
        // UPDATE to the database BEFORE the INSERT: Hibernate otherwise runs
        // pending INSERTs ahead of UPDATEs at flush time, which would hit the
        // unique index first. Self-invocation is fine here: we are already
        // inside this method's transaction, so expireConnectionRequest just
        // joins it (REQUIRED).
        connectionRequestRepository
                .findByRequesterIdAndRecipientIdAndStatusAndExpiresAtBefore(
                        requesterId, dto.recipientId(), ConnectionStatus.PENDING, now)
                .ifPresent(stale -> {
                    expireConnectionRequest(stale.getId());
                    connectionRequestRepository.flush();
                });

        ConnectionRequest connectionRequest = ConnectionRequest.builder()
                .requesterId(requesterId)
                .recipientId(dto.recipientId())
                .status(ConnectionStatus.PENDING)
                .expiresAt(now.plus(Duration.ofMinutes(PENDING_REQUEST_EXPIRY_MINUTES)))
                .build();
        // createdAt/updatedAt intentionally left null on this builder — both
        // columns are insertable = false on ConnectionRequest, so SQL
        // Server's own SYSUTCDATETIME() default fills them in at INSERT
        // time regardless of what this object holds in memory.

        ConnectionRequest saved = connectionRequestRepository.save(connectionRequest);

        // Outbox Pattern: the INSERT above and this outbox row commit
        // together inside this method's @Transactional boundary — Chat
        // Service has no reason to react to a brand-new PENDING request
        // (nothing to open yet), so only Notification Service subscribes to
        // connection.requested; unlike accept(), there is no saga_state
        // write here, since sending a request isn't a step of
        // ConnectionLifecycleSaga (that saga only starts once a request is
        // ACCEPTED).
        ConnectionRequestedEvent event = new ConnectionRequestedEvent(
                UUID.randomUUID().toString(),
                saved.getId(),
                requesterId,
                dto.recipientId(),
                now
        );
        // Partition key = connection_id (this event's aggregate id), per the
        // kafka-outbox skill's ordering rule - every producer keys by its
        // own aggregate id, never leaves the key null, so Kafka's
        // per-partition ordering guarantee actually protects this
        // connection's own event sequence.
        outboxService.publish("connection.requested", saved.getId().toString(), event.eventId(), event);

        return new ConnectionCreatedResponse(saved.getId());
    }

    // Pattern: Saga (Choreography), Step 1 of ConnectionLifecycleSaga.
    // Pattern: Outbox — the status update, the outbox row for
    // connection.accepted, and the saga_state upsert all happen inside this
    // ONE @Transactional method, in that exact order, so a crash between
    // any two of them can never leave a half-finished saga step: either all
    // three commit together, or none do.
    @Override
    @Transactional
    public ConnectionResponse acceptConnection(Long connectionId, Long callerId) {
        ConnectionRequest connectionRequest = requireConnection(connectionId);

        // Guard 1: ownership, checked FIRST. A caller who isn't even the
        // recipient has no business learning this connection's current
        // status or whether it's already been acted on — authorization
        // always outranks state/business-rule checks.
        requireRecipient(connectionRequest, callerId);

        // Guard 2: state validity.
        assertNotPastDeadline(connectionRequest, ConnectionStatus.ACCEPTED);
        assertValidTransition(connectionRequest.getStatus(), ConnectionStatus.ACCEPTED);

        // Guard 3: neither party may already be in an ACCEPTED connection
        // elsewhere. accept() is the one place BOTH users' "one active
        // connection" rule must be enforced simultaneously — createConnection
        // only ever needed to check the requester.
        Long requesterId = connectionRequest.getRequesterId();
        Long recipientId = connectionRequest.getRecipientId();
        boolean requesterAlreadyActive = connectionRequestRepository
                .findByStatusAndEitherParty(ConnectionStatus.ACCEPTED, requesterId).isPresent();
        boolean recipientAlreadyActive = connectionRequestRepository
                .findByStatusAndEitherParty(ConnectionStatus.ACCEPTED, recipientId).isPresent();
        if (requesterAlreadyActive || recipientAlreadyActive) {
            throw new ActiveConnectionExistsException(requesterId, recipientId);
        }

        Instant acceptedAt = Instant.now();

        // Step 1 of 3: the local transaction. transitionTo (Tell, Don't
        // Ask on the entity) updates both status and updated_at together.
        connectionRequest.transitionTo(ConnectionStatus.ACCEPTED);
        ConnectionRequest saved = connectionRequestRepository.save(connectionRequest);

        // Step 2 of 3: write the event to the outbox, in the SAME
        // transaction. Connection Service has no idea Chat Service or
        // Notification Service exist, or what either will do with this
        // event — choreography, not orchestration.
        ConnectionAcceptedEvent event = new ConnectionAcceptedEvent(
                UUID.randomUUID().toString(),
                saved.getId(),
                requesterId,
                recipientId,
                acceptedAt
        );
        // Partition key = connection_id - see createConnection's
        // connection.requested call above for why.
        outboxService.publish("connection.accepted", saved.getId().toString(), event.eventId(), event);

        // Step 3 of 3: record this service's own saga_state row. sagaId ==
        // connectionId (the saga's natural key, per saga.md) — see
        // SagaState's class comment for why a plain save() here is already
        // an upsert.
        SagaState sagaState = SagaState.builder()
                .sagaId(saved.getId())
                .sagaType(SAGA_TYPE_CONNECTION_LIFECYCLE)
                .currentStep(SAGA_STEP_ACCEPTED)
                .status(SAGA_STATUS_IN_PROGRESS)
                .startedAt(acceptedAt)
                .updatedAt(acceptedAt)
                .build();
        sagaStateRepository.save(sagaState);

        return connectionMapper.toResponse(saved);
    }

    // @Transactional for consistency with acceptConnection's discipline:
    // decline has no outbox/saga write today, but the read-then-write here
    // is still not atomic without it, and keeping the same annotation
    // convention on every state-transition method means a future saga step
    // added to decline (e.g. a connection.declined topic) doesn't also
    // require remembering to retrofit this.
    @Override
    @Transactional
    public ConnectionResponse declineConnection(Long connectionId, Long callerId) {
        ConnectionRequest connectionRequest = requireConnection(connectionId);

        // Same guard order as acceptConnection: ownership before state.
        requireRecipient(connectionRequest, callerId);
        assertNotPastDeadline(connectionRequest, ConnectionStatus.DECLINED);
        assertValidTransition(connectionRequest.getStatus(), ConnectionStatus.DECLINED);

        // No outbox/saga write here: decline is a terminal, single-service
        // outcome with no downstream participant reacting to it (no
        // connection.declined topic exists in this platform), so there is
        // no saga step to record.
        connectionRequest.transitionTo(ConnectionStatus.DECLINED);
        ConnectionRequest saved = connectionRequestRepository.save(connectionRequest);

        return connectionMapper.toResponse(saved);
    }

    @Override
    public List<ConnectionResponse> getPendingInbound(Long userId) {
        // Lazy expiry (T116): the deadline is part of the read, so a request that
        // timed out is already gone from the list even before the sweep runs.
        return connectionRequestRepository
                .findByRecipientIdAndStatusAndExpiresAtAfter(userId, ConnectionStatus.PENDING, Instant.now())
                .stream()
                .map(connectionMapper::toResponse)
                .toList();
    }

    @Override
    public Optional<ConnectionResponse> getActiveConnection(Long userId) {
        return connectionRequestRepository.findByStatusAndEitherParty(ConnectionStatus.ACCEPTED, userId)
                .map(connectionMapper::toResponse);
    }

    // Read-only, no @Transactional needed here: Spring Data's own
    // SimpleJpaRepository already wraps every derived-query method (like
    // findByStatusAndExpiresAtBefore) in its own short, read-only
    // transaction — there is nothing else in this method for a wider
    // transaction boundary to protect. Mapping straight to ids, not
    // ConnectionRequest entities, also sidesteps a subtler trap: an entity
    // read here would be detached the moment this method returns (no
    // transaction/session left open around it), so
    // expireConnectionRequest re-reads each row fresh inside its own
    // transaction rather than being handed a stale, detached instance.
    @Override
    public List<Long> findOverdueConnectionRequestIds() {
        return connectionRequestRepository
                .findByStatusAndExpiresAtBefore(ConnectionStatus.PENDING, Instant.now())
                .stream()
                .map(ConnectionRequest::getId)
                .toList();
    }

    // Pattern: Saga (Choreography), compensating step of
    // ConnectionLifecycleSaga's no-response branch.
    // Pattern: Outbox — the EXPIRED transition and the connection.expired
    // outbox row commit together inside this ONE @Transactional method,
    // the same discipline acceptConnection uses for connection.accepted.
    // This method is called by ConnectionExpiryScheduler through the
    // injected ConnectionService bean (see this interface method's own
    // comment for why that indirection — not a private helper on this
    // class — is what makes @Transactional actually apply per request).
    @Override
    @Transactional
    public void expireConnectionRequest(Long connectionId) {
        Optional<ConnectionRequest> maybeConnectionRequest = connectionRequestRepository.findById(connectionId);
        if (maybeConnectionRequest.isEmpty()) {
            return;
        }

        ConnectionRequest connectionRequest = maybeConnectionRequest.get();

        // Idempotency guard clause: the id list this method receives was
        // read in a SEPARATE, earlier transaction
        // (findOverdueConnectionRequestIds), so by the time this
        // transaction opens, the row may already have moved on — accepted
        // or declined by a user in between, or expired by a previous
        // scheduler tick that overlapped this one. Re-checking PENDING
        // here, rather than trusting the caller's list, is what makes
        // calling this method twice for the same id a safe no-op the
        // second time.
        if (connectionRequest.getStatus() != ConnectionStatus.PENDING) {
            return;
        }

        // Step 1 of 2: the local transition (Tell, Don't Ask — same as
        // acceptConnection/declineConnection).
        connectionRequest.transitionTo(ConnectionStatus.EXPIRED);
        ConnectionRequest saved = connectionRequestRepository.save(connectionRequest);

        // Step 2 of 2: the outbox row, in the SAME transaction as the
        // status update above. Connection Service has no idea Notification
        // Service exists — this only states the fact that a request timed
        // out with no response.
        ConnectionExpiredEvent event = new ConnectionExpiredEvent(
                UUID.randomUUID().toString(),
                saved.getId(),
                saved.getRequesterId()
        );
        // Partition key = connection_id - same ordering rationale as
        // connection.requested/connection.accepted above. Keeping this
        // connection's own requested -> accepted/expired events on one
        // partition is what makes their relative order trustworthy for any
        // consumer that cares (e.g. a saga participant reacting to whichever
        // terminal event arrives).
        outboxService.publish("connection.expired", saved.getId().toString(), event.eventId(), event);
    }

    // Pattern: Outbox — reuses the exact same outboxService.publish(...) call
    // (same topic name, same event shape, a fresh event_id per row) that
    // expireConnectionRequest uses for the TTL path above, so Notification
    // Service and any future consumer of connection.expired cannot tell an
    // admin-triggered expiry apart from a timed-out one at the wire level —
    // both are simply "this connection is no longer active," which is all
    // the ticket wants published (no new bulk/summary event type).
    //
    // @Transactional wraps the WHOLE loop here, deliberately unlike
    // expireConnectionRequest's per-row boundary: that method is invoked
    // once per id, many times per scheduler tick, from OUTSIDE this class
    // (through the Spring proxy), specifically so one bad row's rollback
    // can't take its siblings down with it. This method is invoked once per
    // admin action, for one user, and the ticket explicitly wants "clear
    // every active connection this suspended user has" to be a single
    // atomic unit — either the whole cleanup for this user commits, or none
    // of it does, so a suspend action never leaves the user half-cleared.
    @Override
    @Transactional
    public int expireActiveConnectionsForUser(Long userId) {
        List<ConnectionRequest> activeConnections = connectionRequestRepository
                .findByEitherPartyAndStatusIn(userId, List.of(ConnectionStatus.PENDING, ConnectionStatus.ACCEPTED));

        for (ConnectionRequest connectionRequest : activeConnections) {
            // Tell, Don't Ask (same as accept/decline/TTL-expire above) —
            // this entity decides how to update its own status/updated_at,
            // this method never reaches in with a raw setter.
            connectionRequest.transitionTo(ConnectionStatus.EXPIRED);
            ConnectionRequest saved = connectionRequestRepository.save(connectionRequest);

            ConnectionExpiredEvent event = new ConnectionExpiredEvent(
                    UUID.randomUUID().toString(),
                    saved.getId(),
                    saved.getRequesterId()
            );
            // Partition key = connection_id, same ordering rationale as every
            // other outboxService.publish call in this class — keeps this
            // connection's own event sequence on one partition even when an
            // admin action and a coincidental TTL tick both touch it.
            outboxService.publish("connection.expired", saved.getId().toString(), event.eventId(), event);
        }

        return activeConnections.size();
    }

    // Read-only, no @Transactional needed — same reasoning as
    // getPendingInbound/getActiveConnection above: a single derived-query
    // call, already wrapped in its own short transaction by Spring Data's
    // SimpleJpaRepository, with nothing else here for a wider boundary to
    // protect.
    //
    // ZoneOffset.UTC, not the server's default zone: "today" for this metric
    // must mean the same calendar day regardless of which time zone this
    // JVM happens to be deployed in — the ticket is explicit that this is a
    // UTC-day boundary, not a local one. Converting that LocalDate to its
    // start-of-day and start-of-next-day Instants here, then handing BOTH to
    // the repository as plain parameters, is what keeps
    // countByStatusInAndUpdatedAtGreaterThanEqualAndUpdatedAtLessThan
    // testable with any fixed instant instead of secretly depending on the
    // system clock itself.
    @Override
    public int countConnectionsAcceptedToday() {
        LocalDate todayUtc = LocalDate.now(ZoneOffset.UTC);
        Instant startOfDayUtc = todayUtc.atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant startOfNextDayUtc = todayUtc.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();

        // ACCEPTED *and* COMPLETED: a connection that was accepted today and has
        // since finished is still one "accepted today". Counting ACCEPTED alone
        // would make this admin number shrink the moment a pair meets and the chat
        // closes. Known limit, not fixed here: this uses updated_at as a stand-in
        // for "accepted at", and completing a connection bumps updated_at, so a
        // connection accepted yesterday but completed today lands in today's
        // count. A dedicated accepted_at column is the real fix.
        return (int) connectionRequestRepository.countByStatusInAndUpdatedAtGreaterThanEqualAndUpdatedAtLessThan(
                List.of(ConnectionStatus.ACCEPTED, ConnectionStatus.COMPLETED), startOfDayUtc, startOfNextDayUtc);
    }

    // Read-only, no @Transactional: a single repository read, same reasoning as
    // getActiveConnection above.
    //
    // Authorization lives here, not in the controller (thin-controller rule):
    // only the two people in a connection may read it. Without this check any
    // authenticated user could enumerate connection ids and learn who is paired
    // with whom - an IDOR (insecure direct object reference), where knowing an id
    // is mistaken for being allowed to see it.
    @Override
    public ConnectionResponse getConnection(Long connectionId, Long callerId) {
        ConnectionRequest connectionRequest = requireConnection(connectionId);

        boolean isParticipant = connectionRequest.getRequesterId().equals(callerId)
                || connectionRequest.getRecipientId().equals(callerId);
        if (!isParticipant) {
            throw ForbiddenConnectionActionException.notParticipant(connectionId, callerId);
        }

        return toResponseLazilyExpired(connectionRequest);
    }

    // Saga (Choreography), the closing step: Chat Service decided the
    // conversation is over and said so with chat.closed. Connection Service
    // reacts by closing ITS OWN records - the connection row and its saga row -
    // in one local transaction. It never calls Chat Service to ask; the event is
    // the whole story (Database per Service, Event-Driven Architecture).
    //
    // Both writes share this @Transactional boundary (and the consumer's, which
    // this joins) so the two tables cannot disagree: either the connection is
    // COMPLETED and its saga is completed, or neither changed and Kafka
    // redelivers.
    //
    // Guard clauses return quietly instead of throwing. This is called from a
    // Kafka consumer, where a thrown exception means "do not commit the offset,
    // redeliver" - fine for a transient failure, fatal for a permanent one. A
    // connection that no longer exists, or was already moved out of ACCEPTED
    // (e.g. EXPIRED by an admin suspension), will never become completable on
    // retry, so retrying it forever would block this partition behind one
    // unfixable message. The OPTIMISTIC LOCK (@Version on ConnectionRequest) is
    // the exception on purpose: if a concurrent writer wins the race, the
    // resulting exception propagates, the event is redelivered, and the retry
    // then sees the new status and takes the quiet path below.
    @Override
    @Transactional
    public void completeConnection(Long connectionId) {
        Optional<ConnectionRequest> found = connectionRequestRepository.findById(connectionId);
        if (found.isEmpty()) {
            log.warn("chat.closed referenced unknown connection {}, nothing to complete", connectionId);
            return;
        }

        ConnectionRequest connectionRequest = found.get();
        if (connectionRequest.getStatus() != ConnectionStatus.ACCEPTED) {
            log.info("Connection {} is {} not ACCEPTED, skipping completion",
                    connectionId, connectionRequest.getStatus());
            return;
        }

        // Defense in depth: the guard above already ensures ACCEPTED, but routing
        // the change through the same state-machine map as accept/decline keeps
        // "which transitions are legal" defined in exactly one place.
        assertValidTransition(connectionRequest.getStatus(), ConnectionStatus.COMPLETED);
        connectionRequest.transitionTo(ConnectionStatus.COMPLETED);
        connectionRequestRepository.save(connectionRequest);

        // ifPresent, not orElseThrow: a connection accepted before saga tracking
        // shipped has no saga row. Losing the saga bookkeeping for such a legacy
        // row is acceptable; failing to complete the connection itself is not.
        sagaStateRepository.findById(connectionId).ifPresentOrElse(
                saga -> {
                    saga.advanceTo(SAGA_STEP_COMPLETED, SAGA_STATUS_COMPLETED);
                    sagaStateRepository.save(saga);
                },
                () -> log.warn("No saga_state row for connection {}, completed the connection only", connectionId));
    }

    // Lazy expiry (T116), plain English first: a milk carton is off the moment
    // its date passes, not the moment someone gets round to throwing it away.
    // The scheduler is the person who throws cartons away (once a night in the
    // cloud); these helpers are every reader checking the date themselves, so
    // a late sweep can never show anyone an off carton. A PENDING request past
    // its deadline cannot be accepted or declined: it fails exactly like an
    // already-swept (EXPIRED) row would, with the same 409 from
    // InvalidStateTransitionException, so callers cannot tell the difference.
    private void assertNotPastDeadline(ConnectionRequest connectionRequest, ConnectionStatus to) {
        if (isPastDeadline(connectionRequest)) {
            throw new InvalidStateTransitionException(ConnectionStatus.EXPIRED, to);
        }
    }

    private boolean isPastDeadline(ConnectionRequest connectionRequest) {
        return connectionRequest.getStatus() == ConnectionStatus.PENDING
                && connectionRequest.getExpiresAt().isBefore(Instant.now());
    }

    // Single-row read path (GET /connections/{id}): report the status the row
    // WILL have once swept, without writing anything on a GET.
    private ConnectionResponse toResponseLazilyExpired(ConnectionRequest connectionRequest) {
        ConnectionResponse response = connectionMapper.toResponse(connectionRequest);
        if (!isPastDeadline(connectionRequest)) {
            return response;
        }
        return new ConnectionResponse(response.id(), response.requesterId(), response.recipientId(),
                ConnectionStatus.EXPIRED, response.createdAt(), response.expiresAt());
    }

    private ConnectionRequest requireConnection(Long connectionId) {
        return connectionRequestRepository.findById(connectionId)
                .orElseThrow(() -> new ConnectionNotFoundException(connectionId));
    }

    private void requireRecipient(ConnectionRequest connectionRequest, Long callerId) {
        if (!connectionRequest.getRecipientId().equals(callerId)) {
            throw new ForbiddenConnectionActionException(connectionRequest.getId(), callerId);
        }
    }

    private void assertValidTransition(ConnectionStatus from, ConnectionStatus to) {
        Set<ConnectionStatus> allowedNextStatuses = VALID_TRANSITIONS.getOrDefault(from, Set.of());
        if (!allowedNextStatuses.contains(to)) {
            throw new InvalidStateTransitionException(from, to);
        }
    }
}
