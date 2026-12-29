package org.rostilos.codecrow.mcp.generic;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class LocalRepoClientTest {

    @Test
    void completePinnedInventoryProvesAbsenceAndKeepsOverlayPrecedence() throws Exception {
        Path overlay = repository.resolve("overlay");
        Files.createDirectories(overlay.resolve("files"));
        Files.writeString(overlay.resolve("files/added.ts"), "proposed");
        Files.writeString(repository.resolve("existing.ts"), "target");
        Files.writeString(overlay.resolve("manifest.json"), """
                {"changedFiles":["added.ts","deleted.ts","unavailable.ts"],"deletedFiles":["deleted.ts"],
                 "targetRevision":"target-sha","targetFiles":["existing.ts","deleted.ts"]}
                """);
        VcsMcpClient remote = mock(VcsMcpClient.class);
        var client = new LocalRepoClient(remote, repository.toString(), "team", "repo", "main",
                "target-sha", overlay.toString());
        var missing = client.getReviewFileContent("team", "repo", "e2e/playwright.config.ts");
        assertThat(missing.exists()).isFalse();
        assertThat(missing.unavailable()).isFalse();
        assertThat(missing.changed()).isFalse();
        assertThat(missing.deleted()).isFalse();
        assertThat(missing.reason()).contains("pinned target inventory");
        assertThatThrownBy(() -> client.getBranchFileContent("team", "repo", "main", "missing.ts"))
                .isInstanceOf(java.nio.file.NoSuchFileException.class);
        assertThatThrownBy(() -> client.getDirectoryByPath("team", "repo", "main", "missing"))
                .isInstanceOf(java.nio.file.NoSuchFileException.class);
        assertThat(client.getReviewFileContent("team", "repo", "added.ts").content()).isEqualTo("proposed");
        assertThat(client.getReviewFileContent("team", "repo", "existing.ts").content()).isEqualTo("target");
        assertThat(client.getReviewFileContent("team", "repo", "deleted.ts").deleted()).isTrue();
        assertThat(client.getReviewFileContent("team", "repo", "unavailable.ts").unavailable()).isTrue();
        assertThatThrownBy(() -> client.getReviewFileContent("other", "repo", "absent.ts"))
                .hasMessageContaining("request-bound repository");
        assertThatThrownBy(() -> client.getReviewFileContent("team", "repo", "../absent.ts"))
                .hasMessageContaining("escapes");
        verifyNoInteractions(remote);
    }

    @Test
    void inventoryNeverConvertsUnprovenAbsenceOrArchiveOmissionIntoNotFound() throws Exception {
        String[] evidence = {
                "\"targetRevision\":\"target-sha\",\"targetFiles\":[\"missing.ts\"]",
                "\"targetRevision\":\"other-sha\",\"targetFiles\":[]",
                "\"targetFiles\":[]",
                "\"targetRevision\":\"target-sha\",\"targetFiles\":null",
                "\"targetRevision\":\"target-sha\",\"targetFiles\":\"invalid\"",
                "\"targetRevision\":\"target-sha\",\"targetFiles\":[1]",
                "\"targetRevision\":\"target-sha\",\"targetFiles\":[\"../outside\"]"
        };
        for (int i = 0; i < evidence.length; i++) {
            Path overlay = repository.resolve("overlay-" + i);
            Files.createDirectories(overlay.resolve("files"));
            Files.writeString(overlay.resolve("manifest.json"),
                    "{\"changedFiles\":[],\"deletedFiles\":[]," + evidence[i] + "}");
            VcsMcpClient remote = mock(VcsMcpClient.class);
            when(remote.getBranchFileContent("team", "repo", "target-sha", "missing.ts"))
                    .thenReturn("recovered source");
            var client = new LocalRepoClient(remote, repository.toString(), "team", "repo", "main",
                    "target-sha", overlay.toString());
            assertThat(client.getReviewFileContent("team", "repo", "missing.ts").content())
                    .isEqualTo("recovered source");
            verify(remote).getBranchFileContent("team", "repo", "target-sha", "missing.ts");
        }
    }

    @Test
    void literalSearchUsesOnlyTheScopedProposedTreeAndContinuesAtTheNextMatch() throws Exception {
        Path overlay = repository.resolve("overlay");
        Files.createDirectories(overlay.resolve("files"));
        Files.writeString(repository.resolve("changed.txt"), "target only");
        Files.writeString(repository.resolve("deleted.txt"), "needle");
        Files.writeString(overlay.resolve("files/changed.txt"), "needle\n".repeat(21));
        Files.writeString(overlay.resolve("manifest.json"), """
                {"changedFiles":["changed.txt","missing.txt"],"deletedFiles":["deleted.txt"],
                 "targetRevision":"sha","targetFiles":["changed.txt","deleted.txt"]}
                """);
        var remote = mock(VcsMcpClient.class);
        var local = new LocalRepoClient(remote, repository.toString(), "team", "repo", "main", "sha", overlay.toString());
        var first = local.searchReviewSource("team", "repo", "needle", null, null, null);
        assertThat((java.util.List<?>) first.get("matches")).hasSize(20);
        assertThat(first.get("next")).isEqualTo(Map.of("fromPath", "changed.txt", "fromLine", 21));
        var last = local.searchReviewSource("team", "repo", "needle", null, "changed.txt", 21);
        assertThat(last.get("matches")).isEqualTo(java.util.List.of(Map.of("path", "changed.txt", "line", 21, "excerpt", "needle")));
        assertThat(last.get("missingPaths")).isEqualTo(java.util.List.of("missing.txt"));
        assertThat(last.get("coverage")).isEqualTo("partial_page");
        assertThatThrownBy(() -> local.searchReviewSource("other", "repo", "needle", null, null, null))
                .isInstanceOf(IOException.class);
        verifyNoInteractions(remote);
    }

    @TempDir
    Path repository;

    @Test
    void reviewDirectoriesDiscoverAddedPathsAndOmitDeletedPaths() throws Exception {
        Files.createDirectories(repository.resolve("adapters/scheduling"));
        Files.writeString(repository.resolve("adapters/scheduling/index.js"), "exports.init = init;");
        Files.writeString(repository.resolve("adapters/Old.js"), "old");
        Path overlay = repository.resolve("review-overlay");
        Files.createDirectories(overlay.resolve("files/adapters/new-directory"));
        Files.writeString(overlay.resolve("files/adapters/new-directory/new.js"), "new");
        Files.writeString(overlay.resolve("manifest.json"), """
                {"changedFiles":["adapters/New.js","adapters/new-directory/new.js","adapters/Old.js"],
                 "deletedFiles":["adapters/Old.js"]}
                """);
        VcsMcpClient remote = mock(VcsMcpClient.class);
        LocalRepoClient client = new LocalRepoClient(remote, repository.toString(),
                "team", "repo", "main", "base-sha", overlay.toString());

        assertThat(client.getDirectoryByPath("team", "repo", "base-sha", "adapters"))
                .isEqualTo("New.js\nnew-directory/\nscheduling/");
        assertThat(client.getDirectoryByPath("team", "repo", "base-sha", "adapters/new-directory"))
                .isEqualTo("new.js");
        assertThat(client.getDirectoryByPath("team", "repo", "base-sha", "adapters/scheduling"))
                .isEqualTo("index.js");
        verifyNoInteractions(remote);
    }

    @Test
    void localDirectoryDiscoveryIsBoundedAndLabelsTruncation() throws Exception {
        Files.createDirectories(repository.resolve("large"));
        for (int index = 0; index < 205; index++) {
            Files.writeString(repository.resolve("large/file-%03d.js".formatted(index)), "source");
        }
        LocalRepoClient client = new LocalRepoClient(mock(VcsMcpClient.class),
                repository.toString(), "team", "repo", "main", "base-sha");

        String listing = client.getDirectoryByPath("team", "repo", "base-sha", "large");
        assertThat(listing.lines().count()).isEqualTo(201);
        assertThat(listing).contains("file-000.js", "file-199.js", "TRUNCATED")
                .doesNotContain("file-200.js");
    }

    @Test
    void proposedFileReplacesBaseDirectoryInListings() throws Exception {
        Files.createDirectories(repository.resolve("item"));
        Files.writeString(repository.resolve("item/old.js"), "old");
        Path overlay = repository.resolve("review-overlay");
        Files.createDirectories(overlay.resolve("files"));
        Files.writeString(overlay.resolve("files/item"), "new file");
        Files.writeString(overlay.resolve("manifest.json"), """
                {"changedFiles":["item","item/old.js"],"deletedFiles":["item/old.js"]}
                """);
        VcsMcpClient remote = mock(VcsMcpClient.class);
        LocalRepoClient client = new LocalRepoClient(remote, repository.toString(),
                "team", "repo", "main", "base-sha", overlay.toString());

        assertThat(client.getDirectoryByPath("team", "repo", "base-sha", ""))
                .isEqualTo("item\nreview-overlay/");
        assertThatThrownBy(() -> client.getDirectoryByPath("team", "repo", "base-sha", "item"))
                .isInstanceOf(IOException.class).hasMessageContaining("not a directory");
        assertThat(client.getReviewFileContent("team", "repo", "item").content()).isEqualTo("new file");
        verifyNoInteractions(remote);
    }

    @Test
    void proposedDirectoryReplacesDeletedBaseFile() throws Exception {
        Files.writeString(repository.resolve("item"), "old file");
        Path overlay = repository.resolve("review-overlay");
        Files.createDirectories(overlay.resolve("files/item"));
        Files.writeString(overlay.resolve("files/item/new.js"), "new");
        Files.writeString(overlay.resolve("manifest.json"), """
                {"changedFiles":["item","item/new.js"],"deletedFiles":["item"]}
                """);
        VcsMcpClient remote = mock(VcsMcpClient.class);
        LocalRepoClient client = new LocalRepoClient(remote, repository.toString(),
                "team", "repo", "main", "base-sha", overlay.toString());

        assertThat(client.getDirectoryByPath("team", "repo", "base-sha", ""))
                .isEqualTo("item/\nreview-overlay/");
        assertThat(client.getDirectoryByPath("team", "repo", "base-sha", "item"))
                .isEqualTo("new.js");
        assertThat(client.getReviewFileContent("team", "repo", "item/new.js").content()).isEqualTo("new");
        verifyNoInteractions(remote);
    }

    @Test
    void matchingTargetBranchAndRevisionReadFromLocalSnapshot() throws Exception {
        Files.createDirectories(repository.resolve("src"));
        Files.writeString(repository.resolve("src/App.java"), "class App {}\n");
        VcsMcpClient remote = mock(VcsMcpClient.class);
        LocalRepoClient client = new LocalRepoClient(
                remote,
                repository.toString(),
                "team",
                "repo",
                "main",
                "target-head-sha");

        assertThat(client.getBranchFileContent("team", "repo", "main", "src/App.java"))
                .isEqualTo("class App {}\n");
        assertThat(client.getBranchFileContent(
                "team", "repo", "target-head-sha", "src/App.java"))
                .isEqualTo("class App {}\n");
        verifyNoInteractions(remote);
    }

    @Test
    void nonTargetRevisionAndProviderOperationsRemainRemote() throws Exception {
        VcsMcpClient remote = mock(VcsMcpClient.class);
        when(remote.getBranchFileContent("team", "repo", "source-head", "src/App.java"))
                .thenReturn("remote source");
        when(remote.getPullRequestComments("team", "repo", "42"))
                .thenReturn(Map.of("comments", 1));
        LocalRepoClient client = new LocalRepoClient(
                remote,
                repository.toString(),
                "team",
                "repo",
                "main",
                "target-head-sha");

        assertThat(client.getBranchFileContent(
                "team", "repo", "source-head", "src/App.java"))
                .isEqualTo("remote source");
        assertThat(client.getPullRequestComments("team", "repo", "42"))
                .isEqualTo(Map.of("comments", 1));
        verify(remote).getBranchFileContent("team", "repo", "source-head", "src/App.java");
        verify(remote).getPullRequestComments("team", "repo", "42");
    }

    @Test
    void matchingRefForAnotherRepositoryNeverUsesThisJobsSnapshot() throws Exception {
        Files.createDirectories(repository.resolve("src"));
        Files.writeString(repository.resolve("src/App.java"), "tenant A source\n");
        VcsMcpClient remote = mock(VcsMcpClient.class);
        when(remote.getBranchFileContent(
                "other-team", "other-repo", "main", "src/App.java"))
                .thenReturn("tenant B source\n");
        LocalRepoClient client = new LocalRepoClient(
                remote,
                repository.toString(),
                "team",
                "repo",
                "main",
                "target-head-sha");

        assertThat(client.getBranchFileContent(
                "other-team", "other-repo", "main", "src/App.java"))
                .isEqualTo("tenant B source\n");
        verify(remote).getBranchFileContent(
                "other-team", "other-repo", "main", "src/App.java");
    }

    @Test
    void matchingTargetRefFallsBackToRemoteOnlyWhenPathIsAbsent() throws Exception {
        VcsMcpClient remote = mock(VcsMcpClient.class);
        when(remote.getBranchFileContent(
                "team", "repo", "target-head-sha", "generated/App.java"))
                .thenReturn("remote generated source");
        when(remote.getDirectoryByPath(
                "team", "repo", "target-head-sha", "generated"))
                .thenReturn("App.java");
        LocalRepoClient client = new LocalRepoClient(
                remote,
                repository.toString(),
                "team",
                "repo",
                "main",
                "target-head-sha");

        assertThat(client.getBranchFileContent(
                "team", "repo", "main", "generated/App.java"))
                .isEqualTo("remote generated source");
        assertThat(client.getDirectoryByPath("team", "repo", "main", "generated"))
                .isEqualTo("App.java");
        verify(remote).getBranchFileContent(
                "team", "repo", "target-head-sha", "generated/App.java");
        verify(remote).getDirectoryByPath(
                "team", "repo", "target-head-sha", "generated");
    }

    @Test
    void reviewReadsUseProposedContentAndNeverSubstituteTargetSourceForChangedPaths() throws Exception {
        Files.createDirectories(repository.resolve("src"));
        Files.writeString(repository.resolve("src/Changed.java"), "class Changed { int oldValue; }\n");
        Files.writeString(repository.resolve("src/Unchanged.java"), "class Unchanged {}\n");
        Path overlay = repository.resolve("review-overlay");
        Files.createDirectories(overlay.resolve("files/src"));
        Files.writeString(
                overlay.resolve("files/src/Changed.java"),
                "class Changed { int proposedValue; }\n");
        Files.writeString(
                overlay.resolve("manifest.json"),
                """
                {"changedFiles":["src/Changed.java","src/Unavailable.java","src/Deleted.java"],"deletedFiles":["src/Deleted.java"]}
                """);
        VcsMcpClient remote = mock(VcsMcpClient.class);
        LocalRepoClient client = new LocalRepoClient(
                remote,
                repository.toString(),
                "team",
                "repo",
                "main",
                "target-head-sha",
                overlay.toString());

        LocalRepoClient.ReviewFileContent changed = client.getReviewFileContent(
                "team", "repo", "src/Changed.java");
        LocalRepoClient.ReviewFileContent unchanged = client.getReviewFileContent(
                "team", "repo", "src/Unchanged.java");
        LocalRepoClient.ReviewFileContent deleted = client.getReviewFileContent(
                "team", "repo", "src/Deleted.java");
        LocalRepoClient.ReviewFileContent unavailable = client.getReviewFileContent(
                "team", "repo", "src/Unavailable.java");

        assertThat(changed.content()).contains("proposedValue");
        assertThat(changed.source()).isEqualTo("review-overlay");
        assertThat(unchanged.content()).isEqualTo("class Unchanged {}\n");
        assertThat(unchanged.source()).isEqualTo("target-head");
        assertThat(deleted.exists()).isFalse();
        assertThat(deleted.deleted()).isTrue();
        assertThat(unavailable.exists()).isFalse();
        assertThat(unavailable.unavailable()).isTrue();
        verifyNoInteractions(remote);
    }

    @Test
    void unchangedReviewPathFallsBackOnlyToPinnedTargetRevision() throws Exception {
        Path overlay = repository.resolve("review-overlay");
        Files.createDirectories(overlay.resolve("files"));
        Files.writeString(
                overlay.resolve("manifest.json"),
                "{\"changedFiles\":[],\"deletedFiles\":[]}");
        VcsMcpClient remote = mock(VcsMcpClient.class);
        when(remote.getBranchFileContent(
                "team", "repo", "target-head-sha", "generated/Unchanged.java"))
                .thenReturn("class Generated {}\n");
        LocalRepoClient client = new LocalRepoClient(
                remote,
                repository.toString(),
                "team",
                "repo",
                "main",
                "target-head-sha",
                overlay.toString());

        LocalRepoClient.ReviewFileContent result = client.getReviewFileContent(
                "team", "repo", "generated/Unchanged.java");

        assertThat(result.content()).isEqualTo("class Generated {}\n");
        assertThat(result.source()).isEqualTo("target-head");
        verify(remote).getBranchFileContent(
                "team", "repo", "target-head-sha", "generated/Unchanged.java");
    }

    @Test
    void reviewReadsRejectAnotherRepositoryAndEscapingPaths() throws Exception {
        Path overlay = repository.resolve("review-overlay");
        Files.createDirectories(overlay.resolve("files"));
        Files.writeString(
                overlay.resolve("manifest.json"),
                "{\"changedFiles\":[],\"deletedFiles\":[]}");
        VcsMcpClient remote = mock(VcsMcpClient.class);
        LocalRepoClient client = new LocalRepoClient(
                remote,
                repository.toString(),
                "team",
                "repo",
                "main",
                "target-head-sha",
                overlay.toString());

        assertThatThrownBy(() -> client.getReviewFileContent(
                "other-team", "repo", "src/App.java"))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("request-bound repository");
        assertThatThrownBy(() -> client.getReviewFileContent(
                "team", "repo", "../secret.txt"))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("escapes the request-scoped tree");
        verifyNoInteractions(remote);
    }

    @Test
    void listsMatchingTargetDirectoriesLocallyInStableOrder() throws Exception {
        Files.createDirectories(repository.resolve("src/main"));
        Files.writeString(repository.resolve("README.md"), "read me");
        Files.writeString(repository.resolve("src/Z.java"), "class Z {}");
        Files.writeString(repository.resolve("src/A.java"), "class A {}");
        VcsMcpClient remote = mock(VcsMcpClient.class);
        LocalRepoClient client = new LocalRepoClient(
                remote,
                repository.toString(),
                "team",
                "repo",
                "main",
                "target-head-sha");

        assertThat(client.getRootDirectory("team", "repo", "main"))
                .isEqualTo("README.md\nsrc/");
        assertThat(client.getDirectoryByPath("team", "repo", "main", "src"))
                .isEqualTo("A.java\nZ.java\nmain/");
        verifyNoInteractions(remote);
    }

    @Test
    void rejectsPathsOutsideSnapshot() throws Exception {
        VcsMcpClient remote = mock(VcsMcpClient.class);
        LocalRepoClient client = new LocalRepoClient(
                remote,
                repository.toString(),
                "team",
                "repo",
                "main",
                "target-head-sha");

        assertThatThrownBy(() -> client.getBranchFileContent(
                "team", "repo", "main", "../secret.txt"))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("escapes the local snapshot");
        verifyNoInteractions(remote);
    }

    @Test
    void rejectsWrongLocalPathTypeWithoutRemoteFallback() throws Exception {
        Files.createDirectories(repository.resolve("src"));
        Files.writeString(repository.resolve("README.md"), "read me");
        VcsMcpClient remote = mock(VcsMcpClient.class);
        LocalRepoClient client = new LocalRepoClient(
                remote,
                repository.toString(),
                "team",
                "repo",
                "main",
                "target-head-sha");

        assertThatThrownBy(() -> client.getBranchFileContent(
                "team", "repo", "main", "src"))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("is not a file");
        assertThatThrownBy(() -> client.getDirectoryByPath(
                "team", "repo", "main", "README.md"))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("is not a directory");
        verifyNoInteractions(remote);
    }
}
