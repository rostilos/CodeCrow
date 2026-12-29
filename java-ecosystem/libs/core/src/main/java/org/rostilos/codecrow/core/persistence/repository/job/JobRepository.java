package org.rostilos.codecrow.core.persistence.repository.job;

import jakarta.persistence.LockModeType;
import org.rostilos.codecrow.core.model.job.Job;
import org.rostilos.codecrow.core.model.job.JobStatus;
import org.rostilos.codecrow.core.model.job.JobType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

public interface JobRepository extends JpaRepository<Job, Long> {
    @Query("SELECT j FROM Job j JOIN FETCH j.project WHERE j.jobType = 'QA_DOC_COMMAND' "
            + "AND ((j.status IN ('PENDING','QUEUED') AND j.updatedAt < :queuedBefore) "
            + "OR (j.status = 'RUNNING' AND j.updatedAt < :abandonedBefore)) "
            + "ORDER BY j.updatedAt")
    List<Job> findRecoverableQaJobs(@Param("queuedBefore") OffsetDateTime queuedBefore,
            @Param("abandonedBefore") OffsetDateTime abandonedBefore, Pageable page);


    Optional<Job> findByExternalId(String externalId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT j FROM Job j WHERE j.id = :jobId")
    Optional<Job> findByIdForUpdate(@Param("jobId") Long jobId);

    @Query("SELECT j FROM Job j WHERE j.project.id = :projectId ORDER BY j.createdAt DESC")
    Page<Job> findByProjectId(@Param("projectId") Long projectId, Pageable pageable);

    @Query("SELECT j FROM Job j WHERE j.project.id = :projectId AND j.status <> :excludedStatus ORDER BY j.createdAt DESC")
    Page<Job> findByProjectIdAndStatusNot(
            @Param("projectId") Long projectId,
            @Param("excludedStatus") JobStatus excludedStatus,
            Pageable pageable
    );

    @Query("SELECT j FROM Job j WHERE j.project.id = :projectId AND j.jobType = :jobType AND j.status <> :excludedStatus ORDER BY j.createdAt DESC")
    Page<Job> findByProjectIdAndJobTypeAndStatusNot(
            @Param("projectId") Long projectId,
            @Param("jobType") JobType jobType,
            @Param("excludedStatus") JobStatus excludedStatus,
            Pageable pageable
    );

    @Query("SELECT j FROM Job j WHERE j.project.workspace.id = :workspaceId AND j.status <> :excludedStatus ORDER BY j.createdAt DESC")
    Page<Job> findByWorkspaceIdAndStatusNot(
            @Param("workspaceId") Long workspaceId,
            @Param("excludedStatus") JobStatus excludedStatus,
            Pageable pageable
    );

    @Query("SELECT j FROM Job j WHERE j.project.workspace.id = :workspaceId ORDER BY j.createdAt DESC")
    Page<Job> findByWorkspaceId(@Param("workspaceId") Long workspaceId, Pageable pageable);

    @Query("SELECT j FROM Job j WHERE j.project.id = :projectId AND j.status = :status ORDER BY j.createdAt DESC")
    Page<Job> findByProjectIdAndStatus(
            @Param("projectId") Long projectId,
            @Param("status") JobStatus status,
            Pageable pageable
    );

    @Query("SELECT j FROM Job j WHERE j.project.id = :projectId AND j.jobType = :jobType ORDER BY j.createdAt DESC")
    Page<Job> findByProjectIdAndJobType(
            @Param("projectId") Long projectId,
            @Param("jobType") JobType jobType,
            Pageable pageable
    );

    @Query("SELECT j FROM Job j WHERE j.project.id = :projectId AND j.status = :status AND j.jobType = :jobType ORDER BY j.createdAt DESC")
    Page<Job> findByProjectIdAndStatusAndJobType(
            @Param("projectId") Long projectId,
            @Param("status") JobStatus status,
            @Param("jobType") JobType jobType,
            Pageable pageable
    );

    @Query("SELECT j FROM Job j WHERE j.project.id = :projectId " +
            "AND j.status NOT IN (org.rostilos.codecrow.core.model.job.JobStatus.COMPLETED, " +
            "org.rostilos.codecrow.core.model.job.JobStatus.FAILED, " +
            "org.rostilos.codecrow.core.model.job.JobStatus.CANCELLED) " +
            "ORDER BY j.createdAt DESC")
    List<Job> findActiveJobsByProjectId(@Param("projectId") Long projectId);

    @Query("SELECT j FROM Job j WHERE j.project.id = :projectId " +
            "AND j.branchName = :branchName " +
            "AND j.status = org.rostilos.codecrow.core.model.job.JobStatus.RUNNING")
    List<Job> findRunningJobsForBranch(
            @Param("projectId") Long projectId,
            @Param("branchName") String branchName
    );

    @Query("SELECT j FROM Job j WHERE j.project.id = :projectId " +
            "AND j.prNumber = :prNumber " +
            "AND j.status = org.rostilos.codecrow.core.model.job.JobStatus.RUNNING")
    List<Job> findRunningJobsForPr(
            @Param("projectId") Long projectId,
            @Param("prNumber") Long prNumber
    );

    /**
     * PR jobs are persisted before their async handlers start, so PENDING and
     * RUNNING rows form a race-free completion barrier for branch reconciliation.
     */
    @Query("SELECT CASE WHEN COUNT(j) > 0 THEN true ELSE false END FROM Job j " +
            "WHERE j.project.id = :projectId AND j.branchName = :branchName " +
            "AND j.jobType = org.rostilos.codecrow.core.model.job.JobType.PR_ANALYSIS " +
            "AND j.status IN (org.rostilos.codecrow.core.model.job.JobStatus.PENDING, " +
            "org.rostilos.codecrow.core.model.job.JobStatus.QUEUED, " +
            "org.rostilos.codecrow.core.model.job.JobStatus.RUNNING, " +
            "org.rostilos.codecrow.core.model.job.JobStatus.WAITING)")
    boolean existsActivePrAnalysisJob(
            @Param("projectId") Long projectId,
            @Param("branchName") String branchName
    );

    /**
     * Snapshot variant used by a branch job. PR work accepted after the branch
     * job must not extend its barrier indefinitely.
     */
    @Query("SELECT CASE WHEN COUNT(j) > 0 THEN true ELSE false END FROM Job j " +
            "WHERE j.project.id = :projectId AND j.branchName = :branchName " +
            "AND j.jobType = org.rostilos.codecrow.core.model.job.JobType.PR_ANALYSIS " +
            "AND j.id < :beforeJobId " +
            "AND j.status IN (org.rostilos.codecrow.core.model.job.JobStatus.PENDING, " +
            "org.rostilos.codecrow.core.model.job.JobStatus.QUEUED, " +
            "org.rostilos.codecrow.core.model.job.JobStatus.RUNNING, " +
            "org.rostilos.codecrow.core.model.job.JobStatus.WAITING)")
    boolean existsActivePrAnalysisJobBefore(
            @Param("projectId") Long projectId,
            @Param("branchName") String branchName,
            @Param("beforeJobId") Long beforeJobId
    );

    /**
     * A PR accepted after a target-branch update must wait until that older
     * branch job has published its immutable repository-index generation.
     * Later branch jobs wait for the PR instead, so the persisted job id gives
     * both directions one deadlock-free ordering rule.
     */
    @Query("SELECT CASE WHEN COUNT(j) > 0 THEN true ELSE false END FROM Job j " +
            "WHERE j.project.id = :projectId AND j.branchName = :branchName " +
            "AND j.jobType = org.rostilos.codecrow.core.model.job.JobType.BRANCH_ANALYSIS " +
            "AND j.id < :beforeJobId " +
            "AND j.status IN (org.rostilos.codecrow.core.model.job.JobStatus.PENDING, " +
            "org.rostilos.codecrow.core.model.job.JobStatus.QUEUED, " +
            "org.rostilos.codecrow.core.model.job.JobStatus.RUNNING, " +
            "org.rostilos.codecrow.core.model.job.JobStatus.WAITING)")
    boolean existsActiveBranchAnalysisJobBefore(
            @Param("projectId") Long projectId,
            @Param("branchName") String branchName,
            @Param("beforeJobId") Long beforeJobId
    );

    /**
     * Return only the newest analysis attempt for a PR. An abandoned older
     * attempt must not poison branch reconciliation after a newer attempt has
     * already reached a terminal state.
     */
    Optional<Job> findFirstByProjectIdAndBranchNameAndJobTypeAndPrNumberOrderByIdDesc(
            Long projectId,
            String branchName,
            JobType jobType,
            Long prNumber
    );

    /**
     * Newest PR attempt from the branch job's intake snapshot.
     */
    Optional<Job> findFirstByProjectIdAndBranchNameAndJobTypeAndPrNumberAndIdLessThanOrderByIdDesc(
            Long projectId,
            String branchName,
            JobType jobType,
            Long prNumber,
            Long beforeJobId
    );

    /**
     * A later branch job owns the newest target-branch state. Completed/skipped
     * successors still supersede an older job; failed/cancelled successors do not.
     */
    @Query("SELECT CASE WHEN COUNT(j) > 0 THEN true ELSE false END FROM Job j " +
            "WHERE j.project.id = :projectId AND j.branchName = :branchName " +
            "AND j.jobType = org.rostilos.codecrow.core.model.job.JobType.BRANCH_ANALYSIS " +
            "AND j.id > :currentJobId " +
            "AND j.status NOT IN (org.rostilos.codecrow.core.model.job.JobStatus.FAILED, " +
            "org.rostilos.codecrow.core.model.job.JobStatus.CANCELLED)")
    boolean existsNewerBranchAnalysisJob(
            @Param("projectId") Long projectId,
            @Param("branchName") String branchName,
            @Param("currentJobId") Long currentJobId
    );

    @Query("SELECT j FROM Job j WHERE j.project.id = :projectId " +
            "AND j.branchName = :branchName " +
            "AND j.jobType = org.rostilos.codecrow.core.model.job.JobType.REPOSITORY_INDEX_BUILD " +
            "AND j.status IN (org.rostilos.codecrow.core.model.job.JobStatus.PENDING, " +
            "org.rostilos.codecrow.core.model.job.JobStatus.QUEUED, " +
            "org.rostilos.codecrow.core.model.job.JobStatus.RUNNING, " +
            "org.rostilos.codecrow.core.model.job.JobStatus.WAITING) " +
            "ORDER BY j.id DESC")
    List<Job> findActiveRepositoryIndexJobs(
            @Param("projectId") Long projectId,
            @Param("branchName") String branchName);

    /**
     * Fair, branch-serialized dispatch order. A retry diagnostic touches
     * updatedAt, naturally rotating that candidate behind untouched work.
     * A durable successor is not dispatchable while an older job still owns
     * the same project/branch lane.
     */
    @Query("SELECT j FROM Job j WHERE " +
            "j.jobType = org.rostilos.codecrow.core.model.job.JobType.REPOSITORY_INDEX_BUILD " +
            "AND (j.status = org.rostilos.codecrow.core.model.job.JobStatus.PENDING " +
            "OR (j.status = org.rostilos.codecrow.core.model.job.JobStatus.QUEUED " +
            "AND j.updatedAt < :queuedBefore)) " +
            "AND NOT EXISTS (SELECT older.id FROM Job older " +
            "WHERE older.project.id = j.project.id " +
            "AND older.branchName = j.branchName " +
            "AND older.jobType = " +
            "org.rostilos.codecrow.core.model.job.JobType.REPOSITORY_INDEX_BUILD " +
            "AND older.id < j.id " +
            "AND older.status IN (" +
            "org.rostilos.codecrow.core.model.job.JobStatus.PENDING, " +
            "org.rostilos.codecrow.core.model.job.JobStatus.QUEUED, " +
            "org.rostilos.codecrow.core.model.job.JobStatus.RUNNING, " +
            "org.rostilos.codecrow.core.model.job.JobStatus.WAITING)) " +
            "ORDER BY j.updatedAt ASC, j.id ASC")
    List<Job> findRepositoryIndexDispatchCandidates(
            @Param("queuedBefore") OffsetDateTime queuedBefore,
            Pageable pageable);

    /**
     * Coalesce an unclaimed successor without ever saving a stale Job entity.
     * The status predicate makes this update mutually exclusive with dispatch
     * claim: either the new revision becomes the claimed payload, or intake
     * observes the failed update and creates a separate durable successor.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE Job j SET j.commitHash = :revision, j.updatedAt = :updatedAt " +
            "WHERE j.id = :jobId " +
            "AND j.jobType = org.rostilos.codecrow.core.model.job.JobType.REPOSITORY_INDEX_BUILD " +
            "AND j.status = org.rostilos.codecrow.core.model.job.JobStatus.PENDING")
    int updatePendingRepositoryIndexRevision(
            @Param("jobId") Long jobId,
            @Param("revision") String revision,
            @Param("updatedAt") OffsetDateTime updatedAt);

    /** Promote an unclaimed automatic request to an operator-owned rebuild. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE Job j SET j.triggerSource = " +
            "org.rostilos.codecrow.core.model.job.JobTriggerSource.UI, " +
            "j.updatedAt = :updatedAt WHERE j.id = :jobId " +
            "AND j.jobType = org.rostilos.codecrow.core.model.job.JobType.REPOSITORY_INDEX_BUILD " +
            "AND j.status = org.rostilos.codecrow.core.model.job.JobStatus.PENDING")
    int promotePendingRepositoryIndexJobToOperator(
            @Param("jobId") Long jobId,
            @Param("updatedAt") OffsetDateTime updatedAt);

    /**
     * Report a provider lookup failure without saving the detached candidate.
     * A concurrent claim or terminal transition always retains its own state.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE Job j SET j.currentStep = " +
            "'Waiting for repository access; branch-head lookup will retry', " +
            "j.updatedAt = :attemptedAt WHERE j.id = :jobId " +
            "AND j.jobType = org.rostilos.codecrow.core.model.job.JobType.REPOSITORY_INDEX_BUILD " +
            "AND j.status = org.rostilos.codecrow.core.model.job.JobStatus.PENDING")
    int recordPendingRepositoryIndexAccessDeferral(
            @Param("jobId") Long jobId,
            @Param("attemptedAt") OffsetDateTime attemptedAt);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE Job j SET j.status = org.rostilos.codecrow.core.model.job.JobStatus.QUEUED, " +
            "j.commitHash = :resolvedRevision, " +
            "j.currentStep = 'Repository-index capacity acquired', " +
            "j.updatedAt = :claimedAt " +
            "WHERE j.id = :jobId " +
            "AND j.jobType = org.rostilos.codecrow.core.model.job.JobType.REPOSITORY_INDEX_BUILD " +
            "AND ((j.commitHash = :expectedRevision) " +
            "OR (j.commitHash IS NULL AND :expectedRevision IS NULL)) " +
            "AND (j.status = org.rostilos.codecrow.core.model.job.JobStatus.PENDING " +
            "OR (j.status = org.rostilos.codecrow.core.model.job.JobStatus.QUEUED " +
            "AND j.updatedAt < :queuedBefore))")
    int claimRepositoryIndexJob(
            @Param("jobId") Long jobId,
            @Param("expectedRevision") String expectedRevision,
            @Param("resolvedRevision") String resolvedRevision,
            @Param("queuedBefore") OffsetDateTime queuedBefore,
            @Param("claimedAt") OffsetDateTime claimedAt);

    @Query("SELECT j FROM Job j WHERE j.status = org.rostilos.codecrow.core.model.job.JobStatus.RUNNING " +
            "AND j.startedAt < :threshold")
    List<Job> findStuckJobs(@Param("threshold") OffsetDateTime threshold);

    @Query("SELECT j FROM Job j WHERE " +
            "j.triggerSource IN (org.rostilos.codecrow.core.model.job.JobTriggerSource.WEBHOOK, " +
            "org.rostilos.codecrow.core.model.job.JobTriggerSource.PIPELINE) " +
            "AND j.jobType IN (org.rostilos.codecrow.core.model.job.JobType.PR_ANALYSIS, " +
            "org.rostilos.codecrow.core.model.job.JobType.BRANCH_ANALYSIS) " +
            "AND j.status IN (org.rostilos.codecrow.core.model.job.JobStatus.PENDING, " +
            "org.rostilos.codecrow.core.model.job.JobStatus.QUEUED) " +
            "AND j.updatedAt < :threshold ORDER BY j.createdAt ASC")
    List<Job> findRecoverableWebhookJobs(
            @Param("threshold") OffsetDateTime threshold,
            Pageable pageable);

    // Failure only. Never add PR commands to the redispatch selector or claim.
    String ABANDONED_WEBHOOK = """
            j.updatedAt < :threshold AND (
                (j.triggerSource IN (org.rostilos.codecrow.core.model.job.JobTriggerSource.WEBHOOK,
                                     org.rostilos.codecrow.core.model.job.JobTriggerSource.PIPELINE)
                 AND j.jobType IN (org.rostilos.codecrow.core.model.job.JobType.PR_ANALYSIS,
                                   org.rostilos.codecrow.core.model.job.JobType.BRANCH_ANALYSIS)
                 AND j.status = org.rostilos.codecrow.core.model.job.JobStatus.RUNNING)
                OR (j.triggerSource = org.rostilos.codecrow.core.model.job.JobTriggerSource.WEBHOOK
                    AND j.jobType IN (org.rostilos.codecrow.core.model.job.JobType.ANALYZE_COMMAND,
                                      org.rostilos.codecrow.core.model.job.JobType.REVIEW_COMMAND)
                    AND j.status IN ('PENDING', 'QUEUED', 'RUNNING')
                    AND NOT EXISTS (SELECT l.id FROM AnalysisLock l
                        WHERE l.project.id = j.project.id AND l.prNumber = j.prNumber
                          AND l.analysisType = org.rostilos.codecrow.core.model.analysis.AnalysisLockType.PR_ANALYSIS
                          AND l.expiresAt >= CURRENT_TIMESTAMP))
            )
            """;

    @Query("SELECT j FROM Job j WHERE " + ABANDONED_WEBHOOK + " ORDER BY j.updatedAt")
    List<Job> findAbandonedWebhookJobs(
            @Param("threshold") OffsetDateTime threshold,
            Pageable pageable);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE Job j SET j.status = org.rostilos.codecrow.core.model.job.JobStatus.QUEUED, " +
            "j.updatedAt = :claimedAt WHERE j.id = :jobId " +
            "AND j.triggerSource IN (org.rostilos.codecrow.core.model.job.JobTriggerSource.WEBHOOK, " +
            "org.rostilos.codecrow.core.model.job.JobTriggerSource.PIPELINE) " +
            "AND j.jobType IN (org.rostilos.codecrow.core.model.job.JobType.PR_ANALYSIS, " +
            "org.rostilos.codecrow.core.model.job.JobType.BRANCH_ANALYSIS) " +
            "AND j.status IN (org.rostilos.codecrow.core.model.job.JobStatus.PENDING, " +
            "org.rostilos.codecrow.core.model.job.JobStatus.QUEUED) " +
            "AND j.updatedAt < :threshold")
    int claimRecoverableWebhookJob(
            @Param("jobId") Long jobId,
            @Param("threshold") OffsetDateTime threshold,
            @Param("claimedAt") OffsetDateTime claimedAt);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE Job j SET j.status = org.rostilos.codecrow.core.model.job.JobStatus.RUNNING, " +
            "j.startedAt = :startedAt, j.updatedAt = :startedAt WHERE j.id = :jobId " +
            "AND j.triggerSource = org.rostilos.codecrow.core.model.job.JobTriggerSource.PIPELINE " +
            "AND j.status IN (org.rostilos.codecrow.core.model.job.JobStatus.PENDING, " +
            "org.rostilos.codecrow.core.model.job.JobStatus.QUEUED)")
    int claimPipelineJobForExecution(@Param("jobId") Long jobId,
                                    @Param("startedAt") OffsetDateTime startedAt);

    @Modifying
    @Query("UPDATE Job j SET j.updatedAt = :activityAt WHERE j.id = :jobId")
    int touchJob(@Param("jobId") Long jobId, @Param("activityAt") OffsetDateTime activityAt);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE Job j SET j.status = org.rostilos.codecrow.core.model.job.JobStatus.FAILED, " +
            "j.completedAt = :failedAt, j.updatedAt = :failedAt, j.errorMessage = :reason " +
            "WHERE j.id = :jobId AND " + ABANDONED_WEBHOOK)
    int failAbandonedWebhookJob(
            @Param("jobId") Long jobId,
            @Param("threshold") OffsetDateTime threshold,
            @Param("failedAt") OffsetDateTime failedAt,
            @Param("reason") String reason);

    @Query("SELECT COUNT(j) FROM Job j WHERE j.project.id = :projectId " +
            "AND j.status NOT IN (org.rostilos.codecrow.core.model.job.JobStatus.COMPLETED, " +
            "org.rostilos.codecrow.core.model.job.JobStatus.FAILED, " +
            "org.rostilos.codecrow.core.model.job.JobStatus.CANCELLED)")
    long countActiveJobsByProjectId(@Param("projectId") Long projectId);

    @Query("SELECT j FROM Job j WHERE j.codeAnalysis.id = :analysisId")
    Optional<Job> findByCodeAnalysisId(@Param("analysisId") Long analysisId);

    @Query("SELECT j FROM Job j WHERE j.project.id = :projectId AND j.prNumber = :prNumber " +
            "ORDER BY j.createdAt DESC")
    List<Job> findLatestJobsForPr(
            @Param("projectId") Long projectId,
            @Param("prNumber") Long prNumber,
            Pageable pageable
    );

    @Query("DELETE FROM Job j WHERE j.status IN (org.rostilos.codecrow.core.model.job.JobStatus.COMPLETED, " +
            "org.rostilos.codecrow.core.model.job.JobStatus.FAILED, " +
            "org.rostilos.codecrow.core.model.job.JobStatus.CANCELLED) " +
            "AND j.completedAt < :threshold")
    void deleteOldCompletedJobs(@Param("threshold") OffsetDateTime threshold);

    @Query("SELECT j FROM Job j WHERE j.project.id = :projectId " +
            "AND j.createdAt >= :startDate AND j.createdAt <= :endDate " +
            "ORDER BY j.createdAt DESC")
    Page<Job> findByProjectIdAndDateRange(
            @Param("projectId") Long projectId,
            @Param("startDate") OffsetDateTime startDate,
            @Param("endDate") OffsetDateTime endDate,
            Pageable pageable
    );

    @Modifying
    @Query("DELETE FROM Job j WHERE j.project.id = :projectId")
    void deleteByProjectId(@Param("projectId") Long projectId);

    @Modifying
    @Query("DELETE FROM Job j WHERE j.id = :jobId")
    void deleteJobById(@Param("jobId") Long jobId);
}
