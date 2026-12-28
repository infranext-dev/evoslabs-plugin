package com.evoslabs.plugin.sync;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RegisteredCommandsTest {

    @Test
    void normalizesAndDeduplicatesCommandNames() {
        List<String> commands = RegisteredCommands.normalize(List.of(
                "/Heal",
                "minecraft:TP",
                "tp",
                "skript:warp",
                "",
                "  ",
                "a".repeat(121)));

        assertEquals(List.of("heal", "skript:warp", "tp"), commands);
    }

    @Test
    void capsTheNumberOfCommands() {
        List<String> raw = new ArrayList<>();
        for (int i = 0; i < 600; i++) raw.add(String.format("cmd%03d", i));

        List<String> commands = RegisteredCommands.normalize(raw);

        assertEquals(500, commands.size());
        assertEquals("cmd000", commands.get(0));
        assertEquals("cmd499", commands.get(499));
        assertTrue(commands.stream().allMatch(name -> name.length() <= 120));
    }
}
