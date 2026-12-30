package com.provenmap.durableagents.spring;

import com.provenmap.durableagents.DurableAgents;
import com.provenmap.durableagents.DurableAgentsListener;
import com.provenmap.durableagents.agent.AgentDefinition;
import com.provenmap.durableagents.extension.RuntimeExtension;
import com.provenmap.durableagents.model.ModelGateway;
import com.provenmap.durableagents.model.PriceTable;
import com.provenmap.durableagents.participant.PersonDirectory;
import com.provenmap.durableagents.postgres.Postgres;
import com.provenmap.durableagents.skill.AgentProfile;
import com.provenmap.durableagents.skill.Skill;
import com.provenmap.durableagents.storage.Storage;
import com.provenmap.durableagents.tool.ToolRegistry;
import com.provenmap.durableagents.trigger.EventSource;
import com.provenmap.durableagents.trigger.Trigger;
import io.opentelemetry.api.OpenTelemetry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.ClassUtils;

/**
 * Creates the runtime for a Spring Boot application: on the application's Postgres, with the agents, skills,
 * triggers and other parts that are beans, and with a tool for every public {@code @AgentTool} method on a bean.
 * It does nothing if the application defines its own {@link DurableAgents} bean, or sets
 * {@code durable-agents.enabled=false}.
 */
@AutoConfiguration(after = DataSourceAutoConfiguration.class)
@ConditionalOnClass(DurableAgents.class)
@ConditionalOnBooleanProperty(name = "durable-agents.enabled", matchIfMissing = true)
@ConditionalOnMissingBean(DurableAgents.class)
@EnableConfigurationProperties(DurableAgentsProperties.class)
public class DurableAgentsAutoConfiguration {

    /** The database of {@code spring.datasource.*}, or of a Testcontainers or Docker Compose service connection. */
    @Bean
    @ConditionalOnMissingBean(Storage.class)
    Postgres durableAgentsStorage(ObjectProvider<JdbcConnectionDetails> database, DurableAgentsProperties properties) {
        JdbcConnectionDetails details = database.getIfAvailable();
        if (details == null) {
            throw new IllegalStateException("Durable Agents needs a Postgres database, and the application has none "
                    + "configured. Set spring.datasource.url, spring.datasource.username and spring.datasource.password, "
                    + "or define a Storage bean such as Postgres.at(url, user, password)");
        }
        return Postgres.at(details.getJdbcUrl(), details.getUsername(), details.getPassword())
                .schema(properties.getSchema())
                .createTables(properties.isCreateTables())
                .poolMaxSize(properties.getPool().getMaxSize());
    }

    /** The registry that {@code @AgentTool} methods on beans are added to. An application's own bean replaces it. */
    @Bean
    @ConditionalOnMissingBean
    ToolRegistry durableAgentsToolRegistry() {
        return new ToolRegistry();
    }

    /**
     * The runtime, built and not yet started: beans can inject it, and it runs once {@link DurableAgentsLifecycle}
     * starts it.
     */
    @Bean(destroyMethod = "close")
    DurableAgents durableAgents(Storage storage, DurableAgentsProperties properties, ToolRegistry tools,
                                ObjectProvider<ModelGateway> modelGateway, ObjectProvider<AgentDefinition> agents,
                                ObjectProvider<Skill> skills, ObjectProvider<AgentProfile> profiles,
                                ObjectProvider<Trigger> triggers, ObjectProvider<EventSource> eventSources,
                                ObjectProvider<RuntimeExtension> extensions, ObjectProvider<PriceTable> prices,
                                ObjectProvider<PersonDirectory> people, ObjectProvider<DurableAgentsListener> listener,
                                ObjectProvider<OpenTelemetry> openTelemetry, ObjectProvider<DurableAgentsCustomizer> customizers,
                                ConfigurableListableBeanFactory beans) {
        DurableAgents.Builder builder = DurableAgents.on(storage)
                .waitForOtherInstance(properties.getWaitForOtherInstance())
                // Spring stops the runtime, in its place among the application's other parts. Pekko's own JVM
                // shutdown hooks would close the node's connections the moment the JVM is asked to stop, while the
                // web server is still finishing requests that need the runtime.
                .setting("pekko.jvm-shutdown-hooks", "off")
                .setting("pekko.coordinated-shutdown.run-by-jvm-shutdown-hook", "off")
                .tools(tools)
                .modelGateway(modelGateway.getIfAvailable(() -> defaultModelGateway(properties, beans.getBeanClassLoader())));
        if (properties.getCluster().isEnabled()) {
            builder.cluster(properties.getCluster().getHostname(), properties.getCluster().getPort());
        }
        skills.orderedStream().forEach(builder::skill);
        profiles.orderedStream().forEach(builder::profile);
        agents.orderedStream().forEach(builder::agent);
        triggers.orderedStream().forEach(builder::trigger);
        eventSources.orderedStream().forEach(builder::eventSource);
        extensions.orderedStream().forEach(builder::extension);
        prices.ifAvailable(builder::prices);
        people.ifAvailable(builder::people);
        listener.ifAvailable(builder::listener);
        openTelemetry.ifAvailable(builder::openTelemetry);
        customizers.orderedStream().forEach(c -> c.customize(builder));
        return builder.build();
    }

    private static ModelGateway defaultModelGateway(DurableAgentsProperties properties, ClassLoader loader) {
        if (!ClassUtils.isPresent("com.provenmap.durableagents.langchain4j.LangChain4jModelGateway", loader)) {
            throw new IllegalStateException("Durable Agents has no way to call a model. Add "
                    + "com.provenmap.durableagents:durable-agents-langchain4j with a LangChain4j provider such as "
                    + "dev.langchain4j:langchain4j-ollama or dev.langchain4j:langchain4j-open-ai, and name models "
                    + "ollama:<model> or openai:<model>. Or define a ModelGateway bean");
        }
        return LangChain4jModels.byPrefix(properties);
    }

    @Bean
    DurableAgentsLifecycle durableAgentsLifecycle(DurableAgents runtime, Storage storage, ConfigurableListableBeanFactory beans) {
        return new DurableAgentsLifecycle(runtime, beans, storage.describe());
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(HealthIndicator.class)
    static class HealthConfiguration {

        @Bean
        @ConditionalOnMissingBean(name = "durableAgentsHealthIndicator")
        DurableAgentsHealthIndicator durableAgentsHealthIndicator(DurableAgents runtime, Storage storage) {
            return new DurableAgentsHealthIndicator(runtime, storage.describe());
        }
    }
}
