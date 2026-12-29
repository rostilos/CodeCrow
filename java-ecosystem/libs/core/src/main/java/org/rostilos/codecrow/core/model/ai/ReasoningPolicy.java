package org.rostilos.codecrow.core.model.ai;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Reasoning preferences are effort hints. They never set token limits. */
public final class ReasoningPolicy {
    private ReasoningPolicy() {}

    public static final List<String> LEVELS = List.of("none", "minimal", "low", "medium", "high", "xhigh", "max");
    public static final Map<String, String> TASKS = Map.ofEntries(
            Map.entry("planning", "low"), Map.entry("exploration", "medium"),
            Map.entry("synthesis", "low"), Map.entry("verification", "xhigh"),
            Map.entry("cross_file", "low"), Map.entry("reconciliation", "high"),
            Map.entry("aggregation", "low"), Map.entry("final_verification", "medium"),
            Map.entry("branch", "low"), Map.entry("repair", "none"),
            Map.entry("command", "low"), Map.entry("qa", "medium"));

    public record Profile(String source, List<String> levels, Map<String, String> defaults) {}

    public static boolean valid(Map<String, String> settings) {
        return settings != null && settings.entrySet().stream().allMatch(e ->
                ("all".equals(e.getKey()) || TASKS.containsKey(e.getKey())) && e.getValue() != null
                        && ("auto".equals(e.getValue()) || LEVELS.contains(e.getValue())));
    }

    public static String modelName(String id) {
        String name = id == null ? "" : id.toLowerCase(Locale.ROOT);
        return name.substring(name.lastIndexOf('/') + 1).split(":", 2)[0];
    }

    // Only use family rules where the provider has a named effort control.
    public static List<String> familyLevels(AIProviderKey provider, String model) {
        String id = modelName(model);
        return switch (provider) {
            case OPENAI -> {
                if (id.startsWith("gpt-6")) yield List.of("low","medium","high","xhigh","max");
                if (id.contains("chat") || id.contains("search") || id.startsWith("o1-preview") || id.startsWith("o1-mini"))
                    yield List.of();
                if (id.startsWith("gpt-5-pro") || id.startsWith("o3-pro")) yield List.of("high");
                if (id.startsWith("gpt-5.") && id.contains("-pro")) yield List.of("medium","high","xhigh");
                if (id.startsWith("gpt-5.1") && !id.contains("codex")) yield List.of("none","low","medium","high");
                if (id.startsWith("gpt-5.") && !id.contains("codex")) yield List.of("none","low","medium","high","xhigh");
                if (id.startsWith("gpt-5") && !id.contains("codex")) yield List.of("minimal","low","medium","high");
                if (id.startsWith("gpt-5") || id.startsWith("o3") || id.startsWith("o4-mini") || id.equals("o1") || id.startsWith("o1-2"))
                    yield List.of("low","medium","high");
                yield List.of();
            }
            case GOOGLE, GOOGLE_VERTEX -> {
                if (id.startsWith("gemini-3-pro")) yield List.of("low","high");
                if (id.startsWith("gemini-3") && id.contains("flash")) yield List.of("minimal","low","medium","high");
                if (id.startsWith("gemini-3.1-pro") || id.startsWith("gemini-4-carbon")) yield List.of("low","medium","high");
                if (id.startsWith("gemini-4-neon")) yield List.of("low","medium","high","xhigh");
                yield List.of();
            }
            case ANTHROPIC -> {
                if (id.startsWith("claude-opus-4-5")) yield List.of("low","medium","high");
                if (id.startsWith("claude-opus-4-6") || id.startsWith("claude-sonnet-4-6")) yield List.of("low","medium","high","max");
                if (id.startsWith("claude-opus-4-7") || id.startsWith("claude-opus-5") || id.startsWith("claude-sonnet-5"))
                    yield List.of("low","medium","high","xhigh","max");
                yield List.of();
            }
            case OPENROUTER -> List.of("none","low","medium","high");
            case OPENAI_COMPATIBLE -> List.of();
        };
    }

    public static Profile profile(AIProviderKey provider, String model, List<String> synced) {
        if (provider == AIProviderKey.OPENAI_COMPATIBLE) return new Profile("manual", LEVELS, Map.of());
        List<String> levels = synced == null ? familyLevels(provider, model) : LEVELS.stream().filter(synced::contains).toList();
        if (levels.isEmpty()) return new Profile("provider", List.of(), Map.of());
        Map<String, String> defaults = new LinkedHashMap<>();
        TASKS.forEach((task, level) -> defaults.put(task, supported(level, levels)));
        if (provider == AIProviderKey.OPENROUTER && modelName(model).startsWith("deepseek-v4.1-flash"))
            defaults.put("synthesis", supported("none", levels));
        return new Profile(synced == null ? "family" : "catalog", levels, defaults);
    }

    private static String supported(String level, List<String> available) {
        if (available.contains(level)) return level;
        int desired = LEVELS.indexOf(level);
        return available.stream().min(java.util.Comparator.comparingInt(v ->
                Math.abs(LEVELS.indexOf(v) - desired))).orElseThrow();
    }

    @SafeVarargs
    public static Map<String, String> resolve(Profile profile, Map<String, String>... scopes) {
        Map<String, String> result = new java.util.TreeMap<>(profile.defaults());
        if (profile.levels().isEmpty()) return result;
        for (var scope : scopes) {
            if (scope == null || scope.isEmpty() || !valid(scope)) continue;
            for (String task : TASKS.keySet()) {
                String level = scope.getOrDefault(task, scope.get("all"));
                if (level == null) continue;
                if ("auto".equals(level)) {
                    if (profile.defaults().containsKey(task)) result.put(task, profile.defaults().get(task));
                    else result.remove(task);
                } else {
                    result.put(task, supported(level, profile.levels()));
                }
            }
        }
        return result;
    }
}
