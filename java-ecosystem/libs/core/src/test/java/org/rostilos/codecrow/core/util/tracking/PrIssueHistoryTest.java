package org.rostilos.codecrow.core.util.tracking;

import org.junit.jupiter.api.Test;
import org.rostilos.codecrow.core.model.codeanalysis.*;
import org.rostilos.codecrow.core.model.project.Project;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.OffsetDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PrIssueHistoryTest {
    private static CodeAnalysisIssue issue(long id, long project, long pr, int version, String reason) {
        var owner = new Project();
        ReflectionTestUtils.setField(owner, "id", project);
        var analysis = new CodeAnalysis();
        analysis.setProject(owner);
        analysis.setPrNumber(pr);
        analysis.setPrVersion(version);
        var issue = new CodeAnalysisIssue();
        ReflectionTestUtils.setField(issue, "id", id);
        issue.setFilePath("src/App.java");
        issue.setLineNumber(11);
        issue.setTitle("Unchecked update");
        issue.setReason(reason);
        analysis.addIssue(issue);
        return issue;
    }

    @Test
    void joinsBothSidesOfATrackedChainRegardlessOfQueryOrderAndHonorsReopen() {
        var first = issue(1, 10, 42, 1, "Initial diagnosis");
        var middle = issue(2, 10, 42, 2, "Changed diagnosis");
        middle.setTrackedFromIssueId(1L);
        var last = issue(3, 10, 42, 4, "Updated diagnosis");
        last.setTrackedFromIssueId(2L);
        var history = List.of(last, first, middle);
        var now = OffsetDateTime.now();
        first.setResolved(true);
        first.setResolvedBy("manual");
        first.setResolvedAt(now.minusDays(1));
        var closed = PrIssueHistory.summarize(history);
        assertThat(closed).singleElement().satisfies(f -> {
            assertThat(f.latest()).isSameAs(last);
            assertThat(f.resolution()).isSameAs(first);
        });
        middle.setManualStatusResolved(false);
        middle.setManualStatusUpdatedAt(now);
        assertThat(PrIssueHistory.summarize(history).get(0).resolved()).isFalse();
        last.setResolved(true);
        last.setResolvedAt(now.plusMinutes(1));
        assertThat(PrIssueHistory.summarize(history).get(0).resolution()).isSameAs(last);
    }

    @Test
    void renamedThenMovedFindingRetainsTheOriginalResolution() {
        String reason = "The total uses the unit price without multiplying by quantity.";
        var first = issue(1, 10, 42, 1, reason);
        first.setResolved(true);
        var renamed = issue(2, 10, 42, 2, reason);
        renamed.setTitle("Wrong total");
        var moved = issue(3, 10, 42, 4, reason);
        moved.setTitle(renamed.getTitle());
        moved.setLineNumber(17);
        var separate = issue(4, 10, 42, 4, reason);
        separate.setTitle("Wrong discount");
        separate.setLineNumber(18);

        var findings = PrIssueHistory.summarize(List.of(moved, first, separate, renamed));
        assertThat(findings).hasSize(2);
        assertThat(findings).filteredOn(PrIssueHistory.Finding::resolved).singleElement().satisfies(f -> {
            assertThat(f.latest()).isSameAs(moved);
            assertThat(f.resolution()).isSameAs(first);
        });
    }

    @Test
    void explicitTrackingWinsWhenAnotherFindingsLineIsReused() {
        String reason = "The request executes without checking workspace ownership.";
        var resolved = issue(1, 10, 42, 1, reason);
        resolved.setResolved(true);
        resolved.setResolvedBy("manual");
        var open = issue(2, 10, 42, 1, reason);
        open.setTitle("Missing deletion check");
        open.setLineNumber(20);
        var moved = issue(3, 10, 42, 2, reason);
        moved.setTitle(open.getTitle());
        moved.setTrackedFromIssueId(open.getId());
        var next = issue(4, 10, 42, 3, reason);
        next.setTitle(open.getTitle());

        for (var rows : List.of(List.of(resolved, open, moved, next), List.of(next, moved, resolved, open))) {
            var findings = PrIssueHistory.summarize(rows);
            assertThat(findings).hasSize(2);
            assertThat(findings).filteredOn(PrIssueHistory.Finding::resolved)
                    .extracting(PrIssueHistory.Finding::latest).containsExactly(resolved);
            assertThat(findings).filteredOn(f -> !f.resolved()).singleElement()
                    .satisfies(f -> assertThat(f.versions()).containsExactly(next, moved, open));
        }
        PrIssueHistory.reconcile(moved.getAnalysis(), List.of(resolved, open));
        assertThat(moved.isResolved()).isFalse();
        assertThat(moved.getManualStatusResolved()).isNull();
    }

    @Test
    void separatesProjectsPrsFilesSidesAndDifferentDefectsAtOneLine() {
        String reason = "The update path does not verify the current workspace.";
        var original = issue(1, 10, 42, 1, reason);
        original.setResolved(true);
        var otherProject = issue(2, 11, 42, 2, reason);
        otherProject.setTrackedFromIssueId(1L);
        var otherPr = issue(3, 10, 43, 2, reason);
        otherPr.setTrackedFromIssueId(1L);
        var base = issue(4, 10, 42, 2, reason);
        base.setAnchorSide(IssueAnchorSide.BASE);
        var otherPath = issue(5, 10, 42, 2, reason);
        otherPath.setFilePath("other/App.java");
        var otherDefect = issue(6, 10, 42, 2, reason + " A second independent defect.");
        var partial = issue(7, 10, 42, 3, "Incomplete finding");
        partial.getAnalysis().setStatus(AnalysisStatus.PARTIAL);
        var history = PrIssueHistory.summarize(List.of(original, otherProject, otherPr, base, otherPath, otherDefect, partial));
        assertThat(history).hasSize(6);
        assertThat(history).filteredOn(PrIssueHistory.Finding::resolved)
                .extracting(PrIssueHistory.Finding::latest).containsExactly(original);
    }

    @Test
    void nearbyUnanchoredTitlesLinkOnlyMatchingObservationsAcrossVersions() {
        var old = issue(1, 10, 42, 1, "Missing   check");
        var latest = issue(2, 10, 42, 2, "missing check");
        old.setLineNumber(10);
        var summaries = PrIssueHistory.summarize(List.of(latest, old));
        assertThat(summaries).singleElement().satisfies(finding -> assertThat(finding.latest()).isSameAs(latest));
        latest.getAnalysis().setPrVersion(1);
        assertThat(PrIssueHistory.summarize(List.of(old, latest))).hasSize(2);
        ReflectionTestUtils.setField(latest, "id", null);
        assertThat(PrIssueHistory.summarize(List.of(old, latest))).hasSize(2);
        latest.getAnalysis().setPrVersion(2);
        latest.setTitle("Different defect");
        assertThat(PrIssueHistory.summarize(List.of(old, latest))).hasSize(2);
        latest.setTitle(old.getTitle());
        latest.setLineNumber(12);
        assertThat(PrIssueHistory.summarize(List.of(old, latest))).hasSize(2);
        latest.setLineNumber(11);
        latest.setLineHash("different source");
        assertThat(PrIssueHistory.summarize(List.of(old, latest))).hasSize(2);
    }

    @Test
    void untitledFindingsAtDifferentLocationsCannotShareAManualResolutionByReasonAlone() {
        String reason = "The update path does not verify the current workspace.";
        var old = issue(1, 10, 42, 1, reason);
        old.setLineNumber(10);
        old.setTitle(null);
        old.setResolved(true);
        old.setResolvedBy("manual");
        old.setResolvedDescription("Accepted for the first call");
        var current = issue(2, 10, 42, 2, reason);
        current.setLineNumber(120);
        current.setTitle("  ");

        PrIssueHistory.reconcile(current.getAnalysis(), List.of(old));

        assertThat(current.isResolved()).isFalse();
        assertThat(current.getManualStatusResolved()).isNull();
        assertThat(current.getResolvedDescription()).isNull();
        assertThat(current.getTrackedFromIssueId()).isNull();
        assertThat(PrIssueHistory.summarize(List.of(current, old))).hasSize(2);
        assertThat(old.isResolved()).isTrue();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "Missing workspace check", "The update path does not verify the current workspace."})
    void untitledHistoryRequiresAMeaningfulLocationOrExplicitTracking(String reason) {
        var old = issue(1, 10, 42, 1, reason);
        old.setTitle(null);
        old.setResolved(true);
        var newest = issue(3, 10, 42, 22, reason);
        newest.setTitle(null);
        assertThat(PrIssueHistory.summarize(List.of(newest, old))).hasSize(1);
        newest.setLineNumber(1);
        old.setLineNumber(1);
        assertThat(PrIssueHistory.summarize(List.of(newest, old))).hasSize(2);
        old.setLineNumber(10);
        newest.setLineNumber(120);
        newest.setTrackedFromIssueId(old.getId());
        PrIssueHistory.reconcile(newest.getAnalysis(), List.of(newest, old));
        assertThat(newest.isResolved()).isTrue();
        assertThat(newest.getTrackedFromIssueId()).isEqualTo(1L);
        assertThat(old.getTrackedFromIssueId()).isNull();
    }
}
