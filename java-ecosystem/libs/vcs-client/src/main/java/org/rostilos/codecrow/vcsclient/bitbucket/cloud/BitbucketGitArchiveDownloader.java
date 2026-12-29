package org.rostilos.codecrow.vcsclient.bitbucket.cloud;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Acquires a private Bitbucket Cloud repository through Git's authenticated
 * HTTPS transport and writes a deterministic working-tree ZIP.
 *
 * <p>Bitbucket's browser archive URL does not accept OAuth Bearer headers for
 * private repositories. Git HTTPS does accept an OAuth access token using the
 * {@code x-token-auth} username. The authorization header is supplied through
 * child-process environment configuration, never through the repository URL or
 * command arguments.</p>
 */
final class BitbucketGitArchiveDownloader {
    private static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(5);
    private static final String GIT_HOST = "https://bitbucket.org";
    private static final String ARCHIVE_ROOT = "codecrow-repository-snapshot-000000000000/";

    @FunctionalInterface
    interface GitCommandRunner {
        String run(Path workingDirectory, Map<String, String> environment, List<String> arguments)
                throws IOException;
    }

    private final String accessToken;
    private final GitCommandRunner commandRunner;

    BitbucketGitArchiveDownloader(String accessToken) {
        this(accessToken, new SystemGitCommandRunner("git", DEFAULT_TIMEOUT));
    }

    BitbucketGitArchiveDownloader(String accessToken, GitCommandRunner commandRunner) {
        if (accessToken == null || accessToken.isBlank()) {
            throw new IllegalArgumentException("Bitbucket Git access token cannot be null or blank");
        }
        this.accessToken = accessToken;
        this.commandRunner = commandRunner;
    }

    long download(String workspace, String repository, String ref, Path targetFile) throws IOException {
        validateRef(ref);
        Path checkout = initialize(workspace, repository);
        try {
            run(checkout, List.of("fetch", "--quiet", "--no-tags", "--depth=1", "origin", ref));
            return archive(checkout, "FETCH_HEAD", targetFile);
        } finally {
            deleteRecursively(checkout);
        }
    }

    Path initialize(String workspace, String repository) throws IOException {
        validateIdentifier("workspace", workspace);
        validateIdentifier("repository", repository);
        Path checkout = Files.createTempDirectory("codecrow-bitbucket-snapshot-");
        try {
            run(checkout, List.of("init", "--quiet"));
            run(checkout, List.of("remote", "add", "origin", repositoryUrl(workspace, repository)));
            return checkout;
        } catch (IOException | RuntimeException failure) {
            deleteRecursively(checkout);
            throw failure;
        }
    }

    String run(Path checkout, List<String> arguments) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException("Git read cancelled");
        return commandRunner.run(checkout, gitEnvironment(), arguments);
    }

    long archive(Path checkout, String revision, Path targetFile) throws IOException {
        Path absoluteTarget = targetFile.toAbsolutePath().normalize();
        Path targetDirectory = absoluteTarget.getParent();
        if (targetDirectory == null) {
            throw new IOException("Repository archive target must have a parent directory");
        }
        Files.createDirectories(targetDirectory);

        Path partialArchive = Files.createTempFile(
                targetDirectory, absoluteTarget.getFileName().toString() + ".", ".partial");

        try {
            run(checkout, List.of("checkout", "--quiet", "--force", "--detach", revision));
            writeWorkingTreeArchive(checkout, partialArchive);
            moveCompletedArchive(partialArchive, absoluteTarget);
            return Files.size(absoluteTarget);
        } catch (IOException | RuntimeException exception) {
            Files.deleteIfExists(partialArchive);
            throw exception;
        }
    }

    private Map<String, String> gitEnvironment() {
        String basicCredential = Base64.getEncoder().encodeToString(
                ("x-token-auth:" + accessToken).getBytes(StandardCharsets.UTF_8));

        Map<String, String> environment = new LinkedHashMap<>();
        environment.put("GIT_TERMINAL_PROMPT", "0");
        environment.put("GIT_CONFIG_NOSYSTEM", "1");
        environment.put("GIT_CONFIG_GLOBAL", "/dev/null");
        environment.put("GIT_LITERAL_PATHSPECS", "1");
        environment.put("GIT_CONFIG_COUNT", "1");
        environment.put("GIT_CONFIG_KEY_0", "http.https://bitbucket.org/.extraHeader");
        environment.put("GIT_CONFIG_VALUE_0", "Authorization: Basic " + basicCredential);
        environment.put("GIT_LFS_SKIP_SMUDGE", "1");
        return environment;
    }

    String branchHead(String workspace, String repository, String branch) throws IOException {
        validateRef(branch);
        String ref = "refs/heads/" + branch;
        Path checkout = initialize(workspace, repository);
        try {
            String result = run(checkout, List.of("ls-remote", "--exit-code", "--heads", "origin", ref));
            String[] parts = result.strip().split("\\t", 2);
            if (parts.length != 2 || !ref.equals(parts[1]) || !BitbucketGitRepository.isCommit(parts[0])) {
                throw new IOException("Bitbucket branch tip unavailable");
            }
            return parts[0];
        } finally {
            deleteRecursively(checkout);
        }
    }

    private static String repositoryUrl(String workspace, String repository) {
        return GIT_HOST + "/" + encodePathSegment(workspace) + "/"
                + encodePathSegment(repository) + ".git";
    }

    private static String encodePathSegment(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static void validateIdentifier(String name, String value) {
        if (value == null || value.isBlank() || containsControlCharacter(value)) {
            throw new IllegalArgumentException("Bitbucket " + name + " cannot be null, blank, or contain controls");
        }
    }

    private static void validateRef(String ref) {
        if (ref == null || ref.isBlank() || ref.startsWith("-") || containsControlCharacter(ref)) {
            throw new IllegalArgumentException(
                    "Bitbucket branch or commit cannot be null, blank, option-like, or contain controls");
        }
    }

    private static boolean containsControlCharacter(String value) {
        return value.chars().anyMatch(Character::isISOControl);
    }

    private static void writeWorkingTreeArchive(Path checkout, Path target) throws IOException {
        List<Path> paths = new ArrayList<>();
        try (var stream = Files.walk(checkout)) {
            stream.filter(path -> !path.equals(checkout))
                    .filter(path -> !isGitMetadata(checkout, path))
                    .filter(path -> !Files.isSymbolicLink(path))
                    .sorted(Comparator.comparing(path -> archiveName(checkout, path)))
                    .forEach(paths::add);
        }

        try (OutputStream output = Files.newOutputStream(target);
             ZipOutputStream zip = new ZipOutputStream(output, StandardCharsets.UTF_8)) {
            ZipEntry rootEntry = new ZipEntry(ARCHIVE_ROOT);
            rootEntry.setTime(0L);
            zip.putNextEntry(rootEntry);
            zip.closeEntry();
            for (Path path : paths) {
                String name = ARCHIVE_ROOT + archiveName(checkout, path);
                boolean directory = Files.isDirectory(path);
                ZipEntry entry = new ZipEntry(directory ? name + "/" : name);
                entry.setTime(0L);
                zip.putNextEntry(entry);
                if (!directory) {
                    Files.copy(path, zip);
                }
                zip.closeEntry();
            }
        }
    }

    private static boolean isGitMetadata(Path checkout, Path path) {
        Path relative = checkout.relativize(path);
        return relative.getNameCount() > 0 && ".git".equals(relative.getName(0).toString());
    }

    private static String archiveName(Path checkout, Path path) {
        return checkout.relativize(path).toString().replace('\\', '/');
    }

    private static void moveCompletedArchive(Path source, Path target) throws IOException {
        try {
            Files.move(source, target,
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    static void deleteRecursively(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes)
                        throws IOException {
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path directory, IOException exception)
                        throws IOException {
                    if (exception != null) {
                        throw exception;
                    }
                    Files.deleteIfExists(directory);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            // Best-effort cleanup must not mask the repository acquisition result.
        }
    }

    static final class GitReadRejected extends IOException {
        GitReadRejected(String message) {
            super(message);
        }
    }

    static final class SystemGitCommandRunner implements GitCommandRunner {
        private static final int MAX_OUTPUT_BYTES = 64 * 1024 * 1024;
        private final String executable;
        private final Duration timeout;

        SystemGitCommandRunner(String executable, Duration timeout) {
            this.executable = executable;
            this.timeout = timeout;
        }

        @Override
        public String run(
                Path workingDirectory,
                Map<String, String> environment,
                List<String> arguments
        ) throws IOException {
            List<String> command = new ArrayList<>(arguments.size() + 1);
            command.add(executable);
            command.addAll(arguments);

            ProcessBuilder processBuilder = new ProcessBuilder(command)
                    .directory(workingDirectory.toFile())
                    .redirectError(ProcessBuilder.Redirect.DISCARD);
            // An enclosing Git process must not redirect this job into another checkout.
            processBuilder.environment().keySet().removeAll(List.of("GIT_DIR", "GIT_COMMON_DIR", "GIT_WORK_TREE",
                    "GIT_INDEX_FILE", "GIT_OBJECT_DIRECTORY", "GIT_ALTERNATE_OBJECT_DIRECTORIES",
                    "GIT_CONFIG_PARAMETERS", "GIT_TEMPLATE_DIR"));
            processBuilder.environment().putAll(environment);

            Process process;
            try {
                process = processBuilder.start();
            } catch (IOException exception) {
                throw new IOException(
                        "Git executable is unavailable for Bitbucket repository acquisition", exception);
            }

            // Drain the pipe while Git runs. One deadline covers both the output and process exit.
            long deadline = System.nanoTime() + timeout.toNanos();
            var output = new FutureTask<>(() -> {
                try (var stream = process.getInputStream()) {
                    return stream.readNBytes(MAX_OUTPUT_BYTES + 1);
                }
            });
            Thread reader = new Thread(output, "bitbucket-git-output");
            reader.setDaemon(true);
            try {
                reader.start();
                byte[] bytes = output.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
                if (bytes.length > MAX_OUTPUT_BYTES) throw new GitReadRejected("Git read exceeds 64 MiB");
                if (!process.waitFor(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) throw new TimeoutException();
                if (process.exitValue() != 0) {
                    throw new IOException(
                            "Git command failed while acquiring Bitbucket repository snapshot"
                                    + " (exit " + process.exitValue() + ")");
                }
                return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            } catch (TimeoutException exception) {
                throw new IOException("Timed out acquiring Bitbucket repository snapshot", exception);
            } catch (ExecutionException exception) {
                throw new IOException("Could not read Bitbucket Git output", exception.getCause());
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while acquiring Bitbucket repository snapshot", exception);
            } finally {
                if (process.isAlive()) stop(process);
            }
        }

        private void stop(Process process) {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
        }
    }
}
