package org.rostilos.codecrow.core.persistence.repository.branch;

import org.rostilos.codecrow.core.model.branch.Branch;
import org.rostilos.codecrow.core.model.branch.BranchHealthStatus;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.List;

@Repository
public interface BranchRepository extends JpaRepository<Branch, Long> {

    Optional<Branch> findByProjectIdAndBranchName(Long projectId, String branchName);

    Optional<Branch> findByProjectIdAndCommitHash(Long projectId, String commitHash);

    List<Branch> findByProjectId(Long projectId);

    @Query("SELECT b.branchName FROM Branch b WHERE b.project.id = :projectId AND (b.totalIssues > 0 OR b.issues IS NOT EMPTY)")
    List<String> findAnalyzedBranchNames(Long projectId);

    @Query(value = """
            SELECT name FROM (
                SELECT branch_name AS name FROM branch WHERE project_id = :projectId
                UNION
                SELECT COALESCE(target_branch_name, 'unknown') AS name
                FROM pull_request WHERE project_id = :projectId
            ) branches
            WHERE strpos(lower(name), :search) > 0 OR :search = ''
            ORDER BY CASE WHEN name = :defaultBranch THEN 0 ELSE 1 END, name
            """, nativeQuery = true)
    Slice<String> searchProjectBranchNames(Long projectId, String search, String defaultBranch, Pageable pageable);

    Optional<Branch> findFirstByProjectIdOrderByIdAsc(Long projectId);

    void deleteByProjectId(Long projectId);

    @Query("SELECT b FROM Branch b LEFT JOIN FETCH b.issues WHERE b.id = :id")
    Optional<Branch> findByIdWithIssues(@Param("id") Long id);

    /**
     * Find branches by health status for inspection.
     * Eagerly fetches the project for callers that display its identity.
     */
    @Query("SELECT b FROM Branch b JOIN FETCH b.project WHERE b.healthStatus = :status")
    List<Branch> findByHealthStatusWithProject(@Param("status") BranchHealthStatus status);

}
