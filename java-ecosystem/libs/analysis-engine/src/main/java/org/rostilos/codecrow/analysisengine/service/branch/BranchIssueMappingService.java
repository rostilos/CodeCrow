package org.rostilos.codecrow.analysisengine.service.branch;

import org.rostilos.codecrow.core.model.branch.Branch;
import org.rostilos.codecrow.core.model.branch.BranchIssue;
import org.rostilos.codecrow.core.model.codeanalysis.CodeAnalysisIssue;
import org.rostilos.codecrow.core.model.codeanalysis.IssueAnchorSide;
import org.rostilos.codecrow.core.model.project.Project;
import org.rostilos.codecrow.core.persistence.repository.branch.BranchIssueRepository;
import org.rostilos.codecrow.core.persistence.repository.codeanalysis.CodeAnalysisIssueRepository;
import org.rostilos.codecrow.core.util.tracking.AnchoredIssueIdentity;
import org.rostilos.codecrow.core.util.tracking.PrIssueHistory;
import org.rostilos.codecrow.core.util.tracking.ReconcilableIssue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Handles mapping of {@link CodeAnalysisIssue} records to
 * {@link BranchIssue} records using the same effective findings as incremental review.
 */
@Service
public class BranchIssueMappingService {

    private static final Logger log = LoggerFactory.getLogger(BranchIssueMappingService.class);

    private final CodeAnalysisIssueRepository codeAnalysisIssueRepository;
    private final BranchIssueRepository branchIssueRepository;

    public BranchIssueMappingService(CodeAnalysisIssueRepository codeAnalysisIssueRepository,
                                     BranchIssueRepository branchIssueRepository) {
        this.codeAnalysisIssueRepository = codeAnalysisIssueRepository;
        this.branchIssueRepository = branchIssueRepository;
    }

    // ───────────────── CAI → BranchIssue mapping ─────────────────────────────

    /**
     * Maps all unresolved {@link CodeAnalysisIssue} records for the given
     * changed files to {@link BranchIssue} records on the branch.
     */
    public void mapCodeAnalysisIssuesToBranch(Set<String> changedFiles,
                                              Set<String> filesExistingInBranch,
                                              Branch branch, Project project) {
        mapCodeAnalysisIssuesToBranch(changedFiles, filesExistingInBranch, branch, project, Set.of());
    }

    /**
     * Maps unresolved issues to a branch. When {@code sourcePrNumber} is present,
     * mapping is scoped to that PR and ordered newest PR iteration first, so a merge
     * only carries the logical issues from the PR that actually arrived.
     */
    public void mapCodeAnalysisIssuesToBranch(Set<String> changedFiles,
                                              Set<String> filesExistingInBranch,
                                              Branch branch, Project project,
                                              Long sourcePrNumber) {
        Set<Long> sourcePrNumbers = sourcePrNumber == null
                ? Set.of()
                : Set.of(sourcePrNumber);
        mapCodeAnalysisIssuesToBranch(
                changedFiles, filesExistingInBranch, branch, project, sourcePrNumbers);
    }

    /**
     * Maps one completed merge batch in a single branch-wide deduplication pass.
     * Empty PR scope retains the direct-push behavior and reads branch analyses.
     */
    public void mapCodeAnalysisIssuesToBranch(Set<String> changedFiles,
                                              Set<String> filesExistingInBranch,
                                              Branch branch, Project project,
                                              Set<Long> sourcePrNumbers) {
        Set<Long> prNumbers = sourcePrNumbers == null
                ? Set.of()
                : Set.copyOf(sourcePrNumbers);

        if (changedFiles.isEmpty()) return;
        var history = prNumbers.isEmpty()
                ? codeAnalysisIssueRepository.findDirectPushIssues(
                        project.getId(), branch.getBranchName(), branch.getCommitHash())
                : prHistory(project.getId(), prNumbers);
        if (history.isEmpty()) return;

        Map<Long, BranchIssue> origins = new HashMap<>();
        Map<String, BranchIssue> active = new HashMap<>();
        Map<String, Long> closedThrough = new HashMap<>();
        List<BranchIssue> released = new ArrayList<>();
        for (var existing : branchIssueRepository.findByBranchId(branch.getId())) {
            if (existing.getOriginIssue() != null) origins.put(existing.getOriginIssue().getId(), existing);
            if (!existing.isResolved()) {
                for (String key : identities(existing)) active.putIfAbsent(key, existing);
                if (existing.getContentFingerprint() != null) active.put(existing.getContentFingerprint(), existing);
            } else {
                if (existing.getOriginAnalysisId() != null) {
                    for (String key : identities(existing)) {
                        closedThrough.merge(key, existing.getOriginAnalysisId(), Long::max);
                    }
                }
                if (existing.getContentFingerprint() != null) {
                    existing.setContentFingerprint(null);
                    released.add(existing);
                }
            }
        }
        if (!released.isEmpty()) branchIssueRepository.saveAllAndFlush(released);

        int imported = 0;
        for (var finding : PrIssueHistory.summarize(history)) {
            CodeAnalysisIssue issue = finding.latest();
            String path = issue.getFilePath();
            if (finding.resolved() || path == null || !changedFiles.contains(path)) continue;
            if (!filesExistingInBranch.contains(path) && issue.getAnchorSide() != IssueAnchorSide.BASE) continue;

            var keys = identities(issue);
            var existing = finding.versions().stream().map(CodeAnalysisIssue::getId)
                    .filter(Objects::nonNull).map(origins::get).filter(Objects::nonNull).findFirst()
                    .orElse(null);
            Long analysisId = issue.getAnalysis() == null ? null : issue.getAnalysis().getId();
            if (existing != null && existing.isResolved()) {
                // A subsequent detection can recur without reopening the historical branch row.
                if (analysisId == null || existing.getOriginAnalysisId() == null
                        || analysisId <= existing.getOriginAnalysisId()
                        || (existing.getResolvedAt() != null
                            && !issue.getAnalysis().getCreatedAt().isAfter(existing.getResolvedAt()))) {
                    continue;
                }
                existing = null;
            }
            if (existing == null) {
                existing = keys.stream().map(active::get).filter(Objects::nonNull).findFirst().orElse(null);
            }
            if (existing == null) {
                // A full reconciliation may replay older merges after a branch-level resolution.
                if (analysisId != null && keys.stream().anyMatch(key -> closedThrough.getOrDefault(key, 0L) >= analysisId)) {
                    continue;
                }
                existing = BranchIssue.fromCodeAnalysisIssue(issue, branch);
                if (existing.isResolved()) {
                    // A manual reopen may live on an older version than the newest location.
                    existing.setResolved(false);
                    existing.setContentFingerprint(AnchoredIssueIdentity.forBranchStorage(issue));
                }
                imported++;
            } else if (issue.getId() != null && existing.getOriginIssue() != null
                    && issue.getId().equals(existing.getOriginIssue().getId())) {
                if (existing.getSeverity() == issue.getSeverity()) continue;
                existing.setSeverity(issue.getSeverity());
            } else if (analysisId != null && existing.getOriginAnalysisId() != null
                    && analysisId > existing.getOriginAnalysisId()) {
                var owner = active.get(AnchoredIssueIdentity.forBranchStorage(issue));
                if (owner != null && owner != existing) {
                    log.warn("Skipping conflicting refresh of branch issue {} on branch {}: fingerprint owned by {}",
                            existing.getId(), branch.getId(), owner.getId());
                    continue;
                }
                for (String key : identities(existing)) active.remove(key, existing);
                active.remove(existing.getContentFingerprint(), existing);
                existing.refreshFrom(issue);
            } else {
                continue;
            }
            branchIssueRepository.saveAndFlush(existing);
            if (issue.getId() != null) origins.put(issue.getId(), existing);
            for (String key : identities(existing)) active.put(key, existing);
        }
        log.info("Imported {} findings into branch {}", imported, branch.getBranchName());
    }

    private static List<String> identities(ReconcilableIssue issue) {
        List<String> keys = new ArrayList<>();
        String anchor = AnchoredIssueIdentity.forBranchStorage(issue);
        if (anchor != null) keys.add(anchor);
        keys.addAll(AnchoredIssueIdentity.narratives(issue));
        return keys;
    }

    private List<CodeAnalysisIssue> prHistory(Long projectId, Set<Long> prNumbers) {
        return prNumbers.size() == 1
                ? codeAnalysisIssueRepository.findByProjectIdAndPrNumber(projectId, prNumbers.iterator().next())
                : codeAnalysisIssueRepository.findByProjectIdAndPrNumberIn(projectId, prNumbers);
    }

    public Set<String> findPrIssuePaths(Long projectId, Long prNumber) {
        return findPrIssuePaths(projectId, Set.of(prNumber));
    }

    public Set<String> findPrIssuePaths(Long projectId, Set<Long> prNumbers) {
        if (prNumbers == null || prNumbers.isEmpty()) return Set.of();
        return PrIssueHistory.summarize(prHistory(projectId, prNumbers)).stream()
                .filter(finding -> !finding.resolved())
                .map(finding -> finding.latest().getFilePath())
                .filter(path -> path != null && !path.isBlank())
                .collect(Collectors.toSet());
    }
}
