package quickstart;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.ServerSocket;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** Runs the two tutorials the way a reader does: a new process state each time, the same data directory. */
class QuickstartTest {

    @TempDir
    Path data;

    static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    @Test
    void aSessionRemembersAfterARestart() throws Exception {
        int port = freePort();
        assertThat(FirstAgent.ask(data, port, "Where is order R-1042?")).isEqualTo("Order R-1042 (Desk lamp) is delivered.");
        assertThat(FirstAgent.ask(data, port, "Which order did I ask about?")).isEqualTo("You asked about order R-1042.");
    }

    @Test
    void aWorkflowWaitsAcrossRestarts() throws Exception {
        int port = freePort();
        assertThat(FirstWorkflow.run(data, port, "start", "small", "20")).startsWith("COMPLETED").contains("refunded");
        assertThat(FirstWorkflow.run(data, port, "start", "large", "120")).isEqualTo("RUNNING at [review]");
        assertThat(FirstWorkflow.run(data, port, "approve")).isEqualTo("Approved 1");
        assertThat(FirstWorkflow.run(data, port, "status", "large")).startsWith("COMPLETED").contains("refunded");
    }
}
