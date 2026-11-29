package com.tclans.integration;

import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/** Bounded hand-off to Bukkit; never waits on a server task from a worker. */
final class MainThreadCalls implements AutoCloseable {
    private final JavaPlugin owner;
    private final int capacity;
    private final AtomicInteger queued = new AtomicInteger();
    private final Set<CompletableFuture<?>> waiting = ConcurrentHashMap.newKeySet();
    private volatile boolean open = true;

    MainThreadCalls(JavaPlugin owner, int capacity) {
        this.owner = owner;
        if (capacity < 1 || capacity > 4096) throw new IllegalArgumentException("Invalid integration queue capacity");
        this.capacity = capacity;
    }

    <T> CompletableFuture<T> submit(Supplier<T> task) {
        CompletableFuture<T> future = new CompletableFuture<>();
        if (!open || !owner.isEnabled()) {
            future.completeExceptionally(new RejectedExecutionException("Integration stopped"));
            return future;
        }
        if (queued.incrementAndGet() > capacity) {
            queued.decrementAndGet();
            future.completeExceptionally(new RejectedExecutionException("Integration server queue unavailable"));
            return future;
        }
        waiting.add(future);
        future.whenComplete((result, error) -> waiting.remove(future));
        Runnable action = () -> {
            queued.decrementAndGet();
            if (future.isDone()) return;
            if (!open || !owner.isEnabled()) {
                future.completeExceptionally(new IllegalStateException("Integration stopped"));
                return;
            }
            try { future.complete(task.get()); }
            catch (RuntimeException error) { future.completeExceptionally(error); }
        };
        try {
            if (Bukkit.isPrimaryThread()) action.run();
            else Bukkit.getScheduler().runTask(owner, action);
        } catch (RuntimeException error) {
            queued.decrementAndGet();
            future.completeExceptionally(error);
        }
        return future;
    }

    @Override public void close() {
        open = false;
        waiting.forEach(future -> future.completeExceptionally(new IllegalStateException("Integration stopped")));
    }
}
