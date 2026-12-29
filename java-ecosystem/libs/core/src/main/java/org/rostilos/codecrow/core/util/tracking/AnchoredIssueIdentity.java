package org.rostilos.codecrow.core.util.tracking;

import org.rostilos.codecrow.core.model.codeanalysis.CodeAnalysisIssue;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.function.Function;

/**
 * Builds exact, deterministic identities for findings backed by source evidence.
 * <p>
 * A model-generated fingerprint is not sufficient by itself: fingerprints created
 * without source content use a {@code no_hash} placeholder and can collide across
 * unrelated findings. This utility therefore requires either an actual line hash or
 * an exact code snippet before an identity is mergeable.
 */
public final class AnchoredIssueIdentity {

    static final int DETAILED_REASON_LENGTH = 40;

    private AnchoredIssueIdentity() {
        // Utility class.
    }

    /**
     * Bind an existing finding fingerprint to its concrete source anchor.
     *
     * @return a deterministic identity, or {@code null} when no reliable anchor exists
     */
    public static String forFingerprint(
            ReconcilableIssue issue,
            String fingerprint
    ) {
        if (issue == null || fingerprint == null || fingerprint.isBlank()) {
            return null;
        }

        if (issue.getAnchorSide() == org.rostilos.codecrow.core.model.codeanalysis.IssueAnchorSide.BASE) {
            fingerprint = "BASE:" + fingerprint;
        }
        String lineHash = issue.getLineHash();
        if (lineHash != null && !lineHash.isBlank()) {
            return fingerprint + ":line-hash:" + lineHash;
        }

        String snippet = issue.getCodeSnippet();
        if (snippet == null || snippet.isBlank()) {
            return null;
        }

        String normalizedSnippet = normalizeLineEndings(snippet);
        String scope = issue.getIssueScope() != null
                ? issue.getIssueScope().name()
                : "UNKNOWN";
        Integer line = issue.getLineNumber();
        return fingerprint + ":snippet:" + scope + ":"
                + (line != null ? line : 0) + ":" + normalizedSnippet;
    }

    /**
     * Compute the value persisted in {@code BranchIssue.contentFingerprint}.
     * <p>
     * The branch table has a branch-wide unique index on that column. Hashing the
     * full repository-relative path into the stored identity prevents identical
     * source lines and titles in different files from colliding. Recomputing the
     * category-agnostic fingerprint from source fields also makes this method work
     * for both historical rows and rows already carrying the branch storage value.
     *
     * @return a 64-character SHA-256 identity, or {@code null} for unanchored issues
     */
    public static String forBranchStorage(ReconcilableIssue issue) {
        if (issue == null) {
            return null;
        }
        String path = normalizeRepositoryPath(issue.getFilePath());
        if (path == null) {
            return null;
        }

        String contentFingerprint = IssueFingerprint.computeContentFingerprint(
                issue.getLineHash(),
                issue.getTitle()
        );
        String anchored = forFingerprint(issue, contentFingerprint);
        if (anchored == null) {
            return null;
        }
        return sha256Hex(path + "\0" + anchored);
    }

    /** A detailed explanation can survive either a move or a title change. */
    public static List<String> narratives(ReconcilableIssue issue) {
        String path = normalizeRepositoryPath(issue.getFilePath());
        String reason = normalizeNarrative(rootReason(issue.getReason()));
        if (path == null || reason.isBlank() || reason.equals("no reason provided")) return List.of();
        String title = normalizeNarrative(issue.getTitle());
        String prefix = path + "\0" + issue.getAnchorSide() + "\0" + reason + "\0";
        Integer line = issue.getLine();
        Integer original = issue.getLineNumber();
        if (line == null || line == 0) line = original;
        if (reason.length() < DETAILED_REASON_LENGTH) {
            if (title.isEmpty() || line == null || line <= 1) return List.of();
            return List.of(prefix + "short:" + line + ":" + title);
        }
        List<String> keys = new ArrayList<>(3);
        if (!title.isBlank()) keys.add(prefix + "title:" + title);
        if (line != null && line > 1) keys.add(prefix + "line:" + line);
        if (original != null && original > 1 && !original.equals(line)) keys.add(prefix + "line:" + original);
        return keys;
    }

    // An intermediate iteration can link two otherwise disjoint sets of aliases.
    private static final class Group {
        final List<CodeAnalysisIssue> versions = new ArrayList<>();
        final Set<String> keys = new HashSet<>();
        final Set<Integer> reviews = new HashSet<>();
    }

    public static List<List<CodeAnalysisIssue>> groupByIdentity(
            Collection<CodeAnalysisIssue> issues, Function<CodeAnalysisIssue, List<String>> identities) {
        return link(issues.stream().map(List::of).toList(), identities, false);
    }

    static List<List<CodeAnalysisIssue>> link(List<List<CodeAnalysisIssue>> chains,
            Function<CodeAnalysisIssue, List<String>> identities, boolean distinctReviews) {
        Map<String, Group> index = new HashMap<>();
        Set<Group> groups = new LinkedHashSet<>();
        Set<String> ambiguous = new HashSet<>();
        for (var chain : chains) {
            Group group = null;
            var reviews = new HashSet<Integer>();
            var keys = new LinkedHashSet<String>();
            for (var issue : chain) {
                keys.addAll(identities.apply(issue));
                // Only legacy untitled, unsaved observations can be duplicates within one review.
                if (distinctReviews && (issue.getId() != null || issue.getTitle() != null && !issue.getTitle().isBlank())
                        && issue.getAnalysis() != null
                        && issue.getAnalysis().getPrVersion() != null) {
                    reviews.add(issue.getAnalysis().getPrVersion());
                }
            }
            for (String key : keys) {
                var other = index.get(key);
                if (other == null || other == group || ambiguous.contains(key)) continue;
                if (!Collections.disjoint(reviews, other.reviews)
                        || group != null && !Collections.disjoint(group.reviews, other.reviews)) {
                    ambiguous.add(key);
                    continue;
                }
                if (group == null) {
                    group = other;
                    continue;
                }
                groups.remove(other);
                group.versions.addAll(other.versions);
                group.reviews.addAll(other.reviews);
                group.keys.addAll(other.keys);
                for (String alias : other.keys) index.put(alias, group);
            }
            if (group == null) group = new Group();
            group.versions.addAll(chain);
            group.reviews.addAll(reviews);
            groups.add(group);
            group.keys.addAll(keys);
            for (String key : keys) index.put(key, group);
        }
        return groups.stream().map(g -> g.versions).toList();
    }

    static String normalizeNarrative(String value) {
        if (value == null) {
            return "";
        }
        return value.strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    public static String rootReason(String reason) {
        if (reason == null || reason.isBlank()) {
            return "";
        }
        return Arrays.stream(reason.split("\\R"))
                .filter(line -> !line.strip().toLowerCase(Locale.ROOT).startsWith("also affects:"))
                .reduce((left, right) -> left + "\n" + right)
                .orElse("")
                .strip();
    }

    static String normalizeRepositoryPath(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String normalized = value.trim().replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        return normalized.isBlank() ? null : normalized;
    }

    private static String normalizeLineEndings(String value) {
        return value.replace("\r\n", "\n").replace('\r', '\n');
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(64);
            for (byte item : hash) {
                result.append(String.format("%02x", item & 0xff));
            }
            return result.toString();
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 not available", exception);
        }
    }
}
