package com.provenmap.kin.vda5050;

import java.util.concurrent.CompletionStage;
import java.util.function.BiConsumer;

/**
 * The MQTT operations the connector needs. {@link PahoMqttLink} implements it with Eclipse Paho; an application
 * with its own MQTT client implements it instead. {@link InMemoryMqtt} is for tests.
 */
public interface MqttLink extends AutoCloseable {

    /** Publishes one message. The stage fails when the broker cannot be reached. */
    CompletionStage<Void> publish(String topic, byte[] payload, int qos, boolean retained);

    /**
     * Delivers every message whose topic matches the filter ({@code +} matches one level). The subscription must
     * survive a reconnect to the broker.
     */
    void subscribe(String topicFilter, int qos, BiConsumer<String, byte[]> handler);

    @Override
    void close();
}
