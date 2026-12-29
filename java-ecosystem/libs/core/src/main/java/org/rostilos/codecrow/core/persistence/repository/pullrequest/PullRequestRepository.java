package org.rostilos.codecrow.core.persistence.repository.pullrequest;

import org.rostilos.codecrow.core.model.pullrequest.PullRequest;
import org.rostilos.codecrow.core.dto.pullrequest.PullRequestDTO;
import org.rostilos.codecrow.core.model.pullrequest.PullRequestState;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface PullRequestRepository extends JpaRepository<PullRequest, Long> {
    List<PullRequest> findByProject_Id(Long workspaceId);
    String PR_FILTER = """
            WHERE pr.project.id = :projectId
              AND (:prId IS NULL OR pr.id = :prId)
              AND (:prNumber IS NULL OR pr.prNumber = :prNumber)
              AND (:search = ''
                   OR LOCATE(:search, CAST(pr.prNumber AS string)) > 0
                   OR LOCATE(:search, LOWER(pr.sourceBranchName)) > 0
                   OR LOCATE(:search, LOWER(pr.targetBranchName)) > 0
                   OR LOCATE(:search, LOWER(pr.commitHash)) > 0)
            """;

    @Query(value = """
            SELECT new org.rostilos.codecrow.core.dto.pullrequest.PullRequestDTO(
                pr.id, pr.prNumber, pr.commitHash, pr.targetBranchName, pr.sourceBranchName,
                a.analysisResult, a.highSeverityCount, a.mediumSeverityCount, a.lowSeverityCount,
                a.infoSeverityCount, a.totalIssues)
            FROM PullRequest pr LEFT JOIN CodeAnalysis a ON a.id = (
                SELECT latest.id FROM CodeAnalysis latest
                WHERE latest.project.id = pr.project.id AND latest.prNumber = pr.prNumber
                  AND latest.status <> org.rostilos.codecrow.core.model.codeanalysis.AnalysisStatus.PARTIAL
                  AND latest.prVersion IS NOT NULL
                ORDER BY latest.prVersion DESC, latest.id DESC LIMIT 1)
            """ + PR_FILTER + " ORDER BY pr.prNumber DESC NULLS LAST, pr.id DESC",
            countQuery = "SELECT COUNT(pr) FROM PullRequest pr " + PR_FILTER)
    Page<PullRequestDTO> searchProjectPullRequests(Long projectId, String search, Long prId, Long prNumber,
                                                  Pageable pageable);

    @Query(value = """
            SELECT COALESCE(pr.target_branch_name, 'unknown') AS "branchName",
                   CASE WHEN bool_or(latest.analysis_result = 'FAILED') THEN 'FAILED'
                        WHEN bool_and(latest.analysis_result = 'PASSED') THEN 'PASSED'
                        ELSE 'SKIPPED' END AS "analysisResult"
            FROM pull_request pr
            JOIN LATERAL (
                SELECT a.analysis_result
                FROM code_analysis a
                WHERE a.project_id = pr.project_id AND a.pr_number = pr.pr_number
                  AND a.status <> 'PARTIAL' AND a.pr_version IS NOT NULL
                ORDER BY a.pr_version DESC, a.id DESC
                LIMIT 1
            ) latest ON latest.analysis_result IS NOT NULL
            WHERE pr.project_id = :projectId
              AND COALESCE(pr.target_branch_name, 'unknown') IN (:branches)
            GROUP BY COALESCE(pr.target_branch_name, 'unknown')
            """, nativeQuery = true)
    List<BranchResult> findBranchResults(Long projectId, List<String> branches);

    interface BranchResult {
        String getBranchName();
        String getAnalysisResult();
    }

    Optional<PullRequest> findByPrNumberAndProject_id(Long prId, Long projectId);
    List<PullRequest> findByProject_IdAndPrNumberIn(Long projectId, List<Long> prNumbers);
    void deleteByProject_Id(Long projectId);
    List<PullRequest> findByProject_IdAndState(Long projectId, PullRequestState state);

    /**
     * Find all open (non-merged, non-declined) PRs targeting a specific branch.
     * Used by hybrid branch analysis to determine if unanalyzed commits
     * are already covered by an open PR's analysis.
     */
    @Query("SELECT pr FROM PullRequest pr WHERE pr.project.id = :projectId " +
           "AND pr.targetBranchName = :targetBranch AND pr.state = :state")
    List<PullRequest> findByProjectIdAndTargetBranchNameAndState(
            @Param("projectId") Long projectId,
            @Param("targetBranch") String targetBranch,
            @Param("state") PullRequestState state);

    /**
     * Find PRs targeting a specific branch in any of the given states.
     * Used by commit coverage checks to include both OPEN and MERGED PRs
     * when determining if commits are already covered by PR analyses.
     */
    @Query("SELECT pr FROM PullRequest pr WHERE pr.project.id = :projectId " +
           "AND pr.targetBranchName = :targetBranch AND pr.state IN :states")
    List<PullRequest> findByProjectIdAndTargetBranchNameAndStateIn(
            @Param("projectId") Long projectId,
            @Param("targetBranch") String targetBranch,
            @Param("states") List<PullRequestState> states);
}
