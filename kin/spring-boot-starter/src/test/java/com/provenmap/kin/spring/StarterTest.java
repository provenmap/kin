package com.provenmap.kin.spring;

import com.provenmap.kin.Kin;
import com.provenmap.kin.agent.AgentDefinition;
import com.provenmap.kin.agent.TurnResult;
import com.provenmap.kin.model.ModelGateway;
import com.provenmap.kin.model.ScriptedModelGateway;
import com.provenmap.kin.postgres.Postgres;
import com.provenmap.kin.storage.AnotherInstanceRunningException;
import com.provenmap.kin.storage.Storage;
import com.provenmap.kin.tool.AgentTool;
import com.provenmap.kin.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static com.provenmap.kin.model.ScriptedModelGateway.callTool;
import static com.provenmap.kin.model.ScriptedModelGateway.hasToolResult;
import static com.provenmap.kin.model.ScriptedModelGateway.lastUserText;
import static com.provenmap.kin.model.ScriptedModelGateway.reply;
import static com.provenmap.kin.model.ScriptedModelGateway.toolResult;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The starter in real Spring Boot applications, each on a database of its own in an embedded Postgres. */
class StarterTest {

    // ---- the parts the test applications are made of ----

    /** A model that calls the tool named in the question ("use record_refund"), then answers with its result. */
    @Configuration(proxyBeanMethods = false)
    static class ScriptedModel {
        @Bean
        ModelGateway scriptedModel() {
            return new ScriptedModelGateway(r -> {
                String question = lastUserText(r);
                if (question.startsWith("use ")) {
                    String tool = question.substring(4);
                    return hasToolResult(r, tool) ? reply(r, toolResult(r, tool)) : callTool(r, "", tool, tool.equals("count_agents") ? Map.of() : Map.of("orderId", "R-1042"));
                }
                return reply(r, "Echo: " + question);
            });
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class SupportAgent {
        @Bean
        AgentDefinition support() {
            return AgentDefinition.builder("support", "1")
                    .systemPrompt("support", "1", "You help customers with their orders.")
                    .model("scripted")
                    .tool("record_refund").tool("count_agents").tool("slow_lookup")
                    .build();
        }
    }

    /** Spring puts a proxy in front of this bean, because of {@code @Transactional}. */
    @Service
    static class LedgerTools {
        private final JdbcTemplate jdbc;

        LedgerTools(JdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        @Transactional
        @AgentTool(description = "Records a refund in the ledger", idempotent = true)
        public Map<String, Object> recordRefund(String orderId) {
            jdbc.execute("CREATE TABLE IF NOT EXISTS ledger(order_id VARCHAR(32))");
            jdbc.update("INSERT INTO ledger (order_id) VALUES (?)", orderId);
            return Map.of("orderId", orderId, "inTransaction", TransactionSynchronizationManager.isActualTransactionActive());
        }
    }

    /** A service that uses the runtime, as an application's own code does. */
    @Service
    static class AgentCatalogue {
        private final Kin runtime;

        AgentCatalogue(Kin runtime) {
            this.runtime = runtime;
        }

        int count() {
            return runtime.registry().types().size();
        }
    }

    /** A tool that needs that service: the runtime is needed by something its own tools need. */
    @Service
    static class CatalogueTools {
        private final AgentCatalogue catalogue;

        CatalogueTools(AgentCatalogue catalogue) {
            this.catalogue = catalogue;
        }

        @AgentTool(description = "Counts the agents", readOnly = true)
        public Map<String, Object> countAgents() {
            return Map.of("agents", catalogue.count());
        }
    }

    @Service
    static class SlowTools {
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch finish = new CountDownLatch(1);

        @AgentTool(description = "Looks an order up, slowly", readOnly = true)
        public Map<String, Object> slowLookup(String orderId) throws InterruptedException {
            started.countDown();
            if (!finish.await(60, TimeUnit.SECONDS)) throw new IllegalStateException("The test never released the tool");
            return Map.of("orderId", orderId, "status", "delivered");
        }
    }

    @RestController
    static class AskController {
        private final Kin runtime;

        AskController(Kin runtime) {
            this.runtime = runtime;
        }

        @GetMapping("/ask")
        String ask(@RequestParam String q) {
            return runtime.agents().ask("support", "web-1", q).toCompletableFuture().join().text();
        }
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import({ScriptedModel.class, SupportAgent.class, LedgerTools.class, AgentCatalogue.class, CatalogueTools.class,
            SlowTools.class, AskController.class})
    static class ShopApplication {}

    static ConfigurableApplicationContext run(Class<?> application, String url, String... properties) {
        // As command-line arguments, which win over the test's application.properties.
        String[] args = java.util.Arrays.stream(TestDatabase.properties(url, properties)).map(p -> "--" + p).toArray(String[]::new);
        return new SpringApplicationBuilder(application).run(args);
    }

    static String ask(ConfigurableApplicationContext app, String session, String question) {
        return await(app.getBean(Kin.class).agents().ask("support", session, question)).text();
    }

    // ---- tests ----

    @Test
    void runsOnTheApplicationsDatabaseAndStopsWithIt() {
        String url = TestDatabase.create("starter_basic");
        Kin runtime;
        try (ConfigurableApplicationContext app = run(ShopApplication.class, url, "server.port=0")) {
            runtime = app.getBean(Kin.class);
            assertThat(runtime.running()).isTrue();
            assertThat(ask(app, "s1", "hello")).isEqualTo("Echo: hello");
            assertThat(app.getBean(Storage.class).describe()).contains("/starter_basic, schema kin");
            assertThat(app.getBean(KinHealthIndicator.class).health().getStatus()).isEqualTo(Status.UP);
            assertThat(app.getBean(KinLifecycle.class).getPhase())
                    .isEqualTo(WebServerApplicationContext.START_STOP_LIFECYCLE_PHASE - 1);
            // A lease lost while running shows in the health check.
            runtime.close();
            var health = app.getBean(KinHealthIndicator.class).health();
            assertThat(health.getStatus()).isEqualTo(Status.DOWN);
            assertThat(health.getDetails()).containsKey("reason");
        }
        assertThat(runtime.running()).isFalse();
        assertThat(TestDatabase.tables(url, "kin")).contains("event_journal", "kin_owner");
        assertThat(TestDatabase.tables(url, "public")).isEmpty();
    }

    @Test
    void aTransactionalToolRunsInItsTransaction() {
        String url = TestDatabase.create("starter_tx");
        try (ConfigurableApplicationContext app = run(ShopApplication.class, url, "server.port=0")) {
            // The bean is a proxy, and the tool was still found.
            assertThat(app.getBean(LedgerTools.class).getClass()).isNotEqualTo(LedgerTools.class);
            assertThat(app.getBean(Kin.class).tools().contains("record_refund")).isTrue();
            assertThat(ask(app, "s1", "use record_refund")).contains("\"inTransaction\":true").contains("R-1042");
            assertThat(app.getBean(JdbcTemplate.class).queryForObject("SELECT count(*) FROM ledger", Integer.class)).isEqualTo(1);
        }
    }

    @Test
    void aToolCanNeedAServiceThatNeedsTheRuntime() {
        String url = TestDatabase.create("starter_cycle");
        try (ConfigurableApplicationContext app = run(ShopApplication.class, url, "server.port=0")) {
            assertThat(ask(app, "s1", "use count_agents")).isEqualTo("{\"agents\":1}");
        }
    }

    @Test
    void worksBesideFlywayOnAnEmptyDatabase() {
        String url = TestDatabase.create("starter_flyway");
        for (int start = 1; start <= 2; start++) {
            // The first start migrates an empty database. The second finds the library's tables already there.
            try (ConfigurableApplicationContext app = run(ShopApplication.class, url, "server.port=0", "spring.flyway.enabled=true")) {
                assertThat(app.getBean(JdbcTemplate.class).queryForObject("SELECT status FROM orders WHERE id = 'R-1042'",
                        String.class)).isEqualTo("delivered");
                assertThat(ask(app, "s1", "start " + start)).isEqualTo("Echo: start " + start);
            }
        }
        assertThat(TestDatabase.tables(url, "public")).containsExactly("flyway_schema_history", "orders");
        assertThat(TestDatabase.tables(url, "kin")).contains("event_journal");
    }

    @Test
    void finishesARequestThatIsRunningWhenTheApplicationStops() throws Exception {
        String url = TestDatabase.create("starter_stop");
        ConfigurableApplicationContext app = run(ShopApplication.class, url, "server.port=0", "server.shutdown=graceful");
        try {
            int port = ((WebServerApplicationContext) app).getWebServer().getPort();
            Kin runtime = app.getBean(Kin.class);
            SlowTools slow = app.getBean(SlowTools.class);
            try {
            CompletableFuture<HttpResponse<String>> response = HttpClient.newHttpClient().sendAsync(
                    HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/ask?q=use%20slow_lookup")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(slow.started.await(20, TimeUnit.SECONDS)).isTrue();

            CompletableFuture<Void> stopping = CompletableFuture.runAsync(app::close);
            Thread.sleep(2000);
            // The web server is waiting for the request, and the runtime is still there to finish it.
            assertThat(stopping).isNotDone();
            assertThat(runtime.running()).isTrue();

            slow.finish.countDown();
            HttpResponse<String> answered = response.get(20, TimeUnit.SECONDS);
            assertThat(answered.statusCode()).isEqualTo(200);
            assertThat(answered.body()).contains("delivered");
            stopping.get(40, TimeUnit.SECONDS);
            assertThat(runtime.running()).isFalse();
            } finally {
                slow.finish.countDown();
            }
        } finally {
            app.close();
        }
    }

    @Test
    void aSecondApplicationOnTheSameDatabaseDoesNotStart() {
        String url = TestDatabase.create("starter_second");
        try (ConfigurableApplicationContext first = run(ShopApplication.class, url, "server.port=0")) {
            assertThatThrownBy(() -> run(ShopApplication.class, url, "server.port=0", "kin.wait-for-other-instance=1s"))
                    .hasRootCauseInstanceOf(AnotherInstanceRunningException.class)
                    .rootCause().hasMessageContaining("Another instance is still running");
            assertThat(ask(first, "s1", "still here")).isEqualTo("Echo: still here");
        }
    }

    // ---- what the starter decides, without starting a runtime where it can be avoided ----

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(DataSourceAutoConfiguration.class, KinAutoConfiguration.class));

    @Test
    void doesNothingWhenTurnedOff() {
        runner.withPropertyValues(TestDatabase.properties(TestDatabase.url("postgres"), "kin.enabled=false"))
                .run(context -> assertThat(context).doesNotHaveBean(Kin.class).doesNotHaveBean(KinLifecycle.class));
    }

    @Configuration(proxyBeanMethods = false)
    static class OwnRuntime {
        @Bean(destroyMethod = "close")
        Kin ownRuntime() {
            return Kin.on(Postgres.at(TestDatabase.create("starter_own"), "postgres", "postgres"))
                    .modelGateway(new ScriptedModelGateway(r -> reply(r, "mine"))).build();
        }
    }

    @Test
    void doesNothingWhenTheApplicationHasItsOwnRuntime() {
        runner.withUserConfiguration(OwnRuntime.class).withPropertyValues(TestDatabase.properties(TestDatabase.url("postgres"))).run(context -> assertThat(context).hasSingleBean(Kin.class)
                .doesNotHaveBean(KinLifecycle.class).doesNotHaveBean(Storage.class));
    }

    @Test
    void saysWhatToAddWhenThereIsNoModel() {
        runner.withPropertyValues(TestDatabase.properties(TestDatabase.create("starter_nomodel")))
                .withClassLoader(new FilteredClassLoader("com.provenmap.kin.langchain4j"))
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                        .hasMessageContaining("no way to call a model").hasMessageContaining("kin-langchain4j")
                        .hasMessageContaining("ModelGateway bean"));
    }

    @Test
    void findsModelsByNameWhenLangChain4jIsThere() {
        runner.withPropertyValues(TestDatabase.properties(TestDatabase.create("starter_lc4j"), "kin.wait-for-other-instance=5s"))
                .run(context -> assertThat(context).hasNotFailed().hasSingleBean(Kin.class));
    }

    @Test
    void saysWhatIsMissingWhenThereIsNoDatabase() {
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(KinAutoConfiguration.class))
                .withUserConfiguration(ScriptedModel.class)
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                        .hasMessageContaining("spring.datasource.url"));
    }

    @Test
    void refusesADatabaseThatIsNotPostgres() {
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(KinAutoConfiguration.class))
                .withUserConfiguration(ScriptedModel.class)
                .withBean(org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails.class, () -> new org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails() {
                    @Override
                    public String getUsername() {
                        return "app";
                    }

                    @Override
                    public String getPassword() {
                        return "x";
                    }

                    @Override
                    public String getJdbcUrl() {
                        return "jdbc:mysql://localhost/shop";
                    }
                })
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause().hasMessageContaining("Postgres only"));
    }

    /** A bean that Spring proxies by its interface, with a tool method that the interface does not have. */
    interface Greeter {
        String greet();
    }

    static class GreeterTools implements Greeter {
        @Override
        public String greet() {
            return "hello";
        }

        @AgentTool(description = "Not on the interface")
        public String hiddenTool() {
            return "hidden";
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class InterfaceProxy {
        @Bean
        Greeter greeter() {
            org.springframework.aop.framework.ProxyFactory factory = new org.springframework.aop.framework.ProxyFactory(new GreeterTools());
            factory.setInterfaces(Greeter.class);
            return (Greeter) factory.getProxy();
        }
    }

    @Test
    void namesAToolMethodThatAProxyHides() {
        runner.withUserConfiguration(ScriptedModel.class, InterfaceProxy.class)
                .withPropertyValues(TestDatabase.properties(TestDatabase.create("starter_proxy")))
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                        .hasMessageContaining("GreeterTools.hiddenTool").hasMessageContaining("interfaces"));
    }

    @Configuration(proxyBeanMethods = false)
    static class Customized {
        @Bean
        ToolRegistry ownTools() {
            return new ToolRegistry().register(new com.provenmap.kin.tool.Tool() {
                @Override
                public com.provenmap.kin.tool.ToolDescriptor descriptor() {
                    return new com.provenmap.kin.tool.ToolDescriptor("by_hand", "Registered by hand",
                            com.provenmap.kin.json.Json.parse("{\"type\":\"object\"}"), null, true, false, null);
                }

                @Override
                public CompletionStage<com.fasterxml.jackson.databind.JsonNode> invoke(com.provenmap.kin.tool.ToolInvocation invocation) {
                    return CompletableFuture.completedFuture(com.provenmap.kin.json.Json.object());
                }
            });
        }

        @Bean
        KinCustomizer askTimeout() {
            return builder -> builder.setting("kin.ask-timeout", "7s");
        }
    }

    @Test
    void takesTheApplicationsRegistryAndCustomizer() {
        runner.withUserConfiguration(ScriptedModel.class, Customized.class, CatalogueTools.class, AgentCatalogue.class)
                .withPropertyValues(TestDatabase.properties(TestDatabase.create("starter_custom")))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    Kin runtime = context.getBean(Kin.class);
                    assertThat(runtime.tools().contains("by_hand")).isTrue();
                    assertThat(runtime.tools().contains("count_agents")).isTrue();
                    assertThat(runtime.services().askTimeout).isEqualTo(Duration.ofSeconds(7));
                });
    }

    static <T> T await(CompletionStage<T> stage) {
        try {
            return stage.toCompletableFuture().get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("Future did not complete: " + e, e);
        }
    }
}
