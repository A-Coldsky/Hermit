package dev.hermit.common.validate;

import java.util.List;
import java.util.Map;

import dev.hermit.common.model.Action;
import dev.hermit.common.model.ConchDoc;
import dev.hermit.common.model.McpHints;
import dev.hermit.common.version.SemVer;

/**
 * 1.21.0 规则特性校验：高风险能力的控制台带外强确认 {@code actions.<name>.mcp.console_confirm}。
 *
 * <ul>
 *   <li>同时支持 {@code driver: http} 与 {@code driver: mcp}；</li>
 *   <li>声明了 {@code mcp.console_confirm} 时 {@code min_crab_version} 必须不低于 {@code 1.21.0}；</li>
 *   <li>{@code console_confirm: true} 属于敏感能力内部的更高级别确认：不能与 {@code read_only: true} 或显式 {@code destructive: false} 共存。</li>
 * </ul>
 */
public final class V121Checks {

    public static final SemVer MIN_CRAB_VERSION = SemVer.parse("1.21.0");

    private V121Checks() {
    }

    static void check(ConchDoc doc, List<ValidationIssue> errors) {
        if (doc == null || doc.actions().isEmpty()) {
            return;
        }
        boolean atLeast121 = doc.minCrabVersion().compareTo(MIN_CRAB_VERSION) >= 0;
        boolean versionReported = false;
        for (Map.Entry<String, Action> entry : doc.actions().entrySet()) {
            Action action = entry.getValue();
            if (action == null) {
                continue;
            }
            McpHints mcp = action.mcp();
            if (!mcp.consoleConfirmDeclared() && !mcp.consoleConfirm()) {
                continue;
            }
            if (!atLeast121 && !versionReported) {
                versionReported = true;
                errors.add(ConchValidator.issue(
                        ValidationCodes.MIN_CRAB_VERSION,
                        "min_crab_version",
                        "使用能力的 mcp.console_confirm 时 min_crab_version 必须不低于 1.21.0"));
            }
            if (!mcp.consoleConfirm()) {
                continue;
            }
            String path = "actions." + entry.getKey() + ".mcp.console_confirm";
            if (mcp.readOnly()) {
                errors.add(ConchValidator.issue(
                        ValidationCodes.CONSOLE_CONFIRM,
                        path,
                        "只读能力（mcp.read_only: true）不能设置 mcp.console_confirm: true；该字段仅用于极端高风险的敏感操作"));
            }
            if (mcp.destructiveSpecified() && !mcp.destructive()) {
                errors.add(ConchValidator.issue(
                        ValidationCodes.CONSOLE_CONFIRM,
                        path,
                        "mcp.console_confirm: true 仅用于敏感能力，不能同时设置 mcp.destructive: false"));
            }
        }
    }
}
