package com.tclans.paper;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/** Bounded SQL work; overload rejects rather than executing on the caller's tick. */
public final class AsyncWork implements AutoCloseable {
    private final ThreadPoolExecutor executor;
    private final AtomicInteger outstanding=new AtomicInteger();
    private final Executor tracked;
    public AsyncWork(int threads, int capacity) {
        executor = new ThreadPoolExecutor(threads, threads, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(capacity), r -> { Thread t = new Thread(r, "TwilightClans-io"); t.setDaemon(true); return t; },
                new ThreadPoolExecutor.AbortPolicy());
        tracked=command->{
            outstanding.incrementAndGet();
            try{executor.execute(()->{try{command.run();}finally{outstanding.decrementAndGet();}});}
            catch(RuntimeException failure){outstanding.decrementAndGet();throw failure;}
        };
    }
    public Executor executor() { return tracked; }
    public <T> CompletableFuture<T> submit(Supplier<T> operation) {
        try { return CompletableFuture.supplyAsync(operation, tracked); }
        catch (RejectedExecutionException e) { return CompletableFuture.failedFuture(e); }
    }
    public int backlog() { return executor.getQueue().size(); }
    public boolean idle() { return outstanding.get()==0; }
    public boolean await(long seconds) throws InterruptedException { return executor.awaitTermination(seconds,TimeUnit.SECONDS); }
    @Override public void close() { executor.shutdown(); }
}
