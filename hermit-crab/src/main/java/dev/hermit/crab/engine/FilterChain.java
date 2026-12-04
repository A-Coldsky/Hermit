package dev.hermit.crab.engine;

import java.util.Map;

import dev.hermit.common.template.FilterRegistry;
import dev.hermit.common.template.TemplateEngine;

/**
 * 过滤器链只作用于已经取出的值，不把该值再拼进模板。
 * 解析与求值统一委托给 {@link TemplateEngine#applyFilterChain}，与模板内过滤器保持完全一致
 * （含引号下标、惰性 {@code default} 与布尔字面量参数）。
 */
final class FilterChain {

    private FilterChain() {
    }

    static Object apply(
            FilterRegistry registry,
            TemplateEngine templates,
            String chain,
            Object value,
            Map<String, Object> vars
    ) {
        if (chain == null || chain.isBlank()) {
            return value;
        }
        TemplateEngine engine = registry != null ? new TemplateEngine(registry) : templates;
        return engine.applyFilterChain(value, chain, vars);
    }
}
