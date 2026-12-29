package org.rostilos.codecrow.pipelineagent.generic.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.rostilos.codecrow.core.model.job.Job;
import org.rostilos.codecrow.core.model.job.JobType;
import org.rostilos.codecrow.core.model.project.Project;
import org.rostilos.codecrow.core.model.vcs.EVcsProvider;
import org.rostilos.codecrow.core.model.vcs.VcsConnection;
import org.rostilos.codecrow.core.model.vcs.VcsRepoInfo;
import org.rostilos.codecrow.core.service.JobService;
import org.rostilos.codecrow.pipelineagent.generic.dto.webhook.WebhookPayload;
import org.rostilos.codecrow.pipelineagent.generic.processor.WebhookAsyncProcessor;
import org.rostilos.codecrow.pipelineagent.generic.webhookhandler.WebhookHandler;
import org.rostilos.codecrow.pipelineagent.generic.webhookhandler.WebhookHandlerFactory;

class WebhookJobRecoverySchedulerTest {

    private final JobService jobService = mock(JobService.class);
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final WebhookHandlerFactory handlerFactory = mock(WebhookHandlerFactory.class);
    private final WebhookAsyncProcessor asyncProcessor = mock(WebhookAsyncProcessor.class);
    private final WebhookJobRecoveryScheduler scheduler = new WebhookJobRecoveryScheduler(
            jobService, objectMapper, handlerFactory, asyncProcessor,
            mock(PipelineJobService.class),
            mock(org.rostilos.codecrow.pipelineagent.generic.processor.PipelineActionProcessor.class), Runnable::run);

    @Test
    void replaysPersistedWebhookPayloadAfterLostDispatch() throws Exception {
        Project project = mock(Project.class);
        Job job = mock(Job.class);
        WebhookHandler handler = mock(WebhookHandler.class);
        WebhookPayload payload = new WebhookPayload(
                EVcsProvider.GITHUB, "push", null, "repo", "owner",
                null, "main", null, "abc123", JsonNodeFactory.instance.objectNode());

        when(job.getId()).thenReturn(10L);
        when(job.getExternalId()).thenReturn("job-10");
        when(job.getJobType()).thenReturn(JobType.BRANCH_ANALYSIS);
        when(job.getProject()).thenReturn(project);
        when(project.getId()).thenReturn(20L);
        when(jobService.findWebhookDispatchPayload(10L))
                .thenReturn(Optional.of(objectMapper.writeValueAsString(payload)));
        when(jobService.findRecoverableWebhookJobs(any(), eq(50))).thenReturn(List.of(job));
        when(jobService.claimRecoverableWebhookJob(eq(10L), any())).thenReturn(true);
        when(handlerFactory.getHandler(EVcsProvider.GITHUB, payload))
                .thenReturn(Optional.of(handler));

        scheduler.recoverAcceptedJobs();

        verify(asyncProcessor).processWebhookAsync(
                EVcsProvider.GITHUB, 20L, payload, handler, job);
    }

    @Test
    void restoresLegacyPendingBranchJobWithoutStoredPayload() {
        Project project = mock(Project.class);
        VcsRepoInfo repository = mock(VcsRepoInfo.class);
        VcsConnection connection = mock(VcsConnection.class);
        Job job = mock(Job.class);
        WebhookHandler handler = mock(WebhookHandler.class);

        when(job.getId()).thenReturn(11L);
        when(job.getExternalId()).thenReturn("job-11");
        when(job.getJobType()).thenReturn(JobType.BRANCH_ANALYSIS);
        when(job.getBranchName()).thenReturn("release/10x");
        when(job.getCommitHash()).thenReturn("abc123");
        when(job.getProject()).thenReturn(project);
        when(project.getId()).thenReturn(21L);
        when(project.getEffectiveVcsRepoInfo()).thenReturn(repository);
        when(repository.getVcsConnection()).thenReturn(connection);
        when(repository.getRepoWorkspace()).thenReturn("owner");
        when(repository.getRepoSlug()).thenReturn("repo");
        when(connection.getProviderType()).thenReturn(EVcsProvider.GITHUB);
        when(asyncProcessor.loadAndInitializeProject(21L)).thenReturn(project);
        when(jobService.findRecoverableWebhookJobs(any(), eq(50))).thenReturn(List.of(job));
        when(jobService.claimRecoverableWebhookJob(eq(11L), any())).thenReturn(true);
        when(handlerFactory.getHandler(eq(EVcsProvider.GITHUB), any(WebhookPayload.class)))
                .thenReturn(Optional.of(handler));

        scheduler.recoverAcceptedJobs();

        ArgumentCaptor<WebhookPayload> payload = ArgumentCaptor.forClass(WebhookPayload.class);
        verify(asyncProcessor).processWebhookAsync(
                eq(EVcsProvider.GITHUB), eq(21L), payload.capture(), eq(handler), eq(job));
        assertThat(payload.getValue().eventType()).isEqualTo("push");
        assertThat(payload.getValue().sourceBranch()).isEqualTo("release/10x");
        assertThat(payload.getValue().commitHash()).isEqualTo("abc123");
    }

    @Test
    void neverClaimsPendingRagChildrenOrConsultsPersistedPayload() {
        Job indexBuild = mock(Job.class);
        when(indexBuild.getId()).thenReturn(12L);
        when(indexBuild.getJobType()).thenReturn(JobType.REPOSITORY_INDEX_BUILD);
        when(jobService.findRecoverableWebhookJobs(any(), eq(50)))
                .thenReturn(List.of(indexBuild));
        scheduler.recoverAcceptedJobs();

        verify(jobService, never()).claimRecoverableWebhookJob(eq(12L), any());
        verify(jobService, never()).findWebhookDispatchPayload(12L);
        verify(asyncProcessor, never()).processWebhookAsync(
                any(), any(), any(), any(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = JobType.class, names = {"ANALYZE_COMMAND", "REVIEW_COMMAND"})
    void interruptedPrCommandFailsOnceWithoutRedispatch(JobType type) {
        var command = new Job();
        org.springframework.test.util.ReflectionTestUtils.setField(command, "id", 15L);
        command.setJobType(type);
        command.setTriggerSource(org.rostilos.codecrow.core.model.job.JobTriggerSource.WEBHOOK);
        when(jobService.findRecoverableWebhookJobs(any(), eq(50))).thenReturn(List.of(command));
        when(jobService.findAbandonedWebhookJobs(any(), eq(20))).thenReturn(List.of(command));
        when(jobService.failAbandonedWebhookJob(eq(15L), any())).thenReturn(true, false);

        scheduler.recoverAcceptedJobs();
        scheduler.recoverAcceptedJobs();

        verify(jobService).warn(eq(command), eq("recovery"), any());
        verify(jobService, never()).claimRecoverableWebhookJob(eq(15L), any());
        verify(jobService, never()).findWebhookDispatchPayload(15L);
        org.mockito.Mockito.verifyNoInteractions(handlerFactory, asyncProcessor);
    }

    @Test
    void neverClaimsAbandonedRunningRagChildren() {
        Job indexBuild = mock(Job.class);
        when(indexBuild.getId()).thenReturn(14L);
        when(indexBuild.getJobType()).thenReturn(JobType.REPOSITORY_INDEX_BUILD);
        when(jobService.findAbandonedWebhookJobs(any(), eq(20)))
                .thenReturn(List.of(indexBuild));

        scheduler.recoverAcceptedJobs();

        verify(jobService, never()).failAbandonedWebhookJob(eq(14L), any());
        verify(jobService, never()).findWebhookDispatchPayload(14L);
        verify(asyncProcessor, never()).processWebhookAsync(
                any(), any(), any(), any(), any());
    }
}
