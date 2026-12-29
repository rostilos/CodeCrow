package org.rostilos.codecrow.analysisengine.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.rostilos.codecrow.core.model.vcs.VcsConnection;
import org.rostilos.codecrow.vcsclient.VcsClient;
import org.rostilos.codecrow.vcsclient.VcsClientProvider;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class BranchArchiveServiceTest {

    @Mock private VcsClientProvider vcsClientProvider;
    @Mock private VcsClient vcsClient;

    private BranchArchiveService service;

    @BeforeEach
    void setUp() {
        service = new BranchArchiveService(vcsClientProvider);
    }

    @Test
    void oneExecutionReusesPinnedArchivesAndNestedQaButSeparatesProjectsAndRevisions() throws Exception {
        var connection = mock(VcsConnection.class);
        when(vcsClientProvider.getClient(connection)).thenReturn(vcsClient);
        byte[] archive = createZip(Map.of("repo/src/App.java", "class App {}"));
        var downloads = new java.util.ArrayList<Path>();
        var outer = mock(VcsClientProvider.RepositoryScope.class);
        var nested = mock(VcsClientProvider.RepositoryScope.class);
        when(vcsClientProvider.openRepositoryScope()).thenReturn(outer, nested);
        when(vcsClient.downloadRepositoryArchiveToFile(eq("ws"), eq("repo"), anyString(), any(Path.class)))
                .thenAnswer(invocation -> {
                    Path file = invocation.getArgument(3);
                    downloads.add(file);
                    Files.write(file, archive);
                    return (long) archive.length;
                });
        try (var execution = service.openAcquisition(1L)) {
            service.downloadSnapshot(connection, "ws", "repo", "source-sha", null);
            try (var qa = service.openAcquisition(1L)) {
                assertThat(service.downloadAndExtractFiles(connection, "ws", "repo", "source-sha", Set.of("src/App.java")))
                        .containsEntry("src/App.java", "class App {}");
            }
            service.downloadSnapshot(connection, "ws", "repo", "target-sha", null);
            try (var differentProject = service.openAcquisition(2L)) {
                service.downloadSnapshot(connection, "ws", "repo", "source-sha", null);
            }
            verify(nested).close();
            verify(outer, never()).close();
            assertThat(downloads).hasSize(3);
            assertThat(downloads.get(0)).exists();
        }
        verify(vcsClientProvider, times(2)).openRepositoryScope();
        verify(outer).close();
        downloads.forEach(path -> assertThat(path).doesNotExist());
    }

    @Test
    void failedArchiveIsNotRetriedByLaterStagesAndCancellationStartsNoDownload() throws Exception {
        var connection = mock(VcsConnection.class);
        when(vcsClientProvider.getClient(connection)).thenReturn(vcsClient);
        when(vcsClient.downloadRepositoryArchiveToFile(anyString(), anyString(), anyString(), any(Path.class)))
                .thenThrow(new IOException("archive unavailable"));
        try (var execution = service.openAcquisition(1L)) {
            for (int stage = 0; stage < 3; stage++) {
                assertThatThrownBy(() -> service.downloadSnapshot(connection, "ws", "repo", "source-sha", null))
                        .isInstanceOf(IOException.class);
            }
            Thread.currentThread().interrupt();
            try {
                assertThatThrownBy(() -> service.downloadSnapshot(connection, "ws", "repo", "target-sha", null))
                        .isInstanceOf(java.io.InterruptedIOException.class);
            } finally { Thread.interrupted(); }
        }
        verify(vcsClient, times(1)).downloadRepositoryArchiveToFile(anyString(), anyString(), anyString(), any(Path.class));
    }

    // ── stripArchiveRoot ─────────────────────────────────────────────────

    @Test
    void callerByteLimitAppliesDuringExtractionAndDoesNotChangeCachedArchive() throws Exception {
        var connection = new VcsConnection();
        when(vcsClientProvider.getClient(connection)).thenReturn(vcsClient);
        byte[] archive = createZip(Map.of(
                "repo/oversized.java", "x".repeat(100_001),
                "repo/exact.java", "x".repeat(100_000),
                "repo/unicode.java", "é".repeat(50_001),
                "repo/small.java", "class Small {}"));
        when(vcsClient.downloadRepositoryArchiveToFile(eq("ws"), eq("repo"), eq("sha"), any(Path.class)))
                .thenAnswer(invocation -> {
                    Files.write(invocation.getArgument(3), archive);
                    return (long) archive.length;
                });
        var paths = Set.of("oversized.java", "exact.java", "unicode.java", "small.java");
        try (var execution = service.openAcquisition(1L)) {
            var limited = service.downloadAndExtractFiles(connection, "ws", "repo", "sha", paths, 100_000);
            assertThat(limited).containsOnlyKeys("exact.java", "small.java");
            assertThat(limited.get("exact.java")).hasSize(100_000);
            assertThat(service.downloadAndExtractFiles(connection, "ws", "repo", "sha", paths))
                    .containsKeys("oversized.java", "unicode.java");
        }
        verify(vcsClient).downloadRepositoryArchiveToFile(eq("ws"), eq("repo"), eq("sha"), any(Path.class));
    }

    @Nested
    class StripArchiveRoot {
        @Test
        void shouldStripFirstComponent() {
            assertThat(BranchArchiveService.stripArchiveRoot("repo-abc123/src/Foo.java"))
                    .isEqualTo("src/Foo.java");
        }

        @Test
        void noSlash_shouldReturnAsIs() {
            assertThat(BranchArchiveService.stripArchiveRoot("file.txt"))
                    .isEqualTo("file.txt");
        }

        @Test
        void trailingSlashOnly_shouldReturnAsIs() {
            assertThat(BranchArchiveService.stripArchiveRoot("root/"))
                    .isEqualTo("root/");
        }

        @Test
        void multipleSlashes_shouldStripOnlyFirst() {
            assertThat(BranchArchiveService.stripArchiveRoot("root/a/b/c.java"))
                    .isEqualTo("a/b/c.java");
        }
    }

    // ── downloadAndExtractFiles ──────────────────────────────────────────

    @Nested
    class DownloadAndExtract {

        @Test
        void shouldExtractRequestedFiles(@TempDir Path tempDir) throws Exception {
            VcsConnection conn = new VcsConnection();
            when(vcsClientProvider.getClient(conn)).thenReturn(vcsClient);

            // Create a real zip in-memory and have downloadRepositoryArchiveToFile write it
            byte[] zipBytes = createZip(Map.of(
                    "repo-abc/src/Foo.java", "public class Foo {}",
                    "repo-abc/src/Bar.java", "public class Bar {}",
                    "repo-abc/README.md", "# Readme"
            ));

            when(vcsClient.downloadRepositoryArchiveToFile(eq("ws"), eq("repo"), eq("main"), any(Path.class)))
                    .thenAnswer(inv -> {
                        Path target = inv.getArgument(3);
                        Files.write(target, zipBytes);
                        return (long) zipBytes.length;
                    });

            Map<String, String> result = service.downloadAndExtractFiles(
                    conn, "ws", "repo", "main", Set.of("src/Foo.java", "README.md"));

            assertThat(result).containsKey("src/Foo.java");
            assertThat(result).containsKey("README.md");
            assertThat(result.get("src/Foo.java")).isEqualTo("public class Foo {}");
            assertThat(result).doesNotContainKey("src/Bar.java"); // not in neededFiles
        }

        @Test
        void imageExtensionsNeverEnterArchiveSnapshots(@TempDir Path tempDir) throws Exception {
            VcsConnection conn = new VcsConnection();
            when(vcsClientProvider.getClient(conn)).thenReturn(vcsClient);
            byte[] zipBytes = createZip(Map.of("root/logo.SVG", "<svg/>",
                    "root/photo.PNG", "text-looking image", "root/source.py", "image = 'photo.PNG'"));
            when(vcsClient.downloadRepositoryArchiveToFile(anyString(), anyString(), anyString(), any(Path.class)))
                    .thenAnswer(inv -> {
                        Files.write(inv.getArgument(3, Path.class), zipBytes);
                        return (long) zipBytes.length;
                    });
            Set<String> requested = Set.of("logo.SVG", "photo.PNG", "source.py");
            var memory = service.downloadAndExtractFiles(conn, "ws", "repo", "main", requested);
            assertThat(memory).containsOnlyKeys("source.py");
            var disk = service.downloadAndExtractSnapshotToDirectory(
                    conn, "ws", "repo", "main", requested, tempDir.resolve("repository"));
            assertThat(disk.presentFiles()).containsExactly("source.py");
            assertThat(disk.extractedFiles()).containsExactly("source.py");
            assertThat(tempDir.resolve("repository/logo.SVG")).doesNotExist();
            assertThat(tempDir.resolve("repository/photo.PNG")).doesNotExist();
        }

        @Test
        void shouldExtractRequestedFilesDirectlyToIsolatedDirectory(@TempDir Path tempDir) throws Exception {
            VcsConnection conn = new VcsConnection();
            when(vcsClientProvider.getClient(conn)).thenReturn(vcsClient);
            byte[] zipBytes = createZip(Map.of(
                    "repo-abc/src/Foo.java", "public class Foo {}",
                    "repo-abc/src/Bar.java", "public class Bar {}",
                    "repo-abc/README.md", "# Readme"
            ));
            when(vcsClient.downloadRepositoryArchiveToFile(
                    eq("ws"), eq("repo"), eq("commit-123"), any(Path.class)))
                    .thenAnswer(inv -> {
                        Files.write(inv.getArgument(3, Path.class), zipBytes);
                        return (long) zipBytes.length;
                    });
            Path targetDirectory = tempDir.resolve("repository");

            Set<String> extracted = service.downloadAndExtractFilesToDirectory(
                    conn, "ws", "repo", "commit-123",
                    Set.of("src/Foo.java", "README.md"), targetDirectory);

            assertThat(extracted).containsExactlyInAnyOrder("src/Foo.java", "README.md");
            assertThat(Files.readString(targetDirectory.resolve("src/Foo.java")))
                    .isEqualTo("public class Foo {}");
            assertThat(Files.readString(targetDirectory.resolve("README.md"))).isEqualTo("# Readme");
            assertThat(targetDirectory.resolve("src/Bar.java")).doesNotExist();
            verify(vcsClient, times(1)).downloadRepositoryArchiveToFile(
                    eq("ws"), eq("repo"), eq("commit-123"), any(Path.class));
        }

        @Test
        void extractToDirectory_shouldRejectEntriesThatEscapeTarget(@TempDir Path tempDir) throws Exception {
            VcsConnection conn = new VcsConnection();
            when(vcsClientProvider.getClient(conn)).thenReturn(vcsClient);
            byte[] zipBytes = createZip(Map.of(
                    "root/../escaped.txt", "unsafe",
                    "root/src/Safe.java", "class Safe {}"
            ));
            when(vcsClient.downloadRepositoryArchiveToFile(anyString(), anyString(), anyString(), any(Path.class)))
                    .thenAnswer(inv -> {
                        Files.write(inv.getArgument(3, Path.class), zipBytes);
                        return (long) zipBytes.length;
                    });
            Path targetDirectory = tempDir.resolve("repository");

            Set<String> extracted = service.downloadAndExtractFilesToDirectory(
                    conn, "ws", "repo", "main",
                    Set.of("../escaped.txt", "src/Safe.java"), targetDirectory);

            assertThat(extracted).containsExactly("src/Safe.java");
            assertThat(targetDirectory.resolve("src/Safe.java")).exists();
            assertThat(tempDir.resolve("escaped.txt")).doesNotExist();
        }

        @Test
        void shouldSkipBinaryFiles(@TempDir Path tempDir) throws Exception {
            VcsConnection conn = new VcsConnection();
            when(vcsClientProvider.getClient(conn)).thenReturn(vcsClient);

            byte[] binaryContent = new byte[]{0, 1, 2, 3, 4, 5};
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (ZipOutputStream zos = new ZipOutputStream(baos)) {
                zos.putNextEntry(new ZipEntry("root/binary.dat"));
                zos.write(binaryContent);
                zos.closeEntry();
                zos.putNextEntry(new ZipEntry("root/text.txt"));
                zos.write("hello".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
            byte[] zipBytes = baos.toByteArray();

            when(vcsClient.downloadRepositoryArchiveToFile(anyString(), anyString(), anyString(), any(Path.class)))
                    .thenAnswer(inv -> {
                        Files.write(inv.getArgument(3, Path.class), zipBytes);
                        return (long) zipBytes.length;
                    });

            Map<String, String> result = service.downloadAndExtractFiles(
                    conn, "ws", "repo", "main", null);

            assertThat(result).containsKey("text.txt");
            assertThat(result).doesNotContainKey("binary.dat");
        }

        @Test
        void shouldStreamLargeArchiveEntriesToDiskWithoutRetainingThem(@TempDir Path tempDir)
                throws Exception {
            VcsConnection conn = new VcsConnection();
            when(vcsClientProvider.getClient(conn)).thenReturn(vcsClient);

            byte[] largeFile = new byte[10 * 1024 * 1024 + 1];
            java.util.Arrays.fill(largeFile, (byte) 'x');
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (ZipOutputStream zos = new ZipOutputStream(baos)) {
                zos.putNextEntry(new ZipEntry("root/large.generated"));
                zos.write(largeFile);
                zos.closeEntry();
                zos.putNextEntry(new ZipEntry("root/src/StillIndexed.java"));
                zos.write("class StillIndexed {}".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
            byte[] zipBytes = baos.toByteArray();
            when(vcsClient.downloadRepositoryArchiveToFile(anyString(), anyString(), anyString(), any(Path.class)))
                    .thenAnswer(inv -> {
                        Files.write(inv.getArgument(3, Path.class), zipBytes);
                        return (long) zipBytes.length;
                    });

            Set<String> extracted = service.downloadAndExtractFilesToDirectory(
                    conn, "ws", "repo", "main", null, tempDir.resolve("repository"));

            assertThat(extracted).containsExactlyInAnyOrder("large.generated", "src/StillIndexed.java");
            assertThat(tempDir.resolve("repository/large.generated")).hasSize(largeFile.length);
            assertThat(tempDir.resolve("repository/src/StillIndexed.java")).exists();
        }

        @Test
        void extractToDirectory_rejectsOversizedEntryAndDeletesPartialFile(@TempDir Path tempDir)
                throws Exception {
            service = new BranchArchiveService(vcsClientProvider, 32, 1024, 10);
            VcsConnection conn = new VcsConnection();
            when(vcsClientProvider.getClient(conn)).thenReturn(vcsClient);
            byte[] zipBytes = createZip(Map.of(
                    "root/oversized.txt", "x".repeat(64)
            ));
            when(vcsClient.downloadRepositoryArchiveToFile(
                    anyString(), anyString(), anyString(), any(Path.class)))
                    .thenAnswer(inv -> {
                        Files.write(inv.getArgument(3, Path.class), zipBytes);
                        return (long) zipBytes.length;
                    });
            Path targetDirectory = tempDir.resolve("repository");

            assertThatThrownBy(() -> service.downloadAndExtractFilesToDirectory(
                    conn, "ws", "repo", "main", null, targetDirectory))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("RAG_ARCHIVE_MAX_ENTRY_SIZE_BYTES=32");
            assertThat(targetDirectory.resolve("oversized.txt")).doesNotExist();
        }

        @Test
        void extractToDirectory_rejectsArchiveOverTotalExtractedLimit(@TempDir Path tempDir)
                throws Exception {
            service = new BranchArchiveService(vcsClientProvider, 64, 40, 10);
            VcsConnection conn = new VcsConnection();
            when(vcsClientProvider.getClient(conn)).thenReturn(vcsClient);
            byte[] zipBytes = createZip(Map.of(
                    "root/first.txt", "a".repeat(24),
                    "root/second.txt", "b".repeat(24)
            ));
            when(vcsClient.downloadRepositoryArchiveToFile(
                    anyString(), anyString(), anyString(), any(Path.class)))
                    .thenAnswer(inv -> {
                        Files.write(inv.getArgument(3, Path.class), zipBytes);
                        return (long) zipBytes.length;
                    });

            assertThatThrownBy(() -> service.downloadAndExtractFilesToDirectory(
                    conn, "ws", "repo", "main", null, tempDir.resolve("repository")))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("RAG_ARCHIVE_MAX_EXTRACTED_SIZE_BYTES=40");
        }

        @Test
        void extractionCountsUnrequestedEntriesAgainstArchiveEntryLimit(@TempDir Path tempDir)
                throws Exception {
            service = new BranchArchiveService(vcsClientProvider, 64, 1024, 1);
            VcsConnection conn = new VcsConnection();
            when(vcsClientProvider.getClient(conn)).thenReturn(vcsClient);
            byte[] zipBytes = createZip(Map.of(
                    "root/requested.txt", "requested",
                    "root/unrequested.txt", "unrequested"
            ));
            when(vcsClient.downloadRepositoryArchiveToFile(
                    anyString(), anyString(), anyString(), any(Path.class)))
                    .thenAnswer(inv -> {
                        Files.write(inv.getArgument(3, Path.class), zipBytes);
                        return (long) zipBytes.length;
                    });

            assertThatThrownBy(() -> service.downloadAndExtractFilesToDirectory(
                    conn, "ws", "repo", "main", Set.of("missing.txt"),
                    tempDir.resolve("repository")))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("RAG_ARCHIVE_MAX_ENTRIES=1");
        }

        @Test
        void snapshotReportsBinaryPathPresenceWithoutLoadingItsContent(@TempDir Path tempDir)
                throws Exception {
            VcsConnection conn = new VcsConnection();
            when(vcsClientProvider.getClient(conn)).thenReturn(vcsClient);

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (ZipOutputStream zos = new ZipOutputStream(baos)) {
                zos.putNextEntry(new ZipEntry("root/binary.dat"));
                zos.write(new byte[]{0, 1, 2, 3});
                zos.closeEntry();
                zos.putNextEntry(new ZipEntry("root/text.txt"));
                zos.write("hello".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
            byte[] zipBytes = baos.toByteArray();
            when(vcsClient.downloadRepositoryArchiveToFile(
                    anyString(), anyString(), anyString(), any(Path.class)))
                    .thenAnswer(inv -> {
                        Files.write(inv.getArgument(3, Path.class), zipBytes);
                        return (long) zipBytes.length;
                    });

            BranchArchiveService.ArchiveSnapshot snapshot = service.downloadSnapshot(
                    conn, "ws", "repo", "main",
                    Set.of("binary.dat", "text.txt", "missing.txt"));

            assertThat(snapshot.presentFiles()).containsExactlyInAnyOrder(
                    "binary.dat", "text.txt");
            assertThat(snapshot.contents()).containsEntry("text.txt", "hello");
            assertThat(snapshot.contents()).doesNotContainKey("binary.dat");
            assertThat(snapshot.presentFiles()).doesNotContain("missing.txt");
        }

        @Test
        void directorySnapshotReportsPresentBinaryPathWithoutExtractingIt(@TempDir Path tempDir)
                throws Exception {
            VcsConnection conn = new VcsConnection();
            when(vcsClientProvider.getClient(conn)).thenReturn(vcsClient);

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (ZipOutputStream zos = new ZipOutputStream(baos)) {
                zos.putNextEntry(new ZipEntry("root/image.asset"));
                zos.write(new byte[]{0, 1, 2, 3});
                zos.closeEntry();
                zos.putNextEntry(new ZipEntry("root/source.xml"));
                zos.write("<config/>".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
            byte[] zipBytes = baos.toByteArray();
            when(vcsClient.downloadRepositoryArchiveToFile(
                    anyString(), anyString(), anyString(), any(Path.class)))
                    .thenAnswer(inv -> {
                        Files.write(inv.getArgument(3, Path.class), zipBytes);
                        return (long) zipBytes.length;
                    });

            BranchArchiveService.ArchiveDirectorySnapshot snapshot =
                    service.downloadAndExtractSnapshotToDirectory(
                            conn, "ws", "repo", "main",
                            Set.of("image.asset", "source.xml"), tempDir.resolve("repository"));

            assertThat(snapshot.presentFiles())
                    .containsExactlyInAnyOrder("image.asset", "source.xml");
            assertThat(snapshot.extractedFiles()).containsExactly("source.xml");
            assertThat(tempDir.resolve("repository/image.asset")).doesNotExist();
            assertThat(tempDir.resolve("repository/source.xml")).exists();
        }

        @Test
        void vcsClientThrows_shouldPropagate() throws Exception {
            VcsConnection conn = new VcsConnection();
            when(vcsClientProvider.getClient(conn)).thenReturn(vcsClient);
            when(vcsClient.downloadRepositoryArchiveToFile(anyString(), anyString(), anyString(), any(Path.class)))
                    .thenThrow(new IOException("Network error"));

            assertThatThrownBy(() -> service.downloadAndExtractFiles(
                    conn, "ws", "repo", "main", Set.of("a.java")))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("Network error");
        }

        @Test
        void emptyZip_shouldReturnEmptyMap(@TempDir Path tempDir) throws Exception {
            VcsConnection conn = new VcsConnection();
            when(vcsClientProvider.getClient(conn)).thenReturn(vcsClient);

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (ZipOutputStream zos = new ZipOutputStream(baos)) {
                // empty zip
            }
            byte[] zipBytes = baos.toByteArray();

            when(vcsClient.downloadRepositoryArchiveToFile(anyString(), anyString(), anyString(), any(Path.class)))
                    .thenAnswer(inv -> {
                        Files.write(inv.getArgument(3, Path.class), zipBytes);
                        return (long) zipBytes.length;
                    });

            Map<String, String> result = service.downloadAndExtractFiles(
                    conn, "ws", "repo", "main", null);
            assertThat(result).isEmpty();
        }

        @Test
        void directoryEntries_shouldBeSkipped(@TempDir Path tempDir) throws Exception {
            VcsConnection conn = new VcsConnection();
            when(vcsClientProvider.getClient(conn)).thenReturn(vcsClient);

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (ZipOutputStream zos = new ZipOutputStream(baos)) {
                zos.putNextEntry(new ZipEntry("root/src/"));
                zos.closeEntry();
                zos.putNextEntry(new ZipEntry("root/src/Main.java"));
                zos.write("class Main {}".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
            byte[] zipBytes = baos.toByteArray();

            when(vcsClient.downloadRepositoryArchiveToFile(anyString(), anyString(), anyString(), any(Path.class)))
                    .thenAnswer(inv -> {
                        Files.write(inv.getArgument(3, Path.class), zipBytes);
                        return (long) zipBytes.length;
                    });

            Map<String, String> result = service.downloadAndExtractFiles(
                    conn, "ws", "repo", "main", null);
            assertThat(result).hasSize(1).containsKey("src/Main.java");
        }

        @Test
        void nullNeededFiles_shouldExtractAll(@TempDir Path tempDir) throws Exception {
            VcsConnection conn = new VcsConnection();
            when(vcsClientProvider.getClient(conn)).thenReturn(vcsClient);

            byte[] zipBytes = createZip(Map.of(
                    "root/a.java", "A",
                    "root/b.java", "B",
                    "root/c.java", "C"
            ));

            when(vcsClient.downloadRepositoryArchiveToFile(anyString(), anyString(), anyString(), any(Path.class)))
                    .thenAnswer(inv -> {
                        Files.write(inv.getArgument(3, Path.class), zipBytes);
                        return (long) zipBytes.length;
                    });

            Map<String, String> result = service.downloadAndExtractFiles(
                    conn, "ws", "repo", "main", null);
            assertThat(result).hasSize(3);
        }
    }

    // ── Helper ───────────────────────────────────────────────────────────

    private byte[] createZip(Map<String, String> entries) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            for (var entry : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(entry.getKey()));
                zos.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }
}
