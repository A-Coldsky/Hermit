package dev.hermit.common.validate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import dev.hermit.common.model.Action;
import dev.hermit.common.model.ConchDoc;
import dev.hermit.common.model.FlowSteps;
import dev.hermit.common.model.ParamSpec;
import dev.hermit.common.model.Step;
import dev.hermit.common.template.TemplateEngine;
import dev.hermit.common.version.SemVer;

/**
 * 1.18.0 规则特性版本门槛统一检查：
 * <ul>
 *   <li>{@code extract.parse}（XML 解析模式 {@code parse: xml}）；</li>
 *   <li>{@code extract.from} 点路径 / 下标路径（如 {@code response.headers.location}）；</li>
 *   <li>{@code ask.from}（从变量读取 Base64 / Data URI 图形验证码）；</li>
 *   <li>{@code repeat.delay_ms}（轮询间隔）；</li>
 *   <li>{@code retry.on} 包含 {@code 429}；</li>
 *   <li>模板或 {@code extract.filter} 中使用布尔字面量参数（如 {@code default(false)}）；</li>
 *   <li>脚本沙箱 1.18 加解密（{@code hermit.desEncrypt}/{@code desDecrypt}/{@code des3Encrypt}/{@code des3Decrypt}
 *       以及 {@code AES/CBC/NoPadding}、{@code AES/ECB/NoPadding}）。</li>
 * </ul>
 */
public final class V118Checks {

    public static final SemVer MIN_CRAB_VERSION = SemVer.parse("1.18.0");
    public static final Set<String> EXTRACT_PARSE_MODES = Set.of("html", "xml");
    private static final TemplateEngine TEMPLATES = new TemplateEngine();

    private V118Checks() {
    }

    static void version(ConchDoc doc, List<ValidationIssue> errors) {
        if (doc == null || doc.minCrabVersion().compareTo(MIN_CRAB_VERSION) >= 0) {
            return;
        }
        TreeSet<String> used = new TreeSet<>();
        if ("mcp".equals(doc.driver())) {
            if (doc.upstream() != null) {
                scanBoolFilterNode(doc.upstream().headers(), used);
            }
            if (!used.isEmpty()) {
                errors.add(ConchValidator.issue(
                        ValidationCodes.MIN_CRAB_VERSION,
                        "min_crab_version",
                        "使用 " + String.join("、", used) + " 时 min_crab_version 必须不低于 1.18.0"));
            }
            return;
        }
        for (String lib : doc.scripts().values()) {
            if (ScriptCryptoChecks.scanHermit118(lib)) {
                used.add("hermit 1.18 加解密");
            }
        }
        ArrayList<Step> all = new ArrayList<>();
        if (doc.auth() != null) {
            all.addAll(FlowSteps.flat(doc.auth().steps()));
            all.addAll(FlowSteps.flat(doc.auth().exchange()));
            if (doc.auth().aliveCheck() != null) {
                scanBoolFilterNode(doc.auth().aliveCheck().request(), used);
                scanBoolFilterNode(doc.auth().aliveCheck().expectNotRedirect(), used);
            }
        }
        for (Action action : doc.actions().values()) {
            if (action == null) {
                continue;
            }
            all.addAll(FlowSteps.flat(action.steps()));
            for (ParamSpec param : action.input().values()) {
                if (param != null) {
                    scanBoolFilterNode(param.defaultValue(), used);
                }
            }
            scanBoolFilterNode(action.outputTemplate(), used);
        }
        for (Step step : all) {
            if (step == null || step.def() == null) {
                continue;
            }
            switch (step.type()) {
                case "repeat" -> {
                    if (step.def().containsKey("delay_ms")) {
                        used.add("repeat.delay_ms");
                    }
                    scanBoolFilterNode(FlowSteps.own(step), used);
                }
                case "if" -> scanBoolFilterNode(FlowSteps.own(step), used);
                case "request" -> {
                    if (step.def().get("retry") instanceof Map<?, ?> retry
                            && retry.get("on") instanceof List<?> on) {
                        for (Object item : on) {
                            if (item instanceof Number n
                                    && !(item instanceof Double)
                                    && !(item instanceof Float)
                                    && n.longValue() == 429L) {
                                used.add("retry.on 429");
                                break;
                            }
                        }
                    }
                    scanBoolFilterNode(step.def(), used);
                }
                case "extract" -> {
                    scanExtract(step.def(), used);
                    scanBoolFilterNode(step.def(), used);
                }
                case "ask" -> {
                    if (step.def().containsKey("from")) {
                        used.add("ask.from");
                    }
                }
                case "script" -> {
                    if (step.def().get("code") instanceof String code && ScriptCryptoChecks.scanHermit118(code)) {
                        used.add("hermit 1.18 加解密");
                    }
                }
                default -> scanBoolFilterNode(step.def(), used);
            }
        }
        if (!used.isEmpty()) {
            errors.add(ConchValidator.issue(
                    ValidationCodes.MIN_CRAB_VERSION,
                    "min_crab_version",
                    "使用 " + String.join("、", used) + " 时 min_crab_version 必须不低于 1.18.0"));
        }
    }

    static boolean isDotOrBracketPath(String from) {
        return from != null && (from.indexOf('.') >= 0 || from.indexOf('[') >= 0);
    }

    private static void scanExtract(Map<String, Object> variables, Set<String> used) {
        if (variables == null) {
            return;
        }
        for (Object raw : variables.values()) {
            if (!(raw instanceof Map<?, ?> spec)) {
                continue;
            }
            if (spec.containsKey("parse")) {
                used.add("extract.parse");
            }
            if (spec.get("from") instanceof String from && isDotOrBracketPath(from)) {
                used.add("extract.from 路径");
            }
            if (spec.get("filter") instanceof String chain && !chain.isBlank()) {
                try {
                    for (TemplateEngine.FilterUse use : TEMPLATES.filterChainFilters(chain)) {
                        if (use.booleanLiteral()) {
                            used.add("过滤器布尔参数");
                        }
                    }
                } catch (RuntimeException ignored) {
                }
            }
            if (spec.get("each") instanceof Map<?, ?> each) {
                java.util.LinkedHashMap<String, Object> nested = new java.util.LinkedHashMap<>();
                each.forEach((k, v) -> nested.put(String.valueOf(k), v));
                scanExtract(nested, used);
            }
        }
    }

    private static void scanBoolFilterNode(Object node, Set<String> used) {
        if (node instanceof String text) {
            if (!text.contains("{{")) {
                return;
            }
            try {
                for (TemplateEngine.FilterUse use : TEMPLATES.templateFilters(text)) {
                    if (use.booleanLiteral()) {
                        used.add("过滤器布尔参数");
                    }
                }
            } catch (RuntimeException ignored) {
            }
            return;
        }
        if (node instanceof Map<?, ?> map) {
            for (Object value : map.values()) {
                scanBoolFilterNode(value, used);
            }
            return;
        }
        if (node instanceof List<?> list) {
            for (Object item : list) {
                scanBoolFilterNode(item, used);
            }
        }
    }
}
