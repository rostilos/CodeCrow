package org.rostilos.codecrow.core.model.codeanalysis;

import java.util.EnumMap;
import java.util.List;

/** Counts from rows grouped by resolution, severity and category. No finding bodies are needed. */
public final class IssueCounts {
    private final EnumMap<IssueSeverity, Integer> severities = new EnumMap<>(IssueSeverity.class);
    private final EnumMap<IssueCategory, Integer> categories = new EnumMap<>(IssueCategory.class);
    private int open;
    private int resolved;

    public static IssueCounts fromGroups(List<Object[]> groups) {
        var counts = new IssueCounts();
        for (var row : groups) {
            counts.add((Boolean) row[0], (IssueSeverity) row[1], (IssueCategory) row[2],
                    Math.toIntExact(((Number) row[3]).longValue()));
        }
        return counts;
    }

    public void add(boolean isResolved, IssueSeverity severity, IssueCategory category, int count) {
        if (isResolved) {
            resolved += count;
            return;
        }
        open += count;
        if (severity != null) severities.merge(severity, count, Integer::sum);
        if (category != null) categories.merge(category, count, Integer::sum);
    }

    public int open() { return open; }
    public int resolved() { return resolved; }

    public int bySeverity(IssueSeverity severity) {
        if (severity == null) return open;
        return severity == IssueSeverity.RESOLVED ? resolved : severities.getOrDefault(severity, 0);
    }

    public int byCategory(IssueCategory category) {
        return category == null ? open : categories.getOrDefault(category, 0);
    }
}
