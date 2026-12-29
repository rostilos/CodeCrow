package org.rostilos.codecrow.core.persistence.repository.codeanalysis;

import org.rostilos.codecrow.core.model.codeanalysis.CodeAnalysisIssue;
import org.rostilos.codecrow.core.model.codeanalysis.IssueSeverity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface CodeAnalysisIssueRepository extends JpaRepository<CodeAnalysisIssue, Long> {

    private void initializeHistoryAnalyses(Long projectId, List<CodeAnalysisIssue> issues) {
        if (!issues.isEmpty()) {
            // Hydrate each parent once; joining it to every issue multiplies saved source in JDBC buffers.
            findHistoryAnalyses(projectId, issues.stream().map(issue -> issue.getAnalysis().getId()).distinct().toList());
        }
    }

    @Query("SELECT a FROM CodeAnalysis a " +
            "LEFT JOIN FETCH a.project p LEFT JOIN FETCH p.workspace " +
            "LEFT JOIN FETCH p.vcsBinding vcs LEFT JOIN FETCH vcs.vcsConnection " +
            "LEFT JOIN FETCH p.aiBinding ai LEFT JOIN FETCH ai.aiConnection " +
            "WHERE p.id = :projectId AND a.id IN :analysisIds")
    List<org.rostilos.codecrow.core.model.codeanalysis.CodeAnalysis> findHistoryAnalyses(
            @Param("projectId") Long projectId, @Param("analysisIds") List<Long> analysisIds);
    java.util.Optional<CodeAnalysisIssue> findByIdAndAnalysis_Project_Id(Long issueId, Long projectId);


    List<CodeAnalysisIssue> findByAnalysisIdOrderBySeverityDescLineNumberAsc(Long analysisId);

    List<CodeAnalysisIssue> findByAnalysisIdAndSeverityOrderByLineNumberAsc(Long analysisId, IssueSeverity severity);

    List<CodeAnalysisIssue> findByAnalysisIdAndResolvedOrderByLineNumberAsc(Long analysisId, boolean resolved);

    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    default List<CodeAnalysisIssue> findByProjectIdAndFilePath(Long projectId, String filePath) {
        var issues = findFileIssuesWithoutAnalysis(projectId, filePath);
        initializeHistoryAnalyses(projectId, issues);
        return issues;
    }

    @Query("SELECT cai FROM CodeAnalysisIssue cai WHERE cai.analysis.project.id = :projectId " +
            "AND cai.filePath = :filePath ORDER BY cai.analysis.createdAt DESC")
    List<CodeAnalysisIssue> findFileIssuesWithoutAnalysis(@Param("projectId") Long projectId,
                                                       @Param("filePath") String filePath);

    @Query("SELECT COUNT(cai) FROM CodeAnalysisIssue cai WHERE cai.analysis.project.id = :projectId " +
            "AND cai.severity = :severity AND cai.resolved = false " +
            "AND cai.analysis.status <> org.rostilos.codecrow.core.model.codeanalysis.AnalysisStatus.PARTIAL")
    long countByProjectIdAndSeverity(@Param("projectId") Long projectId,
                                     @Param("severity") IssueSeverity severity);

    @Query("SELECT cai.filePath, COUNT(cai) FROM CodeAnalysisIssue cai " +
            "WHERE cai.analysis.project.id = :projectId " +
            "AND cai.analysis.status <> org.rostilos.codecrow.core.model.codeanalysis.AnalysisStatus.PARTIAL " +
            "GROUP BY cai.filePath ORDER BY COUNT(cai) DESC, cai.filePath")
    List<Object[]> findMostProblematicFilesByProjectId(@Param("projectId") Long projectId, Pageable pageable);

    @Query("SELECT COUNT(DISTINCT cai.filePath) FROM CodeAnalysisIssue cai " +
            "WHERE cai.analysis.id = :analysisId AND cai.filePath IS NOT NULL")
    int countDistinctFilePathsByAnalysisId(@Param("analysisId") Long analysisId);

    void deleteByAnalysisId(Long analysisId);

    interface IssueRow {
        CodeAnalysisIssue getIssue();
        Long getAnalysisId();
        String getBranchName();
        Long getPrNumber();
        String getCommitHash();
    }

    String ISSUE_SELECT = """
            SELECT i AS issue, a.id AS analysisId, a.branchName AS branchName,
                   a.prNumber AS prNumber, a.commitHash AS commitHash
            FROM CodeAnalysisIssue i JOIN i.analysis a WHERE a.project.id = :projectId
            """;

    @Query(ISSUE_SELECT + " AND i.id = :id")
    java.util.Optional<IssueRow> findIssueRow(Long projectId, Long id);

    @Query(ISSUE_SELECT + """
              AND ((:pr IS NOT NULL AND a.prNumber = :pr AND a.prVersion = :version)
                OR (:pr IS NULL AND a.status <> org.rostilos.codecrow.core.model.codeanalysis.AnalysisStatus.PARTIAL
                    AND (:branch IS NULL OR a.branchName = :branch)))
              AND (:severity IS NULL OR i.severity = :severity)
              AND (:category IS NULL OR CAST(i.issueCategory AS String) = :category)
            ORDER BY a.createdAt DESC, a.id DESC, i.id
            """)
    List<IssueRow> findIssueRows(Long projectId, String branch, Long pr, int version,
                                IssueSeverity severity, String category);

    @Query("SELECT i FROM CodeAnalysisIssue i WHERE i.analysis.project.id = :projectId AND i.id IN :ids ORDER BY i.id")
    List<CodeAnalysisIssue> findForStatusUpdate(@Param("projectId") Long projectId, @Param("ids") List<Long> ids);

    @Query("""
            SELECT i.resolved, i.severity, i.issueCategory, COUNT(i)
            FROM CodeAnalysisIssue i WHERE i.analysis.project.id = :projectId AND i.analysis.id = :analysisId
            GROUP BY i.resolved, i.severity, i.issueCategory
            """)
    List<Object[]> countForAnalysis(@Param("projectId") Long projectId, @Param("analysisId") Long analysisId);

    /**
     * Find all issues for a specific file across ALL analyses on the given branch.
     * Used by the source code viewer to show every issue for a file, not just those
     * from one particular analysis.
     */
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    default List<CodeAnalysisIssue> findByProjectIdAndBranchNameAndFilePath(Long projectId, String branchName, String filePath) {
        var issues = findBranchFileIssuesWithoutAnalysis(projectId, branchName, filePath);
        initializeHistoryAnalyses(projectId, issues);
        return issues;
    }

    @Query("SELECT cai FROM CodeAnalysisIssue cai " +
            "WHERE cai.analysis.project.id = :projectId " +
            "AND cai.analysis.branchName = :branchName " +
            "AND cai.filePath = :filePath " +
            "ORDER BY cai.lineNumber ASC, cai.analysis.createdAt DESC")
    List<CodeAnalysisIssue> findBranchFileIssuesWithoutAnalysis(
            @Param("projectId") Long projectId,
            @Param("branchName") String branchName,
            @Param("filePath") String filePath);

    /**
     * Find all issues across ALL analyses on the given branch.
     * Used by the source code viewer to build accurate issue counts per file.
     */
    @Query("SELECT cai FROM CodeAnalysisIssue cai " +
            "WHERE cai.analysis.project.id = :projectId " +
            "AND cai.analysis.branchName = :branchName " +
            "ORDER BY cai.filePath ASC, cai.lineNumber ASC")
    List<CodeAnalysisIssue> findByProjectIdAndBranchName(
            @Param("projectId") Long projectId,
            @Param("branchName") String branchName);

    // ── PR-level issue queries (join through analysis.prNumber) ──────────────

    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    default List<CodeAnalysisIssue> findByProjectIdAndPrNumber(Long projectId, Long prNumber) {
        return findByProjectIdAndPrNumberIn(projectId, java.util.Set.of(prNumber));
    }

    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    default List<CodeAnalysisIssue> findByProjectIdAndPrNumberIn(Long projectId, java.util.Set<Long> prNumbers) {
        var issues = findPrIssuesWithoutAnalysis(projectId, prNumbers);
        initializeHistoryAnalyses(projectId, issues);
        return issues;
    }

    @Query("SELECT cai FROM CodeAnalysisIssue cai " +
            "WHERE cai.analysis.project.id = :projectId AND cai.analysis.prNumber IN :prNumbers " +
            "ORDER BY cai.analysis.id DESC, cai.id DESC")
    List<CodeAnalysisIssue> findPrIssuesWithoutAnalysis(
            @Param("projectId") Long projectId,
            @Param("prNumbers") java.util.Set<Long> prNumbers);

    @Query("SELECT i FROM CodeAnalysisIssue i JOIN i.analysis a " +
            "WHERE a.project.id = :projectId AND a.branchName = :branch AND a.commitHash = :commit " +
            "AND a.analysisType = org.rostilos.codecrow.core.model.codeanalysis.AnalysisType.BRANCH_ANALYSIS " +
            "AND a.status = org.rostilos.codecrow.core.model.codeanalysis.AnalysisStatus.ACCEPTED " +
            "AND i.resolved = false ORDER BY a.id DESC, i.id DESC")
    List<CodeAnalysisIssue> findDirectPushIssues(@Param("projectId") Long projectId,
            @Param("branch") String branch, @Param("commit") String commit);

    /**
     * Find all issues for a specific file across all analyses for a PR.
     * Used by the PR-level source code viewer to overlay inline issue annotations.
     */
    @Query("SELECT cai FROM CodeAnalysisIssue cai " +
            "WHERE cai.analysis.project.id = :projectId " +
            "AND cai.analysis.prNumber = :prNumber " +
            "AND cai.filePath = :filePath " +
            "ORDER BY cai.lineNumber ASC, cai.analysis.createdAt DESC")
    List<CodeAnalysisIssue> findByProjectIdAndPrNumberAndFilePath(
            @Param("projectId") Long projectId,
            @Param("prNumber") Long prNumber,
            @Param("filePath") String filePath);

    /**
     * Find issues for the <b>latest PR version only</b>.
     * Scopes to the analysis with MAX(prVersion) for this PR number.
     * Used by the PR source code viewer (file tree counts).
     */
    @Query("SELECT cai FROM CodeAnalysisIssue cai " +
            "WHERE cai.analysis.project.id = :projectId " +
            "AND cai.analysis.prNumber = :prNumber " +
            "AND cai.analysis.prVersion = (" +
            "  SELECT MAX(a.prVersion) FROM CodeAnalysis a " +
            "  WHERE a.project.id = :projectId AND a.prNumber = :prNumber" +
            ") " +
            "ORDER BY cai.filePath ASC, cai.lineNumber ASC")
    List<CodeAnalysisIssue> findByProjectIdAndPrNumberLatestVersion(
            @Param("projectId") Long projectId,
            @Param("prNumber") Long prNumber);

    /**
     * Find issues for a specific file in the <b>latest PR version only</b>.
     * Scopes to the analysis with MAX(prVersion) for this PR number.
     * Used by the PR source code viewer (inline issue annotations).
     */
    @Query("SELECT cai FROM CodeAnalysisIssue cai " +
            "WHERE cai.analysis.project.id = :projectId " +
            "AND cai.analysis.prNumber = :prNumber " +
            "AND cai.filePath = :filePath " +
            "AND cai.analysis.prVersion = (" +
            "  SELECT MAX(a.prVersion) FROM CodeAnalysis a " +
            "  WHERE a.project.id = :projectId AND a.prNumber = :prNumber" +
            ") " +
            "ORDER BY cai.lineNumber ASC")
    List<CodeAnalysisIssue> findByProjectIdAndPrNumberAndFilePathLatestVersion(
            @Param("projectId") Long projectId,
            @Param("prNumber") Long prNumber,
            @Param("filePath") String filePath);

    // ── Aggregate queries (for analytics — avoid loading full entity graphs) ──

    @Query("SELECT COUNT(cai) FROM CodeAnalysisIssue cai " +
            "WHERE cai.analysis.project.id = :projectId AND cai.resolved = true " +
            "AND cai.analysis.status <> org.rostilos.codecrow.core.model.codeanalysis.AnalysisStatus.PARTIAL")
    long countResolvedByProjectId(@Param("projectId") Long projectId);

    @Query("SELECT COUNT(cai) FROM CodeAnalysisIssue cai " +
            "WHERE cai.analysis.project.id = :projectId AND cai.resolved = false " +
            "AND cai.analysis.status <> org.rostilos.codecrow.core.model.codeanalysis.AnalysisStatus.PARTIAL")
    long countOpenByProjectId(@Param("projectId") Long projectId);

    /**
     * Open issue count grouped by issueCategory.
     * Returns rows of [IssueCategory, Long count].
     */
    @Query("SELECT cai.issueCategory, COUNT(cai) FROM CodeAnalysisIssue cai " +
            "WHERE cai.analysis.project.id = :projectId AND cai.resolved = false " +
            "AND cai.analysis.status <> org.rostilos.codecrow.core.model.codeanalysis.AnalysisStatus.PARTIAL " +
            "GROUP BY cai.issueCategory")
    List<Object[]> countOpenByProjectIdGroupedByCategory(@Param("projectId") Long projectId);

    /**
     * Highest severity per file path for a set of files.
     * Returns rows of [String filePath, IssueSeverity severity] — one per (file, severity) pair.
     * Caller groups by file and picks the highest severity.
     */
    @Query("SELECT DISTINCT cai.filePath, cai.severity FROM CodeAnalysisIssue cai " +
            "WHERE cai.analysis.project.id = :projectId AND cai.resolved = false " +
            "AND cai.analysis.status <> org.rostilos.codecrow.core.model.codeanalysis.AnalysisStatus.PARTIAL " +
            "AND cai.filePath IN :filePaths")
    List<Object[]> findSeveritiesByProjectIdAndFilePaths(
            @Param("projectId") Long projectId,
            @Param("filePaths") List<String> filePaths);
}
