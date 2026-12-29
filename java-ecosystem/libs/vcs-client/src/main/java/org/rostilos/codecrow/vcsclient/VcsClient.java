package org.rostilos.codecrow.vcsclient;

import org.rostilos.codecrow.vcsclient.model.*;
import org.rostilos.codecrow.core.model.pullrequest.PullRequestState;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

/**
 * Generic VCS client interface.
 * Provider-specific implementations (BitbucketCloudClient, GitHubClient, etc.)
 * implement this interface to provide consistent access to VCS functionality.
 */
public interface VcsClient {

    /**
     * Validate that the connection is working (e.g., token is valid).
     * @return true if the connection is valid
     */
    boolean validateConnection() throws IOException;

    /**
     * List workspaces/organizations the authenticated user has access to.
     * @return list of VCS workspaces
     */
    List<VcsWorkspace> listWorkspaces() throws IOException;

    /**
     * List repositories in a workspace/organization.
     * @param workspaceId the external workspace/org ID
     * @param page page number (1-based)
     * @return paginated repository list
     */
    VcsRepositoryPage listRepositories(String workspaceId, int page) throws IOException;

    /**
     * Search repositories in a workspace/organization.
     * @param workspaceId the external workspace/org ID
     * @param query search query
     * @param page page number (1-based)
     * @return paginated repository list
     */
    VcsRepositoryPage searchRepositories(String workspaceId, String query, int page) throws IOException;

    /**
     * Get details of a specific repository.
     * @param workspaceId the external workspace/org ID
     * @param repoIdOrSlug the repository ID or slug
     * @return repository details
     */
    VcsRepository getRepository(String workspaceId, String repoIdOrSlug) throws IOException;

    /**
     * Create or update a webhook for a repository.
     * @param workspaceId the external workspace/org ID
     * @param repoIdOrSlug the repository ID or slug
     * @param targetUrl the webhook target URL
     * @param events list of events to subscribe to
     * @return the webhook ID
     */
    String ensureWebhook(String workspaceId, String repoIdOrSlug, String targetUrl, List<String> events) throws IOException;

    /**
     * Delete a webhook from a repository.
     * @param workspaceId the external workspace/org ID
     * @param repoIdOrSlug the repository ID or slug
     * @param webhookId the webhook ID to delete
     */
    void deleteWebhook(String workspaceId, String repoIdOrSlug, String webhookId) throws IOException;

    /**
     * List webhooks for a repository.
     * @param workspaceId the external workspace/org ID
     * @param repoIdOrSlug the repository ID or slug
     * @return list of webhooks
     */
    List<VcsWebhook> listWebhooks(String workspaceId, String repoIdOrSlug) throws IOException;

    /**
     * Get the authenticated user's information.
     * @return user info
     */
    VcsUser getCurrentUser() throws IOException;

    /**
     * Get a workspace/organization by ID.
     * @param workspaceId the external workspace/org ID
     * @return workspace info
     */
    VcsWorkspace getWorkspace(String workspaceId) throws IOException;

    /**
     * Get the default branch name for a repository.
     * @param workspaceId the external workspace/org ID
     * @param repoIdOrSlug the repository ID or slug
     * @return default branch name
     */
    default String getDefaultBranch(String workspaceId, String repoIdOrSlug) throws IOException {
        VcsRepository repo = getRepository(workspaceId, repoIdOrSlug);
        return repo != null ? repo.defaultBranch() : null;
    }

    /**
     * Set a repository variable (for CI/CD integration).
     * Optional operation - may not be supported by all providers.
     * @param workspaceId the external workspace/org ID
     * @param repoIdOrSlug the repository ID or slug
     * @param key variable key
     * @param value variable value
     * @param isSecret whether the variable is a secret
     */
    default void setRepoVariable(String workspaceId, String repoIdOrSlug, String key, String value, boolean isSecret) throws IOException {
        throw new UnsupportedOperationException("Repository variables not supported by this provider");
    }

    /**
     * Get the count of repositories in a workspace.
     * @param workspaceId the external workspace/org ID
     * @return number of repositories
     */
    default int getRepositoryCount(String workspaceId) throws IOException {
        VcsRepositoryPage page = listRepositories(workspaceId, 1);
        return page.totalCount() != null ? page.totalCount() : page.items().size();
    }

    /**
     * Download repository archive as a ZIP file.
     * @param workspaceId the external workspace/org ID
     * @param repoIdOrSlug the repository ID or slug
     * @param branchOrCommit the branch name or commit hash to download
     * @return byte array containing the ZIP archive
     * @deprecated Use {@link #downloadRepositoryArchiveToFile} for large repositories to avoid OOM
     */
    @Deprecated
    byte[] downloadRepositoryArchive(String workspaceId, String repoIdOrSlug, String branchOrCommit) throws IOException;

    /**
     * Download repository archive to a file (streaming, memory-efficient).
     * @param workspaceId the external workspace/org ID
     * @param repoIdOrSlug the repository ID or slug
     * @param branchOrCommit the branch name or commit hash to download
     * @param targetFile the file to write the archive to
     * @return the number of bytes downloaded
     */
    long downloadRepositoryArchiveToFile(String workspaceId, String repoIdOrSlug, String branchOrCommit, java.nio.file.Path targetFile) throws IOException;

    /**
     * Get raw file content from repository.
     * @param workspaceId the external workspace/org ID
     * @param repoIdOrSlug the repository ID or slug
     * @param filePath path to the file in the repository
     * @param branchOrCommit branch name or commit hash
     * @return file content as string
     */
    String getFileContent(String workspaceId, String repoIdOrSlug, String filePath, String branchOrCommit) throws IOException;

    /** Resolve the common ancestor of two pinned revisions; unavailable is not an empty repository. */
    default String getMergeBase(String workspaceId, String repoIdOrSlug, String baseCommit, String headCommit) throws IOException {
        throw new IOException("Merge-base lookup is unavailable for this provider");
    }

    /**
     * List every regular repository file at a pinned commit snapshot.
     * Symbolic links and submodule/subrepository entries are not regular
     * files for this inventory.
     *
     * <p>The result must be complete. Implementations must throw instead of
     * returning a truncated inventory when the provider or {@code maxFiles}
     * cannot represent the whole tree. Callers use this only as optional
     * deterministic enrichment and can then fall back to narrower evidence.</p>
     *
     * @param workspaceId the external workspace/org ID
     * @param repoIdOrSlug the repository ID or slug
     * @param commit immutable commit-object hash
     * @param maxFiles maximum complete inventory size accepted by the caller
     * @return normalized repository-relative regular-file paths
     */
    default List<String> listRepositoryFiles(
            String workspaceId,
            String repoIdOrSlug,
            String commit,
            int maxFiles
    ) throws IOException {
        throw new UnsupportedOperationException(
                "Complete repository file listing is not supported by this provider");
    }

    /**
     * Get the latest commit hash for a branch.
     * @param workspaceId the external workspace/org ID
     * @param repoIdOrSlug the repository ID or slug
     * @param branchName branch name
     * @return commit hash
     */
    String getLatestCommitHash(String workspaceId, String repoIdOrSlug, String branchName) throws IOException;

    /**
     * Get provider-neutral pull/merge request metadata.
     */
    VcsPullRequest getPullRequest(
            String workspaceId,
            String repoIdOrSlug,
            long pullRequestNumber
    ) throws IOException;

    /**
     * Get the comments that belong to the conversation containing a triggering
     * pull-request comment. Providers without native threads may return an
     * empty list; interactive answering must remain usable without enrichment.
     *
     * @param triggeringCommentId comment that triggered the interaction
     * @param parentOrThreadId provider parent-comment or discussion identifier
     * @param inlineComment whether the trigger belongs to a diff discussion
     */
    default List<VcsPullRequestComment> getPullRequestCommentThread(
            String workspaceId,
            String repoIdOrSlug,
            long pullRequestNumber,
            String triggeringCommentId,
            String parentOrThreadId,
            boolean inlineComment
    ) throws IOException {
        return List.of();
    }

    /**
     * Get the complete unified diff for a pull/merge request.
     */
    String getPullRequestDiff(
            String workspaceId,
            String repoIdOrSlug,
            long pullRequestNumber
    ) throws IOException;

    /** A merge event can also identify the exact target branch transition. */
    default String getMergedPullRequestDiff(String workspace, String repo, long number,
                                             String previous, String head) throws IOException {
        return getPullRequestDiff(workspace, repo, number);
    }

    /**
     * Get the unified diff for one commit.
     */
    String getCommitDiff(
            String workspaceId,
            String repoIdOrSlug,
            String commitHash
    ) throws IOException;

    /** Optional history evidence may require an already acquired local object. Core diffs use getCommitDiff. */
    default String getHistoryCommitDiff(String workspace, String repo, String hash) throws IOException {
        return getCommitDiff(workspace, repo, hash);
    }

    /**
     * Get the unified diff between two commits.
     */
    String getCommitRangeDiff(
            String workspaceId,
            String repoIdOrSlug,
            String baseCommitHash,
            String headCommitHash
    ) throws IOException;

    /**
     * Check whether a path exists at a branch or commit.
     */
    boolean fileExists(
            String workspaceId,
            String repoIdOrSlug,
            String branchOrCommit,
            String filePath
    ) throws IOException;

    /**
     * Find the pull/merge request associated with a commit.
     */
    Long findPullRequestForCommit(
            String workspaceId,
            String repoIdOrSlug,
            String commitHash
    ) throws IOException;

    /**
     * Return the current CodeCrow lifecycle state for a pull/merge request.
     */
    default Optional<PullRequestState> getPullRequestState(
            String workspaceId,
            String repoIdOrSlug,
            long pullRequestNumber
    ) throws IOException {
        VcsPullRequest pullRequest = getPullRequest(workspaceId, repoIdOrSlug, pullRequestNumber);
        if (pullRequest == null || pullRequest.state() == null) {
            return Optional.empty();
        }
        if (pullRequest.merged()) {
            return Optional.of(PullRequestState.MERGED);
        }
        return pullRequestState(pullRequest.state());
    }

    static Optional<PullRequestState> pullRequestState(String state) {
        return switch (state.toLowerCase(java.util.Locale.ROOT)) {
            case "open", "opened" -> Optional.of(PullRequestState.OPEN);
            case "closed", "declined", "superseded" -> Optional.of(PullRequestState.DECLINED);
            case "merged" -> Optional.of(PullRequestState.MERGED);
            default -> Optional.empty();
        };
    }

    /** Empty optional means this provider only supports individual state reads. */
    default Optional<java.util.Map<Long, PullRequestState>> getPullRequestStates(
            String workspace, String repo, List<Long> numbers) throws IOException {
        return Optional.empty();
    }

    /**
     * Get the commit history for a branch or commit.
     * @param workspaceId the external workspace/org ID
     * @param repoIdOrSlug the repository ID or slug
     * @param branchOrCommit branch name or commit hash
     * @param limit maximum number of commits to return
     * @return list of commits
     */
    default List<VcsCommit> getCommitHistory(String workspaceId, String repoIdOrSlug, String branchOrCommit, int limit) throws IOException {
        throw new UnsupportedOperationException("Commit history not supported by this provider");
    }

    /** Newest first, including the boundary when it is reachable within the requested window. */
    default List<VcsCommit> getCommitHistoryUntil(String workspace, String repo, String head,
                                                  String boundary, int limit) throws IOException {
        return getCommitHistory(workspace, repo, head, limit);
    }

    /**
     * List branches in a repository.
     * @param workspaceId the external workspace/org ID
     * @param repoIdOrSlug the repository ID or slug
     * @return list of branch names
     */
    List<String> listBranches(String workspaceId, String repoIdOrSlug) throws IOException;
    
    /**
     * List branches in a repository with search/filter support.
     * @param workspaceId the external workspace/org ID
     * @param repoIdOrSlug the repository ID or slug
     * @param search optional search query to filter branch names (null for all)
     * @param limit maximum number of results to return (0 for unlimited)
     * @return list of branch names matching the search criteria
     */
    default List<String> listBranches(String workspaceId, String repoIdOrSlug, String search, int limit) throws IOException {
        List<String> allBranches = listBranches(workspaceId, repoIdOrSlug);
        
        if (search != null && !search.isEmpty()) {
            String searchLower = search.toLowerCase();
            allBranches = allBranches.stream()
                .filter(b -> b.toLowerCase().contains(searchLower))
                .toList();
        }
        
        if (limit > 0 && allBranches.size() > limit) {
            return allBranches.subList(0, limit);
        }
        
        return allBranches;
    }
    
    /**
     * Get collaborators/members with access to a repository.
     * Returns users with their permission levels.
     * @param workspaceId the external workspace/org ID
     * @param repoIdOrSlug the repository ID or slug
     * @return list of collaborators with permissions
     */
    default List<VcsCollaborator> getRepositoryCollaborators(String workspaceId, String repoIdOrSlug) throws IOException {
        throw new UnsupportedOperationException("Repository collaborators not supported by this provider");
    }
    
    /**
     * Get the diff between two branches.
     * Used for multi-branch indexing that captures differences between branches.
     * @param workspaceId the external workspace/org ID
     * @param repoIdOrSlug the repository ID or slug
     * @param baseBranch the base branch to compare from (e.g., "main")
     * @param compareBranch the branch to compare (e.g., "release/1.0")
     * @return raw diff string in unified diff format
     */
    default String getBranchDiff(String workspaceId, String repoIdOrSlug, String baseBranch, String compareBranch) throws IOException {
        throw new UnsupportedOperationException("Branch diff not supported by this provider");
    }
    
    /**
     * Batch fetch file contents from repository.
     * Implementations should use provider-optimal strategies:
     * - GitHub: GraphQL batch query
     * - Bitbucket/GitLab: Parallel fetch with exponential backoff
     *
     * @param workspaceId the external workspace/org ID
     * @param repoIdOrSlug the repository ID or slug
     * @param filePaths list of file paths to fetch
     * @param branchOrCommit branch name or commit hash
     * @param maxFileSizeBytes maximum file size to fetch (skip larger files)
     * @return map of path -> content (missing/skipped files not in map)
     */
    default java.util.Map<String, String> getFileContents(
            String workspaceId, 
            String repoIdOrSlug, 
            List<String> filePaths, 
            String branchOrCommit,
            int maxFileSizeBytes
    ) throws IOException {
        java.util.Map<String, String> results = new java.util.HashMap<>();
        for (String path : filePaths) {
            if (Thread.currentThread().isInterrupted()) {
                throw new java.io.InterruptedIOException("VCS file acquisition cancelled");
            }
            try {
                String content = getFileContent(workspaceId, repoIdOrSlug, path, branchOrCommit);
                if (content != null && content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= maxFileSizeBytes) {
                    results.put(path, content);
                }
            } catch (IOException e) {
                VcsRateLimitException.rethrowIfRateLimited(e);
                if (e instanceof java.io.InterruptedIOException) throw e;
                org.slf4j.LoggerFactory.getLogger(VcsClient.class)
                        .warn("VCS file content unavailable for {}: {}", path, e.getMessage());
            }
        }
        return results;
    }
}
