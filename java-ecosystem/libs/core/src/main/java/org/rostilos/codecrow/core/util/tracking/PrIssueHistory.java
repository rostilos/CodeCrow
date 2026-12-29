package org.rostilos.codecrow.core.util.tracking;

import org.rostilos.codecrow.core.model.codeanalysis.AnalysisStatus;
import org.rostilos.codecrow.core.model.codeanalysis.CodeAnalysis;
import org.rostilos.codecrow.core.model.codeanalysis.CodeAnalysisIssue;

import java.time.OffsetDateTime;
import java.util.*;

/** One effective finding per lineage, with the latest location and the authoritative decision. */
public final class PrIssueHistory {
    private PrIssueHistory() {}

    private static final Comparator<CodeAnalysisIssue> NEWEST = Comparator
            .comparing((CodeAnalysisIssue i) -> i.getAnalysis() == null ? null : i.getAnalysis().getPrVersion(),
                    Comparator.nullsFirst(Integer::compareTo))
            .thenComparing(CodeAnalysisIssue::getId, Comparator.nullsFirst(Long::compareTo))
            .reversed();

    public record Finding(CodeAnalysisIssue latest, CodeAnalysisIssue resolution,
                          CodeAnalysisIssue decision, List<CodeAnalysisIssue> versions) {
        public boolean resolved() { return resolution != null; }

        public static Finding from(List<CodeAnalysisIssue> issues) {
            var versions = issues.stream().sorted(NEWEST).toList();
            var decision = versions.stream().filter(i -> manualStatus(i) != null)
                    .max(Comparator.comparing(PrIssueHistory::decisionTime)).orElse(null);
            // A reopen cancels older closures, but a later verified fix can close the issue again.
            var resolution = decision != null && Boolean.TRUE.equals(manualStatus(decision)) ? decision
                    : versions.stream().filter(CodeAnalysisIssue::isResolved)
                    .filter(i -> decision == null || i.getResolvedAt() != null
                            && i.getResolvedAt().isAfter(decisionTime(decision)))
                    .findFirst().orElse(null);
            return new Finding(versions.get(0), resolution, decision, versions);
        }

        public void applyTo(CodeAnalysisIssue issue) {
            if (decision != null) {
                issue.setManualStatusResolved(manualStatus(decision));
                issue.setManualStatusUpdatedAt(decisionTime(decision));
            }
            issue.setResolved(resolved());
            issue.setResolvedDescription(resolved() ? resolution.getResolvedDescription() : null);
            issue.setResolvedBy(resolved() ? resolution.getResolvedBy() : null);
            issue.setResolvedAt(resolved() ? resolution.getResolvedAt() : null);
            issue.setResolvedByPr(resolved() ? resolution.getResolvedByPr() : null);
            issue.setResolvedCommitHash(resolved() ? resolution.getResolvedCommitHash() : null);
            issue.setResolvedAnalysisId(resolved() ? resolution.getResolvedAnalysisId() : null);
        }
    }

    public static List<Finding> summarize(Collection<CodeAnalysisIssue> history) {
        var accepted = history.stream()
                .filter(i -> i.getAnalysis() == null || i.getAnalysis().getStatus() != AnalysisStatus.PARTIAL)
                .sorted(NEWEST.reversed())
                .toList();
        // Lock in explicit tracking first. Text and line aliases cannot join findings that coexisted.
        var chains = AnchoredIssueIdentity.groupByIdentity(accepted, PrIssueHistory::trackingKeys);
        return AnchoredIssueIdentity.link(chains, PrIssueHistory::keys, true)
                .stream().map(Finding::from).toList();
    }

    /** Apply history to the new review only. Earlier reports remain addressable by their original IDs. */
    public static void reconcile(CodeAnalysis current, Collection<CodeAnalysisIssue> history) {
        if (current.getStatus() == AnalysisStatus.PARTIAL) return;
        // Hibernate can flush the current rows before the history lookup.
        var rows = new LinkedHashSet<>(history);
        rows.addAll(current.getIssues());
        for (var finding : summarize(rows)) {
            var previous = finding.versions().stream().filter(i -> i.getAnalysis() != current).findFirst().orElse(null);
            for (var issue : finding.versions()) {
                if (issue.getAnalysis() != current) continue;
                if (previous != null) {
                    if (issue.getTrackedFromIssueId() == null) issue.setTrackedFromIssueId(previous.getId());
                    if (Objects.equals(issue.getTrackedFromIssueId(), previous.getId())) {
                        IssueTracker.track(List.of(issue), List.of(previous)).getMatchedPairs()
                                .forEach(pair -> issue.setTrackingConfidence(pair.confidence()));
                    }
                }
                finding.applyTo(issue);
            }
        }
    }

    private static String scope(CodeAnalysisIssue issue) {
        CodeAnalysis analysis = issue.getAnalysis();
        Long project = analysis == null || analysis.getProject() == null ? null : analysis.getProject().getId();
        Long pr = analysis == null ? null : analysis.getPrNumber();
        return project + ":" + pr + ":" + issue.getAnchorSide() + ":";
    }

    private static List<String> trackingKeys(CodeAnalysisIssue issue) {
        String prefix = scope(issue);
        List<String> keys = new ArrayList<>(2);
        if (issue.getId() != null) keys.add(prefix + "id:" + issue.getId());
        if (issue.getTrackedFromIssueId() != null) keys.add(prefix + "id:" + issue.getTrackedFromIssueId());
        return keys;
    }

    private static List<String> keys(CodeAnalysisIssue issue) {
        String prefix = scope(issue);
        List<String> keys = new ArrayList<>();
        String path = AnchoredIssueIdentity.normalizeRepositoryPath(issue.getFilePath());
        if (path == null) return keys;
        String fingerprint = issue.getContentFingerprint() != null
                ? issue.getContentFingerprint() : issue.getIssueFingerprint();
        String anchor = AnchoredIssueIdentity.forFingerprint(issue, fingerprint);
        if (anchor != null) keys.add(prefix + "anchor:" + path + "\0" + anchor);
        for (String key : AnchoredIssueIdentity.narratives(issue)) keys.add(prefix + "text:" + key);
        if ((issue.getLineHash() == null || issue.getLineHash().isBlank())
                && (issue.getCodeSnippet() == null || issue.getCodeSnippet().isBlank())) {
            String reason = AnchoredIssueIdentity.normalizeNarrative(issue.getReason());
            String title = AnchoredIssueIdentity.normalizeNarrative(issue.getTitle());
            int line = issue.getLineNumber() == null ? 0 : issue.getLineNumber();
            // Legacy PRs tracked detailed untitled findings across moves and short findings by line bucket.
            if (title.isEmpty() && reason.length() >= AnchoredIssueIdentity.DETAILED_REASON_LENGTH) {
                keys.add(prefix + "untitled:" + path + "\0" + reason);
            } else if (reason.length() < AnchoredIssueIdentity.DETAILED_REASON_LENGTH
                    && !reason.isBlank() && !reason.equals("no reason provided")
                    && (title.isEmpty() || line > 1)) {
                keys.add(prefix + "legacy:" + path + "\0" + line / 3 + ":" + issue.getSeverity()
                        + ":" + title + "\0" + reason);
            }
        }
        return keys;
    }

    public static Boolean manualStatus(CodeAnalysisIssue issue) {
        if (issue.getManualStatusResolved() != null) return issue.getManualStatusResolved();
        return issue.isResolved() && "manual".equals(issue.getResolvedBy()) ? Boolean.TRUE : null;
    }

    private static OffsetDateTime decisionTime(CodeAnalysisIssue issue) {
        if (issue.getManualStatusUpdatedAt() != null) return issue.getManualStatusUpdatedAt();
        if (issue.getResolvedAt() != null) return issue.getResolvedAt();
        return issue.getCreatedAt() != null ? issue.getCreatedAt() : OffsetDateTime.MIN;
    }
}
