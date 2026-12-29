package org.rostilos.codecrow.analysisengine.service.branch;

import org.rostilos.codecrow.commitgraph.dag.CommitRangeContext;
import org.rostilos.codecrow.analysisengine.dto.request.processor.BranchProcessRequest;
import org.rostilos.codecrow.analysisengine.processor.VcsRepoInfoImpl;
import org.rostilos.codecrow.core.model.branch.Branch;
import org.rostilos.codecrow.vcsclient.VcsClient;
import org.rostilos.codecrow.vcsclient.VcsRateLimitException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.List;

@Service
public class BranchDiffFetcher {
    private static final Logger log = LoggerFactory.getLogger(BranchDiffFetcher.class);

    public String fetchDiff(BranchProcessRequest request, Branch existingBranch,
                            CommitRangeContext rangeCtx, VcsClient client,
                            VcsRepoInfoImpl vcsRepoInfoImpl,
                            Long prNumber, List<String> unanalyzedCommits) throws IOException {

        String lastSuccessfulCommit = existingBranch != null
                ? existingBranch.getLastSuccessfulCommitHash() : null;
        String rawDiff;
        if (prNumber != null) {
            try {
                rawDiff = client.getMergedPullRequestDiff(vcsRepoInfoImpl.workspace(), vcsRepoInfoImpl.repoSlug(),
                        prNumber, lastSuccessfulCommit, request.getCommitHash());
                if (rawDiff != null && !rawDiff.isBlank()) return rawDiff;
            } catch (IOException e) {
                VcsRateLimitException.rethrowIfRateLimited(e);
                if (Thread.currentThread().isInterrupted()) throw e;
                log.warn("PR #{} diff unavailable, using branch diff: {}", prNumber, e.getMessage());
            }
        }

        // Without a previous baseline, aggregating history could include the entire repository.
        if (lastSuccessfulCommit == null) {
            return client.getCommitDiff(vcsRepoInfoImpl.workspace(), vcsRepoInfoImpl.repoSlug(), request.getCommitHash());
        }

        // Tier 1: Range diff from lastKnownHeadCommit (for direct pushes / no PR context)
        rawDiff = tryDagDiff(rangeCtx, request, client, vcsRepoInfoImpl, unanalyzedCommits);

        // Tier 2: Range diff from lastSuccessfulCommit
        if (rawDiff == null && !java.util.Objects.equals(lastSuccessfulCommit, rangeCtx.getDiffBase())) {
            rawDiff = tryDeltaDiff(lastSuccessfulCommit, request, client, vcsRepoInfoImpl);
        }

        // Tier 2.5: Aggregate individual commit diffs when range diff failed.
        if (rawDiff == null && !unanalyzedCommits.isEmpty()) {
            rawDiff = tryAggregatedCommitDiffs(unanalyzedCommits, client, vcsRepoInfoImpl);
        }

        // Tier 3: Single commit diff (last resort)
        if (rawDiff == null) {
            rawDiff = client.getCommitDiff(
                    vcsRepoInfoImpl.workspace(), vcsRepoInfoImpl.repoSlug(), request.getCommitHash());
            log.info("Fetched commit {} diff for branch analysis (last resort)",
                    request.getCommitHash());
        }

        return rawDiff;
    }

    private String tryDagDiff(CommitRangeContext rangeCtx, BranchProcessRequest request,
                              VcsClient client,
                              VcsRepoInfoImpl vcsRepoInfoImpl, List<String> unanalyzedCommits) throws IOException {
        if (rangeCtx.getDiffBase() == null || request.getCommitHash() == null
                || rangeCtx.getDiffBase().equals(request.getCommitHash())) {
            return null;
        }
        try {
            String diff = client.getCommitRangeDiff(
                    vcsRepoInfoImpl.workspace(), vcsRepoInfoImpl.repoSlug(),
                    rangeCtx.getDiffBase(), request.getCommitHash());
            if (diff != null && diff.isBlank()) {
                log.info("Range diff ({}..{}) returned empty (likely merge commit) — falling through",
                        shortHash(rangeCtx.getDiffBase()), shortHash(request.getCommitHash()));
                return null;
            }
            log.info("Fetched range diff ({}..{}) — covers {} unanalyzed commits",
                    shortHash(rangeCtx.getDiffBase()), shortHash(request.getCommitHash()),
                    unanalyzedCommits.size());
            return diff;
        } catch (IOException e) {
            VcsRateLimitException.rethrowIfRateLimited(e);
            log.warn("Range diff failed (base {} may be unreachable), falling back: {}",
                    shortHash(rangeCtx.getDiffBase()), e.getMessage());
            return null;
        }
    }

    private String tryDeltaDiff(String lastSuccessfulCommit, BranchProcessRequest request,
                                VcsClient client,
                                VcsRepoInfoImpl vcsRepoInfoImpl) throws IOException {
        if (lastSuccessfulCommit == null || lastSuccessfulCommit.equals(request.getCommitHash())) {
            return null;
        }
        try {
            String diff = client.getCommitRangeDiff(
                    vcsRepoInfoImpl.workspace(), vcsRepoInfoImpl.repoSlug(),
                    lastSuccessfulCommit, request.getCommitHash());
            if (diff != null && diff.isBlank()) {
                log.info("Delta diff ({}..{}) returned empty — falling through to next tier",
                        shortHash(lastSuccessfulCommit), shortHash(request.getCommitHash()));
                return null;
            }
            log.info("Fetched delta diff ({}..{}) for branch analysis — captures all changes since last success",
                    shortHash(lastSuccessfulCommit), shortHash(request.getCommitHash()));
            return diff;
        } catch (IOException e) {
            VcsRateLimitException.rethrowIfRateLimited(e);
            log.warn("Delta diff failed (base commit {} may no longer exist), falling back: {}",
                    shortHash(lastSuccessfulCommit), e.getMessage());
            return null;
        }
    }

    private String tryAggregatedCommitDiffs(List<String> unanalyzedCommits,
                                            VcsClient client, VcsRepoInfoImpl vcsRepoInfoImpl) throws IOException {
        int maxCommits = Math.min(unanalyzedCommits.size(), 50);
        log.info("Range diff unavailable — aggregating individual diffs for {} of {} unanalyzed commits",
                maxCommits, unanalyzedCommits.size());

        StringBuilder aggregatedDiff = new StringBuilder();
        int fetchedCount = 0;

        for (int i = 0; i < maxCommits; i++) {
            String hash = unanalyzedCommits.get(i);
            try {
                String commitDiff = client.getHistoryCommitDiff(
                        vcsRepoInfoImpl.workspace(), vcsRepoInfoImpl.repoSlug(), hash);
                if (commitDiff != null && !commitDiff.isBlank()) {
                    aggregatedDiff.append(commitDiff);
                    if (!commitDiff.endsWith("\n")) {
                        aggregatedDiff.append("\n");
                    }
                    fetchedCount++;
                }
            } catch (Exception e) {
                VcsRateLimitException.rethrowIfRateLimited(e);
                log.warn("Failed to fetch diff for commit {} (skipping): {}",
                        shortHash(hash), e.getMessage());
            }
        }

        if (fetchedCount > 0) {
            String result = aggregatedDiff.toString();
            log.info("Aggregated {} individual commit diffs ({} chars) as fallback for empty range diff",
                    fetchedCount, result.length());
            return result;
        }
        return null;
    }

    private static String shortHash(String hash) {
        return hash != null ? hash.substring(0, Math.min(7, hash.length())) : "null";
    }
}
