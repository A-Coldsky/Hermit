package dev.hermit.common.validate;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import dev.hermit.common.model.ConchDoc;
import dev.hermit.common.model.ParamSpec;

/**
 * 校验 HTTP 能力入参的 {@code enum} 与 {@code default} 是否符合声明的 {@code type}、范围和枚举约束。
 * 1.18.0 及以上规则包报错，更低版本降为警告以兼容存量包。
 */
final class InputParamChecks {

    private InputParamChecks() {
    }

    static void check(
            String paramPath,
            ParamSpec spec,
            ConchDoc doc,
            List<ValidationIssue> errors,
            List<ValidationIssue> warnings
    ) {
        if (spec == null) {
            return;
        }
        List<ValidationIssue> target = doc.minCrabVersion().compareTo(V118Checks.MIN_CRAB_VERSION) >= 0
                ? errors
                : warnings;
        if (target == null) {
            return;
        }
        checkBoundSpec(paramPath + ".minimum", "minimum", spec.minimum(), target);
        checkBoundSpec(paramPath + ".maximum", "maximum", spec.maximum(), target);
        checkItemBounds(paramPath + ".items", spec.items(), target);
        checkEnum(paramPath, spec, target);
        if (spec.defaultValue() != null) {
            checkValue(
                    ValidationCodes.INPUT_SCHEMA,
                    paramPath + ".default",
                    "default",
                    spec.defaultValue(),
                    spec.type(),
                    spec.minimum(),
                    spec.maximum(),
                    spec.enumValues(),
                    spec.items(),
                    target);
        }
    }

    /** 校验声明在规则中的静态入参值（如 {@code health_check[i].input.<param>}）是否满足参数 schema。 */
    static void checkStaticValue(
            String code,
            String path,
            String label,
            Object value,
            ParamSpec spec,
            List<ValidationIssue> target
    ) {
        if (spec == null || target == null) {
            return;
        }
        checkValue(
                code,
                path,
                label,
                value,
                spec.type(),
                spec.minimum(),
                spec.maximum(),
                spec.enumValues(),
                spec.items(),
                target);
    }

    private static void checkItemBounds(String path, Object itemsSchema, List<ValidationIssue> target) {
        if (!(itemsSchema instanceof Map<?, ?> itemMap)) {
            return;
        }
        if (itemMap.get("minimum") instanceof Number n) {
            checkBoundSpec(path + ".minimum", "minimum", n, target);
        }
        if (itemMap.get("maximum") instanceof Number n) {
            checkBoundSpec(path + ".maximum", "maximum", n, target);
        }
        checkItemBounds(path + ".items", itemMap.get("items"), target);
    }

    private static void checkBoundSpec(String path, String label, Number bound, List<ValidationIssue> target) {
        if (bound != null && !isFinite(bound)) {
            target.add(issue(path, label + " 必须是有限数字"));
        }
    }

    private static void checkEnum(String paramPath, ParamSpec spec, List<ValidationIssue> target) {
        List<Object> values = spec.enumValues();
        if (values == null || values.isEmpty()) {
            return;
        }
        for (int i = 0; i < values.size(); i++) {
            Object item = values.get(i);
            String itemPath = paramPath + ".enum[" + i + "]";
            String label = "enum[" + i + "]";
            if (spec.type() != null && !matchesType(spec.type(), item)) {
                target.add(issue(itemPath, typeMismatchMessage(label, spec.type(), item)));
                continue;
            }
            if (item instanceof Number num) {
                if (!isFinite(num)) {
                    target.add(issue(itemPath, label + " 必须是有限数字"));
                    continue;
                }
                checkBounds(ValidationCodes.INPUT_SCHEMA, itemPath, label, num, spec.minimum(), spec.maximum(), target);
            }
        }
    }

    private static void checkValue(
            String code,
            String path,
            String label,
            Object value,
            String type,
            Number minimum,
            Number maximum,
            List<?> enumValues,
            Object itemsSchema,
            List<ValidationIssue> target
    ) {
        if (type != null && !matchesType(type, value)) {
            target.add(new ValidationIssue(code, path, typeMismatchMessage(label, type, value)));
            return;
        }
        if (value instanceof Number num) {
            if (!isFinite(num)) {
                target.add(new ValidationIssue(code, path, label + " 必须是有限数字"));
                return;
            }
            checkBounds(code, path, label, num, minimum, maximum, target);
        }
        if (enumValues != null && !enumValues.isEmpty() && !containsJsonValue(enumValues, value)) {
            target.add(new ValidationIssue(code, path, label + " 值不在 enum 允许值内"));
        }
        if ("array".equals(type) && value instanceof List<?> list && itemsSchema instanceof Map<?, ?> itemMap) {
            String itemType = itemMap.get("type") instanceof String s ? s : null;
            Number itemMin = itemMap.get("minimum") instanceof Number n ? n : null;
            Number itemMax = itemMap.get("maximum") instanceof Number n ? n : null;
            List<?> itemEnum = itemMap.get("enum") instanceof List<?> l ? l : List.of();
            Object nestedItems = itemMap.get("items");
            for (int i = 0; i < list.size(); i++) {
                checkValue(
                        code,
                        path + "[" + i + "]",
                        label + "[" + i + "]",
                        list.get(i),
                        itemType,
                        itemMin,
                        itemMax,
                        itemEnum,
                        nestedItems,
                        target);
            }
        }
    }

    private static void checkBounds(
            String code,
            String path,
            String label,
            Number value,
            Number minimum,
            Number maximum,
            List<ValidationIssue> target
    ) {
        if (!isFinite(value)) {
            return;
        }
        if (minimum != null && isFinite(minimum) && compareNumber(value, minimum) < 0) {
            target.add(new ValidationIssue(code, path, label + " 值 " + value + " 小于 minimum " + minimum));
        }
        if (maximum != null && isFinite(maximum) && compareNumber(value, maximum) > 0) {
            target.add(new ValidationIssue(code, path, label + " 值 " + value + " 大于 maximum " + maximum));
        }
    }

    private static boolean matchesType(String type, Object value) {
        if (value == null) {
            return false;
        }
        return switch (type) {
            case "string", "file" -> value instanceof String;
            case "boolean" -> value instanceof Boolean;
            case "integer" -> value instanceof Integer || value instanceof Long;
            case "number" -> value instanceof Number n && isFinite(n);
            case "array" -> value instanceof List<?>;
            case "object" -> value instanceof Map<?, ?>;
            default -> true;
        };
    }

    private static boolean isFinite(Number n) {
        if (n instanceof Double d) {
            return Double.isFinite(d);
        }
        if (n instanceof Float f) {
            return Float.isFinite(f);
        }
        return n != null;
    }

    private static String typeMismatchMessage(String label, String type, Object value) {
        if (("string".equals(type) || "file".equals(type)) && value instanceof Boolean) {
            return label + " 解析为布尔值 " + value + "，与 type: " + type
                    + " 不一致；YAML 会把 NO/ON/yes/off/true/false 读成布尔，请加引号";
        }
        if (("integer".equals(type) || "number".equals(type) || "boolean".equals(type)) && value instanceof String) {
            return label + " 是字符串，与 type: " + type + " 不一致；请去掉引号或改为合法的 " + type;
        }
        return label + " 的类型与 type: " + type + " 不一致";
    }

    private static boolean containsJsonValue(List<?> values, Object candidate) {
        for (Object item : values) {
            if (item instanceof Number a && candidate instanceof Number b) {
                if (isFinite(a) && isFinite(b) && compareNumber(a, b) == 0) {
                    return true;
                }
            } else if (Objects.equals(item, candidate)) {
                return true;
            }
        }
        return false;
    }

    private static int compareNumber(Number a, Number b) {
        return toDecimal(a).compareTo(toDecimal(b));
    }

    private static BigDecimal toDecimal(Number n) {
        if (n instanceof BigDecimal bd) {
            return bd;
        }
        if (n instanceof Integer || n instanceof Long || n instanceof Short || n instanceof Byte) {
            return BigDecimal.valueOf(n.longValue());
        }
        return BigDecimal.valueOf(n.doubleValue());
    }

    private static ValidationIssue issue(String path, String message) {
        return new ValidationIssue(ValidationCodes.INPUT_SCHEMA, path, message);
    }
}
