package com.provenmap.durableagents.participant;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** People from a fixed list, for tests, demos and small deployments. */
public final class StaticPersonDirectory implements PersonDirectory {

    private final Map<String, Person> byId = new LinkedHashMap<>();

    public StaticPersonDirectory(List<Person> people) {
        for (Person p : people) byId.put(p.id(), p);
    }

    public static StaticPersonDirectory of(Person... people) {
        return new StaticPersonDirectory(List.of(people));
    }

    @Override
    public Optional<Person> find(String personId) {
        return Optional.ofNullable(byId.get(personId));
    }

    @Override
    public List<Person> all() {
        return List.copyOf(byId.values());
    }
}
