package com.tclans.sync;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Small invalidation messages only: balances and permissions must always come from MariaDB. */
public record ChangeEvent(UUID eventId, String type, UUID clanId, long clanVersion,
                          long createdAt, int schemaVersion, String generation) {
    public ChangeEvent {
        Objects.requireNonNull(eventId); Objects.requireNonNull(type); Objects.requireNonNull(generation);
        if (schemaVersion != 1 || clanVersion < 0 || createdAt < 0)
            throw new IllegalArgumentException("Unsupported or malformed network event");
        if (!type.equals("HEARTBEAT") && !type.equals("CHANGED") && !type.equals("DELETED"))
            throw new IllegalArgumentException("Unsupported event type: " + type);
        if (!type.equals("HEARTBEAT") && clanId == null) throw new IllegalArgumentException("Clan UUID required");
    }

    public Map<String, String> fields() {
        return Map.of("event_id", eventId.toString(), "event_type", type,
                "clan_uuid", clanId == null ? "" : clanId.toString(), "clan_version", Long.toString(clanVersion),
                "created_at", Long.toString(createdAt), "schema_version", Integer.toString(schemaVersion),
                "generation", generation);
    }

    public static ChangeEvent parse(Map<String, String> fields) {
        if (fields.size() > 16 || fields.values().stream().anyMatch(v -> v == null || v.length() > 512))
            throw new IllegalArgumentException("Oversized event");
        String clan = Objects.requireNonNull(fields.get("clan_uuid"));
        return new ChangeEvent(UUID.fromString(fields.get("event_id")), fields.get("event_type"),
                clan.isEmpty() ? null : UUID.fromString(clan), Long.parseLong(fields.get("clan_version")),
                Long.parseLong(fields.get("created_at")), Integer.parseInt(fields.get("schema_version")),
                fields.get("generation"));
    }
}
