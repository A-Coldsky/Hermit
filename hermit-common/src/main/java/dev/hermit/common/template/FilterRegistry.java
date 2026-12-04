package dev.hermit.common.template;

import java.time.Clock;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public final class FilterRegistry {

    /** 内置过滤器名称与期望参数个数，供校验器与运行期共享单一事实来源。 */
    public static final Map<String, Integer> DEFAULT_ARITY = Map.of(
            "md5", 0,
            "sha256", 0,
            "base64", 0,
            "urlencode", 0,
            "trim", 0,
            "xml_escape", 0,
            "default", 1,
            "date", 1,
            "rsa", 1);

    public static final Set<String> DEFAULT_NAMES = DEFAULT_ARITY.keySet();

    private final Map<String, Filter> filters = new LinkedHashMap<>();

    public static FilterRegistry defaults() {
        return defaults(Clock.systemDefaultZone());
    }

    public static FilterRegistry defaults(Clock clock) {
        Objects.requireNonNull(clock, "clock");
        FilterRegistry registry = new FilterRegistry();
        registry.register("md5", BuiltinFilters.hash("md5", "MD5"));
        registry.register("sha256", BuiltinFilters.hash("sha256", "SHA-256"));
        registry.register("base64", BuiltinFilters.base64());
        registry.register("urlencode", BuiltinFilters.urlencode());
        registry.register("trim", BuiltinFilters.trim());
        registry.register("xml_escape", BuiltinFilters.xmlEscape());
        registry.register("default", BuiltinFilters.defaultValue());
        registry.register("date", BuiltinFilters.date(clock));
        registry.register("rsa", BuiltinFilters.rsa());
        return registry;
    }

    public FilterRegistry register(String name, Filter filter) {
        filters.put(Objects.requireNonNull(name, "name"), Objects.requireNonNull(filter, "filter"));
        return this;
    }

    public Filter get(String name) {
        return filters.get(name);
    }

    public Set<String> names() {
        return Collections.unmodifiableSet(filters.keySet());
    }

    public static int expectedArgs(String name) {
        Integer arity = name == null ? null : DEFAULT_ARITY.get(name);
        return arity == null ? -1 : arity;
    }
}
