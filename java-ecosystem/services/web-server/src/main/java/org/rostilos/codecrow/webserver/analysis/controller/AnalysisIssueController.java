package org.rostilos.codecrow.webserver.analysis.controller;

import org.rostilos.codecrow.core.dto.analysis.issue.IssueDTO;
import org.rostilos.codecrow.core.dto.analysis.issue.IssuesSummaryDTO;
import org.rostilos.codecrow.core.model.codeanalysis.AnalysisStatus;
import org.rostilos.codecrow.core.model.project.Project;
import org.rostilos.codecrow.core.model.workspace.Workspace;
import org.rostilos.codecrow.core.persistence.repository.codeanalysis.CodeAnalysisRepository.PrVersion;
import org.rostilos.codecrow.security.annotations.IsWorkspaceMember;
import org.rostilos.codecrow.security.annotations.IsWorkspaceReviewer;
import org.rostilos.codecrow.webserver.analysis.dto.request.IssueStatusUpdateRequest;
import org.rostilos.codecrow.webserver.analysis.dto.response.AnalysisIssueResponse;
import org.rostilos.codecrow.webserver.analysis.dto.response.IssueStatusUpdateResponse;
import org.rostilos.codecrow.webserver.analysis.service.AnalysisService;
import org.rostilos.codecrow.webserver.project.service.ProjectService;
import org.rostilos.codecrow.webserver.workspace.service.WorkspaceService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@CrossOrigin(origins = "*", maxAge = 3600)
@RestController
@RequestMapping("/api/{workspaceSlug}/project/{projectNamespace}/analysis/issues")
public class AnalysisIssueController {

    private final AnalysisService analysisService;
    private final ProjectService projectService;
    private final WorkspaceService workspaceService;

    public AnalysisIssueController(
            AnalysisService analysisService,
            ProjectService projectService,
            WorkspaceService workspaceService
    ) {
        this.analysisService = analysisService;
        this.projectService = projectService;
        this.workspaceService = workspaceService;
    }

    /**
     * GET /{workspaceId}/api/project/{projectId}/analysis/issues
     * Query params: ?branch={branch}&pullRequestId={prId}&severity={critical|high|medium|low|info}&type={security|quality|performance|style}
     */
    @GetMapping
    @IsWorkspaceMember
    public ResponseEntity<AnalysisIssueResponse> listIssues(
            @PathVariable String workspaceSlug,
            @PathVariable String projectNamespace,
            @RequestParam(name = "branch", required = false) String branch,
            @RequestParam(name = "pullRequestId", required = false) String pullRequestId,
            @RequestParam(name = "severity", required = false) String severity,
            @RequestParam(name = "type", required = false) String type,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "pageSize", defaultValue = "50") int pageSize,
            @RequestParam(name = "prVersion", defaultValue = "0") int prVersion
    ) {
        AnalysisIssueResponse resp = new AnalysisIssueResponse();
        Workspace workspace = workspaceService.getWorkspaceBySlug(workspaceSlug);
        Project project = projectService.getProjectByWorkspaceAndNamespace(workspace.getId(), projectNamespace);

        int versionToFetch = prVersion;
        if (pullRequestId != null && !pullRequestId.isBlank()) {
            Long prNumber = Long.valueOf(pullRequestId);
            var prAnalyses = analysisService.getPrVersions(project.getId(), prNumber);
            List<Integer> availableVersions = prAnalyses.stream()
                    .map(PrVersion::getPrVersion).filter(java.util.Objects::nonNull).distinct().toList();
            resp.setAvailableVersions(availableVersions);
            resp.setPartialVersions(prAnalyses.stream()
                    .filter(analysis -> analysis.getStatus() == AnalysisStatus.PARTIAL)
                    .map(PrVersion::getPrVersion).filter(java.util.Objects::nonNull).distinct().toList());
            int maxVersion = availableVersions.isEmpty() ? 0 : availableVersions.get(0);
            resp.setMaxVersion(maxVersion);
            
            // Fetch the analysis comment/summary and commit hash for the specific version
            versionToFetch = availableVersions.contains(prVersion) ? prVersion : maxVersion;
            resp.setCurrentVersion(versionToFetch);
            
            analysisService.getIssueReport(project.getId(), prNumber, versionToFetch).ifPresent(analysis -> {
                resp.setAnalysisSummary(analysis.getComment());
                resp.setCommitHash(analysis.getCommitHash());
                resp.setAnalysisStatus(analysis.getStatus());
            });
        }
        var issues = analysisService.findIssues(project.getId(), branch, pullRequestId, severity, type, versionToFetch);
        resp.setIssues(issues);
        resp.setSummary(IssuesSummaryDTO.fromIssuesDTOs(issues));
        return ResponseEntity.ok(resp);
    }

    @GetMapping("/{issueId}")
    @IsWorkspaceMember
    public ResponseEntity<IssueDTO> getIssueById(
            @PathVariable Long issueId,
            @PathVariable String workspaceSlug,
            @PathVariable String projectNamespace
    ) {
        // First validate that the project belongs to the workspace
        Workspace workspace = workspaceService.getWorkspaceBySlug(workspaceSlug);
        Project project = projectService.getProjectByWorkspaceAndNamespace(workspace.getId(), projectNamespace);
        
        if (project == null) {
            return ResponseEntity.notFound().build();
        }

        return ResponseEntity.of(analysisService.findIssueById(project.getId(), issueId));
    }

    @PutMapping("/{issueId}/status")
    @IsWorkspaceReviewer
    public ResponseEntity<HttpStatus> updateIssueStatus(
            @PathVariable String workspaceSlug,
            @PathVariable String projectNamespace,
            @PathVariable Long issueId,
            @RequestBody IssueStatusUpdateRequest request
    ) {
        // Validate workspace and project
        Workspace workspace = workspaceService.getWorkspaceBySlug(workspaceSlug);
        Project project = projectService.getProjectByWorkspaceAndNamespace(workspace.getId(), projectNamespace);
        
        if (project == null) {
            return ResponseEntity.notFound().build();
        }
        
        IssueStatusUpdateResponse response = analysisService.updateIssueStatus(
                project, issueId, request);
        return response.success() ? new ResponseEntity<>(HttpStatus.NO_CONTENT) : new ResponseEntity<>(HttpStatus.NOT_FOUND);
    }
}
