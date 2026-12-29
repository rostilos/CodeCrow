package org.rostilos.codecrow.analysisengine.service.pr;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.rostilos.codecrow.analysisengine.service.AstScopeEnricher;
import org.rostilos.codecrow.analysisengine.service.IssueReconciliationEngine;
import org.rostilos.codecrow.core.model.codeanalysis.CodeAnalysis;
import org.rostilos.codecrow.core.model.codeanalysis.CodeAnalysisIssue;
import org.rostilos.codecrow.core.model.codeanalysis.IssueCategory;
import org.rostilos.codecrow.core.model.codeanalysis.IssueSeverity;
import org.rostilos.codecrow.core.persistence.repository.codeanalysis.CodeAnalysisIssueRepository;
import org.rostilos.codecrow.core.persistence.repository.codeanalysis.CodeAnalysisRepository;
import org.rostilos.codecrow.core.util.tracking.IssueFingerprint;
import org.rostilos.codecrow.core.util.tracking.LineHashSequence;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class PrIssueTrackingServiceTest {

    @Mock private CodeAnalysisRepository analyses;
    @Mock private CodeAnalysisIssueRepository issueRepository;
    @Mock private IssueReconciliationEngine reconciliationEngine;

    private AstScopeEnricher astScopeEnricher;
    private PrIssueTrackingService service;

    @BeforeEach
    void setUp() {
        astScopeEnricher = new AstScopeEnricher();
        var gateRepository = mock(org.rostilos.codecrow.core.persistence.repository.qualitygate.QualityGateRepository.class);
        var analysisService = new org.rostilos.codecrow.core.service.CodeAnalysisService(analyses, issueRepository,
                gateRepository, new org.rostilos.codecrow.core.service.qualitygate.QualityGateEvaluator(gateRepository, org.mockito.Mockito.mock(org.rostilos.codecrow.core.service.reviewcheck.ReviewCheckResultService.class)),
                new org.rostilos.codecrow.core.service.IssueDeduplicationService(),
                new org.rostilos.codecrow.core.service.PrChangeSummaryService(analyses, new com.fasterxml.jackson.databind.ObjectMapper()));
        service = new PrIssueTrackingService(reconciliationEngine, astScopeEnricher, analysisService);
    }

    @AfterEach
    void tearDown() {
        astScopeEnricher.close();
    }

    @Test
    void carriedResolutionRefreshesParentCounts() throws Exception {
        String source = "class App {\n  riskyCall();\n}\n";
        CodeAnalysis previous = analysis(10L, 42L, 1, "old");
        CodeAnalysis current = analysis(11L, 42L, 2, "new");
        CodeAnalysisIssue oldIssue = issue(100L, "src/App.txt", 2, "riskyCall();", source);
        oldIssue.setResolved(true);
        previous.addIssue(oldIssue);
        current.addIssue(issue(101L, "src/App.txt", 2, "riskyCall();", source));

        service.trackPrIteration(current, previous, Map.of("src/App.txt", source));

        assertThat(current.getIssues().get(0).isResolved()).isTrue();
        assertThat(current.getTotalIssues()).isZero();
        assertThat(current.getHighSeverityCount()).isZero();
        assertThat(current.getResolvedCount()).isEqualTo(1);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "src/App.txt, , false",
            "src/App.txt, same-source-line, true",
            "src/Other.txt, same-source-line, false"
    })
    void movedUntitledFindingNeedsEvidenceInTheSameFile(String path, String lineHash, boolean sameSource) throws Exception {
        var previous = analysis(10L, 42L, 1, "old");
        var current = analysis(11L, 42L, 2, "new");
        for (var review : List.of(previous, current)) {
            var finding = new CodeAnalysisIssue();
            setId(finding, review == previous ? 100L : 101L);
            finding.setFilePath(review == previous ? "src/App.txt" : path);
            finding.setLineNumber(review == previous ? 10 : 120);
            finding.setReason("The update path does not verify the current workspace.");
            finding.setIssueCategory(IssueCategory.BUG_RISK);
            finding.setSeverity(IssueSeverity.HIGH);
            finding.setLineHash(lineHash);
            finding.setIssueFingerprint(IssueFingerprint.compute(IssueCategory.BUG_RISK, lineHash, null));
            finding.setResolved(review == previous);
            review.addIssue(finding);
        }

        var result = service.trackPrIteration(current, previous, Map.of());

        assertThat(result.matchedCount()).isEqualTo(sameSource ? 1 : 0);
        assertThat(current.getTotalIssues()).isEqualTo(sameSource ? 0 : 1);
        var latest = current.getIssues().get(0);
        assertThat(latest.getTrackedFromIssueId()).isEqualTo(sameSource ? 100L : null);
        assertThat(latest.isResolved()).isEqualTo(sameSource);
    }

    @Test
    void omittedPreviousIssue_shouldStayUnresolvedWhenAnchorStillExists() throws Exception {
        String previousContent = "class App {\n  riskyCall();\n}\n";
        String currentContent = "// shifted\nclass App {\n  riskyCall();\n}\n";
        CodeAnalysis previous = analysis(10L, 42L, 1, "old");
        CodeAnalysis current = analysis(11L, 42L, 2, "new");
        CodeAnalysisIssue prevIssue = issue(100L, "src/App.txt", 2, "riskyCall();", previousContent);
        previous.addIssue(prevIssue);

        PrIssueTrackingService.TrackingSummary summary = service.trackPrIteration(
                current, previous,
                Map.of("src/App.txt", currentContent));

        assertThat(prevIssue.isResolved()).isFalse();
        assertThat(summary.resolvedCount()).isZero();
        verify(issueRepository, never()).saveAll(List.of(prevIssue));
    }

    @Test
    void omittedPreviousIssue_shouldResolveWhenAnchorDisappears() throws Exception {
        String previousContent = "class App {\n  riskyCall();\n}\n";
        String currentContent = "class App {\n  safeCall();\n}\n";
        CodeAnalysis previous = analysis(10L, 42L, 1, "old");
        CodeAnalysis current = analysis(11L, 42L, 2, "new");
        CodeAnalysisIssue prevIssue = issue(100L, "src/App.txt", 2, "riskyCall();", previousContent);
        previous.addIssue(prevIssue);

        PrIssueTrackingService.TrackingSummary summary = service.trackPrIteration(
                current, previous,
                Map.of("src/App.txt", currentContent));

        assertThat(prevIssue.isResolved()).isTrue();
        assertThat(prevIssue.getResolvedByPr()).isEqualTo(42L);
        assertThat(prevIssue.getResolvedCommitHash()).isEqualTo("new");
        assertThat(prevIssue.getResolvedAnalysisId()).isEqualTo(11L);
        assertThat(prevIssue.getResolvedDescription()).contains("anchor removed");
        assertThat(summary.resolvedCount()).isEqualTo(1);
        verify(issueRepository).saveAll(List.of(prevIssue));
    }

    private CodeAnalysis analysis(Long id, Long prNumber, int prVersion, String commitHash) throws Exception {
        CodeAnalysis analysis = new CodeAnalysis();
        setId(analysis, id);
        var project = new org.rostilos.codecrow.core.model.project.Project();
        setId(project, 1L);
        analysis.setProject(project);
        lenient().when(analyses.lockForCountRefresh(1L, id))
                .thenReturn(java.util.Optional.of(mock(CodeAnalysisRepository.StatusRow.class)));
        lenient().when(issueRepository.findForStatusUpdate(eq(1L), argThat(ids ->
                ids != null && analysis.getIssues().stream().anyMatch(i -> ids.contains(i.getId())))))
                .thenAnswer(inv -> analysis.getIssues());
        lenient().when(issueRepository.countForAnalysis(1L, id)).thenAnswer(inv -> analysis.getIssues().stream()
                .map(i -> new Object[]{i.isResolved(), i.getSeverity(), i.getIssueCategory(), 1L}).toList());
        analysis.setPrNumber(prNumber);
        analysis.setPrVersion(prVersion);
        analysis.setCommitHash(commitHash);
        return analysis;
    }

    private static CodeAnalysisIssue issue(Long id, String filePath, int line, String snippet, String content)
            throws Exception {
        LineHashSequence hashes = LineHashSequence.from(content);
        String lineHash = hashes.getHashForLine(line);

        CodeAnalysisIssue issue = new CodeAnalysisIssue();
        setId(issue, id);
        issue.setFilePath(filePath);
        issue.setLineNumber(line);
        issue.setCodeSnippet(snippet);
        issue.setLineHash(lineHash);
        issue.setLineHashContext(hashes.getContextHash(line, 2));
        issue.setTitle("Risky call");
        issue.setReason("Risky call remains");
        issue.setSeverity(IssueSeverity.HIGH);
        issue.setIssueCategory(IssueCategory.BUG_RISK);
        issue.setIssueFingerprint(IssueFingerprint.compute(IssueCategory.BUG_RISK, lineHash, "Risky call"));
        issue.setContentFingerprint(IssueFingerprint.computeContentFingerprint(lineHash, "Risky call"));
        return issue;
    }

    private static void setId(Object target, Long id) throws Exception {
        Field f = target.getClass().getDeclaredField("id");
        f.setAccessible(true);
        f.set(target, id);
    }
}
