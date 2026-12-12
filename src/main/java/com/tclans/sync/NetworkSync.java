package com.tclans.sync;

import redis.clients.jedis.Jedis;
import redis.clients.jedis.Pipeline;
import redis.clients.jedis.Response;
import redis.clients.jedis.StreamEntryID;
import redis.clients.jedis.params.SetParams;
import redis.clients.jedis.params.XAddParams;
import redis.clients.jedis.params.XReadParams;
import redis.clients.jedis.params.XTrimParams;
import redis.clients.jedis.resps.StreamEntry;

import javax.sql.DataSource;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Independent Redis Streams reader plus a leased transactional-outbox publisher.
 * All network/disk/JDBC operations run on this service's daemon workers. The invalidation listener
 * must be nonblocking; reconciliation must return promptly with an asynchronous completion stage.
 * Redis is never a balance, membership or permission authority.
 */
public final class NetworkSync implements AutoCloseable {
    public record Config(String redisUri, String stream, String serverId, Duration heartbeatInterval,
                         Duration heartbeatTimeout, Duration reconcileInterval, Duration retention,
                         int batchSize, long maxStreamEntries, int socketTimeoutMillis) {
        public Config {
            URI uri = URI.create(Objects.requireNonNull(redisUri));
            if (!("redis".equals(uri.getScheme()) || "rediss".equals(uri.getScheme())))
                throw new IllegalArgumentException("Redis URI must use redis:// or rediss://");
            if (stream == null || stream.isBlank() || stream.length() > 128 || serverId == null || serverId.isBlank() || serverId.length() > 128)
                throw new IllegalArgumentException("Invalid stream or server ID");
            Objects.requireNonNull(heartbeatInterval); Objects.requireNonNull(heartbeatTimeout);
            Objects.requireNonNull(reconcileInterval); Objects.requireNonNull(retention);
            if (heartbeatInterval.toMillis() < 1000 || heartbeatTimeout.toMillis() < heartbeatInterval.toMillis() * 2
                    || reconcileInterval.toMillis() < 10_000 || retention.compareTo(heartbeatTimeout) < 0
                    || batchSize < 1 || batchSize > 512 || maxStreamEntries < 1000
                    || socketTimeoutMillis < 6_000 || socketTimeoutMillis > 30_000)
                throw new IllegalArgumentException("Unsafe network timing or capacity setting");
        }
        public static Config defaults(String redisUri, String stream, String serverId) {
            return new Config(redisUri, stream, serverId, Duration.ofSeconds(15), Duration.ofSeconds(45),
                    Duration.ofMinutes(15), Duration.ofDays(7), 128, 1_000_000, 8_000);
        }
    }

    public record Health(boolean verified, boolean connected, boolean reconciled, String generation,
                         String cursor, long heartbeatAgeMillis, long lagMillis, long lastReconciledAt,
                         long recoveries, long publishedEvents, long receivedEvents, String lastError) {}

    private final DataSource database;
    private final Config config;
    private final Path cursorFile;
    private final Consumer<ChangeEvent> invalidation;
    private final Supplier<? extends CompletionStage<Void>> reconcileActive;
    private final Consumer<String> logger;
    private final ScheduledExecutorService workers = Executors.newScheduledThreadPool(3, runnable -> {
        Thread thread = new Thread(runnable, "TwilightClans-network"); thread.setDaemon(true); return thread;
    });
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean reconciling = new AtomicBoolean();
    private final AtomicLong trustEpoch = new AtomicLong();
    private final AtomicLong recoveries = new AtomicLong();
    private final AtomicLong published = new AtomicLong();
    private final AtomicLong received = new AtomicLong();
    private final PublisherWakeup publisherWakeup;
    private final String owner;
    private volatile Jedis readerConnection;
    private volatile Jedis publisherConnection;
    private volatile boolean connected;
    private volatile boolean reconciled;
    private volatile String generation = "";
    private volatile StreamEntryID cursor = new StreamEntryID("0-0");
    private volatile long lastHeartbeatNanos;
    private volatile long lagMillis;
    private volatile long lastReconciledAt;
    private volatile String lastError = "Starting; database reconciliation required";
    private volatile long nextReconcileAt;
    private volatile long publisherRetryAfterNanos;
    private long redisClockOffsetMillis;
    private long lastHeartbeatPublished;
    private long lastTrimAt;
    private long lastLogAt;

    public NetworkSync(DataSource database, Config config, Path cursorFile, Consumer<ChangeEvent> invalidation,
                       Supplier<? extends CompletionStage<Void>> reconcileActive, Consumer<String> logger) {
        this.database = Objects.requireNonNull(database); this.config = Objects.requireNonNull(config);
        this.cursorFile = Objects.requireNonNull(cursorFile); this.invalidation = Objects.requireNonNull(invalidation);
        this.reconcileActive = Objects.requireNonNull(reconcileActive); this.logger = Objects.requireNonNull(logger);
        this.owner = UUID.randomUUID().toString();
        this.nextReconcileAt = System.currentTimeMillis() + jitter(1_000, 5_000);
        this.publisherWakeup=new PublisherWakeup(workers,
                ()->running.get()&&System.nanoTime()>=publisherRetryAfterNanos,this::publishTick);
    }

    public void start() {
        if (!running.compareAndSet(false, true)) throw new IllegalStateException("Network sync already started");
        workers.execute(this::readLoop);
        // The lease holder also discovers commits made on other Paper nodes within this poll interval.
        workers.scheduleWithFixedDelay(this::wakePublisher, jitter(0, 250), 250, TimeUnit.MILLISECONDS);
        workers.scheduleWithFixedDelay(this::maintenance, jitter(500, 1500), 1000, TimeUnit.MILLISECONDS);
    }

    public boolean trusted() { return health().verified(); }

    /** Post-commit notification; safe on the server thread and coalesced with concurrent commits. */
    public void wakePublisher() {
        if(running.get())publisherWakeup.request();
    }

    public Health health() {
        long heartbeatAge = lastHeartbeatNanos == 0 ? Long.MAX_VALUE
                : TimeUnit.NANOSECONDS.toMillis(Math.max(0, System.nanoTime() - lastHeartbeatNanos));
        boolean trusted = running.get() && connected && reconciled && heartbeatAge < config.heartbeatTimeout().toMillis()
                && lagMillis < config.heartbeatTimeout().toMillis();
        return new Health(trusted, connected, reconciled, generation, cursor.toString(), heartbeatAge,
                lagMillis, lastReconciledAt, recoveries.get(), published.get(), received.get(), lastError);
    }

    /** Known local uncertainty must immediately invalidate PvP trust; reads/writes still use MariaDB. */
    public void invalidateTrust(String reason) {
        reconciled = false; trustEpoch.incrementAndGet(); lastError = Objects.requireNonNull(reason);
        nextReconcileAt = Math.min(nextReconcileAt, System.currentTimeMillis() + jitter(250, 2000));
    }

    private Jedis connect() { return new Jedis(URI.create(config.redisUri()), 3_000, config.socketTimeoutMillis()); }

    private void readLoop() {
        loadCursor();
        int failures = 0;
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            try (Jedis redis = connect()) {
                readerConnection = redis;
                inspectHistory(redis, true);
                connected = true;
                requestReconciliation();
                failures = 0;
                long lastInspection = 0;
                while (running.get()) {
                    if (System.nanoTime() - lastInspection > TimeUnit.SECONDS.toNanos(5)) {
                        inspectHistory(redis, false); lastInspection = System.nanoTime();
                    }
                    var batches = redis.xread(XReadParams.xReadParams().count(config.batchSize()).block(5_000),
                            Map.of(config.stream(), cursor));
                    if (batches == null) continue;
                    for (var batch : batches) {
                        for (StreamEntry item : batch.getValue()) {
                            ChangeEvent event = ChangeEvent.parse(item.getFields());
                            if (!event.generation().equals(generation)) {
                                resetToHead(redis, "Event stream generation changed");
                                break;
                            }
                            if (event.type().equals("HEARTBEAT")) {
                                long estimatedRedisNow = System.currentTimeMillis() + redisClockOffsetMillis;
                                long age = Math.max(0, estimatedRedisNow - item.getID().getTime());
                                if (age < config.heartbeatTimeout().toMillis())
                                    lastHeartbeatNanos = System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(age);
                            } else invalidation.accept(event);
                            // Advance only after the cache invalidation has completed successfully.
                            cursor = item.getID(); received.incrementAndGet();
                        }
                    }
                    saveCursor();
                }
            } catch (Exception failure) {
                if (!running.get()) break; // Closing the blocking reader is part of normal shutdown.
                connected = false; lastHeartbeatNanos = 0;
                invalidateTrust("Stream reader unavailable: " + failure.getClass().getSimpleName());
                logThrottled(lastError);
                if (!pause(Math.min(30_000L, 500L << Math.min(failures++, 5)) + jitter(0, 1000))) break;
            } finally { readerConnection = null; }
        }
    }

    private void inspectHistory(Jedis redis, boolean reconnect) {
        List<String> time = redis.time();
        long serverTime = Long.parseLong(time.get(0)) * 1000 + Long.parseLong(time.get(1)) / 1000;
        redisClockOffsetMillis = serverTime - System.currentTimeMillis();
        String remoteGeneration = redis.get(config.stream() + ":generation");
        var first = redis.xrange(config.stream(), "-", "+", 1);
        var last = redis.xrevrange(config.stream(), "+", "-", 1);
        StreamEntryID head = last.isEmpty() ? new StreamEntryID("0-0") : last.getFirst().getID();
        boolean missing = !cursor.equals(new StreamEntryID("0-0")) && (first.isEmpty()
                || cursor.compareTo(first.getFirst().getID()) < 0 || cursor.compareTo(head) > 0);
        boolean changed = remoteGeneration == null || !generation.equals(remoteGeneration);
        if (changed || missing) {
            invalidateTrust(changed ? "Redis generation unavailable/changed" : "Redis history was trimmed or rolled back");
            generation = remoteGeneration == null ? "" : remoteGeneration;
            cursor = head; lastHeartbeatNanos = 0; lagMillis = 0;
            recoveries.incrementAndGet(); saveCursor();
            primeHeartbeat(redis);
            requestReconciliation();
        } else {
            lagMillis = Math.max(0, head.getTime() - cursor.getTime());
            if (lagMillis >= config.heartbeatTimeout().toMillis()) {
                invalidateTrust("Redis reader is behind the stream head");
                // Bound catch-up work: SQL remains authoritative and the active cache is reconciled.
                cursor = head; lastHeartbeatNanos = 0; lagMillis = 0; recoveries.incrementAndGet();
                saveCursor(); primeHeartbeat(redis);requestReconciliation();
            } else if (reconnect) invalidateTrust("Redis reconnected; verifying active data");
        }
    }

    private void resetToHead(Jedis redis, String reason) {
        invalidateTrust(reason);
        generation = Objects.requireNonNullElse(redis.get(config.stream() + ":generation"), "");
        var last = redis.xrevrange(config.stream(), "+", "-", 1);
        cursor = last.isEmpty() ? new StreamEntryID("0-0") : last.getFirst().getID();
        lastHeartbeatNanos = 0; lagMillis = 0; recoveries.incrementAndGet();
        saveCursor(); primeHeartbeat(redis);requestReconciliation();
    }

    /** A cursor reset may skip the current heartbeat; SQL reconciliation remains an independent trust barrier. */
    private void primeHeartbeat(Jedis redis) {
        if(generation.isEmpty())return;
        String expected=generation;
        var recent=redis.xrevrange(config.stream(),"+","-",128);
        List<String> time=redis.time();
        long serverNow=Long.parseLong(time.get(0))*1000+Long.parseLong(time.get(1))/1000;
        if(!expected.equals(redis.get(config.stream()+":generation")))return;
        redisClockOffsetMillis=serverNow-System.currentTimeMillis();
        for(StreamEntry entry:recent) {
            ChangeEvent event;
            try{event=ChangeEvent.parse(entry.getFields());}
            catch(IllegalArgumentException|NullPointerException malformed){continue;}
            if(!event.type().equals("HEARTBEAT")||!event.generation().equals(expected))continue;
            long age=serverNow-entry.getID().getTime();
            if(age>=0&&age<config.heartbeatTimeout().toMillis())
                lastHeartbeatNanos=System.nanoTime()-TimeUnit.MILLISECONDS.toNanos(age);
            return;
        }
    }

    private void maintenance() {
        if (!running.get()) return;
        try {
            Health current = health();
            if (current.connected() && current.heartbeatAgeMillis() >= config.heartbeatTimeout().toMillis() && reconciled)
                invalidateTrust("No fresh stream heartbeat");
            if (System.currentTimeMillis() >= nextReconcileAt) requestReconciliation();
        } catch (Exception failure) { invalidateTrust("Network maintenance failed"); logThrottled(lastError); }
    }

    private void requestReconciliation() {
        if (!running.get() || !reconciling.compareAndSet(false, true)) return;
        long epoch = trustEpoch.get();
        nextReconcileAt = System.currentTimeMillis() + config.reconcileInterval().toMillis()
                + jitter(0, Math.max(1000, config.reconcileInterval().toMillis() / 10));
        try {
            CompletionStage<Void> stage = Objects.requireNonNull(reconcileActive.get(), "Reconciliation returned null");
            stage.whenComplete((ignored, failure) -> {
                if (failure == null && epoch == trustEpoch.get() && running.get()) {
                    lastReconciledAt = System.currentTimeMillis(); reconciled = true; lastError = "";
                } else if (failure != null) {
                    reconciled = false; lastError = "Active database reconciliation failed";
                    nextReconcileAt = System.currentTimeMillis() + jitter(3000, 8000);
                    logThrottled(lastError);
                } else nextReconcileAt = System.currentTimeMillis() + jitter(250, 2000);
                reconciling.set(false);
            });
        } catch (Exception failure) {
            reconciling.set(false); reconciled = false; lastError = "Cannot schedule database reconciliation";
            nextReconcileAt = System.currentTimeMillis() + jitter(3000, 8000); logThrottled(lastError);
        }
    }

    private boolean publishTick() {
        if (!running.get()) return false;
        try {
            long now = acquirePublisherLease();
            if (now < 0) {
                publisherRetryAfterNanos=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(250);
                return false;
            }
            publisherRetryAfterNanos=0;
            Jedis redis = publisherConnection;
            if (redis == null) publisherConnection = redis = connect();
            String epoch = redis.get(config.stream() + ":generation");
            if (epoch == null) {
                redis.set(config.stream() + ":generation", UUID.randomUUID().toString(), SetParams.setParams().nx());
                epoch = Objects.requireNonNull(redis.get(config.stream() + ":generation"));
            }
            if (now - lastHeartbeatPublished >= config.heartbeatInterval().toMillis()) {
                ChangeEvent heartbeat = new ChangeEvent(UUID.randomUUID(), "HEARTBEAT", null, 0, now, 1, epoch);
                redis.xadd(config.stream(), addParams(), heartbeat.fields());
                lastHeartbeatPublished = now; published.incrementAndGet();
            }
            List<OutboxRow> rows = outbox();
            if (!rows.isEmpty()) {
                List<Response<StreamEntryID>> responses = new ArrayList<>(rows.size());
                try (Pipeline pipeline = redis.pipelined()) {
                    for (OutboxRow row : rows) {
                        ChangeEvent event = new ChangeEvent(row.eventId(), row.type(), row.clanId(), row.version(), row.createdAt(), 1, epoch);
                        responses.add(pipeline.xadd(config.stream(), addParams(), event.fields()));
                    }
                    pipeline.sync();
                    // Failed/ambiguous batches remain unpublished. Retries are safe invalidation duplicates.
                    for (Response<StreamEntryID> response : responses) Objects.requireNonNull(response.get());
                }
                acknowledge(rows, now); published.addAndGet(rows.size());
                // A full batch may have more committed rows behind it; drain them without a timer wait.
                if(rows.size()==config.batchSize())publisherWakeup.request();
            }
            if (now - lastTrimAt > 60_000) {
                long cutoff = Math.max(0, redis.time().stream().findFirst().map(Long::parseLong).orElseThrow() * 1000 - config.retention().toMillis());
                redis.xtrim(config.stream(), XTrimParams.xTrimParams().minId(cutoff + "-0").approximateTrimming());
                pruneOutbox(now); lastTrimAt = now;
            }
            return true;
        } catch (Exception failure) {
            Jedis redis = publisherConnection; publisherConnection = null;
            if (redis != null) try { redis.close(); } catch (Exception ignored) {}
            publisherRetryAfterNanos=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(500);
            if (!running.get()) return false;
            invalidateTrust("Outbox publisher unavailable: " + failure.getClass().getSimpleName()); logThrottled(lastError);
            return false;
        }
    }

    /** Serial ownership of the Jedis publisher, without losing requests made while a batch is in flight. */
    static final class PublisherWakeup implements AutoCloseable {
        private final Executor executor;
        private final BooleanSupplier ready;
        private final BooleanSupplier publish;
        private final AtomicBoolean pending=new AtomicBoolean();
        private final AtomicBoolean active=new AtomicBoolean();
        private volatile boolean open=true;
        PublisherWakeup(Executor executor,BooleanSupplier ready,BooleanSupplier publish) {
            this.executor=Objects.requireNonNull(executor);this.ready=Objects.requireNonNull(ready);this.publish=Objects.requireNonNull(publish);
        }
        void request() {
            if(!open)return;
            pending.set(true);schedule();
        }
        private void schedule() {
            if(!open||!ready.getAsBoolean()||!active.compareAndSet(false,true))return;
            try{executor.execute(this::drain);}
            catch(RejectedExecutionException stopped){active.set(false);}
        }
        private void drain() {
            boolean success=false;
            try {
                for(int pass=0;pass<4&&open&&pending.getAndSet(false);pass++) {
                    success=publish.getAsBoolean();
                    if(!success)break;
                }
            } finally {
                active.set(false);
                // An unavailable lease/backend waits for the bounded fallback poll or another commit.
                if(open&&success&&pending.get())schedule();
            }
        }
        @Override public void close(){open=false;pending.set(false);}
    }

    private XAddParams addParams() { return XAddParams.xAddParams().maxLen(config.maxStreamEntries()).approximateTrimming(); }
    private record OutboxRow(UUID eventId, String type, UUID clanId, long version, long createdAt) {}

    private long acquirePublisherLease() throws SQLException {
        try (Connection connection = database.getConnection()) {
            long now = PresenceService.databaseTime(connection);
            try (PreparedStatement insert = PresenceService.prepare(connection,
                    "INSERT IGNORE INTO tc_sync_lease(lease_key,owner,expires_at) VALUES('outbox-publisher','',0)")) { insert.executeUpdate(); }
            try (PreparedStatement update = PresenceService.prepare(connection,
                    "UPDATE tc_sync_lease SET owner=?,expires_at=? WHERE lease_key='outbox-publisher' AND (expires_at<? OR owner=?)")) {
                update.setString(1, owner); update.setLong(2, Math.addExact(now, Math.max(30_000, config.heartbeatInterval().toMillis() * 2)));
                update.setLong(3, now); update.setString(4, owner);
                return update.executeUpdate() > 0 ? now : -1;
            }
        }
    }

    private List<OutboxRow> outbox() throws SQLException {
        List<OutboxRow> result = new ArrayList<>();
        try (Connection connection = database.getConnection(); PreparedStatement statement = PresenceService.prepare(connection,
                "SELECT event_id,event_type,clan_uuid,clan_version,created_at FROM tc_outbox WHERE published_at IS NULL ORDER BY id LIMIT ?")) {
            statement.setInt(1, config.batchSize());
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    String clan = rows.getString(3);
                    result.add(new OutboxRow(UUID.fromString(rows.getString(1)), rows.getString(2), clan == null ? null : UUID.fromString(clan), rows.getLong(4), rows.getLong(5)));
                }
            }
        }
        return result;
    }

    private void acknowledge(List<OutboxRow> rows, long now) throws SQLException {
        try (Connection connection = database.getConnection()) {
            connection.setAutoCommit(false);
            try (PreparedStatement statement = PresenceService.prepare(connection,
                    "UPDATE tc_outbox SET published_at=? WHERE event_id=? AND published_at IS NULL")) {
                for (OutboxRow row : rows) { statement.setLong(1, now); statement.setString(2, row.eventId().toString()); statement.addBatch(); }
                statement.executeBatch(); connection.commit();
            } catch (SQLException failure) { connection.rollback(); throw failure; }
        }
    }

    private void pruneOutbox(long now) throws SQLException {
        try (Connection connection = database.getConnection()) {
            try(PreparedStatement statement = PresenceService.prepare(connection,
                    "DELETE FROM tc_outbox WHERE published_at IS NOT NULL AND published_at<? LIMIT 1000")){
                statement.setLong(1, now-config.retention().toMillis()); statement.executeUpdate();
            }
            // Hosts that went offline before reading their queued chat notices need no offline mailbox.
            try(PreparedStatement expired=PresenceService.prepare(connection,"DELETE FROM tc_player_notices WHERE expires_at<=? LIMIT 1000")){
                expired.setLong(1,now);expired.executeUpdate();
            }
        }
    }

    private void loadCursor() {
        try {
            if (!Files.exists(cursorFile)) return;
            List<String> values = Files.readAllLines(cursorFile);
            if (values.size() != 2 || values.getFirst().length() > 128) throw new IOException("Invalid stream cursor");
            generation = values.getFirst(); cursor = new StreamEntryID(values.get(1));
        } catch (Exception failure) {
            generation = ""; cursor = new StreamEntryID("0-0"); lastError = "Cursor reset; authoritative reconciliation required";
            logThrottled(lastError);
        }
    }

    private void saveCursor() {
        try { ServerIdentity.atomicWrite(cursorFile, generation + "\n" + cursor + "\n"); }
        catch (IOException failure) { throw new IllegalStateException("Cannot durably save stream cursor", failure); }
    }

    private synchronized void logThrottled(String text) {
        long now = System.currentTimeMillis();
        if (now - lastLogAt > 15_000) { lastLogAt = now; logger.accept(text); }
    }

    private static long jitter(long minimum, long maximum) { return maximum <= minimum ? minimum : ThreadLocalRandom.current().nextLong(minimum, maximum + 1); }
    private boolean pause(long milliseconds) {
        try { Thread.sleep(milliseconds); return running.get(); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return false; }
    }

    @Override public void close() {
        running.set(false); connected = false; reconciled = false; trustEpoch.incrementAndGet();
        publisherWakeup.close();
        Jedis reader = readerConnection, publisher = publisherConnection;
        if (reader != null) try { reader.close(); } catch (Exception ignored) {}
        if (publisher != null) try { publisher.close(); } catch (Exception ignored) {}
        workers.shutdownNow();
    }
}
