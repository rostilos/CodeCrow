package org.rostilos.codecrow.analysisengine.service;

import org.rostilos.codecrow.core.model.vcs.VcsConnection;
import org.rostilos.codecrow.vcsclient.VcsClient;
import org.rostilos.codecrow.vcsclient.VcsClientProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.zip.ZipEntry;
import org.rostilos.codecrow.plugins.RepositoryFileScope;
import java.util.zip.ZipInputStream;

/**
 * Service that downloads a VCS branch/commit archive and extracts file contents.
 * <p>
 * Replaces per-file VCS API calls (which cause rate-limiting, e.g. Bitbucket HTTP 429)
 * with a single archive download followed by local extraction of only the needed files.
 * <p>
 * Uses the same VCS archive endpoints as the RAG indexing pipeline
 * ({@link VcsClient#downloadRepositoryArchiveToFile}).
 */
@Service
public class BranchArchiveService {

    private static final Logger log = LoggerFactory.getLogger(BranchArchiveService.class);

    /** Maximum single-file size retained by the in-memory extraction API. */
    private static final long MAX_FILE_SIZE_BYTES = 10 * 1024 * 1024;
    static final long DEFAULT_MAX_ARCHIVE_ENTRY_SIZE_BYTES = 256L * 1024 * 1024;
    static final long DEFAULT_MAX_ARCHIVE_EXTRACTED_SIZE_BYTES = 4L * 1024 * 1024 * 1024;
    static final int DEFAULT_MAX_ARCHIVE_ENTRIES = 500_000;

    private final VcsClientProvider vcsClientProvider;
    private final long maxArchiveEntrySizeBytes;
    private final long maxArchiveExtractedSizeBytes;
    private final int maxArchiveEntries;
    private final ThreadLocal<Acquisition> currentAcquisition = new ThreadLocal<>();

    /** One synchronous analysis owns its archives; failures are reused too, so later stages cannot retry them. */
    public Acquisition openAcquisition(Long projectId) {
        Acquisition scope = new Acquisition(projectId, currentAcquisition.get());
        currentAcquisition.set(scope);
        return scope;
    }

    public final class Acquisition implements AutoCloseable {
        private final Long projectId;
        private final Acquisition previous;
        private final org.rostilos.codecrow.vcsclient.VcsRequestContext context;
        private final VcsClientProvider.RepositoryScope repositories;
        private final Map<ArchiveKey, Path> archives = new HashMap<>();
        private final Map<ArchiveKey, IOException> unavailable = new HashMap<>();

        private Acquisition(Long projectId, Acquisition previous) {
            this.projectId = projectId;
            this.previous = previous;
            this.repositories = previous != null && projectId != null && projectId.equals(previous.projectId)
                    ? null : vcsClientProvider.openRepositoryScope();
            this.context = new org.rostilos.codecrow.vcsclient.VcsRequestContext(projectId, null, null);
        }

        private Path acquire(VcsConnection connection, String workspace, String repo, String revision) throws IOException {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Archive acquisition cancelled");
            if (previous != null && projectId != null && Objects.equals(projectId, previous.projectId)) {
                return previous.acquire(connection, workspace, repo, revision);
            }
            Object connectionKey = connection.getId() == null ? connection : List.of(
                    connection.getWorkspace() != null ? String.valueOf(connection.getWorkspace().getId()) : "unknown",
                    connection.getId());
            ArchiveKey key = new ArchiveKey(connectionKey, workspace, repo, revision);
            if (unavailable.containsKey(key)) throw unavailable.get(key);
            if (archives.containsKey(key)) return archives.get(key);
            Path archive = Files.createTempFile("codecrow-branch-archive-", ".zip");
            try (var stage = new org.rostilos.codecrow.vcsclient.VcsRequestContext(projectId, null, "archive")) {
                log.info("vcs_archive project={} job={} provider={} transport={} attempt=1",
                        projectId, org.slf4j.MDC.get("jobId"), connection.getProviderType(),
                        connection.getProviderType() == org.rostilos.codecrow.core.model.vcs.EVcsProvider.BITBUCKET_CLOUD
                                ? "git" : "http");
                vcsClientProvider.getClient(connection).downloadRepositoryArchiveToFile(workspace, repo, revision, archive);
                archives.put(key, archive);
                return archive;
            } catch (Exception failure) {
                IOException diagnostic = failure instanceof IOException io ? io
                        : new IOException("Repository archive unavailable", failure);
                unavailable.put(key, diagnostic);
                try { Files.deleteIfExists(archive); }
                catch (IOException cleanup) { diagnostic.addSuppressed(cleanup); }
                throw diagnostic;
            }
        }

        @Override
        public void close() {
            if (previous == null) currentAcquisition.remove();
            else currentAcquisition.set(previous);
            for (Path archive : archives.values()) {
                try { Files.deleteIfExists(archive); }
                catch (IOException failure) { log.warn("Could not remove request archive {}", archive); }
            }
            if (repositories != null) repositories.close();
            context.close();
        }
    }

    private record ArchiveKey(Object connection, String workspace, String repository, String revision) {}

    @Autowired
    public BranchArchiveService(VcsClientProvider vcsClientProvider) {
        this(
                vcsClientProvider,
                envLong("RAG_ARCHIVE_MAX_ENTRY_SIZE_BYTES", DEFAULT_MAX_ARCHIVE_ENTRY_SIZE_BYTES),
                envLong("RAG_ARCHIVE_MAX_EXTRACTED_SIZE_BYTES", DEFAULT_MAX_ARCHIVE_EXTRACTED_SIZE_BYTES),
                envInt("RAG_ARCHIVE_MAX_ENTRIES", DEFAULT_MAX_ARCHIVE_ENTRIES));
    }

    BranchArchiveService(
            VcsClientProvider vcsClientProvider,
            long maxArchiveEntrySizeBytes,
            long maxArchiveExtractedSizeBytes,
            int maxArchiveEntries) {
        this.vcsClientProvider = vcsClientProvider;
        if (maxArchiveEntrySizeBytes <= 0
                || maxArchiveExtractedSizeBytes <= 0
                || maxArchiveEntries <= 0) {
            throw new IllegalArgumentException("Archive extraction limits must be positive");
        }
        this.maxArchiveEntrySizeBytes = maxArchiveEntrySizeBytes;
        this.maxArchiveExtractedSizeBytes = maxArchiveExtractedSizeBytes;
        this.maxArchiveEntries = maxArchiveEntries;
    }

    /**
     * Downloads a branch/commit archive and extracts the contents of specified files.
     * <p>
     * If {@code neededFiles} is non-null and non-empty, only files whose relative path
     * matches an entry in the set are extracted.  Other files are skipped, saving memory.
     * <p>
     * Binary files (detected by null bytes in the first 1 KB) are skipped.
     * <p>
     * The returned map uses repository-relative paths as keys (e.g.
     * {@code "src/main/App.java"}) with the VCS-provider archive root directory
     * stripped automatically.
     *
     * @param vcsConnection  authenticated VCS connection
     * @param workspace      workspace / owner / namespace
     * @param repoSlug       repository slug
     * @param branchOrCommit branch name or commit hash to download
     * @param neededFiles    set of relative file paths to extract ({@code null} = extract all text files)
     * @return map of relativePath → file content (UTF-8 text files only)
     * @throws IOException if the archive download or extraction fails
     */
    public Map<String, String> downloadAndExtractFiles(
            VcsConnection vcsConnection,
            String workspace,
            String repoSlug,
            String branchOrCommit,
            Set<String> neededFiles
    ) throws IOException {
        return downloadSnapshot(
                vcsConnection, workspace, repoSlug, branchOrCommit, neededFiles).contents();
    }

    /** Apply the caller's body limit while extracting, before retaining any oversized source. */
    public Map<String, String> downloadAndExtractFiles(
            VcsConnection vcsConnection, String workspace, String repoSlug,
            String branchOrCommit, Set<String> neededFiles, int maxFileSizeBytes
    ) throws IOException {
        return downloadSnapshot(vcsConnection, workspace, repoSlug, branchOrCommit,
                neededFiles, Math.min(MAX_FILE_SIZE_BYTES, maxFileSizeBytes)).contents();
    }

    /**
     * Downloads one repository snapshot and separately reports path presence
     * from text-content availability.
     *
     * <p>The distinction is important for existence reconciliation: binary and
     * oversized files are valid repository entries even though they are not
     * loaded into prompt/snapshot memory.</p>
     */
    public ArchiveSnapshot downloadSnapshot(
            VcsConnection vcsConnection,
            String workspace,
            String repoSlug,
            String branchOrCommit,
            Set<String> neededFiles
    ) throws IOException {
        return downloadSnapshot(vcsConnection, workspace, repoSlug, branchOrCommit,
                neededFiles, MAX_FILE_SIZE_BYTES);
    }

    private ArchiveSnapshot downloadSnapshot(
            VcsConnection vcsConnection, String workspace, String repoSlug,
            String branchOrCommit, Set<String> neededFiles, long maxFileSizeBytes
    ) throws IOException {
        Map<String, String> results = new LinkedHashMap<>();
        Set<String> presentFiles = new LinkedHashSet<>();
        downloadAndProcessArchive(
                vcsConnection,
                workspace,
                repoSlug,
                branchOrCommit,
                archiveFile -> extractFilesFromArchive(
                        archiveFile,
                        neededFiles,
                        presentFiles,
                        maxFileSizeBytes,
                        (relativePath, bytes) -> {
                            results.put(relativePath, new String(bytes, StandardCharsets.UTF_8));
                            return true;
                        }));
        return new ArchiveSnapshot(results, presentFiles);
    }

    /**
     * Downloads a branch/commit archive and extracts the requested text files directly
     * into an isolated local directory.
     * <p>
     * This variant is intended for consumers such as repository index generation builds that
     * already operate on local paths. It avoids retaining all requested file contents
     * in memory and guarantees that archive entries cannot escape {@code targetDirectory}.
     *
     * @param vcsConnection   authenticated VCS connection
     * @param workspace       workspace / owner / namespace
     * @param repoSlug        repository slug
     * @param branchOrCommit  branch name or commit hash to download
     * @param neededFiles     relative file paths to extract ({@code null} = all text files)
     * @param targetDirectory isolated directory that will receive repository-relative files
     * @return repository-relative paths successfully extracted into the target directory
     * @throws IOException if the archive download or extraction fails
     */
    public Set<String> downloadAndExtractFilesToDirectory(
            VcsConnection vcsConnection,
            String workspace,
            String repoSlug,
            String branchOrCommit,
            Set<String> neededFiles,
            Path targetDirectory
    ) throws IOException {
        return downloadAndExtractSnapshotToDirectory(
                vcsConnection,
                workspace,
                repoSlug,
                branchOrCommit,
                neededFiles,
                targetDirectory).extractedFiles();
    }

    /**
     * Directory-extraction variant that also preserves archive path presence.
     * A requested path can be present but intentionally not extracted when it
     * is binary or exceeds the text-file size limit.
     */
    public ArchiveDirectorySnapshot downloadAndExtractSnapshotToDirectory(
            VcsConnection vcsConnection,
            String workspace,
            String repoSlug,
            String branchOrCommit,
            Set<String> neededFiles,
            Path targetDirectory
    ) throws IOException {
        Objects.requireNonNull(targetDirectory, "targetDirectory");
        Path normalizedTarget = targetDirectory.toAbsolutePath().normalize();
        Files.createDirectories(normalizedTarget);
        setWorldReadable(normalizedTarget, true);

        Set<String> presentFiles = new LinkedHashSet<>();
        return downloadAndProcessArchive(
                vcsConnection,
                workspace,
                repoSlug,
                branchOrCommit,
                archiveFile -> {
                    Set<String> extractedFiles = extractFilesToDirectory(
                            archiveFile,
                            neededFiles,
                            presentFiles,
                            normalizedTarget);
                    return new ArchiveDirectorySnapshot(extractedFiles, presentFiles);
                });
    }

    private <T> T downloadAndProcessArchive(
            VcsConnection vcsConnection,
            String workspace,
            String repoSlug,
            String branchOrCommit,
            ArchiveProcessor<T> processor
    ) throws IOException {
        Acquisition acquisition = currentAcquisition.get();
        if (acquisition != null) {
            return processor.process(acquisition.acquire(vcsConnection, workspace, repoSlug, branchOrCommit));
        }
        VcsClient client = vcsClientProvider.getClient(vcsConnection);
        Path tempFile = Files.createTempFile("codecrow-branch-archive-", ".zip");

        try {
            long archiveSize = client.downloadRepositoryArchiveToFile(
                    workspace, repoSlug, branchOrCommit, tempFile);

            String shortRef = branchOrCommit.length() > 12
                    ? branchOrCommit.substring(0, 12) + "…"
                    : branchOrCommit;
            log.info("Downloaded branch archive: {} ({}/{} @ {})",
                    formatBytes(archiveSize), workspace, repoSlug, shortRef);

            return processor.process(tempFile);
        } finally {
            try {
                Files.deleteIfExists(tempFile);
            } catch (IOException e) {
                log.warn("Failed to delete temp archive file: {}", tempFile);
            }
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    //  Internal helpers
    // ──────────────────────────────────────────────────────────────────────────

    /**
     * Streams through the zip archive, extracting only the needed files.
     * Strips the VCS-provider archive root prefix from paths.
     */
    private Set<String> extractFilesFromArchive(
            Path archiveFile,
            Set<String> neededFiles,
            Set<String> presentFiles,
            long maxFileSizeBytes,
            ExtractedFileConsumer consumer
    ) throws IOException {
        Set<String> extractedFiles = new LinkedHashSet<>();
        int skippedBinary = 0;
        int skippedLarge = 0;
        int skippedNotNeeded = 0;
        int skippedUnsafe = 0;
        ArchiveExtractionBudget budget = new ArchiveExtractionBudget();

        try (ZipInputStream zis = new ZipInputStream(Files.newInputStream(archiveFile))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    zis.closeEntry();
                    continue;
                }

                String relativePath = stripArchiveRoot(entry.getName());
                ArchiveEntryBudget entryBudget = budget.beginEntry(relativePath, entry.getSize());

                // Skip files we don't need
                if (RepositoryFileScope.excludes(relativePath) || (neededFiles != null && !neededFiles.isEmpty()
                        && !neededFiles.contains(relativePath))) {
                    skippedNotNeeded++;
                    drainEntry(zis, entryBudget);
                    zis.closeEntry();
                    continue;
                }

                presentFiles.add(relativePath);

                // The in-memory API must not retain an unbounded archive
                // member. RAG uses extractFilesToDirectory below instead,
                // which streams every accepted entry to disk.
                ZipEntryContent content = readZipEntryBounded(zis, entryBudget, maxFileSizeBytes);

                if (content.tooLarge()) {
                    log.debug("Skipping large file {} (more than {} bytes)",
                            relativePath, maxFileSizeBytes);
                    skippedLarge++;
                    zis.closeEntry();
                    continue;
                }
                byte[] bytes = content.bytes();

                // Skip binary files (null bytes in first 1 KB)
                if (isBinary(bytes)) {
                    skippedBinary++;
                    zis.closeEntry();
                    continue;
                }

                if (consumer.accept(relativePath, bytes)) {
                    extractedFiles.add(relativePath);
                } else {
                    skippedUnsafe++;
                }
                zis.closeEntry();

                // Early exit: if we have all needed files, stop scanning the archive
                if (neededFiles != null && !neededFiles.isEmpty()
                        && extractedFiles.size() >= neededFiles.size()) {
                    break;
                }
            }
        }

        log.info("Archive extraction: {} files extracted, {} skipped (not needed), "
                        + "{} binary, {} too large, {} unsafe. Requested: {}",
                extractedFiles.size(), skippedNotNeeded, skippedBinary, skippedLarge, skippedUnsafe,
                neededFiles != null ? neededFiles.size() : "all");

        return extractedFiles;
    }

    /**
     * Streams archive entries directly into an isolated repository directory.
     * This is the RAG path: it intentionally has no archive-size or entry-size
     * ceiling, so large repositories do not require correspondingly large JVM
     * heaps. Only a small prefix and a fixed copy buffer are held in memory.
     */
    private Set<String> extractFilesToDirectory(
            Path archiveFile,
            Set<String> neededFiles,
            Set<String> presentFiles,
            Path targetDirectory
    ) throws IOException {
        Set<String> extractedFiles = new LinkedHashSet<>();
        int skippedBinary = 0;
        int skippedNotNeeded = 0;
        int skippedUnsafe = 0;
        ArchiveExtractionBudget budget = new ArchiveExtractionBudget();

        try (ZipInputStream zis = new ZipInputStream(Files.newInputStream(archiveFile))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    zis.closeEntry();
                    continue;
                }

                String relativePath = stripArchiveRoot(entry.getName());
                ArchiveEntryBudget entryBudget = budget.beginEntry(relativePath, entry.getSize());
                if (RepositoryFileScope.excludes(relativePath) || (neededFiles != null && !neededFiles.isEmpty()
                        && !neededFiles.contains(relativePath))) {
                    skippedNotNeeded++;
                    drainEntry(zis, entryBudget);
                    zis.closeEntry();
                    continue;
                }

                presentFiles.add(relativePath);
                Path targetFile = resolveTargetFile(targetDirectory, relativePath);
                if (targetFile == null) {
                    skippedUnsafe++;
                    drainEntry(zis, entryBudget);
                    zis.closeEntry();
                    continue;
                }

                byte[] prefix = zis.readNBytes(1024);
                entryBudget.consume(prefix.length);
                if (isBinary(prefix, prefix.length)) {
                    skippedBinary++;
                    drainEntry(zis, entryBudget);
                    zis.closeEntry();
                    continue;
                }

                try (OutputStream output = Files.newOutputStream(targetFile)) {
                    output.write(prefix);
                    byte[] buffer = new byte[8192];
                    int length;
                    while ((length = zis.read(buffer)) > 0) {
                        entryBudget.consume(length);
                        output.write(buffer, 0, length);
                    }
                } catch (IOException extractionFailure) {
                    Files.deleteIfExists(targetFile);
                    throw extractionFailure;
                }
                setWorldReadable(targetFile, false);
                extractedFiles.add(relativePath);
                zis.closeEntry();

                if (neededFiles != null && !neededFiles.isEmpty()
                        && extractedFiles.size() >= neededFiles.size()) {
                    break;
                }
            }
        }

        log.info("Archive extraction: {} files streamed to disk, {} skipped (not needed), "
                        + "{} binary, {} unsafe. Requested: {}",
                extractedFiles.size(), skippedNotNeeded, skippedBinary, skippedUnsafe,
                neededFiles != null ? neededFiles.size() : "all");
        return extractedFiles;
    }

    private Path resolveTargetFile(Path targetDirectory, String relativePath) throws IOException {
        Path targetFile;
        try {
            targetFile = targetDirectory.resolve(relativePath).normalize();
        } catch (RuntimeException e) {
            log.warn("Skipping invalid archive entry path: {}", relativePath);
            return null;
        }
        if (!targetFile.startsWith(targetDirectory) || targetFile.equals(targetDirectory)) {
            log.warn("Skipping archive entry outside target directory: {}", relativePath);
            return null;
        }

        Path parent = targetFile.getParent();
        Files.createDirectories(parent);
        for (Path directory = parent;
             directory != null && directory.startsWith(targetDirectory);
             directory = directory.getParent()) {
            setWorldReadable(directory, true);
        }
        return targetFile;
    }

    private void setWorldReadable(Path path, boolean directory) {
        File file = path.toFile();
        file.setReadable(true, false);
        if (directory) {
            file.setExecutable(true, false);
        }
    }

    /**
     * Strips the VCS-provider archive root directory from a zip entry path.
     * <p>
     * VCS archives wrap all files in a root directory whose name varies by provider:
     * <ul>
     *   <li>Bitbucket: {@code {workspace}-{repo}-{hash}/path/to/file}</li>
     *   <li>GitHub:    {@code {owner}-{repo}-{hash}/path/to/file}</li>
     *   <li>GitLab:    {@code {repo}-{branch}-{hash}/path/to/file}</li>
     * </ul>
     * This method strips the first path component (everything up to and including
     * the first {@code /}).
     */
    static String stripArchiveRoot(String entryPath) {
        int firstSlash = entryPath.indexOf('/');
        if (firstSlash >= 0 && firstSlash < entryPath.length() - 1) {
            return entryPath.substring(firstSlash + 1);
        }
        return entryPath;
    }

    private ZipEntryContent readZipEntryBounded(
            ZipInputStream zis,
            ArchiveEntryBudget entryBudget,
            long maxFileSizeBytes
    ) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(8192);
        byte[] buffer = new byte[8192];
        long totalBytes = 0;
        boolean tooLarge = false;
        int len;
        while ((len = zis.read(buffer)) > 0) {
            entryBudget.consume(len);
            totalBytes += len;
            if (totalBytes > maxFileSizeBytes) {
                tooLarge = true;
                continue;
            }
            baos.write(buffer, 0, len);
        }
        return tooLarge
                ? ZipEntryContent.TOO_LARGE
                : new ZipEntryContent(baos.toByteArray(), false);
    }

    private void drainEntry(ZipInputStream zis, ArchiveEntryBudget entryBudget) throws IOException {
        byte[] buffer = new byte[8192];
        int length;
        while ((length = zis.read(buffer)) > 0) {
            entryBudget.consume(length);
        }
    }

    private static long envLong(String name, long fallback) {
        try {
            long value = Long.parseLong(System.getenv().getOrDefault(name, String.valueOf(fallback)));
            return value > 0 ? value : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static int envInt(String name, int fallback) {
        try {
            int value = Integer.parseInt(System.getenv().getOrDefault(name, String.valueOf(fallback)));
            return value > 0 ? value : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    /**
     * Checks if the data appears to be binary by looking for null bytes
     * in the first 1024 bytes.
     */
    private boolean isBinary(byte[] data) {
        return isBinary(data, data.length);
    }

    private boolean isBinary(byte[] data, int length) {
        int checkLimit = Math.min(length, 1024);
        for (int i = 0; i < checkLimit; i++) {
            if (data[i] == 0) return true;
        }
        return false;
    }

    private String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        return String.format("%.1f MB", bytes / (1024.0 * 1024.0));
    }

    @FunctionalInterface
    private interface ArchiveProcessor<T> {
        T process(Path archiveFile) throws IOException;
    }

    @FunctionalInterface
    private interface ExtractedFileConsumer {
        boolean accept(String relativePath, byte[] bytes) throws IOException;
    }

    private record ZipEntryContent(byte[] bytes, boolean tooLarge) {
        private static final ZipEntryContent TOO_LARGE = new ZipEntryContent(null, true);
    }

    private final class ArchiveExtractionBudget {
        private long extractedBytes;
        private int entries;

        private ArchiveEntryBudget beginEntry(String relativePath, long declaredSize) throws IOException {
            entries++;
            if (entries > maxArchiveEntries) {
                throw new IOException("Repository archive exceeds RAG_ARCHIVE_MAX_ENTRIES="
                        + maxArchiveEntries);
            }
            if (declaredSize > maxArchiveEntrySizeBytes) {
                throw new IOException("Repository archive entry '" + relativePath
                        + "' exceeds RAG_ARCHIVE_MAX_ENTRY_SIZE_BYTES="
                        + maxArchiveEntrySizeBytes);
            }
            if (declaredSize >= 0
                    && declaredSize > maxArchiveExtractedSizeBytes - extractedBytes) {
                throw new IOException("Repository archive exceeds RAG_ARCHIVE_MAX_EXTRACTED_SIZE_BYTES="
                        + maxArchiveExtractedSizeBytes);
            }
            return new ArchiveEntryBudget(relativePath, this);
        }

        private void consume(String relativePath, long entryBytes, int length) throws IOException {
            if (length > maxArchiveEntrySizeBytes - entryBytes) {
                throw new IOException("Repository archive entry '" + relativePath
                        + "' exceeds RAG_ARCHIVE_MAX_ENTRY_SIZE_BYTES="
                        + maxArchiveEntrySizeBytes);
            }
            if (length > maxArchiveExtractedSizeBytes - extractedBytes) {
                throw new IOException("Repository archive exceeds RAG_ARCHIVE_MAX_EXTRACTED_SIZE_BYTES="
                        + maxArchiveExtractedSizeBytes);
            }
            extractedBytes += length;
        }
    }

    private static final class ArchiveEntryBudget {
        private final String relativePath;
        private final ArchiveExtractionBudget archiveBudget;
        private long bytes;

        private ArchiveEntryBudget(
                String relativePath,
                ArchiveExtractionBudget archiveBudget) {
            this.relativePath = relativePath;
            this.archiveBudget = archiveBudget;
        }

        private void consume(int length) throws IOException {
            archiveBudget.consume(relativePath, bytes, length);
            bytes += length;
        }
    }

    public record ArchiveSnapshot(
            Map<String, String> contents,
            Set<String> presentFiles
    ) {
        public ArchiveSnapshot {
            contents = Collections.unmodifiableMap(new LinkedHashMap<>(contents));
            presentFiles = Collections.unmodifiableSet(new LinkedHashSet<>(presentFiles));
        }
    }

    public record ArchiveDirectorySnapshot(
            Set<String> extractedFiles,
            Set<String> presentFiles
    ) {
        public ArchiveDirectorySnapshot {
            extractedFiles = Collections.unmodifiableSet(new LinkedHashSet<>(extractedFiles));
            presentFiles = Collections.unmodifiableSet(new LinkedHashSet<>(presentFiles));
        }
    }
}
