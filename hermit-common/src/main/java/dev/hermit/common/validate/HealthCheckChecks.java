package dev.hermit.common.validate;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import dev.hermit.common.model.Action;
import dev.hermit.common.model.CapabilityKind;
import dev.hermit.common.model.ConchDoc;
import dev.hermit.common.model.ParamSpec;
import dev.hermit.common.version.SemVer;

/**
 * 1.20.0 规则特性校验与解析：{@code health_check} 端到端健康检查声明。
 *
 * <ul>
 *   <li>仅支持 {@code driver: http} 业务规则包（{@code driver: mcp} 与 {@code driver: auth} 已在各自校验中报错）；</li>
 *   <li>每项仅允许 {@code action}（必填，指向同包已声明的只读能力且不含 {@code type: file} 参数）与可选静态 {@code input}；</li>
 *   <li>使用 {@code health_check[i].input} 时 {@code min_crab_version} 必须不低于 {@code 1.20.0}；</li>
 *   <li>{@code min_crab_version >= 1.20.0} 时其余 {@code health_check} 结构/语义错误阻止保存；更低版本降级为警告以兼容存量包，
 *       Crab 运行时仍严格按只读/无文件参数守卫执行。</li>
 * </ul>
 */
public final class HealthCheckChecks {

    public static final SemVer MIN_CRAB_VERSION = SemVer.parse("1.20.0");
    public static final int MAX_ITEMS = 10;
    private static final Set<String> ITEM_KEYS = Set.of("action", "input");

    public record Entry(String action, Map<String, Object> input) {
        public Entry {
            input = input == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(input));
        }
    }

    private HealthCheckChecks() {
    }

    /** 提取结构化 {@code health_check} 条目列表（仅适用于 {@code driver: http} 业务包）。 */
    public static List<Entry> entries(ConchDoc doc) {
        if (doc == null
                || doc.healthCheck().isEmpty()
                || "mcp".equals(doc.driver())
                || AuthenticatorChecks.isAuthenticator(doc)) {
            return List.of();
        }
        ArrayList<Entry> result = new ArrayList<>(doc.healthCheck().size());
        for (Map<String, Object> raw : doc.healthCheck()) {
            if (raw == null) {
                continue;
            }
            Object rawAction = raw.get("action");
            if (!(rawAction instanceof String actionName) || actionName.isBlank()) {
                continue;
            }
            Map<String, Object> input = Map.of();
            if (raw.get("input") instanceof Map<?, ?> map && !map.isEmpty()) {
                LinkedHashMap<String, Object> copy = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (entry.getKey() instanceof String key) {
                        copy.put(key, entry.getValue());
                    }
                }
                input = copy;
            }
            result.add(new Entry(actionName.trim(), input));
        }
        return List.copyOf(result);
    }

    static void check(ConchDoc doc, List<ValidationIssue> errors, List<ValidationIssue> warnings) {
        if (doc == null
                || doc.healthCheck().isEmpty()
                || "mcp".equals(doc.driver())
                || AuthenticatorChecks.isAuthenticator(doc)) {
            return;
        }
        boolean strict = doc.minCrabVersion().compareTo(MIN_CRAB_VERSION) >= 0;
        List<ValidationIssue> target = strict ? errors : warnings;
        boolean inputVersionReported = false;

        if (doc.healthCheck().size() > MAX_ITEMS) {
            target.add(ConchValidator.issue(
                    ValidationCodes.HEALTH_CHECK,
                    "health_check",
                    "health_check 最多只能声明 " + MAX_ITEMS + " 项"));
        }

        for (int i = 0; i < doc.healthCheck().size(); i++) {
            String itemPath = "health_check[" + i + "]";
            Map<String, Object> item = doc.healthCheck().get(i);
            if (item == null) {
                target.add(ConchValidator.issue(ValidationCodes.HEALTH_CHECK, itemPath, "health_check 项必须是映射"));
                continue;
            }
            for (String key : item.keySet()) {
                if (!ITEM_KEYS.contains(key)) {
                    target.add(ConchValidator.issue(
                            ValidationCodes.HEALTH_CHECK,
                            itemPath + "." + key,
                            "health_check 不支持的键：" + key + "（仅支持 action、input）"));
                }
            }

            boolean hasInputKey = item.containsKey("input") && item.get("input") != null;
            if (hasInputKey && !strict && !inputVersionReported) {
                inputVersionReported = true;
                errors.add(ConchValidator.issue(
                        ValidationCodes.MIN_CRAB_VERSION,
                        "min_crab_version",
                        "使用 health_check.input 时 min_crab_version 必须不低于 1.20.0"));
            }

            Object rawAction = item.get("action");
            if (!(rawAction instanceof String actionName) || actionName.isBlank()) {
                target.add(ConchValidator.issue(
                        ValidationCodes.HEALTH_CHECK,
                        itemPath + ".action",
                        "health_check 项必须指定非空 action 名称"));
                continue;
            }
            Action capability = doc.actions().get(actionName);
            if (capability == null) {
                target.add(ConchValidator.issue(
                        ValidationCodes.HEALTH_CHECK,
                        itemPath + ".action",
                        "health_check 引用的能力不存在：" + actionName));
                continue;
            }
            if (capability.kind() != CapabilityKind.READ) {
                target.add(ConchValidator.issue(
                        ValidationCodes.HEALTH_CHECK,
                        itemPath + ".action",
                        "health_check 只能引用只读能力（须声明 mcp.read_only: true 且非敏感能力）：" + actionName));
            }
            if (hasFileParam(capability)) {
                target.add(ConchValidator.issue(
                        ValidationCodes.HEALTH_CHECK,
                        itemPath + ".action",
                        "health_check 不能引用包含 type: file 入参的能力：" + actionName));
            }

            Map<String, Object> staticInput = Map.of();
            if (hasInputKey) {
                Object rawInput = item.get("input");
                if (!(rawInput instanceof Map<?, ?> map)) {
                    target.add(ConchValidator.issue(
                            ValidationCodes.HEALTH_CHECK,
                            itemPath + ".input",
                            "health_check.input 必须是映射"));
                    continue;
                }
                LinkedHashMap<String, Object> normalized = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    String key = String.valueOf(entry.getKey());
                    String paramPath = itemPath + ".input." + key;
                    ParamSpec spec = capability.input().get(key);
                    if (spec == null) {
                        target.add(ConchValidator.issue(
                                ValidationCodes.HEALTH_CHECK,
                                paramPath,
                                "能力 " + actionName + " 未声明入参：" + key));
                        continue;
                    }
                    Object value = entry.getValue();
                    if (value == null) {
                        continue;
                    }
                    if (containsTemplate(value)) {
                        target.add(ConchValidator.issue(
                                ValidationCodes.HEALTH_CHECK,
                                paramPath,
                                "health_check.input 仅支持静态常量，不能包含 {{...}} 模板表达式"));
                        continue;
                    }
                    InputParamChecks.checkStaticValue(
                            ValidationCodes.HEALTH_CHECK,
                            paramPath,
                            key,
                            value,
                            spec,
                            target);
                    normalized.put(key, value);
                }
                staticInput = normalized;
            }

            for (Map.Entry<String, ParamSpec> param : capability.input().entrySet()) {
                ParamSpec spec = param.getValue();
                if (spec != null && spec.required() && spec.defaultValue() == null
                        && !staticInput.containsKey(param.getKey())) {
                    target.add(ConchValidator.issue(
                            ValidationCodes.HEALTH_CHECK,
                            itemPath + ".input",
                            "health_check 调用能力 " + actionName + " 时缺少必填入参：" + param.getKey()));
                }
            }
        }
    }

    public static boolean hasFileParam(Action capability) {
        if (capability == null || capability.input().isEmpty()) {
            return false;
        }
        for (ParamSpec spec : capability.input().values()) {
            if (spec != null && spec.file()) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsTemplate(Object value) {
        if (value instanceof String text) {
            return text.contains("{{") && text.contains("}}");
        }
        if (value instanceof List<?> list) {
            for (Object item : list) {
                if (containsTemplate(item)) {
                    return true;
                }
            }
        }
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (containsTemplate(entry.getKey()) || containsTemplate(entry.getValue())) {
                    return true;
                }
            }
        }
        return false;
    }
}
