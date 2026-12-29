package org.rostilos.codecrow.vcsclient.bitbucket.cloud;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.rostilos.codecrow.vcsclient.VcsRateLimitException;
import org.rostilos.codecrow.vcsclient.model.VcsCommit;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipFile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BitbucketGitAnalysisTest {
    @TempDir Path source;
    private final BitbucketGitArchiveDownloader.GitCommandRunner runner =
            new BitbucketGitArchiveDownloader.SystemGitCommandRunner("git", Duration.ofSeconds(20));
    private final List<Path> directories = new ArrayList<>();
    private final List<List<String>> fetches = new ArrayList<>();
    private final List<String> api = new ArrayList<>();
    private String root;
    private String target;
    private String head;
    private String previous;

    private String git(String... arguments) throws IOException {
        return runner.run(source, Map.of("GIT_CONFIG_GLOBAL", "/dev/null"), List.of(arguments)).strip();
    }

    private String commit(String message) throws IOException {
        git("add", ".");
        git("commit", "-qm", message);
        return git("rev-parse", "HEAD");
    }

    @BeforeEach
    void setup() throws IOException {
        git("init", "-q", "-b", "main");
        git("config", "user.name", "Local reviewer");
        git("config", "user.email", "reviewer@example.test");
        Files.writeString(source.resolve("app.txt"), "old\n");
        Files.writeString(source.resolve("obsolete.txt"), "remove\n");
        root = commit("initial");
        Files.writeString(source.resolve("target.txt"), "destination only\n");
        target = commit("diverged");
        git("checkout", "-qb", "feature/one", root);
        Files.writeString(source.resolve("app.txt"), "changed\n");
        previous = commit("change\n\nsecond paragraph");
        Files.move(source.resolve("obsolete.txt"), source.resolve("renamed.txt"));
        Files.createSymbolicLink(source.resolve("link"), Path.of("app.txt"));
        head = commit("rename");
    }

    private BitbucketCloudClient client(BitbucketCloudClient.GitScope scope) {
        var http = new OkHttpClient.Builder().addInterceptor(chain -> {
            api.add(chain.request().url().encodedPath());
            return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(429).message("quota")
                    .body(ResponseBody.create("quota", MediaType.get("text/plain"))).build();
        }).build();
        var downloader = new BitbucketGitArchiveDownloader("test-only", (dir, env, arguments) -> {
            if (arguments.get(0).equals("remote")) {
                directories.add(dir);
                arguments = List.of("remote", "add", "origin", source.toUri().toString());
            }
            if (arguments.get(0).equals("fetch")) fetches.add(arguments);
            return runner.run(dir, env, arguments);
        });
        return new BitbucketCloudClient(http, null, downloader, scope);
    }

    @Test
    void oneFetchForDivergedPrDeltaChecksHistoryAndBothArchivesUnderRestCooldown() throws Exception {
        try (var scope = new BitbucketCloudClient.GitScope()) {
            var client = client(scope);
            assertThat(client.getLatestCommitHash("ws", "repo", "feature/one")).isEqualTo(head);
            assertThat(client.getCommitRangeDiff("ws", "repo", target, head))
                    .contains("-old\n+changed", "rename from obsolete.txt", "rename to renamed.txt")
                    .doesNotContain("target.txt");
            assertThat(client.getCommitRangeDiff("ws", "repo", previous, head))
                    .contains("rename from obsolete.txt").doesNotContain("+changed");
            var history = client.getCommitHistoryUntil("ws", "repo", head, target, 1000);
            assertThat(history).extracting(VcsCommit::hash).containsExactly(head, previous, root);
            assertThat(history.get(1).authorEmail()).isEqualTo("reviewer@example.test");
            assertThat(history.get(1).message()).contains("second paragraph");
            assertThat(client.getHistoryCommitDiff("ws", "repo", previous)).contains("+changed");
            var nextStage = client(scope);
            assertThat(nextStage.getMergeBase("ws", "repo", target, head)).isEqualTo(root);
            assertThat(nextStage.getFileContent("ws", "repo", "app.txt", root)).isEqualTo("old\n");
            assertThat(nextStage.getFileContent("ws", "repo", "app.txt", head)).isEqualTo("changed\n");
            assertThat(nextStage.getFileContent("ws", "repo", "missing", head)).isNull();
            assertThat(nextStage.fileExists("ws", "repo", head, "missing")).isFalse();
            assertThatThrownBy(() -> nextStage.fileExists("ws", "repo", head, "link")).isInstanceOf(IOException.class);
            assertThatThrownBy(() -> nextStage.getFileContent("ws", "repo", "link", head)).isInstanceOf(IOException.class);
            assertThatThrownBy(() -> nextStage.getFileContent("ws", "repo", "../app.txt", head)).isInstanceOf(IOException.class);
            for (String revision : List.of(head, target)) {
                Path zip = source.resolve(revision + ".zip");
                nextStage.downloadRepositoryArchiveToFile("ws", "repo", revision, zip);
                try (var archive = new ZipFile(zip.toFile())) {
                    var names = archive.stream().map(entry -> entry.getName().replaceFirst("^[^/]+/", "")).toList();
                    assertThat(names).doesNotContain("link", ".git/config");
                    if (revision.equals(head)) assertThat(names).contains("renamed.txt").doesNotContain("target.txt");
                    else assertThat(names).contains("target.txt", "obsolete.txt").doesNotContain("renamed.txt");
                }
            }
            assertThat(fetches).hasSize(1);
            assertThat(api).isEmpty();
        }
        directories.forEach(path -> assertThat(path).doesNotExist());
    }

    @Test
    void branchPushUsesPinnedHeadAndLocalEvidenceEvenForLongHistory() throws Exception {
        String tip = head;
        for (int i = 0; i < 36; i++) {
            Files.writeString(source.resolve("app.txt"), "edit " + i + "\n");
            tip = commit("edit " + i);
        }
        Files.writeString(source.resolve("app.txt"), "future\n");
        commit("not in event");
        try (var scope = new BitbucketCloudClient.GitScope()) {
            var client = client(scope);
            var history = client.getCommitHistoryUntil("ws", "repo", tip, head, 1000);
            assertThat(history).hasSize(37);
            assertThat(history.get(0).hash()).isEqualTo(tip);
            for (VcsCommit entry : history.subList(0, 36)) {
                assertThat(client.getHistoryCommitDiff("ws", "repo", entry.hash())).contains("+edit");
            }
            assertThat(client.getCommitHistory("ws", "repo", tip, 1).get(0).parentHashes()).hasSize(1);
            assertThat(client.getCommitRangeDiff("ws", "repo", head, tip)).contains("+edit 35").doesNotContain("future");
            assertThat(fetches).hasSize(2);
            assertThat(api).isEmpty();
        }
    }

    @Test
    void firstCommitAndMergeUseRootAndFirstParentSemanticsAndSeparateRepositories() throws Exception {
        git("checkout", "-q", "main");
        git("merge", "-q", "--no-ff", "-m", "merge", head);
        String merge = git("rev-parse", "HEAD");
        try (var scope = new BitbucketCloudClient.GitScope()) {
            var client = client(scope);
            assertThat(client.getCommitDiff("ws", "repo", root)).contains("+old");
            assertThat(client.getMergedPullRequestDiff("ws", "repo", 1, target, merge))
                    .contains("+changed").doesNotContain("target.txt");
            assertThat(client.getCommitDiff("ws", "other", merge)).contains("+changed");
            assertThat(directories).hasSize(2).doesNotHaveDuplicates();
            assertThat(api).isEmpty();
        }
        try (var other = new BitbucketCloudClient.GitScope()) {
            assertThat(client(other).getCommitDiff("ws", "repo", merge)).contains("+changed");
            assertThat(directories).hasSize(3).doesNotHaveDuplicates();
        }
    }

    @Test
    void clientCannotReopenAClosedCheckoutThroughALateFileRead() throws Exception {
        var scope = new BitbucketCloudClient.GitScope();
        var client = client(scope);
        try (scope) {
            assertThat(client.getFileContent("ws", "repo", "app.txt", head)).isEqualTo("changed\n");
        }
        assertThatThrownBy(() -> client.getFileContent("ws", "repo", "app.txt", head))
                .isInstanceOf(IOException.class);
        assertThat(directories).hasSize(1);
        assertThat(directories.get(0)).doesNotExist();
        assertThat(api).isEmpty();
    }

    @Test
    void shallowShortcutMustNotHideTheNewerCommonAncestor() throws Exception {
        String common = target;
        String left = common, right = common;
        String tree = git("rev-parse", common + "^{tree}");
        for (int i = 0; i < 40; i++) {
            left = git("commit-tree", tree, "-p", left, "-m", "left " + i);
            right = git("commit-tree", tree, "-p", right, "-m", "right " + i);
        }
        // Both tips have a short path to root and a hidden path to common.
        String base = git("commit-tree", tree, "-p", left, "-p", root, "-m", "base");
        String tip = git("commit-tree", git("rev-parse", root + "^{tree}"), "-p", right, "-p", root, "-m", "tip");
        git("branch", "base-tip", base);
        git("branch", "head-tip", tip);
        try (var scope = new BitbucketCloudClient.GitScope()) {
            var client = client(scope);
            assertThat(client.getMergeBase("ws", "repo", base, tip)).isEqualTo(common);
            assertThat(client.getCommitRangeDiff("ws", "repo", base, tip)).contains("-destination only");
            assertThat(fetches).hasSize(2);
            assertThat(api).isEmpty();
        }
    }

    @Test
    void fastForwardWithoutABaselineRetainsTheCooldownInsteadOfOnlyTheLastCommit() {
        try (var scope = new BitbucketCloudClient.GitScope()) {
            var client = client(scope);
            assertThatThrownBy(() -> client.getMergedPullRequestDiff("ws", "repo", 42L, null, head))
                    .isInstanceOf(VcsRateLimitException.class);
            assertThat(api).containsExactly("/2.0/repositories/ws/repo/pullrequests/42/diff");
        }
    }

    @Test
    void fastForwardDuringCooldownUsesTheLocalBranchRangeWithoutASecondHttpRequest() throws Exception {
        try (var scope = new BitbucketCloudClient.GitScope()) {
            var client = client(scope);
            assertThat(client.getMergedPullRequestDiff("ws", "repo", 42L, root, head))
                    .contains("+changed", "rename from obsolete.txt");
            assertThat(api).containsExactly("/2.0/repositories/ws/repo/pullrequests/42/diff");
        }
    }

    @Test
    void unavailableHistoryDoesNotFanOutAndCoreFallbackRetainsTypedCooldown() {
        try (var scope = new BitbucketCloudClient.GitScope()) {
            var client = client(scope);
            assertThatThrownBy(() -> client.getCommitRangeDiff("ws", "repo", "f".repeat(40), head))
                    .isInstanceOf(VcsRateLimitException.class);
            assertThat(api).hasSize(1);
            for (String revision : List.of(head, previous, root)) {
                assertThatThrownBy(() -> client.getHistoryCommitDiff("ws", "repo", revision))
                        .isInstanceOf(IOException.class);
            }
            assertThat(fetches).hasSize(1);
            assertThat(api).hasSize(1);
        }
    }
}
