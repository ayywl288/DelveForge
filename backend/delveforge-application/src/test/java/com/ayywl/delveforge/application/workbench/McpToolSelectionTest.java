package com.ayywl.delveforge.application.workbench;

import com.ayywl.delveforge.application.agent.AgentProtocol.ToolSpec;
import com.ayywl.delveforge.application.workbench.RunCapabilities.RemoteTool;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class McpToolSelectionTest {
    private static RemoteTool tool(String server, int index) {
        String name = "item_" + index;
        return new RemoteTool(server, name, new ToolSpec("mcp_" + server + "_" + name, "fixture text", "{}"));
    }

    private static McpToolSelection budget(int slots) {
        return new McpToolSelection((messages, tools) -> 50 + tools.size() * 100L, slots * 600L);
    }

    @Test
    void oneBudgetCoversSearchHitsAndInitialToolsWithoutDroppingLocalTools() {
        var tools = IntStream.range(0, 17).mapToObj(index -> tool("first", index)).toList();
        var all = new RunCapabilities("", List.of(), tools);
        var small = budget(17).initial(new RunCapabilities("", List.of(), tools.subList(0, 2)));
        assertEquals(tools.subList(0, 2), small.remoteTools());
        var selection = budget(3);
        var initial = selection.initial(all);
        assertTrue(initial.remoteTools().isEmpty());
        assertTrue(initial.searchable());
        assertTrue(initial.fixedMcp());
        assertEquals(initial.tools(), small.tools());
        assertEquals(initial.tools(), initial.withRoutes(tools).tools());
        assertEquals(ConversationContext.TOOLS.size() + 2, initial.tools().size());
        assertFalse(budget(1).initial(all).searchable());
        var none = budget(0).initial(all);
        assertFalse(none.searchable());
        assertEquals(ConversationContext.TOOLS, none.tools());
        assertFalse(none.diagnostics().isEmpty());
    }

    @Test
    void searchOrdersExactNamesFirstAndBoundsDescriptionMatchesByConnection() {
        var tools = IntStream.range(0, 40).mapToObj(index -> tool(index % 2 == 0 ? "left" : "right", index)).toList();
        var query = new ObjectMapper().createObjectNode().put("query", "FiXtUrE TEXT").put("server", "left");
        var results = McpToolSelection.search(query, tools);
        assertEquals(8, results.size());
        assertEquals(results, McpToolSelection.search(query, tools.reversed()));
        assertTrue(results.stream().allMatch(candidate -> candidate.server().equals("left")));
        query.put("query", "ITEM_2");
        assertEquals("item_2", McpToolSelection.search(query, tools).getFirst().name());
        query.put("server", "unknown");
        assertTrue(McpToolSelection.search(query, tools).isEmpty());
        query.put("query", "   ");
        assertThrows(IllegalArgumentException.class, () -> McpToolSelection.search(query, tools));
    }

    @Test
    void rejectsAmbiguousWrappersAndNeverTruncatesSchemas() {
        for (var raw : List.of("{}", "{\"id\":\"x\",\"arguments\":[]}",
                "{\"id\":\"x\",\"id\":\"y\",\"arguments\":{}}",
                "{\"id\":\"x\",\"arguments\":{},\"server\":\"bad\"}",
                "{\"id\":\"x\",\"arguments\":{}} {}")) {
            assertEquals(null, McpToolSelection.envelope(raw));
        }
        var selection = new McpToolSelection((messages, specs) ->
                messages.stream().mapToLong(message -> message.text().length()).sum(), 60_000);
        var large = new RemoteTool("first", "big", new ToolSpec("mcp_first_big", "x".repeat(6050), "{}"));
        var page = selection.disclose(List.of(large, tool("first", 1)), false);
        assertEquals(1, page.omitted());
        assertEquals("item_1", page.tools().getFirst().name());
        assertTrue(page.estimatedTokens() > 0);
        var ordered = IntStream.range(0, 16).mapToObj(n -> tool("first", n)).toList().reversed();
        var restored = selection.disclose(ordered, true);
        assertEquals(8, restored.tools().size());
        assertEquals("item_15", restored.tools().getFirst().name());
    }
}
