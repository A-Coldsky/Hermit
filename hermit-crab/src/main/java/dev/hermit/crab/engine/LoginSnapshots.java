package dev.hermit.crab.engine;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.core.JacksonException;
import com.fasterxml.jackson.databind.ObjectMapper;

import dev.hermit.common.error.ErrorCode;
import dev.hermit.common.model.FlowSteps;
import dev.hermit.common.model.Step;

/**
 * 登录成功后要整表替换的快照。只收登录步骤产出的字符串。
 * 数字、布尔、列表和对象不写入，也不让这次登录失败；调用方把它们记成开发追踪警告。
 */
final class LoginSnapshots {
    static final int MAX_BYTES = 32 * 1024;

    private static final ObjectMapper JSON = new ObjectMapper();

    private LoginSnapshots() {
    }

    static Map<String, String> capture(List<Step> steps, Map<String, Object> vars) {
        return capture(steps, vars, null);
    }

    /**
     * {@code skipped} 收到最终值不是字符串的变量。同一个名字只留最后一次，字符串或 null 会把它去掉。
     * 不写入值。
     */
    static Map<String, String> capture(List<Step> steps, Map<String, Object> vars, List<Skipped> skipped) {
        LinkedHashMap<String, String> snapshot = new LinkedHashMap<>();
        if (steps == null || vars == null) {
            return snapshot;
        }
        java.util.Set<String> askFromVars = askFromVarNames(steps);
        for (int i = 0; i < steps.size(); i++) {
            // if / repeat 里写的变量也算登录变量，下标记在外层那一步上。
            for (Step step : FlowSteps.flat(List.of(steps.get(i)))) {
                capture(step, i, vars, snapshot, skipped, askFromVars);
            }
        }
        return snapshot;
    }

    /** 仅用于 ask(kind: image, from: <变量>) 的验证码图变量属于一次性大 Base64，不写入 32KB 登录快照。 */
    static java.util.Set<String> askFromVarNames(List<Step> steps) {
        java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
        if (steps == null) {
            return names;
        }
        for (Step step : FlowSteps.flat(steps)) {
            if ("ask".equals(step.type())
                    && "image".equals(step.def().get("kind"))
                    && step.def().get("from") instanceof String raw) {
                String trimmed = raw.trim();
                if (!trimmed.isEmpty() && trimmed.indexOf('.') < 0 && trimmed.indexOf('[') < 0) {
                    names.add(trimmed);
                }
            }
        }
        return names;
    }

    private static void capture(
            Step step,
            int i,
            Map<String, Object> vars,
            Map<String, String> snapshot,
            List<Skipped> skipped,
            java.util.Set<String> askFromVars
    ) {
        if (FlowSteps.REPEAT.equals(step.type()) && step.def().get("collect") instanceof Map<?, ?> collect) {
            for (Object name : collect.keySet()) {
                String key = String.valueOf(name);
                if (!askFromVars.contains(key)) {
                    take(snapshot, key, vars.get(key), i, step.type(), skipped);
                }
            }
            return;
        }
        if ("extract".equals(step.type()) || "set".equals(step.type())) {
            for (String name : step.def().keySet()) {
                if (!askFromVars.contains(name)) {
                    take(snapshot, name, vars.get(name), i, step.type(), skipped);
                }
            }
            return;
        }
        if ("script".equals(step.type()) && step.def().get("into") instanceof String name) {
            if (!askFromVars.contains(name)) {
                take(snapshot, name, vars.get(name), i, step.type(), skipped);
            }
        }
    }

    /** 开发追踪里的那一句。只含变量名。 */
    static String skippedMessage(String name) {
        return "登录变量 " + name + " 不是字符串，没有写入登录快照，恢复会话后取不到";
    }

    static void checkSize(Map<String, String> snapshot, int stepIndex) {
        checkSize(snapshot, stepIndex, JSON::writeValueAsBytes);
    }

    /** {@code writer} 抛出时对外只说快照无法保存，下标是当前登录步骤。 */
    static void checkSize(Map<String, String> snapshot, int stepIndex, SnapshotWriter writer) {
        byte[] bytes;
        try {
            bytes = writer.write(snapshot);
        } catch (JacksonException ex) {
            throw new StepFailure(ErrorCode.AUTH_FAILED, "登录快照无法保存", stepIndex, "request", List.of());
        }
        if (bytes.length > MAX_BYTES) {
            throw new StepFailure(ErrorCode.AUTH_FAILED, "登录变量超过 32KB", -1, "request", List.of());
        }
    }

    private static void take(
            Map<String, String> snapshot,
            String name,
            Object value,
            int index,
            String type,
            List<Skipped> skipped
    ) {
        if (name == null || ConchRegistry.RESERVED.contains(name)) {
            return;
        }
        if (value instanceof String text) {
            snapshot.put(name, text);
            clearSkip(skipped, name);
            return;
        }
        if (value == null) {
            snapshot.remove(name);
            clearSkip(skipped, name);
            return;
        }
        snapshot.remove(name);
        rememberSkip(skipped, index, type, name);
    }

    private static void clearSkip(List<Skipped> skipped, String name) {
        if (skipped == null) {
            return;
        }
        skipped.removeIf(item -> name.equals(item.name()));
    }

    private static void rememberSkip(List<Skipped> skipped, int index, String type, String name) {
        if (skipped == null) {
            return;
        }
        clearSkip(skipped, name);
        skipped.add(new Skipped(index, type, name));
    }

    /** 最终值不是字符串的登录变量。{@code index} 是产出它的登录步骤。 */
    record Skipped(int index, String type, String name) {
    }

    @FunctionalInterface
    interface SnapshotWriter {
        byte[] write(Map<String, String> snapshot) throws JacksonException;
    }
}
