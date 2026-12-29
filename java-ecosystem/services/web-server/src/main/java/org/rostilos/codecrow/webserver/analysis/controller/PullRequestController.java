package org.rostilos.codecrow.webserver.analysis.controller;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import jakarta.validation.Valid;
import org.rostilos.codecrow.core.model.workspace.Workspace;
import org.rostilos.codecrow.core.model.reconcile.ReconcileTask;
import org.rostilos.codecrow.core.model.reconcile.ReconcileTaskStatus;
import org.rostilos.codecrow.core.persistence.repository.reconcile.ReconcileTaskRepository;
import org.rostilos.codecrow.core.persistence.repository.pullrequest.PullRequestRepository;
import org.rostilos.codecrow.core.service.QaDocDocumentService;
import org.rostilos.codecrow.security.annotations.HasOwnerOrAdminRights;
import org.rostilos.codecrow.security.annotations.IsWorkspaceReviewer;
import org.rostilos.codecrow.security.annotations.IsWorkspaceMember;
import org.rostilos.codecrow.webserver.analysis.dto.request.IssueStatusUpdateRequest;
import org.rostilos.codecrow.webserver.analysis.dto.request.BulkStatusUpdateRequest;
import org.rostilos.codecrow.webserver.analysis.dto.response.BulkStatusUpdateResponse;
import org.rostilos.codecrow.webserver.analysis.dto.response.IssueStatusUpdateResponse;
import org.rostilos.codecrow.webserver.analysis.dto.response.QaDocDocumentResponse;
import org.rostilos.codecrow.webserver.analysis.service.AnalysisService;
import org.rostilos.codecrow.webserver.analysis.service.PrChangeGraphService;
import org.rostilos.codecrow.webserver.project.service.ProjectService;
import org.rostilos.codecrow.webserver.workspace.service.WorkspaceService;
import org.rostilos.codecrow.core.model.project.Project;
import org.rostilos.codecrow.core.persistence.repository.branch.BranchRepository;
import org.rostilos.codecrow.core.persistence.repository.branch.BranchIssueRepository;
import org.rostilos.codecrow.core.model.branch.Branch;
import org.rostilos.codecrow.core.model.branch.BranchIssue;
import org.rostilos.codecrow.core.dto.analysis.issue.IssueDTO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Slice;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.rostilos.codecrow.core.dto.pullrequest.PullRequestDTO;

@CrossOrigin(origins = "*", maxAge = 3600)
@RestController
@IsWorkspaceMember
@RequestMapping("/api/{workspaceSlug}/project/{projectNamespace}/pull-requests")
public class PullRequestController {
    @org.springframework.beans.factory.annotation.Autowired
    private org.rostilos.codecrow.core.service.ProjectFeaturePolicy featurePolicy =
            new org.rostilos.codecrow.core.service.ProjectFeaturePolicy();


    private static final Logger log = LoggerFactory.getLogger(PullRequestController.class);

    private final PullRequestRepository pullRequestRepository;
    private final ProjectService projectService;
    private final WorkspaceService workspaceService;
    private final BranchRepository branchRepository;
    private final BranchIssueRepository branchIssueRepository;
    private final ReconcileTaskRepository reconcileTaskRepository;
    private final QaDocDocumentService qaDocDocumentService;
    private final PrChangeGraphService changeGraphs;
    private final AnalysisService analysisService;

    public PullRequestController(PullRequestRepository pullRequestRepository, ProjectService projectService,
                                 WorkspaceService workspaceService, BranchRepository branchRepository,
                                 BranchIssueRepository branchIssueRepository,
                                 ReconcileTaskRepository reconcileTaskRepository,
                                 QaDocDocumentService qaDocDocumentService,
                                 PrChangeGraphService changeGraphs, AnalysisService analysisService) {
        this.pullRequestRepository = pullRequestRepository;
        this.projectService = projectService;
        this.workspaceService = workspaceService;
        this.branchRepository = branchRepository;
        this.branchIssueRepository = branchIssueRepository;
        this.reconcileTaskRepository = reconcileTaskRepository;
        this.qaDocDocumentService = qaDocDocumentService;
        this.changeGraphs = changeGraphs;
        this.analysisService = analysisService;
    }

    @GetMapping("/{prNumber}/changed-areas")
    public ResponseEntity<PrChangeGraphService.Result> changedAreas(
            @PathVariable String workspaceSlug, @PathVariable String projectNamespace,
            @PathVariable Long prNumber, @RequestParam(required = false) Integer prVersion,
            @RequestParam(required = false) Integer offset) {
        Workspace workspace = workspaceService.getWorkspaceBySlug(workspaceSlug);
        Project project = projectService.getProjectByWorkspaceAndNamespace(workspace.getId(), projectNamespace);
        return ResponseEntity.of(changeGraphs.find(project.getId(), prNumber, prVersion, offset));
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> listPullRequests(
            @PathVariable String workspaceSlug,
            @PathVariable String projectNamespace,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "pageSize", defaultValue = "20") int pageSize,
            @RequestParam(defaultValue = "") String search,
            @RequestParam(required = false) Long prId,
            @RequestParam(required = false) Long prNumber
    ) {
        Workspace workspace = workspaceService.getWorkspaceBySlug(workspaceSlug);
        Project project = projectService.getProjectByWorkspaceAndNamespace(workspace.getId(), projectNamespace);
        Long projectId = project.getId();

        String term = search.strip().toLowerCase(Locale.ROOT);
        if (term.startsWith("#")) {
            term = term.substring(1);
        }
        PageRequest pageable = pageRequest(page, pageSize);
        Page<PullRequestDTO> prPage = pullRequestRepository.searchProjectPullRequests(
                projectId, term, prId, prNumber, pageable);

        Map<String, Object> response = new HashMap<>();
        response.put("content", prPage.getContent());
        response.put("totalElements", prPage.getTotalElements());
        response.put("totalPages", prPage.getTotalPages());
        response.put("currentPage", pageable.getPageNumber() + 1);
        response.put("pageSize", pageable.getPageSize());

        return new ResponseEntity<>(response, HttpStatus.OK);
    }

    @GetMapping("/branch-options")
    public ResponseEntity<BranchOptions> listBranchOptions(
            @PathVariable String workspaceSlug,
            @PathVariable String projectNamespace,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int pageSize,
            @RequestParam(defaultValue = "") String search
    ) {
        Workspace workspace = workspaceService.getWorkspaceBySlug(workspaceSlug);
        Project project = projectService.getProjectByWorkspaceAndNamespace(workspace.getId(), projectNamespace);
        String defaultBranch = Optional.ofNullable(project.getDefaultBranch()).map(Branch::getBranchName).orElse("");
        Slice<String> names = branchRepository.searchProjectBranchNames(
                project.getId(), search.strip().toLowerCase(Locale.ROOT), defaultBranch, pageRequest(page, pageSize));
        Map<String, String> results = names.isEmpty() ? Map.of() :
                pullRequestRepository.findBranchResults(project.getId(), names.getContent()).stream()
                        .collect(Collectors.toMap(PullRequestRepository.BranchResult::getBranchName,
                                PullRequestRepository.BranchResult::getAnalysisResult));
        return ResponseEntity.ok(new BranchOptions(names.getContent().stream()
                .map(name -> new BranchOption(name, results.get(name)))
                .toList(), names.hasNext()));
    }

    private static PageRequest pageRequest(int page, int pageSize) {
        return PageRequest.of(Math.max(1, page) - 1, Math.max(1, Math.min(pageSize, 200)));
    }

    public record BranchOption(String name, String analysisResult) {}
    public record BranchOptions(List<BranchOption> content, boolean hasNext) {}

    @GetMapping("/{prNumber}/qa-doc")
    public ResponseEntity<QaDocDocumentResponse> getLatestQaDoc(
            @PathVariable String workspaceSlug,
            @PathVariable String projectNamespace,
            @PathVariable Long prNumber
    ) {
        Workspace workspace = workspaceService.getWorkspaceBySlug(workspaceSlug);
        Project project = projectService.getProjectByWorkspaceAndNamespace(workspace.getId(), projectNamespace);

        featurePolicy.requireQaDocumentation(project);
        return ResponseEntity.ok(
                qaDocDocumentService.findLatestDocument(project.getId(), prNumber)
                        .map(QaDocDocumentResponse::fromDocument)
                        .orElseGet(() -> QaDocDocumentResponse.missing(prNumber))
        );
    }

    @GetMapping("/by-branch")
    public ResponseEntity<Map<String, List<PullRequestDTO>>> listPullRequestsByBranch(
            @PathVariable String workspaceSlug,
            @PathVariable String projectNamespace
    ) {
        Workspace workspace = workspaceService.getWorkspaceBySlug(workspaceSlug);
        Project project = projectService.getProjectByWorkspaceAndNamespace(workspace.getId(), projectNamespace);
        Long projectId = project.getId();

        Map<String, List<PullRequestDTO>> grouped = pullRequestRepository
                .searchProjectPullRequests(projectId, "", null, null, org.springframework.data.domain.Pageable.unpaged())
                .stream().collect(Collectors.groupingBy(
                        pr -> pr.targetBranchName() == null ? "unknown" : pr.targetBranchName()));

        for (String branchName : branchRepository.findAnalyzedBranchNames(projectId)) {
            if (!grouped.containsKey(branchName)) {
                grouped.put(branchName, Collections.emptyList());
            }
        }

        return new ResponseEntity<>(grouped, HttpStatus.OK);
    }

    @GetMapping("/branches/issues")
    public ResponseEntity<Map<String, Object>> listBranchIssues(
            @PathVariable String workspaceSlug,
            @PathVariable String projectNamespace,
            @RequestParam String branchName,
            @RequestParam(required = false, defaultValue = "open") String status,
            @RequestParam(required = false) String severity,
            @RequestParam(required = false) String category,
            @RequestParam(required = false) String filePath,
            @RequestParam(required = false) String dateFrom,
            @RequestParam(required = false) String dateTo,
            @RequestParam(required = false) String author,
            @RequestParam(required = false, defaultValue = "1") int page,
            @RequestParam(required = false, defaultValue = "50") int pageSize
    ) {
        Workspace workspace = workspaceService.getWorkspaceBySlug(workspaceSlug);
        Project project = projectService.getProjectByWorkspaceAndNamespace(workspace.getId(), projectNamespace);
        var branchOpt = branchRepository.findByProjectIdAndBranchName(project.getId(), branchName);
        if (branchOpt.isEmpty()) {
            return ResponseEntity.ok(Map.of(
                "issues", List.of(),
                "total", 0,
                "page", page,
                "pageSize", pageSize
            ));
        }
        Branch branch = branchOpt.get();
        
        // Normalize filter values
        String normalizedStatus = (status == null || status.isBlank()) ? "open" : status.toLowerCase();
        String normalizedSeverity = (severity == null || severity.isBlank() || "ALL".equalsIgnoreCase(severity)) ? null : severity.toUpperCase();
        String normalizedCategory = (category == null || category.isBlank() || "ALL".equalsIgnoreCase(category)) ? null : category.toUpperCase();
        String normalizedFilePath = (filePath == null || filePath.isBlank()) ? "" : filePath.toLowerCase(Locale.ROOT);
        String normalizedAuthor = (author == null || author.isBlank() || "ALL".equalsIgnoreCase(author)) ? "" : author.toLowerCase(Locale.ROOT);
        
        // Parse date filters
        java.time.OffsetDateTime parsedDateFrom = null;
        java.time.OffsetDateTime parsedDateTo = null;
        if (dateFrom != null && !dateFrom.isBlank()) {
            try {
                parsedDateFrom = java.time.OffsetDateTime.parse(dateFrom);
            } catch (Exception e) {
                try {
                    parsedDateFrom = java.time.LocalDate.parse(dateFrom).atStartOfDay().atOffset(java.time.ZoneOffset.UTC);
                } catch (Exception ignored) {}
            }
        }
        if (dateTo != null && !dateTo.isBlank()) {
            try {
                parsedDateTo = java.time.OffsetDateTime.parse(dateTo);
            } catch (Exception e) {
                try {
                    parsedDateTo = java.time.LocalDate.parse(dateTo).atTime(23, 59, 59).atOffset(java.time.ZoneOffset.UTC);
                } catch (Exception ignored) {}
            }
        }

        Boolean resolved = switch (normalizedStatus) {
            case "open" -> false;
            case "resolved" -> true;
            default -> null;
        };
        var issues = branchIssueRepository.searchBranchIssues(project.getId(), branch.getId(), resolved,
                normalizedSeverity, normalizedCategory, normalizedFilePath, normalizedAuthor, parsedDateFrom, parsedDateTo,
                PageRequest.of(page - 1, pageSize));
        return ResponseEntity.ok(Map.of("issues", issues.map(IssueDTO::fromBranchIssue).getContent(),
                "total", issues.getTotalElements(), "page", page, "pageSize", pageSize));
    }

    // ────────────────────────────────────────────────────────────────────────
    //  Branch-issue–specific endpoints (operate on BranchIssue directly)
    // ────────────────────────────────────────────────────────────────────────

    /**
     * GET  /branches/issues/{issueId}
     * <p>
     * Fetch a single {@link BranchIssue} by its own primary key.
     * Returns the same {@link IssueDTO} shape as the PR-level endpoint so
     * the frontend can consume them identically.
     */
    @GetMapping("/branches/issues/{issueId}")
    public ResponseEntity<IssueDTO> getBranchIssueById(
            @PathVariable String workspaceSlug,
            @PathVariable String projectNamespace,
            @PathVariable Long issueId
    ) {
        Workspace workspace = workspaceService.getWorkspaceBySlug(workspaceSlug);
        Project project = projectService.getProjectByWorkspaceAndNamespace(workspace.getId(), projectNamespace);

        return ResponseEntity.of(branchIssueRepository.findProjectIssuesByIds(project.getId(), List.of(issueId))
                .stream().findFirst().map(IssueDTO::fromBranchIssue));
    }

    /**
     * PUT  /branches/issues/{issueId}/status
     * <p>
     * Resolve or re-open a single {@link BranchIssue}.
     * This is a <b>branch-local</b> operation — the origin
     * {@code CodeAnalysisIssue} is intentionally <b>NOT</b> mutated
     * so that PR-level historical data stays immutable.
     * <p>
     * After updating the issue, the parent {@link Branch} aggregate
     * counts are refreshed and persisted.
     */
    @PutMapping("/branches/issues/{issueId}/status")
    @IsWorkspaceReviewer
    public ResponseEntity<IssueStatusUpdateResponse> updateBranchIssueStatus(
            @PathVariable String workspaceSlug,
            @PathVariable String projectNamespace,
            @PathVariable Long issueId,
            @RequestBody IssueStatusUpdateRequest request
    ) {
        Workspace workspace = workspaceService.getWorkspaceBySlug(workspaceSlug);
        Project project = projectService.getProjectByWorkspaceAndNamespace(workspace.getId(), projectNamespace);

        return ResponseEntity.ok(analysisService.updateBranchIssueStatus(project.getId(), issueId, request));
    }

    /**
     * PUT  /branches/issues/bulk-status
     * <p>
     * Bulk resolve or re-open multiple {@link BranchIssue} records.
     * This is a <b>branch-local</b> operation — origin
     * {@code CodeAnalysisIssue} records are intentionally <b>NOT</b> mutated.
     */
    @PutMapping("/branches/issues/bulk-status")
    @IsWorkspaceReviewer
    public ResponseEntity<BulkStatusUpdateResponse> bulkUpdateBranchIssueStatus(
            @PathVariable String workspaceSlug,
            @PathVariable String projectNamespace,
            @Valid @RequestBody BulkStatusUpdateRequest request
    ) {
        Workspace workspace = workspaceService.getWorkspaceBySlug(workspaceSlug);
        Project project = projectService.getProjectByWorkspaceAndNamespace(workspace.getId(), projectNamespace);
        return ResponseEntity.ok(analysisService.updateBranchIssueStatuses(project.getId(), request));
    }

    /**
     * POST  /branches/issues/full-reconcile
     * <p>
     * Queue a full reconciliation of ALL unresolved branch issues.
     * Creates a {@link ReconcileTask} row with status PENDING.
     * The pipeline-agent scheduler picks it up and executes the actual reconciliation.
     * <p>
     * Returns immediately with a task ID that can be polled via the status endpoint.
     */
    @PostMapping("/branches/issues/full-reconcile")
    @HasOwnerOrAdminRights
    public ResponseEntity<Map<String, Object>> fullReconcileBranchIssues(
            @PathVariable String workspaceSlug,
            @PathVariable String projectNamespace,
            @RequestParam String branchName
    ) {
        Workspace workspace = workspaceService.getWorkspaceBySlug(workspaceSlug);
        Project project = projectService.getProjectByWorkspaceAndNamespace(workspace.getId(), projectNamespace);

        // Reject if there is already a PENDING or IN_PROGRESS task for this branch
        List<ReconcileTask> activeTasks = reconcileTaskRepository.findActiveTasksForBranch(
                project.getId(), branchName);
        if (!activeTasks.isEmpty()) {
            ReconcileTask existing = activeTasks.get(0);
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of(
                            "status", existing.getStatus().name(),
                            "taskId", existing.getExternalId(),
                            "message", "A reconciliation task is already " + existing.getStatus().name().toLowerCase()
                                    + " for this branch"));
        }

        ReconcileTask task = new ReconcileTask();
        task.setProjectId(project.getId());
        task.setBranchName(branchName);
        reconcileTaskRepository.save(task);

        log.info("Queued full-reconcile task {} for project={}, branch='{}'",
                task.getExternalId(), project.getId(), branchName);

        return ResponseEntity.accepted().body(Map.of(
                "status", "PENDING",
                "taskId", task.getExternalId(),
                "message", "Full reconciliation task queued — the pipeline agent will process it shortly"));
    }

    /**
     * GET  /branches/issues/full-reconcile/status?taskId=...
     * <p>
     * Poll the status of a previously queued reconciliation task.
     */
    @GetMapping("/branches/issues/full-reconcile/status")
    public ResponseEntity<Map<String, Object>> getReconcileTaskStatus(
            @PathVariable String workspaceSlug,
            @PathVariable String projectNamespace,
            @RequestParam String taskId
    ) {
        Workspace workspace = workspaceService.getWorkspaceBySlug(workspaceSlug);
        Project project = projectService.getProjectByWorkspaceAndNamespace(workspace.getId(), projectNamespace);

        Optional<ReconcileTask> optTask = reconcileTaskRepository.findByExternalId(taskId);
        if (optTask.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("status", "error", "message", "Task not found"));
        }

        ReconcileTask task = optTask.get();
        if (!project.getId().equals(task.getProjectId())) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("status", "error", "message", "Task not found"));
        }

        Map<String, Object> response = new HashMap<>();
        response.put("status", task.getStatus().name());
        response.put("taskId", task.getExternalId());
        response.put("branchName", task.getBranchName());
        response.put("createdAt", task.getCreatedAt().toString());

        if (task.getStartedAt() != null) {
            response.put("startedAt", task.getStartedAt().toString());
        }
        if (task.getCompletedAt() != null) {
            response.put("completedAt", task.getCompletedAt().toString());
        }
        if (task.getTotalIssues() != null) {
            response.put("totalIssues", task.getTotalIssues());
            response.put("resolvedIssues", task.getResolvedIssues());
            response.put("filesChecked", task.getFilesChecked());
        }
        if (task.getResultMessage() != null) {
            response.put("message", task.getResultMessage());
        }
        if (task.getErrorMessage() != null) {
            response.put("error", task.getErrorMessage());
        }

        return ResponseEntity.ok(response);
    }

    public static class UpdatePullRequestStatusRequest {
        private String status; // approved|changes_requested|merged|closed
        private String comment;

        public UpdatePullRequestStatusRequest() {
        }

        public String getStatus() {
            return status;
        }

        public void setStatus(String status) {
            this.status = status;
        }

        public String getComment() {
            return comment;
        }

        public void setComment(String comment) {
            this.comment = comment;
        }
    }
}
