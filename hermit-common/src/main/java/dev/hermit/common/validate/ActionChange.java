package dev.hermit.common.validate;

import com.fasterxml.jackson.annotation.JsonInclude;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record ActionChange(
        String name,
        boolean input,
        boolean output,
        boolean steps,
        boolean method,
        boolean mcp,
        Boolean previousConsoleConfirm,
        Boolean consoleConfirm
) {
    public ActionChange(String name, boolean input, boolean output, boolean steps, boolean method, boolean mcp) {
        this(name, input, output, steps, method, mcp, null, null);
    }
}
