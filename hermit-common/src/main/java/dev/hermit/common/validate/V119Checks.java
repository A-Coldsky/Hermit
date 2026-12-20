package dev.hermit.common.validate;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import dev.hermit.common.model.Action;
import dev.hermit.common.model.ConchDoc;
import dev.hermit.common.version.SemVer;

/**
 * 1.19.0 规则特性校验：能力级人工使用说明 {@code actions.<name>.manual}。
 *
 * <ul>
 *   <li>仅用于 Reef 管理台与 Crab 控制台向人类展示，绝不注入 MCP、能力搜索或 OpenAPI；</li>
 *   <li>使用 {@code manual} 时 {@code min_crab_version} 必须不低于 {@code 1.19.0}（{@code driver: http} 与 {@code driver: mcp} 均支持）；</li>
 *   <li>单条 {@code manual} 不得为空字符串、不得超过 {@value #MANUAL_MAX_CHARS} 个字符或 8 KiB，且不得包含非法控制字符；</li>
 *   <li>{@code min_crab_version >= 1.19.0} 时，未填写 {@code manual} 的能力给出不阻断保存的 {@link ValidationCodes#MISSING_MANUAL} 警告。</li>
 * </ul>
 */
public final class V119Checks {

    public static final SemVer MIN_CRAB_VERSION = SemVer.parse("1.19.0");
    public static final int MANUAL_MAX_CHARS = 4_000;
    public static final int MANUAL_MAX_BYTES = 8 * 1024;

    private V119Checks() {
    }

    static void check(ConchDoc doc, List<ValidationIssue> errors, List<ValidationIssue> warnings) {
        if (doc == null || doc.actions().isEmpty()) {
            return;
        }
        boolean atLeast119 = doc.minCrabVersion().compareTo(MIN_CRAB_VERSION) >= 0;
        boolean versionReported = false;
        for (Map.Entry<String, Action> entry : doc.actions().entrySet()) {
            Action action = entry.getValue();
            if (action == null) {
                continue;
            }
            String path = "actions." + entry.getKey() + ".manual";
            if (!action.manualDeclared()) {
                if (atLeast119) {
                    warnings.add(ConchValidator.issue(
                            ValidationCodes.MISSING_MANUAL,
                            path,
                            "缺少面向人类阅读的 manual 说明（仅在页面展示，不注入 MCP）；建议用通俗中文写清该能力做什么、适用场景和产生的影响"));
                }
                continue;
            }
            if (!atLeast119 && !versionReported) {
                versionReported = true;
                errors.add(ConchValidator.issue(
                        ValidationCodes.MIN_CRAB_VERSION,
                        "min_crab_version",
                        "使用能力的 manual 说明时 min_crab_version 必须不低于 1.19.0"));
            }
            String raw = action.manual();
            if (raw == null || raw.isBlank()) {
                errors.add(ConchValidator.issue(
                        ValidationCodes.ACTION_MANUAL,
                        path,
                        "manual 不能为空；暂不填写请省略该字段"));
                continue;
            }
            String normalized = raw.replace("\r\n", "\n").replace('\r', '\n');
            if (normalized.length() > MANUAL_MAX_CHARS
                    || normalized.getBytes(StandardCharsets.UTF_8).length > MANUAL_MAX_BYTES) {
                errors.add(ConchValidator.issue(
                        ValidationCodes.ACTION_MANUAL,
                        path,
                        "manual 不能超过 " + MANUAL_MAX_CHARS + " 个字符或 8 KiB"));
                continue;
            }
            if (hasIllegalControlChar(normalized)) {
                errors.add(ConchValidator.issue(
                        ValidationCodes.ACTION_MANUAL,
                        path,
                        "manual 包含非法控制字符"));
            }
        }
    }

    private static boolean hasIllegalControlChar(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c < 0x20 && c != '\n' && c != '\t') || c == 0x7f) {
                return true;
            }
        }
        return false;
    }
}
