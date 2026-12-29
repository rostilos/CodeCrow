package org.rostilos.codecrow.vcsclient.bitbucket.cloud;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.*;
import org.rostilos.codecrow.vcsclient.VcsClient;
import org.rostilos.codecrow.core.model.pullrequest.PullRequestState;
import org.rostilos.codecrow.vcsclient.bitbucket.cloud.actions.CheckFileExistsInBranchAction;
import org.rostilos.codecrow.vcsclient.bitbucket.cloud.actions.GetCommitAction;
import org.rostilos.codecrow.vcsclient.bitbucket.cloud.actions.GetCommitDiffAction;
import org.rostilos.codecrow.vcsclient.bitbucket.cloud.actions.GetCommitRangeDiffAction;
import org.rostilos.codecrow.vcsclient.bitbucket.cloud.actions.GetPullRequestAction;
import org.rostilos.codecrow.vcsclient.bitbucket.cloud.actions.GetPullRequestDiffAction;
import org.rostilos.codecrow.vcsclient.model.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * VcsClient implementation for Bitbucket Cloud.
 * Supports both manual OAuth connections and Bitbucket App installations.
 */
public class BitbucketCloudClient implements VcsClient {
    
    private static final Logger log = LoggerFactory.getLogger(BitbucketCloudClient.class);
    private static final String API_BASE = "https://api.bitbucket.org/2.0";
    private static final int DEFAULT_PAGE_SIZE = 50;
    private static final int MAX_TREE_REQUESTS = 10_000;
    private static final long MAX_TREE_ENTRIES = 2_000_000L;
    private static final long MIN_TREE_ENTRIES = 256L;
    private static final MediaType JSON_MEDIA_TYPE = MediaType.parse("application/json");
    
    private final OkHttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final String workspaceSlug; // Optional: default workspace for operations
    private final BitbucketGitArchiveDownloader archiveDownloader;
    private final GitScope gitScope;

    /** Owned by one analysis and one authorized connection. */
    public static final class GitScope implements AutoCloseable {
        private final Map<List<String>, BitbucketGitRepository> repositories = new HashMap<>();

        private boolean closed;

        private BitbucketGitRepository repository(BitbucketGitArchiveDownloader git,
                                                  String workspace, String repo) throws IOException {
            if (closed) throw new BitbucketGitArchiveDownloader.GitReadRejected("Bitbucket analysis has ended");
            var key = List.of(workspace, repo);
            if (!repositories.containsKey(key)) repositories.put(key, new BitbucketGitRepository(git, workspace, repo));
            return repositories.get(key);
        }

        @Override
        public void close() {
            closed = true;
            repositories.values().forEach(BitbucketGitRepository::close);
            repositories.clear();
        }
    }
    
    public BitbucketCloudClient(OkHttpClient httpClient) {
        this(httpClient, null, null);
    }
    
    public BitbucketCloudClient(OkHttpClient httpClient, String workspaceSlug) {
        this(httpClient, workspaceSlug, null);
    }

    public BitbucketCloudClient(OkHttpClient httpClient, String workspaceSlug, String gitAccessToken) {
        this(httpClient, workspaceSlug, gitAccessToken, null);
    }

    public BitbucketCloudClient(OkHttpClient httpClient, String workspaceSlug, String gitAccessToken, GitScope gitScope) {
        this(httpClient, workspaceSlug, gitAccessToken == null || gitAccessToken.isBlank()
                ? null : new BitbucketGitArchiveDownloader(gitAccessToken), gitScope);
    }

    BitbucketCloudClient(OkHttpClient httpClient, String workspaceSlug,
                         BitbucketGitArchiveDownloader downloader, GitScope gitScope) {
        this.httpClient = httpClient;
        this.objectMapper = new ObjectMapper();
        this.workspaceSlug = workspaceSlug;
        this.archiveDownloader = downloader;
        this.gitScope = downloader == null ? null : gitScope;
    }

    private BitbucketGitRepository git(String workspace, String repo) throws IOException {
        return gitScope.repository(archiveDownloader, workspace, repo);
    }

    private static void fallback(String operation, IOException failure) throws IOException {
        if (Thread.currentThread().isInterrupted() || failure instanceof java.io.InterruptedIOException) throw failure;
        org.rostilos.codecrow.vcsclient.VcsRateLimitException.rethrowIfRateLimited(failure);
        log.warn("Bitbucket local {} unavailable, using provider API: {}", operation, failure.getMessage());
    }
    
    @Override
    public boolean validateConnection() throws IOException {
        Request request = new Request.Builder()
                .url(API_BASE + "/user")
                .header("Accept", "application/json")
                .get()
                .build();
        
        try (Response response = httpClient.newCall(request).execute()) {
            return response.isSuccessful();
        }
    }
    
    @Override
    public List<VcsWorkspace> listWorkspaces() throws IOException {
        List<VcsWorkspace> workspaces = new ArrayList<>();
        String url = API_BASE + "/workspaces?pagelen=" + DEFAULT_PAGE_SIZE;
        
        while (url != null) {
            Request request = new Request.Builder()
                    .url(url)
                    .header("Accept", "application/json")
                    .get()
                    .build();
            
            try (Response response = httpClient.newCall(request).execute()) {
                if (!response.isSuccessful()) {
                    throw createException("list workspaces", response);
                }
                
                JsonNode root = objectMapper.readTree(response.body().string());
                JsonNode values = root.get("values");
                
                if (values != null && values.isArray()) {
                    for (JsonNode node : values) {
                        workspaces.add(parseWorkspace(node));
                    }
                }
                
                url = root.has("next") ? root.get("next").asText() : null;
            }
        }
        
        return workspaces;
    }
    
    @Override
    public VcsRepositoryPage listRepositories(String workspaceId, int page) throws IOException {
        String url = API_BASE + "/repositories/" + workspaceId + "?pagelen=" + DEFAULT_PAGE_SIZE;
        if (page > 1) {
            url += "&page=" + page;
        }
        return fetchRepositoryPage(url, workspaceId, page);
    }
    
    @Override
    public VcsRepositoryPage searchRepositories(String workspaceId, String query, int page) throws IOException {
        String encodedQuery = URLEncoder.encode("name~\"" + query + "\"", StandardCharsets.UTF_8);
        String url = API_BASE + "/repositories/" + workspaceId + "?q=" + encodedQuery + "&pagelen=" + DEFAULT_PAGE_SIZE;
        if (page > 1) {
            url += "&page=" + page;
        }
        return fetchRepositoryPage(url, workspaceId, page);
    }
    
    @Override
    public VcsRepository getRepository(String workspaceId, String repoIdOrSlug) throws IOException {
        String url = API_BASE + "/repositories/" + workspaceId + "/" + repoIdOrSlug;
        
        Request request = new Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .get()
                .build();
        
        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                if (response.code() == 404) {
                    return null;
                }
                throw createException("get repository", response);
            }
            
            JsonNode node = objectMapper.readTree(response.body().string());
            return parseRepository(node, workspaceId);
        }
    }
    
    @Override
    public String ensureWebhook(String workspaceId, String repoIdOrSlug, String targetUrl, List<String> events) throws IOException {
        // First, check if webhook already exists
        List<VcsWebhook> existingWebhooks = listWebhooks(workspaceId, repoIdOrSlug);
        for (VcsWebhook webhook : existingWebhooks) {
            if (webhook.matchesUrl(targetUrl)) {
                // Webhook already exists, update it
                return updateWebhook(workspaceId, repoIdOrSlug, webhook.id(), targetUrl, events);
            }
        }
        
        // Create new webhook
        return createWebhook(workspaceId, repoIdOrSlug, targetUrl, events);
    }
    
    private String createWebhook(String workspaceId, String repoIdOrSlug, String targetUrl, List<String> events) throws IOException {
        String url = API_BASE + "/repositories/" + workspaceId + "/" + repoIdOrSlug + "/hooks";
        
        String body = objectMapper.writeValueAsString(new WebhookCreateRequest(
                "CodeCrow Webhook",
                targetUrl,
                true,
                events
        ));
        
        Request request = new Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .post(RequestBody.create(body, JSON_MEDIA_TYPE))
                .build();
        
        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw createException("create webhook", response);
            }
            
            JsonNode node = objectMapper.readTree(response.body().string());
            return node.get("uuid").asText();
        }
    }
    
    private String updateWebhook(String workspaceId, String repoIdOrSlug, String webhookId, String targetUrl, List<String> events) throws IOException {
        String url = API_BASE + "/repositories/" + workspaceId + "/" + repoIdOrSlug + "/hooks/" + webhookId;
        
        String body = objectMapper.writeValueAsString(new WebhookCreateRequest(
                "CodeCrow Webhook",
                targetUrl,
                true,
                events
        ));
        
        Request request = new Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .put(RequestBody.create(body, JSON_MEDIA_TYPE))
                .build();
        
        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw createException("update webhook", response);
            }
            
            return webhookId;
        }
    }
    
    @Override
    public void deleteWebhook(String workspaceId, String repoIdOrSlug, String webhookId) throws IOException {
        String url = API_BASE + "/repositories/" + workspaceId + "/" + repoIdOrSlug + "/hooks/" + webhookId;
        
        Request request = new Request.Builder()
                .url(url)
                .delete()
                .build();
        
        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful() && response.code() != 404) {
                throw createException("delete webhook", response);
            }
        }
    }
    
    @Override
    public List<VcsWebhook> listWebhooks(String workspaceId, String repoIdOrSlug) throws IOException {
        List<VcsWebhook> webhooks = new ArrayList<>();
        String url = API_BASE + "/repositories/" + workspaceId + "/" + repoIdOrSlug + "/hooks?pagelen=" + DEFAULT_PAGE_SIZE;
        
        while (url != null) {
            Request request = new Request.Builder()
                    .url(url)
                    .header("Accept", "application/json")
                    .get()
                    .build();
            
            try (Response response = httpClient.newCall(request).execute()) {
                if (!response.isSuccessful()) {
                    throw createException("list webhooks", response);
                }
                
                JsonNode root = objectMapper.readTree(response.body().string());
                JsonNode values = root.get("values");
                
                if (values != null && values.isArray()) {
                    for (JsonNode node : values) {
                        webhooks.add(parseWebhook(node));
                    }
                }
                
                url = root.has("next") ? root.get("next").asText() : null;
            }
        }
        
        return webhooks;
    }
    
    @Override
    public VcsUser getCurrentUser() throws IOException {
        Request request = new Request.Builder()
                .url(API_BASE + "/user")
                .header("Accept", "application/json")
                .get()
                .build();
        
        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw createException("get current user", response);
            }
            
            JsonNode node = objectMapper.readTree(response.body().string());
            return parseUser(node);
        }
    }
    
    @Override
    public VcsWorkspace getWorkspace(String workspaceId) throws IOException {
        Request request = new Request.Builder()
                .url(API_BASE + "/workspaces/" + workspaceId)
                .header("Accept", "application/json")
                .get()
                .build();
        
        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                if (response.code() == 404) {
                    return null;
                }
                throw createException("get workspace", response);
            }
            
            JsonNode node = objectMapper.readTree(response.body().string());
            return parseWorkspace(node);
        }
    }
    
    @Override
    public void setRepoVariable(String workspaceId, String repoIdOrSlug, String key, String value, boolean isSecret) throws IOException {
        String url = API_BASE + "/repositories/" + workspaceId + "/" + repoIdOrSlug + "/pipelines_config/variables/";
        
        String body = objectMapper.writeValueAsString(new RepoVariableRequest(key, value, isSecret));
        
        Request request = new Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .post(RequestBody.create(body, JSON_MEDIA_TYPE))
                .build();
        
        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful() && response.code() != 409) { // 409 = already exists
                throw createException("set repo variable", response);
            }
        }
    }
    
    // ========== Helper Methods ==========
    
    private VcsRepositoryPage fetchRepositoryPage(String url, String workspaceId, int page) throws IOException {
        Request request = new Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .get()
                .build();
        
        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw createException("fetch repositories", response);
            }
            
            JsonNode root = objectMapper.readTree(response.body().string());
            JsonNode values = root.get("values");
            
            List<VcsRepository> repos = new ArrayList<>();
            if (values != null && values.isArray()) {
                for (JsonNode node : values) {
                    repos.add(parseRepository(node, workspaceId));
                }
            }
            
            Integer totalCount = root.has("size") ? root.get("size").asInt() : null;
            boolean hasNext = root.has("next");
            boolean hasPrevious = page > 1;
            
            return new VcsRepositoryPage(
                    repos,
                    page,
                    DEFAULT_PAGE_SIZE,
                    repos.size(),
                    totalCount,
                    hasNext,
                    hasPrevious
            );
        }
    }
    
    private VcsRepository parseRepository(JsonNode node, String workspaceIdFallback) {
        String uuid = node.has("uuid") ? normalizeUuid(node.get("uuid").asText()) : null;
        String slug = getTextOrNull(node, "slug");
        String name = getTextOrNull(node, "name");
        String fullName = getTextOrNull(node, "full_name");
        String description = getTextOrNull(node, "description");
        boolean isPrivate = node.has("is_private") && node.get("is_private").asBoolean();
        
        // Extract workspace slug from the response, with fallback to passed parameter
        String workspaceSlug = workspaceIdFallback;
        
        // First try to get from workspace.slug in the response
        if (node.has("workspace") && node.get("workspace").has("slug")) {
            workspaceSlug = node.get("workspace").get("slug").asText();
        }
        // Fallback: extract from full_name (format: "workspace/repo")
        else if (fullName != null && fullName.contains("/")) {
            workspaceSlug = fullName.substring(0, fullName.indexOf('/'));
        }
        
        String defaultBranch = null;
        if (node.has("mainbranch") && node.get("mainbranch").has("name")) {
            defaultBranch = node.get("mainbranch").get("name").asText();
        }
        
        String cloneUrl = null;
        String htmlUrl = null;
        if (node.has("links")) {
            JsonNode links = node.get("links");
            if (links.has("html") && links.get("html").has("href")) {
                htmlUrl = links.get("html").get("href").asText();
            }
            if (links.has("clone") && links.get("clone").isArray()) {
                for (JsonNode clone : links.get("clone")) {
                    if ("https".equals(getTextOrNull(clone, "name"))) {
                        cloneUrl = getTextOrNull(clone, "href");
                        break;
                    }
                }
            }
        }
        
        String avatarUrl = null;
        if (node.has("links") && node.get("links").has("avatar")) {
            avatarUrl = getTextOrNull(node.get("links").get("avatar"), "href");
        }
        
        return new VcsRepository(
                uuid,
                slug,
                name,
                fullName,
                description,
                isPrivate,
                defaultBranch,
                cloneUrl,
                htmlUrl,
                workspaceSlug,
                avatarUrl
        );
    }
    
    private VcsWorkspace parseWorkspace(JsonNode node) {
        String uuid = node.has("uuid") ? normalizeUuid(node.get("uuid").asText()) : null;
        String slug = getTextOrNull(node, "slug");
        String name = getTextOrNull(node, "name");
        
        String avatarUrl = null;
        String htmlUrl = null;
        if (node.has("links")) {
            JsonNode links = node.get("links");
            if (links.has("avatar") && links.get("avatar").has("href")) {
                avatarUrl = links.get("avatar").get("href").asText();
            }
            if (links.has("html") && links.get("html").has("href")) {
                htmlUrl = links.get("html").get("href").asText();
            }
        }
        
        return new VcsWorkspace(uuid, slug, name, false, avatarUrl, htmlUrl);
    }
    
    private VcsUser parseUser(JsonNode node) {
        String uuid = node.has("uuid") ? normalizeUuid(node.get("uuid").asText()) : null;
        String username = getTextOrNull(node, "username");
        String displayName = getTextOrNull(node, "display_name");
        
        String avatarUrl = null;
        String htmlUrl = null;
        if (node.has("links")) {
            JsonNode links = node.get("links");
            if (links.has("avatar") && links.get("avatar").has("href")) {
                avatarUrl = links.get("avatar").get("href").asText();
            }
            if (links.has("html") && links.get("html").has("href")) {
                htmlUrl = links.get("html").get("href").asText();
            }
        }
        
        return new VcsUser(uuid, username, displayName, null, avatarUrl, htmlUrl);
    }
    
    private VcsWebhook parseWebhook(JsonNode node) {
        String uuid = node.has("uuid") ? normalizeUuid(node.get("uuid").asText()) : null;
        String url = getTextOrNull(node, "url");
        boolean active = node.has("active") && node.get("active").asBoolean();
        String description = getTextOrNull(node, "description");
        
        List<String> events = new ArrayList<>();
        if (node.has("events") && node.get("events").isArray()) {
            for (JsonNode event : node.get("events")) {
                events.add(event.asText());
            }
        }
        
        return new VcsWebhook(uuid, url, active, events, description);
    }
    
    private String getTextOrNull(JsonNode node, String field) {
        return node.has(field) && !node.get(field).isNull() ? node.get(field).asText() : null;
    }
    
    /**
     * Normalize Bitbucket UUID by removing braces.
     */
    private String normalizeUuid(String uuid) {
        if (uuid == null) return null;
        return uuid.replace("{", "").replace("}", "");
    }
    
    private IOException createException(String operation, Response response) throws IOException {
        String body = response.body() != null ? response.body().string() : "";
        org.rostilos.codecrow.vcsclient.VcsRateLimitException.check(response, body);
        return new IOException("Failed to " + operation + ": " + response.code() + " - " + body);
    }
    
    // ========== Request DTOs ==========
    
    private record WebhookCreateRequest(
            String description,
            String url,
            boolean active,
            List<String> events
    ) {}
    
    private record RepoVariableRequest(
            String key,
            String value,
            boolean secured
    ) {}

    // ========== Archive & File Operations ==========

    @Override
    public byte[] downloadRepositoryArchive(String workspaceId, String repoIdOrSlug, String branchOrCommit) throws IOException {
        ensureArchiveTransport();
        java.nio.file.Path temporaryArchive = java.nio.file.Files.createTempFile(
                "codecrow-bitbucket-archive-", ".zip");
        try {
            downloadRepositoryArchiveToFile(workspaceId, repoIdOrSlug, branchOrCommit, temporaryArchive);
            return java.nio.file.Files.readAllBytes(temporaryArchive);
        } finally {
            java.nio.file.Files.deleteIfExists(temporaryArchive);
        }
    }

    @Override
    public long downloadRepositoryArchiveToFile(String workspaceId, String repoIdOrSlug, String branchOrCommit, java.nio.file.Path targetFile) throws IOException {
        ensureArchiveTransport();
        if (gitScope != null && BitbucketGitRepository.isCommit(branchOrCommit)) {
            return git(workspaceId, repoIdOrSlug).archive(branchOrCommit, targetFile);
        }
        return archiveDownloader.download(workspaceId, repoIdOrSlug, branchOrCommit, targetFile);
    }

    private void ensureArchiveTransport() throws IOException {
        if (archiveDownloader == null) {
            throw new IOException(
                    "Bitbucket repository acquisition requires an OAuth access-token Git transport");
        }
    }

    @Override
    public String getMergeBase(String workspaceId, String repoIdOrSlug, String baseCommit, String headCommit) throws IOException {
        if (gitScope != null && BitbucketGitRepository.isCommit(baseCommit) && BitbucketGitRepository.isCommit(headCommit)) {
            try {
                return git(workspaceId, repoIdOrSlug).mergeBase(baseCommit, headCommit);
            } catch (IOException failure) {
                fallback("merge base", failure);
            }
        }
        String spec = URLEncoder.encode(baseCommit + ".." + headCommit, StandardCharsets.UTF_8);
        String url = API_BASE + "/repositories/" + workspaceId + "/" + repoIdOrSlug + "/merge-base/" + spec;
        Request request = new Request.Builder().url(url).header("Accept", "application/json").get().build();
        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful() || response.body() == null) throw new IOException("Merge-base lookup failed");
            String hash = objectMapper.readTree(response.body().string()).path("hash").asText(null);
            if (hash == null || hash.isBlank()) throw new IOException("Merge-base revision is unavailable");
            return hash;
        }
    }

    @Override
    public String getFileContent(String workspaceId, String repoIdOrSlug, String filePath, String branchOrCommit) throws IOException {
        if (gitScope != null && BitbucketGitRepository.isCommit(branchOrCommit)) {
            BitbucketGitRepository.validateFilePath(filePath);
            try {
                return git(workspaceId, repoIdOrSlug).file(branchOrCommit, filePath);
            } catch (BitbucketGitArchiveDownloader.GitReadRejected rejected) {
                throw rejected;
            } catch (IOException failure) {
                fallback("file content", failure);
            }
        }
        // Bitbucket Cloud raw file endpoint:
        // GET /repositories/{workspace}/{repo_slug}/src/{commit}/{path}
        String encodedPath = URLEncoder.encode(filePath, StandardCharsets.UTF_8).replace("%2F", "/").replace("+", "%20");
        String url = API_BASE + "/repositories/" + workspaceId + "/" + repoIdOrSlug + "/src/" + branchOrCommit + "/" + encodedPath;
        
        Request request = new Request.Builder()
                .url(url)
                .header("Accept", "*/*")
                .get()
                .build();
        
        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                if (response.code() == 404) {
                    return null;
                }
                throw createException("get file content", response);
            }
            
            ResponseBody body = response.body();
            if (body == null) {
                return null;
            }
            
            return body.string();
        }
    }

    @Override
    public List<String> listRepositoryFiles(
            String workspaceId,
            String repoIdOrSlug,
            String commit,
            int maxFiles
    ) throws IOException {
        if (maxFiles <= 0) throw new IllegalArgumentException("maxFiles must be positive");
        TreeSet<String> files = new TreeSet<>();
        Deque<String> directories = new ArrayDeque<>();
        Set<String> visitedDirectories = new LinkedHashSet<>();
        directories.add("");
        long maxEntries = Math.min(
                MAX_TREE_ENTRIES,
                Math.max(MIN_TREE_ENTRIES, (long) maxFiles * 4L));
        long traversedEntries = 0;
        int requests = 0;

        String encodedCommit = URLEncoder.encode(
                commit, StandardCharsets.UTF_8).replace("+", "%20");
        while (!directories.isEmpty()) {
            String directory = directories.removeFirst();
            if (!visitedDirectories.add(directory)) continue;
            String encodedDirectory = URLEncoder.encode(
                    directory, StandardCharsets.UTF_8)
                    .replace("+", "%20")
                    .replace("%2F", "/");
            String url = API_BASE + "/repositories/" + workspaceId + "/"
                    + repoIdOrSlug + "/src/" + encodedCommit + "/"
                    + (encodedDirectory.isEmpty() ? "" : encodedDirectory + "/")
                    + "?pagelen=100";
            Set<String> visitedPages = new LinkedHashSet<>();
            while (url != null) {
                if (!visitedPages.add(url)) {
                    throw new IOException("Repository tree pagination repeated a page");
                }
                requests++;
                if (requests > MAX_TREE_REQUESTS) {
                    throw new IOException(
                            "Repository tree exceeds the " + MAX_TREE_REQUESTS
                                    + "-request traversal limit");
                }
                Request request = new Request.Builder()
                        .url(url)
                        .header("Accept", "application/json")
                        .get()
                        .build();
                try (Response response = httpClient.newCall(request).execute()) {
                    if (!response.isSuccessful()) {
                        throw createException("list repository files", response);
                    }
                    ResponseBody body = response.body();
                    if (body == null) {
                        throw new IOException("Empty repository tree response");
                    }
                    JsonNode page = objectMapper.readTree(body.string());
                    JsonNode entries = page.path("values");
                    if (!entries.isArray()) {
                        throw new IOException("Repository tree response has no values");
                    }
                    traversedEntries += entries.size();
                    if (traversedEntries > maxEntries) {
                        throw new IOException(
                                "Repository tree exceeds the " + maxEntries
                                        + "-entry traversal limit");
                    }
                    for (JsonNode entry : entries) {
                        String path = entry.path("path").asText("");
                        if (path.isBlank()) continue;
                        String type = entry.path("type").asText("");
                        if (isRegularFile(entry)) {
                            files.add(path);
                            if (files.size() > maxFiles) {
                                throw new IOException(
                                        "Repository tree exceeds the " + maxFiles
                                                + "-file inventory limit");
                            }
                        } else if ("commit_directory".equals(type)) {
                            directories.addLast(path);
                        }
                    }
                    url = page.hasNonNull("next")
                            ? page.path("next").asText()
                            : null;
                }
            }
        }
        return List.copyOf(files);
    }

    private static boolean isRegularFile(JsonNode entry) {
        if (!"commit_file".equals(entry.path("type").asText(""))) return false;
        JsonNode attributes = entry.path("attributes");
        if (!attributes.isArray()) return true;
        for (JsonNode attribute : attributes) {
            String value = attribute.asText("");
            if ("link".equals(value) || "subrepository".equals(value)) return false;
        }
        return true;
    }

    @Override
    public String getLatestCommitHash(String workspaceId, String repoIdOrSlug, String branchName) throws IOException {
        if (archiveDownloader != null && branchName != null && !branchName.isBlank() && !branchName.startsWith("-")) {
            try {
                return archiveDownloader.branchHead(workspaceId, repoIdOrSlug, branchName);
            } catch (IOException failure) {
                fallback("branch tip", failure);
            }
        }
        // Get branch info to get the latest commit
        // GET /repositories/{workspace}/{repo_slug}/refs/branches/{name}
        String encodedBranch = URLEncoder.encode(branchName, StandardCharsets.UTF_8);
        String url = API_BASE + "/repositories/" + workspaceId + "/" + repoIdOrSlug + "/refs/branches/" + encodedBranch;
        
        Request request = new Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .get()
                .build();
        
        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw createException("get branch info", response);
            }
            
            JsonNode root = objectMapper.readTree(response.body().string());
            JsonNode target = root.get("target");
            if (target != null && target.has("hash")) {
                return target.get("hash").asText();
            }
            
            return null;
        }
    }

    /**
     * Get commit history for a branch using Bitbucket's Commits API.
     * GET /repositories/{workspace}/{repo_slug}/commits/{branch}?pagelen={limit}
     *
     * Returns commits with parent hashes for DAG construction.
     */
    @Override
    public List<VcsCommit> getCommitHistory(String workspaceId, String repoIdOrSlug, String branchOrCommit, int limit) throws IOException {
        if (gitScope != null && limit == 1 && BitbucketGitRepository.isCommit(branchOrCommit)) {
            try {
                return git(workspaceId, repoIdOrSlug).history(branchOrCommit, null, 1);
            } catch (IOException failure) {
                fallback("head commit", failure);
            }
        }
        return historyFromApi(workspaceId, repoIdOrSlug, branchOrCommit, null, limit);
    }

    @Override
    public List<VcsCommit> getCommitHistoryUntil(String workspace, String repo, String head,
                                                 String boundary, int limit) throws IOException {
        if (gitScope != null && BitbucketGitRepository.isCommit(head)) {
            try {
                return git(workspace, repo).history(head, boundary, limit);
            } catch (IOException failure) {
                fallback("commit history", failure);
            }
        }
        return historyFromApi(workspace, repo, head, boundary, limit);
    }

    private List<VcsCommit> historyFromApi(String workspaceId, String repoIdOrSlug, String branchOrCommit,
                                           String boundary, int limit) throws IOException {
        String encodedRef = URLEncoder.encode(branchOrCommit, StandardCharsets.UTF_8);
        int pageLen = Math.min(limit, 100); // Bitbucket max pagelen is 100
        String url = API_BASE + "/repositories/" + workspaceId + "/" + repoIdOrSlug + "/commits/" + encodedRef + "?pagelen=" + pageLen;

        List<VcsCommit> commits = new ArrayList<>();

        while (url != null && commits.size() < limit) {
            Request request = new Request.Builder()
                    .url(url)
                    .header("Accept", "application/json")
                    .get()
                    .build();

            try (Response response = httpClient.newCall(request).execute()) {
                if (!response.isSuccessful()) {
                    throw createException("get commit history", response);
                }

                JsonNode root = objectMapper.readTree(response.body().string());
                JsonNode values = root.get("values");
                if (values == null || !values.isArray()) break;

                for (JsonNode commitNode : values) {
                    if (commits.size() >= limit) break;

                    String hash = commitNode.has("hash") ? commitNode.get("hash").asText() : null;
                    if (hash == null) continue;

                    String message = commitNode.has("message") ? commitNode.get("message").asText() : null;
                    String authorName = null;
                    String authorEmail = null;
                    OffsetDateTime timestamp = null;

                    // Bitbucket nests author info in "author" -> "user" and raw string
                    JsonNode authorNode = commitNode.get("author");
                    if (authorNode != null) {
                        // "raw" field contains "Name <email>" format
                        String raw = authorNode.has("raw") ? authorNode.get("raw").asText() : null;
                        if (raw != null) {
                            int ltIdx = raw.indexOf('<');
                            int gtIdx = raw.indexOf('>');
                            if (ltIdx > 0 && gtIdx > ltIdx) {
                                authorName = raw.substring(0, ltIdx).trim();
                                authorEmail = raw.substring(ltIdx + 1, gtIdx).trim();
                            } else {
                                authorName = raw.trim();
                            }
                        }
                    }

                    // Parse date
                    String dateStr = commitNode.has("date") ? commitNode.get("date").asText() : null;
                    if (dateStr != null) {
                        try {
                            timestamp = OffsetDateTime.parse(dateStr, DateTimeFormatter.ISO_OFFSET_DATE_TIME);
                        } catch (Exception e) {
                            log.debug("Could not parse commit date '{}': {}", dateStr, e.getMessage());
                        }
                    }

                    // Extract parent hashes
                    List<String> parentHashes = new ArrayList<>();
                    JsonNode parentsArray = commitNode.get("parents");
                    if (parentsArray != null && parentsArray.isArray()) {
                        for (JsonNode parentNode : parentsArray) {
                            String parentHash = parentNode.has("hash") ? parentNode.get("hash").asText() : null;
                            if (parentHash != null) {
                                parentHashes.add(parentHash);
                            }
                        }
                    }

                    commits.add(new VcsCommit(hash, message, authorName, authorEmail, timestamp, parentHashes));
                    if (hash.equals(boundary)) return commits;
                }

                // Follow pagination (Bitbucket uses "next" field)
                if (commits.size() < limit && root.has("next") && !root.get("next").isNull()) {
                    url = root.get("next").asText();
                } else {
                    url = null;
                }
            }
        }

        log.info("Fetched {} commits from Bitbucket for {}/{} ref={}", commits.size(), workspaceId, repoIdOrSlug, branchOrCommit);
        return commits;
    }

    @Override
    public List<String> listBranches(String workspaceId, String repoIdOrSlug) throws IOException {
        return listBranches(workspaceId, repoIdOrSlug, null, 0);
    }
    
    @Override
    public List<String> listBranches(String workspaceId, String repoIdOrSlug, String search, int limit) throws IOException {
        List<String> branches = new ArrayList<>();
        // GET /repositories/{workspace}/{repo_slug}/refs/branches
        // Bitbucket Cloud supports 'q' parameter for filtering: q=name~"searchTerm"
        StringBuilder urlBuilder = new StringBuilder(API_BASE)
            .append("/repositories/").append(workspaceId).append("/").append(repoIdOrSlug)
            .append("/refs/branches?pagelen=").append(DEFAULT_PAGE_SIZE);
        
        // Add search filter if provided (Bitbucket Cloud supports partial matching with ~)
        if (search != null && !search.isEmpty()) {
            urlBuilder.append("&q=name~\"").append(URLEncoder.encode(search, StandardCharsets.UTF_8)).append("\"");
        }
        
        String url = urlBuilder.toString();
        int fetchedCount = 0;
        int maxToFetch = limit > 0 ? limit : Integer.MAX_VALUE;
        
        while (url != null && fetchedCount < maxToFetch) {
            Request request = new Request.Builder()
                    .url(url)
                    .header("Accept", "application/json")
                    .get()
                    .build();
            
            try (Response response = httpClient.newCall(request).execute()) {
                if (!response.isSuccessful()) {
                    throw createException("list branches", response);
                }
                
                JsonNode root = objectMapper.readTree(response.body().string());
                JsonNode values = root.get("values");
                
                if (values != null && values.isArray()) {
                    for (JsonNode node : values) {
                        if (fetchedCount >= maxToFetch) break;
                        String name = node.has("name") ? node.get("name").asText() : null;
                        if (name != null) {
                            branches.add(name);
                            fetchedCount++;
                        }
                    }
                }
                
                // Stop pagination if we have enough results or no more pages
                if (fetchedCount >= maxToFetch) {
                    break;
                }
                url = root.has("next") ? root.get("next").asText() : null;
            }
        }
        
        return branches;
    }
    
    @Override
    public String getBranchDiff(String workspaceId, String repoIdOrSlug, String baseBranch, String compareBranch) throws IOException {
        // Bitbucket Cloud: GET /repositories/{workspace}/{repo_slug}/diff/{spec}
        // spec format: baseBranch..compareBranch or baseBranch...compareBranch (three dots for merge-base)
        // Using two dots for direct diff between branches
        String spec = URLEncoder.encode(baseBranch + ".." + compareBranch, StandardCharsets.UTF_8);
        String url = API_BASE + "/repositories/" + workspaceId + "/" + repoIdOrSlug + "/diff/" + spec;
        
        Request request = new Request.Builder()
                .url(url)
                .header("Accept", "text/plain")
                .get()
                .build();
        
        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw createException("get branch diff", response);
            }
            
            ResponseBody body = response.body();
            return body != null ? body.string() : "";
        }
    }

    @Override
    public Optional<Map<Long, PullRequestState>> getPullRequestStates(
            String workspace, String repo, List<Long> numbers) throws IOException {
        Map<Long, PullRequestState> states = new HashMap<>();
        for (int start = 0; start < numbers.size(); start += DEFAULT_PAGE_SIZE) {
            var batch = numbers.subList(start, Math.min(start + DEFAULT_PAGE_SIZE, numbers.size()));
            String ids = batch.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(","));
            String url = HttpUrl.get(API_BASE + "/repositories/" + workspace + "/" + repo + "/pullrequests")
                    .newBuilder().addQueryParameter("pagelen", String.valueOf(DEFAULT_PAGE_SIZE))
                    .addQueryParameter("state", "OPEN").addQueryParameter("state", "MERGED")
                    .addQueryParameter("state", "DECLINED").addQueryParameter("state", "SUPERSEDED")
                    .addQueryParameter("q", "id IN (" + ids + ")")
                    .addQueryParameter("fields", "values.id,values.state,next").build().toString();
            while (url != null) {
                try (Response response = httpClient.newCall(new Request.Builder().url(url).build()).execute()) {
                    if (!response.isSuccessful()) throw createException("list pull request states", response);
                    JsonNode page = objectMapper.readTree(response.body().string());
                    for (JsonNode row : page.path("values")) {
                        long number = row.path("id").asLong();
                        if (batch.contains(number)) VcsClient.pullRequestState(row.path("state").asText())
                                .ifPresent(state -> states.put(number, state));
                    }
                    url = getTextOrNull(page, "next");
                }
            }
        }
        return Optional.of(states);
    }

    @Override
    public VcsPullRequest getPullRequest(
            String workspaceId,
            String repoIdOrSlug,
            long pullRequestNumber
    ) throws IOException {
        GetPullRequestAction.PullRequestMetadata metadata =
                new GetPullRequestAction(httpClient).getPullRequest(
                        workspaceId, repoIdOrSlug, String.valueOf(pullRequestNumber));
        String targetHeadCommit = resolveCommitHashIfNeeded(
                workspaceId, repoIdOrSlug, metadata.getDestRef(), metadata.getDestinationCommit());
        String baseCommit = targetHeadCommit;
        String headCommit = resolveCommitHashIfNeeded(
                workspaceId, repoIdOrSlug, metadata.getSourceRef(), metadata.getSourceCommit());
        String state = metadata.getState();
        return new VcsPullRequest(
                pullRequestNumber,
                metadata.getTitle(),
                metadata.getDescription(),
                metadata.getSourceRef(),
                metadata.getDestRef(),
                targetHeadCommit,
                baseCommit,
                headCommit,
                state,
                "MERGED".equalsIgnoreCase(state),
                null, metadata.getAuthorId(), metadata.getAuthorName());
    }

    @Override
    public List<VcsPullRequestComment> getPullRequestCommentThread(
            String workspaceId,
            String repoIdOrSlug,
            long pullRequestNumber,
            String triggeringCommentId,
            String parentOrThreadId,
            boolean inlineComment
    ) throws IOException {
        if (triggeringCommentId == null) {
            return List.of();
        }

        List<JsonNode> comments = new ArrayList<>();
        String url = API_BASE + "/repositories/" + workspaceId + "/" + repoIdOrSlug
                + "/pullrequests/" + pullRequestNumber + "/comments?pagelen=100";
        while (url != null) {
            Request request = new Request.Builder()
                    .url(url)
                    .header("Accept", "application/json")
                    .get()
                    .build();
            try (Response response = httpClient.newCall(request).execute()) {
                if (!response.isSuccessful()) {
                    throw createException("list pull request comments", response);
                }
                JsonNode page = objectMapper.readTree(response.body().string());
                JsonNode values = page.path("values");
                if (values.isArray()) {
                    values.forEach(comment -> comments.add(comment.deepCopy()));
                }
                url = page.hasNonNull("next") ? page.path("next").asText() : null;
            }
        }

        Map<String, JsonNode> commentsById = new HashMap<>();
        comments.forEach(comment -> commentsById.put(comment.path("id").asText(), comment));

        String rootId = parentOrThreadId == null || parentOrThreadId.isBlank()
                ? triggeringCommentId
                : parentOrThreadId;
        JsonNode ancestor = commentsById.get(rootId);
        while (ancestor != null) {
            String parentId = bitbucketParentId(ancestor);
            if (parentId == null || !commentsById.containsKey(parentId)) {
                break;
            }
            rootId = parentId;
            ancestor = commentsById.get(rootId);
        }

        Set<String> threadIds = new LinkedHashSet<>();
        threadIds.add(rootId);
        boolean changed;
        do {
            changed = false;
            for (JsonNode comment : comments) {
                String id = comment.path("id").asText();
                String parentId = bitbucketParentId(comment);
                if (parentId != null && threadIds.contains(parentId)) {
                    changed |= threadIds.add(id);
                }
            }
        } while (changed);

        final String threadRootId = rootId;
        return comments.stream()
                .filter(comment -> threadIds.contains(comment.path("id").asText()))
                .filter(comment -> !comment.path("deleted").asBoolean(false))
                .sorted(Comparator.comparing(comment -> comment.path("created_on").asText("")))
                .map(comment -> new VcsPullRequestComment(
                        comment.path("id").asText(),
                        bitbucketParentId(comment),
                        threadRootId,
                        bitbucketUsername(comment.path("user")),
                        comment.path("content").path("raw").asText(null),
                        comment.path("created_on").asText(null)))
                .toList();
    }

    private static String bitbucketParentId(JsonNode comment) {
        JsonNode parent = comment.path("parent");
        return parent.isObject() && parent.hasNonNull("id")
                ? parent.path("id").asText()
                : null;
    }

    private static String bitbucketUsername(JsonNode user) {
        if (user.hasNonNull("nickname")) {
            return user.path("nickname").asText();
        }
        if (user.hasNonNull("display_name")) {
            return user.path("display_name").asText();
        }
        return user.path("username").asText(null);
    }

    @Override
    public String getPullRequestDiff(
            String workspaceId,
            String repoIdOrSlug,
            long pullRequestNumber
    ) throws IOException {
        return new GetPullRequestDiffAction(httpClient).getPullRequestDiff(
                workspaceId, repoIdOrSlug, String.valueOf(pullRequestNumber));
    }

    @Override
    public String getMergedPullRequestDiff(String workspace, String repo, long number,
                                           String previous, String head) throws IOException {
        if (gitScope == null || !BitbucketGitRepository.isCommit(head)) {
            return getPullRequestDiff(workspace, repo, number);
        }
        try {
            var local = git(workspace, repo);
            var parents = local.parents(head);
            if (parents.size() == 2 && (previous == null || previous.equals(parents.get(0)))) {
                return local.diff(parents.get(0), head);
            }
        } catch (IOException failure) {
            fallback("merge commit", failure);
        }
        try {
            return getPullRequestDiff(workspace, repo, number);
        } catch (org.rostilos.codecrow.vcsclient.VcsRateLimitException limited) {
            if (!BitbucketGitRepository.isCommit(previous) || previous.equalsIgnoreCase(head)) throw limited;
            try {
                var local = git(workspace, repo);
                log.warn("Merged PR diff rate limited, using the pinned branch transition for PR #{}", number);
                return local.rangeDiff(previous, head);
            } catch (IOException unavailable) {
                limited.addSuppressed(unavailable);
                throw limited;
            }
        }
    }

    @Override
    public String getHistoryCommitDiff(String workspace, String repo, String hash) throws IOException {
        if (gitScope == null) throw new IOException("Local Bitbucket history unavailable");
        return git(workspace, repo).historyDiff(hash);
    }

    @Override
    public String getCommitDiff(
            String workspaceId,
            String repoIdOrSlug,
            String commitHash
    ) throws IOException {
        if (gitScope != null && BitbucketGitRepository.isCommit(commitHash)) {
            try {
                return git(workspaceId, repoIdOrSlug).commitDiff(commitHash);
            } catch (IOException failure) {
                fallback("commit diff", failure);
            }
        }
        return new GetCommitDiffAction(httpClient).getCommitDiff(
                workspaceId, repoIdOrSlug, commitHash);
    }

    @Override
    public String getCommitRangeDiff(
            String workspaceId,
            String repoIdOrSlug,
            String baseCommitHash,
            String headCommitHash
    ) throws IOException {
        if (gitScope != null && BitbucketGitRepository.isCommit(baseCommitHash)
                && BitbucketGitRepository.isCommit(headCommitHash)) {
            try {
                return git(workspaceId, repoIdOrSlug).rangeDiff(baseCommitHash, headCommitHash);
            } catch (IOException failure) {
                fallback("commit range", failure);
            }
        }
        return new GetCommitRangeDiffAction(httpClient).getCommitRangeDiff(
                workspaceId, repoIdOrSlug, baseCommitHash, headCommitHash);
    }

    @Override
    public boolean fileExists(
            String workspaceId,
            String repoIdOrSlug,
            String branchOrCommit,
            String filePath
    ) throws IOException {
        if (gitScope != null && BitbucketGitRepository.isCommit(branchOrCommit)) {
            BitbucketGitRepository.validateFilePath(filePath);
            try {
                return git(workspaceId, repoIdOrSlug).exists(branchOrCommit, filePath);
            } catch (BitbucketGitArchiveDownloader.GitReadRejected rejected) {
                throw rejected;
            } catch (IOException failure) {
                fallback("file existence", failure);
            }
        }
        return new CheckFileExistsInBranchAction(httpClient).fileExists(
                workspaceId, repoIdOrSlug, branchOrCommit, filePath);
    }

    @Override
    public Long findPullRequestForCommit(
            String workspaceId,
            String repoIdOrSlug,
            String commitHash
    ) throws IOException {
        String url = API_BASE + "/repositories/" + workspaceId + "/" + repoIdOrSlug
                + "/commit/" + commitHash + "/pullrequests";
        Request request = new Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .get()
                .build();
        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                log.warn("Failed to find Bitbucket PR for commit {}: HTTP {}", commitHash, response.code());
                return null;
            }
            JsonNode root = objectMapper.readTree(
                    response.body() != null ? response.body().string() : "{}");
            JsonNode pullRequests = root.path("values");
            if (!pullRequests.isArray() || pullRequests.isEmpty()) {
                return null;
            }
            for (JsonNode pullRequest : pullRequests) {
                if ("MERGED".equalsIgnoreCase(pullRequest.path("state").asText())) {
                    return pullRequest.path("id").asLong();
                }
            }
            return pullRequests.get(0).path("id").asLong();
        } catch (Exception error) {
            log.warn("Error finding Bitbucket PR for commit {}: {}",
                    commitHash, error.getMessage());
            return null;
        }
    }

    private String resolveCommitHashIfNeeded(
            String workspaceId,
            String repoIdOrSlug,
            String branch,
            String commitHash
    ) throws IOException {
        if (commitHash == null || commitHash.isBlank() || commitHash.length() >= 40) {
            return commitHash;
        }
        if (archiveDownloader != null && branch != null && !branch.isBlank() && !branch.startsWith("-")
                && commitHash.matches("(?i)[a-f0-9]{7,39}")) {
            try {
                String tip = archiveDownloader.branchHead(workspaceId, repoIdOrSlug, branch);
                if (tip.regionMatches(true, 0, commitHash, 0, commitHash.length())) return tip;
            } catch (IOException failure) {
                fallback("commit resolution", failure);
            }
        }
        return new GetCommitAction(httpClient).resolveCommitHash(
                workspaceId, repoIdOrSlug, commitHash);
    }

    @Override
    public List<VcsCollaborator> getRepositoryCollaborators(String workspaceId, String repoIdOrSlug) throws IOException {
        List<VcsCollaborator> collaborators = new ArrayList<>();
        
        // Use the workspace permissions API for repository-level permissions
        // GET /workspaces/{workspace}/permissions/repositories/{repo_slug}
        String url = API_BASE + "/workspaces/" + workspaceId + "/permissions/repositories/" + repoIdOrSlug + "?pagelen=" + DEFAULT_PAGE_SIZE;
        
        while (url != null) {
            Request request = new Request.Builder()
                    .url(url)
                    .header("Accept", "application/json")
                    .get()
                    .build();
            
            try (Response response = httpClient.newCall(request).execute()) {
                if (!response.isSuccessful()) {
                    // 403 might mean we don't have permission to view collaborators
                    if (response.code() == 403) {
                        throw new IOException("No permission to view repository collaborators. " +
                            "Ensure the connection has 'workspace:read' and 'repository:read' scopes.");
                    }
                    throw createException("get repository collaborators", response);
                }
                
                JsonNode root = objectMapper.readTree(response.body().string());
                JsonNode values = root.get("values");
                
                if (values != null && values.isArray()) {
                    for (JsonNode permNode : values) {
                        VcsCollaborator collab = parseCollaboratorPermission(permNode);
                        if (collab != null) {
                            collaborators.add(collab);
                        }
                    }
                }
                
                url = root.has("next") && !root.get("next").isNull() ? root.get("next").asText() : null;
            }
        }
        
        return collaborators;
    }
    
    /**
     * Parse a collaborator from Bitbucket's permission response.
     * Response format:
     * {
     *   "permission": "read|write|admin",
     *   "user": {
     *     "uuid": "{...}",
     *     "username": "...",
     *     "display_name": "...",
     *     "links": { "avatar": { "href": "..." }, "html": { "href": "..." } }
     *   }
     * }
     */
    private VcsCollaborator parseCollaboratorPermission(JsonNode permNode) {
        if (permNode == null) return null;
        
        String permission = getTextOrNull(permNode, "permission");
        JsonNode userNode = permNode.get("user");
        
        if (userNode == null) {
            // Could be a group permission, skip for now
            return null;
        }
        
        String uuid = userNode.has("uuid") ? normalizeUuid(userNode.get("uuid").asText()) : null;
        String username = getTextOrNull(userNode, "username");
        String displayName = getTextOrNull(userNode, "display_name");
        
        // Account ID is the preferred unique identifier for Bitbucket users
        String accountId = getTextOrNull(userNode, "account_id");
        String userId = accountId != null ? accountId : uuid;
        
        String avatarUrl = null;
        String htmlUrl = null;
        if (userNode.has("links")) {
            JsonNode links = userNode.get("links");
            if (links.has("avatar") && links.get("avatar").has("href")) {
                avatarUrl = links.get("avatar").get("href").asText();
            }
            if (links.has("html") && links.get("html").has("href")) {
                htmlUrl = links.get("html").get("href").asText();
            }
        }
        
        return new VcsCollaborator(userId, username, displayName, avatarUrl, permission, htmlUrl);
    }
    
}
