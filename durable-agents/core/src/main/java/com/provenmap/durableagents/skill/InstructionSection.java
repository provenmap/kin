package com.provenmap.durableagents.skill;

/**
 * One section of an agent's system prompt. A more specific level replaces a section with the same id.
 *
 * @param text    may use {@code {{settings.name}}}, filled in from the skill's settings at each turn
 * @param skillId the skill the section came from, whose settings fill it; null for a profile's own section
 * @param origin  where the section came from, for the effective configuration
 */
public record InstructionSection(String id, String title, String text, String skillId, String origin) {

    public static InstructionSection of(String id, String text) {
        return new InstructionSection(id, null, text, null, null);
    }

    InstructionSection from(String skill, String where) {
        return new InstructionSection(id, title, text, skill, where);
    }
}
