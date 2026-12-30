package com.provenmap.durableagents.postgres;

import com.typesafe.config.Config;
import io.r2dbc.postgresql.PostgresqlConnectionFactoryProvider;
import io.r2dbc.spi.ConnectionFactoryOptions;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.persistence.r2dbc.ConnectionFactoryProvider;

/**
 * Carries the {@code currentSchema} of the address given to {@link Postgres#at} over to the pooled connections.
 * Created by pekko-persistence-r2dbc by name; not for applications to use.
 */
public final class CurrentSchemaCustomizer implements ConnectionFactoryProvider.ConnectionFactoryOptionsCustomizer {

    private final String currentSchema;

    public CurrentSchemaCustomizer(ActorSystem<?> system) {
        this.currentSchema = system.settings().config().getString("durable-agents.postgres.current-schema");
    }

    @Override
    public ConnectionFactoryOptions.Builder apply(ConnectionFactoryOptions.Builder builder, Config config) {
        return currentSchema.isEmpty() ? builder : builder.option(PostgresqlConnectionFactoryProvider.CURRENT_SCHEMA, currentSchema);
    }
}
