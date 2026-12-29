package org.rostilos.codecrow.pipelineagent.bitbucket.service;

import java.io.IOException;
import org.rostilos.codecrow.analysisengine.dto.request.processor.PrProcessRequest;
import org.rostilos.codecrow.analysisengine.service.pr.PrFileEnrichmentService;
import org.rostilos.codecrow.vcsclient.VcsClient;
import org.rostilos.codecrow.vcsclient.VcsRateLimitException;
import org.slf4j.LoggerFactory;
import org.rostilos.codecrow.analysisengine.service.pr.PullRequestDiffPreparationService;
import org.rostilos.codecrow.core.model.vcs.EVcsProvider;
import org.rostilos.codecrow.pipelineagent.generic.service.AbstractVcsAiClientService;
import org.rostilos.codecrow.pipelineagent.generic.service.ProjectCapabilitySelectionService;
import org.rostilos.codecrow.pipelineagent.generic.service.TaskContextEnrichmentService;
import org.rostilos.codecrow.pipelineagent.generic.service.TaskHistoryContextService;
import org.rostilos.codecrow.security.oauth.TokenEncryptionService;
import org.rostilos.codecrow.vcsclient.VcsClientProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class BitbucketAiClientService extends AbstractVcsAiClientService {
    public BitbucketAiClientService(
            TokenEncryptionService tokenEncryptionService,
            VcsClientProvider vcsClientProvider,
            @Autowired(required = false) PrFileEnrichmentService enrichmentService,
            @Autowired(required = false) TaskContextEnrichmentService taskContextEnrichmentService,
            @Autowired(required = false) TaskHistoryContextService taskHistoryContextService,
            ProjectCapabilitySelectionService capabilitySelectionService,
            PullRequestDiffPreparationService diffPreparationService) {
        super(tokenEncryptionService, vcsClientProvider, enrichmentService,
                taskContextEnrichmentService, taskHistoryContextService,
                capabilitySelectionService, diffPreparationService);
    }

    @Override
    protected PullRequestData readPullRequest(VcsClient client, RepositoryInfo repository,
                                              PrProcessRequest request) throws IOException {
        boolean hasTargetPin = request.targetCommitHash != null && !request.targetCommitHash.isBlank();
        if (hasTargetPin) {
            try {
                String head = resolveTip(client, repository, request.sourceBranchName, request.commitHash);
                if (head != null) {
                    String target = resolveTip(client, repository, request.targetBranchName, request.targetCommitHash);
                    if (target != null) return eventData(request, head, target);
                }
            } catch (IOException unavailable) {
                if (Thread.currentThread().isInterrupted()) throw unavailable;
                LoggerFactory.getLogger(getClass()).warn("Bitbucket webhook revisions unavailable: {}", unavailable.getMessage());
            }
        }
        try {
            return super.readPullRequest(client, repository, request);
        } catch (VcsRateLimitException unavailable) {
            if (Thread.currentThread().isInterrupted() || hasTargetPin) throw unavailable;
            // Pipeline actions and older deliveries can lack a destination hash.
            try {
                String head = resolveTip(client, repository, request.sourceBranchName, request.commitHash);
                if (head != null && request.targetBranchName != null) {
                    String target = client.getLatestCommitHash(repository.workspace(), repository.repoSlug(),
                            request.targetBranchName);
                    if (isFullGitObjectId(target)) {
                        LoggerFactory.getLogger(getClass()).warn("PR metadata unavailable, using supplied head and resolved target: {}",
                                unavailable.getMessage());
                        return eventData(request, head, target);
                    }
                }
            } catch (IOException failure) {
                if (unavailable != failure) unavailable.addSuppressed(failure);
            }
            throw unavailable;
        }
    }

    private PullRequestData eventData(PrProcessRequest request, String head, String target) {
        return new PullRequestData(request.prTitle, request.prDescription, request.sourceBranchName, request.targetBranchName,
                target, target, head, true);
    }

    private String resolveTip(VcsClient client, RepositoryInfo repo, String branch, String revision) throws IOException {
        if (isFullGitObjectId(revision)) return revision;
        if (branch == null || revision == null || !revision.matches("(?i)[0-9a-f]{7,39}")) return null;
        String tip = client.getLatestCommitHash(repo.workspace(), repo.repoSlug(), branch);
        return isFullGitObjectId(tip) && tip.regionMatches(true, 0, revision, 0, revision.length()) ? tip : null;
    }

    @Override
    public EVcsProvider getProvider() {
        return EVcsProvider.BITBUCKET_CLOUD;
    }
}
