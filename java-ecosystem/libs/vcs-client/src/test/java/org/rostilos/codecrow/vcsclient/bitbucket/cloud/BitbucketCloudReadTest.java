package org.rostilos.codecrow.vcsclient.bitbucket.cloud;

import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.Test;
import org.rostilos.codecrow.core.model.pullrequest.PullRequestState;
import org.rostilos.codecrow.vcsclient.VcsRateLimitException;
import org.rostilos.codecrow.vcsclient.model.VcsCommit;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BitbucketCloudReadTest {
    private final List<HttpUrl> calls = new ArrayList<>();
    private final List<Long> numbers = LongStream.rangeClosed(1, 51).boxed().toList();

    private BitbucketCloudClient client(int status, String... pages) {
        return new BitbucketCloudClient(http(status, pages));
    }

    private OkHttpClient http(int status, String... pages) {
        return new OkHttpClient.Builder().addInterceptor(chain -> {
            calls.add(chain.request().url());
            return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(status).message("fixture")
                    .body(ResponseBody.create(pages[calls.size() - 1], MediaType.get("application/json"))).build();
        }).build();
    }

    @Test
    void statusSyncRequestsOnlyStateAndIdForBatchesOfFifty() throws IOException {
        var client = client(200, """
                {"values":[{"id":1,"state":"MERGED"},{"id":2,"state":"OPEN"},{"id":3,"state":"unknown"},
                           {"id":120,"state":"DECLINED"}]}
                """, """
                {"values":[{"id":51,"state":"SUPERSEDED"}]}
                """);
        var states = client.getPullRequestStates("ws", "repo", numbers).orElseThrow();
        assertThat(states).containsExactlyInAnyOrderEntriesOf(Map.of(
                1L, PullRequestState.MERGED, 2L, PullRequestState.OPEN, 51L, PullRequestState.DECLINED));
        assertThat(calls).hasSize(2).allSatisfy(url -> {
            assertThat(url.encodedPath()).endsWith("/repo/pullrequests");
            assertThat(url.queryParameterValues("state")).containsExactly("OPEN", "MERGED", "DECLINED", "SUPERSEDED");
            assertThat(url.queryParameter("fields")).isEqualTo("values.id,values.state,next");
        });
        assertThat(calls.get(0).queryParameter("q")).startsWith("id IN (1,2,").endsWith(",50)");
        assertThat(calls.get(1).queryParameter("q")).isEqualTo("id IN (51)");
    }

    @Test
    void cooldownStopsBeforeNextBatchAndPropagatesForMetadata() {
        var client = client(429, "quota", "quota");
        assertThatThrownBy(() -> client.getPullRequestStates("ws", "repo", numbers))
                .isInstanceOf(VcsRateLimitException.class);
        assertThat(calls).hasSize(1);
        assertThatThrownBy(() -> client.getPullRequest("ws", "repo", 42))
                .isInstanceOf(VcsRateLimitException.class);
        assertThat(calls).hasSize(2);
    }

    @Test
    void expandsOnlyMatchingShortMetadataHashesOverGit() throws IOException {
        String head = "a".repeat(40);
        String target = "b".repeat(40);
        String pr = """
                {"source":{"branch":{"name":"feature"},"commit":{"hash":"aaaaaaaaaaaa"}},
                 "destination":{"branch":{"name":"main"},"commit":{"hash":"bbbbbbbbbbbb"}}}
                """;
        var git = new BitbucketGitArchiveDownloader("fixture", (dir, env, args) -> {
            if (!args.get(0).equals("ls-remote")) return "";
            String ref = args.get(args.size() - 1);
            return (ref.endsWith("main") ? target : head) + "\t" + ref;
        });
        var client = new BitbucketCloudClient(http(200, pr, pr.replace("aaaaaaaaaaaa", "cccccccccccc"),
                "{\"hash\":\"" + "c".repeat(40) + "\"}"), null, git, null);
        var resolved = client.getPullRequest("ws", "repo", 42);
        assertThat(resolved.headCommit()).isEqualTo(head);
        assertThat(resolved.targetHeadCommit()).isEqualTo(target);
        assertThat(calls).hasSize(1);
        assertThat(client.getPullRequest("ws", "repo", 43).headCommit()).isEqualTo("c".repeat(40));
        assertThat(calls).hasSize(3);
        assertThat(calls.get(2).encodedPath()).endsWith("/commit/cccccccccccc");
    }

    @Test
    void gitFetchFailureRetainsPinnedFileAndExistenceFallbacksOnlyForSafePaths() throws Exception {
        String commit = "c".repeat(40);
        var git = new BitbucketGitArchiveDownloader("fixture", (dir, env, args) -> {
            if (args.get(0).equals("fetch")) throw new IOException("unavailable");
            return "";
        });
        try (var scope = new BitbucketCloudClient.GitScope()) {
            var client = new BitbucketCloudClient(http(200, "pinned source", ""), null, git, scope);
            assertThat(client.getFileContent("ws", "repo", "src/a + b.java", commit)).isEqualTo("pinned source");
            assertThat(client.fileExists("ws", "repo", commit, "src/a + b.java")).isTrue();
            assertThatThrownBy(() -> client.getFileContent("ws", "repo", "../unsafe", commit))
                    .isInstanceOf(IOException.class);
            assertThatThrownBy(() -> client.fileExists("ws", "repo", commit, "src/../unsafe"))
                    .isInstanceOf(IOException.class);
            Thread.currentThread().interrupt();
            try {
                assertThatThrownBy(() -> client.getFileContent("ws", "repo", "safe", commit))
                        .isInstanceOf(IOException.class);
            } finally {
                Thread.interrupted();
            }
            assertThat(calls).hasSize(2).allSatisfy(url ->
                    assertThat(url.encodedPath()).endsWith("/src/" + commit + "/src/a%20%2B%20b.java"));
        }
    }

    @Test
    void unavailableOptionalHistoryDoesNotStartACommitRequestWithoutAGitScope() {
        var client = client(429, "quota");
        assertThatThrownBy(() -> client.getHistoryCommitDiff("ws", "repo", "f".repeat(40)))
                .isInstanceOf(IOException.class).hasMessageContaining("Local Bitbucket history");
        assertThat(calls).isEmpty();
    }

    @Test
    void historyFallbackStopsAtBoundaryWithoutFetchingOlderPages() throws IOException {
        var client = client(200, """
                {"values":[{"hash":"head"},{"hash":"base"},{"hash":"older"}],
                 "next":"https://api.bitbucket.org/unused"}
                """);
        assertThat(client.getCommitHistoryUntil("ws", "repo", "head", "base", 1000))
                .extracting(VcsCommit::hash).containsExactly("head", "base");
        assertThat(calls).hasSize(1);
    }
}
