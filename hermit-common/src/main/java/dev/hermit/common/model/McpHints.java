package dev.hermit.common.model;

import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonIgnore;

/**
 * {@code destructiveSpecified} 区分「没写 destructive」和「写了 false」；
 * {@code consoleConfirmDeclared} 区分「没写 console_confirm」和「显式写了 console_confirm」（供 1.21.0 版本门槛校验）。
 * 相等性看四个有效布尔值（含 {@code consoleConfirm}），所以显式写默认 false 不会单独变成一条差异。
 * MCP 包没写时的有效破坏性在 {@link Action#effectiveDestructive()}。
 */
public record McpHints(
        boolean expose,
        boolean readOnly,
        boolean destructive,
        boolean destructiveSpecified,
        boolean consoleConfirm,
        @JsonIgnore boolean consoleConfirmDeclared
) {

    public McpHints(boolean expose, boolean readOnly, boolean destructive) {
        this(expose, readOnly, destructive, true, false, false);
    }

    public McpHints(boolean expose, boolean readOnly, boolean destructive, boolean destructiveSpecified) {
        this(expose, readOnly, destructive, destructiveSpecified, false, false);
    }

    public McpHints(
            boolean expose,
            boolean readOnly,
            boolean destructive,
            boolean destructiveSpecified,
            boolean consoleConfirm
    ) {
        this(expose, readOnly, destructive, destructiveSpecified, consoleConfirm, consoleConfirm);
    }

    public static McpHints defaults() {
        return new McpHints(true, false, false, false, false, false);
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof McpHints hints)) {
            return false;
        }
        return expose == hints.expose
                && readOnly == hints.readOnly
                && destructive == hints.destructive
                && consoleConfirm == hints.consoleConfirm;
    }

    @Override
    public int hashCode() {
        return Objects.hash(expose, readOnly, destructive, consoleConfirm);
    }
}
