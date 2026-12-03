package io.adminplatform.runtime;

import io.adminplatform.api.DomainEvent;
import io.vertx.core.Context;
import io.vertx.core.Handler;
import io.vertx.core.json.JsonObject;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

public final class EventHub {
    private final int capacity;
    private final ArrayDeque<DomainEvent> events = new ArrayDeque<>();
    private final Set<Subscription> subscriptions = new LinkedHashSet<>();

    public EventHub(int capacity) { this.capacity = capacity; }

    public synchronized void accept(DomainEvent event) {
        if (events.size() == capacity) events.removeFirst();
        events.addLast(event);
        subscriptions.forEach(subscription -> subscription.offer(event));
    }

    public synchronized List<JsonObject> snapshot() {
        var result = new ArrayList<JsonObject>(events.size());
        events.descendingIterator().forEachRemaining(event -> result.add(event.json()));
        return result;
    }

    public synchronized Runnable subscribe(Context context, Handler<DomainEvent> event, Runnable overflow) {
        if (subscriptions.size() >= capacity) {
            context.runOnContext(ignored -> overflow.run());
            return () -> {};
        }
        var subscription = new Subscription(context, event, overflow);
        subscriptions.add(subscription);
        return () -> remove(subscription);
    }

    private synchronized void remove(Subscription subscription) {
        subscription.closed.set(true);
        subscriptions.remove(subscription);
    }

    private final class Subscription {
        private final Context context;
        private final Handler<DomainEvent> consumer;
        private final Runnable overflow;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final ArrayDeque<DomainEvent> pending = new ArrayDeque<>();
        private boolean scheduled;
        private boolean overCapacity;

        Subscription(Context context, Handler<DomainEvent> consumer, Runnable overflow) {
            this.context = context;
            this.consumer = consumer;
            this.overflow = overflow;
        }

        void offer(DomainEvent event) {
            if (overCapacity) return;
            if (pending.size() >= 64) {
                pending.clear();
                overCapacity = true;
            } else pending.addLast(event);
            if (!scheduled) {
                scheduled = true;
                context.runOnContext(ignored -> drain());
            }
        }

        void drain() {
            List<DomainEvent> batch;
            boolean exceeded;
            synchronized (EventHub.this) {
                batch = List.copyOf(pending);
                pending.clear();
                scheduled = false;
                exceeded = overCapacity;
            }
            if (closed.get()) return;
            if (exceeded) overflow.run();
            else batch.forEach(consumer::handle);
        }
    }
}
