package org.rostilos.codecrow.mcp.generic;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import org.rostilos.codecrow.plugins.RepositoryFileScope;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * Provider-neutral VCS client adapter that serves one pinned repository tree
 * from disk while delegating provider operations to the normal remote client.
 */
public final class LocalRepoClient implements VcsMcpClient {
    private static final String REVIEW_OVERLAY_MANIFEST = "manifest.json";
    private static final String REVIEW_OVERLAY_FILES = "files";
    private static final int DIRECTORY_ENTRY_LIMIT = 200;
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final Logger LOGGER = LoggerFactory.getLogger(LocalRepoClient.class);

    private volatile VcsMcpClient remoteClient;
    private final RemoteClientProvider remoteClientProvider;
    private final Path repoRoot;
    private final Path realRepoRoot;
    private final String expectedWorkspace;
    private final String expectedRepoSlug;
    private final String targetBranch;
    private final String targetRevision;
    private final ReviewOverlay reviewOverlay;
    private final String reviewOverlayFailure;

    public LocalRepoClient(
            VcsMcpClient remoteClient,
            String repoRootPath,
            String expectedWorkspace,
            String expectedRepoSlug,
            String targetBranch,
            String targetRevision
    ) throws IOException {
        this(
                () -> remoteClient,
                repoRootPath,
                expectedWorkspace,
                expectedRepoSlug,
                targetBranch,
                targetRevision,
                null);
        this.remoteClient = Objects.requireNonNull(remoteClient, "remoteClient");
    }

    public LocalRepoClient(
            VcsMcpClient remoteClient,
            String repoRootPath,
            String expectedWorkspace,
            String expectedRepoSlug,
            String targetBranch,
            String targetRevision,
            String reviewOverlayPath
    ) throws IOException {
        this(
                () -> remoteClient,
                repoRootPath,
                expectedWorkspace,
                expectedRepoSlug,
                targetBranch,
                targetRevision,
                reviewOverlayPath);
        this.remoteClient = Objects.requireNonNull(remoteClient, "remoteClient");
    }

    public LocalRepoClient(
            RemoteClientProvider remoteClientProvider,
            String repoRootPath,
            String expectedWorkspace,
            String expectedRepoSlug,
            String targetBranch,
            String targetRevision,
            String reviewOverlayPath
    ) throws IOException {
        this.remoteClientProvider = Objects.requireNonNull(
                remoteClientProvider, "remoteClientProvider");
        this.repoRoot = Path.of(repoRootPath).toAbsolutePath().normalize();
        if (!Files.isDirectory(repoRoot)) {
            throw new IOException("Local repository path is not a directory: " + repoRoot);
        }
        this.realRepoRoot = repoRoot.toRealPath();
        this.expectedWorkspace = Objects.requireNonNull(
                expectedWorkspace, "expectedWorkspace");
        this.expectedRepoSlug = Objects.requireNonNull(
                expectedRepoSlug, "expectedRepoSlug");
        this.targetBranch = targetBranch;
        this.targetRevision = targetRevision;
        ReviewOverlay resolvedOverlay = null;
        String overlayFailure = null;
        if (reviewOverlayPath != null && !reviewOverlayPath.isBlank()) {
            try {
                resolvedOverlay = ReviewOverlay.open(reviewOverlayPath);
            } catch (IOException | RuntimeException failure) {
                overlayFailure = failure.getMessage();
            }
        }
        this.reviewOverlay = resolvedOverlay;
        this.reviewOverlayFailure = overlayFailure;
    }

    private VcsMcpClient providerClient() throws IOException {
        VcsMcpClient client = remoteClient;
        if (client == null) {
            synchronized (this) {
                client = remoteClient;
                if (client == null) {
                    client = Objects.requireNonNull(
                            remoteClientProvider.get(), "remoteClientProvider result");
                    remoteClient = client;
                }
            }
        }
        return client;
    }

    @FunctionalInterface
    public interface RemoteClientProvider {
        VcsMcpClient get() throws IOException;
    }

    private boolean isRequestRepository(String workspace, String repoSlug) {
        return expectedWorkspace.equals(workspace)
                && expectedRepoSlug.equals(repoSlug);
    }

    private boolean isLocalRef(
            String workspace,
            String repoSlug,
            String branchOrRevision
    ) {
        if (branchOrRevision == null || branchOrRevision.isBlank()) {
            return false;
        }
        return isRequestRepository(workspace, repoSlug)
                && (branchOrRevision.equals(targetBranch)
                || branchOrRevision.equals(targetRevision));
    }

    private Path resolveExistingPath(String relativePath) throws IOException {
        String path = relativePath == null ? "" : relativePath;
        Path candidate = repoRoot.resolve(path).normalize();
        if (!candidate.startsWith(repoRoot)) {
            throw new IOException("Repository path escapes the local snapshot: " + path);
        }
        if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
            throw new NoSuchFileException(path);
        }
        Path realCandidate = candidate.toRealPath();
        if (!realCandidate.startsWith(realRepoRoot)) {
            throw new IOException("Repository path escapes the local snapshot: " + path);
        }
        return realCandidate;
    }

    private String readDirectory(String dirPath) throws IOException {
        String normalized = dirPath == null || dirPath.isBlank() || dirPath.equals(".")
                ? "" : normalizeRepositoryPath(dirPath);
        String prefix = normalized.isEmpty() ? "" : normalized + "/";
        if (reviewOverlay != null && reviewOverlay.changedFiles().stream().anyMatch(path ->
                !reviewOverlay.deletedFiles().contains(path)
                        && (normalized.equals(path) || normalized.startsWith(path + "/")))) {
            throw new IOException("Proposed repository path is not a directory: " + dirPath);
        }
        boolean deletedBasePath = reviewOverlay != null && reviewOverlay.deletedFiles().contains(normalized);
        TreeSet<String> names = new TreeSet<>();
        boolean localDirectoryExists = false;
        try {
            if (deletedBasePath) {
                // A deleted BASE file may become a directory in the overlay.
                throw new NoSuchFileException(normalized);
            }
            Path directory = resolveExistingPath(normalized);
            if (!Files.isDirectory(directory)) {
                throw new IOException("Repository path is not a directory: " + dirPath);
            }
            localDirectoryExists = true;
            try (var entries = Files.list(directory)) {
                entries.forEach(entry -> {
                    String name = entry.getFileName().toString();
                    // Every overlay leaf supersedes the BASE entry's type,
                    // including a directory replaced by an ordinary file.
                    if (reviewOverlay == null || !reviewOverlay.changedFiles().contains(prefix + name)) {
                        names.add(name + (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS) ? "/" : ""));
                    }
                });
            }
        } catch (NoSuchFileException absentFromSnapshot) {
            // A new directory may exist only in the proposed-tree overlay.
        }
        if (reviewOverlay != null) {
            for (String path : reviewOverlay.changedFiles()) {
                if (!path.startsWith(prefix) || reviewOverlay.deletedFiles().contains(path)) {
                    continue;
                }
                String child = path.substring(prefix.length());
                int separator = child.indexOf('/');
                names.add(separator < 0 ? child : child.substring(0, separator + 1));
            }
        }
        if (!localDirectoryExists && names.isEmpty()) {
            if (deletedBasePath) {
                throw new IOException("Proposed repository directory is deleted: " + dirPath);
            }
            throw new NoSuchFileException(normalized);
        }
        String listing = String.join("\n", names.stream().limit(DIRECTORY_ENTRY_LIMIT).toList());
        if (names.size() > DIRECTORY_ENTRY_LIMIT) {
            listing += "\n[TRUNCATED: showing first " + DIRECTORY_ENTRY_LIMIT + " of " + names.size()
                    + " entries; an omitted name is not evidence of absence.]";
        }
        if (reviewOverlayFailure != null) {
            listing += "\n[Review overlay unavailable: listing pinned target only.]";
        }
        return listing;
    }

    private String readLocalFile(String filePath) throws IOException {
        Path file = resolveExistingPath(filePath);
        if (!Files.isRegularFile(file)) {
            throw new IOException("Repository path is not a file: " + filePath);
        }
        return Files.readString(file, StandardCharsets.UTF_8);
    }

    @Override
    public String getProviderType() {
        VcsMcpClient client = remoteClient;
        return client != null
                ? client.getProviderType()
                : System.getProperty("vcs.provider", "local");
    }

    @Override
    public String getPrNumber() throws IOException {
        return providerClient().getPrNumber();
    }

    @Override
    public String getPullRequestTitle() throws IOException {
        return providerClient().getPullRequestTitle();
    }

    @Override
    public String getPullRequestDescription() throws IOException {
        return providerClient().getPullRequestDescription();
    }

    @Override
    public List<FileDiffInfo> getPullRequestChanges() throws IOException {
        return providerClient().getPullRequestChanges();
    }

    @Override
    public List<Map<String, Object>> listRepositories(String workspace, Integer limit) throws IOException {
        return providerClient().listRepositories(workspace, limit);
    }

    @Override
    public Map<String, Object> getRepository(String workspace, String repoSlug) throws IOException {
        return providerClient().getRepository(workspace, repoSlug);
    }

    @Override
    public List<Map<String, Object>> getPullRequests(
            String workspace,
            String repoSlug,
            String state,
            Integer limit
    ) throws IOException {
        return providerClient().getPullRequests(workspace, repoSlug, state, limit);
    }

    @Override
    public Map<String, Object> createPullRequest(
            String workspace,
            String repoSlug,
            String title,
            String description,
            String sourceBranch,
            String targetBranch,
            List<String> reviewers
    ) throws IOException {
        return providerClient().createPullRequest(
                workspace, repoSlug, title, description, sourceBranch, targetBranch, reviewers);
    }

    @Override
    public Map<String, Object> getPullRequest(
            String workspace,
            String repoSlug,
            String pullRequestId
    ) throws IOException {
        return providerClient().getPullRequest(workspace, repoSlug, pullRequestId);
    }

    @Override
    public Map<String, Object> updatePullRequest(
            String workspace,
            String repoSlug,
            String pullRequestId,
            String title,
            String description
    ) throws IOException {
        return providerClient().updatePullRequest(
                workspace, repoSlug, pullRequestId, title, description);
    }

    @Override
    public Object getPullRequestActivity(
            String workspace,
            String repoSlug,
            String pullRequestId
    ) throws IOException {
        return providerClient().getPullRequestActivity(workspace, repoSlug, pullRequestId);
    }

    @Override
    public Object approvePullRequest(
            String workspace,
            String repoSlug,
            String pullRequestId
    ) throws IOException {
        return providerClient().approvePullRequest(workspace, repoSlug, pullRequestId);
    }

    @Override
    public Object unapprovePullRequest(
            String workspace,
            String repoSlug,
            String pullRequestId
    ) throws IOException {
        return providerClient().unapprovePullRequest(workspace, repoSlug, pullRequestId);
    }

    @Override
    public Object declinePullRequest(
            String workspace,
            String repoSlug,
            String pullRequestId,
            String message
    ) throws IOException {
        return providerClient().declinePullRequest(
                workspace, repoSlug, pullRequestId, message);
    }

    @Override
    public Object mergePullRequest(
            String workspace,
            String repoSlug,
            String pullRequestId,
            String message,
            String strategy
    ) throws IOException {
        return providerClient().mergePullRequest(
                workspace, repoSlug, pullRequestId, message, strategy);
    }

    @Override
    public Object getPullRequestComments(
            String workspace,
            String repoSlug,
            String pullRequestId
    ) throws IOException {
        return providerClient().getPullRequestComments(workspace, repoSlug, pullRequestId);
    }

    @Override
    public String getPullRequestDiff(
            String workspace,
            String repoSlug,
            String pullRequestId
    ) throws IOException {
        return providerClient().getPullRequestDiff(workspace, repoSlug, pullRequestId);
    }

    @Override
    public Object getPullRequestCommits(
            String workspace,
            String repoSlug,
            String pullRequestId
    ) throws IOException {
        return providerClient().getPullRequestCommits(workspace, repoSlug, pullRequestId);
    }

    @Override
    public Map<String, Object> getBranchingModel(String workspace, String repoSlug) throws IOException {
        return providerClient().getBranchingModel(workspace, repoSlug);
    }

    @Override
    public Map<String, Object> getBranchingModelSettings(String workspace, String repoSlug) throws IOException {
        return providerClient().getBranchingModelSettings(workspace, repoSlug);
    }

    @Override
    public Map<String, Object> updateBranchingModelSettings(
            String workspace,
            String repoSlug,
            Map<String, Object> development,
            Map<String, Object> production,
            List<Map<String, Object>> branchTypes
    ) throws IOException {
        return providerClient().updateBranchingModelSettings(
                workspace, repoSlug, development, production, branchTypes);
    }

    @Override
    public String getBranchFileContent(
            String workspace,
            String repoSlug,
            String branch,
            String filePath
    ) throws IOException {
        if (!isLocalRef(workspace, repoSlug, branch)) {
            return providerClient().getBranchFileContent(workspace, repoSlug, branch, filePath);
        }
        try {
            return readLocalFile(filePath);
        } catch (NoSuchFileException absentFromSnapshot) {
            if (hasTargetInventory() && !reviewOverlay.targetFiles().contains(normalizeRepositoryPath(filePath))) {
                throw absentFromSnapshot;
            }
            return providerClient().getBranchFileContent(
                    workspace, repoSlug, targetFallbackRef(), filePath);
        }
    }

    /**
     * Reads the proposed PR tree without changing the target-head snapshot.
     * Modified files come from the request overlay, deleted paths are reported
     * as absent, and paths outside the PR change set use the exact target head.
     */
    public ReviewFileContent getReviewFileContent(
            String workspace,
            String repoSlug,
            String filePath
    ) throws IOException {
        if (!isRequestRepository(workspace, repoSlug)) {
            throw new IOException("Repository arguments do not match the request-bound repository");
        }
        if (reviewOverlay == null) {
            String detail = reviewOverlayFailure != null && !reviewOverlayFailure.isBlank()
                    ? ": " + reviewOverlayFailure
                    : "";
            throw new IOException("Request-scoped proposed tree is unavailable" + detail);
        }

        String normalizedPath = normalizeRepositoryPath(filePath);
        if (reviewOverlay.deletedFiles().contains(normalizedPath)) {
            return ReviewFileContent.deleted(normalizedPath);
        }
        if (reviewOverlay.changedFiles().contains(normalizedPath)) {
            try {
                String content = reviewOverlay.readFile(normalizedPath);
                return ReviewFileContent.changed(normalizedPath, content);
            } catch (NoSuchFileException unavailableContent) {
                return ReviewFileContent.unavailable(
                        normalizedPath,
                        "The file is modified in this pull request, but its proposed content was unavailable");
            }
        }

        String targetRef = targetRevision != null && !targetRevision.isBlank()
                ? targetRevision
                : targetBranch;
        if (hasTargetInventory()) {
            try {
                return ReviewFileContent.targetHead(normalizedPath, readLocalFile(normalizedPath));
            } catch (NoSuchFileException absentLocally) {
                // Archive omissions are recoverable; only the complete pinned inventory proves absence.
                if (!reviewOverlay.targetFiles().contains(normalizedPath)) {
                    return new ReviewFileContent(normalizedPath, null, false, false, false, false,
                            "target-head", "No regular file at this path in the pinned target inventory or review overlay");
                }
            }
        }
        return ReviewFileContent.targetHead(
                normalizedPath,
                getBranchFileContent(workspace, repoSlug, targetRef, normalizedPath));
    }

    /** Search mounted bytes only. Missing archive members are explicit gaps. */
    public Map<String, Object> searchReviewSource(String workspace, String repoSlug, String literal,
                                                   String prefix, String fromPath, Integer fromLine) throws IOException {
        if (!isRequestRepository(workspace, repoSlug) || reviewOverlay == null) {
            throw new IOException("Request-bound proposed tree unavailable");
        }
        if (literal == null || literal.isBlank() || literal.contains("\n") || literal.contains("\r")) {
            throw new IOException("Provide one nonblank, single-line literal");
        }
        boolean inventoryKnown = hasTargetInventory();
        var paths = new TreeSet<>(reviewOverlay.changedFiles());
        if (inventoryKnown) paths.addAll(reviewOverlay.targetFiles());
        paths.removeAll(reviewOverlay.deletedFiles());
        var matches = new ArrayList<Map<String, Object>>();
        var missing = new ArrayList<String>();
        var result = new LinkedHashMap<String, Object>();
        int scanned = 0;
        for (String path : paths.tailSet(fromPath == null ? "" : fromPath)) {
            if ((prefix != null && !path.startsWith(prefix)) || RepositoryFileScope.excludes(path)) continue;
            if (scanned == 128) {
                result.put("next", Map.of("fromPath", path, "fromLine", 1));
                break;
            }
            scanned++;
            try {
                boolean changed = reviewOverlay.changedFiles().contains(path);
                Path file = changed ? reviewOverlay.resolveFile(path) : resolveExistingPath(path);
                Path root = changed ? reviewOverlay.realFilesRoot() : realRepoRoot;
                if (!file.equals(root.resolve(path)) || !Files.isRegularFile(file)) {
                    throw new IOException("Regular source unavailable");
                }
                try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                    int number = 0;
                    for (String line; (line = reader.readLine()) != null;) {
                        number++;
                        if (path.equals(fromPath) && fromLine != null && number < fromLine) continue;
                        int at = line.indexOf(literal);
                        if (at < 0) continue;
                        if (matches.size() == 20) {
                            result.put("next", Map.of("fromPath", path, "fromLine", number));
                            break;
                        }
                        matches.add(Map.of("path", path, "line", number,
                                "excerpt", line.substring(Math.max(0, at - 100), Math.min(line.length(), at + literal.length() + 100))));
                    }
                }
            } catch (IOException unavailable) {
                missing.add(path);
            }
            if (result.containsKey("next")) break;
        }
        result.put("matches", matches);
        result.put("missingPaths", missing);
        result.put("targetInventoryKnown", inventoryKnown);
        result.put("filesExamined", scanned);
        result.put("coverage", inventoryKnown && missing.isEmpty() ? "complete_page" : "partial_page");
        return result;
    }

    private boolean hasTargetInventory() {
        return reviewOverlay != null && targetRevision != null && targetRevision.equals(reviewOverlay.targetRevision())
                && reviewOverlay.targetFiles() != null;
    }

    private String targetFallbackRef() {
        return targetRevision != null && !targetRevision.isBlank()
                ? targetRevision
                : targetBranch;
    }

    public boolean hasReviewOverlay() {
        return reviewOverlay != null;
    }

    private static String normalizeRepositoryPath(String rawPath) throws IOException {
        if (rawPath == null || rawPath.isBlank()) {
            throw new IOException("Repository file path is required");
        }
        try {
            Path normalized = Path.of(rawPath.replace('\\', '/')).normalize();
            String value = normalized.toString().replace('\\', '/');
            if (normalized.isAbsolute()
                    || value.isBlank()
                    || ".".equals(value)
                    || "..".equals(value)
                    || value.startsWith("../")) {
                throw new IOException("Repository path escapes the request-scoped tree: " + rawPath);
            }
            return value;
        } catch (InvalidPathException invalidPath) {
            throw new IOException("Invalid repository path: " + rawPath, invalidPath);
        }
    }

    public record ReviewFileContent(
            String filePath,
            String content,
            boolean exists,
            boolean changed,
            boolean deleted,
            boolean unavailable,
            String source,
            String reason
    ) {
        private static ReviewFileContent changed(String path, String content) {
            return new ReviewFileContent(
                    path, content, true, true, false, false, "review-overlay", null);
        }

        private static ReviewFileContent deleted(String path) {
            return new ReviewFileContent(
                    path, null, false, true, true, false, "review-overlay",
                    "The file is deleted in this pull request");
        }

        private static ReviewFileContent unavailable(String path, String reason) {
            return new ReviewFileContent(
                    path, null, false, true, false, true, "review-overlay", reason);
        }

        private static ReviewFileContent targetHead(String path, String content) {
            return new ReviewFileContent(
                    path, content, true, false, false, false, "target-head", null);
        }
    }

    private record ReviewOverlay(
            Path filesRoot,
            Path realFilesRoot,
            Set<String> changedFiles,
            Set<String> deletedFiles,
            String targetRevision,
            Set<String> targetFiles
    ) {
        private static ReviewOverlay open(String overlayPath) throws IOException {
            Path root = Path.of(overlayPath).toAbsolutePath().normalize();
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Review overlay path is not a directory: " + root);
            }
            Path realRoot = root.toRealPath();
            Path manifestPath = root.resolve(REVIEW_OVERLAY_MANIFEST);
            Path realManifest = manifestPath.toRealPath();
            if (!realManifest.startsWith(realRoot) || !Files.isRegularFile(realManifest)) {
                throw new IOException("Review overlay manifest is invalid");
            }
            Path filesRoot = root.resolve(REVIEW_OVERLAY_FILES).normalize();
            Path realFilesRoot = filesRoot.toRealPath();
            if (!realFilesRoot.startsWith(realRoot) || !Files.isDirectory(realFilesRoot)) {
                throw new IOException("Review overlay files directory is invalid");
            }

            JsonNode manifest = OBJECT_MAPPER.readTree(realManifest.toFile());
            Set<String> changed = readManifestPaths(manifest.path("changedFiles"));
            Set<String> deleted = readManifestPaths(manifest.path("deletedFiles"));
            changed.addAll(deleted);
            String targetRevision = null;
            Set<String> targetFiles = null;
            if (manifest.hasNonNull("targetFiles")) {
                try {
                    JsonNode revision = manifest.path("targetRevision");
                    if (!revision.isTextual() || revision.asText().isBlank()) {
                        throw new IOException("Target inventory revision is missing");
                    }
                    targetFiles = Set.copyOf(readManifestPaths(manifest.path("targetFiles")));
                    targetRevision = revision.asText();
                } catch (IOException invalidInventory) {
                    LOGGER.warn("Review target inventory unavailable; retaining provider fallback: {}",
                            invalidInventory.getMessage());
                }
            }
            return new ReviewOverlay(
                    filesRoot,
                    realFilesRoot,
                    Set.copyOf(changed),
                    Set.copyOf(deleted),
                    targetRevision,
                    targetFiles);
        }

        private static Set<String> readManifestPaths(JsonNode values) throws IOException {
            if (!values.isArray()) {
                throw new IOException("Review overlay manifest path list is invalid");
            }
            Set<String> paths = new LinkedHashSet<>();
            for (JsonNode value : values) {
                if (!value.isTextual()) {
                    throw new IOException("Review overlay manifest contains a non-text path");
                }
                paths.add(normalizeRepositoryPath(value.textValue()));
            }
            return paths;
        }

        private String readFile(String normalizedPath) throws IOException {
            return Files.readString(resolveFile(normalizedPath), StandardCharsets.UTF_8);
        }

        private Path resolveFile(String normalizedPath) throws IOException {
            Path candidate = filesRoot.resolve(normalizedPath).normalize();
            if (!candidate.startsWith(filesRoot)) {
                throw new IOException("Repository path escapes the request-scoped tree: " + normalizedPath);
            }
            if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
                throw new NoSuchFileException(normalizedPath);
            }
            Path realCandidate = candidate.toRealPath();
            if (!realCandidate.startsWith(realFilesRoot)) {
                throw new IOException("Repository path escapes the request-scoped tree: " + normalizedPath);
            }
            if (!Files.isRegularFile(realCandidate)) {
                throw new IOException("Proposed-tree path is not a file: " + normalizedPath);
            }
            return realCandidate;
        }
    }

    @Override
    public String getRootDirectory(
            String workspace,
            String repoSlug,
            String branch
    ) throws IOException {
        if (!isLocalRef(workspace, repoSlug, branch)) {
            return providerClient().getRootDirectory(workspace, repoSlug, branch);
        }
        return readDirectory("");
    }

    @Override
    public String getDirectoryByPath(
            String workspace,
            String repoSlug,
            String branch,
            String dirPath
    ) throws IOException {
        if (!isLocalRef(workspace, repoSlug, branch)) {
            return providerClient().getDirectoryByPath(workspace, repoSlug, branch, dirPath);
        }
        try {
            return readDirectory(dirPath);
        } catch (NoSuchFileException absentFromSnapshot) {
            if (hasTargetInventory()) {
                String prefix = normalizeRepositoryPath(dirPath) + "/";
                if (reviewOverlay.targetFiles().stream().noneMatch(path -> path.startsWith(prefix))) {
                    throw absentFromSnapshot;
                }
            }
            return providerClient().getDirectoryByPath(
                    workspace, repoSlug, targetFallbackRef(), dirPath);
        }
    }
}
