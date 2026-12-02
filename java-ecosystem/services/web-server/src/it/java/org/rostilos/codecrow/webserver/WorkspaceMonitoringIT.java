package org.rostilos.codecrow.webserver;

import org.junit.jupiter.api.Test;
import org.rostilos.codecrow.core.model.job.Job;
import org.rostilos.codecrow.core.model.job.JobLog;
import org.rostilos.codecrow.core.model.job.JobStatus;
import org.rostilos.codecrow.core.model.job.JobTriggerSource;
import org.rostilos.codecrow.core.model.job.JobType;
import org.rostilos.codecrow.core.model.project.Project;
import org.rostilos.codecrow.core.model.workspace.EMembershipStatus;
import org.rostilos.codecrow.core.model.workspace.EWorkspaceRole;
import org.rostilos.codecrow.core.model.workspace.Workspace;
import org.rostilos.codecrow.core.model.workspace.WorkspaceMember;
import org.rostilos.codecrow.core.persistence.repository.job.JobLogRepository;
import org.rostilos.codecrow.core.persistence.repository.job.JobRepository;
import org.rostilos.codecrow.core.persistence.repository.project.ProjectRepository;
import org.rostilos.codecrow.core.persistence.repository.workspace.WorkspaceMemberRepository;
import org.rostilos.codecrow.core.persistence.repository.workspace.WorkspaceRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

class WorkspaceMonitoringIT extends BaseWebServerIT {
    private static final String JOBS = "/api/monitoring-test/jobs";

    @Autowired private WorkspaceRepository workspaces;
    @Autowired private WorkspaceMemberRepository members;
    @Autowired private ProjectRepository projects;
    @Autowired private JobRepository jobs;
    @Autowired private JobLogRepository logs;
    @Autowired private JdbcTemplate jdbc;

    @Test
    void onlyActiveOwnersAdminsAndMembersCanReadWorkspaceMonitoring() {
        var workspace = workspace("monitoring-test");
        addMember(workspace, "owner", EWorkspaceRole.OWNER, EMembershipStatus.ACTIVE);
        addMember(workspace, "admin", EWorkspaceRole.ADMIN, EMembershipStatus.ACTIVE);
        addMember(workspace, "member", EWorkspaceRole.MEMBER, EMembershipStatus.ACTIVE);
        addMember(workspace, "reviewer", EWorkspaceRole.REVIEWER, EMembershipStatus.ACTIVE);
        addMember(workspace, "pending", EWorkspaceRole.MEMBER, EMembershipStatus.PENDING);
        createAdminUser("site-admin", "site-admin@example.test", "password123");
        addMember(workspace("another-workspace"), "outsider", EWorkspaceRole.OWNER, EMembershipStatus.ACTIVE);

        for (String path : new String[]{JOBS, JOBS + "/stats"}) {
            for (String viewer : new String[]{"owner", "admin", "member"}) {
                authenticatedRequest(viewer).get(path).then().statusCode(200);
            }
            for (String viewer : new String[]{"reviewer", "pending", "site-admin", "outsider"}) {
                authenticatedRequest(viewer).get(path).then().statusCode(403);
            }
        }
    }

    @Test
    void historyAndCountsAreWorkspaceScopedAndJobDetailsCanBeInvestigated() {
        var workspace = workspace("monitoring-test");
        addMember(workspace, "member", EWorkspaceRole.MEMBER, EMembershipStatus.ACTIVE);
        var project = project(workspace, "repo");
        var otherProject = project(workspace, "second-repo");
        var failed = job(project, JobType.PR_ANALYSIS, JobStatus.FAILED);
        var completed = job(otherProject, JobType.QA_DOC_COMMAND, JobStatus.COMPLETED);
        var skipped = job(project, JobType.IGNORED_COMMENT, JobStatus.SKIPPED);
        var historical = job(project, JobType.PR_ANALYSIS, JobStatus.FAILED);
        jdbc.update("update job set created_at = current_timestamp - interval '8 days' where id = ?", historical.getId());
        var foreign = job(project(workspace("another-workspace"), "repo"), JobType.PR_ANALYSIS, JobStatus.FAILED);

        var log = new JobLog();
        log.setJob(failed);
        log.setSequenceNumber(1L);
        log.setMessage("Failure diagnostic");
        logs.save(log);

        authenticatedRequest("member").queryParam("includeSkipped", true).queryParam("size", 1)
                .get(JOBS).then().statusCode(200)
                .body("totalElements", equalTo(4))
                .body("totalPages", equalTo(4))
                .body("jobs[0].id", equalTo(skipped.getExternalId()));
        authenticatedRequest("member").queryParam("includeSkipped", true).queryParam("size", 1).queryParam("page", 1)
                .get(JOBS).then().statusCode(200)
                .body("jobs[0].id", equalTo(completed.getExternalId()));
        authenticatedRequest("member").queryParam("status", "FAILED").queryParam("type", "PR_ANALYSIS")
                .get(JOBS).then().statusCode(200)
                .body("totalElements", equalTo(2))
                .body("jobs[0].id", equalTo(failed.getExternalId()))
                .body("jobs[0].logCount", equalTo(1));
        authenticatedRequest("member").queryParam("status", "FAILED").queryParam("type", "QA_DOC_COMMAND")
                .get(JOBS).then().statusCode(200).body("totalElements", equalTo(0));
        authenticatedRequest("member").get(JOBS + "/stats").then().statusCode(200)
                .body("FAILED", equalTo(1))
                .body("COMPLETED", equalTo(1))
                .body("SKIPPED", equalTo(1))
                .body("RUNNING", nullValue());

        String projectJobs = "/api/monitoring-test/projects/repo/jobs/";
        authenticatedRequest("member").get(projectJobs + failed.getExternalId() + "/logs").then().statusCode(200)
                .body("logs[0].message", equalTo("Failure diagnostic"));
        authenticatedRequest("member").get(projectJobs + foreign.getExternalId() + "/logs").then().statusCode(404);
    }

    private Workspace workspace(String slug) {
        return workspaces.save(new Workspace(slug, slug, null));
    }

    private void addMember(Workspace workspace, String username, EWorkspaceRole role, EMembershipStatus status) {
        createTestUser(username, username + "@example.test", "password123");
        members.save(new WorkspaceMember(workspace, userRepository.findByUsername(username).orElseThrow(), role, status));
    }

    private Project project(Workspace workspace, String namespace) {
        var project = new Project();
        project.setName(namespace);
        project.setNamespace(namespace);
        project.setWorkspace(workspace);
        return projects.save(project);
    }

    private Job job(Project project, JobType type, JobStatus status) {
        var job = new Job();
        job.setProject(project);
        job.setJobType(type);
        job.setTriggerSource(JobTriggerSource.API);
        job.setStatus(status);
        return jobs.save(job);
    }
}
