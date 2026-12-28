package com.shareconnectsave.connection.outbox;

import java.util.UUID;

// Observer pattern (in-process flavour), plain English first: think of a
// doorbell on a parcel shelf. Whoever puts a parcel on the shelf (the outbox
// row) presses the bell, and whoever is listening (OutboxRelay) wakes up and
// collects it, without the person pressing the bell needing to know who, or
// whether anybody, is listening.
//
// Why it exists here: the relay used to knock on the database every 500 ms to
// ask "any parcels?". A serverless database that is knocked on all day never
// gets to sleep (and is billed for every awake minute), so the relay is now
// woken by this event right after the business transaction commits, and the
// old timer survives only as a slow safety net.
//
// Deliberately carries only the row id: the relay never trusts the event for
// content, it re-reads PENDING rows from the table, so a lost or duplicated
// event can never lose or duplicate a message (the table is the source of
// truth, the event is only a hint).
public record OutboxEventRecorded(UUID outboxEventId) {
}
