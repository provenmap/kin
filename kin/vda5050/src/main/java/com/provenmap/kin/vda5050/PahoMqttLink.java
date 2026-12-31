package com.provenmap.kin.vda5050;

import org.eclipse.paho.client.mqttv3.IMqttActionListener;
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.IMqttToken;
import org.eclipse.paho.client.mqttv3.MqttAsyncClient;
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

/**
 * An {@link MqttLink} on Eclipse Paho (MQTT 3.1.1). It reconnects by itself and subscribes again after each
 * reconnect. Credentials and TLS are set on the {@link MqttConnectOptions} the application passes in.
 */
public final class PahoMqttLink implements MqttLink {

    private static final Logger log = LoggerFactory.getLogger(PahoMqttLink.class);

    private record Sub(int qos, BiConsumer<String, byte[]> handler) {}

    private final MqttAsyncClient client;
    private final Map<String, Sub> subs = new ConcurrentHashMap<>();

    private PahoMqttLink(MqttAsyncClient client) {
        this.client = client;
    }

    /** Connects with a clean session and automatic reconnect, and waits for the broker up to 30 seconds. */
    public static PahoMqttLink connect(String serverUri, String clientId) {
        return connect(serverUri, clientId, new MqttConnectOptions());
    }

    /**
     * Connects with the application's options: user name, password, TLS socket factory. Automatic reconnect is
     * switched on whatever the options say.
     *
     * @param serverUri such as {@code ssl://broker.example.com:8883} or {@code tcp://127.0.0.1:1883}
     */
    public static PahoMqttLink connect(String serverUri, String clientId, MqttConnectOptions options) {
        try {
            MqttAsyncClient client = new MqttAsyncClient(serverUri, clientId, new MemoryPersistence());
            PahoMqttLink link = new PahoMqttLink(client);
            client.setCallback(new MqttCallbackExtended() {
                @Override
                public void connectComplete(boolean reconnect, String uri) {
                    if (reconnect) log.info("MQTT: connected again to {}", uri);
                    link.subs.forEach(link::subscribeNow);
                }

                @Override
                public void connectionLost(Throwable cause) {
                    log.warn("MQTT: connection lost: {}", String.valueOf(cause));
                }

                @Override
                public void messageArrived(String topic, MqttMessage message) {
                    // Each subscription has its own listener.
                }

                @Override
                public void deliveryComplete(IMqttDeliveryToken token) {
                    // Each publish has its own listener.
                }
            });
            options.setAutomaticReconnect(true);
            client.connect(options).waitForCompletion(30_000);
            return link;
        } catch (MqttException e) {
            throw new IllegalStateException("Could not connect to the MQTT broker at " + serverUri + ": " + e.getMessage(), e);
        }
    }

    @Override
    public CompletionStage<Void> publish(String topic, byte[] payload, int qos, boolean retained) {
        CompletableFuture<Void> done = new CompletableFuture<>();
        try {
            client.publish(topic, payload, qos, retained, null, new IMqttActionListener() {
                @Override
                public void onSuccess(IMqttToken token) {
                    done.complete(null);
                }

                @Override
                public void onFailure(IMqttToken token, Throwable error) {
                    done.completeExceptionally(error);
                }
            });
        } catch (MqttException e) {
            done.completeExceptionally(e);
        }
        return done;
    }

    @Override
    public void subscribe(String topicFilter, int qos, BiConsumer<String, byte[]> handler) {
        Sub sub = new Sub(qos, handler);
        subs.put(topicFilter, sub);
        if (client.isConnected()) subscribeNow(topicFilter, sub);
    }

    private void subscribeNow(String filter, Sub sub) {
        try {
            client.subscribe(filter, sub.qos(), (topic, message) -> {
                try {
                    sub.handler().accept(topic, message.getPayload());
                } catch (RuntimeException e) {
                    log.warn("MQTT: a message on {} could not be handled: {}", topic, e.toString());
                }
            });
        } catch (MqttException e) {
            log.warn("MQTT: could not subscribe to {}: {}", filter, e.getMessage());
        }
    }

    @Override
    public void close() {
        try {
            client.disconnect().waitForCompletion(5_000);
        } catch (MqttException ignored) {
            // Already disconnected.
        }
        try {
            client.close(true);
        } catch (MqttException ignored) {
            // Nothing more to release.
        }
    }
}
