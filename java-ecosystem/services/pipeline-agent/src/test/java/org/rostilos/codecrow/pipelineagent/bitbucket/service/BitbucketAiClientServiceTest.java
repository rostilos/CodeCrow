package org.rostilos.codecrow.pipelineagent.bitbucket.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.rostilos.codecrow.analysisengine.dto.request.ai.AiAnalysisRequest;
import org.rostilos.codecrow.analysisengine.dto.request.processor.PrProcessRequest;
import org.rostilos.codecrow.analysisengine.service.pr.PullRequestDiffPreparationService;
import org.rostilos.codecrow.analysisengine.util.AnalysisLimitEnforcer;
import org.rostilos.codecrow.core.model.ai.AIConnection;
import org.rostilos.codecrow.core.model.ai.AIProviderKey;
import org.rostilos.codecrow.core.model.codeanalysis.AnalysisType;
import org.rostilos.codecrow.core.model.project.Project;
import org.rostilos.codecrow.core.model.project.ProjectAiConnectionBinding;
import org.rostilos.codecrow.core.model.project.config.ProjectConfig;
import org.rostilos.codecrow.core.model.vcs.EVcsConnectionType;
import org.rostilos.codecrow.core.model.vcs.EVcsProvider;
import org.rostilos.codecrow.core.model.vcs.VcsConnection;
import org.rostilos.codecrow.core.model.vcs.VcsRepoInfo;
import org.rostilos.codecrow.core.model.workspace.Workspace;
import org.rostilos.codecrow.pipelineagent.bitbucket.webhookhandler.BitbucketCloudWebhookParser;
import org.rostilos.codecrow.security.oauth.TokenEncryptionService;
import org.rostilos.codecrow.vcsclient.VcsClient;
import org.rostilos.codecrow.vcsclient.VcsClientProvider;
import org.rostilos.codecrow.vcsclient.VcsRateLimitException;
import org.rostilos.codecrow.vcsclient.model.VcsPullRequest;

import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class BitbucketAiClientServiceTest {
    private static final String SOURCE = "a".repeat(40);
    private static final String TARGET = "b".repeat(40);
    private static final String DIFF = """
            diff --git a/src/app.java b/src/app.java
            --- a/src/app.java
            +++ b/src/app.java
            @@ -1 +1 @@
            -old
            +new
            """;
    private final VcsRateLimitException limited = new VcsRateLimitException(429, "api", Instant.now(), null, false);
    private final Project project = mock(Project.class);
    private final VcsClient client = mock(VcsClient.class);
    private final PrProcessRequest request = new PrProcessRequest();
    private BitbucketAiClientService service;

    @BeforeEach
    void setup() throws Exception {
        var provider = mock(VcsClientProvider.class);
        var repo = mock(VcsRepoInfo.class);
        var connection = mock(VcsConnection.class);
        var ai = mock(AIConnection.class);
        var binding = mock(ProjectAiConnectionBinding.class);
        when(project.getId()).thenReturn(1L);
        when(project.getEffectiveVcsRepoInfo()).thenReturn(repo);
        when(project.getEffectiveConfig()).thenReturn(new ProjectConfig());
        when(project.getWorkspace()).thenReturn(mock(Workspace.class));
        when(project.getNamespace()).thenReturn("repo");
        when(project.getAiBinding()).thenReturn(binding);
        when(binding.getAiConnection()).thenReturn(ai);
        when(ai.getProviderKey()).thenReturn(AIProviderKey.OPENAI);
        when(ai.getAiModel()).thenReturn("mock");
        when(repo.getRepoWorkspace()).thenReturn("ws");
        when(repo.getRepoSlug()).thenReturn("repo");
        when(repo.getVcsConnection()).thenReturn(connection);
        when(connection.getConnectionType()).thenReturn(EVcsConnectionType.APP);
        when(connection.getProviderType()).thenReturn(EVcsProvider.BITBUCKET_CLOUD);
        when(provider.getClient(connection)).thenReturn(client);
        when(client.getCommitRangeDiff("ws", "repo", TARGET, SOURCE)).thenReturn(DIFF);
        service = new BitbucketAiClientService(mock(TokenEncryptionService.class), provider, null, null, null, null,
                new PullRequestDiffPreparationService(new AnalysisLimitEnforcer()));
        request.projectId = 1L;
        request.pullRequestId = 7L;
        request.sourceBranchName = "feature";
        request.targetBranchName = "main";
        request.analysisType = AnalysisType.PR_REVIEW;
        request.commitHash = SOURCE;
    }

    private AiAnalysisRequest review() throws Exception {
        return service.buildAiAnalysisRequests(project, request, Optional.empty()).get(0);
    }

    @Test
    void completeWebhookNeedsOnlyThePinnedRange() throws Exception {
        var json = new ObjectMapper().readTree("""
                {"pullrequest":{"title":"fix","description":"details","destination":{"commit":{"hash":"%s"}}}}
                """.formatted(TARGET));
        var event = new BitbucketCloudWebhookParser().parse("pullrequest:updated", json);
        BitbucketCloudWebhookParser.copyPullRequestMetadata(event, request);
        var review = review();
        assertThat(review.getPrTitle()).isEqualTo("fix");
        assertThat(review.getPrDescription()).isEqualTo("details");
        assertThat(review.getTargetHeadCommitHash()).isEqualTo(TARGET);
        assertThat(review.getCurrentCommitHash()).isEqualTo(SOURCE);
        assertThat(review.getRawDiff()).isEqualTo(DIFF);
        verify(client).getCommitRangeDiff("ws", "repo", TARGET, SOURCE);
        verifyNoMoreInteractions(client);
    }

    @Test
    void abbreviatedCommentEventUsesMatchingTipsOnly() throws Exception {
        request.commitHash = SOURCE.substring(0, 12);
        request.targetCommitHash = TARGET.substring(0, 12);
        when(client.getLatestCommitHash("ws", "repo", "feature")).thenReturn(SOURCE);
        when(client.getLatestCommitHash("ws", "repo", "main")).thenReturn(TARGET);
        assertThat(review().getRawDiff()).isEqualTo(DIFF);
        assertThat(request.commitHash).isEqualTo(SOURCE);
        verify(client, never()).getPullRequest(anyString(), anyString(), anyLong());
    }

    @Test
    void movedBranchDoesNotSubstituteAMismatchedTip() throws Exception {
        request.commitHash = SOURCE.substring(0, 12);
        request.targetCommitHash = TARGET;
        when(client.getLatestCommitHash("ws", "repo", "feature")).thenReturn("c".repeat(40));
        when(client.getPullRequest("ws", "repo", 7L)).thenReturn(
                new VcsPullRequest(7, "provider", "", "feature", "main", TARGET, SOURCE, "OPEN", false, null));
        assertThat(review().getCurrentCommitHash()).isEqualTo(SOURCE);
        verify(client).getPullRequest("ws", "repo", 7L);
        verify(client).getCommitRangeDiff("ws", "repo", TARGET, SOURCE);
    }

    @Test
    void matchingMetadataStillRequiresAPinnedRange() throws Exception {
        request.commitHash = SOURCE.substring(0, 12);
        request.targetCommitHash = TARGET;
        when(client.getLatestCommitHash("ws", "repo", "feature")).thenReturn("c".repeat(40));
        when(client.getPullRequest("ws", "repo", 7L)).thenReturn(
                new VcsPullRequest(7, "provider", "", "feature", "main", TARGET, SOURCE, "OPEN", false, null));
        var failure = new java.io.IOException("Pinned range unavailable");
        when(client.getCommitRangeDiff("ws", "repo", TARGET, SOURCE)).thenThrow(failure);
        assertThatThrownBy(this::review).hasCause(failure);
        verify(client, never()).getPullRequestDiff(anyString(), anyString(), anyLong());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.NullSource
    @org.junit.jupiter.params.provider.ValueSource(strings = {"cccccccccccccccccccccccccccccccccccccccc"})
    void missingOrMovedMetadataCannotReplaceAnUnresolvedEvent(String current) throws Exception {
        request.commitHash = SOURCE.substring(0, 12);
        request.targetCommitHash = TARGET;
        when(client.getLatestCommitHash("ws", "repo", "feature")).thenReturn("c".repeat(40));
        when(client.getPullRequest("ws", "repo", 7L)).thenReturn(
                new VcsPullRequest(7, "provider", "", "feature", "main", TARGET, current, "OPEN", false, null));
        assertThatThrownBy(this::review).hasRootCauseMessage("Could not resolve pinned Bitbucket revision");
        verify(client, never()).getCommitRangeDiff(anyString(), anyString(), anyString(), anyString());
        verify(client, never()).getPullRequestDiff(anyString(), anyString(), anyLong());
    }

    @Test
    void historicalDestinationIsResolvedByItsOwnPrefixAfterBranchMoves() throws Exception {
        request.targetCommitHash = TARGET.substring(0, 12);
        String moved = "c".repeat(40);
        when(client.getLatestCommitHash("ws", "repo", "main")).thenReturn(moved);
        when(client.getCommitHistory("ws", "repo", request.targetCommitHash, 1)).thenReturn(java.util.List.of(
                new org.rostilos.codecrow.vcsclient.model.VcsCommit(TARGET, "", "", "", null, java.util.List.of())));
        assertThat(review().getTargetHeadCommitHash()).isEqualTo(TARGET);
        verify(client, never()).getPullRequest(anyString(), anyString(), anyLong());
        verify(client).getCommitRangeDiff("ws", "repo", TARGET, SOURCE);
    }

    @Test
    void limitedBranchLookupStopsBeforeMetadataOrDiffReads() throws Exception {
        request.targetCommitHash = TARGET.substring(0, 12);
        when(client.getLatestCommitHash("ws", "repo", "main")).thenThrow(limited);
        assertThatThrownBy(this::review).hasCause(limited);
        verify(client).getLatestCommitHash("ws", "repo", "main");
        verifyNoMoreInteractions(client);
    }

    @Test
    void externalPipelinePayloadCannotInjectAWebhookTargetPin() throws Exception {
        var parsed = new ObjectMapper().readValue(
                "{\"targetCommitHash\":\"" + TARGET + "\"}", PrProcessRequest.class);
        assertThat(parsed.targetCommitHash).isNull();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.NullAndEmptySource
    void missingDestinationDuringCooldownCanUsePinnedManualHeadAndBranchTip(String missing) throws Exception {
        request.targetCommitHash = missing;
        when(client.getPullRequest("ws", "repo", 7L)).thenThrow(limited);
        when(client.getLatestCommitHash("ws", "repo", "main")).thenReturn(TARGET);
        assertThat(review().getRawDiff()).isEqualTo(DIFF);
        verify(client, never()).getPullRequestDiff(anyString(), anyString(), anyLong());
    }

    @Test
    void providerMetadataStillAllowsNativeDiffWhenNoEventPinsExist() throws Exception {
        when(client.getPullRequest("ws", "repo", 7L)).thenReturn(
                new VcsPullRequest(7, "provider", "", "feature", "main", TARGET, SOURCE, "OPEN", false, null));
        when(client.getCommitRangeDiff("ws", "repo", TARGET, SOURCE)).thenThrow(new java.io.IOException("range"));
        when(client.getPullRequestDiff("ws", "repo", 7L)).thenReturn(DIFF);
        assertThat(review().getRawDiff()).isEqualTo(DIFF);
    }

    @Test
    void pinnedWebhookNeverUsesALiveDiffAfterRangeFailure() throws Exception {
        request.targetCommitHash = TARGET;
        var failure = new java.io.IOException("Pinned range unavailable");
        when(client.getCommitRangeDiff("ws", "repo", TARGET, SOURCE)).thenThrow(failure);
        when(client.getPullRequestDiff("ws", "repo", 7L)).thenReturn(DIFF);
        assertThatThrownBy(this::review).hasCause(failure);
        verify(client, never()).getPullRequestDiff(anyString(), anyString(), anyLong());
    }

    @Test
    void unresolvableComparisonRetainsCooldownAndDoesNotStartAnotherDiffRead() throws Exception {
        request.targetCommitHash = TARGET;
        when(client.getCommitRangeDiff("ws", "repo", TARGET, SOURCE)).thenThrow(limited);
        assertThatThrownBy(this::review).hasCause(limited).hasMessageContaining("Unable to fetch pull-request changes");
        verify(client).getCommitRangeDiff("ws", "repo", TARGET, SOURCE);
        verifyNoMoreInteractions(client);
    }
}
