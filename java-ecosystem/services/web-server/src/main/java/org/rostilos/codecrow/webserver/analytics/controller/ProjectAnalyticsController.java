package org.rostilos.codecrow.webserver.analytics.controller;

import org.rostilos.codecrow.core.model.codeanalysis.CodeAnalysis;
import org.rostilos.codecrow.core.model.codeanalysis.AnalysisStatus;
import org.rostilos.codecrow.core.model.codeanalysis.CodeAnalysisIssue;
import org.rostilos.codecrow.core.model.codeanalysis.IssueSeverity;
import org.rostilos.codecrow.core.persistence.repository.codeanalysis.CodeAnalysisIssueRepository;
import org.rostilos.codecrow.core.persistence.repository.codeanalysis.CodeAnalysisRepository;
import org.rostilos.codecrow.security.annotations.IsWorkspaceReviewer;
import org.rostilos.codecrow.security.annotations.IsWorkspaceMember;
import org.rostilos.codecrow.webserver.analysis.dto.response.AnalysesHistoryResponse;
import org.rostilos.codecrow.webserver.analysis.dto.response.AnalysisReportResponse;
import org.rostilos.codecrow.webserver.analysis.dto.response.IssueStatusUpdateResponse;
import org.rostilos.codecrow.webserver.analysis.service.AnalysisService;
import org.rostilos.codecrow.webserver.analytics.service.ProjectAnalyticsService;
import org.rostilos.codecrow.webserver.project.service.ProjectService;
import org.rostilos.codecrow.core.model.project.Project;
import org.rostilos.codecrow.core.service.CodeAnalysisService;
import org.rostilos.codecrow.webserver.workspace.service.WorkspaceService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@CrossOrigin(origins = "*", maxAge = 3600)
@RestController
@IsWorkspaceMember
@RequestMapping("/api/{workspaceSlug}/projects/{projectNamespace}/analysis")
public class ProjectAnalyticsController {

    private final AnalysisService analysisService;
    private final ProjectService projectService;
    private final WorkspaceService workspaceService;
    private final ProjectAnalyticsService projectAnalyticsService;
    private final CodeAnalysisRepository codeAnalysisRepository;
    private final CodeAnalysisIssueRepository codeAnalysisIssueRepository;

    public ProjectAnalyticsController(
            AnalysisService analysisService,
            ProjectService projectService,
            WorkspaceService workspaceService,
            ProjectAnalyticsService projectAnalyticsService,
            CodeAnalysisRepository codeAnalysisRepository,
            CodeAnalysisIssueRepository codeAnalysisIssueRepository
    ) {
        this.analysisService = analysisService;
        this.projectService = projectService;
        this.workspaceService = workspaceService;
        this.projectAnalyticsService = projectAnalyticsService;
        this.codeAnalysisRepository = codeAnalysisRepository;
        this.codeAnalysisIssueRepository = codeAnalysisIssueRepository;
    }

    /**
     * GET /api/{workspaceId}/projects/{projectId}/analysis/summary
     * Query params: ?branch={branch}
     * Response:
     * {
     *   totalIssues: number,
     *   criticalIssues: number,
     *   highIssues: number,
     *   mediumIssues: number,
     *   lowIssues: number,
     *   lastAnalysisDate?: string
     * }
     */
    @GetMapping("/summary")
    public ResponseEntity<ProjectSummaryResponse> getProjectSummary(
            @PathVariable String workspaceSlug,
            @PathVariable String projectNamespace,
            @RequestParam(name = "branch", required = false) String branch
    ) {
        Long workspaceId = workspaceService.getWorkspaceBySlug(workspaceSlug).getId();
        Project project = projectService.getProjectByWorkspaceAndNamespace(workspaceId, projectNamespace);
        Long projectId = project.getId();

        ProjectSummaryResponse resp = new ProjectSummaryResponse();

        if (branch != null && !branch.isBlank()) {
            org.rostilos.codecrow.core.service.BranchService.BranchStats stats = projectAnalyticsService.getBranchStats(projectId, branch);
            resp.setTotalIssues((int) stats.getTotalIssues());
            resp.setCriticalIssues((int) stats.getHighSeverityCount());
            resp.setHighIssues((int) stats.getHighSeverityCount());
            resp.setMediumIssues((int) stats.getMediumSeverityCount());
            resp.setLowIssues((int) stats.getLowSeverityCount());
            if (stats.getLastAnalysisDate() != null) {
                resp.setLastAnalysisDate(stats.getLastAnalysisDate().toString());
            }
        } else {
            CodeAnalysisService.AnalysisStats stats = projectAnalyticsService.getProjectStats(projectId);
            resp.setTotalIssues((int) stats.getTotalIssues());
            resp.setCriticalIssues((int) stats.getHighSeverityCount());
            resp.setHighIssues((int) stats.getHighSeverityCount());
            resp.setMediumIssues((int) stats.getMediumSeverityCount());
            resp.setLowIssues((int) stats.getLowSeverityCount());
            Optional<CodeAnalysis> latest = projectAnalyticsService.findLatestAnalysis(projectId);
            latest.ifPresent(a -> resp.setLastAnalysisDate(a.getUpdatedAt() == null ? null : a.getUpdatedAt().toString()));
        }

        return ResponseEntity.ok(resp);
    }

    /**
     * GET /api/{workspaceId}/projects/{projectId}/analysis/detailed-stats
     * Query params: ?branch={branch}
     * Response shape described in the task — this method builds that shape using available services.
     */
    @GetMapping("/detailed-stats")
    public ResponseEntity<DetailedStatsResponse> getDetailedStats(
            @PathVariable String workspaceSlug,
            @PathVariable String projectNamespace,
            @RequestParam(name = "branch", required = false) String branch,
            @RequestParam(name = "timeframeDays", required = false, defaultValue = "30") int timeframeDays
    ) {
        Long workspaceId = workspaceService.getWorkspaceBySlug(workspaceSlug).getId();
        Project project = projectService.getProjectByWorkspaceAndNamespace(workspaceId, projectNamespace);
        Long projectId = project.getId();

        DetailedStatsResponse resp = new DetailedStatsResponse();

        var history = projectAnalyticsService.getRecentReportAnalyses(projectId, branch);
        resp.setRecentAnalyses(history.stream().map(a -> {
            DetailedStatsResponse.RecentAnalysis recent = new DetailedStatsResponse.RecentAnalysis();
            recent.setDate(a.getCreatedAt() == null ? null : a.getCreatedAt().toString());
            recent.setTotalIssues(a.getTotalIssues());
            recent.setTargetBranch(a.getBranchName());
            recent.setSourceBranch(a.getSourceBranchName());
            recent.setStatus(mapStatus(a.getStatus()));
            return recent;
        }).toList());
        resp.setTrend(projectAnalyticsService.calculateTrend(projectId, branch, timeframeDays));

        if (branch != null && !branch.isBlank()) {
            var stats = projectAnalyticsService.getBranchStats(projectId, branch);

            resp.setTotalIssues((int) stats.getTotalIssues());
            resp.setCriticalIssues((int) stats.getHighSeverityCount());
            resp.setHighIssues((int) stats.getHighSeverityCount());
            resp.setMediumIssues((int) stats.getMediumSeverityCount());
            resp.setLowIssues((int) stats.getLowSeverityCount());
            resp.setInfoIssues((int) stats.getInfoSeverityCount());
            resp.setResolvedIssuesCount((int) stats.getResolvedCount());
            resp.setOpenIssuesCount((int) stats.getTotalIssues());
            resp.setQualityScore(calculateQualityScore(
                (int) stats.getHighSeverityCount(),
                (int) stats.getMediumSeverityCount(),
                (int) stats.getLowSeverityCount()
            ));

            if (stats.getLastAnalysisDate() != null) {
                resp.setLastAnalysisDate(stats.getLastAnalysisDate().toString());
            }

            Map<String, Integer> issuesByType = emptyIssueCategories();
            stats.getCategoryCounts().forEach((category, count) ->
                    issuesByType.put(categoryKey(category.name()), count.intValue()));
            resp.setIssuesByType(issuesByType);

            resp.setTopFiles(stats.getMostProblematicFiles().stream().map(row -> {
                DetailedStatsResponse.TopFile file = new DetailedStatsResponse.TopFile();
                file.setFile((String) row[0]);
                file.setIssues(((Number) row[1]).intValue());
                file.setSeverity(switch (((Number) row[2]).intValue()) {
                    case 3 -> "critical";
                    case 1 -> "low";
                    default -> "medium";
                });
                return file;
            }).toList());

            Map<String, DetailedStatsResponse.BranchStat> branchMap = new HashMap<>();
            DetailedStatsResponse.BranchStat bs = new DetailedStatsResponse.BranchStat();
            bs.setTotalIssues((int) stats.getTotalIssues());
            bs.setLastScan(stats.getLastAnalysisDate() == null ? null : stats.getLastAnalysisDate().toString());
            branchMap.put(branch, bs);
            resp.setBranchStats(branchMap);

        } else {
            // ── Optimized: aggregate queries instead of loading all issues/analyses into memory ──
            CodeAnalysisService.AnalysisStats stats = projectAnalyticsService.getProjectStats(projectId);

            resp.setTotalIssues((int) stats.getTotalIssues());
            resp.setCriticalIssues((int) stats.getHighSeverityCount());
            resp.setHighIssues((int) stats.getHighSeverityCount());
            resp.setMediumIssues((int) stats.getMediumSeverityCount());
            resp.setLowIssues((int) stats.getLowSeverityCount());
            resp.setInfoIssues((int) stats.getInfoSeverityCount());

            // Aggregate COUNT queries — no entity loading
            long resolvedCount = codeAnalysisIssueRepository.countResolvedByProjectId(projectId);
            long openCount = codeAnalysisIssueRepository.countOpenByProjectId(projectId);
            resp.setResolvedIssuesCount((int) resolvedCount);
            resp.setOpenIssuesCount((int) openCount);
            resp.setQualityScore(calculateQualityScore(
                (int) stats.getHighSeverityCount(),
                (int) stats.getMediumSeverityCount(),
                (int) stats.getLowSeverityCount()
            ));

            if (!history.isEmpty() && history.get(0).getUpdatedAt() != null) {
                resp.setLastAnalysisDate(history.get(0).getUpdatedAt().toString());
            }

            Map<String, Integer> issuesByType = emptyIssueCategories();
            for (Object[] row : codeAnalysisIssueRepository.countOpenByProjectIdGroupedByCategory(projectId)) {
                if (row[0] == null) continue;
                issuesByType.put(categoryKey(row[0].toString()), ((Number) row[1]).intValue());
            }
            resp.setIssuesByType(issuesByType);

            // Top files — targeted severity lookup only for the problematic files
            List<DetailedStatsResponse.TopFile> topFiles = new ArrayList<>();
            List<Object[]> problematic = stats.getMostProblematicFiles();
            if (problematic != null && !problematic.isEmpty()) {
                List<String> fileNames = problematic.stream()
                        .filter(r -> r != null && r.length >= 2 && r[0] != null)
                        .map(r -> String.valueOf(r[0]))
                        .toList();

                // Batch query: get severity per file for just these top files
                Map<String, IssueSeverity> highestSeverityByFile = new HashMap<>();
                if (!fileNames.isEmpty()) {
                    for (Object[] row : codeAnalysisIssueRepository.findSeveritiesByProjectIdAndFilePaths(projectId, fileNames)) {
                        String file = (String) row[0];
                        IssueSeverity sev = (IssueSeverity) row[1];
                        IssueSeverity existing = highestSeverityByFile.get(file);
                        if (existing == null || severityRank(sev) < severityRank(existing)) {
                            highestSeverityByFile.put(file, sev);
                        }
                    }
                }

                for (Object[] row : problematic) {
                    if (row == null || row.length < 2) continue;
                    String file = row[0] == null ? "unknown" : String.valueOf(row[0]);
                    int cnt = 0;
                    try {
                        cnt = row[1] instanceof Number ? ((Number) row[1]).intValue() : Integer.parseInt(String.valueOf(row[1]));
                    } catch (Exception ignored) {}
                    DetailedStatsResponse.TopFile tf = new DetailedStatsResponse.TopFile();
                    tf.setFile(file);
                    tf.setIssues(cnt);

                    IssueSeverity maxSev = highestSeverityByFile.get(file);
                    String sev = "medium";
                    if (maxSev != null) {
                        if (maxSev == IssueSeverity.HIGH) sev = "critical";
                        else if (maxSev == IssueSeverity.MEDIUM) sev = "medium";
                        else if (maxSev == IssueSeverity.LOW) sev = "low";
                    }
                    tf.setSeverity(sev);
                    topFiles.add(tf);
                }
            }
            resp.setTopFiles(topFiles);

            // Branch stats — one row per branch from efficient query
            Map<String, DetailedStatsResponse.BranchStat> branchMap = new HashMap<>();
            for (var a : codeAnalysisRepository.findLatestAnalysisPerBranch(projectId)) {
                String branchName = a.getBranchName() == null ? "unknown" : a.getBranchName();
                DetailedStatsResponse.BranchStat bst = new DetailedStatsResponse.BranchStat();
                bst.setTotalIssues(a.getTotalIssues());
                bst.setLastScan(a.getUpdatedAt() == null ? null : a.getUpdatedAt().toString());
                branchMap.put(branchName, bst);
            }
            resp.setBranchStats(branchMap);
        }

        return ResponseEntity.ok(resp);
    }

    /**
     * GET /{workspaceId}/api/project/{projectId}/analysis/history
     * Query params: ?page={page}&pageSize={size}&branch={branch}
     */
    @GetMapping("/history")
    public ResponseEntity<AnalysesHistoryResponse> getAnalysisHistory(
            @PathVariable String workspaceSlug,
            @PathVariable String projectNamespace,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "pageSize", defaultValue = "20") int pageSize,
            @RequestParam(name = "branch", required = false) String branch,
            @RequestParam(name = "prNumber", required = false) Long prNumber,
            @RequestParam(name = "status", required = false) AnalysisStatus status
    ) {
        Long workspaceId = workspaceService.getWorkspaceBySlug(workspaceSlug).getId();
        Project project = projectService.getProjectByWorkspaceAndNamespace(workspaceId, projectNamespace);
        return ResponseEntity.ok(projectAnalyticsService.getReportHistory(
                project.getId(), branch, prNumber, status, page, pageSize));
    }

    @GetMapping("/history/{analysisId}")
    public ResponseEntity<AnalysisReportResponse> getAnalysisReport(
            @PathVariable String workspaceSlug,
            @PathVariable String projectNamespace,
            @PathVariable Long analysisId
    ) {
        Long workspaceId = workspaceService.getWorkspaceBySlug(workspaceSlug).getId();
        Project project = projectService.getProjectByWorkspaceAndNamespace(workspaceId, projectNamespace);
        return projectAnalyticsService.getAnalysisReport(project.getId(), analysisId)
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /**
     * GET /api/{workspaceId}/projects/{projectNamespace}/analysis/trends/resolved
     * Query params: ?branch={branch}&limit={n}&timeframeDays={days}
     * Returns a list of points {date, resolvedCount, totalIssues, resolvedRate}
     */
    @GetMapping("/trends/resolved")
    public ResponseEntity<List<ProjectAnalyticsService.ResolvedTrendPoint>> getResolvedTrend(
            @PathVariable String workspaceSlug,
            @PathVariable String projectNamespace,
            @RequestParam(name = "branch", required = false) String branch,
            @RequestParam(name = "limit", defaultValue = "0") int limit,
            @RequestParam(name = "timeframeDays", required = false, defaultValue = "30") int timeframeDays
    ) {
        Long workspaceId = workspaceService.getWorkspaceBySlug(workspaceSlug).getId();
        Project project = projectService.getProjectByWorkspaceAndNamespace(workspaceId, projectNamespace);
        List<ProjectAnalyticsService.ResolvedTrendPoint> trend =
                projectAnalyticsService.getResolvedTrend(project.getId(), branch, limit, timeframeDays);
        return ResponseEntity.ok(trend);
    }

    /**
     * GET /api/{workspaceId}/projects/{projectNamespace}/analysis/trends/issues
     * Query params: ?branch={branch}&limit={n}&timeframeDays={days}
     * Returns a list of points {date, totalIssues, highSeverityCount, mediumSeverityCount, lowSeverityCount}
     * Note: This endpoint requires a branch parameter and returns branch-specific data
     */
    @GetMapping("/trends/issues")
    public ResponseEntity<List<ProjectAnalyticsService.BranchIssuesTrendPoint>> getBranchIssuesTrend(
            @PathVariable String workspaceSlug,
            @PathVariable String projectNamespace,
            @RequestParam(name = "branch", required = true) String branch,
            @RequestParam(name = "limit", defaultValue = "0") int limit,
            @RequestParam(name = "timeframeDays", required = false, defaultValue = "30") int timeframeDays
    ) {
        Long workspaceId = workspaceService.getWorkspaceBySlug(workspaceSlug).getId();
        Project project = projectService.getProjectByWorkspaceAndNamespace(workspaceId, projectNamespace);
        List<ProjectAnalyticsService.BranchIssuesTrendPoint> trend =
                projectAnalyticsService.getBranchIssuesTrend(project.getId(), branch, limit, timeframeDays);
        return ResponseEntity.ok(trend);
    }

    /**
     * PUT /api/{workspaceSlug}/projects/{projectNamespace}/analysis/issues/{issueId}/status
     * Update a single issue's status
     */
    @PutMapping("/issues/{issueId}/status")
    @IsWorkspaceReviewer
    public ResponseEntity<IssueStatusUpdateResponse> updateIssueStatus(
            @PathVariable String workspaceSlug,
            @PathVariable String projectNamespace,
            @PathVariable Long issueId,
            @RequestBody IssueStatusUpdateRequest request
    ) {
        // Validate workspace and project
        var workspace = workspaceService.getWorkspaceBySlug(workspaceSlug);
        Project project = projectService.getProjectByWorkspaceAndNamespace(workspace.getId(), projectNamespace);
        
        if (project == null) {
            return ResponseEntity.notFound().build();
        }
        
        // Validate issue belongs to project
        Optional<CodeAnalysisIssue> optionalIssue = analysisService.findIssueById(issueId);
        if (optionalIssue.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        
        CodeAnalysisIssue issue = optionalIssue.get();
        if (issue.getAnalysis() == null || 
            issue.getAnalysis().getProject() == null ||
            !issue.getAnalysis().getProject().getId().equals(project.getId())) {
            return ResponseEntity.notFound().build();
        }
        
        IssueStatusUpdateResponse response = analysisService.updateIssueStatus(
                issueId, 
                request.isResolved(), 
                request.getComment(), 
                null,
                request.getResolvedByPr(),
                request.getResolvedCommitHash()
        );
        
        if (!response.success()) {
            return ResponseEntity.badRequest().body(response);
        }
        
        return ResponseEntity.ok(response);
    }

    /**
     * PUT /api/{workspaceSlug}/projects/{projectNamespace}/analysis/issues/bulk-status
     * Update multiple issues' status at once
     */
    @PutMapping("/issues/bulk-status")
    @IsWorkspaceReviewer
    public ResponseEntity<BulkStatusUpdateResponse> bulkUpdateIssueStatus(
            @PathVariable String workspaceSlug,
            @PathVariable String projectNamespace,
            @RequestBody BulkStatusUpdateRequest request
    ) {
        // Validate workspace and project
        var workspace = workspaceService.getWorkspaceBySlug(workspaceSlug);
        Project project = projectService.getProjectByWorkspaceAndNamespace(workspace.getId(), projectNamespace);
        
        if (project == null) {
            return ResponseEntity.notFound().build();
        }
        
        int successCount = 0;
        int failureCount = 0;
        List<Long> failedIds = new ArrayList<>();

        for (Long issueId : request.getIssueIds()) {
            // Validate each issue belongs to project
            Optional<CodeAnalysisIssue> optionalIssue = analysisService.findIssueById(issueId);
            if (optionalIssue.isEmpty()) {
                failureCount++;
                failedIds.add(issueId);
                continue;
            }
            
            CodeAnalysisIssue issue = optionalIssue.get();
            if (issue.getAnalysis() == null || 
                issue.getAnalysis().getProject() == null ||
                !issue.getAnalysis().getProject().getId().equals(project.getId())) {
                failureCount++;
                failedIds.add(issueId);
                continue;
            }
            
            IssueStatusUpdateResponse updateResponse = analysisService.updateIssueStatus(issueId, request.isResolved(), request.getComment(), null);
            if (updateResponse.success()) {
                successCount++;
            } else {
                failureCount++;
                failedIds.add(issueId);
            }
        }

        BulkStatusUpdateResponse response = new BulkStatusUpdateResponse();
        response.setSuccessCount(successCount);
        response.setFailureCount(failureCount);
        response.setFailedIds(failedIds);
        response.setNewStatus(request.isResolved() ? "resolved" : "open");
        return ResponseEntity.ok(response);
    }

    private static Map<String, Integer> emptyIssueCategories() {
        Map<String, Integer> counts = new HashMap<>();
        for (String category : List.of("security", "quality", "performance", "style", "bug_risk",
                "documentation", "best_practices", "error_handling", "testing", "architecture")) {
            counts.put(category, 0);
        }
        return counts;
    }

    private static String categoryKey(String category) {
        return category.equals("CODE_QUALITY") ? "quality" : category.toLowerCase(Locale.ROOT);
    }

    private static int severityRank(IssueSeverity s) {
        if (s == IssueSeverity.HIGH) return 1;
        if (s == IssueSeverity.MEDIUM) return 2;
        if (s == IssueSeverity.LOW) return 3;
        return 4;
    }

    private static String mapStatus(org.rostilos.codecrow.core.model.codeanalysis.AnalysisStatus status) {
        if (status == null) return "in_progress";
        switch (status) {
            case ACCEPTED:
            case REJECTED:
                return "completed";
            case PARTIAL:
                return "partial";
            case ERROR:
                return "failed";
            case PENDING:
            default:
                return "in_progress";
        }
    }

    private static String calculateQualityScore(int highIssues, int mediumIssues, int lowIssues) {
        int total = highIssues + mediumIssues + lowIssues;
        if (total == 0) return "A+";
        int weightedScore = highIssues * 3 + mediumIssues * 2 + lowIssues;
        if (weightedScore <= 5) return "A";
        if (weightedScore <= 15) return "B";
        if (weightedScore <= 30) return "C";
        if (weightedScore <= 50) return "D";
        return "F";
    }

    // --- Response DTOs as static inner classes to avoid additional files in this change ---
    public static class ProjectSummaryResponse {
        private int totalIssues;
        private int criticalIssues;
        private int highIssues;
        private int mediumIssues;
        private int lowIssues;
        private String lastAnalysisDate;

        public int getTotalIssues() { return totalIssues; }
        public void setTotalIssues(int totalIssues) { this.totalIssues = totalIssues; }

        public int getCriticalIssues() { return criticalIssues; }
        public void setCriticalIssues(int criticalIssues) { this.criticalIssues = criticalIssues; }

        public int getHighIssues() { return highIssues; }
        public void setHighIssues(int highIssues) { this.highIssues = highIssues; }

        public int getMediumIssues() { return mediumIssues; }
        public void setMediumIssues(int mediumIssues) { this.mediumIssues = mediumIssues; }

        public int getLowIssues() { return lowIssues; }
        public void setLowIssues(int lowIssues) { this.lowIssues = lowIssues; }

        public String getLastAnalysisDate() { return lastAnalysisDate; }
        public void setLastAnalysisDate(String lastAnalysisDate) { this.lastAnalysisDate = lastAnalysisDate; }
    }

    public static class DetailedStatsResponse {
        private int totalIssues;
        private int criticalIssues;
        private int highIssues;
        private int mediumIssues;
        private int lowIssues;
        private int infoIssues;
        private int resolvedIssuesCount;
        private int openIssuesCount;
        private int ignoredIssuesCount;
        private String lastAnalysisDate;
        private String qualityScore;
        private Map<String, Integer> issuesByType;
        private List<RecentAnalysis> recentAnalyses;
        private List<TopFile> topFiles;
        private Map<String, BranchStat> branchStats;
        private String trend;

        public int getTotalIssues() { return totalIssues; }
        public void setTotalIssues(int totalIssues) { this.totalIssues = totalIssues; }

        public int getCriticalIssues() { return criticalIssues; }
        public void setCriticalIssues(int criticalIssues) { this.criticalIssues = criticalIssues; }

        public int getHighIssues() { return highIssues; }
        public void setHighIssues(int highIssues) { this.highIssues = highIssues; }

        public int getMediumIssues() { return mediumIssues; }
        public void setMediumIssues(int mediumIssues) { this.mediumIssues = mediumIssues; }

        public int getLowIssues() { return lowIssues; }
        public void setLowIssues(int lowIssues) { this.lowIssues = lowIssues; }

        public int getInfoIssues() { return infoIssues; }
        public void setInfoIssues(int infoIssues) { this.infoIssues = infoIssues; }

        public int getResolvedIssuesCount() { return resolvedIssuesCount; }
        public void setResolvedIssuesCount(int resolvedIssuesCount) { this.resolvedIssuesCount = resolvedIssuesCount; }

        public int getOpenIssuesCount() { return openIssuesCount; }
        public void setOpenIssuesCount(int openIssuesCount) { this.openIssuesCount = openIssuesCount; }

        public int getIgnoredIssuesCount() { return ignoredIssuesCount; }
        public void setIgnoredIssuesCount(int ignoredIssuesCount) { this.ignoredIssuesCount = ignoredIssuesCount; }

        public String getLastAnalysisDate() { return lastAnalysisDate; }
        public void setLastAnalysisDate(String lastAnalysisDate) { this.lastAnalysisDate = lastAnalysisDate; }

        public String getQualityScore() { return qualityScore; }
        public void setQualityScore(String qualityScore) { this.qualityScore = qualityScore; }

        public Map<String, Integer> getIssuesByType() { return issuesByType; }
        public void setIssuesByType(Map<String, Integer> issuesByType) { this.issuesByType = issuesByType; }

        public List<RecentAnalysis> getRecentAnalyses() { return recentAnalyses; }
        public void setRecentAnalyses(List<RecentAnalysis> recentAnalyses) { this.recentAnalyses = recentAnalyses; }

        public List<TopFile> getTopFiles() { return topFiles; }
        public void setTopFiles(List<TopFile> topFiles) { this.topFiles = topFiles; }

        public Map<String, BranchStat> getBranchStats() { return branchStats; }
        public void setBranchStats(Map<String, BranchStat> branchStats) { this.branchStats = branchStats; }

        public String getTrend() { return trend; }
        public void setTrend(String trend) { this.trend = trend; }

        public static class RecentAnalysis {
            private String date;
            private int totalIssues;
            private String targetBranch;
            private String sourceBranch;
            private String status;

            public String getDate() { return date; }
            public void setDate(String date) { this.date = date; }

            public int getTotalIssues() { return totalIssues; }
            public void setTotalIssues(int totalIssues) { this.totalIssues = totalIssues; }

            public String getTargetBranch() { return targetBranch; }
            public void setTargetBranch(String targetBranch) { this.targetBranch = targetBranch; }

            public String getSourceBranch() { return sourceBranch; }
            public void setSourceBranch(String sourceBranch) { this.sourceBranch = sourceBranch; }

            public String getStatus() { return status; }
            public void setStatus(String status) { this.status = status; }
        }

        public static class TopFile {
            private String file;
            private int issues;
            private String severity;

            public String getFile() { return file; }
            public void setFile(String file) { this.file = file; }

            public int getIssues() { return issues; }
            public void setIssues(int issues) { this.issues = issues; }

            public String getSeverity() { return severity; }
            public void setSeverity(String severity) { this.severity = severity; }
        }

        public static class BranchStat {
            private int totalIssues;
            private String lastScan;

            public int getTotalIssues() { return totalIssues; }
            public void setTotalIssues(int totalIssues) { this.totalIssues = totalIssues; }

            public String getLastScan() { return lastScan; }
            public void setLastScan(String lastScan) { this.lastScan = lastScan; }
        }
    }

    public static class IssueStatusUpdateRequest {
        private boolean isResolved;
        private String comment;
        private Long resolvedByPr;
        private String resolvedCommitHash;

        public boolean isResolved() { return isResolved; }
        public void setIsResolved(boolean resolved) { this.isResolved = resolved; }

        public String getComment() { return comment; }
        public void setComment(String comment) { this.comment = comment; }
        
        public Long getResolvedByPr() { return resolvedByPr; }
        public void setResolvedByPr(Long resolvedByPr) { this.resolvedByPr = resolvedByPr; }
        
        public String getResolvedCommitHash() { return resolvedCommitHash; }
        public void setResolvedCommitHash(String resolvedCommitHash) { this.resolvedCommitHash = resolvedCommitHash; }
    }

    public static class BulkStatusUpdateRequest {
        private List<Long> issueIds;
        private boolean isResolved;
        private String comment;

        public List<Long> getIssueIds() { return issueIds; }
        public void setIssueIds(List<Long> issueIds) { this.issueIds = issueIds; }

        public boolean isResolved() { return isResolved; }
        public void setIsResolved(boolean resolved) { this.isResolved = resolved; }

        public String getComment() { return comment; }
        public void setComment(String comment) { this.comment = comment; }
    }

    public static class BulkStatusUpdateResponse {
        private int successCount;
        private int failureCount;
        private List<Long> failedIds;
        private String newStatus;

        public int getSuccessCount() { return successCount; }
        public void setSuccessCount(int successCount) { this.successCount = successCount; }

        public int getFailureCount() { return failureCount; }
        public void setFailureCount(int failureCount) { this.failureCount = failureCount; }

        public List<Long> getFailedIds() { return failedIds; }
        public void setFailedIds(List<Long> failedIds) { this.failedIds = failedIds; }

        public String getNewStatus() { return newStatus; }
        public void setNewStatus(String newStatus) { this.newStatus = newStatus; }
    }
}
