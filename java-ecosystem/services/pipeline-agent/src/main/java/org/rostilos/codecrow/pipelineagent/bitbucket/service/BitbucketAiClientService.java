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
            String head = null;
            String target = null;
            try {
                head = resolveEventRevision(client, repository, request.sourceBranchName, request.commitHash);
                target = resolveEventRevision(client, repository, request.targetBranchName, request.targetCommitHash);
            } catch (IOException unavailable) {
                VcsRateLimitException.rethrowIfRateLimited(unavailable);
                if (Thread.currentThread().isInterrupted()) throw unavailable;
                LoggerFactory.getLogger(getClass()).warn("Bitbucket webhook revisions unavailable: {}", unavailable.getMessage());
            }
            if (head == null || target == null) {
                // Metadata can expand an event revision only if it still matches.
                var metadata = super.readPullRequest(client, repository, request);
                if (head == null) head = verifiedRevision(request.commitHash, metadata.headCommit());
                if (target == null) target = verifiedRevision(request.targetCommitHash, metadata.targetHeadCommit());
            }
            return eventData(request, head, target);
        }
        try {
            return super.readPullRequest(client, repository, request);
        } catch (VcsRateLimitException unavailable) {
            if (Thread.currentThread().isInterrupted()) throw unavailable;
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
        if (branch == null || !isAbbreviated(revision)) return null;
        String tip = client.getLatestCommitHash(repo.workspace(), repo.repoSlug(), branch);
        return matches(revision, tip) ? tip : null;
    }

    private String resolveEventRevision(VcsClient client, RepositoryInfo repo, String branch, String revision)
            throws IOException {
        String tip = resolveTip(client, repo, branch, revision);
        if (tip != null || !isAbbreviated(revision)) return tip;
        // A branch that moved after delivery can still have the event commit in its history.
        var commits = client.getCommitHistory(repo.workspace(), repo.repoSlug(), revision, 1);
        return !commits.isEmpty() && matches(revision, commits.get(0).hash()) ? commits.get(0).hash() : null;
    }

    private static String verifiedRevision(String revision, String candidate) throws IOException {
        if (isFullGitObjectId(revision)) return revision;
        if ((revision == null || revision.isBlank()) && isFullGitObjectId(candidate)) return candidate;
        if (isAbbreviated(revision) && matches(revision, candidate)) return candidate;
        throw new IOException("Could not resolve pinned Bitbucket revision");
    }

    private static boolean isAbbreviated(String revision) {
        return revision != null && revision.matches("(?i)[0-9a-f]{7,39}");
    }

    private static boolean matches(String revision, String candidate) {
        return isFullGitObjectId(candidate) && candidate.regionMatches(true, 0, revision, 0, revision.length());
    }

    @Override
    public EVcsProvider getProvider() {
        return EVcsProvider.BITBUCKET_CLOUD;
    }
}
