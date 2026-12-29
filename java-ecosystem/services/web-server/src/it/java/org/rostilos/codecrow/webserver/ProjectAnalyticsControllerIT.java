package org.rostilos.codecrow.webserver;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.rostilos.codecrow.core.model.branch.Branch;
import org.rostilos.codecrow.core.model.branch.BranchIssue;
import org.rostilos.codecrow.core.model.codeanalysis.*;
import org.rostilos.codecrow.core.model.pullrequest.PullRequest;
import org.rostilos.codecrow.core.model.qualitygate.*;
import org.rostilos.codecrow.core.model.reviewcheck.ReviewCheckFinding;
import org.rostilos.codecrow.core.model.reviewcheck.ReviewCheckResult;
import org.rostilos.codecrow.core.persistence.repository.qualitygate.QualityGateRepository;
import org.rostilos.codecrow.core.persistence.repository.reviewcheck.ReviewCheckResultRepository;
import org.rostilos.codecrow.core.persistence.repository.branch.BranchRepository;
import org.rostilos.codecrow.core.persistence.repository.branch.BranchIssueRepository;
import org.rostilos.codecrow.core.persistence.repository.pullrequest.PullRequestRepository;
import org.rostilos.codecrow.core.model.project.Project;
import org.rostilos.codecrow.core.persistence.repository.codeanalysis.CodeAnalysisRepository;
import org.rostilos.codecrow.core.persistence.repository.project.ProjectRepository;
import org.rostilos.codecrow.core.persistence.repository.workspace.WorkspaceRepository;
import org.rostilos.codecrow.core.service.CodeAnalysisService;
import org.rostilos.codecrow.webserver.analysis.dto.request.IssueStatusUpdateRequest;
import org.rostilos.codecrow.webserver.analysis.service.AnalysisService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.*;

@org.springframework.test.context.TestPropertySource(properties =
        "spring.jpa.properties.hibernate.session_factory.statement_inspector=org.rostilos.codecrow.webserver.ProjectAnalyticsControllerIT$Queries")
class ProjectAnalyticsControllerIT extends BaseWebServerIT {
    public static class Queries implements org.hibernate.resource.jdbc.spi.StatementInspector {
        private static volatile List<String> recorded;
        public String inspect(String sql) {
            var statements = recorded;
            if (statements != null) statements.add(sql.toLowerCase(java.util.Locale.ROOT));
            return sql;
        }
    }

    @Autowired private TransactionTemplate transactions;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private AnalysisService statusService;
    @Autowired private QualityGateRepository gates;
    @Autowired private ReviewCheckResultRepository checks;
    @Autowired private WorkspaceRepository workspaceRepository;
    @Autowired private ProjectRepository projectRepository;
    @Autowired private CodeAnalysisRepository analysisRepository;
    @Autowired private CodeAnalysisService codeAnalysisService;

    @Autowired private BranchRepository branchRepository;
    @Autowired private BranchIssueRepository branchIssueRepository;
    @Autowired private PullRequestRepository pullRequestRepository;

    private Project project;
    private CodeAnalysis completed;
    private CodeAnalysis partial;
    private String base;

    @BeforeEach
    void setupAnalyses() {
        createTestUser("reviewer", "reviewer@example.com", "password123");
        authenticatedRequest("reviewer").body("""
                {"slug":"review-history","name":"Review history"}
                """).post("/api/workspace/create").then().statusCode(201);
        project = createProject("mixed");
        base = "/api/review-history/projects/mixed/analysis";
        completed = analysis(project, AnalysisStatus.ACCEPTED, 42L, 1, "main", 4, IssueSeverity.HIGH);
        analysis(project, AnalysisStatus.PARTIAL, 99L, 1, "main", 3, IssueSeverity.HIGH);
        analysis(project, AnalysisStatus.ACCEPTED, 84L, 1, "feature", 2, IssueSeverity.MEDIUM);
        partial = analysis(project, AnalysisStatus.PARTIAL, 42L, 2, "main", 1,
                IssueSeverity.HIGH, IssueSeverity.HIGH, IssueSeverity.LOW);
        partial.getIssues().get(2).setResolved(true);
        partial.updateIssueCounts();
        partial = analysisRepository.saveAndFlush(partial);
    }

    @Test
    void bothBulkEndpointsRequireIssueIdsButAllowAnEmptySelection() {
        for (String url : List.of(base + "/issues/bulk-status",
                "/api/review-history/project/mixed/pull-requests/branches/issues/bulk-status")) {
            for (String body : List.of("{\"isResolved\":true}", "{\"issueIds\":null,\"isResolved\":true}")) {
                authenticatedRequest("reviewer").body(body).put(url).then().statusCode(400)
                        .body("issueIds", not(emptyOrNullString()));
            }
            authenticatedRequest("reviewer").body("{\"issueIds\":[],\"isResolved\":true}").put(url)
                    .then().statusCode(200).body("successCount", equalTo(0)).body("failureCount", equalTo(0));
        }
    }

    @Test
    void concurrentReopenReadsTheVersionCommittedByTheFirstStatusEdit() throws Exception {
        Long id = completed.getIssues().get(0).getId();
        var pending = transactions.execute(status -> {
            statusService.updateIssueStatus(project, id, new IssueStatusUpdateRequest(true, "First edit"));
            var owner = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
            var second = CompletableFuture.supplyAsync(() -> authenticatedRequest("reviewer")
                    .body(java.util.Map.of("issueIds", List.of(id), "isResolved", false))
                    .put(base + "/issues/bulk-status"));
            // Commit only after PostgreSQL confirms the other request is waiting on this transaction.
            await().atMost(10, TimeUnit.SECONDS).until(() -> jdbc.queryForObject(
                    "SELECT EXISTS (SELECT FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid)))",
                    Boolean.class, owner));
            return second;
        });
        pending.get(10, TimeUnit.SECONDS).then().statusCode(200).body("successCount", equalTo(1));
        var saved = analysisRepository.findByIdWithIssues(completed.getId()).orElseThrow();
        assertThat(saved.getIssues().get(0).getManualStatusResolved()).isFalse();
        assertThat(saved.getResolvedCount()).isZero();
        assertThat(saved.getHighSeverityCount()).isOne();
    }

    @Test
    void bulkStatusTouchesOneAnalysisOnceWithoutReadingOrWritingItsChangePayload() {
        assignSecurityGate();
        var severities = new IssueSeverity[13];
        java.util.Arrays.fill(severities, IssueSeverity.MEDIUM);
        severities[0] = IssueSeverity.HIGH;
        severities[2] = IssueSeverity.LOW;
        var report = analysis(project, AnalysisStatus.ACCEPTED, 269L, 1, "main", 0, severities);
        report.getIssues().stream().skip(4).forEach(i -> i.setResolved(true));
        report.updateIssueCounts();
        String payload = "x".repeat(2_000_000);
        report.setPrChangeSummaryPayload(payload);
        analysisRepository.saveAndFlush(report);
        var ids = report.getIssues().stream().limit(3).map(CodeAnalysisIssue::getId).toList();
        var sql = new java.util.concurrent.CopyOnWriteArrayList<String>();
        Queries.recorded = sql;
        try {
            authenticatedRequest("reviewer").body(java.util.Map.of("issueIds", ids, "isResolved", true, "comment", "Verified"))
                    .put(base + "/issues/bulk-status").then().statusCode(200)
                    .body("successCount", equalTo(3)).body("failureCount", equalTo(0))
                    .body("failedIds", empty()).body("newStatus", equalTo("resolved"));
        } finally {
            Queries.recorded = null;
        }
        var saved = analysisRepository.findByIdWithIssues(report.getId()).orElseThrow();
        assertThat(saved.getPrChangeSummaryPayload()).isEqualTo(payload);
        assertThat(saved.getTotalIssues()).isOne();
        assertThat(saved.getMediumSeverityCount()).isOne();
        assertThat(saved.getResolvedCount()).isEqualTo(12);
        assertThat(saved.getAnalysisResult()).isEqualTo(AnalysisResult.FAILED);
        assertThat(saved.getIssues()).filteredOn(i -> ids.contains(i.getId())).hasSize(3).allSatisfy(i -> {
            assertThat(i.isResolved()).isTrue();
            assertThat(i.getManualStatusResolved()).isTrue();
            assertThat(i.getResolvedDescription()).isEqualTo("Verified");
        });
        long payloadStatements = sql.stream().filter(q -> q.contains("pr_change_summary_payload")).count();
        long writes = sql.stream().filter(q -> q.startsWith("update code_analysis ")).count();
        long checkQueries = sql.stream().filter(q -> q.contains("from review_check_")).count();
        System.out.printf("Bulk status SQL (3 of 13): payload statements=%d, parent updates=%d, check queries=%d%n",
                payloadStatements, writes, checkQueries);
        assertThat(payloadStatements).isZero();
        assertThat(writes).isOne();
        assertThat(checkQueries).isOne();
    }

    private void assignSecurityGate() {
        var gate = new QualityGate();
        gate.setWorkspace(project.getWorkspace());
        gate.setName("Security checks");
        var condition = new QualityGateCondition();
        condition.setMetric(QualityGateMetric.ISSUES_BY_CATEGORY);
        condition.setCategory(IssueCategory.SECURITY);
        condition.setComparator(QualityGateComparator.GREATER_THAN);
        condition.setThresholdValue(0);
        gate.addCondition(condition);
        project.setQualityGate(gates.saveAndFlush(gate));
        projectRepository.saveAndFlush(project);
    }

    @Test
    void manualStatusUpdatesLinkedBranchesAndCountsReviewChecksOnlyForTheGate() {
        assignSecurityGate();
        var other = analysis(createProject("other"), AnalysisStatus.ACCEPTED, 42L, 1, "main", 0, IssueSeverity.HIGH);
        Long foreign = other.getIssues().get(0).getId();
        var check = new ReviewCheckResult();
        check.setAnalysis(completed);
        check.setCheckId("audit");
        check.setComplete(true);
        var finding = new ReviewCheckFinding();
        finding.setFindingKey("security");
        finding.setFilePath("file.java");
        finding.setSeverity(IssueSeverity.HIGH);
        finding.setIssueCategory(IssueCategory.SECURITY);
        check.addFinding(finding);
        checks.saveAndFlush(check);

        var main = branch(project, "main");
        var issue = completed.getIssues().get(0);
        var copy = branchIssueRepository.saveAndFlush(BranchIssue.fromCodeAnalysisIssue(issue, main));
        branchIssue(main, "other.java", IssueSeverity.LOW, null, false);
        authenticatedRequest("reviewer").body(java.util.Map.of("issueIds",
                        List.of(issue.getId(), partial.getIssues().get(0).getId(), foreign, -1L), "isResolved", true, "comment", "Done"))
                .put(base + "/issues/bulk-status").then().statusCode(200).body("successCount", equalTo(2))
                .body("failureCount", equalTo(2)).body("failedIds", contains(foreign.intValue(), -1));
        assertThat(analysisRepository.findById(other.getId()).orElseThrow().getResolvedCount()).isZero();
        var saved = analysisRepository.findById(completed.getId()).orElseThrow();
        assertThat(saved.getAnalysisResult()).isEqualTo(AnalysisResult.FAILED);
        assertThat(saved.getTotalIssues()).isZero();
        assertThat(saved.getResolvedCount()).isOne();
        assertThat(analysisRepository.findById(partial.getId()).orElseThrow().getAnalysisResult()).isEqualTo(AnalysisResult.SKIPPED);
        assertThat(branchIssueRepository.findById(copy.getId()).orElseThrow().getResolvedDescription()).isEqualTo("Done");
        var branch = branchRepository.findById(main.getId()).orElseThrow();
        assertThat(branch.getResolvedCount()).isOne();
        assertThat(branch.getLowSeverityCount()).isOne();
        assertThat(branch.getTotalIssues()).isOne();

        authenticatedRequest("reviewer").body(java.util.Map.of("isResolved", false))
                .put(base + "/issues/" + issue.getId() + "/status").then().statusCode(200)
                .body("totalIssues", equalTo(1)).body("resolvedCount", equalTo(0)).body("newStatus", equalTo("open"));
        var reopened = branchIssueRepository.findById(copy.getId()).orElseThrow();
        assertThat(reopened.isResolved()).isFalse();
        assertThat(reopened.getResolvedDescription()).isNull();
        assertThat(branchRepository.findById(main.getId()).orElseThrow().getTotalIssues()).isEqualTo(2);
    }

    @Test
    void branchStatusAndPagedSearchStayLocalToTheProjectAndLeaveTheOriginOpen() {
        var main = branch(project, "main");
        var issue = completed.getIssues().get(0);
        var copy = branchIssueRepository.saveAndFlush(BranchIssue.fromCodeAnalysisIssue(issue, main));
        branchIssue(main, "other.java", IssueSeverity.LOW, null, false);
        var other = createProject("other");
        var otherReport = analysis(other, AnalysisStatus.ACCEPTED, 42L, 1, "main", 0, IssueSeverity.HIGH);
        var foreign = branchIssueRepository.saveAndFlush(BranchIssue.fromCodeAnalysisIssue(
                otherReport.getIssues().get(0), branch(other, "main")));
        String url = "/api/review-history/project/mixed/pull-requests/branches/issues";
        authenticatedRequest("reviewer").queryParam("branchName", "main").queryParam("pageSize", 1)
                .queryParam("page", 2).get(url).then().statusCode(200).body("total", equalTo(2))
                .body("issues.id", contains(copy.getId().toString()));
        authenticatedRequest("reviewer").body(java.util.Map.of(
                        "issueIds", List.of(copy.getId(), foreign.getId()), "isResolved", true))
                .put(url + "/bulk-status").then().statusCode(200).body("successCount", equalTo(1))
                .body("failedIds", contains(foreign.getId().intValue()));
        authenticatedRequest("reviewer").queryParam("branchName", "main").queryParam("status", "resolved")
                .queryParam("severity", "high").queryParam("category", "SECURITY").queryParam("filePath", "COMPLETED")
                .queryParam("dateFrom", "2020-01-01").get(url).then().statusCode(200)
                .body("total", equalTo(1)).body("issues.id", contains(copy.getId().toString()));
        assertThat(analysisRepository.findByIdWithIssues(completed.getId()).orElseThrow()
                .getIssues().get(0).isResolved()).isFalse();
        assertThat(branchIssueRepository.findById(foreign.getId()).orElseThrow().isResolved()).isFalse();
        authenticatedRequest("reviewer").body(java.util.Map.of("isResolved", false))
                .put(url + "/" + copy.getId() + "/status").then().statusCode(200)
                .body("totalIssues", equalTo(2)).body("resolvedCount", equalTo(0));
    }

    @Test
    void prSelectorDoesNotReadChangePayloads() {
        pullRequestRepository.saveAndFlush(pullRequest(project, 42L, "main", "feature"));
        completed.setPrChangeSummaryPayload("x".repeat(2_000_000));
        analysisRepository.saveAndFlush(completed);
        var sql = new java.util.concurrent.CopyOnWriteArrayList<String>();
        Queries.recorded = sql;
        try {
            authenticatedRequest("reviewer").get("/api/review-history/project/mixed/pull-requests?page=1&pageSize=50")
                    .then().statusCode(200).body("content[0].highSeverityCount", equalTo(1));
            String url = "/api/review-history/project/mixed/analysis/issues";
            authenticatedRequest("reviewer").get(url + "?pullRequestId=42&prVersion=1")
                    .then().statusCode(200).body("issues[0].commitHash", equalTo(completed.getCommitHash()))
                    .body("analysisSummary", equalTo(completed.getComment()));
            authenticatedRequest("reviewer").get(url + "?branch=main&severity=critical&type=security")
                    .then().statusCode(200).body("issues", hasSize(1)).body("issues[0].branch", equalTo("main"));
            authenticatedRequest("reviewer").get(url + "/" + completed.getIssues().get(0).getId())
                    .then().statusCode(200).body("analysisId", equalTo(completed.getId().intValue()));
        } finally {
            Queries.recorded = null;
        }
        assertThat(sql).isNotEmpty().noneMatch(q -> q.contains("pr_change_summary_payload"));
    }

    @Test
    void partialHistoryIsPaginatedAndScopedWithoutMixingRegularReports() {
        authenticatedRequest("reviewer").get(base + "/history").then()
                .statusCode(200).body("totalElements", equalTo(2))
                .body("analyses.status", everyItem(equalTo("accepted")));
        authenticatedRequest("reviewer").queryParam("status", "PARTIAL").queryParam("pageSize", 1)
                .get(base + "/history").then().statusCode(200)
                .body("totalElements", equalTo(2)).body("totalPages", equalTo(2))
                .body("analyses", hasSize(1)).body("analyses[0].id", equalTo(partial.getId().toString()));
        authenticatedRequest("reviewer").queryParam("status", "PARTIAL").queryParam("pageSize", 1)
                .queryParam("page", 2).get(base + "/history").then().statusCode(200)
                .body("currentPage", equalTo(2)).body("analyses[0].pullRequestId", equalTo("99"));
        authenticatedRequest("reviewer").queryParam("status", "PARTIAL").queryParam("prNumber", 42)
                .get(base + "/history").then().statusCode(200).body("totalElements", equalTo(1));
        authenticatedRequest("reviewer").queryParam("status", "PARTIAL").queryParam("branch", "feature")
                .get(base + "/history").then().statusCode(200).body("analyses", empty());
    }

    @Test
    void metricsRecentReportsAndTrendsExcludePartialRunsAndTheirFindings() {
        authenticatedRequest("reviewer").get(base + "/detailed-stats").then().statusCode(200)
                .body("totalIssues", equalTo(2)).body("highIssues", equalTo(1))
                .body("mediumIssues", equalTo(1)).body("lowIssues", equalTo(0))
                .body("openIssuesCount", equalTo(2)).body("resolvedIssuesCount", equalTo(0))
                .body("issuesByType.security", equalTo(2))
                .body("recentAnalyses", hasSize(2))
                .body("recentAnalyses.status", everyItem(equalTo("completed")))
                .body("topFiles.file", not(hasItem("/src/partial.java")))
                .body("trend", equalTo("stable"));
        authenticatedRequest("reviewer").get(base + "/trends/resolved").then().statusCode(200)
                .body("$", hasSize(2)).body("totalIssues", everyItem(equalTo(1)));
        CodeAnalysisService.AnalysisStats stats = codeAnalysisService.getProjectAnalysisStats(project.getId());
        assertThat(stats.getTotalAnalyses()).isEqualTo(2);
        assertThat(stats.getAverageIssuesPerAnalysis()).isEqualTo(1);
    }

    @Test
    void branchStatsAggregateOpenFindingsAndKeepOnlyTheTenHighestCountFiles() {
        Branch main = branch(project, "main");
        Branch foreign = branch(createProject("foreign"), "main");
        for (int i = 0; i < 12; i++) {
            branchIssue(main, "file-" + i, IssueSeverity.LOW, null, false);
        }
        branchIssue(main, "file-0", IssueSeverity.HIGH, IssueCategory.CODE_QUALITY, false);
        branchIssue(main, "file-1", IssueSeverity.HIGH, IssueCategory.CODE_QUALITY, true);
        branchIssue(foreign, "file-foreign", IssueSeverity.HIGH, IssueCategory.SECURITY, false);

        authenticatedRequest("reviewer").queryParam("branch", "main").get(base + "/detailed-stats").then()
                .statusCode(200).body("totalIssues", equalTo(13)).body("resolvedIssuesCount", equalTo(1))
                .body("highIssues", equalTo(1)).body("lowIssues", equalTo(12))
                .body("issuesByType.quality", equalTo(1)).body("issuesByType.security", equalTo(0))
                .body("recentAnalyses.targetBranch", contains("main"))
                .body("branchStats.main.totalIssues", equalTo(13))
                .body("topFiles", hasSize(10)).body("topFiles[0].file", equalTo("file-0"))
                .body("topFiles[0].issues", equalTo(2)).body("topFiles[0].severity", equalTo("critical"))
                .body("topFiles.find { it.file == 'file-1' }.severity", equalTo("low"))
                .body("topFiles.file", not(hasItem("file-foreign")));

        authenticatedRequest("reviewer").queryParam("branch", "missing").get(base + "/detailed-stats").then()
                .statusCode(200).body("totalIssues", equalTo(0)).body("recentAnalyses", empty())
                .body("topFiles", empty()).body("trend", equalTo("stable"));
    }

    @Test
    void projectStatsLimitFilesAndRecentReportsAndUseChronologicalTrendHalves() {
        for (int i = 0; i < 12; i++) {
            CodeAnalysisIssue issue = new CodeAnalysisIssue();
            issue.setFilePath("/src/file-" + i + ".java");
            issue.setLineNumber(12);
            issue.setSeverity(IssueSeverity.LOW);
            issue.setTitle("Saved finding");
            issue.setReason("Saved finding details");
            completed.addIssue(issue);
        }
        completed.updateIssueCounts();
        analysisRepository.saveAndFlush(completed);
        for (long i = 1; i <= 11; i++) {
            analysis(project, AnalysisStatus.ACCEPTED, 100 + i, 1, "main", 1);
        }

        authenticatedRequest("reviewer").get(base + "/detailed-stats").then()
                .statusCode(200).body("topFiles", hasSize(10)).body("recentAnalyses", hasSize(10))
                .body("topFiles.file", not(hasItem("/src/partial.java")))
                .body("branchStats.main.totalIssues", equalTo(0))
                .body("trend", equalTo("down"));
        authenticatedRequest("reviewer").queryParam("branch", "main").get(base + "/detailed-stats").then()
                .statusCode(200).body("recentAnalyses.targetBranch", everyItem(equalTo("main")))
                .body("trend", equalTo("down"));
    }

    private Branch branch(Project owner, String name) {
        Branch branch = new Branch();
        branch.setProject(owner);
        branch.setBranchName(name);
        return branchRepository.saveAndFlush(branch);
    }

    private void branchIssue(Branch branch, String file, IssueSeverity severity, IssueCategory category, boolean resolved) {
        BranchIssue issue = new BranchIssue();
        issue.setBranch(branch);
        issue.setFilePath(file);
        issue.setSeverity(severity);
        issue.setIssueCategory(category);
        issue.setReason("Saved finding details");
        issue.setResolved(resolved);
        branchIssueRepository.saveAndFlush(issue);
    }

    @Test
    void partialReportKeepsTheExactSavedVersionSummaryAndAllFindings() {
        authenticatedRequest("reviewer").get(base + "/history/" + partial.getId()).then().statusCode(200)
                .body("analysis.status", equalTo("partial"))
                .body("analysis.prVersion", equalTo(2))
                .body("analysis.commitHash", equalTo(partial.getCommitHash()))
                .body("summary", equalTo("Review stopped before all files were checked."))
                .body("issues", hasSize(3))
                .body("issues.analysisId", everyItem(equalTo(partial.getId().intValue())));
    }

    @Test
    void selectedPrReportIncludesPartialVersionsAndKeepsSavedContentAccessible() {
        authenticatedRequest("reviewer").queryParam("pullRequestId", 42)
                .get("/api/review-history/project/mixed/analysis/issues").then().statusCode(200)
                .body("availableVersions", contains(2, 1)).body("partialVersions", contains(2))
                .body("maxVersion", equalTo(2)).body("currentVersion", equalTo(2))
                .body("analysisStatus", equalTo("PARTIAL")).body("issues", hasSize(3))
                .body("analysisSummary", equalTo(partial.getComment()))
                .body("commitHash", equalTo(partial.getCommitHash()));
        authenticatedRequest("reviewer").queryParam("pullRequestId", 42).queryParam("prVersion", 1)
                .get("/api/review-history/project/mixed/analysis/issues").then().statusCode(200)
                .body("currentVersion", equalTo(1)).body("analysisStatus", equalTo("ACCEPTED"))
                .body("issues", hasSize(1))
                .body("commitHash", equalTo(completed.getCommitHash()));
        authenticatedRequest("reviewer").queryParam("pullRequestId", 99)
                .get("/api/review-history/project/mixed/analysis/issues").then().statusCode(200)
                .body("availableVersions", contains(1)).body("partialVersions", contains(1))
                .body("analysisStatus", equalTo("PARTIAL")).body("issues", hasSize(1));
        pullRequestRepository.saveAndFlush(pullRequest(project, 42L, "main", "feature"));
        authenticatedRequest("reviewer").get("/api/review-history/project/mixed/pull-requests")
                .then().statusCode(200).body("content[0].highSeverityCount", equalTo(1))
                .body("content[0].totalIssues", equalTo(1));
        assertThat(codeAnalysisService.getMaxAnalysisPrVersion(project.getId(), 42L)).isEqualTo(2);
    }

    @Test
    void historyAndReportDetailsEnforceWorkspaceAndProjectIsolation() {
        Project other = createProject("other");
        CodeAnalysis foreign = analysis(other, AnalysisStatus.PARTIAL, 42L, 1, "main", 1, IssueSeverity.HIGH);
        authenticatedRequest("reviewer").get(base + "/history/" + foreign.getId()).then().statusCode(404);
        createTestUser("stranger", "stranger@example.com", "password123");
        authenticatedRequest("stranger").get(base + "/history?status=PARTIAL").then().statusCode(403);
        authenticatedRequest("stranger").get(base + "/history/" + partial.getId()).then().statusCode(403);
        unauthenticatedRequest().get(base + "/history/" + partial.getId()).then().statusCode(401);
        authenticatedRequest("reviewer").get("/api/review-history/projects/other/analysis/history?status=PARTIAL")
                .then().statusCode(200).body("analyses.id", contains(foreign.getId().toString()));
    }

    @Test
    void selectorPagesAndSearchesTheProjectIncludingRowsOutsideTheFirstPage() {
        List<PullRequest> prs = new ArrayList<>();
        List<Branch> branches = new ArrayList<>();
        for (long number = 2; number <= 51; number++) {
            prs.add(pullRequest(project, number, "main", "feature/" + number));
            Branch branch = new Branch();
            branch.setProject(project);
            branch.setBranchName("branch-" + number);
            branches.add(branch);
        }
        pullRequestRepository.saveAll(prs);
        branchRepository.saveAll(branches);
        project.setDefaultBranch(branches.get(49));
        projectRepository.saveAndFlush(project);
        PullRequest older = pullRequestRepository.saveAndFlush(
                pullRequest(project, 1L, "old-target", "old/%_Source"));
        PullRequest foreign = pullRequestRepository.saveAndFlush(
                pullRequest(createProject("foreign"), 1L, "foreign-only", "old/%_Source"));
        String selector = "/api/review-history/project/mixed/pull-requests";

        completed.setAnalysisResult(AnalysisResult.FAILED);
        analysisRepository.saveAndFlush(completed);
        partial.setAnalysisResult(AnalysisResult.PASSED);
        analysisRepository.saveAndFlush(partial);

        authenticatedRequest("reviewer").queryParam("pageSize", 50).get(selector).then()
                .statusCode(200).body("content", hasSize(50)).body("totalPages", equalTo(2))
                .body("content[0].prNumber", equalTo(51)).body("content[49].prNumber", equalTo(2))
                .body("content.find { it.prNumber == 42 }.analysisResult", equalTo("FAILED"));
        authenticatedRequest("reviewer").queryParam("pageSize", 50).queryParam("page", 2)
                .get(selector).then().statusCode(200).body("content.prNumber", contains(1));
        authenticatedRequest("reviewer").queryParam("search", " %_SOURCE ").get(selector).then()
                .statusCode(200).body("content.id", contains(older.getId().intValue()));
        authenticatedRequest("reviewer").queryParam("search", "#51").get(selector).then()
                .statusCode(200).body("content.prNumber", contains(51));
        authenticatedRequest("reviewer").queryParam("prNumber", 1).get(selector).then()
                .statusCode(200).body("content.id", contains(older.getId().intValue()));
        authenticatedRequest("reviewer").queryParam("prId", foreign.getId()).get(selector).then()
                .statusCode(200).body("content", empty());

        String branchSelector = selector + "/branch-options";
        authenticatedRequest("reviewer").get(branchSelector).then().statusCode(200)
                .body("content", hasSize(50)).body("hasNext", equalTo(true))
                .body("content[0].name", equalTo("branch-51"));
        authenticatedRequest("reviewer").queryParam("page", 2).get(branchSelector).then().statusCode(200)
                .body("content.name", contains("main", "old-target")).body("hasNext", equalTo(false))
                .body("content[0].analysisResult", equalTo("FAILED"));
        authenticatedRequest("reviewer").queryParam("search", "OLD-TA").get(branchSelector).then()
                .statusCode(200).body("content.name", contains("old-target"));
        createTestUser("outsider", "outsider@example.com", "password123");
        authenticatedRequest("outsider").get(branchSelector).then().statusCode(403);
        authenticatedRequest("outsider").get(selector).then().statusCode(403);
    }

    private PullRequest pullRequest(Project owner, Long number, String target, String source) {
        PullRequest pullRequest = new PullRequest();
        pullRequest.setProject(owner);
        pullRequest.setPrNumber(number);
        pullRequest.setTargetBranchName(target);
        pullRequest.setSourceBranchName(source);
        pullRequest.setCommitHash(String.format("%040d", number));
        return pullRequest;
    }

    private Project createProject(String namespace) {
        Project result = new Project();
        result.setWorkspace(workspaceRepository.findBySlug("review-history").orElseThrow());
        result.setNamespace(namespace);
        result.setName(namespace);
        return projectRepository.saveAndFlush(result);
    }

    private CodeAnalysis analysis(Project owner, AnalysisStatus status, Long prNumber, int version,
                                  String branch, int daysAgo, IssueSeverity... severities) {
        CodeAnalysis result = new CodeAnalysis();
        result.setProject(owner);
        result.setAnalysisType(AnalysisType.PR_REVIEW);
        result.setStatus(status);
        result.setPrNumber(prNumber);
        result.setPrVersion(version);
        result.setBranchName(branch);
        result.setSourceBranchName("pr-" + prNumber);
        result.setCommitHash(String.format("%040d", prNumber * 10 + version));
        result.setComment(status == AnalysisStatus.PARTIAL ? "Review stopped before all files were checked." : "Completed review.");
        ReflectionTestUtils.setField(result, "createdAt", OffsetDateTime.now().minusDays(daysAgo));
        for (IssueSeverity severity : severities) {
            CodeAnalysisIssue issue = new CodeAnalysisIssue();
            issue.setSeverity(severity);
            issue.setIssueCategory(IssueCategory.SECURITY);
            issue.setFilePath(status == AnalysisStatus.PARTIAL ? "/src/partial.java" : "/src/completed.java");
            issue.setLineNumber(12);
            issue.setTitle("Saved finding");
            issue.setReason("Saved finding details");
            result.addIssue(issue);
        }
        return analysisRepository.saveAndFlush(result);
    }
}
