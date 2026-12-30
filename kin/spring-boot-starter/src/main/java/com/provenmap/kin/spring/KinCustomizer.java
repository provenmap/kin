package com.provenmap.kin.spring;

import com.provenmap.kin.Kin;

/**
 * A bean of this type gets the runtime's builder after the starter has applied the beans and properties it knows,
 * for everything else: prompts, an approval policy, handlers of external tasks, robot fleets, Pekko settings.
 * It runs before any {@code @AgentTool} bean is created, so it must not need one.
 */
@FunctionalInterface
public interface KinCustomizer {

    void customize(Kin.Builder builder);
}
