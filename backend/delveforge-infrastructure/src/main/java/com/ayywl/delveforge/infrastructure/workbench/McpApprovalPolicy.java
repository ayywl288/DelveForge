package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.application.workbench.ExternalAction.Review;
import com.ayywl.delveforge.application.workbench.RunCapabilities.ExecutionPolicy;
import com.ayywl.delveforge.application.workbench.WorkbenchRejection;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BiFunction;

import static com.ayywl.delveforge.infrastructure.workbench.McpConfiguration.invalid;

/** 可选的版本约束只执行固定的只读探测，结果由宿主从 JSON 字段提取。 */
record McpApprovalPolicy(List<String> targetArguments, VersionGuard versionGuard) {
    static final McpApprovalPolicy ARGUMENTS_ONLY = new McpApprovalPolicy(List.of(), null);

    record Probe(String tool, Map<String, JsonNode> arguments, String server, List<String> targetFields,
            String structuredPointer) {}

    record CheckFields(String itemsPointer, String countPointer, String namePointer, String headPointer,
            String resultPointer, List<String> requiredNames) {}

    record VersionGuard(String expectedHeadArgument, boolean atomicExpectedHeadVerified, Probe revision, Probe diff,
            Probe checks, String headPointer, String baselinePointer, CheckFields checkFields, String successPointer) {}

    McpApprovalPolicy {
        targetArguments = targetArguments == null ? List.of() : List.copyOf(targetArguments);
    }

    void validate(Map<String, ExecutionPolicy> policies) {
        if (targetArguments.size() > 8 || targetArguments.stream().anyMatch(key -> !field(key))
                || new HashSet<>(targetArguments).size() != targetArguments.size()) {
            throw invalid("审批目标必须由最多八个不同的参数名组成");
        }
        if (versionGuard == null) {
            return;
        }
        var guard = versionGuard;
        CheckFields fields = guard.checkFields();
        if (targetArguments.isEmpty() || !field(guard.expectedHeadArgument())
                || targetArguments.contains(guard.expectedHeadArgument())
                || !pointer(guard.headPointer()) || !pointer(guard.baselinePointer()) || fields == null
                || guard.successPointer() != null && !pointer(guard.successPointer())
                || !pointer(fields.itemsPointer()) || !pointer(fields.countPointer()) || !pointer(fields.namePointer())
                || !pointer(fields.headPointer()) || !pointer(fields.resultPointer())
                || fields.requiredNames() == null || fields.requiredNames().isEmpty()
                || fields.requiredNames().size() > 16
                || fields.requiredNames().stream().anyMatch(name -> name == null || name.isBlank() || name.length() > 120)
                || new HashSet<>(fields.requiredNames()).size() != fields.requiredNames().size()) {
            throw invalid("版本审批必须配置目标、预期提交参数、基线和所需检查字段");
        }
        for (Probe probe : new Probe[]{guard.revision(), guard.diff(), guard.checks()}) {
            if (probe == null || probe.tool() == null
                    || probe.server() == null && policies.get(probe.tool()) != ExecutionPolicy.ALLOW
                    || probe.server() != null && !probe.server().matches("[a-z0-9][a-z0-9_-]{0,39}")
                    || probe.targetFields() != null && !targetArguments.containsAll(probe.targetFields())
                    || probe.structuredPointer() != null && !pointer(probe.structuredPointer())
                    || probe.arguments() == null || probe.arguments().size() > 12
                    || probe.arguments().entrySet().stream().anyMatch(argument -> !field(argument.getKey())
                        || targetArguments.contains(argument.getKey()) || argument.getValue() == null
                        || !argument.getValue().isValueNode())) {
                throw invalid("审阅探测必须引用已许可的读取工具，且只能补充固定标量参数");
            }
        }
    }

    private static boolean field(String value) {
        return value != null && value.matches("[A-Za-z0-9_.-]{1,80}");
    }

    private static boolean pointer(String value) {
        return value != null && value.length() <= 128 && value.startsWith("/")
                && !value.replace("~0", "").replace("~1", "").contains("~");
    }

    void requireApprovalFields(ObjectNode schema) {
        for (String key : targetArguments) {
            String type = schema.path("properties").path(key).path("type").asText();
            if (!List.of("string", "number", "integer", "boolean").contains(type)) {
                throw invalid("远端 schema 缺少审批目标参数");
            }
            requireField(schema, key);
        }
        if (versionGuard == null) {
            return;
        }
        if (!versionGuard.atomicExpectedHeadVerified()) {
            throw invalid("尚未验证此端点的原子提交保护，版本化写操作未启用");
        }
        String key = versionGuard.expectedHeadArgument();
        JsonNode expected = schema.path("properties").path(key);
        if (!"string".equals(expected.path("type").asText())) {
            throw invalid("远端 schema 缺少预期提交参数，版本化写操作未启用");
        }
        ((ObjectNode) expected).put("minLength", 40).put("maxLength", 40);
        requireField(schema, key);
    }

    private static void requireField(ObjectNode schema, String key) {
        var required = schema.withArray("required");
        if (required.valueStream().noneMatch(value -> value.asText().equals(key))) {
            required.add(key);
        }
    }

    ObjectNode target(ObjectMapper json, JsonNode operation) {
        var target = json.createObjectNode();
        for (String key : targetArguments.stream().sorted().toList()) {
            JsonNode value = operation.path(key);
            if (value.isMissingNode() || value.isNull() || value.isTextual() && value.asText().isBlank()) {
                throw invalid("缺少外部操作目标参数");
            }
            target.set(key, value);
        }
        return target;
    }

    Review review(ObjectMapper json, JsonNode operation, ObjectNode target,
            BiFunction<Probe, JsonNode, Map<String, Object>> read) {
        if (versionGuard == null) {
            return null;
        }
        var guard = versionGuard;
        String expected = operation.path(guard.expectedHeadArgument()).asText();
        if (!sha(expected)) {
            throw invalid("外部操作必须包含完整的预期提交 SHA");
        }
        JsonNode before = evidence(json, read, guard.revision(), target);
        String head = before.at(guard.headPointer()).asText();
        String base = before.at(guard.baselinePointer()).asText();
        if (!expected.equals(head) || !sha(base)) {
            throw invalid("远端提交与提议的审阅版本不符，请重新读取和审阅");
        }

        var diff = read.apply(guard.diff(), query(guard.diff(), target));
        String changes = String.valueOf(diff.getOrDefault("text", ""));
        if (changes.isBlank() && diff.get("structuredContent") instanceof JsonNode structured && !structured.isEmpty()) {
            changes = canonical(json, structured).toString();
        }
        if (changes.isBlank()) {
            throw invalid("没有取得远端差异，无法批准操作");
        }
        JsonNode checks = evidence(json, read, guard.checks(), target);
        List<JsonNode> passed = checkEvidence(checks, guard.checkFields(), head);

        JsonNode after = evidence(json, read, guard.revision(), target);
        if (!head.equals(after.at(guard.headPointer()).asText()) || !base.equals(after.at(guard.baselinePointer()).asText())) {
            throw invalid("取得审阅证据期间远端版本发生变化，请重新审阅");
        }
        return new Review(head, base, McpConfiguration.digest(changes),
                McpConfiguration.digest(canonical(json, json.valueToTree(passed)).toString()),
                guard.checkFields().requiredNames().stream().sorted().toList());
    }

    private static ObjectNode query(Probe probe, ObjectNode target) {
        ObjectNode arguments = target.deepCopy();
        if (probe.targetFields() != null) {
            arguments.retain(probe.targetFields());
        }
        return arguments.setAll(probe.arguments());
    }

    private static JsonNode evidence(ObjectMapper json, BiFunction<Probe, JsonNode, Map<String, Object>> read,
            Probe probe, ObjectNode target) {
        return asJson(json, read.apply(probe, query(probe, target)), probe.structuredPointer());
    }

    private static boolean sha(String value) {
        return value.matches("[a-f0-9]{40}");
    }

    private static JsonNode asJson(ObjectMapper json, Map<String, Object> result, String structuredPointer) {
        if (result.get("structuredContent") instanceof JsonNode structured) {
            return structuredPointer == null ? structured : structured.at(structuredPointer);
        }
        try {
            JsonNode parsed = json.readTree(String.valueOf(result.get("text")));
            if (parsed != null && parsed.isObject()) {
                return parsed;
            }
        } catch (IOException invalid) {
            // 远端原始内容不进入诊断。
        }
        throw invalid("远端审阅依据缺少可核验的 JSON");
    }

    void confirmResult(ObjectMapper json, Map<String, Object> result) {
        if (versionGuard == null || versionGuard.successPointer() == null) {
            return;
        }
        String pointer = versionGuard.successPointer();
        if (asJson(json, result, null).at(pointer).booleanValue()) {
            return;
        }
        // 部分端点同时提供带外层结构的结果和原有 JSON 文本。
        if (result.containsKey("structuredContent")
                && asJson(json, Map.of("text", result.get("text")), null).at(pointer).booleanValue()) {
            return;
        }
        throw invalid("远端未确认外部操作已完成，请核对目标的实际状态");
    }

    private static List<JsonNode> checkEvidence(JsonNode result, CheckFields fields, String head) {
        JsonNode items = result.at(fields.itemsPointer());
        JsonNode count = result.at(fields.countPointer());
        if (!items.isArray() || items.isEmpty() || !count.isIntegralNumber() || !count.canConvertToInt()
                || count.intValue() != items.size()) {
            throw invalid("远端检查缺失或未取得完整检查页，无法批准操作");
        }
        var passed = new ArrayList<JsonNode>();
        for (String name : fields.requiredNames().stream().sorted().toList()) {
            var matching = items.valueStream().filter(item -> name.equals(item.at(fields.namePointer()).asText())
                    && head.equals(item.at(fields.headPointer()).asText())).toList();
            if (matching.size() != 1
                    || !"success".equals(matching.getFirst().at(fields.resultPointer()).asText())) {
                throw new WorkbenchRejection(WorkbenchRejection.Kind.INVALID, "必需的远端检查缺失、未通过或属于其他提交");
            }
            passed.add(matching.getFirst());
        }
        return passed;
    }

    static JsonNode canonical(ObjectMapper json, JsonNode node) {
        if (node.isObject()) {
            var fields = new TreeMap<String, JsonNode>();
            node.properties().forEach(field -> fields.put(field.getKey(), field.getValue()));
            var result = json.createObjectNode();
            fields.forEach((key, value) -> result.set(key, canonical(json, value)));
            return result;
        }
        if (node.isArray()) {
            var result = json.createArrayNode();
            node.forEach(value -> result.add(canonical(json, value)));
            return result;
        }
        return node;
    }
}
