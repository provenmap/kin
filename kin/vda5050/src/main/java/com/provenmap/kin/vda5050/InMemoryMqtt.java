package com.provenmap.kin.vda5050;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiConsumer;

/**
 * A broker inside the JVM, for tests: every {@link MqttLink} taken from {@link #link()} shares its topics. It keeps
 * retained messages and matches the {@code +} wildcard. {@link #down(boolean)} makes every publish fail, as when the
 * broker cannot be reached.
 */
public final class InMemoryMqtt implements AutoCloseable {

    private record Subscription(String[] filter, BiConsumer<String, byte[]> handler) {}

    private final List<Subscription> subscriptions = new CopyOnWriteArrayList<>();
    private final Map<String, byte[]> retained = new ConcurrentHashMap<>();
    private final ExecutorService delivery = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "in-memory-mqtt");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean down;

    public void down(boolean value) {
        this.down = value;
    }

    public MqttLink link() {
        return new MqttLink() {
            @Override
            public CompletionStage<Void> publish(String topic, byte[] payload, int qos, boolean retain) {
                if (down) return CompletableFuture.failedFuture(new IllegalStateException("The broker cannot be reached"));
                if (retain) retained.put(topic, payload);
                String[] levels = topic.split("/");
                delivery.execute(() -> {
                    for (Subscription s : subscriptions) if (matches(s.filter(), levels)) deliver(s, topic, payload);
                });
                return CompletableFuture.completedFuture(null);
            }

            @Override
            public void subscribe(String topicFilter, int qos, BiConsumer<String, byte[]> handler) {
                Subscription s = new Subscription(topicFilter.split("/"), handler);
                subscriptions.add(s);
                delivery.execute(() -> retained.forEach((topic, payload) -> {
                    if (matches(s.filter(), topic.split("/"))) deliver(s, topic, payload);
                }));
            }

            @Override
            public void close() {
                // The broker outlives its links.
            }
        };
    }

    private static void deliver(Subscription s, String topic, byte[] payload) {
        try {
            s.handler().accept(topic, payload);
        } catch (RuntimeException ignored) {
            // A failing subscriber does not stop the others.
        }
    }

    private static boolean matches(String[] filter, String[] topic) {
        if (filter.length != topic.length) return false;
        for (int i = 0; i < filter.length; i++) if (!filter[i].equals("+") && !filter[i].equals(topic[i])) return false;
        return true;
    }

    @Override
    public void close() {
        delivery.shutdownNow();
    }
}
