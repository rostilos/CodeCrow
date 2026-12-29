package org.rostilos.codecrow.analysisengine;

import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.rostilos.codecrow.analysisengine.service.AstScopeEnricher;
import org.rostilos.codecrow.analysisengine.service.IssueReconciliationEngine;
import org.rostilos.codecrow.analysisengine.service.pr.PrIssueTrackingService;
import org.rostilos.codecrow.core.model.codeanalysis.*;
import org.rostilos.codecrow.core.model.project.Project;
import org.rostilos.codecrow.core.model.qualitygate.*;
import org.rostilos.codecrow.core.model.workspace.Workspace;
import org.rostilos.codecrow.core.persistence.repository.codeanalysis.*;
import org.rostilos.codecrow.testsupport.base.IntegrationTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.transaction.TestTransaction;
import org.springframework.transaction.annotation.Transactional;
import java.util.Map;
import java.util.List;
import java.util.Set;
import org.rostilos.codecrow.analysisengine.dto.request.ai.AiAnalysisRequestImpl;
import org.rostilos.codecrow.analysisengine.service.branch.BranchIssueMappingService;
import org.rostilos.codecrow.core.model.branch.Branch;
import java.util.UUID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

@IntegrationTest
@SpringBootTest(classes=PrTrackingPersistenceIT.Config.class,
    properties={"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop"})
class PrTrackingPersistenceIT {
    @SpringBootConfiguration @EnableAutoConfiguration
    @EntityScan("org.rostilos.codecrow.core.model")
    @EnableJpaRepositories(basePackageClasses={CodeAnalysisRepository.class,
            org.rostilos.codecrow.core.persistence.repository.branch.BranchIssueRepository.class,
            org.rostilos.codecrow.core.persistence.repository.qualitygate.QualityGateRepository.class,
            org.rostilos.codecrow.core.persistence.repository.reviewcheck.ReviewCheckResultRepository.class})
    static class Config {
        @Bean org.springframework.boot.autoconfigure.orm.jpa.HibernatePropertiesCustomizer inspectSql() {
            return properties -> properties.put("hibernate.session_factory.statement_inspector",
                    (org.hibernate.resource.jdbc.spi.StatementInspector) sql -> {
                        var statements = RECORDED.get();
                        if (statements != null) statements.add(sql.toLowerCase(java.util.Locale.ROOT));
                        return sql;
                    });
        }
        @Bean org.rostilos.codecrow.core.service.CodeAnalysisService analysisService(CodeAnalysisIssueRepository issues, CodeAnalysisRepository analyses,
                org.rostilos.codecrow.core.persistence.repository.qualitygate.QualityGateRepository gates,
                org.rostilos.codecrow.core.persistence.repository.reviewcheck.ReviewCheckResultRepository checks) {
            return new org.rostilos.codecrow.core.service.CodeAnalysisService(analyses, issues, gates,
                new org.rostilos.codecrow.core.service.qualitygate.QualityGateEvaluator(gates, new org.rostilos.codecrow.core.service.reviewcheck.ReviewCheckResultService(checks)),
                new org.rostilos.codecrow.core.service.IssueDeduplicationService(),
                new org.rostilos.codecrow.core.service.PrChangeSummaryService(analyses, new com.fasterxml.jackson.databind.ObjectMapper()));
        }
        @Bean PrIssueTrackingService tracking(org.rostilos.codecrow.core.service.CodeAnalysisService analysisService) {
            return new PrIssueTrackingService(mock(IssueReconciliationEngine.class), new AstScopeEnricher(), analysisService);
        }
    }
    private static final ThreadLocal<List<String>> RECORDED = new ThreadLocal<>();

    @Autowired EntityManager em;
    @Autowired CodeAnalysisRepository analyses;
    @Autowired PrIssueTrackingService tracking;
    @Autowired org.rostilos.codecrow.core.service.CodeAnalysisService analysisService;
    @Autowired javax.sql.DataSource dataSource;
    @Autowired CodeAnalysisIssueRepository analysisIssues;
    @Autowired org.rostilos.codecrow.core.persistence.repository.branch.BranchIssueRepository branchIssues;

    @Test @Transactional
    void removalImpactSurvivesBranchImportAndReloadWithMissingHeadPath() {
        String name = UUID.randomUUID().toString();
        var workspace = new Workspace(name, name, "removal test"); em.persist(workspace);
        var project = new Project(); project.setWorkspace(workspace); project.setNamespace(name); em.persist(project);
        var analysis = new CodeAnalysis(); analysis.setProject(project); analysis.setAnalysisType(AnalysisType.PR_REVIEW);
        analysis.setPrNumber(9L); analysis.setCommitHash("head"); analysis.setPrVersion(1); em.persist(analysis);
        var issue = new CodeAnalysisIssue(); issue.setAnalysis(analysis); issue.setFilePath("deleted.py");
        issue.setSeverity(IssueSeverity.HIGH); issue.setAnchorSide(IssueAnchorSide.BASE);
        issue.setReason("Deleting the authorization guard leaves the surviving caller unprotected.");
        em.persist(issue);
        var branch = new org.rostilos.codecrow.core.model.branch.Branch(); branch.setProject(project);
        branch.setBranchName("main"); em.persist(branch); em.flush();
        new org.rostilos.codecrow.analysisengine.service.branch.BranchIssueMappingService(analysisIssues, branchIssues)
                .mapCodeAnalysisIssuesToBranch(java.util.Set.of("deleted.py"), java.util.Set.of(), branch, project, 9L);
        em.flush(); TestTransaction.flagForCommit(); TestTransaction.end(); TestTransaction.start();
        var imported = branchIssues.findByBranchIdAndOriginIssueId(branch.getId(), issue.getId()).orElseThrow();
        assertThat(imported.getAnchorSide()).isEqualTo(IssueAnchorSide.BASE);
        assertThat(imported.isResolved()).isFalse();
    }

    @Test
    void summaryMigrationPreservesEachAnalysisPayload() throws Exception {
        String schema = "atomic_summary_" + UUID.randomUUID().toString().replace("-", "");
        try (var connection = dataSource.getConnection(); var sql = connection.createStatement()) {
            sql.execute("CREATE SCHEMA " + schema);
            try {
                connection.setSchema(schema);
                sql.execute("CREATE TABLE code_analysis (id bigint PRIMARY KEY)");
                sql.execute("CREATE TABLE pr_change_summary (analysis_id bigint PRIMARY KEY, payload text)");
                sql.execute("INSERT INTO code_analysis VALUES (1),(2),(3)");
                sql.execute("INSERT INTO pr_change_summary VALUES (1,'{\"baseRevision\":\"one\"}'),(2,'{\"baseRevision\":\"two\"}')");
                try (var migration = getClass().getResourceAsStream("/db/migration/managed/V2.38.0__atomic_pr_change_summary.sql")) {
                    assertThat(migration).isNotNull();
                    sql.execute(new String(migration.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
                }
                try (var rows = sql.executeQuery("SELECT pr_change_summary_payload FROM code_analysis ORDER BY id")) {
                    rows.next(); assertThat(rows.getString(1)).isEqualTo("{\"baseRevision\":\"one\"}");
                    rows.next(); assertThat(rows.getString(1)).isEqualTo("{\"baseRevision\":\"two\"}");
                    rows.next(); assertThat(rows.getString(1)).isNull();
                }
            } finally { connection.setSchema("public"); sql.execute("DROP SCHEMA " + schema + " CASCADE"); }
        }
    }

    @Test @Transactional
    void summaryCommitsWithItsExactAnalysisAndRollsBackWithIt() {
        String name = UUID.randomUUID().toString();
        var workspace = new Workspace(name, name, "summary test"); em.persist(workspace);
        var project = new Project(); project.setWorkspace(workspace); project.setNamespace(name); em.persist(project);
        em.flush();
        Map<String,Object> summary = Map.of("projectId", project.getId(), "pullRequestId", 9L,
                "sourceRevision", "head", "baseRevision", "base-one", "files", java.util.List.of(Map.of("path", "a.py")));
        var saved = analysisService.createAnalysisFromAiResponse(project,
                Map.of("comment", "Review", "prChangeSummary", summary), 9L, "main", "feature", "head", null, null, "review-one");
        em.flush(); TestTransaction.flagForCommit(); TestTransaction.end(); TestTransaction.start();
        String stored = (String) em.createNativeQuery("SELECT pr_change_summary_payload FROM code_analysis WHERE id=:id")
                .setParameter("id", saved.getId()).getSingleResult();
        assertThat(stored).contains("base-one", "a.py");
        var rolledBack = analysisService.createAnalysisFromAiResponse(project,
                Map.of("comment", "Review", "prChangeSummary", summary), 9L, "main", "feature", "head", null, null, "review-two");
        em.flush(); TestTransaction.flagForRollback(); TestTransaction.end(); TestTransaction.start();
        assertThat(analyses.findById(rolledBack.getId())).isEmpty();
        assertThat(em.createNativeQuery("SELECT pr_change_summary_payload FROM code_analysis WHERE id=:id")
                .setParameter("id", saved.getId()).getSingleResult()).isEqualTo(stored);
        var degraded = analysisService.createAnalysisFromAiResponse(project,
                Map.of("comment", "Review", "prChangeSummary", Map.of("projectId", -1L)),
                9L, "main", "feature", "new-head", null, null, "degraded");
        em.flush(); TestTransaction.flagForCommit(); TestTransaction.end(); TestTransaction.start();
        assertThat(analyses.findById(degraded.getId()).orElseThrow().getPrChangeSummaryPayload()).isNull();
    }

    @Test
    void manualDecisionMigrationBackfillsRecordedClosuresAndInitializesConcurrencyVersion() throws Exception {
        String schema = "manual_decision_" + UUID.randomUUID().toString().replace("-", "");
        try (var connection = dataSource.getConnection(); var sql = connection.createStatement()) {
            sql.execute("CREATE SCHEMA " + schema);
            try {
                connection.setSchema(schema);
                sql.execute("CREATE TABLE code_analysis_issue (id bigint PRIMARY KEY, is_resolved boolean, resolved_by text, resolved_at timestamptz, created_at timestamptz)");
                sql.execute("INSERT INTO code_analysis_issue VALUES (1,true,'manual','2026-01-01','2025-01-01'),(2,true,'pr-tracking','2026-01-01','2025-01-01'),(3,false,null,null,'2025-01-01')");
                try (var migration = getClass().getResourceAsStream("/db/migration/managed/V2.37.0__manual_pr_issue_decisions.sql")) {
                    assertThat(migration).isNotNull();
                    sql.execute(new String(migration.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
                }
                try (var rows = sql.executeQuery("SELECT id, manual_status_resolved, manual_status_updated_at=resolved_at AS preserved_time, row_version FROM code_analysis_issue ORDER BY id")) {
                    rows.next(); assertThat(rows.getBoolean(2)).isTrue(); assertThat(rows.getBoolean(3)).isTrue(); assertThat(rows.getLong(4)).isZero();
                    rows.next(); assertThat(rows.getObject(2)).isNull(); assertThat(rows.getLong(4)).isZero();
                    rows.next(); assertThat(rows.getObject(2)).isNull();
                }
            } finally { connection.setSchema("public"); sql.execute("DROP SCHEMA " + schema + " CASCADE"); }
        }
    }

    @Test
    void iterationMigrationPreservesOldRowsAndAllowsAnotherReviewAtSameCommit() throws Exception {
        String schema = "review_identity_" + UUID.randomUUID().toString().replace("-", "");
        try (var connection = dataSource.getConnection(); var sql = connection.createStatement()) {
            sql.execute("CREATE SCHEMA " + schema);
            try {
                connection.setSchema(schema);
                sql.execute("CREATE TABLE code_analysis (id bigint PRIMARY KEY, project_id bigint, pr_number bigint, commit_hash text, pr_version integer, CONSTRAINT uq_code_analysis_project_commit UNIQUE(project_id,commit_hash,pr_number))");
                sql.execute("INSERT INTO code_analysis VALUES (1,7,9,'head',1)");
                try (var migration = getClass().getResourceAsStream("/db/migration/managed/V2.36.0__pr_review_iteration_identity.sql")) {
                    assertThat(migration).isNotNull();
                    sql.execute(new String(migration.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
                }
                sql.execute("INSERT INTO code_analysis VALUES (2,7,9,'head',2)");
                try (var rows = sql.executeQuery("SELECT count(*) FROM code_analysis")) {
                    rows.next(); assertThat(rows.getInt(1)).isEqualTo(2);
                }
            } finally { connection.setSchema("public"); sql.execute("DROP SCHEMA " + schema + " CASCADE"); }
        }
    }

    @Test @Transactional
    void staleAnalysisSaveCannotOverwriteConcurrentManualDecision() {
        String name = UUID.randomUUID().toString();
        var workspace = new Workspace(name, name, "test"); em.persist(workspace);
        var project = new Project(); project.setWorkspace(workspace); project.setNamespace(name); em.persist(project);
        var stale = analysis(project, 1, false);
        em.flush(); TestTransaction.flagForCommit(); TestTransaction.end(); TestTransaction.start();
        var fresh = analyses.findById(stale.getId()).orElseThrow();
        fresh.getIssues().get(0).setResolved(true);
        fresh.getIssues().get(0).setResolvedBy("manual");
        fresh.getIssues().get(0).setResolvedAt(java.time.OffsetDateTime.now());
        analysisService.saveAnalysis(fresh);
        TestTransaction.flagForCommit(); TestTransaction.end();

        assertThatThrownBy(() -> analysisService.saveAnalysis(stale))
                .isInstanceOf(org.springframework.orm.ObjectOptimisticLockingFailureException.class);
        assertThatThrownBy(() -> tracking.trackPrIteration(stale, null, Map.of()))
                .isInstanceOf(org.springframework.orm.ObjectOptimisticLockingFailureException.class);
        TestTransaction.start();
        var retained = analyses.findById(stale.getId()).orElseThrow();
        assertThat(retained.getIssues().get(0).isResolved()).isTrue();
        assertThat(retained.getTotalIssues()).isZero();
    }

    @Test @Transactional
    void firstAndPartialReviewsPersistScopeWithoutInheritingResolution() {
        String name = UUID.randomUUID().toString();
        var workspace = new Workspace(name, name, "test"); em.persist(workspace);
        var project = new Project(); project.setWorkspace(workspace); project.setNamespace(name); em.persist(project);
        var first = analysis(project, 1, true);
        var partial = analysis(project, 2, false);
        partial.setStatus(AnalysisStatus.PARTIAL);
        em.flush(); TestTransaction.flagForCommit(); TestTransaction.end();

        first.getIssues().get(0).setScopeStartLine(1);
        partial.getIssues().get(0).setScopeStartLine(1);
        tracking.trackPrIteration(first, null, Map.of());
        tracking.trackPrIteration(partial, first, Map.of());

        TestTransaction.start();
        assertThat(analyses.findById(first.getId()).orElseThrow().getIssues().get(0).getScopeStartLine()).isOne();
        var saved = analyses.findById(partial.getId()).orElseThrow();
        assertThat(saved.getIssues().get(0).getScopeStartLine()).isOne();
        assertThat(saved.getIssues().get(0).isResolved()).isFalse();
        assertThat(saved.getAnalysisResult()).isEqualTo(AnalysisResult.SKIPPED);
    }

    @Test @Transactional
    void lateReviewCheckRefreshKeepsCommittedManualCounts() {
        String name = UUID.randomUUID().toString();
        var workspace = new Workspace(name, name, "test"); em.persist(workspace);
        var project = new Project(); project.setWorkspace(workspace); project.setNamespace(name); em.persist(project);
        var old = analysis(project, 1, false);
        em.flush(); TestTransaction.flagForCommit(); TestTransaction.end(); TestTransaction.start();
        var manual = analyses.findById(old.getId()).orElseThrow().getIssues().get(0);
        manual.setResolved(true);
        manual.setManualStatusResolved(true);
        TestTransaction.flagForCommit(); TestTransaction.end();

        analysisService.refreshSavedAnalysis(old, List.of());

        TestTransaction.start();
        var saved = analyses.findById(old.getId()).orElseThrow();
        assertThat(saved.getIssues().get(0).getManualStatusResolved()).isTrue();
        assertThat(saved.getResolvedCount()).isOne();
        assertThat(saved.getTotalIssues()).isZero();
        assertThat(old.getTotalIssues()).isZero();
    }

    @Test @Transactional
    void manualResolutionSurvivesEmptyIterationAndNoIdRediscoveryWithinOwnPr() {
        String name = UUID.randomUUID().toString();
        var workspace = new Workspace(name, name, "test"); em.persist(workspace);
        var project = new Project(); project.setWorkspace(workspace); project.setNamespace(name); em.persist(project);
        Map<String, Object> issue = Map.of("file", "a.py", "line", 2, "severity", "HIGH",
                "category", "BUG_RISK", "title", "Risky call", "codeSnippet", "risky()",
                "reason", "The unchecked input reaches the risky call and can invalidate persisted data.");
        Map<String, Object> response = Map.of("comment", "Review", "issues", java.util.List.of(issue));
        var old = analysisService.createAnalysisFromAiResponse(project, response, 9L,
                "main", "feature", "head-1", "actor", "actor", "review-1", Map.of("a.py", "x\nrisky()\n"));
        var decision = old.getIssues().get(0); decision.setResolved(true); decision.setResolvedBy("manual");
        decision.setResolvedAt(java.time.OffsetDateTime.now()); decision.setResolvedDescription("Accepted risk");
        analysisService.saveAnalysis(old);
        analysisService.createAnalysisFromAiResponse(project, Map.of("comment", "Empty", "issues", java.util.List.of()),
                9L, "main", "feature", "head-2", "actor", "actor", "review-2");
        em.flush(); TestTransaction.flagForCommit(); TestTransaction.end(); TestTransaction.start();

        var rediscovered = analysisService.createAnalysisFromAiResponse(project, response, 9L,
                "main", "feature", "head-3", "actor", "actor", "review-3", Map.of("a.py", "// shifted\nx\nrisky()\n"));
        em.flush(); em.clear();
        var persisted = analyses.findById(rediscovered.getId()).orElseThrow();
        assertThat(persisted.getIssues().get(0).isResolved()).isTrue();
        assertThat(persisted.getTotalIssues()).isZero();
        var anotherPr = analysisService.createAnalysisFromAiResponse(project, response, 10L,
                "main", "other", "head-3", "actor", "actor", "review-other", Map.of("a.py", "x\nrisky()\n"));
        assertThat(anotherPr.getIssues().get(0).isResolved()).isFalse();

        var reopened = analyses.findById(old.getId()).orElseThrow().getIssues().get(0);
        reopened.setResolved(false); reopened.setResolvedBy(null); reopened.setResolvedAt(null);
        org.springframework.test.util.ReflectionTestUtils.setField(reopened, "manualStatusResolved", false);
        org.springframework.test.util.ReflectionTestUtils.setField(reopened, "manualStatusUpdatedAt", java.time.OffsetDateTime.now());
        analysisService.saveAnalysis(reopened.getAnalysis());
        var afterReopen = analysisService.createAnalysisFromAiResponse(project, response, 9L,
                "main", "feature", "head-4", "actor", "actor", "review-4", Map.of("a.py", "x\nrisky()\n"));
        assertThat(afterReopen.getIssues().get(0).isResolved()).isFalse();
    }

    @Test @Transactional
    void resolvedLineageSurvivesMissingHashesEmptyReviewAndIdlessRediscoveryAtMerge() {
        String name = UUID.randomUUID().toString();
        var workspace = new Workspace(name, name, "history"); em.persist(workspace);
        var project = new Project(); project.setWorkspace(workspace); project.setNamespace(name); em.persist(project);
        var branch = new Branch(); branch.setProject(project); branch.setBranchName("main"); em.persist(branch);
        var mapping = new BranchIssueMappingService(analysisIssues, branchIssues);
        Map<String, Object> defect = Map.of("file", "a.py", "line", 2, "severity", "HIGH",
                "title", "Risky call", "codeSnippet", "risky()",
                "reason", "The unchecked input reaches the risky call and can invalidate persisted data.");
        var initial = analysisService.createAnalysisFromAiResponse(project,
                Map.of("comment", "Found", "issues", List.of(defect)), 9L, "main", "feature",
                "head-1", null, null, "review-1", Map.of("a.py", "x\nrisky()\n"));
        var firstId = initial.getIssues().get(0).getId();
        var fixed = analysisService.createAnalysisFromAiResponse(project, Map.of("comment", "Fixed",
                "issues", List.of(Map.of("id", firstId, "file", "a.py", "line", 5, "severity", "LOW",
                        "reason", "Updated diagnosis", "title", "Corrected call", "isResolved", true,
                        "resolutionReason", "Caller checks input"))), 9L, "main", "feature", "head-2", null, null);
        var fixedId = fixed.getIssues().get(0).getId();
        analysisService.createAnalysisFromAiResponse(project, Map.of("comment", "Empty", "issues", List.of()),
                9L, "main", "feature", "head-3", null, null);
        em.flush(); em.clear();
        var before = AiAnalysisRequestImpl.builder()
                .withAllPrAnalysesData(analysisService.getAllPrAnalyses(project.getId(), 9L))
                .build().getPreviousCodeAnalysisIssues();
        assertThat(before).singleElement().satisfies(i -> {
            assertThat(i.id()).isEqualTo(fixedId.toString());
            assertThat(i.status()).isEqualTo("resolved");
            assertThat(i.resolvedDescription()).isEqualTo("Caller checks input");
        });

        var replay = analysisService.createAnalysisFromAiResponse(project,
                Map.of("comment", "Repeated", "issues", List.of(defect)), 9L, "main", "feature",
                "head-4", null, null, "review-4", Map.of());
        em.flush(); em.clear();
        var reloaded = analyses.findById(replay.getId()).orElseThrow();
        assertThat(reloaded.getTotalIssues()).isZero();
        assertThat(reloaded.getIssues()).singleElement().satisfies(i -> {
            assertThat(i.isResolved()).isTrue();
            assertThat(i.getTrackedFromIssueId()).isEqualTo(fixedId);
            assertThat(i.getResolvedAnalysisId()).isEqualTo(fixed.getId());
        });
        assertThat(mapping.findPrIssuePaths(project.getId(), 9L)).isEmpty();
        var files = Set.of("a.py");
        mapping.mapCodeAnalysisIssuesToBranch(files, files, branch, project, 9L);
        assertThat(branchIssues.findByBranchId(branch.getId())).isEmpty();
    }

    @Test @Transactional
    void incrementalImportUsesOnlyCompletedScopedSourcesAndSurvivesReplay() {
        String name = UUID.randomUUID().toString();
        var workspace = new Workspace(name, name, "merge"); em.persist(workspace);
        var project = new Project(); project.setWorkspace(workspace); project.setNamespace(name); em.persist(project);
        var branch = new Branch(); branch.setProject(project); branch.setBranchName("main");
        branch.setCommitHash("direct"); em.persist(branch);
        var mapping = new BranchIssueMappingService(analysisIssues, branchIssues);
        var files = Set.of("a.py");
        Map<String,Object> defect = Map.of("file", "a.py", "line", 7, "severity", "MEDIUM",
                "title", "Risky call", "reason", "The unchecked input reaches the risky call and can invalidate persisted data.");
        var review = Map.<String,Object>of("comment", "Found", "issues", List.of(defect));
        analysisService.createAnalysisFromAiResponse(project, review, 9L, "main", "feature", "p1", null, null);
        analysisService.createAnalysisFromAiResponse(project, Map.of("comment", "Empty", "issues", List.of()),
                9L, "main", "feature", "p2", null, null);
        var latest = analysisService.createAnalysisFromAiResponse(project, review, 9L, "main", "feature", "p3", null, null);
        var partial = analysisService.createAnalysisFromAiResponse(project, Map.of("comment", "Incomplete",
                "analysisCompletion", Map.of("status", "partial"), "issues", List.of(defect)),
                9L, "main", "feature", "p4", null, null);
        partial.getIssues().get(0).setResolved(true);
        analysisService.createAnalysisFromAiResponse(project, review, 10L, "main", "unmerged", "direct", null, null);
        analysisService.createDirectPushAnalysisFromAiResponse(project, review, "main", "earlier", Map.of());
        var direct = analysisService.createDirectPushAnalysisFromAiResponse(project,
                Map.of("comment", "Push", "issues", List.of(Map.of("file", "a.py", "line", 7,
                        "title", "Separate", "reason", "A different defect", "severity", "HIGH"))),
                "main", "direct", Map.of());
        em.flush(); em.clear();
        mapping.mapCodeAnalysisIssuesToBranch(files, files, branch, project);
        assertThat(branchIssues.findByBranchId(branch.getId())).singleElement()
                .satisfies(i -> assertThat(i.getOriginAnalysisId()).isEqualTo(direct.getId()));
        mapping.mapCodeAnalysisIssuesToBranch(files, files, branch, project, 9L);
        em.flush(); em.clear();
        mapping.mapCodeAnalysisIssuesToBranch(files, files, branch, project, 9L);
        assertThat(branchIssues.findByBranchId(branch.getId())).extracting(i -> i.getOriginAnalysisId())
                .containsExactlyInAnyOrder(direct.getId(), latest.getId());
    }

    @Test @Transactional
    void sameHeadWithChangedReviewIdentityKeepsBothIterationsAndReturnsLatestCache() {
        String name = UUID.randomUUID().toString();
        var workspace = new Workspace(name, name, "test"); em.persist(workspace);
        var project = new Project(); project.setWorkspace(workspace); project.setNamespace(name); em.persist(project);
        var first = analysisService.createAnalysisFromAiResponse(project, Map.of("comment", "old", "issues", java.util.List.of()),
                9L, "main", "feature", "same-head", "actor", "actor", "old-identity");
        var second = analysisService.createAnalysisFromAiResponse(project, Map.of("comment", "new", "issues", java.util.List.of()),
                9L, "main", "feature", "same-head", "actor", "actor", "new-identity");
        em.flush(); TestTransaction.flagForCommit(); TestTransaction.end(); TestTransaction.start();
        assertThat(second.getId()).isNotEqualTo(first.getId());
        assertThat(analyses.findById(first.getId()).orElseThrow().getComment()).isEqualTo("old");
        assertThat(analysisService.getCodeAnalysisCache(project.getId(), "same-head", 9L)).get()
                .extracting(CodeAnalysis::getComment).isEqualTo("new");
    }

    @Test @Transactional
    void laterBranchReviewCanReplacePartialCoverageWithoutLosingEarlierReports() {
        String name = UUID.randomUUID().toString();
        var workspace = new Workspace(name, name, "test"); em.persist(workspace);
        var project = new Project(); project.setWorkspace(workspace); project.setNamespace(name); em.persist(project);
        Map<String, Object> partial = Map.of("comment", "Incomplete", "issues", java.util.List.of(),
                "analysisCompletion", Map.of("status", "partial"));
        var first = analysisService.createDirectPushAnalysisFromAiResponse(project, partial, "main", "same-head", Map.of());
        var second = analysisService.createDirectPushAnalysisFromAiResponse(project, partial, "main", "same-head", Map.of());
        var complete = analysisService.createDirectPushAnalysisFromAiResponse(project,
                Map.of("comment", "Complete", "issues", java.util.List.of()), "main", "same-head", Map.of());
        em.flush(); em.clear();
        assertThat(first.getId()).isNotEqualTo(second.getId()).isNotEqualTo(complete.getId());
        assertThat(analyses.findById(first.getId()).orElseThrow().getStatus())
                .isEqualTo(org.rostilos.codecrow.core.model.codeanalysis.AnalysisStatus.PARTIAL);
        assertThat(analysisService.createDirectPushAnalysisFromAiResponse(project,
                Map.of("comment", "unused", "issues", java.util.List.of()), "main", "same-head", Map.of()).getId())
                .isEqualTo(complete.getId());
    }

    @Test @Transactional
    void removalReevaluatesTheGateOfTheDetachedPreviousReview() {
        String name = UUID.randomUUID().toString();
        var workspace = new Workspace(name, name, "tracking"); em.persist(workspace);
        var gate = new QualityGate(); gate.setWorkspace(workspace); gate.setName("No open issues");
        var condition = new QualityGateCondition();
        condition.setMetric(QualityGateMetric.NEW_ISSUES);
        condition.setComparator(QualityGateComparator.GREATER_THAN);
        gate.addCondition(condition); em.persist(gate);
        var project = new Project(); project.setWorkspace(workspace); project.setNamespace(name);
        project.setQualityGate(gate); em.persist(project);
        var previous = analysis(project, 1, false);
        previous.setPrChangeSummaryPayload("x".repeat(2_000_000));
        previous.getIssues().get(0).setCodeSnippet("unsafe_write(untrusted_input)");
        analysisService.saveAnalysis(previous);
        assertThat(previous.getAnalysisResult()).isEqualTo(AnalysisResult.FAILED);
        analysisService.createAnalysisFromAiResponse(project, Map.of("comment", "Fixed", "issues", List.of()),
                9L, "main", "feature", "head-2", null, null);
        em.flush(); TestTransaction.flagForCommit(); TestTransaction.end();

        var history = analysisService.getAllPrAnalyses(project.getId(), 9L);
        var statements = new java.util.ArrayList<String>();
        RECORDED.set(statements);
        try {
            tracking.trackPrIteration(history.get(0), history.get(1), Map.of("a.py", "return validated\n"));
        } finally {
            RECORDED.remove();
        }
        long payloadQueries = statements.stream().filter(sql -> sql.contains("pr_change_summary_payload")).count();
        long joined = statements.stream().filter(sql -> sql.contains("pr_change_summary_payload") &&
                sql.contains("join code_analysis_issue")).count();
        System.out.printf("Detached PR tracking SQL: graph statements=%d, graph joined to issues=%d%n", payloadQueries, joined);
        assertThat(statements).isNotEmpty();
        assertThat(payloadQueries).isZero();
        assertThat(history.get(1).getAnalysisResult()).isEqualTo(AnalysisResult.PASSED);
        TestTransaction.start();
        var saved = analyses.findById(previous.getId()).orElseThrow();
        assertThat(saved.getResolvedCount()).isOne();
        assertThat(saved.getTotalIssues()).isZero();
        assertThat(saved.getAnalysisResult()).isEqualTo(AnalysisResult.PASSED);
        assertThat(saved.getPrChangeSummaryPayload()).isEqualTo(previous.getPrChangeSummaryPayload());
    }

    @Test @Transactional
    void resolutionAndParentCountsSurviveTransactionAndReload() {
        String name = UUID.randomUUID().toString();
        var workspace = new Workspace(name, name, "test"); em.persist(workspace);
        var project = new Project(); project.setWorkspace(workspace); project.setNamespace(name); em.persist(project);
        var previous = analysis(project, 1, true);
        var current = analysis(project, 2, false);
        em.flush(); TestTransaction.flagForCommit(); TestTransaction.end();

        tracking.trackPrIteration(current, previous, Map.of("a.py", "risky()\n"));

        TestTransaction.start();
        var tracked = current.getIssues().get(0);
        tracked.setIntroducingCommitHash("head-1");
        em.merge(tracked);
        em.flush();
        em.clear();
        var reloaded = analyses.findById(current.getId()).orElseThrow();
        assertThat(reloaded.getIssues().get(0).isResolved()).isTrue();
        assertThat(reloaded.getIssues().get(0).getIntroducingCommitHash()).isEqualTo("head-1");
        assertThat(reloaded.getTotalIssues()).isZero();
        assertThat(reloaded.getResolvedCount()).isEqualTo(1);
    }

    private CodeAnalysis analysis(Project project, int version, boolean resolved) {
        var analysis = new CodeAnalysis(); analysis.setProject(project); analysis.setPrNumber(9L);
        analysis.setAnalysisType(AnalysisType.PR_REVIEW); analysis.setCommitHash("head-" + version);
        analysis.setPrVersion(version);
        var issue = new CodeAnalysisIssue(); issue.setFilePath("a.py"); issue.setLineNumber(1);
        issue.setTitle("Risky call"); issue.setReason("Risky call"); issue.setSeverity(IssueSeverity.HIGH);
        issue.setIssueFingerprint("same-fingerprint"); issue.setResolved(resolved);
        analysis.addIssue(issue); em.persist(analysis); return analysis;
    }
}
