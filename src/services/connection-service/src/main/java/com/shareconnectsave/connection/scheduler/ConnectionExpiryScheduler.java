package com.shareconnectsave.connection.scheduler;

import com.shareconnectsave.connection.ConnectionService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

// Single Responsibility (SOLID-S): this class owns exactly one decision —
// WHEN to check for overdue connection requests. It has
// no idea what "overdue" means, what a valid state transition looks like,
// or what a connection.expired event contains — all of that is
// ConnectionService's job, same split OutboxRelay/IOutboxService already
// uses elsewhere in this service. This is also the first @Scheduled job in
// the whole platform (Phase 5's "TTL expiry runs on schedule").
//
// This is where the per-request loop and its try/catch live, NOT inside
// ConnectionServiceImpl — see ConnectionService.expireConnectionRequest's
// own comment for the Spring self-invocation reason a real per-request
// @Transactional boundary requires crossing an actual bean boundary like
// this one.
//
// Configurable schedule (T116, Twelve-Factor config): the "when" is now ONE
// property, connection.expiry.schedule (env CONNECTION_EXPIRY_SCHEDULE), that
// is either
//   - digits  = a fixed rate in milliseconds, e.g. 60000 (the local default,
//               identical to the old hard-coded fixedRate = 60_000), or
//   - anything else = a Spring cron expression, e.g. "0 0 3 * * *" (cloud:
//               once a day at 03:00, the same window as the nightly pruners).
// Why a SchedulingConfigurer instead of an annotation: @Scheduled needs the
// kind of schedule (fixedRate vs cron) fixed at compile time, so "either a
// number or a cron string from an env var" cannot be expressed with it.
// SchedulingConfigurer is Spring's programmatic hook for registering tasks
// once the property value is known at startup.
// Why it matters: a serverless database that is polled every minute never
// pauses; the cloud sweeps once a night and relies on lazy expiry on the read
// paths (ConnectionServiceImpl) so a late sweep is invisible to users.
@Component
@Slf4j
public class ConnectionExpiryScheduler implements SchedulingConfigurer {

    private final ConnectionService connectionService;
    private final String schedule;

    public ConnectionExpiryScheduler(
            ConnectionService connectionService,
            @Value("${connection.expiry.schedule:60000}") String schedule) {
        this.connectionService = connectionService;
        this.schedule = schedule.trim();
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar taskRegistrar) {
        // Guard clause first: the common (numeric) case returns early, the
        // cron case is the fall-through.
        if (schedule.matches("\\d+")) {
            taskRegistrar.addFixedRateTask(this::expireOverdueConnectionRequests,
                    Duration.ofMillis(Long.parseLong(schedule)));
            log.info("Connection expiry sweep scheduled at a fixed rate of {} ms", schedule);
            return;
        }
        taskRegistrar.addCronTask(this::expireOverdueConnectionRequests, schedule);
        log.info("Connection expiry sweep scheduled with cron '{}'", schedule);
    }

    public void expireOverdueConnectionRequests() {
        List<Long> overdueConnectionIds = connectionService.findOverdueConnectionRequestIds();

        // Resilience: one bad row must not take the rest of this tick down
        // with it. Each iteration is deliberately its own try/catch — NOT
        // one try/catch wrapped around the whole loop — precisely so a
        // single failing expireConnectionRequest call (e.g. an unexpected
        // constraint violation on one row) is logged and skipped while
        // every other overdue request in this same tick still gets
        // processed. A failure here is always the LOCAL DB transaction for
        // that one row failing to commit — never a Kafka/OutboxRelay
        // failure, since IOutboxService.publish only ever writes a
        // PENDING row to this service's own outbox table; OutboxRelay's
        // later, separate poll-and-publish step has its own retry loop and
        // cannot make this method throw.
        for (Long connectionId : overdueConnectionIds) {
            try {
                connectionService.expireConnectionRequest(connectionId);
            } catch (Exception e) {
                log.error("Failed to expire connection request {}", connectionId, e);
            }
        }

        if (!overdueConnectionIds.isEmpty()) {
            log.info("Expired {} overdue connection request(s)", overdueConnectionIds.size());
        }
    }
}
