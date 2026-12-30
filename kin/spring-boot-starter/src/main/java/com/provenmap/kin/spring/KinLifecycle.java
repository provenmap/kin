package com.provenmap.kin.spring;

import com.provenmap.kin.Kin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.SmartLifecycle;

import java.util.List;

/**
 * Starts the runtime after every bean exists and before the web server accepts requests, and stops it after the web
 * server has finished its open requests and before the beans are destroyed.
 */
public final class KinLifecycle implements SmartLifecycle {

    /**
     * One below the phase in which Spring Boot starts and stops the web server
     * ({@code WebServerApplicationContext.START_STOP_LIFECYCLE_PHASE}, which is {@code DEFAULT_PHASE - 2048}).
     * Lower phases start first and stop last.
     */
    public static final int PHASE = SmartLifecycle.DEFAULT_PHASE - 2048 - 1;

    private static final Logger log = LoggerFactory.getLogger(KinLifecycle.class);

    private final Kin runtime;
    private final ConfigurableListableBeanFactory beans;
    private final String storage;
    private volatile boolean running;
    private boolean toolsRegistered;

    KinLifecycle(Kin runtime, ConfigurableListableBeanFactory beans, String storage) {
        this.runtime = runtime;
        this.beans = beans;
        this.storage = storage;
    }

    @Override
    public void start() {
        if (!toolsRegistered) {
            List<String> withTools = AgentToolBeans.register(beans, runtime.tools());
            toolsRegistered = true;
            log.info("Kin: {} tools, from beans {}", runtime.tools().descriptors().size(), withTools);
        }
        runtime.start();
        running = true;
        log.info("Kin is running on {} with agents {}", storage, runtime.registry().types());
    }

    @Override
    public void stop() {
        running = false;
        runtime.close();
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return PHASE;
    }
}
