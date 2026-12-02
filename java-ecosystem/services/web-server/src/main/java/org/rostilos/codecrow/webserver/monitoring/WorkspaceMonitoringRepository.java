package org.rostilos.codecrow.webserver.monitoring;

import org.rostilos.codecrow.core.model.job.Job;
import org.rostilos.codecrow.core.model.job.JobStatus;
import org.rostilos.codecrow.core.model.job.JobType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

import java.time.OffsetDateTime;
import java.util.List;

interface WorkspaceMonitoringRepository extends Repository<Job, Long> {
    String JOB_FILTERS = """
            where j.project.workspace.slug = :workspaceSlug
              and (:status is null or j.status = :status)
              and (:type is null or j.jobType = :type)
              and (:includeSkipped = true or j.status <> SKIPPED)
            """;

    @Query(value = """
            select j as job, (select count(l) from JobLog l where l.job = j) as logCount
            from Job j
            join fetch j.project p
            join fetch p.workspace
            left join fetch j.triggeredBy
            left join fetch j.codeAnalysis
            """ + JOB_FILTERS + " order by j.createdAt desc, j.id desc",
            countQuery = "select count(j) from Job j " + JOB_FILTERS)
    Page<JobRow> findJobs(String workspaceSlug, JobStatus status, JobType type, boolean includeSkipped,
                         Pageable pageable);

    @Query("""
            select j.status as status, count(j) as total
            from Job j
            where j.project.workspace.slug = :workspaceSlug and j.createdAt >= :since
            group by j.status
            """)
    List<StatusCount> countByStatusSince(String workspaceSlug, OffsetDateTime since);

    interface JobRow {
        Job getJob();
        long getLogCount();
    }

    interface StatusCount {
        JobStatus getStatus();
        long getTotal();
    }
}
