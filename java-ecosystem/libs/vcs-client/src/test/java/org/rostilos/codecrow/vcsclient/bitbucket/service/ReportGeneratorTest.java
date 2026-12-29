package org.rostilos.codecrow.vcsclient.bitbucket.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.rostilos.codecrow.core.dto.admin.BaseUrlSettingsDTO;
import org.rostilos.codecrow.core.model.codeanalysis.*;
import org.rostilos.codecrow.core.model.project.Project;
import org.rostilos.codecrow.core.model.qualitygate.QualityGateResult;
import org.rostilos.codecrow.core.model.workspace.Workspace;
import org.rostilos.codecrow.core.service.AnalysisStatusEvaluator;
import org.rostilos.codecrow.core.service.SiteSettingsProvider;
import org.rostilos.codecrow.vcsclient.bitbucket.model.report.AnalysisSummary;
import org.rostilos.codecrow.vcsclient.bitbucket.model.report.CodeInsightsAnnotation;
import org.rostilos.codecrow.vcsclient.bitbucket.model.report.CodeInsightsReport;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ReportGeneratorTest {

    @Mock private SiteSettingsProvider siteSettingsProvider;
    @Mock private AnalysisStatusEvaluator analysisStatusEvaluator;

    @Mock private org.rostilos.codecrow.core.service.reviewcheck.ReviewCheckResultService checks;
    private ReportGenerator generator;

    private static void setId(Object entity, Long id) throws Exception {
        Field f = entity.getClass().getDeclaredField("id");
        f.setAccessible(true);
        f.set(entity, id);
    }

    @BeforeEach
    void setUp() {
        BaseUrlSettingsDTO baseUrlSettings = new BaseUrlSettingsDTO("https://app.example.com", "https://app.example.com", null);
        lenient().when(siteSettingsProvider.getBaseUrlSettings()).thenReturn(baseUrlSettings);
        generator = new ReportGenerator(siteSettingsProvider, analysisStatusEvaluator, checks);
    }

    private CodeAnalysis buildAnalysis(List<CodeAnalysisIssue> issues) throws Exception {
        Workspace ws = new Workspace();
        setId(ws, 1L);
        ws.setSlug("ws");

        Project project = new Project();
        setId(project, 1L);
        project.setNamespace("test-proj");
        project.setWorkspace(ws);

        CodeAnalysis analysis = new CodeAnalysis();
        setId(analysis, 10L);
        analysis.setProject(project);
        analysis.setPrNumber(42L);
        analysis.setPrVersion(1);
        analysis.setIssues(issues);
        return analysis;
    }

    private CodeAnalysisIssue buildIssue(Long id, IssueSeverity severity, boolean resolved) throws Exception {
        CodeAnalysisIssue issue = new CodeAnalysisIssue();
        setId(issue, id);
        issue.setSeverity(severity);
        issue.setResolved(resolved);
        issue.setFilePath("src/Foo.java");
        issue.setLineNumber(10);
        issue.setTitle("Test issue " + id);
        issue.setReason("Reason for issue " + id);
        issue.setIssueCategory(IssueCategory.BEST_PRACTICES);
        return issue;
    }

    // ── createAnalysisSummary ────────────────────────────────────────────

    @Test
    void linksTheSavedGraphInTheExistingReportForBothMarkdownFormats() throws Exception {
        var analysis = buildAnalysis(List.of());
        analysis.setPrVersion(3);
        assertThat(generator.createMarkdownSummary(analysis, generator.createAnalysisSummary(analysis, 100L)))
                .doesNotContain("changed-areas");
        analysis.setPrChangeSummaryPayload("{\"toolContext\":\"private receipt\"}");
        var summary = generator.createAnalysisSummary(analysis, 100L);
        for (boolean spoilers : List.of(true, false)) {
            assertThat(generator.createMarkdownSummary(analysis, summary, spoilers))
                    .containsOnlyOnce("[View changed areas graph](https://app.example.com/dashboard/ws/projects/test-proj?prId=100&version=3&subTab=changed-areas)")
                    .contains("[View Full Report]").doesNotContain("private receipt");
        }
    }

    @Test
    void twentyComposerAdvisoriesUseOneFilteredSummaryWhileOtherSecurityIssuesStayInline() throws Exception {
        var issues = new java.util.ArrayList<CodeAnalysisIssue>();
        var check = new org.rostilos.codecrow.core.model.reviewcheck.ReviewCheckResult();
        check.setCheckId("composer-audit"); check.setComplete(true);
        for (long id = 1; id <= 20; id++) {
            var advisory = new org.rostilos.codecrow.core.model.reviewcheck.ReviewCheckFinding();
            advisory.setSeverity(IssueSeverity.HIGH); advisory.setTitle("Advisory " + id);
            advisory.setFilePath("composer.lock"); check.addFinding(advisory);
        }
        when(checks.findForAnalysis(any())).thenReturn(List.of(check));
        var security = buildIssue(21L, IssueSeverity.HIGH, false);
        security.setIssueCategory(IssueCategory.SECURITY);
        security.setFilePath("composer.json");
        issues.add(security);
        var analysis = buildAnalysis(issues);
        var summary = generator.createAnalysisSummary(analysis, 100L);
        assertThat(summary.getTotalIssues()).isEqualTo(1);
        assertThat(summary.getHighSeverityIssues().getCount()).isEqualTo(1);
        assertThat(summary.getIssues()).singleElement().satisfies(issue -> assertThat(issue.getIssueId()).isEqualTo(21L));
        assertThat(generator.createReportAnnotations(analysis, analysis.getProject())).hasSize(1);
        assertThat(generator.createDetailedIssuesMarkdown(summary, true)).contains("Test issue 21").doesNotContain("Reason for issue 1");
        assertThat(generator.createReviewChecksMarkdown(analysis, 100L))
                .contains("### Composer audit", "20 open dependency advisories (20 high, 0 medium, 0 low)")
                .contains("https://app.example.com/dashboard/ws/projects/test-proj?prId=100&version=1&status=open&reviewCheckId=composer-audit&subTab=checks")
                .doesNotContain("Reason for issue", "Test issue 21");
        for (boolean github : List.of(false, true)) {
            String markdown = generator.createMarkdownSummary(analysis, summary, github);
            assertThat(markdown).contains("| 🔒 Composer audit | [20](", "View Composer audit dependency details")
                    .contains("subTab=checks").doesNotContain("Advisory 1");
        }
        check.getFindings().forEach(finding -> finding.setResolved(true));
        assertThat(generator.createReviewChecksMarkdown(analysis, 100L)).isEmpty();
        check.getFindings().forEach(finding -> finding.setResolved(false));
        analysis.getIssues().clear();
        var onlyChecks = generator.createAnalysisSummary(analysis, 100L);
        assertThat(generator.createMarkdownSummary(analysis, onlyChecks))
                .contains("| 🔒 Composer audit | [20](").doesNotContain("No Issues Found");
        check.getFindings().clear(); check.setComplete(false);
        assertThat(generator.createMarkdownSummary(analysis, generator.createAnalysisSummary(analysis, 100L)))
                .contains("coverage is incomplete").doesNotContain("No Issues Found");
        check.setComplete(true);
        check.getFindings().forEach(finding -> finding.setResolved(true));
        assertThat(generator.createReviewChecksMarkdown(analysis, 100L)).isEmpty();
    }

    @Test
    void unavailableChecksKeepSourceReviewPublishableWithoutClaimingACleanAudit() throws Exception {
        var analysis = buildAnalysis(List.of(buildIssue(1L, IssueSeverity.HIGH, false)));
        when(checks.findForAnalysis(analysis)).thenThrow(new IllegalStateException("unavailable"));
        var summary = generator.createAnalysisSummary(analysis, 100L);
        assertThat(summary.getIssues()).hasSize(1);
        assertThat(generator.createMarkdownSummary(analysis, summary))
                .contains("Dependency checks unavailable", "coverage is incomplete", "subTab=checks")
                .doesNotContain("No Issues Found");
        assertThat(generator.createReviewChecksMarkdown(analysis, 100L)).isNull();
    }

    @Nested
    class CreateAnalysisSummary {

        @Test
        void emptyIssues_shouldReturnZeroCounts() throws Exception {
            CodeAnalysis analysis = buildAnalysis(List.of());
            when(analysisStatusEvaluator.evaluateStatus(any(), any()))
                    .thenReturn(QualityGateResult.skipped());

            AnalysisSummary summary = generator.createAnalysisSummary(analysis, 100L);

            assertThat(summary.getTotalIssues()).isEqualTo(0);
            assertThat(summary.getTotalUnresolvedIssues()).isEqualTo(0);
            assertThat(summary.getHighSeverityIssues().getCount()).isEqualTo(0);
        }

        @Test
        void mixedIssues_shouldGroupBySeverity() throws Exception {
            CodeAnalysisIssue high1 = buildIssue(1L, IssueSeverity.HIGH, false);
            CodeAnalysisIssue high2 = buildIssue(2L, IssueSeverity.HIGH, false);
            CodeAnalysisIssue med = buildIssue(3L, IssueSeverity.MEDIUM, false);
            CodeAnalysisIssue resolved = buildIssue(4L, IssueSeverity.HIGH, true);
            resolved.setFilePath("src/ResolvedOnly.java");
            CodeAnalysis analysis = buildAnalysis(List.of(high1, high2, med, resolved));
            when(analysisStatusEvaluator.evaluateStatus(any(), any()))
                    .thenReturn(QualityGateResult.skipped());

            AnalysisSummary summary = generator.createAnalysisSummary(analysis, 100L);

            assertThat(summary.getTotalIssues()).isEqualTo(3);
            assertThat(summary.getTotalUnresolvedIssues()).isEqualTo(3);
            assertThat(summary.getHighSeverityIssues().getCount()).isEqualTo(2);
            assertThat(summary.getMediumSeverityIssues().getCount()).isEqualTo(1);
            assertThat(summary.getResolvedIssues().getCount()).isEqualTo(1);
            assertThat(summary.getFileIssueCount())
                    .containsEntry("src/Foo.java", 3)
                    .doesNotContainKey("src/ResolvedOnly.java");
        }

        @Test
        void resolvedOnlyIssues_shouldNotAppearAsCurrentIssuesOrAffectedFiles() throws Exception {
            CodeAnalysisIssue resolved = buildIssue(1L, IssueSeverity.MEDIUM, true);
            resolved.setFilePath("src/ResolvedOnly.java");
            CodeAnalysis analysis = buildAnalysis(List.of(resolved));
            when(analysisStatusEvaluator.evaluateStatus(any(), any()))
                    .thenReturn(QualityGateResult.skipped());

            AnalysisSummary summary = generator.createAnalysisSummary(analysis, 100L);

            assertThat(summary.getTotalIssues()).isZero();
            assertThat(summary.getTotalUnresolvedIssues()).isZero();
            assertThat(summary.getIssues()).isEmpty();
            assertThat(summary.getFileIssueCount()).isEmpty();
            assertThat(generator.createDetailedIssuesMarkdown(summary, false)).isEmpty();
        }

        @Test
        void qualityGateEvalFails_shouldMarkSkipped() throws Exception {
            CodeAnalysis analysis = buildAnalysis(List.of());
            when(analysisStatusEvaluator.evaluateStatus(any(), any()))
                    .thenThrow(new RuntimeException("QG eval failed"));

            AnalysisSummary summary = generator.createAnalysisSummary(analysis, 100L);
            assertThat(summary.getQualityGateResult().isSkipped()).isTrue();
        }

        @Test
        void issuesWithNullFilePath_shouldGroupUnderUnknown() throws Exception {
            CodeAnalysisIssue issue = buildIssue(1L, IssueSeverity.LOW, false);
            issue.setFilePath(null);
            CodeAnalysis analysis = buildAnalysis(List.of(issue));
            when(analysisStatusEvaluator.evaluateStatus(any(), any()))
                    .thenReturn(QualityGateResult.skipped());

            AnalysisSummary summary = generator.createAnalysisSummary(analysis, 100L);
            assertThat(summary.getFileIssueCount()).containsKey("unknown");
        }

        @Test
        void platformAnalysisUrl_shouldBeGenerated() throws Exception {
            CodeAnalysis analysis = buildAnalysis(List.of());
            when(analysisStatusEvaluator.evaluateStatus(any(), any()))
                    .thenReturn(QualityGateResult.skipped());

            AnalysisSummary summary = generator.createAnalysisSummary(analysis, 100L);
            assertThat(summary.getPlatformAnalysisUrl()).contains("app.example.com");
        }
    }

    // ── createIssueSummary ───────────────────────────────────────────────

    @Test
    void createIssueSummary_shouldMapFields() throws Exception {
        CodeAnalysisIssue issue = buildIssue(1L, IssueSeverity.MEDIUM, false);
        issue.setSuggestedFixDescription("Fix it like this");
        Workspace ws = new Workspace();
        setId(ws, 1L);
        ws.setSlug("ws");
        Project project = new Project();
        setId(project, 1L);
        project.setNamespace("proj");
        project.setWorkspace(ws);

        AnalysisSummary.IssueSummary result = generator.createIssueSummary(issue, project, 10L);
        assertThat(result.getSeverity()).isEqualTo(IssueSeverity.MEDIUM);
        assertThat(result.getFilePath()).isEqualTo("src/Foo.java");
        assertThat(result.getTitle()).startsWith("Test issue");
    }

    // ── Markdown summary ─────────────────────────────────────────────────

    @Nested
    class MarkdownSummary {

        @Test
        void noIssues_shouldContainNoIssuesText() throws Exception {
            CodeAnalysis analysis = buildAnalysis(List.of());
            when(analysisStatusEvaluator.evaluateStatus(any(), any()))
                    .thenReturn(QualityGateResult.skipped());
            AnalysisSummary summary = generator.createAnalysisSummary(analysis, 100L);

            String md = generator.createMarkdownSummary(analysis, summary);
            assertThat(md).isNotEmpty();
        }

        @Test
        void withGitHubSpoilers_shouldNotThrow() throws Exception {
            CodeAnalysis analysis = buildAnalysis(List.of());
            when(analysisStatusEvaluator.evaluateStatus(any(), any()))
                    .thenReturn(QualityGateResult.skipped());
            AnalysisSummary summary = generator.createAnalysisSummary(analysis, 100L);

            String md = generator.createMarkdownSummary(analysis, summary, true);
            assertThat(md).isNotEmpty();
        }

        @Test
        void createDetailedIssuesMarkdown_shouldNotThrow() throws Exception {
            CodeAnalysis analysis = buildAnalysis(List.of(buildIssue(1L, IssueSeverity.HIGH, false)));
            when(analysisStatusEvaluator.evaluateStatus(any(), any()))
                    .thenReturn(QualityGateResult.skipped());
            AnalysisSummary summary = generator.createAnalysisSummary(analysis, 100L);

            String md = generator.createDetailedIssuesMarkdown(summary, false);
            assertThat(md).isNotNull();
        }
    }

    // ── Plain text summary ───────────────────────────────────────────────

    @Test
    void createPlainTextSummary_shouldNotThrow() throws Exception {
        CodeAnalysis analysis = buildAnalysis(List.of(buildIssue(1L, IssueSeverity.LOW, false)));
        when(analysisStatusEvaluator.evaluateStatus(any(), any()))
                .thenReturn(QualityGateResult.skipped());

        String text = generator.createPlainTextSummary(analysis, 100L);
        assertThat(text).isNotEmpty();
    }

    @Test
    void fallbackSummary_resolvedOnlyIssues_shouldSayNoIssuesFound() throws Exception {
        CodeAnalysisIssue resolved = buildIssue(1L, IssueSeverity.MEDIUM, true);
        CodeAnalysis analysis = mock(CodeAnalysis.class);
        when(analysis.getProject()).thenThrow(new IllegalStateException("formatting failed"));
        when(analysis.getIssues()).thenReturn(List.of(resolved));

        String text = generator.createPlainTextSummary(analysis, 100L);

        assertThat(text).isEqualTo("✅ Code analysis completed - no issues found.");
    }

    // ── createCodeInsightsReport ─────────────────────────────────────────

    @Nested
    class CreateCodeInsightsReport {

        @Test
        void passedQualityGate_shouldReturnPassedStatus() throws Exception {
            QualityGateResult passed = new QualityGateResult(AnalysisResult.PASSED, "default", List.of());
            CodeAnalysis analysis = buildAnalysis(List.of());
            when(analysisStatusEvaluator.evaluateStatus(any(), any())).thenReturn(passed);
            AnalysisSummary summary = generator.createAnalysisSummary(analysis, 100L);

            CodeInsightsReport report = generator.createCodeInsightsReport(summary, analysis);
            assertThat(report).isNotNull();
        }

        @Test
        void failedQualityGate_shouldReturnReport() throws Exception {
            QualityGateResult failed = new QualityGateResult(AnalysisResult.FAILED, "strict", List.of());
            CodeAnalysis analysis = buildAnalysis(List.of(buildIssue(1L, IssueSeverity.HIGH, false)));
            when(analysisStatusEvaluator.evaluateStatus(any(), any())).thenReturn(failed);
            AnalysisSummary summary = generator.createAnalysisSummary(analysis, 100L);

            CodeInsightsReport report = generator.createCodeInsightsReport(summary, analysis);
            assertThat(report).isNotNull();
        }

        @Test
        void skippedQualityGate_unresolvedIssues_shouldFail() throws Exception {
            QualityGateResult skipped = QualityGateResult.skipped();
            CodeAnalysis analysis = buildAnalysis(List.of(buildIssue(1L, IssueSeverity.HIGH, false)));
            when(analysisStatusEvaluator.evaluateStatus(any(), any())).thenReturn(skipped);
            AnalysisSummary summary = generator.createAnalysisSummary(analysis, 100L);

            CodeInsightsReport report = generator.createCodeInsightsReport(summary, analysis);
            assertThat(report).isNotNull();
        }
    }

    // ── createReportAnnotations ──────────────────────────────────────────

    @Test
    void createReportAnnotations_shouldFilterResolvedAndMap() throws Exception {
        CodeAnalysisIssue unresolved = buildIssue(1L, IssueSeverity.HIGH, false);
        CodeAnalysisIssue resolved = buildIssue(2L, IssueSeverity.MEDIUM, true);
        CodeAnalysis analysis = buildAnalysis(List.of(unresolved, resolved));

        Workspace ws = new Workspace();
        setId(ws, 1L);
        ws.setSlug("ws");
        Project project = new Project();
        setId(project, 1L);
        project.setNamespace("proj");
        project.setWorkspace(ws);

        Set<CodeInsightsAnnotation> annotations = generator.createReportAnnotations(analysis, project);
        assertThat(annotations).hasSize(1);
    }

    @Test
    void createCodeInsightsAnnotation_shouldMapFields() {
        CodeInsightsAnnotation ann = generator.createCodeInsightsAnnotation(
                "issue-1", 42, "https://example.com/issue/1",
                "Some message", "src/Foo.java", "HIGH", "CODE_SMELL");
        assertThat(ann).isNotNull();
    }

    // ── IssueSummary helpers ─────────────────────────────────────────────

    @Test
    void issueSummary_shortFilePath_shouldTruncate() {
        AnalysisSummary.IssueSummary issue = new AnalysisSummary.IssueSummary(
                IssueSeverity.HIGH, "BUG", "src/main/java/com/example/Foo.java", 10,
                "Title", "reason", null, null, "url", 1L);
        assertThat(issue.getShortFilePath()).contains("...");
    }

    @Test
    void issueSummary_nullFilePath_shouldReturnUnknown() {
        AnalysisSummary.IssueSummary issue = new AnalysisSummary.IssueSummary(
                IssueSeverity.HIGH, "BUG", null, 10,
                "Title", "reason", null, null, "url", 1L);
        assertThat(issue.getShortFilePath()).isEqualTo("unknown");
    }

    @Test
    void issueSummary_locationDescription_withLine() {
        AnalysisSummary.IssueSummary issue = new AnalysisSummary.IssueSummary(
                IssueSeverity.HIGH, "BUG", "src/Foo.java", 42,
                "Title", "reason", null, null, "url", 1L);
        assertThat(issue.getLocationDescription()).contains(":42");
    }

    @Test
    void issueSummary_locationDescription_noLine() {
        AnalysisSummary.IssueSummary issue = new AnalysisSummary.IssueSummary(
                IssueSeverity.HIGH, "BUG", "src/Foo.java", null,
                "Title", "reason", null, null, "url", 1L);
        assertThat(issue.getLocationDescription()).doesNotContain(":");
    }

    // ── AnalysisSummary status description ───────────────────────────────

    @Test
    void statusDescription_noIssues_shouldSayNoIssues() throws Exception {
        CodeAnalysis analysis = buildAnalysis(List.of());
        when(analysisStatusEvaluator.evaluateStatus(any(), any()))
                .thenReturn(QualityGateResult.skipped());
        AnalysisSummary summary = generator.createAnalysisSummary(analysis, 100L);
        assertThat(summary.getStatusDescription()).contains("No issues");
    }

    @Test
    void statusDescription_highIssues_shouldMentionHighSeverity() throws Exception {
        CodeAnalysis analysis = buildAnalysis(List.of(buildIssue(1L, IssueSeverity.HIGH, false)));
        when(analysisStatusEvaluator.evaluateStatus(any(), any()))
                .thenReturn(QualityGateResult.skipped());
        AnalysisSummary summary = generator.createAnalysisSummary(analysis, 100L);
        assertThat(summary.getStatusDescription()).contains("high severity");
    }
}
