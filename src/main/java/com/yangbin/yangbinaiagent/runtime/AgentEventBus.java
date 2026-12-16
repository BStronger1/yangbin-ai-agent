package com.yangbin.yangbinaiagent.runtime;

import com.yangbin.yangbinaiagent.security.UserContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;

/** Bounded process-local observers. No callbacks or observer waits under a ring lock. */
@Service
public class AgentEventBus {
    public record EventBusStats(long publishedCount, int subscriberCount, long subscriberErrorCount, int retainedOwners) {}
    public interface Subscription extends AutoCloseable {
        @Override void close();
        default long droppedCount() { return 0; }
    }
    private static final class Ring {
        final Deque<AgentRuntimeEvent> events = new ArrayDeque<>();
        final LongAdder errors = new LongAdder();
        long published;
    }
    private final Map<String,Ring> rings = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<Observer> subscribers = new CopyOnWriteArrayList<>();
    private final LongAdder published = new LongAdder(), errors = new LongAdder();
    private final int capacity;

    public AgentEventBus() { this(256); }
    @Autowired
    public AgentEventBus(@Value("${app.runtime.events-per-owner:256}") int capacity) {
        if (capacity < 1 || capacity > 65536) throw new IllegalArgumentException("Invalid event capacity");
        this.capacity = capacity;
    }
    public int capacity() { return capacity; }

    public Subscription subscribe(Consumer<AgentRuntimeEvent> listener) {
        var observer = new Observer(Objects.requireNonNull(listener));
        subscribers.add(observer);
        return observer;
    }

    // One serial mailbox per subscription, never caller-runs. An idle mailbox owns no live thread.
    private static final long FAST_CALLBACK_NS = TimeUnit.MILLISECONDS.toNanos(2);
    private static final long PUBLISH_GRACE_NS = TimeUnit.MILLISECONDS.toNanos(25);
    private final class Observer implements Subscription {
        private final Consumer<AgentRuntimeEvent> listener;
        private final LongAdder dropped = new LongAdder();
        private final ThreadPoolExecutor mailbox = new ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(capacity), Thread.ofVirtual().inheritInheritableThreadLocals(false)
                        .name("agent-observer").factory());
        private volatile boolean lagging;

        Observer(Consumer<AgentRuntimeEvent> listener) {
            this.listener = listener;
            mailbox.allowCoreThreadTimeOut(true);
        }
        Future<?> offer(AgentRuntimeEvent event, Ring ring) {
            try {
                return mailbox.submit(() -> {
                    long start = System.nanoTime();
                    try { listener.accept(event); }
                    catch (Throwable ignored) { ring.errors.increment(); errors.increment(); }
                    finally {
                        // Even delays below the grace period must not accumulate on every publication.
                        if (System.nanoTime() - start > FAST_CALLBACK_NS) lagging = true;
                    }
                });
            } catch (RejectedExecutionException fullOrClosed) {
                dropped.increment(); // Drop newest only for this observer. The owner ring remains authoritative.
                return null;
            }
        }
        @Override public long droppedCount() { return dropped.sum(); }
        @Override public void close() {
            subscribers.remove(this);
            mailbox.shutdownNow();
        }
    }

    public void publish(AgentRuntimeEvent event) {
        Ring ring = rings.computeIfAbsent(event.ownerId(), ignored -> new Ring());
        synchronized (ring) {
            if (ring.events.size() == capacity) ring.events.removeFirst();
            ring.events.addLast(event);
            ring.published++;
            published.increment();
        }
        if (subscribers.isEmpty()) return;
        var pending = new LinkedHashMap<Observer, Future<?>>();
        for (var observer : subscribers) {
            var delivery = observer.offer(event, ring);
            if (delivery != null && !observer.lagging) pending.put(observer, delivery);
        }
        // Preserve immediate visibility for fast observers. All share one grace period;
        // after missing it an observer is asynchronous for the rest of its subscription.
        long deadline = System.nanoTime() + PUBLISH_GRACE_NS;
        for (var entry : pending.entrySet()) {
            try { entry.getValue().get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS); }
            catch (TimeoutException timeout) { entry.getKey().lagging = true; }
            catch (InterruptedException stop) { Thread.currentThread().interrupt(); return; }
            catch (ExecutionException | CancellationException ignored) { /* isolated delivery */ }
        }
    }

    /** Most recent N in publication order. */
    public List<AgentRuntimeEvent> recent(String ownerId, int limit) {
        Ring ring = ring(ownerId);
        if (ring == null || limit <= 0) return List.of();
        synchronized (ring) { return ring.events.stream().skip(Math.max(0, ring.events.size() - limit)).toList(); }
    }

    private Ring ring(String owner) {
        if (!UserContext.validId(owner)) throw new IllegalArgumentException("Invalid event owner");
        return rings.get(owner);
    }
    public EventBusStats stats() { return new EventBusStats(published.sum(), subscribers.size(), errors.sum(), rings.size()); }
    /** No other account's traffic, error count or presence is observable through HTTP. */
    public EventBusStats stats(String owner) {
        Ring ring = ring(owner);
        if (ring == null) return new EventBusStats(0, subscribers.size(), 0, 0);
        synchronized (ring) { return new EventBusStats(ring.published, subscribers.size(), ring.errors.sum(), 1); }
    }
}
