package com.provenmap.kin.spring;

import com.provenmap.kin.Kin;
import com.provenmap.kin.KinListener;
import com.provenmap.kin.agent.AgentDefinition;
import com.provenmap.kin.extension.RuntimeExtension;
import com.provenmap.kin.model.ModelGateway;
import com.provenmap.kin.model.PriceTable;
import com.provenmap.kin.participant.PersonDirectory;
import com.provenmap.kin.postgres.Postgres;
import com.provenmap.kin.skill.AgentProfile;
import com.provenmap.kin.skill.Skill;
import com.provenmap.kin.storage.Storage;
import com.provenmap.kin.tool.ToolRegistry;
import com.provenmap.kin.trigger.EventSource;
import com.provenmap.kin.trigger.Trigger;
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
 * It does nothing if the application defines its own {@link Kin} bean, or sets
 * {@code kin.enabled=false}.
 */
@AutoConfiguration(after = DataSourceAutoConfiguration.class)
@ConditionalOnClass(Kin.class)
@ConditionalOnBooleanProperty(name = "kin.enabled", matchIfMissing = true)
@ConditionalOnMissingBean(Kin.class)
@EnableConfigurationProperties(KinProperties.class)
public class KinAutoConfiguration {

    /** The database of {@code spring.datasource.*}, or of a Testcontainers or Docker Compose service connection. */
    @Bean
    @ConditionalOnMissingBean(Storage.class)
    Postgres kinStorage(ObjectProvider<JdbcConnectionDetails> database, KinProperties properties) {
        JdbcConnectionDetails details = database.getIfAvailable();
        if (details == null) {
            throw new IllegalStateException("Kin needs a Postgres database, and the application has none "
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
    ToolRegistry kinToolRegistry() {
        return new ToolRegistry();
    }

    /**
     * The runtime, built and not yet started: beans can inject it, and it runs once {@link KinLifecycle}
     * starts it.
     */
    @Bean(destroyMethod = "close")
    Kin kin(Storage storage, KinProperties properties, ToolRegistry tools,
                                ObjectProvider<ModelGateway> modelGateway, ObjectProvider<AgentDefinition> agents,
                                ObjectProvider<Skill> skills, ObjectProvider<AgentProfile> profiles,
                                ObjectProvider<Trigger> triggers, ObjectProvider<EventSource> eventSources,
                                ObjectProvider<RuntimeExtension> extensions, ObjectProvider<PriceTable> prices,
                                ObjectProvider<PersonDirectory> people, ObjectProvider<KinListener> listener,
                                ObjectProvider<OpenTelemetry> openTelemetry, ObjectProvider<KinCustomizer> customizers,
                                ConfigurableListableBeanFactory beans) {
        Kin.Builder builder = Kin.on(storage)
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

    private static ModelGateway defaultModelGateway(KinProperties properties, ClassLoader loader) {
        if (!ClassUtils.isPresent("com.provenmap.kin.langchain4j.LangChain4jModelGateway", loader)) {
            throw new IllegalStateException("Kin has no way to call a model. Add "
                    + "com.provenmap.kin:kin-langchain4j with a LangChain4j provider such as "
                    + "dev.langchain4j:langchain4j-ollama or dev.langchain4j:langchain4j-open-ai, and name models "
                    + "ollama:<model> or openai:<model>. Or define a ModelGateway bean");
        }
        return LangChain4jModels.byPrefix(properties);
    }

    @Bean
    KinLifecycle kinLifecycle(Kin runtime, Storage storage, ConfigurableListableBeanFactory beans) {
        return new KinLifecycle(runtime, beans, storage.describe());
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(HealthIndicator.class)
    static class HealthConfiguration {

        @Bean
        @ConditionalOnMissingBean(name = "kinHealthIndicator")
        KinHealthIndicator kinHealthIndicator(Kin runtime, Storage storage) {
            return new KinHealthIndicator(runtime, storage.describe());
        }
    }
}
