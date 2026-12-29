package org.rostilos.codecrow.analysisengine.service.pr;

import org.rostilos.codecrow.analysisengine.service.AstScopeEnricher;
import org.rostilos.codecrow.analysisengine.service.IssueReconciliationEngine;
import org.rostilos.codecrow.analysisengine.service.IssueReconciliationEngine.*;
import org.rostilos.codecrow.astparser.model.ParsedTree;
import org.rostilos.codecrow.astparser.api.ScopeResolver;
import org.rostilos.codecrow.core.util.anchoring.SnippetLocator;
import org.rostilos.codecrow.core.model.codeanalysis.AnalysisStatus;
import org.rostilos.codecrow.core.model.codeanalysis.CodeAnalysis;
import org.rostilos.codecrow.core.model.codeanalysis.CodeAnalysisIssue;
import org.rostilos.codecrow.core.persistence.repository.codeanalysis.CodeAnalysisIssueRepository;
import org.rostilos.codecrow.core.service.CodeAnalysisService;
import org.rostilos.codecrow.core.util.tracking.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Applies deterministic 4-pass issue tracking ({@link IssueTracker}) to PR iterations.
 * <p>
 * When a PR is updated (new push), the AI produces a fresh set of issues. This service
 * matches the new issues against the previous iteration's issues using content-based
 * fingerprints and line hashes, then records the tracking lineage on each new issue.
 * <p>
 * This provides:
 * <ul>
 *   <li>Stable issue identity across PR iterations (VCS comments don't duplicate)</li>
 *   <li>Clear "new / persisting / resolved" classification for the source code viewer</li>
 *   <li>Audit trail via {@code trackedFromIssueId} + {@code trackingConfidence}</li>
 * </ul>
 */
@Service
@Transactional
public class PrIssueTrackingService {

    private static final Logger log = LoggerFactory.getLogger(PrIssueTrackingService.class);

    private final CodeAnalysisIssueRepository issueRepository;
    private final IssueReconciliationEngine reconciliationEngine;
    private final AstScopeEnricher astScopeEnricher;
    private final CodeAnalysisService codeAnalysisService;

    public PrIssueTrackingService(CodeAnalysisIssueRepository issueRepository,
                                  IssueReconciliationEngine reconciliationEngine,
                                  AstScopeEnricher astScopeEnricher,
                                  CodeAnalysisService codeAnalysisService) {
        this.issueRepository = issueRepository;
        this.reconciliationEngine = reconciliationEngine;
        this.astScopeEnricher = astScopeEnricher;
        this.codeAnalysisService = codeAnalysisService;
    }

    /**
     * Run deterministic tracking between a new analysis and the previous analysis for the same PR.
     * <p>
     * For each matched pair:
     * <ul>
     *   <li>{@code trackedFromIssueId} is set to the previous issue's ID</li>
     *   <li>{@code trackingConfidence} is set to the match confidence (EXACT, SHIFTED, etc.)</li>
     * </ul>
     * Unmatched new issues are genuinely new (first time in this PR).
     * Omission closes a previous issue only when the source proves its anchor disappeared.
     *
     * @param newAnalysis      the newly created analysis (issues already persisted, with fingerprints)
     * @param previousAnalysis the most recent previous analysis for the same PR, or null
     * @param newFileContents  file contents for the new analysis commit (for re-computing hashes)
     * @return a tracking summary
     */
    public TrackingSummary trackPrIteration(
            CodeAnalysis newAnalysis,
            CodeAnalysis previousAnalysis,
            Map<String, String> newFileContents
    ) {
        if (previousAnalysis == null || newAnalysis.getStatus() == AnalysisStatus.PARTIAL) {
            log.info("Skipping tracking for first or partial PR analysis {}",
                    newAnalysis.getId());
            return new TrackingSummary(0, 0, newAnalysis.getIssues().size(), 0);
        }

        // BASE findings describe removal impact. HEAD content hashes cannot prove
        // their survival/resolution or relocate their immutable source anchor.
        List<CodeAnalysisIssue> newIssues = newAnalysis.getIssues().stream()
                .filter(i -> i.getAnchorSide() != org.rostilos.codecrow.core.model.codeanalysis.IssueAnchorSide.BASE).toList();
        List<CodeAnalysisIssue> prevIssues = previousAnalysis.getIssues().stream()
                .filter(i -> i.getAnchorSide() != org.rostilos.codecrow.core.model.codeanalysis.IssueAnchorSide.BASE).toList();

        if (newIssues.isEmpty() && prevIssues.isEmpty()) {
            return new TrackingSummary(0, 0, 0, 0);
        }

        // Ingestion has already matched explicit IDs and exact identities across all iterations.
        // A weak fingerprint match must never replace that lineage or close a different ancestor.
        Set<Long> linked = newIssues.stream().map(CodeAnalysisIssue::getTrackedFromIssueId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        var unlinked = newIssues.stream().filter(i -> i.getTrackedFromIssueId() == null).toList();
        var newByFile = groupByFile(unlinked);
        var prevByFile = groupByFile(prevIssues.stream().filter(i -> !linked.contains(i.getId())).toList());
        int matched = newIssues.size() - unlinked.size();
        int newOnly = 0;
        int unanchoredResolved = 0;
        int unanchoredPersisting = 0;
        List<CodeAnalysisIssue> unmatchedPreviousIssues = new ArrayList<>();

        Set<String> allFiles = new HashSet<>(newByFile.keySet());
        allFiles.addAll(prevByFile.keySet());
        for (String filePath : allFiles) {
            var raw = newByFile.getOrDefault(filePath, List.of()).stream()
                    .map(issue -> recomputeTrackable(issue, newFileContents)).toList();
            var base = prevByFile.getOrDefault(filePath, List.of()).stream()
                    .map(TrackableIssue::fromOriginal).toList();
            var tracking = IssueTracker.track(raw, base);
            for (var pair : tracking.getMatchedPairs()) {
                var issue = pair.raw().issue();
                var previous = pair.base().issue();
                issue.setTrackedFromIssueId(previous.getId());
                issue.setTrackingConfidence(pair.confidence());
                PrIssueHistory.Finding.from(List.of(issue, previous)).applyTo(issue);
                if (isUnanchored(previous)) {
                    issue.setTrackingConfidence(TrackingConfidence.UNANCHORED_FP_MATCH);
                    if (issue.isResolved()) unanchoredResolved++;
                    else unanchoredPersisting++;
                }
                issueRepository.save(issue);
                matched++;
            }
            newOnly += tracking.getUnmatchedRaws().size();
            tracking.getUnmatchedBases().stream().map(TrackableIssue::issue)
                    .forEach(unmatchedPreviousIssues::add);
        }

        // ── Post-tracking: snippet verification for matched new issues ──
        // Correct any line drift in the new issues using their codeSnippet anchors
        int snippetCorrected = 0;
        if (newFileContents != null && !newFileContents.isEmpty()) {
            Map<String, List<CodeAnalysisIssue>> matchedNewByFile = newIssues.stream()
                    .filter(i -> i.getTrackedFromIssueId() != null)
                    .filter(i -> i.getCodeSnippet() != null && !i.getCodeSnippet().isBlank())
                    .filter(i -> i.getFilePath() != null)
                    .collect(Collectors.groupingBy(CodeAnalysisIssue::getFilePath));

            ScopeResolver scopeResolver = astScopeEnricher.getFacade().getScopeResolver();

            for (Map.Entry<String, List<CodeAnalysisIssue>> entry : matchedNewByFile.entrySet()) {
                String fileContent = newFileContents.get(entry.getKey());
                if (fileContent == null) continue;
                LineHashSequence lineHashes = LineHashSequence.from(fileContent);
                if (lineHashes.getLineCount() == 0) continue;

                // Use AST overload — tryParse returns null for unsupported files,
                // and the engine overload gracefully falls back to the base method
                ParsedTree tree = astScopeEnricher.tryParse(entry.getKey(), fileContent);
                List<SnippetVerificationResult> corrections;
                try {
                    corrections = reconciliationEngine.verifySnippetAnchors(
                            entry.getValue(), lineHashes, tree, scopeResolver);
                } finally {
                    if (tree != null) tree.close();
                }
                for (SnippetVerificationResult svr : corrections) {
                    CodeAnalysisIssue cai = (CodeAnalysisIssue) svr.issue();
                    log.info("PR snippet verification corrected issue {} in {}:{} -> {}",
                            cai.getId(), entry.getKey(), cai.getLineNumber(), svr.correctedLine());
                    // For CodeAnalysisIssue, lineNumber is the immutable detection-time value.
                    // We update lineHash to reflect the corrected position for future tracking.
                    cai.setLineHash(svr.correctedLineHash());
                    cai.setLineHashContext(svr.correctedContextHash());
                    issueRepository.save(cai);
                    snippetCorrected++;
                }
            }
        }

        ResolutionCheckResult resolutionCheck = resolveUnmatchedPreviousIssues(
                unmatchedPreviousIssues, newAnalysis, newFileContents);
        int resolved = resolutionCheck.resolvedCount();
        codeAnalysisService.saveAnalysis(newAnalysis);
        if (resolved > 0) codeAnalysisService.saveAnalysis(previousAnalysis);
        int sweepRevived = resolutionCheck.keptUnresolvedCount();

        log.info("PR tracking for analysis {}: {} matched, {} new, {} resolved " +
                        "(unanchored: {} resolved, {} persisting, snippetCorrected: {}, sweepWarnings: {}) " +
                        "(previous analysis={})",
                newAnalysis.getId(), matched, newOnly, resolved,
                unanchoredResolved, unanchoredPersisting, snippetCorrected, sweepRevived,
                previousAnalysis.getId());

        return new TrackingSummary(matched, resolved, newOnly,
                prevIssues.stream().filter(CodeAnalysisIssue::isResolved).count(),
                unanchoredResolved, unanchoredPersisting);
    }

    private ResolutionCheckResult resolveUnmatchedPreviousIssues(
            List<CodeAnalysisIssue> unmatchedPreviousIssues,
            CodeAnalysis newAnalysis,
            Map<String, String> newFileContents) {
        if (unmatchedPreviousIssues == null || unmatchedPreviousIssues.isEmpty()) {
            return new ResolutionCheckResult(0, 0);
        }

        List<CodeAnalysisIssue> uniqueUnmatched = deduplicateById(unmatchedPreviousIssues);
        int resolved = 0;
        int kept = 0;

        for (CodeAnalysisIssue previousIssue : uniqueUnmatched) {
            if (previousIssue == null || previousIssue.isResolved()) {
                continue;
            }

            String filePath = previousIssue.getFilePath();
            String fileContent = newFileContents != null && filePath != null
                    ? newFileContents.get(filePath)
                    : null;

            if (fileContent == null || fileContent.isEmpty()) {
                kept++;
                log.warn("PR tracking: previous issue {} omitted but file content unavailable for {} — keeping unresolved",
                        previousIssue.getId(), filePath);
                continue;
            }

            if (!hasReliableAnchor(previousIssue)) {
                kept++;
                log.warn("PR tracking: previous issue {} omitted but has no reliable anchor — keeping unresolved",
                        previousIssue.getId());
                continue;
            }

            if (anchorStillPresent(previousIssue, fileContent)) {
                kept++;
                log.warn("PR tracking: previous issue {} (file={}, line={}) anchor still present "
                                + "but AI omitted it in new review — keeping unresolved",
                        previousIssue.getId(), previousIssue.getFilePath(), previousIssue.getLineNumber());
                continue;
            }

            markPreviousIssueResolved(previousIssue, newAnalysis,
                    "Issue anchor removed in PR iteration");
            issueRepository.save(previousIssue);
            resolved++;
        }

        return new ResolutionCheckResult(resolved, kept);
    }

    private List<CodeAnalysisIssue> deduplicateById(List<CodeAnalysisIssue> issues) {
        List<CodeAnalysisIssue> unique = new ArrayList<>();
        Set<Long> seenIds = new HashSet<>();
        for (CodeAnalysisIssue issue : issues) {
            if (issue == null) continue;
            Long id = issue.getId();
            if (id != null && !seenIds.add(id)) {
                continue;
            }
            unique.add(issue);
        }
        return unique;
    }

    private boolean hasReliableAnchor(CodeAnalysisIssue issue) {
        return (issue.getCodeSnippet() != null && !issue.getCodeSnippet().isBlank())
                || issue.getLineHash() != null;
    }

    private boolean anchorStillPresent(CodeAnalysisIssue issue, String fileContent) {
        LineHashSequence lineHashes = LineHashSequence.from(fileContent);
        if (lineHashes.getLineCount() == 0) {
            return true; // fail open on empty content
        }

        String snippet = issue.getCodeSnippet();
        if (snippet != null && !snippet.isBlank()) {
            SnippetLocator.LocateResult located = SnippetLocator.locate(
                    snippet,
                    fileContent,
                    issue.getLineNumber() != null ? issue.getLineNumber() : 1);
            if (located.strategy() != SnippetLocator.Strategy.NOT_FOUND) {
                return true;
            }

            String firstNonBlank = Arrays.stream(snippet.split("\\r?\\n"))
                    .filter(line -> line != null && !line.isBlank())
                    .findFirst()
                    .orElse(null);
            if (firstNonBlank != null
                    && lineHashes.containsHash(LineHashSequence.hashLine(firstNonBlank))) {
                return true;
            }
        }

        return issue.getLineHash() != null && lineHashes.containsHash(issue.getLineHash());
    }

    private void markPreviousIssueResolved(CodeAnalysisIssue issue, CodeAnalysis newAnalysis, String reason) {
        issue.setResolved(true);
        issue.setResolvedDescription(reason);
        issue.setResolvedByPr(newAnalysis.getPrNumber());
        issue.setResolvedCommitHash(newAnalysis.getCommitHash());
        issue.setResolvedAnalysisId(newAnalysis.getId());
        issue.setResolvedAt(java.time.OffsetDateTime.now());
        issue.setResolvedBy("pr-tracking");
        log.info("PR tracking resolved previous issue {} in PR {} commit {}: {}",
                issue.getId(), newAnalysis.getPrNumber(), newAnalysis.getCommitHash(), reason);
    }

    private record ResolutionCheckResult(int resolvedCount, int keptUnresolvedCount) {}

    // ── Trackable adapter ────────────────────────────────────────────────

    /**
     * Wraps a {@link CodeAnalysisIssue} as a {@link Trackable} for the tracker.
     * Can use either the original stored hashes or recomputed hashes from fresh file content.
     */
    private record TrackableIssue(
            CodeAnalysisIssue issue,
            String fingerprint,
            Integer line,
            String lineHash,
            String filePath
    ) implements Trackable {

        TrackableIssue {
            // A category and the no_hash placeholder cannot identify an untitled finding.
            if (issue.getTitle() == null || issue.getTitle().isBlank()) {
                fingerprint = AnchoredIssueIdentity.forFingerprint(issue, fingerprint);
            }
        }

        @Override public String getIssueFingerprint() { return fingerprint; }
        @Override public Integer getLine() { return line; }
        @Override public String getLineHash() { return lineHash; }
        @Override public String getFilePath() { return filePath; }

        /**
         * Create from an issue using its original stored hashes (for the base/previous side).
         */
        static TrackableIssue fromOriginal(CodeAnalysisIssue issue) {
            return new TrackableIssue(
                    issue,
                    issue.getIssueFingerprint(),
                    issue.getLineNumber(),
                    issue.getLineHash(),
                    issue.getFilePath()
            );
        }
    }

    /**
     * Create a Trackable for a new issue, recomputing line hash from fresh file content.
     * The fingerprint stays the same (it was computed during issue creation), but
     * lineHash is recomputed against the current file content for accurate matching.
     */
    private TrackableIssue recomputeTrackable(CodeAnalysisIssue issue, Map<String, String> fileContents) {
        String lineHash = issue.getLineHash();
        Integer line = issue.getLineNumber();

        // If we have file content, recompute to ensure accuracy
        if (fileContents != null && issue.getFilePath() != null
                && fileContents.containsKey(issue.getFilePath())) {
            LineHashSequence hashes = LineHashSequence.from(fileContents.get(issue.getFilePath()));
            if (line != null && line > 0 && hashes.getLineCount() > 0) {
                lineHash = hashes.getHashForLine(line);
            }
        }

        return new TrackableIssue(
                issue,
                issue.getIssueFingerprint(),
                line,
                lineHash,
                issue.getFilePath()
        );
    }

    /**
     * An issue is "unanchored" when it has no meaningful code location —
     * line is absent or 1, no line hash, and no code snippet.
     * These cannot be reliably tracked by content hashing (IssueTracker Pass 3/4
     * would match them forever on fingerprint+line alone).
     */
    private boolean isUnanchored(CodeAnalysisIssue issue) {
        return (issue.getLineNumber() == null || issue.getLineNumber() <= 1)
                && issue.getLineHash() == null
                && (issue.getCodeSnippet() == null || issue.getCodeSnippet().isBlank());
    }

    private Map<String, List<CodeAnalysisIssue>> groupByFile(List<CodeAnalysisIssue> issues) {
        return issues.stream()
                .filter(i -> i.getFilePath() != null)
                .collect(Collectors.groupingBy(CodeAnalysisIssue::getFilePath));
    }

    // ── Summary DTO ──────────────────────────────────────────────────────

    /**
     * Summary of the tracking result for logging and event publishing.
     */
    public record TrackingSummary(
            int matchedCount,
            int resolvedCount,
            int newIssueCount,
            long previouslyResolvedCount,
            int unanchoredResolvedCount,
            int unanchoredPersistingCount
    ) {
        /** Convenience constructor for first iteration (no tracking). */
        public TrackingSummary(int matchedCount, int resolvedCount, int newIssueCount, long previouslyResolvedCount) {
            this(matchedCount, resolvedCount, newIssueCount, previouslyResolvedCount, 0, 0);
        }

        public boolean isFirstIteration() {
            return matchedCount == 0 && resolvedCount == 0 && previouslyResolvedCount == 0;
        }
    }
}
