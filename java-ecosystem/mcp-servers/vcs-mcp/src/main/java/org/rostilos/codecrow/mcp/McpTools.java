package org.rostilos.codecrow.mcp;

import org.rostilos.codecrow.plugins.RepositoryFileScope;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.rostilos.codecrow.mcp.bitbucket.cloud.BitbucketCloudClientAdapter;
import org.rostilos.codecrow.mcp.bitbucket.cloud.model.BitbucketBranchingModel;
import org.rostilos.codecrow.mcp.bitbucket.cloud.model.BitbucketBranchingModelSettings;
import org.rostilos.codecrow.mcp.bitbucket.cloud.model.BitbucketProjectBranchingModel;
import org.rostilos.codecrow.mcp.filter.LargeContentFilter;
import org.rostilos.codecrow.mcp.generic.LocalRepoClient;
import org.rostilos.codecrow.mcp.generic.VcsMcpClient;
import org.rostilos.codecrow.mcp.generic.VcsMcpClientFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class McpTools {
    private static final int MAX_SOURCE_WINDOW_LINES = 401;
    static final String LOCAL_REPO_PATH_PROPERTY = "local.repo.path";
    static final String LOCAL_REPO_TARGET_BRANCH_PROPERTY = "local.repo.targetBranch";
    static final String LOCAL_REPO_REVISION_PROPERTY = "local.repo.revision";
    static final String LOCAL_REVIEW_OVERLAY_PATH_PROPERTY = "local.review.overlay.path";
    static final String LOCAL_MCP_ONLY_PROPERTY = "local.mcp.only";
    static final String WORKSPACE_PROPERTY = "workspace";
    static final String REPO_SLUG_PROPERTY = "repo.slug";
    private final VcsMcpClientFactory vcsMcpClientFactory;
    private VcsMcpClient vcsClient = null;
    private VcsMcpClient localVcsClient = null;
    private boolean localVcsClientResolved;
    private final LargeContentFilter largeContentFilter;
    private static final Logger LOGGER = LoggerFactory.getLogger(McpTools.class);

    public McpTools(VcsMcpClientFactory vcsMcpClientFactory) {
        this.vcsMcpClientFactory = vcsMcpClientFactory;
        this.largeContentFilter = new LargeContentFilter();
    }

    public Object execute(String toolName, Map<String, Object> arguments) throws IOException {
        switch (toolName) {
            case "listRepositories":
                return listRepositories(
                        (String) arguments.get("workspace"),
                        (Integer) arguments.get("limit")
                );
            case "getRepository":
                return getRepository(
                        (String) arguments.get("workspace"),
                        (String) arguments.get("repoSlug")
                );
            case "getPullRequests":
                return getPullRequests(
                        (String) arguments.get("workspace"),
                        (String) arguments.get("repoSlug"),
                        (String) arguments.get("state"),
                        (Integer) arguments.get("limit")
                );
            case "createPullRequest":
                return createPullRequest(
                        (String) arguments.get("workspace"),
                        (String) arguments.get("repoSlug"),
                        (String) arguments.get("title"),
                        (String) arguments.get("description"),
                        (String) arguments.get("sourceBranch"),
                        (String) arguments.get("targetBranch"),
                        (List<String>) arguments.get("reviewers")
                );
            case "getPullRequest":
                return getPullRequest(
                        (String) arguments.get("workspace"),
                        (String) arguments.get("repoSlug"),
                        (String) arguments.get("pullRequestId")
                );
            case "updatePullRequest":
                return updatePullRequest(
                        (String) arguments.get("workspace"),
                        (String) arguments.get("repoSlug"),
                        (String) arguments.get("pullRequestId"),
                        (String) arguments.get("title"),
                        (String) arguments.get("description")
                );
            case "getPullRequestActivity":
                return getPullRequestActivity(
                        (String) arguments.get("workspace"),
                        (String) arguments.get("repoSlug"),
                        (String) arguments.get("pullRequestId")
                );
            case "approvePullRequest":
                return approvePullRequest(
                        (String) arguments.get("workspace"),
                        (String) arguments.get("repoSlug"),
                        (String) arguments.get("pullRequestId")
                );
            case "unapprovePullRequest":
                return unapprovePullRequest(
                        (String) arguments.get("workspace"),
                        (String) arguments.get("repoSlug"),
                        (String) arguments.get("pullRequestId")
                );
            case "declinePullRequest":
                return declinePullRequest(
                        (String) arguments.get("workspace"),
                        (String) arguments.get("repoSlug"),
                        (String) arguments.get("pullRequestId"),
                        (String) arguments.get("message")
                );
            case "mergePullRequest":
                return mergePullRequest(
                        (String) arguments.get("workspace"),
                        (String) arguments.get("repoSlug"),
                        (String) arguments.get("pullRequestId"),
                        (String) arguments.get("message"),
                        (String) arguments.get("strategy")
                );
            case "getPullRequestComments":
                return getPullRequestComments(
                        (String) arguments.get("workspace"),
                        (String) arguments.get("repoSlug"),
                        (String) arguments.get("pullRequestId")
                );
            case "getPullRequestDiff":
                return getPullRequestDiff(
                        (String) arguments.get("workspace"),
                        (String) arguments.get("repoSlug"),
                        (String) arguments.get("pullRequestId")
                );
            case "getPullRequestCommits":
                return getPullRequestCommits(
                        (String) arguments.get("workspace"),
                        (String) arguments.get("repoSlug"),
                        (String) arguments.get("pullRequestId")
                );
            case "getRepositoryBranchingModel":
                return getRepositoryBranchingModel(
                        (String) arguments.get("workspace"),
                        (String) arguments.get("repoSlug")
                );
            case "getRepositoryBranchingModelSettings":
                return getRepositoryBranchingModelSettings(
                        (String) arguments.get("workspace"),
                        (String) arguments.get("repoSlug")
                );
            case "updateRepositoryBranchingModelSettings":
                return updateRepositoryBranchingModelSettings(
                        (String) arguments.get("workspace"),
                        (String) arguments.get("repoSlug"),
                        (Map<String, Object>) arguments.get("development"),
                        (Map<String, Object>) arguments.get("production"),
                        (List<Map<String, Object>>) arguments.get("branchTypes")
                );
            case "getEffectiveRepositoryBranchingModel":
                return getEffectiveRepositoryBranchingModel(
                        (String) arguments.get("workspace"),
                        (String) arguments.get("repoSlug")
                );
            case "getProjectBranchingModel":
                return getProjectBranchingModel(
                        (String) arguments.get("workspace"),
                        (String) arguments.get("projectKey")
                );
            case "getProjectBranchingModelSettings":
                return getProjectBranchingModelSettings(
                        (String) arguments.get("workspace"),
                        (String) arguments.get("projectKey")
                );
            case "updateProjectBranchingModelSettings":
                return updateProjectBranchingModelSettings(
                        (String) arguments.get("workspace"),
                        (String) arguments.get("projectKey"),
                        (Map<String, Object>) arguments.get("development"),
                        (Map<String, Object>) arguments.get("production"),
                        (List<Map<String, Object>>) arguments.get("branchTypes")
                );

            case "getBranchFileContent":
                return getBranchFileContent(
                        (String) arguments.get("workspace"),
                        (String) arguments.get("repoSlug"),
                        (String) arguments.get("branch"),
                        (String) arguments.get("filePath"),
                        integerArgument(arguments.get("startLine")),
                        integerArgument(arguments.get("endLine"))
                );
            case "searchReviewSource":
                try {
                    String workspace = (String) arguments.get("workspace");
                    String repo = (String) arguments.get("repoSlug");
                    requireRequestRepository(workspace, repo);
                    if (getVcsClient(true) instanceof LocalRepoClient local) {
                        return local.searchReviewSource(workspace, repo, (String) arguments.get("literal"),
                                (String) arguments.get("prefix"), (String) arguments.get("fromPath"),
                                integerArgument(arguments.get("fromLine")));
                    }
                    return Map.of("error", "Request-bound proposed tree unavailable");
                } catch (IOException failure) {
                    return Map.of("error", failure.getMessage());
                }
            case "getReviewFileContent":
                return getReviewFileContent(
                        (String) arguments.get("workspace"),
                        (String) arguments.get("repoSlug"),
                        (String) arguments.get("filePath"),
                        integerArgument(arguments.get("startLine")),
                        integerArgument(arguments.get("endLine")),
                        (List<String>) arguments.get("contextSuppliedPaths")
                );
            case "getRootDirectory":
                return getRootDirectory(
                        (String) arguments.get("workspace"),
                        (String) arguments.get("projectKey"),
                        (String) arguments.get("branch")
                );
            case "getDirectoryByPath":
                return getDirectoryByPath(
                        (String) arguments.get("workspace"),
                        (String) arguments.get("projectKey"),
                        (String) arguments.get("branch"),
                        (String) arguments.get("dirPath")
                );
            default:
                throw new IllegalArgumentException("Unknown tool: " + toolName);
        }
    }

    private synchronized VcsMcpClient getVcsClient() throws IOException {
        if (localMcpOnly()) {
            throw new IOException(
                    "Provider-backed VCS tools are disabled for this local-only MCP request");
        }
        if (vcsClient == null) {
            vcsClient = vcsMcpClientFactory.createClient();
        }
        return vcsClient;
    }

    private synchronized VcsMcpClient getVcsClient(
            boolean callerToolLocalModeSupported
    ) throws IOException {
        if (!callerToolLocalModeSupported) {
            return getVcsClient();
        }
        if (!localVcsClientResolved) {
            localVcsClientResolved = true;
            String localRepoPath = System.getProperty(LOCAL_REPO_PATH_PROPERTY);
            String targetBranch = System.getProperty(LOCAL_REPO_TARGET_BRANCH_PROPERTY);
            String targetRevision = System.getProperty(LOCAL_REPO_REVISION_PROPERTY);
            if (localRepoPath != null
                    && !localRepoPath.isBlank()
                    && ((targetBranch != null && !targetBranch.isBlank())
                    || (targetRevision != null && !targetRevision.isBlank()))) {
                try {
                    localVcsClient = new LocalRepoClient(
                            this::getVcsClient,
                            localRepoPath,
                            System.getProperty(WORKSPACE_PROPERTY),
                            System.getProperty(REPO_SLUG_PROPERTY),
                            targetBranch,
                            targetRevision,
                            System.getProperty(LOCAL_REVIEW_OVERLAY_PATH_PROPERTY));
                    LOGGER.info(
                            "Local repository MCP reads enabled for target branch={} revision={} path={}",
                            targetBranch,
                            targetRevision,
                            localRepoPath);
                } catch (IOException | RuntimeException localRepositoryFailure) {
                    if (localMcpOnly()) {
                        LOGGER.warn(
                                "Local repository MCP reads unavailable and provider fallback is disabled: {}",
                                localRepositoryFailure.getMessage());
                    } else {
                        LOGGER.warn(
                                "Local repository MCP reads unavailable; using provider-backed VCS tools: {}",
                                localRepositoryFailure.getMessage());
                    }
                }
            }
        }
        if (localVcsClient != null) {
            return localVcsClient;
        }
        if (localMcpOnly()) {
            throw new IOException(
                    "Local repository MCP reads are unavailable and provider fallback is disabled");
        }
        return getVcsClient();
    }

    private static boolean localMcpOnly() {
        return Boolean.parseBoolean(
                System.getProperty(LOCAL_MCP_ONLY_PROPERTY, "false"));
    }

    private void requireRequestRepository(String workspace, String repoSlug) throws IOException {
        String expectedWorkspace = System.getProperty(WORKSPACE_PROPERTY);
        String expectedRepoSlug = System.getProperty(REPO_SLUG_PROPERTY);
        if ((expectedWorkspace != null && !expectedWorkspace.isBlank()
                && !expectedWorkspace.equals(workspace))
                || (expectedRepoSlug != null && !expectedRepoSlug.isBlank()
                && !expectedRepoSlug.equals(repoSlug))) {
            throw new IOException(
                    "Repository arguments do not match the request-bound repository");
        }
    }

    public Map<String, Object> listRepositories(String workspace, Integer limit) {
        try {
            List<Map<String, Object>> repositories = getVcsClient().listRepositories(workspace, limit);
            return Map.of("repositories", repositories);
        } catch (IOException e) {
            return Map.of("error", "Failed to list repositories: " + e.getMessage());
        }
    }

    public Map<String, Object> getRepository(String workspace, String repoSlug) {
        try {
            Map<String, Object> repository = getVcsClient().getRepository(workspace, repoSlug);
            return Map.of("repository", repository);
        } catch (IOException e) {
            return Map.of("error", "Failed to get repository: " + e.getMessage());
        }
    }

    public Map<String, Object> getPullRequests(String workspace, String repoSlug, String state, Integer limit) {
        try {
            List<Map<String, Object>> pullRequests = getVcsClient().getPullRequests(workspace, repoSlug, state, limit);
            return Map.of("pullRequests", pullRequests);
        } catch (IOException e) {
            return Map.of("error", "Failed to get pull requests: " + e.getMessage());
        }
    }

    public Map<String, Object> createPullRequest(String workspace, String repoSlug, String title, String description, String sourceBranch, String targetBranch, List<String> reviewers) {
        try {
            Map<String, Object> pullRequest = getVcsClient().createPullRequest(workspace, repoSlug, title, description, sourceBranch, targetBranch, reviewers);
            return Map.of("pullRequest", pullRequest);
        } catch (IOException e) {
            return Map.of("error", "Failed to create pull request: " + e.getMessage());
        }
    }

    public Map<String, Object> getPullRequest(String workspace, String repoSlug, String pullRequestId) {
        try {
            Map<String, Object> pullRequest = getVcsClient().getPullRequest(workspace, repoSlug, pullRequestId);
            return Map.of("pullRequest", pullRequest);
        } catch (IOException e) {
            return Map.of("error", "Failed to get pull request: " + e.getMessage());
        }
    }

    public Map<String, Object> updatePullRequest(String workspace, String repoSlug, String pullRequestId, String title, String description) {
        try {
            Map<String, Object> pullRequest = getVcsClient().updatePullRequest(workspace, repoSlug, pullRequestId, title, description);
            return Map.of("pullRequest", pullRequest);
        } catch (IOException e) {
            return Map.of("error", "Failed to update pull request: " + e.getMessage());
        }
    }

    public Map<String, Object> getPullRequestActivity(String workspace, String repoSlug, String pullRequestId) {
        try {
            Object activity = getVcsClient().getPullRequestActivity(workspace, repoSlug, pullRequestId);
            return Map.of("activity", activity);
        } catch (IOException e) {
            return Map.of("error", "Failed to get pull request activity: " + e.getMessage());
        }
    }

    public Map<String, Object> approvePullRequest(String workspace, String repoSlug, String pullRequestId) {
        try {
            Object result = getVcsClient().approvePullRequest(workspace, repoSlug, pullRequestId);
            return Map.of("result", result);
        } catch (IOException e) {
            return Map.of("error", "Failed to approve pull request: " + e.getMessage());
        }
    }

    public Map<String, Object> unapprovePullRequest(String workspace, String repoSlug, String pullRequestId) {
        try {
            Object result = getVcsClient().unapprovePullRequest(workspace, repoSlug, pullRequestId);
            return Map.of("result", result);
        } catch (IOException e) {
            return Map.of("error", "Failed to unapprove pull request: " + e.getMessage());
        }
    }

    public Map<String, Object> declinePullRequest(String workspace, String repoSlug, String pullRequestId, String message) {
        try {
            Object result = getVcsClient().declinePullRequest(workspace, repoSlug, pullRequestId, message);
            return Map.of("result", result);
        } catch (IOException e) {
            return Map.of("error", "Failed to decline pull request: " + e.getMessage());
        }
    }

    public Map<String, Object> mergePullRequest(String workspace, String repoSlug, String pullRequestId, String message, String strategy) {
        try {
            Object result = getVcsClient().mergePullRequest(workspace, repoSlug, pullRequestId, message, strategy);
            return Map.of("result", result);
        } catch (IOException e) {
            return Map.of("error", "Failed to merge pull request: " + e.getMessage());
        }
    }

    public Map<String, Object> getPullRequestComments(String workspace, String repoSlug, String pullRequestId) {
        try {
            Object comments = getVcsClient().getPullRequestComments(workspace, repoSlug, pullRequestId);
            return Map.of("comments", comments);
        } catch (IOException e) {
            return Map.of("error", "Failed to get pull request comments: " + e.getMessage());
        }
    }

    public Map<String, Object> getPullRequestDiff(String workspace, String repoSlug, String pullRequestId) {
        try {
            String diff = getVcsClient().getPullRequestDiff(workspace, repoSlug, pullRequestId);
            // Filter large files from diff to reduce token usage
            String filteredDiff = largeContentFilter.filterDiff(RepositoryFileScope.filterDiff(diff));
            return Map.of("diff", filteredDiff);
        } catch (IOException e) {
            return Map.of("error", "Failed to get pull request diff: " + e.getMessage());
        }
    }

    public Map<String, Object> getPullRequestCommits(String workspace, String repoSlug, String pullRequestId) {
        try {
            Object commits = getVcsClient().getPullRequestCommits(workspace, repoSlug, pullRequestId);
            return Map.of("commits", commits);
        } catch (IOException e) {
            return Map.of("error", "Failed to get pull request commits: " + e.getMessage());
        }
    }

    public Map<String, Object> getBranchFileContent(String workspace, String repoSlug, String branch, String filePath) {
        return getBranchFileContent(workspace, repoSlug, branch, filePath, null, null);
    }

    public Map<String, Object> getBranchFileContent(
            String workspace,
            String repoSlug,
            String branch,
            String filePath,
            Integer startLine,
            Integer endLine
    ) {
        try {
            requireRequestRepository(workspace, repoSlug);
            if (RepositoryFileScope.excludes(filePath)) return Map.of("excluded", true, "reason", "file_scope");
            String fileContent = getVcsClient(true).getBranchFileContent(workspace, repoSlug, branch, filePath);
            return formatFileContent(fileContent, startLine, endLine);
        } catch (IOException e) {
            return Map.of("error", "Failed to get branch file content: " + e.getMessage());
        }
    }

    public Map<String, Object> getReviewFileContent(
            String workspace,
            String repoSlug,
            String filePath,
            Integer startLine,
            Integer endLine
    ) {
        return getReviewFileContent(
                workspace,
                repoSlug,
                filePath,
                startLine,
                endLine,
                List.of());
    }

    public Map<String, Object> getReviewFileContent(
            String workspace,
            String repoSlug,
            String filePath,
            Integer startLine,
            Integer endLine,
            List<String> contextSuppliedPaths
    ) {
        try {
            requireRequestRepository(workspace, repoSlug);
            if (RepositoryFileScope.excludes(filePath)) return Map.of("excluded", true, "reason", "file_scope");
            if (startLine == null
                    && contextSuppliedPaths != null
                    && contextSuppliedPaths.stream().anyMatch(filePath::equals)) {
                return Map.of(
                        "error", "Complete current source is already supplied in the Stage 1 prompt; request a concrete bounded line range only when omitted or truncated context must be recovered",
                        "errorCode", "current_source_already_supplied",
                        "filePath", filePath);
            }
            VcsMcpClient client = getVcsClient(true);
            if (!(client instanceof LocalRepoClient localRepoClient)) {
                return Map.of("error", "Request-scoped proposed tree is unavailable");
            }

            LocalRepoClient.ReviewFileContent reviewFile =
                    localRepoClient.getReviewFileContent(workspace, repoSlug, filePath);
            Map<String, Object> response = new LinkedHashMap<>();
            if (reviewFile.exists()) {
                response.putAll(formatFileContent(
                        reviewFile.content(),
                        startLine,
                        endLine));
            } else {
                response.put("fileContent", "");
                response.put("startLine", 0);
                response.put("endLine", 0);
                response.put("totalLines", 0);
                response.put("completeFile", false);
            }
            response.put("filePath", reviewFile.filePath());
            response.put("exists", reviewFile.exists());
            response.put("changed", reviewFile.changed());
            response.put("deleted", reviewFile.deleted());
            response.put("unavailable", reviewFile.unavailable());
            response.put("source", reviewFile.source());
            if (reviewFile.reason() != null) {
                response.put("reason", reviewFile.reason());
            }
            return response;
        } catch (IOException e) {
            return Map.of("error", "Failed to get review file content: " + e.getMessage());
        }
    }

    private Map<String, Object> formatFileContent(
            String fileContent,
            Integer startLine,
            Integer endLine
    ) {
        if (startLine != null && startLine > 0) {
            return sourceWindow(fileContent, startLine, endLine);
        }

        boolean completeFile = fileContent != null;
        int totalLines = lineCount(fileContent);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("fileContent", completeFile ? fileContent : "");
        response.put("startLine", completeFile && totalLines > 0 ? 1 : 0);
        response.put("endLine", completeFile ? totalLines : 0);
        response.put("totalLines", totalLines);
        response.put("completeFile", completeFile);
        return response;
    }

    static Map<String, Object> sourceWindow(
            String content,
            int requestedStartLine,
            Integer requestedEndLine
    ) {
        if (content == null) {
            return Map.of("error", "File content is unavailable");
        }
        String[] lines = content.split("\\R", -1);
        int totalLines = lines.length;
        int startLine = Math.max(1, requestedStartLine);
        int requestedEnd = requestedEndLine != null && requestedEndLine >= startLine
                ? requestedEndLine
                : startLine;
        int windowLines = (int) Math.min(MAX_SOURCE_WINDOW_LINES, (long) requestedEnd - startLine + 1);
        boolean beyondEof = startLine > totalLines;
        if (beyondEof) {
            // Preserve useful exact source when an exploratory anchor overshoots EOF.
            startLine = Math.max(1, totalLines - windowLines + 1);
        }
        int endLine = (int) Math.min(totalLines, (long) startLine + windowLines - 1);
        String fileContent = String.join(
                "\n",
                java.util.Arrays.copyOfRange(lines, startLine - 1, endLine)
        );
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("fileContent", fileContent);
        response.put("startLine", startLine);
        response.put("endLine", endLine);
        response.put("totalLines", totalLines);
        response.put("completeFile", startLine == 1 && endLine == totalLines);
        if (beyondEof) {
            response.put("requestedStartLine", requestedStartLine);
            response.put("requestedEndLine", requestedEndLine);
            response.put("rangeAdjustment", "requested_start_beyond_eof");
        }
        return response;
    }

    private static int lineCount(String content) {
        return content == null ? 0 : content.split("\\R", -1).length;
    }

    private static Integer integerArgument(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String text) {
            try {
                return Integer.valueOf(text.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    public Map<String,Object> getRootDirectory(String workspace, String projectKey, String branch) {
        try {
            requireRequestRepository(workspace, projectKey);
            String rootDirectory = getVcsClient(true).getRootDirectory(workspace, projectKey, branch);
            return Map.of("rootDirectory", scopeDirectoryListing(rootDirectory));
        } catch (IOException e) {
            return Map.of("error", "Failed to get branch root repository tree: " + e.getMessage());
        }
    }

    public Map<String,Object> getDirectoryByPath(String workspace, String projectKey, String branch, String dirPath) {
        try {
            requireRequestRepository(workspace, projectKey);
            VcsMcpClient client = getVcsClient(true);
            boolean reviewBound = client instanceof LocalRepoClient local && local.hasReviewOverlay();
            String effectiveRef = branch;
            Map<String, Object> response = new LinkedHashMap<>();
            if (reviewBound) {
                // Proposed-tree discovery must not switch snapshots on a model-supplied ref.
                effectiveRef = System.getProperty(LOCAL_REPO_REVISION_PROPERTY);
                if (effectiveRef == null || effectiveRef.isBlank()) {
                    effectiveRef = System.getProperty(LOCAL_REPO_TARGET_BRANCH_PROPERTY);
                }
                response.put("source", "proposed-tree");
                response.put("requestedRef", branch);
                response.put("resolvedBaseRef", effectiveRef);
            }
            try {
                response.put("directoryContent", scopeDirectoryListing(client.getDirectoryByPath(
                        workspace, projectKey, effectiveRef, dirPath)));
            } catch (NoSuchFileException absentFromInventory) {
                if (!reviewBound) {
                    throw absentFromInventory;
                }
                response.put("directoryContent", "");
                response.put("status", "not_found");
                response.put("exists", false);
                response.put("reason", "No directory in the pinned target inventory or review overlay");
            }
            return response;
        } catch (IOException e) {
            return Map.of("error", "Failed to get branch directory content: " + e.getMessage());
        }
    }

    public Map<String, Object> getRepositoryBranchingModel(String workspace, String repoSlug) {
        try {
            VcsMcpClient client = getVcsClient();
            if (!"bitbucket".equals(client.getProviderType())) {
                return Map.of("error", "Branching model is only available for Bitbucket repositories");
            }
            BitbucketCloudClientAdapter adapter = (BitbucketCloudClientAdapter) client;
            BitbucketBranchingModel model = adapter.getUnderlyingClient().getRepositoryBranchingModel(workspace, repoSlug);
            return Map.of("branchingModel", model);
        } catch (IOException e) {
            return Map.of("error", "Failed to get repository branching model: " + e.getMessage());
        }
    }

    public Map<String, Object> getRepositoryBranchingModelSettings(String workspace, String repoSlug) {
        try {
            VcsMcpClient client = getVcsClient();
            if (!"bitbucket".equals(client.getProviderType())) {
                return Map.of("error", "Branching model settings are only available for Bitbucket repositories");
            }
            BitbucketCloudClientAdapter adapter = (BitbucketCloudClientAdapter) client;
            BitbucketBranchingModelSettings settings = adapter.getUnderlyingClient().getRepositoryBranchingModelSettings(workspace, repoSlug);
            return Map.of("branchingModelSettings", settings);
        } catch (IOException e) {
            return Map.of("error", "Failed to get repository branching model settings: " + e.getMessage());
        }
    }

    public Map<String, Object> updateRepositoryBranchingModelSettings(String workspace, String repoSlug, Map<String, Object> development, Map<String, Object> production, List<Map<String, Object>> branchTypes) {
        try {
            VcsMcpClient client = getVcsClient();
            if (!"bitbucket".equals(client.getProviderType())) {
                return Map.of("error", "Branching model settings are only available for Bitbucket repositories");
            }
            BitbucketCloudClientAdapter adapter = (BitbucketCloudClientAdapter) client;
            BitbucketBranchingModelSettings settings = adapter.getUnderlyingClient().updateRepositoryBranchingModelSettings(workspace, repoSlug, development, production, branchTypes);
            return Map.of("branchingModelSettings", settings);
        } catch (IOException e) {
            return Map.of("error", "Failed to update repository branching model settings: " + e.getMessage());
        }
    }

    public Map<String, Object> getEffectiveRepositoryBranchingModel(String workspace, String repoSlug) {
        try {
            VcsMcpClient client = getVcsClient();
            if (!"bitbucket".equals(client.getProviderType())) {
                return Map.of("error", "Branching model is only available for Bitbucket repositories");
            }
            BitbucketCloudClientAdapter adapter = (BitbucketCloudClientAdapter) client;
            BitbucketBranchingModel model = adapter.getUnderlyingClient().getEffectiveRepositoryBranchingModel(workspace, repoSlug);
            return Map.of("effectiveBranchingModel", model);
        } catch (IOException e) {
            return Map.of("error", "Failed to get effective repository branching model: " + e.getMessage());
        }
    }

    public Map<String, Object> getProjectBranchingModel(String workspace, String projectKey) {
        try {
            VcsMcpClient client = getVcsClient();
            if (!"bitbucket".equals(client.getProviderType())) {
                return Map.of("error", "Project branching model is only available for Bitbucket repositories");
            }
            BitbucketCloudClientAdapter adapter = (BitbucketCloudClientAdapter) client;
            BitbucketProjectBranchingModel model = adapter.getUnderlyingClient().getProjectBranchingModel(workspace, projectKey);
            return Map.of("branchingModel", model);
        } catch (IOException e) {
            return Map.of("error", "Failed to get project branching model: " + e.getMessage());
        }
    }

    public Map<String, Object> getProjectBranchingModelSettings(String workspace, String projectKey) {
        try {
            VcsMcpClient client = getVcsClient();
            if (!"bitbucket".equals(client.getProviderType())) {
                return Map.of("error", "Project branching model settings are only available for Bitbucket repositories");
            }
            BitbucketCloudClientAdapter adapter = (BitbucketCloudClientAdapter) client;
            BitbucketProjectBranchingModel settings = adapter.getUnderlyingClient().getProjectBranchingModelSettings(workspace, projectKey);
            return Map.of("branchingModelSettings", settings);
        } catch (IOException e) {
            return Map.of("error", "Failed to get project branching model settings: " + e.getMessage());
        }
    }

    public Map<String, Object> updateProjectBranchingModelSettings(String workspace, String projectKey, Map<String, Object> development, Map<String, Object> production, List<Map<String, Object>> branchTypes) {
        try {
            VcsMcpClient client = getVcsClient();
            if (!"bitbucket".equals(client.getProviderType())) {
                return Map.of("error", "Project branching model settings are only available for Bitbucket repositories");
            }
            BitbucketCloudClientAdapter adapter = (BitbucketCloudClientAdapter) client;
            BitbucketProjectBranchingModel settings = adapter.getUnderlyingClient().updateProjectBranchingModelSettings(workspace, projectKey, development, production, branchTypes);
            return Map.of("branchingModelSettings", settings);
        } catch (IOException e) {
            return Map.of("error", "Failed to update project branching model settings: " + e.getMessage());
        }
    }
    private static String scopeDirectoryListing(String listing) {
        if (listing == null) return "";
        try {
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            return mapper.writeValueAsString(RepositoryFileScope.filterRecords(mapper.readValue(listing, Object.class)));
        } catch (com.fasterxml.jackson.core.JsonProcessingException notJson) {
            return listing.lines().filter(line -> !RepositoryFileScope.excludes(line.strip()))
                    .collect(java.util.stream.Collectors.joining("\n"));
        }
    }

}
