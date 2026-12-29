package org.rostilos.codecrow.core.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.rostilos.codecrow.core.model.codeanalysis.CodeAnalysis;
import org.rostilos.codecrow.core.model.job.*;
import org.rostilos.codecrow.core.model.project.Project;
import org.rostilos.codecrow.core.model.user.User;
import org.rostilos.codecrow.core.persistence.repository.job.JobLogRepository;
import org.rostilos.codecrow.core.persistence.repository.job.JobRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Service for managing background jobs and their logs.
 * Provides functionality for creating, tracking, and logging jobs.
 */
@Service
public class JobService {

    private static final Logger log = LoggerFactory.getLogger(JobService.class);
    private static final String WEBHOOK_DISPATCH_STEP = "webhook_dispatch";

    private final JobRepository jobRepository;
    private final JobLogRepository jobLogRepository;
    private final ObjectMapper objectMapper;

    /**
     * Map of job external ID to list of SSE subscribers for real-time log streaming.
     */
    private final ConcurrentHashMap<String, List<Consumer<JobLog>>> sseSubscribers = new ConcurrentHashMap<>();

    public JobService(
            JobRepository jobRepository,
            JobLogRepository jobLogRepository,
            ObjectMapper objectMapper
    ) {
        this.jobRepository = jobRepository;
        this.jobLogRepository = jobLogRepository;
        this.objectMapper = objectMapper;
    }

    // ==================== Job Creation ====================

    /**
     * Create a new job for PR analysis.
     */
    @Transactional
    public Job createPrAnalysisJob(
            Project project,
            Long prNumber,
            String sourceBranch,
            String targetBranch,
            String commitHash,
            JobTriggerSource triggerSource,
            User triggeredBy
    ) {
        Job job = new Job();
        job.setProject(project);
        job.setJobType(JobType.PR_ANALYSIS);
        job.setTriggerSource(triggerSource);
        job.setTriggeredBy(triggeredBy);
        job.setPrNumber(prNumber);
        job.setBranchName(targetBranch);
        job.setCommitHash(commitHash);
        job.setTitle(String.format("PR #%d Analysis: %s → %s", prNumber, sourceBranch, targetBranch));
        job.setStatus(JobStatus.PENDING);

        job = jobRepository.save(job);
        addLog(job, JobLogLevel.INFO, "init", "Job created for PR #" + prNumber);

        return job;
    }

    /**
     * Create a new job for branch analysis (push event).
     */
    @Transactional
    public Job createBranchAnalysisJob(
            Project project,
            String branchName,
            String commitHash,
            JobTriggerSource triggerSource,
            User triggeredBy
    ) {
        return createBranchAnalysisJob(
                project, branchName, commitHash, triggerSource, triggeredBy, null);
    }

    @Transactional
    public Job createBranchAnalysisJob(
            Project project,
            String branchName,
            String commitHash,
            JobTriggerSource triggerSource,
            User triggeredBy,
            Long sourcePrNumber
    ) {
        Job job = new Job();
        job.setProject(project);
        job.setJobType(JobType.BRANCH_ANALYSIS);
        job.setTriggerSource(triggerSource);
        job.setTriggeredBy(triggeredBy);
        job.setBranchName(branchName);
        job.setPrNumber(sourcePrNumber);
        job.setCommitHash(commitHash);
        job.setTitle(String.format("Branch Analysis: %s", branchName));
        job.setStatus(JobStatus.PENDING);

        job = jobRepository.save(job);
        addLog(job, JobLogLevel.INFO, "init", "Job created for branch: " + branchName);

        return job;
    }

    /**
     * Persist the executable webhook work before handing it to an async worker.
     * A process restart can then replay the same normalized payload.
     */
    @Transactional
    public Job queueWebhookJob(Job job, String webhookPayload) {
        Job persisted = jobRepository.findByIdForUpdate(job.getId()).orElseThrow(
                () -> new IllegalArgumentException("Job not found: " + job.getId()));
        if (persisted.runsPrAnalysisCommand() && persisted.getStatus() != JobStatus.PENDING) return persisted;
        persisted.setStatus(JobStatus.QUEUED);
        persisted.setCurrentStep("Waiting for pipeline worker");
        persisted = jobRepository.save(persisted);
        addLog(persisted, JobLogLevel.INFO, "queued",
                "Analysis work persisted and queued for pipeline processing");
        addLog(persisted, JobLogLevel.DEBUG, WEBHOOK_DISPATCH_STEP,
                "Durable analysis dispatch payload",
                Map.of("payload", webhookPayload));
        return persisted;
    }

    @Transactional
    public boolean claimPipelineJobForExecution(Long jobId) {
        if (jobRepository.claimPipelineJobForExecution(jobId, OffsetDateTime.now()) != 1) {
            return false;
        }
        jobRepository.findById(jobId).ifPresent(job ->
                addLog(job, JobLogLevel.INFO, "start", "Pipeline worker claimed persisted work"));
        return true;
    }

    public Optional<String> findWebhookDispatchPayload(Long jobId) {
        List<JobLog> entries =
                jobLogRepository.findByJobIdAndStep(jobId, WEBHOOK_DISPATCH_STEP);
        if (entries.isEmpty()) {
            return Optional.empty();
        }
        String metadata = entries.get(entries.size() - 1).getMetadata();
        if (metadata == null || metadata.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(
                    objectMapper.readTree(metadata).path("payload").textValue());
        } catch (JsonProcessingException malformedMetadata) {
            log.warn("Could not read durable webhook payload for job {}: {}",
                    jobId, malformedMetadata.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Create a new job for branch reconciliation (full reconcile triggered from UI).
     */
    @Transactional
    public Job createBranchReconciliationJob(
            Project project,
            String branchName,
            JobTriggerSource triggerSource,
            User triggeredBy
    ) {
        Job job = new Job();
        job.setProject(project);
        job.setJobType(JobType.BRANCH_RECONCILIATION);
        job.setTriggerSource(triggerSource);
        job.setTriggeredBy(triggeredBy);
        job.setBranchName(branchName);
        job.setTitle(String.format("Branch Reconciliation: %s", branchName));
        job.setStatus(JobStatus.PENDING);

        job = jobRepository.save(job);
        addLog(job, JobLogLevel.INFO, "init", "Reconciliation job created for branch: " + branchName);

        return job;
    }

    /** Create a durable repository-index job bound to the branch revision it builds. */
    @Transactional
    public Job createRepositoryIndexBuildJob(
            Project project,
            JobTriggerSource triggerSource,
            User triggeredBy,
            String branchName,
            String revision
    ) {
        return createRepositoryIndexBuildJob(
                project,
                triggerSource,
                triggeredBy,
                branchName,
                revision,
                defaultRepositoryIndexReason(triggerSource));
    }

    /**
     * Create accepted repository-index work with an operator-visible reason.
     * The database row is the backlog, so PENDING is a real waiting state and
     * must be understandable before executor capacity becomes available.
     */
    @Transactional
    public Job createRepositoryIndexBuildJob(
            Project project,
            JobTriggerSource triggerSource,
            User triggeredBy,
            String branchName,
            String revision,
            String reason
    ) {
        Job job = new Job();
        job.setProject(project);
        job.setJobType(JobType.REPOSITORY_INDEX_BUILD);
        job.setTriggerSource(triggerSource);
        job.setTriggeredBy(triggeredBy);
        job.setBranchName(branchName);
        job.setCommitHash(revision);
        String operation = "Repository Index Build";
        job.setTitle(branchName == null || branchName.isBlank()
                ? operation
                : operation + ": " + branchName);
        job.setStatus(JobStatus.PENDING);
        job.setCurrentStep("Waiting for repository-index capacity");

        job = jobRepository.save(job);
        addLog(job, JobLogLevel.INFO, "init",
                branchName == null || branchName.isBlank()
                        ? "Repository index build job created"
                        : "Repository index build job created for branch: " + branchName);
        addLog(job, JobLogLevel.INFO, "queued",
                "Repository-index work persisted and waiting for capacity; reason: "
                        + normalizeRepositoryIndexReason(reason, triggerSource));

        return job;
    }

    private static String defaultRepositoryIndexReason(
            JobTriggerSource triggerSource) {
        if (triggerSource == JobTriggerSource.UI) {
            return "operator requested a full rebuild";
        }
        if (triggerSource == JobTriggerSource.WEBHOOK) {
            return "a branch revision event requested an index refresh";
        }
        return "scheduled repository-state reconciliation requested a build";
    }

    private static String normalizeRepositoryIndexReason(
            String reason,
            JobTriggerSource triggerSource) {
        return reason == null || reason.isBlank()
                ? defaultRepositoryIndexReason(triggerSource)
                : reason.trim();
    }

    /**
     * Create a generic job for comment events that are not CodeCrow commands.
     * These are typically ignored (e.g., CodeCrow's own comments).
     */
    @Transactional
    public Job createIgnoredCommentJob(
            Project project,
            Long prNumber,
            String eventType,
            JobTriggerSource triggerSource
    ) {
        Job job = new Job();
        job.setProject(project);
        job.setJobType(JobType.IGNORED_COMMENT);
        job.setTriggerSource(triggerSource);
        job.setPrNumber(prNumber);
        
        if (prNumber != null) {
            job.setTitle(String.format("PR #%d: Comment (ignored)", prNumber));
        } else {
            job.setTitle("Comment webhook: " + eventType);
        }
        job.setStatus(JobStatus.PENDING);

        job = jobRepository.save(job);
        addLog(job, JobLogLevel.INFO, "init", "Comment event job created (will be ignored if not a CodeCrow command)");

        return job;
    }

    /**
     * Create a new job for a comment command (summarize, ask, analyze, review).
     */
    @Transactional
    public Job createCommandJob(
            Project project,
            JobType commandJobType,
            Long prNumber,
            String commitHash,
            JobTriggerSource triggerSource
    ) {
        if (!isCommandJobType(commandJobType)) {
            throw new IllegalArgumentException("Invalid command job type: " + commandJobType);
        }
        
        Job job = new Job();
        job.setProject(project);
        job.setJobType(commandJobType);
        job.setTriggerSource(triggerSource);
        job.setPrNumber(prNumber);
        job.setCommitHash(commitHash);
        job.setTitle(getCommandJobTitle(commandJobType, prNumber));
        job.setStatus(JobStatus.PENDING);

        job = jobRepository.save(job);
        addLog(job, JobLogLevel.INFO, "init", String.format("Command job created: %s for PR #%d", commandJobType.name(), prNumber));

        return job;
    }
    
    /**
     * Check if a job type is a command job type.
     */
    private boolean isCommandJobType(JobType type) {
        return type == JobType.SUMMARIZE_COMMAND 
            || type == JobType.ASK_COMMAND 
            || type == JobType.ANALYZE_COMMAND
            || type == JobType.REVIEW_COMMAND
            || type == JobType.QA_DOC_COMMAND;
    }
    
    /**
     * Get the title for a command job.
     */
    private String getCommandJobTitle(JobType type, Long prNumber) {
        return switch (type) {
            case SUMMARIZE_COMMAND -> String.format("PR #%d: Summarize Command", prNumber);
            case ASK_COMMAND -> String.format("PR #%d: Ask Command", prNumber);
            case ANALYZE_COMMAND -> String.format("PR #%d: Analyze Command", prNumber);
            case REVIEW_COMMAND -> String.format("PR #%d: Review Command", prNumber);
            case QA_DOC_COMMAND -> String.format("PR #%d: QA Auto-Doc Command", prNumber);
            default -> String.format("PR #%d: Command", prNumber);
        };
    }

    // ==================== Job Lifecycle ====================

    @Transactional
    public boolean claimQaJobForExecution(Job receipt) {
        return receipt.getJobType() == JobType.QA_DOC_COMMAND && claimWebhookJobForExecution(receipt);
    }

    @Transactional
    public boolean claimWebhookJobForExecution(Job receipt) {
        Job job = jobRepository.findByIdForUpdate(receipt.getId()).orElse(null);
        if (job == null || job.getJobType() != receipt.getJobType()
                || (job.getStatus() != JobStatus.PENDING && job.getStatus() != JobStatus.QUEUED)) return false;
        job.start();
        // PostgreSQL stores microseconds; the receipt must compare exactly after a reload.
        job.setStartedAt(OffsetDateTime.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS));
        jobRepository.save(job);
        addLog(job, JobLogLevel.INFO, job.getJobType() == JobType.QA_DOC_COMMAND ? "qa_attempt" : "start",
                "Webhook worker claimed persisted work");
        receipt.setStartedAt(job.getStartedAt()); receipt.setStatus(JobStatus.RUNNING);
        return true;
    }

    private boolean needsCommandReceipt(Job job) {
        return job != null && (job.getJobType() == JobType.QA_DOC_COMMAND || job.runsPrAnalysisCommand());
    }

    private boolean ownsCommandExecution(Job receipt, Job current) {
        if (current == null) return false;
        if (receipt.getStartedAt() == null) {
            return current.getStatus() == JobStatus.PENDING || current.getStatus() == JobStatus.QUEUED;
        }
        return current.getStatus() == JobStatus.RUNNING && current.getStartedAt() != null
                && receipt.getStartedAt().toInstant().equals(current.getStartedAt().toInstant());
    }

    /**
     * Start a job (transition from PENDING to RUNNING).
     */
    @Transactional
    public Job startJob(Job job) {
        // Re-fetch the job in case it was passed from a different transaction context
        job = jobRepository.findById(job.getId()).orElse(job);
        job.start();
        job = jobRepository.save(job);
        addLog(job, JobLogLevel.INFO, "start", "Job started");
        return job;
    }

    /**
     * Start a job by external ID.
     */
    @Transactional
    public Job startJob(String externalId) {
        Job job = findByExternalIdOrThrow(externalId);
        return startJob(job);
    }

    /**
     * Complete a job successfully.
     */
    @Transactional
    public Job completeJob(Job job) {
        if (needsCommandReceipt(job)) {
            Job current = jobRepository.findByIdForUpdate(job.getId()).orElse(null);
            if (!ownsCommandExecution(job, current)) return current == null ? job : current;
            job = current;
        }

        // Re-fetch the job in case it was passed from a different transaction context
        job = jobRepository.findById(job.getId()).orElse(job);
        job.complete();
        job = jobRepository.save(job);
        addLog(job, JobLogLevel.INFO, "complete", "Job completed successfully");
        notifyJobComplete(job);
        return job;
    }

    /**
     * Record and announce a successful terminal transition performed by an
     * atomic repository CAS. This never changes job status, so a stale caller
     * cannot overwrite a recovery outcome. Repeated calls reuse the durable
     * terminal log and still release local streaming subscribers.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public void recordExternallyCompletedJob(
            Job job,
            String step,
            String message) {
        if (job == null || job.getId() == null) {
            return;
        }
        Job persisted = jobRepository.findByIdForUpdate(job.getId()).orElse(null);
        if (persisted == null || persisted.getStatus() != JobStatus.COMPLETED) {
            log.info("Ignoring terminal success notification for non-completed job {}",
                    job.getId());
            return;
        }
        if (!jobLogRepository.existsByJobIdAndStep(persisted.getId(), step)) {
            addLog(persisted, JobLogLevel.INFO, step, message);
        }
        notifyJobComplete(persisted);
    }

    /** Record a failure already committed by an atomic recovery CAS. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public void recordExternallyFailedJob(
            Job job,
            String step,
            String message) {
        if (job == null || job.getId() == null) {
            return;
        }
        Job persisted = jobRepository.findByIdForUpdate(job.getId()).orElse(null);
        if (persisted == null || persisted.getStatus() != JobStatus.FAILED) {
            log.info("Ignoring terminal failure notification for non-failed job {}",
                    job.getId());
            return;
        }
        if (!jobLogRepository.existsByJobIdAndStep(persisted.getId(), step)) {
            addLog(persisted, JobLogLevel.ERROR, step, message);
        }
        notifyJobComplete(persisted);
    }

    /**
     * Complete a job and link it to a code analysis.
     */
    @Transactional
    public Job completeJob(Job job, CodeAnalysis codeAnalysis) {
        job.setCodeAnalysis(codeAnalysis);
        job.complete();
        job = jobRepository.save(job);
        addLog(job, JobLogLevel.INFO, "complete",
                String.format("Job completed. Analysis ID: %d, Issues found: %d",
                        codeAnalysis.getId(), codeAnalysis.getTotalIssues()));
        notifyJobComplete(job);
        return job;
    }

    /**
     * Fail a job with an error message.
     * Uses REQUIRES_NEW to ensure this runs in its own transaction,
     * allowing it to work even if the calling transaction has failed.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public Job failJob(Job job, String errorMessage) {
        if (needsCommandReceipt(job)) {
            Job current = jobRepository.findByIdForUpdate(job.getId()).orElse(null);
            if (!ownsCommandExecution(job, current)) return current == null ? job : current;
            job = current;
        }

        log.info("failJob called for job {} (id={}), error: {}", 
                job != null ? job.getExternalId() : "null", 
                job != null ? job.getId() : "null", 
                errorMessage);
        
        if (job == null || job.getId() == null) {
            log.error("Cannot fail job - job or job ID is null");
            return job;
        }
        
        // Re-fetch the job to ensure we have a fresh entity in this new transaction
        job = jobRepository.findById(job.getId()).orElse(job);
        log.info("Re-fetched job {}, current status: {}", job.getExternalId(), job.getStatus());
        
        job.fail(errorMessage);
        log.info("Job {} status set to FAILED", job.getExternalId());
        
        job = jobRepository.save(job);
        log.info("Job {} saved with status: {}", job.getExternalId(), job.getStatus());
        
        addLogInNewTransaction(job, JobLogLevel.ERROR, "error", "Job failed: " + errorMessage);
        notifyJobComplete(job);
        return job;
    }

    /**
     * Cancel a job.
     */
    @Transactional
    public Job cancelJob(Job job) {
        // Re-fetch the job in case it was passed from a different transaction context
        job = jobRepository.findById(job.getId()).orElse(job);
        job.cancel();
        job = jobRepository.save(job);
        addLog(job, JobLogLevel.WARN, "cancel", "Job cancelled");
        notifyJobComplete(job);
        return job;
    }

    /**
     * Skip a job (e.g., due to branch pattern settings).
     */
    @Transactional
    public Job skipJob(Job job, String reason) {
        if (needsCommandReceipt(job)) {
            Job current = jobRepository.findByIdForUpdate(job.getId()).orElse(null);
            if (!ownsCommandExecution(job, current)) return current == null ? job : current;
            job = current;
        }

        // Re-fetch the job in case it was passed from a different transaction context
        job = jobRepository.findById(job.getId()).orElse(job);
        job.skip(reason);
        job = jobRepository.save(job);
        addLog(job, JobLogLevel.INFO, "skipped", reason);
        notifyJobComplete(job);
        return job;
    }

    /**
     * Delete an ignored job without saving to DB history.
     * Used for jobs that were created but then determined to be unnecessary
     * (e.g., branch not matching pattern, PR analysis disabled).
     * This prevents DB clutter from ignored webhooks.
     * Uses REQUIRES_NEW to ensure this runs in its own transaction,
     * allowing it to work even if the calling transaction has issues.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public void deleteIgnoredJob(Job job, String reason) {
        log.info("Deleting ignored job {} ({}): {}", job.getExternalId(), job.getJobType(), reason);
        Long jobId = job.getId();
        if (jobId == null) {
            log.warn("Cannot delete ignored job - job ID is null");
            return;
        }
        
        try {
            // Use direct JPQL queries to avoid JPA entity lifecycle issues
            // Delete logs first (foreign key constraint)
            jobLogRepository.deleteByJobId(jobId);
            log.info("Deleted job logs for ignored job {}", job.getExternalId());
            
            // Delete the job using direct JPQL query (bypasses entity state tracking)
            log.info("About to delete job entity {} (id={})", job.getExternalId(), jobId);
            jobRepository.deleteJobById(jobId);
            log.info("Successfully deleted ignored job {} from database", job.getExternalId());
        } catch (Exception e) {
            log.error("Failed to delete ignored job {}: {} - {}", job.getExternalId(), e.getClass().getSimpleName(), e.getMessage(), e);
            throw e;
        }
    }

    /**
     * Update job progress.
     */
    @Transactional
    public Job updateProgress(Job job, int progress, String currentStep) {
        job.setProgress(progress);
        job.setCurrentStep(currentStep);
        job = jobRepository.save(job);
        addLog(job, JobLogLevel.INFO, currentStep,
                String.format("Progress: %d%% - %s", progress, currentStep));
        return job;
    }

    // ==================== Logging ====================

    /**
     * Add a log entry to a job.
     * Uses REQUIRES_NEW to commit immediately and not hold the parent transaction open.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW, timeout = 10)
    public JobLog addLog(Job job, JobLogLevel level, String step, String message) {
        JobLog logEntry = new JobLog();
        logEntry.setJob(job);
        logEntry.setLevel(level);
        logEntry.setStep(step);
        logEntry.setMessage(message);
        logEntry.setSequenceNumber(jobLogRepository.getNextSequenceNumber(job.getId()));

        logEntry = jobLogRepository.save(logEntry);
        touchJobActivity(job);

        // Notify SSE subscribers
        notifySubscribers(job.getExternalId(), logEntry);

        log.debug("[Job {}] {} [{}] {}", job.getExternalId(), level, step, message);

        return logEntry;
    }

    /**
     * Add a log entry in a new transaction.
     * Used when the calling transaction may have failed.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public JobLog addLogInNewTransaction(Job job, JobLogLevel level, String step, String message) {
        JobLog logEntry = new JobLog();
        logEntry.setJob(job);
        logEntry.setLevel(level);
        logEntry.setStep(step);
        logEntry.setMessage(message);
        logEntry.setSequenceNumber(jobLogRepository.getNextSequenceNumber(job.getId()));

        logEntry = jobLogRepository.save(logEntry);
        touchJobActivity(job);

        // Notify SSE subscribers
        notifySubscribers(job.getExternalId(), logEntry);

        log.debug("[Job {}] {} [{}] {}", job.getExternalId(), level, step, message);

        return logEntry;
    }

    /**
     * Add a log entry with metadata.
     * Uses REQUIRES_NEW to commit immediately and not hold the parent transaction open.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW, timeout = 10)
    public JobLog addLog(Job job, JobLogLevel level, String step, String message, Map<String, Object> metadata) {
        JobLog logEntry = new JobLog();
        logEntry.setJob(job);
        logEntry.setLevel(level);
        logEntry.setStep(step);
        logEntry.setMessage(message);
        logEntry.setSequenceNumber(jobLogRepository.getNextSequenceNumber(job.getId()));

        try {
            logEntry.setMetadata(objectMapper.writeValueAsString(metadata));
        } catch (JsonProcessingException e) {
            log.warn("Failed to serialize log metadata", e);
        }

        logEntry = jobLogRepository.save(logEntry);
        touchJobActivity(job);
        notifySubscribers(job.getExternalId(), logEntry);

        return logEntry;
    }

    /**
     * Add an info log.
     * Uses REQUIRES_NEW to commit immediately.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW, timeout = 10)
    public JobLog info(Job job, String step, String message) {
        return addLog(job, JobLogLevel.INFO, step, message);
    }

    /**
     * Add a warning log.
     * Uses REQUIRES_NEW to commit immediately.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW, timeout = 10)
    public JobLog warn(Job job, String step, String message) {
        return addLog(job, JobLogLevel.WARN, step, message);
    }

    /**
     * Add an error log.
     * Uses REQUIRES_NEW to commit immediately.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW, timeout = 10)
    public JobLog error(Job job, String step, String message) {
        return addLog(job, JobLogLevel.ERROR, step, message);
    }

    /**
     * Add a debug log.
     * Uses REQUIRES_NEW to commit immediately.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW, timeout = 10)
    public JobLog debug(Job job, String step, String message) {
        return addLog(job, JobLogLevel.DEBUG, step, message);
    }

    // ==================== Queries ====================

    public Optional<Job> findByExternalId(String externalId) {
        return jobRepository.findByExternalId(externalId);
    }

    public Job findByExternalIdOrThrow(String externalId) {
        return jobRepository.findByExternalId(externalId)
                .orElseThrow(() -> new IllegalArgumentException("Job not found: " + externalId));
    }

    public Optional<Job> findById(Long id) {
        return jobRepository.findById(id);
    }

    public Page<Job> findByProjectId(Long projectId, Pageable pageable) {
        return jobRepository.findByProjectId(projectId, pageable);
    }

    public Page<Job> findByProjectIdExcludeSkipped(Long projectId, Pageable pageable) {
        return jobRepository.findByProjectIdAndStatusNot(projectId, JobStatus.SKIPPED, pageable);
    }

    public Page<Job> findByProjectIdAndJobTypeExcludeSkipped(Long projectId, JobType jobType, Pageable pageable) {
        return jobRepository.findByProjectIdAndJobTypeAndStatusNot(projectId, jobType, JobStatus.SKIPPED, pageable);
    }

    public Page<Job> findByWorkspaceId(Long workspaceId, Pageable pageable) {
        return jobRepository.findByWorkspaceId(workspaceId, pageable);
    }

    public Page<Job> findByWorkspaceIdExcludeSkipped(Long workspaceId, Pageable pageable) {
        return jobRepository.findByWorkspaceIdAndStatusNot(workspaceId, JobStatus.SKIPPED, pageable);
    }

    public Page<Job> findByProjectIdAndStatus(Long projectId, JobStatus status, Pageable pageable) {
        return jobRepository.findByProjectIdAndStatus(projectId, status, pageable);
    }

    public Page<Job> findByProjectIdAndJobType(Long projectId, JobType jobType, Pageable pageable) {
        return jobRepository.findByProjectIdAndJobType(projectId, jobType, pageable);
    }

    public Page<Job> findByProjectIdAndStatusAndJobType(Long projectId, JobStatus status, JobType jobType, Pageable pageable) {
        return jobRepository.findByProjectIdAndStatusAndJobType(projectId, status, jobType, pageable);
    }

    public List<Job> findActiveJobsByProjectId(Long projectId) {
        return jobRepository.findActiveJobsByProjectId(projectId);
    }

    public Optional<Job> findByCodeAnalysisId(Long analysisId) {
        return jobRepository.findByCodeAnalysisId(analysisId);
    }

    public Optional<Job> findLatestJobForPr(Long projectId, Long prNumber) {
        List<Job> jobs = jobRepository.findLatestJobsForPr(projectId, prNumber, PageRequest.of(0, 1));
        return jobs.isEmpty() ? Optional.empty() : Optional.of(jobs.get(0));
    }

    // ==================== Log Queries ====================

    public List<JobLog> getJobLogs(Long jobId) {
        return jobLogRepository.findByJobIdOrderBySequence(jobId);
    }

    public Page<JobLog> getJobLogs(Long jobId, Pageable pageable) {
        return jobLogRepository.findByJobId(jobId, pageable);
    }

    public List<JobLog> getJobLogsAfterSequence(Long jobId, Long afterSequence) {
        return jobLogRepository.findByJobIdAfterSequence(jobId, afterSequence);
    }

    public Long getLatestSequenceNumber(Long jobId) {
        return jobLogRepository.getLatestSequenceNumber(jobId);
    }

    // ==================== SSE Subscription ====================

    /**
     * Subscribe to real-time log updates for a job.
     */
    public void subscribe(String jobExternalId, Consumer<JobLog> subscriber) {
        sseSubscribers.computeIfAbsent(jobExternalId, k -> new java.util.concurrent.CopyOnWriteArrayList<>())
                .add(subscriber);
    }

    /**
     * Unsubscribe from log updates.
     */
    public void unsubscribe(String jobExternalId, Consumer<JobLog> subscriber) {
        List<Consumer<JobLog>> subscribers = sseSubscribers.get(jobExternalId);
        if (subscribers != null) {
            subscribers.remove(subscriber);
            if (subscribers.isEmpty()) {
                sseSubscribers.remove(jobExternalId);
            }
        }
    }

    private void notifySubscribers(String jobExternalId, JobLog logEntry) {
        List<Consumer<JobLog>> subscribers = sseSubscribers.get(jobExternalId);
        if (subscribers != null) {
            for (Consumer<JobLog> subscriber : subscribers) {
                try {
                    subscriber.accept(logEntry);
                } catch (Exception e) {
                    log.warn("Failed to notify subscriber for job {}", jobExternalId, e);
                }
            }
        }
    }

    private void notifyJobComplete(Job job) {
        // Remove subscribers when job completes
        sseSubscribers.remove(job.getExternalId());
    }

    // ==================== Cleanup ====================

    /**
     * Clean up old completed jobs (older than the specified threshold).
     */
    @Transactional
    public void cleanupOldJobs(OffsetDateTime threshold) {
        jobRepository.deleteOldCompletedJobs(threshold);
    }

    /**
     * Find and fail stuck jobs (running for too long).
     */
    @Transactional
    public List<Job> findAndFailStuckJobs(OffsetDateTime threshold, String reason) {
        List<Job> stuckJobs = jobRepository.findStuckJobs(threshold);
        for (Job job : stuckJobs) {
            failJob(job, reason);
        }
        return stuckJobs;
    }

    public List<Job> findRecoverableWebhookJobs(OffsetDateTime threshold, int limit) {
        return jobRepository.findRecoverableWebhookJobs(
                threshold, PageRequest.of(0, Math.max(1, limit)));
    }

    public List<Job> findAbandonedWebhookJobs(OffsetDateTime threshold, int limit) {
        return jobRepository.findAbandonedWebhookJobs(
                threshold, PageRequest.of(0, Math.max(1, limit)));
    }

    @Transactional
    public boolean claimRecoverableWebhookJob(Long jobId, OffsetDateTime threshold) {
        return jobRepository.claimRecoverableWebhookJob(
                jobId, threshold, OffsetDateTime.now()) == 1;
    }

    @Transactional
    public boolean failAbandonedWebhookJob(Long jobId, OffsetDateTime threshold) {
        return jobRepository.failAbandonedWebhookJob(
                jobId, threshold, OffsetDateTime.now(),
                "Worker outcome is unknown after inactivity; paid work was not replayed. Retry explicitly after checking the previous execution") == 1;
    }

    private void touchJobActivity(Job job) {
        if (job == null || job.getId() == null) {
            return;
        }
        try {
            jobRepository.touchJob(job.getId(), OffsetDateTime.now());
        } catch (Exception touchError) {
            log.debug("Could not update activity timestamp for job {}: {}",
                    job.getExternalId(), touchError.getMessage());
        }
    }
}
