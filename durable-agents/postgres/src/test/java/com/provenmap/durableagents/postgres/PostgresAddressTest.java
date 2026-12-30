package com.provenmap.durableagents.postgres;

import com.typesafe.config.Config;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What {@link Postgres#at} reads from an address. No database is needed. */
class PostgresAddressTest {

    @Test
    void readsAJdbcAddress() {
        Postgres p = Postgres.at("jdbc:postgresql://db.internal:6543/shop", "app", "s3cret");
        assertThat(p.host()).isEqualTo("db.internal");
        assertThat(p.port()).isEqualTo(6543);
        assertThat(p.database()).isEqualTo("shop");
        assertThat(p.schema()).isEqualTo("durable_agents");
        Config c = p.settings();
        assertThat(c.getString("pekko.persistence.r2dbc.connection-factory.host")).isEqualTo("db.internal");
        assertThat(c.getInt("pekko.persistence.r2dbc.connection-factory.port")).isEqualTo(6543);
        assertThat(c.getString("pekko.persistence.r2dbc.connection-factory.database")).isEqualTo("shop");
        assertThat(c.getString("pekko.persistence.r2dbc.connection-factory.user")).isEqualTo("app");
        assertThat(c.getString("pekko.persistence.r2dbc.schema")).isEqualTo("durable_agents");
        assertThat(c.getInt("pekko.persistence.r2dbc.connection-factory.max-size")).isEqualTo(10);
        assertThat(c.getBoolean("pekko.persistence.r2dbc.connection-factory.ssl.enabled")).isFalse();
    }

    @Test
    void readsAnR2dbcAddressAndDefaults() {
        Postgres p = Postgres.at("r2dbc:postgresql://localhost/", "app", null);
        assertThat(p.host()).isEqualTo("localhost");
        assertThat(p.port()).isEqualTo(5432);
        assertThat(p.database()).isEqualTo("app");
        assertThat(Postgres.at("jdbc:postgresql://[::1]:5433/shop", "app", "x").host()).isEqualTo("::1");
        assertThat(Postgres.at("r2dbc:postgresql://reader:pw@db/shop", null, null).user()).isEqualTo("reader");
    }

    @Test
    void carriesOverTlsAndTheCurrentSchema() {
        Config c = Postgres.at("jdbc:postgresql://db/shop?sslmode=verify-full&sslrootcert=/etc/ca.pem&currentSchema=app",
                "app", "x").settings();
        assertThat(c.getBoolean("pekko.persistence.r2dbc.connection-factory.ssl.enabled")).isTrue();
        assertThat(c.getString("pekko.persistence.r2dbc.connection-factory.ssl.mode")).isEqualTo("verify-full");
        assertThat(c.getString("pekko.persistence.r2dbc.connection-factory.ssl.root-cert")).isEqualTo("/etc/ca.pem");
        assertThat(c.getString("durable-agents.postgres.current-schema")).isEqualTo("app");
        assertThat(c.getString("pekko.persistence.r2dbc.connection-factory.connection-factory-options-customizer"))
                .isEqualTo(CurrentSchemaCustomizer.class.getName());
        // ssl=true means what it means to the JDBC driver.
        assertThat(Postgres.at("jdbc:postgresql://db/shop?ssl=true", "app", "x").settings()
                .getString("pekko.persistence.r2dbc.connection-factory.ssl.mode")).isEqualTo("verify-full");
        assertThat(Postgres.at("jdbc:postgresql://db/shop?sslmode=disable", "app", "x").settings()
                .getBoolean("pekko.persistence.r2dbc.connection-factory.ssl.enabled")).isFalse();
    }

    @Test
    void refusesWhatItCannotUse() {
        assertThatThrownBy(() -> Postgres.at("jdbc:postgresql://a:5432,b:5432/shop", "app", "x"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("several hosts");
        assertThatThrownBy(() -> Postgres.at("jdbc:mysql://db/shop", "app", "x"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("jdbc:mysql://").hasMessageContaining("Postgres only");
        assertThatThrownBy(() -> Postgres.at("jdbc:postgresql://db/shop?sslmode=sometimes", "app", "x"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("sslmode=sometimes");
        assertThatThrownBy(() -> Postgres.at("jdbc:postgresql://db/shop", "app", "x").schema("My-Schema"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("lower-case");
        assertThatThrownBy(() -> Postgres.at("jdbc:postgresql://db/shop", null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("user");
    }

    @Test
    void neverShowsThePassword() {
        Postgres p = Postgres.at("jdbc:postgresql://db/shop?password=fromUrl", "app", "s3cret");
        assertThat(p.toString()).isEqualTo("Postgres at db:5432/shop, schema durable_agents").doesNotContain("s3cret");
        assertThat(p.describe()).doesNotContain("s3cret").doesNotContain("fromUrl");
    }

    @Test
    void putsTheTablesInTheSchema() {
        String sql = DurableAgentsSchema.sql("durable_agents");
        assertThat(sql).startsWith("CREATE SCHEMA IF NOT EXISTS durable_agents;")
                .contains("CREATE TABLE IF NOT EXISTS durable_agents.event_journal(")
                .contains("ON durable_agents.event_journal(slice")
                .contains("CREATE TABLE IF NOT EXISTS durable_agents.durable_agents_owner(")
                .contains("ON durable_agents.durable_agents_payload(subject_id)");
        assertThat(DurableAgentsSchema.sql("")).isEqualTo(DurableAgentsSchema.sql()).doesNotContain("CREATE SCHEMA");
        assertThat(DurableAgentsSchema.statements("x")).hasSize(DurableAgentsSchema.statements().size() + 1);
    }
}
