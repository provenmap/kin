package com.provenmap.durableagents.spring;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/** The starter's settings, under {@code durable-agents}. */
@ConfigurationProperties("durable-agents")
public class DurableAgentsProperties {

    /** Whether the starter creates the runtime. Turn it off in tests that do not need agents. */
    private boolean enabled = true;

    /** The Postgres schema the library keeps its tables in. It is created if it is missing. */
    private String schema = "durable_agents";

    /** Whether the runtime creates missing tables when it starts. Turn it off when a migration tool applies DurableAgentsSchema.sql(schema). */
    private boolean createTables = true;

    /** How long the application waits at startup for another instance on the same database to stop, before it fails. */
    private Duration waitForOtherInstance = Duration.ofSeconds(60);

    private final Pool pool = new Pool();
    private final Ollama ollama = new Ollama();
    private final Openai openai = new Openai();
    private final Cluster cluster = new Cluster();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getSchema() {
        return schema;
    }

    public void setSchema(String schema) {
        this.schema = schema;
    }

    public boolean isCreateTables() {
        return createTables;
    }

    public void setCreateTables(boolean createTables) {
        this.createTables = createTables;
    }

    public Duration getWaitForOtherInstance() {
        return waitForOtherInstance;
    }

    public void setWaitForOtherInstance(Duration waitForOtherInstance) {
        this.waitForOtherInstance = waitForOtherInstance;
    }

    public Pool getPool() {
        return pool;
    }

    public Ollama getOllama() {
        return ollama;
    }

    public Openai getOpenai() {
        return openai;
    }

    public Cluster getCluster() {
        return cluster;
    }

    /** Several instances on one database, as a cluster. Off unless enabled: one instance runs at a time. */
    public static class Cluster {

        /** Whether several instances may run together. Every instance on the database must have the same value. */
        private boolean enabled = false;

        /** The port the instances talk to each other on. It must not be reachable from outside. */
        private int port = 7355;

        /** The name or address other instances reach this one at. This machine's address unless set. */
        private String hostname;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public int getPort() {
            return port;
        }

        public void setPort(int port) {
            this.port = port;
        }

        public String getHostname() {
            return hostname;
        }

        public void setHostname(String hostname) {
            this.hostname = hostname;
        }
    }

    /** The library's own connection pool. */
    public static class Pool {

        /** The most connections the library opens. They are in addition to the application's own pool. */
        private int maxSize = 10;

        public int getMaxSize() {
            return maxSize;
        }

        public void setMaxSize(int maxSize) {
            this.maxSize = maxSize;
        }
    }

    /** Models named ollama:<model>, when durable-agents-langchain4j is present and there is no ModelGateway bean. */
    public static class Ollama {

        /** Where Ollama listens. */
        private String baseUrl = "http://localhost:11434";

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }
    }

    /** Models named openai:<model>, when durable-agents-langchain4j is present and there is no ModelGateway bean. */
    public static class Openai {

        /** The OpenAI API key. Without one, openai: models are not available. */
        private String apiKey;

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String apiKey) {
            this.apiKey = apiKey;
        }
    }
}
