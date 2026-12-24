package guides;

// docs:start:test-config
import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import org.apache.pekko.actor.testkit.typed.javadsl.ActorTestKit;
import org.apache.pekko.persistence.testkit.PersistenceTestKitPlugin;
import org.apache.pekko.persistence.testkit.PersistenceTestKitSnapshotPlugin;

final class TestRuntime {

    static ActorTestKit kit() {
        Config config = ConfigFactory.parseString("""
                        durable-agents.query-plugin-id = "pekko.persistence.testkit.query"
                        durable-agents.allow-simulated-crash = on
                        pekko.cluster.jmx.multi-mbeans-in-same-jvm = on
                        pekko.cluster.sharding.entity-restart-backoff = 100ms
                        """)
                .withFallback(PersistenceTestKitPlugin.getInstance().config())
                .withFallback(PersistenceTestKitSnapshotPlugin.config())
                .withFallback(ConfigFactory.load());   // the application's own application.conf
        return ActorTestKit.create(config);
    }
}
// docs:end:test-config
