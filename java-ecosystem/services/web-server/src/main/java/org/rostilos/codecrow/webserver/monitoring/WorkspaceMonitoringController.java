package org.rostilos.codecrow.webserver.monitoring;

import org.rostilos.codecrow.core.dto.job.JobDTO;
import org.rostilos.codecrow.core.dto.job.JobListResponse;
import org.rostilos.codecrow.core.model.job.JobStatus;
import org.rostilos.codecrow.core.model.job.JobType;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.util.EnumMap;
import java.util.Map;

@CrossOrigin(origins = "*", maxAge = 3600)
@RestController
@RequestMapping("/api/{workspaceSlug}/jobs")
@PreAuthorize("""
        @workspaceSecurity.hasOwnerOrAdminRights(#workspaceSlug, authentication)
        or @workspaceSecurity.hasRole(#workspaceSlug,
            T(org.rostilos.codecrow.core.model.workspace.EWorkspaceRole).MEMBER, authentication)
        """)
@Transactional(readOnly = true)
public class WorkspaceMonitoringController {
    private final WorkspaceMonitoringRepository jobs;

    public WorkspaceMonitoringController(WorkspaceMonitoringRepository jobs) {
        this.jobs = jobs;
    }

    @GetMapping
    public JobListResponse list(
            @PathVariable String workspaceSlug,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) JobStatus status,
            @RequestParam(required = false) JobType type,
            @RequestParam(defaultValue = "false") boolean includeSkipped
    ) {
        var pageable = PageRequest.of(Math.max(0, page), Math.min(100, Math.max(1, size)));
        var results = jobs.findJobs(workspaceSlug, status, type, includeSkipped || status == JobStatus.SKIPPED, pageable);
        var rows = results.getContent().stream().map(row -> JobDTO.from(row.getJob(), row.getLogCount())).toList();
        return new JobListResponse(rows, pageable.getPageNumber(), pageable.getPageSize(),
                results.getTotalElements(), results.getTotalPages());
    }

    @GetMapping("/stats")
    public Map<JobStatus, Long> stats(@PathVariable String workspaceSlug) {
        var totals = new EnumMap<JobStatus, Long>(JobStatus.class);
        jobs.countByStatusSince(workspaceSlug, OffsetDateTime.now().minusDays(7))
                .forEach(row -> totals.put(row.getStatus(), row.getTotal()));
        return totals;
    }
}
