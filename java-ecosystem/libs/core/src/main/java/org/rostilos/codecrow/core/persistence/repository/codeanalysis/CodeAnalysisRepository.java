package org.rostilos.codecrow.core.persistence.repository.codeanalysis;
import org.rostilos.codecrow.core.model.codeanalysis.CodeAnalysis;
import org.rostilos.codecrow.core.model.codeanalysis.AnalysisType;
import org.rostilos.codecrow.core.model.codeanalysis.AnalysisStatus;
import org.rostilos.codecrow.core.model.codeanalysis.AnalysisResult;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public interface CodeAnalysisRepository extends JpaRepository<CodeAnalysis, Long> {
    interface StatusRow {
        Long getId();
        AnalysisStatus getStatus();
        AnalysisResult getAnalysisResult();
    }

    // Acquire report locks in a stable order before Hibernate loads any versioned issue rows.
    @Query(value = """
            SELECT id, status, analysis_result AS "analysisResult" FROM code_analysis
            WHERE project_id = :projectId
              AND id IN (SELECT analysis_id FROM code_analysis_issue WHERE id IN (:issueIds))
            ORDER BY id FOR UPDATE
            """, nativeQuery = true)
    List<StatusRow> lockForIssueStatusUpdate(Long projectId, List<Long> issueIds);

    @Query(value = """
            SELECT id, status, analysis_result AS "analysisResult" FROM code_analysis
            WHERE project_id = :projectId AND id = :id FOR UPDATE
            """, nativeQuery = true)
    Optional<StatusRow> lockForCountRefresh(Long projectId, Long id);

    @Modifying
    @Query("""
            UPDATE CodeAnalysis a SET a.totalIssues = :total, a.highSeverityCount = :high,
              a.mediumSeverityCount = :medium, a.lowSeverityCount = :low, a.infoSeverityCount = :info,
              a.resolvedCount = :resolved, a.analysisResult = :result, a.updatedAt = :now
            WHERE a.id = :id AND a.project.id = :projectId
            """)
    void updateIssueCounts(Long projectId, Long id, int total, int high, int medium, int low,
                           int info, int resolved, AnalysisResult result, OffsetDateTime now);

    interface LatestAnalysis {
        Long getProjectId();
        OffsetDateTime getLastAnalysisAt();
    }

    @Query("""
            SELECT a.project.id AS projectId, MAX(a.createdAt) AS lastAnalysisAt
            FROM CodeAnalysis a
            WHERE a.project.workspace.id = :workspaceId AND a.project.id IN :projectIds
              AND a.status = org.rostilos.codecrow.core.model.codeanalysis.AnalysisStatus.ACCEPTED
            GROUP BY a.project.id
            """)
    List<LatestAnalysis> latestByProject(@Param("workspaceId") Long workspaceId, @Param("projectIds") List<Long> projectIds);

    // Fetch issues separately: collection joins repeat the large saved source payload per issue.
    interface PendingQaDocumentation {
        Long getId();
        Long getProjectId();
    }

    @Query("SELECT a FROM CodeAnalysis a WHERE a.project.id = :projectId " +
            "AND (:prNumber IS NULL OR a.prNumber = :prNumber) " +
            "AND (:commitHash IS NULL OR a.commitHash = :commitHash) " +
            "AND (:branch IS NULL OR a.sourceBranchName = :branch OR (a.prNumber IS NULL AND a.branchName = :branch)) " +
            "ORDER BY a.createdAt DESC, a.id DESC")
    List<CodeAnalysis> findDeveloperContext(@Param("projectId") Long projectId, @Param("prNumber") Long prNumber,
                                            @Param("commitHash") String commitHash, @Param("branch") String branch,
                                            Pageable page);

    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT a FROM CodeAnalysis a WHERE a.id = :id AND a.project.id = :projectId")
    Optional<CodeAnalysis> findForQaQueue(@Param("projectId") Long projectId, @Param("id") Long id);

    @org.springframework.data.jpa.repository.Modifying
    @Query("UPDATE CodeAnalysis a SET a.qaDocumentationPending = false WHERE a.id = :id AND a.project.id = :projectId")
    void consumeQaIntent(@Param("projectId") Long projectId, @Param("id") Long id);

    // Polling must not buffer a batch of saved review payloads just to discover work.
    @Query("SELECT a.id AS id, a.project.id AS projectId FROM CodeAnalysis a "
            + "WHERE a.qaDocumentationPending = true ORDER BY a.id")
    List<PendingQaDocumentation> findPendingQaDocumentation(Pageable page);

    @Query("SELECT a.sourceBranchName FROM CodeAnalysis a WHERE a.id = :id AND a.project.id = :projectId")
    Optional<String> findSourceBranchForQa(@Param("id") Long id, @Param("projectId") Long projectId);

    List<CodeAnalysis> findByProjectIdOrderByCreatedAtDesc(Long projectId);

    List<CodeAnalysis> findByProjectIdAndAnalysisTypeOrderByCreatedAtDesc(Long projectId, AnalysisType analysisType);

    List<CodeAnalysis> findByProjectIdAndStatusOrderByCreatedAtDesc(Long projectId, AnalysisStatus status);

    Optional<CodeAnalysis> findByProjectIdAndPrNumber(Long projectId, Long prNumber);

    Optional<CodeAnalysis> findByProjectIdAndPrNumberAndPrVersion(Long projectId, Long prNumber, int prVersion);

    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    default Optional<CodeAnalysis> findByProjectIdAndCommitHashAndPrNumber(Long projectId, String commitHash, Long prNumber) {
        var analysis = findReviewWithoutIssues(projectId, commitHash, prNumber);
        // Load the collection separately so large saved source is not repeated for every issue.
        analysis.ifPresent(value -> org.hibernate.Hibernate.initialize(value.getIssues()));
        return analysis;
    }

    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {
            "project",
            "project.workspace",
            "project.vcsBinding",
            "project.vcsBinding.vcsConnection",
            "project.aiBinding"
    })
    @Query("SELECT ca FROM CodeAnalysis ca WHERE ca.id = " +
            "(SELECT candidate.id FROM CodeAnalysis candidate WHERE candidate.project.id = :projectId " +
            "AND candidate.commitHash = :commitHash AND candidate.prNumber = :prNumber " +
            "ORDER BY candidate.prVersion DESC, candidate.id DESC LIMIT 1)")
    Optional<CodeAnalysis> findReviewWithoutIssues(
            @Param("projectId") Long projectId, @Param("commitHash") String commitHash, @Param("prNumber") Long prNumber);

    Optional<CodeAnalysis> findByProjectIdAndCommitHash(Long projectId, String commitHash);
    
    List<CodeAnalysis> findByProjectIdAndCommitHashIn(Long projectId, List<String> commitHashes);

    List<CodeAnalysis> findByProjectIdAndBranchName(Long projectId, String branchName);

    /**
     * Find the most recent analysis for a project + branch name.
     * Used by the branch-level source viewer to load the latest analyzed files.
     */
    @Query("SELECT ca FROM CodeAnalysis ca WHERE ca.id = " +
            "(SELECT ca2.id FROM CodeAnalysis ca2 WHERE ca2.project.id = :projectId " +
            "AND ca2.branchName = :branchName " +
            "ORDER BY ca2.createdAt DESC LIMIT 1)")
    Optional<CodeAnalysis> findLatestByProjectIdAndBranchName(
            @Param("projectId") Long projectId,
            @Param("branchName") String branchName);

    @Query("SELECT ca FROM CodeAnalysis ca WHERE ca.project.id = :projectId " +
            "AND ca.createdAt BETWEEN :startDate AND :endDate " +
            "ORDER BY ca.createdAt DESC")
    List<CodeAnalysis> findByProjectIdAndDateRange(@Param("projectId") Long projectId,
                                                   @Param("startDate") OffsetDateTime startDate,
                                                   @Param("endDate") OffsetDateTime endDate);

    @Query("SELECT ca FROM CodeAnalysis ca WHERE ca.project.id = :projectId " +
            "AND ca.highSeverityCount > 0 ORDER BY ca.createdAt DESC")
    List<CodeAnalysis> findByProjectIdWithHighSeverityIssues(@Param("projectId") Long projectId);

    @Query("SELECT COUNT(ca) FROM CodeAnalysis ca WHERE ca.project.id = :projectId " +
            "AND ca.status <> org.rostilos.codecrow.core.model.codeanalysis.AnalysisStatus.PARTIAL")
    long countReportableByProjectId(@Param("projectId") Long projectId);

    @Query("SELECT AVG(ca.totalIssues) FROM CodeAnalysis ca WHERE ca.project.id = :projectId " +
            "AND ca.status <> org.rostilos.codecrow.core.model.codeanalysis.AnalysisStatus.PARTIAL")
    Double getAverageIssuesPerReportableAnalysis(@Param("projectId") Long projectId);

    Optional<CodeAnalysis> findFirstByProjectIdAndStatusNotOrderByCreatedAtDescIdDesc(
            Long projectId, AnalysisStatus excludedStatus);

    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    default Optional<CodeAnalysis> findByIdAndProjectId(Long id, Long projectId) {
        var analysis = findWithoutIssuesByIdAndProjectId(id, projectId);
        // Preserve detached callers' initialized issues without a payload-multiplying join.
        analysis.ifPresent(value -> org.hibernate.Hibernate.initialize(value.getIssues()));
        return analysis;
    }

    Optional<CodeAnalysis> findWithoutIssuesByIdAndProjectId(Long id, Long projectId);

    @Query("SELECT ca FROM CodeAnalysis ca WHERE ca.project.id = :projectId " +
            "AND (:branch IS NULL OR ca.branchName = :branch) " +
            "AND (:prNumber IS NULL OR ca.prNumber = :prNumber) " +
            "AND ((:status IS NOT NULL AND ca.status = :status) OR " +
            "(:status IS NULL AND ca.status <> org.rostilos.codecrow.core.model.codeanalysis.AnalysisStatus.PARTIAL)) " +
            "ORDER BY ca.createdAt DESC, ca.id DESC")
    Page<CodeAnalysis> findReportHistory(@Param("projectId") Long projectId,
                                        @Param("branch") String branch,
                                        @Param("prNumber") Long prNumber,
                                        @Param("status") AnalysisStatus status,
                                        Pageable pageable);

    interface PrVersion {
        Integer getPrVersion();
        AnalysisStatus getStatus();
    }

    interface IssueReport {
        String getComment();
        String getCommitHash();
        AnalysisStatus getStatus();
    }

    List<PrVersion> findVersionsByProjectIdAndPrNumberOrderByPrVersionDescIdDesc(Long projectId, Long prNumber);

    Optional<IssueReport> findReportByProjectIdAndPrNumberAndPrVersion(Long projectId, Long prNumber, int prVersion);

    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    default Optional<CodeAnalysis> findLatestByProjectId(Long projectId) {
        var analyses = findLatestWithoutIssuesByProjectId(projectId);
        analyses.ifPresent(value -> org.hibernate.Hibernate.initialize(value.getIssues()));
        return analyses;
    }

    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {
            "project",
            "project.workspace",
            "project.vcsBinding",
            "project.vcsBinding.vcsConnection",
            "project.aiBinding",
            "project.aiBinding.aiConnection"
    })
    @Query("SELECT ca FROM CodeAnalysis ca WHERE ca.id = " +
            "(SELECT ca2.id FROM CodeAnalysis ca2 WHERE ca2.project.id = :projectId " +
            "ORDER BY ca2.createdAt DESC LIMIT 1)")
    Optional<CodeAnalysis> findLatestWithoutIssuesByProjectId(@Param("projectId") Long projectId);

    void deleteByProjectId(Long projectId);

    @Query("SELECT COALESCE(MAX(a.prVersion), 0) FROM CodeAnalysis a WHERE a.project.id = :projectId AND a.prNumber = :prNumber")
    Optional<Integer> findMaxPrVersion(@Param("projectId") Long projectId, @Param("prNumber") Long prNumber);

    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    default Optional<CodeAnalysis> findByProjectIdAndPrNumberWithMaxPrVersion(Long projectId, Long prNumber) {
        var analyses = findLatestPrWithoutIssues(projectId, prNumber);
        analyses.ifPresent(value -> org.hibernate.Hibernate.initialize(value.getIssues()));
        return analyses;
    }

    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {
            "project",
            "project.workspace",
            "project.vcsBinding",
            "project.vcsBinding.vcsConnection",
            "project.aiBinding",
            "project.aiBinding.aiConnection"
    })
    @Query("SELECT a FROM CodeAnalysis a WHERE a.project.id = :projectId AND a.prNumber = :prNumber AND a.prVersion = (SELECT MAX(b.prVersion) FROM CodeAnalysis b WHERE b.project.id = :projectId AND b.prNumber = :prNumber)")
    Optional<CodeAnalysis> findLatestPrWithoutIssues(@Param("projectId") Long projectId, @Param("prNumber") Long prNumber);

    /**
     * Paginated search for analyses with optional filters.
     * Handles filtering at the database level for better performance.
     */
    @Query("SELECT ca FROM CodeAnalysis ca WHERE ca.project.id = :projectId " +
            "AND (:prNumber IS NULL OR ca.prNumber = :prNumber) " +
            "AND (:status IS NULL OR ca.status = :status)")
    Page<CodeAnalysis> searchAnalyses(
            @Param("projectId") Long projectId,
            @Param("prNumber") Long prNumber,
            @Param("status") AnalysisStatus status,
            Pageable pageable);

    /**
     * Find analysis by ID with issues eagerly loaded for quality gate evaluation.
     * Note: Quality gate conditions are fetched separately to avoid MultipleBagFetchException.
     */
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    default Optional<CodeAnalysis> findByIdWithIssues(Long id) {
        var analyses = findForQualityGateWithoutIssues(id);
        analyses.ifPresent(value -> org.hibernate.Hibernate.initialize(value.getIssues()));
        return analyses;
    }

    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {
            "project",
            "project.workspace"
    })
    @Query("SELECT ca FROM CodeAnalysis ca WHERE ca.id = :id")
    Optional<CodeAnalysis> findForQualityGateWithoutIssues(@Param("id") Long id);

    /**
     * Find the most recent ACCEPTED analysis for a project with the same diff fingerprint.
     * Used for content-based cache: reuse analysis when the same code changes appear in a different PR.
     */
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    default Optional<CodeAnalysis> findTopByProjectIdAndDiffFingerprint(Long projectId, String diffFingerprint) {
        var analyses = findTopWithoutIssuesByProjectIdAndDiffFingerprint(projectId, diffFingerprint);
        analyses.ifPresent(value -> org.hibernate.Hibernate.initialize(value.getIssues()));
        return analyses;
    }

    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {
            "project",
            "project.workspace",
            "project.vcsBinding",
            "project.vcsBinding.vcsConnection",
            "project.aiBinding"
    })
    @Query("SELECT ca FROM CodeAnalysis ca WHERE ca.id = " +
            "(SELECT ca2.id FROM CodeAnalysis ca2 WHERE ca2.project.id = :projectId " +
            "AND ca2.diffFingerprint = :diffFingerprint " +
            "AND ca2.status = org.rostilos.codecrow.core.model.codeanalysis.AnalysisStatus.ACCEPTED " +
            "ORDER BY ca2.createdAt DESC LIMIT 1)")
    Optional<CodeAnalysis> findTopWithoutIssuesByProjectIdAndDiffFingerprint(
            @Param("projectId") Long projectId,
            @Param("diffFingerprint") String diffFingerprint);

    /**
     * Find the most recent ACCEPTED analysis for a project + commit hash (any PR number).
     * Fallback cache for close/reopen scenarios where the same commit gets a new PR number.
     */
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    default Optional<CodeAnalysis> findTopByProjectIdAndCommitHash(Long projectId, String commitHash) {
        var analyses = findTopWithoutIssuesByProjectIdAndCommitHash(projectId, commitHash);
        analyses.ifPresent(value -> org.hibernate.Hibernate.initialize(value.getIssues()));
        return analyses;
    }

    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {
            "project",
            "project.workspace",
            "project.vcsBinding",
            "project.vcsBinding.vcsConnection",
            "project.aiBinding"
    })
    @Query("SELECT ca FROM CodeAnalysis ca WHERE ca.id = " +
            "(SELECT ca2.id FROM CodeAnalysis ca2 WHERE ca2.project.id = :projectId " +
            "AND ca2.commitHash = :commitHash " +
            "AND ca2.status = org.rostilos.codecrow.core.model.codeanalysis.AnalysisStatus.ACCEPTED " +
            "ORDER BY ca2.createdAt DESC LIMIT 1)")
    Optional<CodeAnalysis> findTopWithoutIssuesByProjectIdAndCommitHash(
            @Param("projectId") Long projectId,
            @Param("commitHash") String commitHash);

    /**
     * Find PR-review analyses for a commit, newest first.
     * Used by branch analysis as a local fallback when a merge/push webhook loses
     * the PR number but the source commit was already reviewed.
     */
    @Query("SELECT ca FROM CodeAnalysis ca WHERE ca.project.id = :projectId " +
            "AND ca.commitHash = :commitHash " +
            "AND ca.prNumber IS NOT NULL " +
            "AND ca.analysisType = org.rostilos.codecrow.core.model.codeanalysis.AnalysisType.PR_REVIEW " +
            "AND (:targetBranchName IS NULL OR ca.branchName = :targetBranchName) " +
            "ORDER BY ca.createdAt DESC")
    List<CodeAnalysis> findPrAnalysesByProjectIdAndCommitHash(
            @Param("projectId") Long projectId,
            @Param("commitHash") String commitHash,
            @Param("targetBranchName") String targetBranchName);

    /**
     * Find all analyses for a PR across all versions, ordered by version descending.
     * Used to provide LLM with full issue history including resolved issues.
     */
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    default List<CodeAnalysis> findAllByProjectIdAndPrNumberOrderByPrVersionDesc(Long projectId, Long prNumber) {
        var analyses = findHistoryWithoutIssues(projectId, prNumber);
        analyses.forEach(value -> org.hibernate.Hibernate.initialize(value.getIssues()));
        return analyses;
    }

    @Query("SELECT ca FROM CodeAnalysis ca WHERE ca.project.id = :projectId AND ca.prNumber = :prNumber ORDER BY ca.prVersion DESC")
    List<CodeAnalysis> findHistoryWithoutIssues(@Param("projectId") Long projectId, @Param("prNumber") Long prNumber);

    /**
     * Find the latest-version PR analyses associated with the same task key.
     * Used to provide a bounded cross-PR task history context for reopened tasks.
     */
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    default List<CodeAnalysis> findLatestPrAnalysesByProjectIdAndTaskId(Long projectId, String taskId, Long excludedPrNumber, Pageable pageable) {
        var analyses = findTaskHistoryWithoutIssues(projectId, taskId, excludedPrNumber, pageable);
        analyses.forEach(value -> org.hibernate.Hibernate.initialize(value.getIssues()));
        return analyses;
    }

    @Query("SELECT a FROM CodeAnalysis a WHERE a.project.id = :projectId " +
            "AND a.taskId = :taskId " +
            "AND a.prNumber IS NOT NULL " +
            "AND a.analysisType = org.rostilos.codecrow.core.model.codeanalysis.AnalysisType.PR_REVIEW " +
            "AND (:excludedPrNumber IS NULL OR a.prNumber <> :excludedPrNumber) " +
            "AND a.prVersion = (SELECT MAX(b.prVersion) FROM CodeAnalysis b " +
            "WHERE b.project.id = :projectId " +
            "AND b.prNumber = a.prNumber " +
            "AND b.taskId = :taskId " +
            "AND b.analysisType = org.rostilos.codecrow.core.model.codeanalysis.AnalysisType.PR_REVIEW) " +
            "ORDER BY a.createdAt DESC")
    List<CodeAnalysis> findTaskHistoryWithoutIssues(
            @Param("projectId") Long projectId,
            @Param("taskId") String taskId,
            @Param("excludedPrNumber") Long excludedPrNumber,
            Pageable pageable);

    /**
     * Check if a direct-push analysis already exists for a given commit.
     * Used for idempotency in the hybrid branch analysis flow.
     */
    @Query("SELECT ca FROM CodeAnalysis ca WHERE ca.id = " +
            "(SELECT candidate.id FROM CodeAnalysis candidate WHERE candidate.project.id = :projectId " +
            "AND candidate.commitHash = :commitHash AND candidate.analysisType = :analysisType " +
            "ORDER BY candidate.id DESC LIMIT 1)")
    Optional<CodeAnalysis> findByProjectIdAndCommitHashAndAnalysisType(
            @Param("projectId") Long projectId, @Param("commitHash") String commitHash,
            @Param("analysisType") AnalysisType analysisType);

    // ── Batch / optimized queries (no eager loading of issues) ─────────

    /**
     * Paginated analysis history — lightweight, no issues eager-loaded.
     * Useful for recent-analyses lists and trend calculations.
     */
    Page<CodeAnalysis> findByProjectIdOrderByCreatedAtDesc(Long projectId, Pageable pageable);

    /**
     * Paginated analysis history filtered by branch.
     */
    Page<CodeAnalysis> findByProjectIdAndBranchNameOrderByCreatedAtDesc(
            Long projectId, String branchName, Pageable pageable);

    interface AnalysisStatsRow {
        String getBranchName();
        String getSourceBranchName();
        OffsetDateTime getCreatedAt();
        OffsetDateTime getUpdatedAt();
        int getTotalIssues();
        AnalysisStatus getStatus();
    }

    String STATS_COLUMNS = "SELECT a.branchName AS branchName, a.sourceBranchName AS sourceBranchName, " +
            "a.createdAt AS createdAt, a.updatedAt AS updatedAt, a.totalIssues AS totalIssues, a.status AS status ";

    @Query(STATS_COLUMNS + "FROM CodeAnalysis a WHERE a.project.id = :projectId " +
            "AND (:branch IS NULL OR a.branchName = :branch) " +
            "AND a.status <> org.rostilos.codecrow.core.model.codeanalysis.AnalysisStatus.PARTIAL " +
            "ORDER BY a.createdAt DESC, a.id DESC")
    List<AnalysisStatsRow> findRecentReportStats(@Param("projectId") Long projectId,
                                                @Param("branch") String branch, Pageable pageable);

    @Query(STATS_COLUMNS + "FROM CodeAnalysis a WHERE a.project.id = :projectId " +
            "AND a.id IN (SELECT MAX(b.id) FROM CodeAnalysis b " +
            "WHERE b.project.id = :projectId " +
            "AND b.status <> org.rostilos.codecrow.core.model.codeanalysis.AnalysisStatus.PARTIAL GROUP BY b.branchName)")
    List<AnalysisStatsRow> findLatestAnalysisPerBranch(@Param("projectId") Long projectId);

    @Query(value = """
            SELECT AVG(CAST(total_issues AS double precision)) FILTER (WHERE row_num <= row_count / 2) AS "firstHalfAverage",
                   AVG(CAST(total_issues AS double precision)) FILTER (WHERE row_num > row_count / 2) AS "secondHalfAverage"
            FROM (
                SELECT total_issues, ROW_NUMBER() OVER (ORDER BY created_at, id) AS row_num,
                       COUNT(*) OVER () AS row_count
                FROM code_analysis
                WHERE project_id = :projectId AND created_at >= :cutoff AND status <> 'PARTIAL'
                  AND (CAST(:branch AS text) IS NULL OR target_branch_name = :branch)
            ) ordered
            """, nativeQuery = true)
    IssueTrendAverages findIssueTrendAverages(@Param("projectId") Long projectId,
                                             @Param("branch") String branch, @Param("cutoff") OffsetDateTime cutoff);

    interface IssueTrendAverages {
        Double getFirstHalfAverage();
        Double getSecondHalfAverage();
    }

    /**
     * Analyses within a timeframe — lightweight, for trend calculation.
     */
    @Query("SELECT ca FROM CodeAnalysis ca WHERE ca.project.id = :projectId " +
            "AND ca.createdAt >= :cutoff ORDER BY ca.createdAt ASC")
    List<CodeAnalysis> findByProjectIdAndCreatedAtAfter(
            @Param("projectId") Long projectId,
            @Param("cutoff") OffsetDateTime cutoff);

    /**
     * Analyses within a timeframe filtered by branch.
     */
    @Query("SELECT ca FROM CodeAnalysis ca WHERE ca.project.id = :projectId " +
            "AND ca.branchName = :branchName " +
            "AND ca.createdAt >= :cutoff ORDER BY ca.createdAt ASC")
    List<CodeAnalysis> findByProjectIdAndBranchNameAndCreatedAtAfter(
            @Param("projectId") Long projectId,
            @Param("branchName") String branchName,
            @Param("cutoff") OffsetDateTime cutoff);
}
