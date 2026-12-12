package com.ayywl.delveforge.application.workbench;

import com.ayywl.delveforge.application.agent.AgentProtocol.ToolSpec;
import com.ayywl.delveforge.application.workbench.RunCapabilities.RemoteTool;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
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
        assertSame(all, budget(17).initial(all));
        var selection = budget(3);
        var initial = selection.initial(all);
        assertEquals(tools.subList(0, 2), initial.remoteTools());
        assertTrue(initial.searchable());
        var next = selection.select(initial, tools, List.of("mcp_first_item_16", "mcp_first_item_15",
                "mcp_first_item_14", "mcp_first_item_16"));
        assertEquals(List.of(tools.get(16), tools.get(15)), next.remoteTools());
        assertEquals(ConversationContext.TOOLS.size() + 3, next.tools().size());
        assertTrue(next.tools().containsAll(ConversationContext.TOOLS));
        assertTrue(next.searchable());
        var tight = budget(1).initial(all);
        assertTrue(tight.searchable());
        assertTrue(budget(1).select(tight, tools, List.of("mcp_first_item_16")).remoteTools().isEmpty());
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
}
