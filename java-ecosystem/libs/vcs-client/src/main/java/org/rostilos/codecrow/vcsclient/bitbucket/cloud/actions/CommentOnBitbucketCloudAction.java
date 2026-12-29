package org.rostilos.codecrow.vcsclient.bitbucket.cloud.actions;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.*;
import org.rostilos.codecrow.core.model.vcs.VcsRepoInfo;
import org.rostilos.codecrow.vcsclient.bitbucket.model.comment.BitbucketCommentContent;
import org.rostilos.codecrow.vcsclient.bitbucket.model.comment.BitbucketSummarizeComment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

//TODO: bstract or a single client class for actions
public class CommentOnBitbucketCloudAction {
    private final OkHttpClient authorizedOkHttpClient;
    private final VcsRepoInfo vcsRepoInfo;
    private final Long prNumber;

    private static final MediaType APPLICATION_JSON_MEDIA_TYPE = MediaType.get("application/json");
    private static final Logger LOGGER = LoggerFactory.getLogger(CommentOnBitbucketCloudAction.class);
    private static final String AI_SUMMARIZE_MARKER = "[codecrow-ai-summarize]: #";
    private static final String LEGACY_AI_SUMMARIZE_MARKER = "[Codecrow AI Summarize]";
    private static final Pattern CODECROW_HTML_MARKER = Pattern.compile(
            "<!--\\s*(codecrow-[^>]*?)\\s*-->", Pattern.CASE_INSENSITIVE);

    public CommentOnBitbucketCloudAction(
            OkHttpClient authorizedOkHttpClient,
            VcsRepoInfo vcsRepoInfo,
            Long prNumber
    ) {
        this.authorizedOkHttpClient = authorizedOkHttpClient;
        this.vcsRepoInfo = vcsRepoInfo;
        this.prNumber = prNumber;
    }

    public void postSummaryResult(String textContent) throws IOException {
        postSummaryResultWithId(textContent);
    }

    /**
     * Post a summary result comment and return the comment ID.
     * @param textContent The markdown content to post
     * @return The ID of the created comment
     */
    public String postSummaryResultWithId(String textContent) throws IOException {
        String workspace = vcsRepoInfo.getRepoWorkspace();
        String repoSlug = vcsRepoInfo.getRepoSlug();

        // Validate that we have proper workspace/repo values (not UUIDs with braces)
        if (workspace != null && workspace.startsWith("{") && workspace.endsWith("}")) {
            LOGGER.error("Invalid workspace format (UUID with braces): {}. Expected workspace slug.", workspace);
            throw new IOException("Invalid workspace format. VCS binding has UUID instead of workspace slug: " + workspace);
        }
        if (repoSlug != null && repoSlug.startsWith("{") && repoSlug.endsWith("}")) {
            LOGGER.error("Invalid repoSlug format (UUID with braces): {}. Expected repository slug.", repoSlug);
            throw new IOException("Invalid repository format. VCS binding has UUID instead of repo slug: " + repoSlug);
        }

        textContent = AI_SUMMARIZE_MARKER + "\n" + hideCodeCrowMarkers(textContent);

        deleteOldSummarizeComments();
        ObjectMapper objectMapper = new ObjectMapper();

        BitbucketCommentContent commentContent = new BitbucketCommentContent(textContent);
        BitbucketSummarizeComment summarizeReport = createSummarizeComment(commentContent);

        String body = objectMapper.writeValueAsString(summarizeReport);
        String apiUrl = String.format("https://api.bitbucket.org/2.0/repositories/%s/%s/pullrequests/%s/comments", workspace, repoSlug, prNumber);
        Request req = new Request.Builder()
                .post(RequestBody.create(body, APPLICATION_JSON_MEDIA_TYPE))
                .url(apiUrl)
                .build();

        LOGGER.info("Create report on bitbucket cloud: {}", apiUrl);

        try (Response response = authorizedOkHttpClient.newCall(req).execute()) {
            String responseBody = validate(response);
            // Parse response to get comment ID
            JsonNode jsonNode = objectMapper.readTree(responseBody);
            if (jsonNode.has("id")) {
                return String.valueOf(jsonNode.get("id").asInt());
            }
            return null;
        }
    }
    
    /**
     * Post a reply to an existing comment.
     * Bitbucket Cloud uses the parent.id field to indicate this is a reply.
     */
    public String postCommentReply(String parentCommentId, String textContent) throws IOException {
        String workspace = vcsRepoInfo.getRepoWorkspace();
        String repoSlug = vcsRepoInfo.getRepoSlug();

        // Validate workspace/repo values
        if (workspace != null && workspace.startsWith("{") && workspace.endsWith("}")) {
            throw new IOException("Invalid workspace format: " + workspace);
        }
        if (repoSlug != null && repoSlug.startsWith("{") && repoSlug.endsWith("}")) {
            throw new IOException("Invalid repository format: " + repoSlug);
        }

        ObjectMapper objectMapper = new ObjectMapper();

        // Bitbucket API format: {"content": {"raw": "text"}, "parent": {"id": 123}}
        String body = objectMapper.writeValueAsString(new java.util.HashMap<String, Object>() {{
            put("content", new java.util.HashMap<String, String>() {{
                put("raw", hideCodeCrowMarkers(textContent));
            }});
            put("parent", new java.util.HashMap<String, Object>() {{
                put("id", Integer.parseInt(parentCommentId));
            }});
        }});

        String apiUrl = String.format("https://api.bitbucket.org/2.0/repositories/%s/%s/pullrequests/%s/comments", 
            workspace, repoSlug, prNumber);
        
        Request req = new Request.Builder()
                .post(RequestBody.create(body, APPLICATION_JSON_MEDIA_TYPE))
                .url(apiUrl)
                .build();

        LOGGER.info("Posting reply to comment {} on bitbucket cloud: {}", parentCommentId, apiUrl);

        try (Response response = authorizedOkHttpClient.newCall(req).execute()) {
            String responseBody = validate(response);

            JsonNode root = objectMapper.readTree(responseBody);
            if (root.has("id")) {
                return root.get("id").asText();
            }
            return "bitbucket-reply-" + System.currentTimeMillis();
        }
    }
    
    /**
     * Post a simple comment without the summarize marker or deletion.
     */
    public String postSimpleComment(String textContent) throws IOException {
        String workspace = vcsRepoInfo.getRepoWorkspace();
        String repoSlug = vcsRepoInfo.getRepoSlug();

        ObjectMapper objectMapper = new ObjectMapper();
        BitbucketCommentContent commentContent = new BitbucketCommentContent(
                hideCodeCrowMarkers(textContent));
        BitbucketSummarizeComment comment = createSummarizeComment(commentContent);

        String body = objectMapper.writeValueAsString(comment);
        String apiUrl = String.format("https://api.bitbucket.org/2.0/repositories/%s/%s/pullrequests/%s/comments", 
            workspace, repoSlug, prNumber);
        
        Request req = new Request.Builder()
                .post(RequestBody.create(body, APPLICATION_JSON_MEDIA_TYPE))
                .url(apiUrl)
                .build();

        LOGGER.info("Posting comment to bitbucket cloud: {}", apiUrl);

        try (Response response = authorizedOkHttpClient.newCall(req).execute()) {
            String responseBody = validate(response);
            JsonNode root = objectMapper.readTree(responseBody);
            if (root.has("id")) {
                return root.get("id").asText();
            }
            return "bitbucket-comment-" + System.currentTimeMillis();
        }
    }

    /**
     * Post a pull-request comment attached to a line on the destination side of
     * the Bitbucket diff.
     *
     * <p>Bitbucket Cloud uses {@code inline.path} and {@code inline.to} for a
     * comment on a line in the proposed file. This is a native review thread,
     * not a Code Insights annotation.</p>
     */
    public String postInlineComment(String filePath, int lineNumber, String textContent) throws IOException {
        return postInlineComment(filePath, lineNumber, textContent,
                org.rostilos.codecrow.core.model.codeanalysis.IssueAnchorSide.HEAD);
    }

    public String postInlineComment(String filePath, int lineNumber, String textContent,
            org.rostilos.codecrow.core.model.codeanalysis.IssueAnchorSide anchorSide) throws IOException {
        if (filePath == null || filePath.isBlank()) {
            throw new IllegalArgumentException("Inline comment file path must not be blank");
        }
        if (lineNumber <= 0) {
            throw new IllegalArgumentException("Inline comment line number must be positive");
        }
        if (textContent == null || textContent.isBlank()) {
            throw new IllegalArgumentException("Inline comment content must not be blank");
        }

        String workspace = vcsRepoInfo.getRepoWorkspace();
        String repoSlug = vcsRepoInfo.getRepoSlug();
        ObjectMapper objectMapper = new ObjectMapper();

        Map<String, Object> inline = new LinkedHashMap<>();
        inline.put("path", filePath);
        inline.put(anchorSide == org.rostilos.codecrow.core.model.codeanalysis.IssueAnchorSide.BASE ? "from" : "to", lineNumber);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", Map.of("raw", hideCodeCrowMarkers(textContent)));
        payload.put("inline", inline);

        String body = objectMapper.writeValueAsString(payload);
        String apiUrl = String.format(
                "https://api.bitbucket.org/2.0/repositories/%s/%s/pullrequests/%s/comments",
                workspace, repoSlug, prNumber);

        Request request = new Request.Builder()
                .post(RequestBody.create(body, APPLICATION_JSON_MEDIA_TYPE))
                .url(apiUrl)
                .build();

        LOGGER.info("Posting inline comment to Bitbucket Cloud PR {} at {}:{}",
                prNumber, filePath, lineNumber);

        try (Response response = authorizedOkHttpClient.newCall(request).execute()) {
            String responseBody = validate(response);
            JsonNode root = objectMapper.readTree(responseBody);
            if (root.has("id")) {
                return root.get("id").asText();
            }
            return "bitbucket-inline-comment-" + System.currentTimeMillis();
        }
    }

    private void deleteComment(JsonNode comment) throws IOException {
        JsonNode content = comment.path("content").path("raw");
        if (content.asText().contains(AI_SUMMARIZE_MARKER)
                || content.asText().contains(LEGACY_AI_SUMMARIZE_MARKER)) {
            String deleteUrl = comment.path("links").path("self").path("href").asText();

            Request deleteRequest = new Request.Builder()
                    .delete()
                    .url(deleteUrl)
                    .build();

            try (Response deleteResponse = authorizedOkHttpClient.newCall(deleteRequest).execute()) {
                if (deleteResponse.isSuccessful()) {
                    LOGGER.debug("Deleted comment ID: {}", comment.get("id").asInt());
                } else {
                    LOGGER.debug("Failed to delete comment ID: {}", comment.get("id").asInt());
                }
            }
        }
    }
    
    /**
     * Delete a comment by its ID.
     */
    public void deleteCommentById(String commentId) throws IOException {
        String workspace = vcsRepoInfo.getRepoWorkspace();
        String repoSlug = vcsRepoInfo.getRepoSlug();
        
        String deleteUrl = String.format(
            "https://api.bitbucket.org/2.0/repositories/%s/%s/pullrequests/%s/comments/%s",
            workspace, repoSlug, prNumber, commentId
        );

        Request deleteRequest = new Request.Builder()
                .delete()
                .url(deleteUrl)
                .build();

        try (Response deleteResponse = authorizedOkHttpClient.newCall(deleteRequest).execute()) {
            if (deleteResponse.isSuccessful()) {
                LOGGER.debug("Deleted comment ID: {}", commentId);
            } else {
                org.rostilos.codecrow.vcsclient.VcsRateLimitException.check(deleteResponse,
                        deleteResponse.code() == 403 && deleteResponse.body() != null ? deleteResponse.peekBody(65_536).string() : "");
                LOGGER.debug("Failed to delete comment ID: {}", commentId);
            }
        }
    }
    
    /**
     * Update an existing comment's content.
     * Uses PUT request to Bitbucket API.
     */
    public void updateComment(String commentId, String newContent) throws IOException {
        String workspace = vcsRepoInfo.getRepoWorkspace();
        String repoSlug = vcsRepoInfo.getRepoSlug();

        ObjectMapper objectMapper = new ObjectMapper();
        BitbucketCommentContent commentContent = new BitbucketCommentContent(
                hideCodeCrowMarkers(newContent));
        BitbucketSummarizeComment comment = createSummarizeComment(commentContent);

        String body = objectMapper.writeValueAsString(comment);
        String apiUrl = String.format(
            "https://api.bitbucket.org/2.0/repositories/%s/%s/pullrequests/%s/comments/%s",
            workspace, repoSlug, prNumber, commentId
        );

        Request request = new Request.Builder()
                .put(RequestBody.create(body, APPLICATION_JSON_MEDIA_TYPE))
                .url(apiUrl)
                .build();

        LOGGER.info("Updating comment {} on bitbucket cloud: {}", commentId, apiUrl);

        try (Response response = authorizedOkHttpClient.newCall(request).execute()) {
            validate(response);
            LOGGER.debug("Successfully updated comment ID: {}", commentId);
        }
    }
    
    public String findCommentByMarker(String marker) throws IOException {
        return findCommentsByMarkers(List.of(marker)).stream().findFirst().orElse(null);
    }

    public List<String> findCommentsByMarkers(List<String> markers) throws IOException {
        return findCommentGroups(Map.of("matches", markers)).get("matches");
    }

    /** Collect every page before any mutation can shift pagination. */
    public Map<String, List<String>> findCommentGroups(Map<String, List<String>> markers) throws IOException {
        var matches = new LinkedHashMap<String, LinkedHashSet<String>>();
        markers.keySet().forEach(group -> matches.put(group, new LinkedHashSet<>()));
        String url = String.format("https://api.bitbucket.org/2.0/repositories/%s/%s/pullrequests/%s/comments?pagelen=100",
                vcsRepoInfo.getRepoWorkspace(), vcsRepoInfo.getRepoSlug(), prNumber);
        var mapper = new ObjectMapper();
        while (url != null) {
            try (Response response = authorizedOkHttpClient.newCall(new Request.Builder().url(url).get().build()).execute()) {
                JsonNode page = mapper.readTree(validate(response));
                for (JsonNode comment : page.path("values")) {
                    if (comment.path("deleted").asBoolean() || !comment.hasNonNull("id")) continue;
                    String content = comment.path("content").path("raw").asText();
                    markers.forEach((group, alternatives) -> {
                        if (alternatives.stream().anyMatch(marker ->
                                content.contains(marker) || content.contains(hideCodeCrowMarkers(marker)))) {
                            matches.get(group).add(comment.path("id").asText());
                        }
                    });
                }
                url = page.hasNonNull("next") ? page.get("next").asText() : null;
            }
        }
        Map<String, List<String>> result = new LinkedHashMap<>();
        matches.forEach((group, ids) -> result.put(group, List.copyOf(ids)));
        return result;
    }

    public int deleteCommentsByMarker(String marker) throws IOException {
        // Collect every page before deleting; mutation otherwise shifts pagination.
        var ids = findCommentsByMarkers(java.util.List.of(marker));
        for (String id : ids) deleteCommentById(id);
        return ids.size();
    }

    private void deleteOldSummarizeComments() throws IOException {
        String workspace = vcsRepoInfo.getRepoWorkspace();
        String repoSlug = vcsRepoInfo.getRepoSlug();

        String apiUrl = String.format("https://api.bitbucket.org/2.0/repositories/%s/%s/pullrequests/%s/comments", workspace, repoSlug, prNumber);

        while (apiUrl != null) {
            Request request = new Request.Builder()
                    .get()
                    .url(apiUrl)
                    .build();

            try (Response response = authorizedOkHttpClient.newCall(request).execute()) {
                if (!response.isSuccessful()) {
                    throw new IOException("Failed to fetch comments: " + response.code());
                }
                ObjectMapper objectMapper = new ObjectMapper();
                JsonNode root = objectMapper.readTree(response.body().string());
                JsonNode comments = root.get("values");

                if (comments != null && comments.isArray()) {
                    for (JsonNode comment : comments) {
                        deleteComment(comment);
                    }
                }

                JsonNode nextNode = root.get("next");
                apiUrl = nextNode != null && !nextNode.isNull() ? nextNode.asText() : null;
            }
        }
    }

    private BitbucketSummarizeComment createSummarizeComment(BitbucketCommentContent commentData) {
        return new BitbucketSummarizeComment(commentData);
    }

    /**
     * Bitbucket Cloud renders HTML comments as literal text. Convert CodeCrow's
     * ownership markers to unused Markdown reference definitions: they remain
     * present in {@code content.raw} for cleanup but do not render in the PR UI.
     */
    private String hideCodeCrowMarkers(String textContent) {
        if (textContent == null || textContent.isEmpty()) {
            return textContent;
        }

        Matcher matcher = CODECROW_HTML_MARKER.matcher(textContent);
        StringBuffer hiddenContent = new StringBuffer();
        while (matcher.find()) {
            String marker = "[" + matcher.group(1).trim() + "]: #";
            matcher.appendReplacement(hiddenContent, Matcher.quoteReplacement(marker));
        }
        matcher.appendTail(hiddenContent);
        return hiddenContent.toString();
    }

    private String validate(Response response) throws IOException {
        if (!response.isSuccessful()) {
            String error = Optional.ofNullable(response.body()).map(b -> {
                try {
                    return b.string();
                } catch (IOException e) {
                    throw new IllegalStateException("Could not retrieve response content", e);
                }
            }).orElse("Request failed but Bitbucket didn't respond with a proper error message");
            org.rostilos.codecrow.vcsclient.VcsRateLimitException.check(response, error);
            throw new IOException(error);
        } else {
            assert response.body() != null;
            return response.body().string();
        }
    }
}
