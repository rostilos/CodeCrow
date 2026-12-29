package org.rostilos.codecrow.webserver.analysis.service;

import org.rostilos.codecrow.core.dto.analysis.issue.IssueDTO;
import org.rostilos.codecrow.core.model.branch.BranchIssue;
import org.rostilos.codecrow.core.model.codeanalysis.CodeAnalysisIssue;
import org.rostilos.codecrow.core.model.codeanalysis.IssueCounts;
import org.rostilos.codecrow.core.model.codeanalysis.IssueSeverity;
import org.rostilos.codecrow.core.model.project.Project;
import org.rostilos.codecrow.core.model.qualitygate.QualityGate;
import org.rostilos.codecrow.core.persistence.repository.branch.BranchIssueRepository;
import org.rostilos.codecrow.core.persistence.repository.codeanalysis.CodeAnalysisIssueRepository;
import org.rostilos.codecrow.core.persistence.repository.codeanalysis.CodeAnalysisRepository;
import org.rostilos.codecrow.core.persistence.repository.qualitygate.QualityGateRepository;
import org.rostilos.codecrow.core.service.qualitygate.QualityGateEvaluator;
import org.rostilos.codecrow.webserver.analysis.dto.request.BulkStatusUpdateRequest;
import org.rostilos.codecrow.webserver.analysis.dto.request.IssueStatusUpdateRequest;
import org.rostilos.codecrow.webserver.analysis.dto.response.BulkStatusUpdateResponse;
import org.rostilos.codecrow.webserver.analysis.dto.response.IssueStatusUpdateResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.*;
import java.util.stream.Collectors;

@Service
@Transactional
public class AnalysisService {

    private static final Logger log = LoggerFactory.getLogger(AnalysisService.class);

    private final CodeAnalysisIssueRepository issueRepository;
    private final BranchIssueRepository branchIssueRepository;
    private final CodeAnalysisRepository codeAnalysisRepository;
    private final QualityGateRepository qualityGateRepository;
    private final QualityGateEvaluator qualityGateEvaluator;

    public AnalysisService(
            CodeAnalysisIssueRepository issueRepository,
            BranchIssueRepository branchIssueRepository,
            CodeAnalysisRepository codeAnalysisRepository,
            QualityGateRepository qualityGateRepository,
            QualityGateEvaluator qualityGateEvaluator
    ) {
        this.issueRepository = issueRepository;
        this.branchIssueRepository = branchIssueRepository;
        this.codeAnalysisRepository = codeAnalysisRepository;
        this.qualityGateRepository = qualityGateRepository;
        this.qualityGateEvaluator = qualityGateEvaluator;
    }

    @Transactional(readOnly = true)
    public List<CodeAnalysisRepository.PrVersion> getPrVersions(Long projectId, Long prNumber) {
        return codeAnalysisRepository.findVersionsByProjectIdAndPrNumberOrderByPrVersionDescIdDesc(projectId, prNumber);
    }

    @Transactional(readOnly = true)
    public Optional<CodeAnalysisRepository.IssueReport> getIssueReport(Long projectId, Long prNumber, int version) {
        return codeAnalysisRepository.findReportByProjectIdAndPrNumberAndPrVersion(projectId, prNumber, version);
    }

    @Transactional(readOnly = true)
    public List<IssueDTO> findIssues(Long projectId, String branch, String pullRequestId,
                                     String severity, String type, int prVersion) {
        Long pr = null;
        if (pullRequestId != null && !pullRequestId.isBlank()) {
            try {
                pr = Long.valueOf(pullRequestId);
            } catch (NumberFormatException ignored) {
                // Retain project search for non-numeric internal filters.
            }
        }
        IssueSeverity target = null;
        if (severity != null && !severity.isBlank()) {
            String value = severity.trim().toUpperCase(Locale.ROOT);
            try {
                target = "CRITICAL".equals(value) ? IssueSeverity.HIGH : IssueSeverity.valueOf(value);
            } catch (IllegalArgumentException ignored) {
                // Unknown severities leave this filter unset.
            }
        }
        String category = type == null || type.isBlank() ? null
                : type.trim().toUpperCase(Locale.ROOT).replace(" ", "_").replace("-", "_");
        return issueRepository.findIssueRows(projectId, branch == null || branch.isBlank() ? null : branch,
                pr, prVersion, target, category).stream().map(AnalysisService::toIssue).toList();
    }

    @Transactional(readOnly = true)
    public Optional<IssueDTO> findIssueById(Long projectId, Long issueId) {
        return issueRepository.findIssueRow(projectId, issueId).map(AnalysisService::toIssue);
    }

    private static IssueDTO toIssue(CodeAnalysisIssueRepository.IssueRow row) {
        return IssueDTO.fromIssue(row.getIssue(), row.getAnalysisId(), row.getBranchName(), row.getPrNumber(), row.getCommitHash());
    }

    public IssueStatusUpdateResponse updateIssueStatus(Project project, Long id, IssueStatusUpdateRequest request) {
        return updateStatuses(project, List.of(id), request)
                .getOrDefault(id, IssueStatusUpdateResponse.failure(id, "Issue not found"));
    }

    public BulkStatusUpdateResponse updateIssueStatuses(Project project, BulkStatusUpdateRequest request) {
        var updated = updateStatuses(project, request.issueIds(),
                new IssueStatusUpdateRequest(request.isResolved(), request.comment()));
        return BulkStatusUpdateResponse.from(request, updated.keySet());
    }

    private Map<Long, IssueStatusUpdateResponse> updateStatuses(Project project, List<Long> ids,
                                                               IssueStatusUpdateRequest request) {
        boolean resolved = request.isResolved();
        if (ids.isEmpty()) return Map.of();
        Long projectId = project.getId();
        var issues = issueRepository.findForStatusUpdate(projectId, ids);
        if (issues.isEmpty()) return Map.of();

        // Only read the proxy ID. Loading an analysis also loads its potentially large saved change graph.
        var byAnalysis = issues.stream().collect(Collectors.groupingBy(i -> i.getAnalysis().getId()));
        var reports = codeAnalysisRepository.lockForStatusUpdate(projectId, List.copyOf(byAnalysis.keySet()));
        var branchIssues = branchIssueRepository.findForOriginStatusUpdate(projectId,
                issues.stream().map(CodeAnalysisIssue::getId).toList());
        var now = OffsetDateTime.now();
        for (var issue : issues) {
            issue.setResolved(resolved);
            issue.setManualStatusResolved(resolved);
            issue.setManualStatusUpdatedAt(now);
            issue.setResolvedAt(resolved ? now : null);
            issue.setResolvedBy(resolved ? "manual" : null);
            if (resolved) {
                if (request.comment() != null && !request.comment().isBlank()) issue.setResolvedDescription(request.comment());
                if (request.resolvedByPr() != null) issue.setResolvedByPr(request.resolvedByPr());
                if (request.resolvedCommitHash() != null && !request.resolvedCommitHash().isBlank()) {
                    issue.setResolvedCommitHash(request.resolvedCommitHash());
                }
            } else {
                issue.setResolvedDescription(null);
                issue.setResolvedByPr(null);
                issue.setResolvedCommitHash(null);
                issue.setResolvedAnalysisId(null);
            }
        }
        updateBranchCopies(branchIssues, request, now);

        var gate = getQualityGateForProject(project);
        var updated = new HashMap<Long, IssueStatusUpdateResponse>();
        for (var report : reports) {
            Long analysisId = report.getId();
            var counts = IssueCounts.fromGroups(issueRepository.countForAnalysis(projectId, analysisId));
            var result = gate == null ? report.getAnalysisResult()
                    : qualityGateEvaluator.evaluateCounts(projectId, analysisId, report.getStatus(), gate, counts).result();
            int high = counts.bySeverity(IssueSeverity.HIGH);
            int medium = counts.bySeverity(IssueSeverity.MEDIUM);
            int low = counts.bySeverity(IssueSeverity.LOW);
            int info = counts.bySeverity(IssueSeverity.INFO);
            codeAnalysisRepository.updateIssueCounts(projectId, analysisId, counts.open(), high, medium, low, info,
                    counts.resolved(), result, now);
            for (var issue : byAnalysis.get(analysisId)) {
                updated.put(issue.getId(), IssueStatusUpdateResponse.success(issue.getId(), resolved, analysisId,
                        result, counts.open(), high, medium, low, info, counts.resolved()));
            }
        }
        log.info("Updated {} issues in {} analyses with {} branch copies for project {}",
                updated.size(), reports.size(), branchIssues.size(), projectId);
        return updated;
    }

    public IssueStatusUpdateResponse updateBranchIssueStatus(Long projectId, Long id, IssueStatusUpdateRequest request) {
        var issues = branchIssueRepository.findProjectIssuesByIds(projectId, List.of(id));
        if (issues.isEmpty()) return IssueStatusUpdateResponse.failure(id, "Branch issue not found");
        updateBranchCopies(issues, request, OffsetDateTime.now());
        var branch = issues.get(0).getBranch();
        return IssueStatusUpdateResponse.success(id, request.isResolved(), null, null, branch.getTotalIssues(),
                branch.getHighSeverityCount(), branch.getMediumSeverityCount(), branch.getLowSeverityCount(),
                branch.getInfoSeverityCount(), branch.getResolvedCount());
    }

    public BulkStatusUpdateResponse updateBranchIssueStatuses(Long projectId, BulkStatusUpdateRequest request) {
        var issues = branchIssueRepository.findProjectIssuesByIds(projectId, request.issueIds());
        updateBranchCopies(issues, new IssueStatusUpdateRequest(request.isResolved(), request.comment()), OffsetDateTime.now());
        return BulkStatusUpdateResponse.from(request, issues.stream().map(BranchIssue::getId).collect(Collectors.toSet()));
    }

    private void updateBranchCopies(List<BranchIssue> issues, IssueStatusUpdateRequest request, OffsetDateTime now) {
        for (var issue : issues) {
            issue.setResolved(request.isResolved());
            issue.setResolvedAt(request.isResolved() ? now : null);
            issue.setResolvedBy(request.isResolved() ? "manual" : null);
            if (request.isResolved()) {
                if (request.comment() != null && !request.comment().isBlank()) issue.setResolvedDescription(request.comment());
                if (request.resolvedByPr() != null) issue.setResolvedInPrNumber(request.resolvedByPr());
                if (request.resolvedCommitHash() != null && !request.resolvedCommitHash().isBlank()) {
                    issue.setResolvedInCommitHash(request.resolvedCommitHash());
                }
            } else {
                issue.setResolvedDescription(null);
                issue.setResolvedInPrNumber(null);
                issue.setResolvedInCommitHash(null);
            }
        }
        // Flush managed issue rows with their optimistic version checks before reading grouped counts.
        branchIssueRepository.flush();
        issues.stream().map(BranchIssue::getBranch).distinct().forEach(branch ->
                branch.updateIssueCounts(IssueCounts.fromGroups(
                        branchIssueRepository.countByBranchIdGroupedByStatusSeverityAndCategory(branch.getId()))));
    }

    private QualityGate getQualityGateForProject(Project project) {
        var workspace = project.getWorkspace();
        if (workspace == null) return null;
        var assigned = project.getQualityGate();
        if (assigned != null) {
            var gate = qualityGateRepository.findByIdAndWorkspaceId(assigned.getId(), workspace.getId());
            if (gate.isPresent() && gate.get().isActive()) return gate.get();
        }
        return qualityGateRepository.findDefaultWithConditions(workspace.getId()).orElse(null);
    }
}
