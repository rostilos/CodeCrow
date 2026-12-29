package org.rostilos.codecrow.webserver.analysis.service;

import org.junit.jupiter.api.Test;
import org.rostilos.codecrow.core.model.codeanalysis.CodeAnalysis;
import org.rostilos.codecrow.core.model.codeanalysis.CodeAnalysisIssue;
import org.rostilos.codecrow.core.model.project.Project;
import org.rostilos.codecrow.core.persistence.repository.branch.BranchIssueRepository;
import org.rostilos.codecrow.core.persistence.repository.codeanalysis.CodeAnalysisIssueRepository;
import org.rostilos.codecrow.core.persistence.repository.codeanalysis.CodeAnalysisRepository;
import org.rostilos.codecrow.core.persistence.repository.qualitygate.QualityGateRepository;
import org.rostilos.codecrow.core.service.qualitygate.QualityGateEvaluator;
import org.rostilos.codecrow.webserver.analysis.dto.request.IssueStatusUpdateRequest;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ManualIssueStatusTest {
    @Test
    void reopenRetainsExplicitDecisionAfterResolutionMetadataIsCleared() {
        var repository = mock(CodeAnalysisIssueRepository.class);
        var issue = new CodeAnalysisIssue();
        ReflectionTestUtils.setField(issue, "id", 1L);
        var project = new Project();
        ReflectionTestUtils.setField(project, "id", 7L);
        var analysis = new CodeAnalysis();
        ReflectionTestUtils.setField(analysis, "id", 42L);
        analysis.addIssue(issue);
        var analyses = mock(CodeAnalysisRepository.class);
        var row = mock(CodeAnalysisRepository.StatusRow.class);
        when(row.getId()).thenReturn(42L);
        when(analyses.lockForIssueStatusUpdate(7L, List.of(1L))).thenReturn(List.of(row));
        when(repository.findForStatusUpdate(7L, List.of(1L))).thenReturn(List.of(issue));
        var service = new AnalysisService(repository, mock(BranchIssueRepository.class), analyses,
                mock(QualityGateRepository.class), mock(QualityGateEvaluator.class));
        service.updateIssueStatus(project, 1L, new IssueStatusUpdateRequest(true, "Accepted risk"));
        service.updateIssueStatus(project, 1L, new IssueStatusUpdateRequest(false, "Investigate again"));
        assertThat(issue.isResolved()).isFalse();
        assertThat(issue.getResolvedAt()).isNull();
        assertThat(issue.getManualStatusResolved()).isFalse();
        assertThat(issue.getManualStatusUpdatedAt()).isNotNull();
    }
}
