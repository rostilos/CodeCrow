package org.rostilos.codecrow.core.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.rostilos.codecrow.core.model.codeanalysis.CodeAnalysisIssue;
import org.rostilos.codecrow.core.model.codeanalysis.IssueCategory;
import org.rostilos.codecrow.core.model.codeanalysis.IssueSeverity;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.*;

@DisplayName("IssueDeduplicationService")
class IssueDeduplicationServiceTest {

    private IssueDeduplicationService service;

    @BeforeEach
    void setUp() {
        service = new IssueDeduplicationService();
    }

    // ── Helper ───────────────────────────────────────────────────────────

    private CodeAnalysisIssue createIssue(
            String filePath, int line, IssueCategory category,
            IssueSeverity severity, String title, String diff
    ) {
        CodeAnalysisIssue issue = new CodeAnalysisIssue();
        issue.setFilePath(filePath);
        issue.setLineNumber(line);
        issue.setIssueCategory(category);
        issue.setSeverity(severity);
        issue.setTitle(title);
        issue.setReason("Test reason for " + title);
        issue.setSuggestedFixDiff(diff);
        issue.setSuggestedFixDescription("Fix for " + title);
        // Fingerprint is normally computed by CodeAnalysisService; set manually for tests
        issue.setIssueFingerprint(category.name() + ":" + line + ":" + title.toLowerCase().hashCode());
        return issue;
    }

    private CodeAnalysisIssue createIssue(String filePath, int line, IssueCategory category, IssueSeverity severity, String title) {
        return createIssue(filePath, line, category, severity, title, "--- a/" + filePath + "\n+++ b/" + filePath + "\n- old\n+ new");
    }

    @Test
    void blankTitlesCannotJoinDifferentLocationsThroughADetailedReason() {
        var first = createIssue("A.java", 10, IssueCategory.BUG_RISK, IssueSeverity.HIGH, "old");
        var second = createIssue("A.java", 53, IssueCategory.BUG_RISK, IssueSeverity.HIGH, "new");
        first.setTitle(null);
        second.setTitle("  ");
        first.setReason("A detailed explanation repeated in two independent code paths.");
        second.setReason(first.getReason());
        assertThat(service.deduplicateAtIngestion(List.of(first, second))).containsExactly(first, second);
        second.setLineNumber(10);
        assertThat(service.deduplicateAtIngestion(List.of(first, second))).hasSize(1);
    }

    // ── Edge cases ───────────────────────────────────────────────────────

    @Nested
    @DisplayName("Edge cases")
    class EdgeCases {

        @Test
        @DisplayName("should handle null input")
        void shouldHandleNull() {
            List<CodeAnalysisIssue> result = service.deduplicateAtIngestion(null);
            assertThat(result).isEmpty();
        }

        @Test
        @DisplayName("should handle empty list")
        void shouldHandleEmpty() {
            List<CodeAnalysisIssue> result = service.deduplicateAtIngestion(new ArrayList<>());
            assertThat(result).isEmpty();
        }

        @Test
        @DisplayName("should handle single issue")
        void shouldHandleSingle() {
            List<CodeAnalysisIssue> input = List.of(
                    createIssue("App.java", 10, IssueCategory.BUG_RISK, IssueSeverity.HIGH, "Null check")
            );
            List<CodeAnalysisIssue> result = service.deduplicateAtIngestion(new ArrayList<>(input));
            assertThat(result).hasSize(1);
        }

        @Test
        @DisplayName("should pass through distinct issues unchanged")
        void shouldPassThroughDistinct() {
            List<CodeAnalysisIssue> input = new ArrayList<>(List.of(
                    createIssue("App.java", 10, IssueCategory.BUG_RISK, IssueSeverity.HIGH, "Null check"),
                    createIssue("App.java", 50, IssueCategory.SECURITY, IssueSeverity.MEDIUM, "SQL injection"),
                    createIssue("Utils.java", 20, IssueCategory.CODE_QUALITY, IssueSeverity.LOW, "Long method")
            ));
            List<CodeAnalysisIssue> result = service.deduplicateAtIngestion(input);
            assertThat(result).hasSize(3);
        }
    }

    // ── Location is not an issue identity ────────────────────────────────

    @Nested
    @DisplayName("Location preservation")
    class LocationPreservation {

        @Test
        @DisplayName("should keep distinct issues at the same file, line, and category")
        void shouldKeepDistinctIssuesAtSameLocation() {
            List<CodeAnalysisIssue> input = new ArrayList<>(List.of(
                    createIssue("App.java", 10, IssueCategory.BUG_RISK, IssueSeverity.MEDIUM, "Null check v1"),
                    createIssue("App.java", 10, IssueCategory.BUG_RISK, IssueSeverity.HIGH, "Null check v2")
            ));
            List<CodeAnalysisIssue> result = service.deduplicateAtIngestion(input);

            assertThat(result).hasSize(2);
        }

        @Test
        @DisplayName("should keep issues at different lines")
        void shouldKeepDifferentLines() {
            List<CodeAnalysisIssue> input = new ArrayList<>(List.of(
                    createIssue("App.java", 10, IssueCategory.BUG_RISK, IssueSeverity.HIGH, "Issue A"),
                    createIssue("App.java", 20, IssueCategory.BUG_RISK, IssueSeverity.HIGH, "Issue B")
            ));
            List<CodeAnalysisIssue> result = service.deduplicateAtIngestion(input);
            assertThat(result).hasSize(2);
        }

        @Test
        @DisplayName("should keep issues in different categories at same line")
        void shouldKeepDifferentCategories() {
            List<CodeAnalysisIssue> input = new ArrayList<>(List.of(
                    createIssue("App.java", 10, IssueCategory.BUG_RISK, IssueSeverity.HIGH, "Bug"),
                    createIssue("App.java", 10, IssueCategory.SECURITY, IssueSeverity.HIGH, "Security")
            ));
            List<CodeAnalysisIssue> result = service.deduplicateAtIngestion(input);
            assertThat(result).hasSize(2);
        }

        @Test
        @DisplayName("should keep best representation after exact fingerprint match")
        void shouldKeepBestRepresentationForExactIdentity() {
            CodeAnalysisIssue noDiff = createIssue("App.java", 10, IssueCategory.BUG_RISK, IssueSeverity.HIGH, "A", "No suggested fix provided");
            CodeAnalysisIssue withDiff = createIssue("App.java", 10, IssueCategory.BUG_RISK, IssueSeverity.MEDIUM, "B",
                    "--- a/App.java\n+++ b/App.java\n@@ -10,3 +10,3 @@\n- bad\n+ good");
            noDiff.setIssueFingerprint("same-exact-identity");
            withDiff.setIssueFingerprint("same-exact-identity");
            noDiff.setLineHash("same-anchored-line");
            withDiff.setLineHash("same-anchored-line");

            List<CodeAnalysisIssue> result = service.deduplicateAtIngestion(new ArrayList<>(List.of(noDiff, withDiff)));

            assertThat(result).hasSize(1);
            // HIGH severity wins but should adopt the diff from the MEDIUM one
            assertThat(result.get(0).getSeverity()).isEqualTo(IssueSeverity.HIGH);
            assertThat(result.get(0).getSuggestedFixDiff()).contains("--- a/App.java");
        }
    }

    // ── FILE scope is not a wildcard ─────────────────────────────────────

    @Nested
    @DisplayName("FILE-scope preservation")
    class FileScopePreservation {

        @Test
        @DisplayName("should retain distinct FILE and line findings when FILE appears first")
        void shouldRetainDistinctIssuesWhenFileScopeFirst() {
            List<CodeAnalysisIssue> input = new ArrayList<>(List.of(
                    createIssue("App.java", 0, IssueCategory.CODE_QUALITY, IssueSeverity.MEDIUM, "Whole file issue"),
                    createIssue("App.java", 42, IssueCategory.CODE_QUALITY, IssueSeverity.LOW, "Specific line issue")
            ));
            List<CodeAnalysisIssue> result = service.deduplicateAtIngestion(input);

            assertThat(result).hasSize(2);
        }

        @Test
        @DisplayName("should retain distinct line and FILE findings when line appears first")
        void shouldRetainDistinctIssuesWhenLineScopeFirst() {
            List<CodeAnalysisIssue> input = new ArrayList<>(List.of(
                    createIssue("App.java", 42, IssueCategory.CODE_QUALITY, IssueSeverity.MEDIUM, "Specific line issue"),
                    createIssue("App.java", 1, IssueCategory.CODE_QUALITY, IssueSeverity.LOW, "Whole file issue")
            ));
            List<CodeAnalysisIssue> result = service.deduplicateAtIngestion(input);

            assertThat(result).hasSize(2);
        }

        @Test
        @DisplayName("should not absorb issues of different categories")
        void shouldNotAbsorbDifferentCategories() {
            List<CodeAnalysisIssue> input = new ArrayList<>(List.of(
                    createIssue("App.java", 0, IssueCategory.CODE_QUALITY, IssueSeverity.MEDIUM, "Quality"),
                    createIssue("App.java", 42, IssueCategory.SECURITY, IssueSeverity.HIGH, "Security")
            ));
            List<CodeAnalysisIssue> result = service.deduplicateAtIngestion(input);
            assertThat(result).hasSize(2);
        }

    }

    // ── Tier 3: Fingerprint-based ────────────────────────────────────────

    @Nested
    @DisplayName("Tier 3: Fingerprint-based dedup")
    class FingerprintDedup {

        @Test
        @DisplayName("should merge issues with same fingerprint at different lines")
        void shouldMergeSameFingerprint() {
            CodeAnalysisIssue issue1 = createIssue("App.java", 10, IssueCategory.BUG_RISK, IssueSeverity.HIGH, "NPE risk");
            CodeAnalysisIssue issue2 = createIssue("App.java", 15, IssueCategory.BUG_RISK, IssueSeverity.MEDIUM, "NPE risk 2");
            // Force same fingerprint
            String sharedFp = "shared_fingerprint_abc123";
            issue1.setIssueFingerprint(sharedFp);
            issue2.setIssueFingerprint(sharedFp);
            issue1.setLineHash("same-anchored-line");
            issue2.setLineHash("same-anchored-line");

            List<CodeAnalysisIssue> result = service.deduplicateAtIngestion(new ArrayList<>(List.of(issue1, issue2)));

            assertThat(result).hasSize(1);
            assertThat(result.get(0).getSeverity()).isEqualTo(IssueSeverity.HIGH);
        }

        @Test
        @DisplayName("should keep issues with different fingerprints")
        void shouldKeepDifferentFingerprints() {
            CodeAnalysisIssue issue1 = createIssue("App.java", 10, IssueCategory.BUG_RISK, IssueSeverity.HIGH, "Issue A");
            CodeAnalysisIssue issue2 = createIssue("App.java", 15, IssueCategory.BUG_RISK, IssueSeverity.HIGH, "Issue B");
            issue1.setIssueFingerprint("fp_aaa");
            issue2.setIssueFingerprint("fp_bbb");

            List<CodeAnalysisIssue> result = service.deduplicateAtIngestion(new ArrayList<>(List.of(issue1, issue2)));
            assertThat(result).hasSize(2);
        }

        @Test
        @DisplayName("should handle issues with null fingerprint")
        void shouldHandleNullFingerprint() {
            CodeAnalysisIssue issue1 = createIssue("App.java", 10, IssueCategory.BUG_RISK, IssueSeverity.HIGH, "A");
            CodeAnalysisIssue issue2 = createIssue("App.java", 15, IssueCategory.BUG_RISK, IssueSeverity.HIGH, "B");
            issue1.setIssueFingerprint(null);
            issue2.setIssueFingerprint(null);

            List<CodeAnalysisIssue> result = service.deduplicateAtIngestion(new ArrayList<>(List.of(issue1, issue2)));
            assertThat(result).hasSize(2);
        }

        @Test
        @DisplayName("should preserve deterministic order when fingerprints are missing")
        void shouldPreserveOrderWhenFingerprintMissing() {
            CodeAnalysisIssue first = createIssue("App.java", 10, IssueCategory.BUG_RISK, IssueSeverity.HIGH, "First");
            CodeAnalysisIssue second = createIssue("App.java", 10, IssueCategory.BUG_RISK, IssueSeverity.HIGH, "Second");
            first.setIssueFingerprint(null);
            second.setIssueFingerprint(null);

            List<CodeAnalysisIssue> result = service.deduplicateAtIngestion(
                    new ArrayList<>(List.of(first, second)));

            assertThat(result).extracting(CodeAnalysisIssue::getTitle)
                    .containsExactly("First", "Second");
        }

        @Test
        @DisplayName("should not merge matching placeholder fingerprints without source anchors")
        void shouldNotMergePlaceholderFingerprintWithoutAnchor() {
            CodeAnalysisIssue first = createIssue("App.java", 10, IssueCategory.BUG_RISK,
                    IssueSeverity.HIGH, "Same generic title");
            CodeAnalysisIssue second = createIssue("App.java", 20, IssueCategory.BUG_RISK,
                    IssueSeverity.MEDIUM, "Same generic title");
            first.setIssueFingerprint("same-no-hash-fingerprint");
            second.setIssueFingerprint("same-no-hash-fingerprint");

            List<CodeAnalysisIssue> result = service.deduplicateAtIngestion(
                    new ArrayList<>(List.of(first, second)));

            assertThat(result).hasSize(2);
        }
    }

    @Nested
    @DisplayName("Tier 4: Content-fingerprint dedup")
    class ContentFingerprintDedup {

        @Test
        @DisplayName("should merge same anchored issue even when category drifts")
        void shouldMergeSameAnchoredIssueWhenCategoryDrifts() {
            CodeAnalysisIssue quality = createIssue("App.java", 12, IssueCategory.CODE_QUALITY,
                    IssueSeverity.MEDIUM, "Repeated anchor");
            CodeAnalysisIssue bugRisk = createIssue("App.java", 12, IssueCategory.BUG_RISK,
                    IssueSeverity.HIGH, "Repeated anchor");
            quality.setIssueFingerprint("quality-specific");
            bugRisk.setIssueFingerprint("bug-specific");
            quality.setContentFingerprint("same-content-anchor");
            bugRisk.setContentFingerprint("same-content-anchor");
            quality.setLineHash("same-anchored-line");
            bugRisk.setLineHash("same-anchored-line");

            List<CodeAnalysisIssue> result = service.deduplicateAtIngestion(
                    new ArrayList<>(List.of(quality, bugRisk)));

            assertThat(result).hasSize(1);
            assertThat(result.get(0).getSeverity()).isEqualTo(IssueSeverity.HIGH);
        }
    }

    @Nested
    @DisplayName("Exact narrative safety net")
    class ExactNarrativeDedup {

        @Test
        void sameDetailedExplanationAndLineCanSurviveATitleChange() {
            var first = createIssue("src/Policy.java", 10, IssueCategory.SECURITY, IssueSeverity.MEDIUM, "Missing check");
            var second = createIssue("src/Policy.java", 10, IssueCategory.SECURITY, IssueSeverity.HIGH, "Unsafe update");
            first.setReason("The update executes without checking workspace ownership.");
            second.setReason(first.getReason());
            assertThat(service.deduplicateAtIngestion(List.of(first, second))).singleElement()
                    .extracting(CodeAnalysisIssue::getSeverity).isEqualTo(IssueSeverity.HIGH);
        }

        @Test
        @DisplayName("should collapse recreated history despite anchor and category drift")
        void shouldCollapseRecreatedHistoryWithCurrentAnchor() {
            CodeAnalysisIssue staleHistory = createIssue(
                    "src/RetryService.java", 1, IssueCategory.CODE_QUALITY,
                    IssueSeverity.MEDIUM, "Unbounded retry loop can exhaust workers");
            staleHistory.setReason("The retry loop has no terminal attempt limit.");
            staleHistory.setCodeSnippet("public class RetryService {");
            staleHistory.setIssueFingerprint(null);
            staleHistory.setContentFingerprint(null);

            CodeAnalysisIssue current = createIssue(
                    "src/RetryService.java", 1233, IssueCategory.BUG_RISK,
                    IssueSeverity.HIGH, "Unbounded retry loop can exhaust workers");
            current.setReason("The retry loop has no terminal attempt limit.");
            current.setCodeSnippet("while (shouldRetry(response)) {");
            current.setIssueFingerprint(null);
            current.setContentFingerprint(null);

            List<CodeAnalysisIssue> result = service.deduplicateAtIngestion(
                    new ArrayList<>(List.of(staleHistory, current)));

            assertThat(result).hasSize(1);
            assertThat(result.get(0).getLineNumber()).isEqualTo(1233);
            assertThat(result.get(0).getCodeSnippet())
                    .isEqualTo("while (shouldRetry(response)) {");
            assertThat(result.get(0).getSeverity()).isEqualTo(IssueSeverity.HIGH);
            assertThat(result.get(0).getReason()).doesNotContain("RetryService.java:1");
        }

        @Test
        @DisplayName("should retain every concrete occurrence location")
        void shouldRetainAdditionalOccurrenceLocation() {
            CodeAnalysisIssue first = createIssue(
                    "src/Policy.java", 10, IssueCategory.SECURITY,
                    IssueSeverity.HIGH, "Authorization check is missing");
            CodeAnalysisIssue second = createIssue(
                    "src/Policy.java", 20, IssueCategory.BUG_RISK,
                    IssueSeverity.MEDIUM, "Authorization check is missing");
            first.setReason("The update executes without checking workspace ownership.");
            second.setReason("The update executes without checking workspace ownership.");
            first.setIssueFingerprint(null);
            first.setContentFingerprint(null);
            second.setIssueFingerprint(null);
            second.setContentFingerprint(null);

            List<CodeAnalysisIssue> result = service.deduplicateAtIngestion(
                    new ArrayList<>(List.of(first, second)));

            assertThat(result).hasSize(1);
            assertThat(result.get(0).getReason())
                    .contains("Also affects: src/Policy.java:20");
        }

        @Test
        @DisplayName("should keep independent root causes at one anchor")
        void shouldKeepIndependentRootCausesAtOneAnchor() {
            CodeAnalysisIssue authorization = createIssue(
                    "src/Policy.java", 25, IssueCategory.BUG_RISK,
                    IssueSeverity.HIGH, "Request processing defect");
            CodeAnalysisIssue transaction = createIssue(
                    "src/Policy.java", 25, IssueCategory.BUG_RISK,
                    IssueSeverity.HIGH, "Request processing defect");
            authorization.setReason("Workspace ownership is never checked.");
            transaction.setReason("The database transaction commits too early.");
            authorization.setIssueFingerprint(null);
            authorization.setContentFingerprint(null);
            transaction.setIssueFingerprint(null);
            transaction.setContentFingerprint(null);

            List<CodeAnalysisIssue> result = service.deduplicateAtIngestion(
                    new ArrayList<>(List.of(authorization, transaction)));

            assertThat(result).hasSize(2);
        }
    }

    // ── Resolved issues ──────────────────────────────────────────────────

    @Nested
    @DisplayName("Resolved issues")
    class ResolvedIssues {

        @Test
        @DisplayName("should never dedup resolved issues")
        void shouldNeverDedupResolved() {
            CodeAnalysisIssue active = createIssue("App.java", 10, IssueCategory.BUG_RISK, IssueSeverity.HIGH, "Same issue");
            CodeAnalysisIssue resolved = createIssue("App.java", 10, IssueCategory.BUG_RISK, IssueSeverity.HIGH, "Same issue");
            resolved.setResolved(true);

            List<CodeAnalysisIssue> result = service.deduplicateAtIngestion(new ArrayList<>(List.of(active, resolved)));

            // Both should survive — resolved issues are never deduped
            assertThat(result).hasSize(2);
        }
    }

    // ── Cross-file isolation ─────────────────────────────────────────────

    @Nested
    @DisplayName("Cross-file isolation")
    class CrossFileIsolation {

        @Test
        @DisplayName("should not dedup issues across different files")
        void shouldNotDedupAcrossFiles() {
            List<CodeAnalysisIssue> input = new ArrayList<>(List.of(
                    createIssue("App.java", 10, IssueCategory.BUG_RISK, IssueSeverity.HIGH, "Null check"),
                    createIssue("Utils.java", 10, IssueCategory.BUG_RISK, IssueSeverity.HIGH, "Null check")
            ));
            List<CodeAnalysisIssue> result = service.deduplicateAtIngestion(input);
            assertThat(result).hasSize(2);
        }
    }

    // ── Integration: exact identities ────────────────────────────────────

    @Nested
    @DisplayName("Exact-identity integration")
    class ExactIdentityIntegration {

        @Test
        @DisplayName("should merge exact fingerprints while retaining colocated findings")
        void shouldHandleMixedDuplicates() {
            // Same location/category but different identities: both must survive.
            CodeAnalysisIssue a1 = createIssue("App.java", 10, IssueCategory.BUG_RISK, IssueSeverity.HIGH, "A1");
            CodeAnalysisIssue a2 = createIssue("App.java", 10, IssueCategory.BUG_RISK, IssueSeverity.MEDIUM, "A2");

            // Fingerprint dup: different line but same fingerprint (after structural pass)
            CodeAnalysisIssue b1 = createIssue("App.java", 20, IssueCategory.SECURITY, IssueSeverity.HIGH, "B1");
            CodeAnalysisIssue b2 = createIssue("App.java", 25, IssueCategory.SECURITY, IssueSeverity.MEDIUM, "B2");
            String sharedFp = "shared_fp_security";
            b1.setIssueFingerprint(sharedFp);
            b2.setIssueFingerprint(sharedFp);
            b1.setLineHash("same-security-anchor");
            b2.setLineHash("same-security-anchor");

            // Unique issue
            CodeAnalysisIssue c = createIssue("App.java", 50, IssueCategory.PERFORMANCE, IssueSeverity.LOW, "C");

            List<CodeAnalysisIssue> result = service.deduplicateAtIngestion(
                    new ArrayList<>(List.of(a1, a2, b1, b2, c)));

            // a1+a2 → 2, b1+b2 → 1 (exact fingerprint), c → 1
            assertThat(result).hasSize(4);
        }

        @Test
        @DisplayName("should keep a large set of colocated but distinct findings")
        void shouldKeepLargeDistinctSet() {
            List<CodeAnalysisIssue> input = new ArrayList<>();
            // Ten independent titles at the same location and category.
            for (int i = 0; i < 10; i++) {
                input.add(createIssue("Massive.java", 42, IssueCategory.CODE_QUALITY,
                        i < 3 ? IssueSeverity.HIGH : IssueSeverity.LOW, "Dup " + i));
            }
            // Plus 5 unique
            for (int i = 0; i < 5; i++) {
                input.add(createIssue("Massive.java", 100 + i * 10, IssueCategory.BUG_RISK,
                        IssueSeverity.MEDIUM, "Unique " + i));
            }

            List<CodeAnalysisIssue> result = service.deduplicateAtIngestion(input);

            assertThat(result).hasSize(15);
        }
    }
}
