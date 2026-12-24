package com.provenmap.durableagents;

import com.provenmap.durableagents.json.Json;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.persistence.testkit.JournalOperation;
import org.apache.pekko.persistence.testkit.ProcessingResult;
import org.apache.pekko.persistence.testkit.ProcessingSuccess$;
import org.apache.pekko.persistence.testkit.WriteEvents;
import org.apache.pekko.persistence.testkit.javadsl.PersistenceTestKit;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Records every event written to the in-memory journal, so tests can scan what was persisted. */
public final class JournalRecorder {

    public record Written(String persistenceId, Object event) {
        public String json() {
            try {
                return Json.mapper().writeValueAsString(event);
            } catch (Exception e) {
                return String.valueOf(event);
            }
        }
    }

    private final List<Written> written = new CopyOnWriteArrayList<>();

    public static JournalRecorder install(ActorSystem<?> system) {
        JournalRecorder r = new JournalRecorder();
        PersistenceTestKit.create(system).withPolicy((String pid, JournalOperation op) -> {
            if (op instanceof WriteEvents w) for (Object e : w.getBatch()) r.written.add(new Written(pid, unwrap(e)));
            return (ProcessingResult) ProcessingSuccess$.MODULE$;
        });
        return r;
    }

    private static Object unwrap(Object e) {
        if (e instanceof org.apache.pekko.persistence.PersistentRepr p) return unwrap(p.payload());
        if (e instanceof org.apache.pekko.persistence.journal.Tagged t) return unwrap(t.payload());
        return e;
    }

    public List<Written> all() {
        return new ArrayList<>(written);
    }

    public List<Written> forPrefix(String persistenceIdPrefix) {
        List<Written> out = new ArrayList<>();
        for (Written w : written) if (w.persistenceId().startsWith(persistenceIdPrefix)) out.add(w);
        return out;
    }
}
