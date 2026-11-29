package com.tclans.sync;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Function;

/** Bounded single-flight cache. Each in-flight read is fenced against later invalidations/eviction. */
public final class VersionedCache<K, V> {
    public record Snapshot<V>(long version, boolean deleted, V value) {
        public Snapshot { if (version < 0 || !deleted && value == null) throw new IllegalArgumentException("Invalid cache snapshot"); }
    }
    public record View<V>(Snapshot<V> snapshot, boolean verified) {}
    public static final class StaleReadException extends RuntimeException {
        public StaleReadException() { super("The read overlapped a newer invalidation; retry asynchronously"); }
    }
    private static final class Cell<V> {
        Snapshot<V> snapshot;
        boolean valid;
        long floor;
        long generation;
        CompletableFuture<Snapshot<V>> loading;
    }
    private final LinkedHashMap<K, Cell<V>> cells = new LinkedHashMap<>(16, .75f, true);
    private final int capacity;
    private final Executor executor;
    private final Function<K, Snapshot<V>> loader;

    public VersionedCache(int capacity, Executor executor, Function<K, Snapshot<V>> loader) {
        if (capacity < 1) throw new IllegalArgumentException("Cache capacity must be positive");
        this.capacity = capacity; this.executor = Objects.requireNonNull(executor); this.loader = Objects.requireNonNull(loader);
    }

    public synchronized Optional<View<V>> peek(K key) {
        Cell<V> cell = cells.get(key);
        return cell == null || cell.snapshot == null ? Optional.empty() : Optional.of(new View<>(cell.snapshot, cell.valid));
    }

    public CompletableFuture<Snapshot<V>> load(K key) { return load(key, false); }
    public CompletableFuture<Snapshot<V>> refresh(K key) { return load(key, true); }

    /** Prime with an authoritative committed result; older reads already running are fenced out. */
    public synchronized boolean accept(K key, Snapshot<V> snapshot) {
        Objects.requireNonNull(key); Objects.requireNonNull(snapshot);
        Cell<V> cell = cells.computeIfAbsent(key, ignored -> new Cell<>());
        evict();
        if (snapshot.version() < cell.floor || cell.snapshot != null && cell.snapshot.deleted()
                && snapshot.version() <= cell.snapshot.version() && !snapshot.deleted()) return false;
        if (cell.valid && snapshot.equals(cell.snapshot)) return true;
        cell.generation++; cell.floor = snapshot.version(); cell.snapshot = snapshot; cell.valid = true;
        return true;
    }

    private CompletableFuture<Snapshot<V>> load(K key, boolean force) {
        Objects.requireNonNull(key);
        Cell<V> cell;
        CompletableFuture<Snapshot<V>> future;
        long generation;
        synchronized (this) {
            cell = cells.computeIfAbsent(key, ignored -> new Cell<>());
            evict();
            if (!force && cell.valid && cell.snapshot != null) return CompletableFuture.completedFuture(cell.snapshot);
            if (cell.loading != null) return cell.loading;
            future = new CompletableFuture<>(); cell.loading = future; generation = cell.generation;
        }
        Cell<V> captured = cell;
        try {
            executor.execute(() -> {
                try {
                    Snapshot<V> loaded = Objects.requireNonNull(loader.apply(key), "Loader returned null");
                    synchronized (this) {
                        if (cells.get(key) != captured || captured.generation != generation || loaded.version() < captured.floor
                                || captured.snapshot != null && captured.snapshot.deleted() && loaded.version() <= captured.snapshot.version() && !loaded.deleted())
                            throw new StaleReadException();
                        captured.snapshot = loaded; captured.valid = true; captured.floor = Math.max(captured.floor, loaded.version());
                        captured.loading = null;
                    }
                    future.complete(loaded);
                } catch (Throwable error) {
                    synchronized (this) { if (captured.loading == future) captured.loading = null; }
                    future.completeExceptionally(error);
                }
            });
        } catch (RejectedExecutionException rejected) {
            synchronized (this) { if (captured.loading == future) captured.loading = null; }
            future.completeExceptionally(rejected);
        }
        return future;
    }

    public synchronized void invalidate(K key, long minimumVersion, boolean deleted) {
        if (minimumVersion < 0) throw new IllegalArgumentException("Negative version");
        Cell<V> cell = cells.get(key);
        if (cell == null || minimumVersion < cell.floor) return;
        if (minimumVersion == cell.floor && cell.snapshot != null && cell.snapshot.version() >= minimumVersion
                && (!deleted || cell.snapshot.deleted())) return;
        cell.floor = Math.max(cell.floor, minimumVersion); cell.generation++; cell.valid = false;
        if (deleted) cell.snapshot = new Snapshot<>(minimumVersion, true, null);
    }

    public synchronized void invalidateAll() {
        for (Cell<V> cell : cells.values()) { cell.valid = false; cell.generation++; }
    }

    public synchronized void remove(K key) { cells.remove(key); }
    public synchronized List<K> keys() { return List.copyOf(new ArrayList<>(cells.keySet())); }
    public synchronized int size() { return cells.size(); }

    private void evict() {
        while (cells.size() > capacity) cells.remove(cells.keySet().iterator().next());
    }
}
