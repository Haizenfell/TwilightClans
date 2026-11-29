package com.tclans.sync;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Collection;
import java.util.HashSet;
import java.util.Objects;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.Optional;

/** Synchronous JDBC facade. Call only from a bounded I/O executor, never from a Paper event. */
public final class PresenceService {
    public record Session(UUID playerId, UUID sessionId, String name) {
        public Session { Objects.requireNonNull(playerId); Objects.requireNonNull(sessionId); Objects.requireNonNull(name); }
    }
    private final DataSource source;
    private final String serverId;
    private final long lifetime;

    public PresenceService(DataSource source, String serverId, Duration lifetime) {
        this.source = Objects.requireNonNull(source); this.serverId = Objects.requireNonNull(serverId);
        this.lifetime = lifetime.toMillis();
        if (this.lifetime < 10_000 || this.lifetime > 300_000) throw new IllegalArgumentException("Presence lifetime must be 10..300 seconds");
    }

    public Session join(UUID player, String name) throws SQLException {
        if (name == null || !name.matches("[A-Za-z0-9_]{1,16}")) throw new IllegalArgumentException("Invalid Minecraft player name");
        Session session = new Session(player, UUID.randomUUID(), name);
        try (Connection connection = source.getConnection()) {
            long now = databaseTime(connection);
            try (PreparedStatement statement = prepare(connection,
                    "INSERT INTO tc_presence(player_uuid,server_id,session_uuid,player_name,last_join_at,expires_at) VALUES(?,?,?,?,?,?) " +
                    "ON DUPLICATE KEY UPDATE server_id=VALUES(server_id),session_uuid=VALUES(session_uuid),player_name=VALUES(player_name),last_join_at=VALUES(last_join_at),expires_at=VALUES(expires_at)")) {
                statement.setString(1, player.toString()); statement.setString(2, serverId);
                statement.setString(3, session.sessionId().toString()); statement.setString(4, name);
                statement.setLong(5, now); statement.setLong(6, Math.addExact(now, lifetime)); statement.executeUpdate();
            }
        }
        return session;
    }

    /** Heal a failed local join only after the old presence expired; a fresh session always wins. */
    public Optional<Session> recover(UUID player,String name)throws SQLException {
        Objects.requireNonNull(player);
        if(name==null||!name.matches("[A-Za-z0-9_]{1,16}"))throw new IllegalArgumentException("Invalid Minecraft player name");
        Session session=new Session(player,UUID.randomUUID(),name);
        try(Connection connection=source.getConnection()) {
            long now=databaseTime(connection);
            // Conditional assignments inspect the old expiry; update expiry LAST so no fresh owner is overwritten.
            try(PreparedStatement statement=prepare(connection,
                    "INSERT INTO tc_presence(player_uuid,server_id,session_uuid,player_name,last_join_at,expires_at) VALUES(?,?,?,?,?,?) "
                    +"ON DUPLICATE KEY UPDATE server_id=IF(expires_at<=?,VALUES(server_id),server_id),"
                    +"session_uuid=IF(expires_at<=?,VALUES(session_uuid),session_uuid),"
                    +"player_name=IF(expires_at<=?,VALUES(player_name),player_name),"
                    +"last_join_at=IF(expires_at<=?,VALUES(last_join_at),last_join_at),"
                    +"expires_at=IF(expires_at<=?,VALUES(expires_at),expires_at)")) {
                statement.setString(1,player.toString());statement.setString(2,serverId);
                statement.setString(3,session.sessionId().toString());statement.setString(4,name);
                statement.setLong(5,now);statement.setLong(6,Math.addExact(now,lifetime));
                for(int i=7;i<=11;i++)statement.setLong(i,now);
                statement.executeUpdate();
            }
            try(PreparedStatement statement=prepare(connection,
                    "SELECT 1 FROM tc_presence WHERE player_uuid=? AND server_id=? AND session_uuid=? AND expires_at>?")) {
                statement.setString(1,player.toString());statement.setString(2,serverId);statement.setString(3,session.sessionId().toString());
                statement.setLong(4,databaseTime(connection));
                try(ResultSet result=statement.executeQuery()){return result.next()?Optional.of(session):Optional.empty();}
            }
        }
    }

    /** Returns UUIDs whose session was superseded; an old server must not steal them back. */
    public Set<UUID> heartbeat(Collection<Session> sessions) throws SQLException {
        Set<UUID> superseded = new HashSet<>();
        List<Session> snapshot = List.copyOf(sessions);
        try (Connection connection = source.getConnection(); PreparedStatement statement = prepare(connection,
                "UPDATE tc_presence SET expires_at=? WHERE player_uuid=? AND server_id=? AND session_uuid=?")) {
            long expiry = Math.addExact(databaseTime(connection), lifetime);
            for (int start = 0; start < snapshot.size(); start += 128) {
                int end = Math.min(snapshot.size(), start + 128);
                for (int i = start; i < end; i++) {
                    Session session = snapshot.get(i);
                    statement.setLong(1, expiry); statement.setString(2, session.playerId().toString());
                    statement.setString(3, serverId); statement.setString(4, session.sessionId().toString());
                    statement.addBatch();
                }
                int[] results = statement.executeBatch();
                for (int i = 0; i < results.length; i++) {
                    if (results[i] == Statement.EXECUTE_FAILED) throw new SQLException("Presence heartbeat update failed");
                    if (results[i] == 0) superseded.add(snapshot.get(start + i).playerId());
                }
                statement.clearBatch();
            }
        }
        return Set.copyOf(superseded);
    }

    public void quit(Session session) throws SQLException {
        try (Connection connection = source.getConnection(); PreparedStatement statement = prepare(connection,
                "UPDATE tc_presence SET expires_at=0 WHERE player_uuid=? AND server_id=? AND session_uuid=?")) {
            statement.setString(1, session.playerId().toString()); statement.setString(2, serverId);
            statement.setString(3, session.sessionId().toString()); statement.executeUpdate();
        }
    }

    public boolean online(UUID player) throws SQLException {
        try (Connection connection = source.getConnection(); PreparedStatement statement = prepare(connection,
                "SELECT 1 FROM tc_presence WHERE player_uuid=? AND expires_at>?")) {
            statement.setString(1, player.toString()); statement.setLong(2, databaseTime(connection));
            try (ResultSet rows = statement.executeQuery()) { return rows.next(); }
        }
    }

    static PreparedStatement prepare(Connection connection, String sql) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql); statement.setQueryTimeout(5); return statement;
    }

    static long databaseTime(Connection connection) throws SQLException {
        try (PreparedStatement statement = prepare(connection, "SELECT CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000 AS SIGNED)");
             ResultSet rows = statement.executeQuery()) {
            if (!rows.next()) throw new SQLException("Cannot read database clock");
            return rows.getLong(1);
        }
    }
}
