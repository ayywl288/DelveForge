package com.ayywl.delveforge.application.workbench;

import com.ayywl.delveforge.application.agent.AgentProtocol.ToolSpec;
import com.ayywl.delveforge.application.workbench.RunCapabilities.Skill;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/** 只搜索任务的目录快照。查询不加载正文，不授予文件或工具权限。 */
public final class SkillSearch {
    public static final String NAME = "SearchSkills";
    static final ToolSpec TOOL = new ToolSpec(NAME,
            "按名称或说明关键词搜索 Skills，返回完整说明与路径。可尝试英文关键词。空 query 分页浏览，"
                    + "同一 query 用 next 作为 offset 续页。只在需要时 Read 对应 SKILL.md。",
            """
            {"type":"object","additionalProperties":false,"properties":{
              "query":{"type":"string","maxLength":128},
              "offset":{"type":"integer","minimum":0}}}
            """);

    private SkillSearch() {}

    public record Page(List<Skill> skills, boolean catalogComplete, boolean hasMore, Integer next, String status) {}

    public static Page find(RunCapabilities caps, JsonNode args) {
        if (args == null || !args.isObject() || args.size() != (args.has("query") ? 1 : 0) + (args.has("offset") ? 1 : 0)
                || args.has("query") && (!args.get("query").isTextual() || args.get("query").textValue().length() > 128)
                || args.has("offset") && (!args.get("offset").isIntegralNumber() || !args.get("offset").canConvertToInt()
                    || args.get("offset").intValue() < 0)) {
            throw new IllegalArgumentException();
        }
        String query = args.path("query").asText("").strip().toLowerCase(Locale.ROOT);
        int offset = args.path("offset").asInt(0);
        var terms = Arrays.stream(query.split("[\\s,，]+")).filter(t -> !t.isBlank()).distinct().toList();
        record Hit(Skill skill, int score) {}
        var hits = new ArrayList<Hit>();
        for (var skill : caps.catalog()) {
            int score = skill.name().equals(query) || skill.id().equals(query) ? 1000 : 0;
            String description = skill.description().toLowerCase(Locale.ROOT);
            for (var term : terms) {
                if (skill.name().contains(term)) {
                    score += 4;
                } else if (description.contains(term)) {
                    score++;
                }
            }
            if (score > 0 || query.isEmpty()) {
                hits.add(new Hit(skill, score));
            }
        }
        hits.sort(Comparator.comparingInt(Hit::score).reversed().thenComparing(hit -> hit.skill().name()));
        if (offset > hits.size()) {
            throw new IllegalArgumentException();
        }
        var page = new ArrayList<Skill>();
        int remaining = 6000;
        for (int i = offset; i < hits.size() && page.size() < 10; i++) {
            Skill skill = hits.get(i).skill();
            remaining -= skill.description().length() + skill.path().length() + skill.id().length() + 100;
            if (remaining < 0 && !page.isEmpty()) {
                break;
            }
            page.add(skill);
        }
        boolean complete = caps.diagnostics().stream().noneMatch(d -> d.id().startsWith("scan:"));
        int end = offset + page.size();
        boolean more = end < hits.size();
        String status = page.isEmpty() ? (!complete ? "INCOMPLETE" : hits.isEmpty() ? "NO_MATCH" : "END")
                : complete ? "MATCHED" : "PARTIAL";
        return new Page(List.copyOf(page), complete, more, more ? end : null, status);
    }
}
