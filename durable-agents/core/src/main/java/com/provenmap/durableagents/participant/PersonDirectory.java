package com.provenmap.durableagents.participant;

import java.util.List;
import java.util.Optional;

/**
 * Where people come from: the application's HR system, identity provider or staff table. The library registers
 * each person's capabilities in the {@code Directory} at startup and asks here for names when a screen needs them.
 */
public interface PersonDirectory {

    Optional<Person> find(String personId);

    List<Person> all();

    default List<Person> withCapability(String capability) {
        return all().stream().filter(p -> p.capabilities().stream().anyMatch(c -> c.name().equals(capability))).toList();
    }

    PersonDirectory NONE = new StaticPersonDirectory(List.of());
}
