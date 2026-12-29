package org.rostilos.codecrow.vcsclient.bitbucket.cloud;

import org.rostilos.codecrow.vcsclient.model.VcsCommit;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** One private Git object store for the synchronous stages of one repository analysis. */
final class BitbucketGitRepository implements AutoCloseable {
    private static final Pattern SHA = Pattern.compile("[a-fA-F0-9]{40}");
    private static final int INITIAL_DEPTH = 32;
    private static final int MAX_DEPTH = 1001;
    private final BitbucketGitArchiveDownloader git;
    private final Path checkout;
    private final Set<String> commits = new HashSet<>();
    private final Map<List<String>, IOException> failedFetches = new HashMap<>();
    private final Map<List<String>, String> bases = new HashMap<>();
    private final Set<List<String>> deepened = new HashSet<>();

    BitbucketGitRepository(BitbucketGitArchiveDownloader git, String workspace, String repository) throws IOException {
        this.git = git;
        this.checkout = git.initialize(workspace, repository);
    }

    static boolean isCommit(String value) {
        return value != null && SHA.matcher(value).matches();
    }

    private String run(String... args) throws IOException {
        return git.run(checkout, List.of(args));
    }

    private void fetch(int depth, String... revisions) throws IOException {
        var arguments = new ArrayList<>(List.of("fetch", "--quiet", "--no-tags", "--depth=" + depth, "origin"));
        arguments.addAll(Arrays.asList(revisions));
        if (failedFetches.containsKey(arguments)) throw failedFetches.get(arguments);
        LoggerFactory.getLogger(getClass()).info("vcs_git_fetch project={} job={} depth={} revisions={}",
                MDC.get("projectId"), MDC.get("jobId"), depth, revisions.length);
        try {
            git.run(checkout, arguments);
            commits.addAll(Arrays.asList(revisions));
        } catch (IOException failure) {
            failedFetches.put(arguments, failure);
            throw failure;
        }
    }

    private void ensure(String... revisions) throws IOException {
        for (String revision : revisions) {
            if (!isCommit(revision)) throw new IOException("Git comparison needs full Bitbucket commit IDs");
        }
        if (!commits.isEmpty()) {
            for (String revision : revisions) {
                if (commits.contains(revision)) continue;
                // An incremental base often arrived as an ancestor of the PR head.
                try {
                    run("cat-file", "-e", revision + "^{commit}");
                    commits.add(revision);
                } catch (IOException absent) {
                    if (Thread.currentThread().isInterrupted()) throw absent;
                }
            }
        }
        String[] missing = Arrays.stream(revisions).distinct().filter(revision -> !commits.contains(revision))
                .toArray(String[]::new);
        if (missing.length > 0) fetch(INITIAL_DEPTH, missing);
    }

    String mergeBase(String base, String head) throws IOException {
        ensure(base, head);
        var key = List.of(base, head);
        if (bases.containsKey(key)) return bases.get(key);
        String ancestor;
        try {
            ancestor = verifiedMergeBase(base, head);
        } catch (IOException shallow) {
            if (!Files.exists(checkout.resolve(".git/shallow")) || Thread.currentThread().isInterrupted() || !deepened.add(key)) throw shallow;
            fetch(MAX_DEPTH, base, head);
            ancestor = verifiedMergeBase(base, head);
        }
        commits.add(ancestor);
        bases.put(key, ancestor);
        return ancestor;
    }

    private String verifiedMergeBase(String base, String head) throws IOException {
        String ancestor = run("merge-base", base, head).strip();
        if (!isCommit(ancestor)) throw new IOException("No Git merge base for Bitbucket comparison");
        Path shallow = checkout.resolve(".git/shallow");
        if (!ancestor.equals(base) && !ancestor.equals(head) && Files.exists(shallow)) {
            // A truncated side path can conceal a newer common ancestor, even on exit 0.
            var boundaries = new HashSet<>(Files.readAllLines(shallow));
            if (run("rev-list", base, head, "^" + ancestor, "--").lines().anyMatch(boundaries::contains)) {
                throw new IOException("Incomplete ancestry for Bitbucket comparison");
            }
        }
        return ancestor;
    }

    String rangeDiff(String base, String head) throws IOException {
        return diff(mergeBase(base, head), head);
    }

    String historyDiff(String hash) throws IOException {
        if (!commits.contains(hash)) throw new IOException("Commit unavailable in local Bitbucket history");
        return commitDiff(hash);
    }

    List<String> parents(String head) throws IOException {
        ensure(head);
        // A shallow boundary must never be interpreted as a repository's initial commit.
        Path shallow = checkout.resolve(".git/shallow");
        if (Files.exists(shallow) && Files.readAllLines(shallow).contains(head)) {
            throw new IOException("Missing Git parent at shallow boundary");
        }
        String parents = run("show", "-s", "--format=%P", head, "--").strip();
        return parents.isEmpty() ? List.of() : List.of(parents.split(" "));
    }

    String commitDiff(String head) throws IOException {
        var parents = parents(head);
        if (!parents.isEmpty()) return diff(parents.get(0), head);
        return run("-c", "core.quotePath=false", "diff-tree", "--root", "--no-commit-id",
                "--no-ext-diff", "--no-textconv", "-p", head, "--");
    }

    String diff(String base, String head) throws IOException {
        return run("-c", "core.quotePath=false", "diff", "--no-ext-diff", "--no-textconv",
                "--no-color", "--find-renames", base, head, "--");
    }

    List<VcsCommit> history(String head, String stop, int limit) throws IOException {
        if (isCommit(stop)) mergeBase(stop, head);
        else ensure(head);
        String log = run("log", "-z", "--topo-order", "--max-count=" + limit,
                "--format=%H%x00%P%x00%an%x00%ae%x00%aI%x00%B", head, "--");
        String[] fields = log.split("\0", -1);
        if ((fields.length - 1) % 6 != 0) throw new IOException("Incomplete Git history");
        List<VcsCommit> result = new ArrayList<>();
        for (int i = 0; i + 5 < fields.length; i += 6) {
            String hash = fields[i];
            if (!isCommit(hash)) throw new IOException("Malformed Git history");
            List<String> parents = fields[i + 1].isEmpty() ? List.of() : List.of(fields[i + 1].split(" "));
            result.add(new VcsCommit(hash, fields[i + 5], fields[i + 2], fields[i + 3],
                    timestamp(fields[i + 4]), parents));
            commits.add(hash);
            if (hash.equals(stop)) break;
        }
        return result;
    }

    private static OffsetDateTime timestamp(String value) {
        try {
            return OffsetDateTime.parse(value);
        } catch (java.time.format.DateTimeParseException invalid) {
            return null;
        }
    }

    long archive(String revision, Path target) throws IOException {
        ensure(revision);
        return git.archive(checkout, revision, target);
    }

    static void validateFilePath(String path) throws IOException {
        if (path == null || path.isBlank() || path.contains("\\") || path.indexOf('\0') >= 0
                || Arrays.stream(path.split("/", -1)).anyMatch(part -> part.isEmpty() || part.equals(".") || part.equals(".."))) {
            throw new IOException("Unsafe Git path");
        }
    }

    boolean exists(String revision, String path) throws IOException {
        ensure(revision);
        String entry = run("ls-tree", "-z", revision, "--", path);
        if (entry.isEmpty()) return false;
        if (!entry.startsWith("100") || !entry.endsWith("\t" + path + "\0")) {
            throw new BitbucketGitArchiveDownloader.GitReadRejected("Expected a regular file in Git tree");
        }
        return true;
    }

    String file(String revision, String path) throws IOException {
        return exists(revision, path) ? run("cat-file", "blob", revision + ":" + path) : null;
    }

    @Override
    public void close() {
        BitbucketGitArchiveDownloader.deleteRecursively(checkout);
    }
}
