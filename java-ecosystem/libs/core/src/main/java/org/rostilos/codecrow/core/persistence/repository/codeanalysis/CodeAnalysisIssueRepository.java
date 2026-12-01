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

    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {
            "analysis",
            "analysis.project",
            "analysis.project.workspace"
    })
    @Query("SELECT cai FROM CodeAnalysisIssue cai WHERE cai.id = :id")
    java.util.Optional<CodeAnalysisIssue> findByIdWithAnalysis(@Param("id") Long id);

    /**
     * Find all issues for a specific file across ALL analyses on the given branch.
     * Used by the source code viewer to show every issue for a file, not just those
     * from one particular analysis.
     * Also used by BranchIssueMappingService to scope issue mapping to the correct branch.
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

    /**
     * Find all issues across all analyses for a specific PR.
     * Used by the PR-level source code viewer to show issue counts per file.
     */
    @Query("SELECT cai FROM CodeAnalysisIssue cai " +
            "WHERE cai.analysis.project.id = :projectId " +
            "AND cai.analysis.prNumber = :prNumber " +
            "ORDER BY cai.filePath ASC, cai.lineNumber ASC")
    List<CodeAnalysisIssue> findByProjectIdAndPrNumber(
            @Param("projectId") Long projectId,
            @Param("prNumber") Long prNumber);

    @Query("SELECT cai FROM CodeAnalysisIssue cai " +
            "WHERE cai.analysis.project.id = :projectId " +
            "AND cai.analysis.prNumber IN :prNumbers " +
            "ORDER BY cai.analysis.prNumber ASC, cai.filePath ASC, cai.lineNumber ASC")
    List<CodeAnalysisIssue> findByProjectIdAndPrNumberIn(
            @Param("projectId") Long projectId,
            @Param("prNumbers") java.util.Set<Long> prNumbers);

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
     * Find PR issues for branch merge mapping ordered by newest PR iteration first.
     * The caller filters resolved issues after loading so historical resolved rows
     * remain queryable for audit, but never get mapped as active branch issues.
     */
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    default List<CodeAnalysisIssue> findByProjectIdAndPrNumberAndFilePathNewestFirst(Long projectId, Long prNumber, String filePath) {
        var issues = findPrFileIssuesWithoutAnalysis(projectId, prNumber, filePath);
        initializeHistoryAnalyses(projectId, issues);
        return issues;
    }

    @Query("SELECT cai FROM CodeAnalysisIssue cai " +
            "WHERE cai.analysis.project.id = :projectId " +
            "AND cai.analysis.prNumber = :prNumber " +
            "AND cai.filePath = :filePath " +
            "ORDER BY cai.analysis.prVersion DESC, cai.lineNumber ASC, cai.analysis.createdAt DESC")
    List<CodeAnalysisIssue> findPrFileIssuesWithoutAnalysis(
            @Param("projectId") Long projectId,
            @Param("prNumber") Long prNumber,
            @Param("filePath") String filePath);

    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    default List<CodeAnalysisIssue> findByProjectIdAndPrNumberInAndFilePathNewestFirst(Long projectId, java.util.Set<Long> prNumbers, String filePath) {
        var issues = findMultiPrFileIssuesWithoutAnalysis(projectId, prNumbers, filePath);
        initializeHistoryAnalyses(projectId, issues);
        return issues;
    }

    @Query("SELECT cai FROM CodeAnalysisIssue cai " +
            "WHERE cai.analysis.project.id = :projectId " +
            "AND cai.analysis.prNumber IN :prNumbers " +
            "AND cai.filePath = :filePath " +
            "ORDER BY cai.analysis.prNumber ASC, cai.analysis.prVersion DESC, " +
            "cai.lineNumber ASC, cai.analysis.createdAt DESC")
    List<CodeAnalysisIssue> findMultiPrFileIssuesWithoutAnalysis(
            @Param("projectId") Long projectId,
            @Param("prNumbers") java.util.Set<Long> prNumbers,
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
