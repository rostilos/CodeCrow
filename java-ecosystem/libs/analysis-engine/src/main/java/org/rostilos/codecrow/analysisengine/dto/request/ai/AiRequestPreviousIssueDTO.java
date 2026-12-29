package org.rostilos.codecrow.analysisengine.dto.request.ai;

import org.rostilos.codecrow.core.model.branch.BranchIssue;
import org.rostilos.codecrow.core.model.codeanalysis.CodeAnalysisIssue;
import org.rostilos.codecrow.core.model.codeanalysis.IssueCategory;

public record AiRequestPreviousIssueDTO(
        String id,
        String type, // security|quality|performance|style
        String severity, // critical|high|medium|low|info
        String title,
        String reason,
        String suggestedFixDescription,
        String suggestedFixDiff,
        String file,
        Integer line,
        String branch,
        String pullRequestId,
        String status, // open|resolved|ignored
        String category,
        // Resolution tracking fields
        Integer prVersion, // Which PR iteration this issue was found in
        String resolvedDescription, // Description of how the issue was resolved
        String resolvedByCommit, // Commit hash that resolved the issue
        Long resolvedInAnalysisId, // Analysis ID where this was resolved (null if still open)
        // Content-based anchoring
        String anchorSide,
        String codeSnippet // Verbatim source line for line anchoring — Python passes back, Java re-resolves
) {
    public AiRequestPreviousIssueDTO(String id, String type, String severity, String title,
            String reason, String suggestedFixDescription, String suggestedFixDiff, String file,
            Integer line, String branch, String pullRequestId, String status, String category,
            Integer prVersion, String resolvedDescription, String resolvedByCommit,
            Long resolvedInAnalysisId, String codeSnippet) {
        this(id, type, severity, title, reason, suggestedFixDescription, suggestedFixDiff,
                file, line, branch, pullRequestId, status, category, prVersion,
                resolvedDescription, resolvedByCommit, resolvedInAnalysisId, "HEAD", codeSnippet);
    }

    public static AiRequestPreviousIssueDTO fromEntity(CodeAnalysisIssue issue) {
        return fromEntity(issue, issue.isResolved() ? issue : null);
    }

    static AiRequestPreviousIssueDTO fromEntity(CodeAnalysisIssue issue, CodeAnalysisIssue resolution) {
        String categoryStr = issue.getIssueCategory() != null 
            ? issue.getIssueCategory().name() 
            : IssueCategory.CODE_QUALITY.name();
        
        Integer prVersion = null;
        if (issue.getAnalysis() != null) {
            prVersion = issue.getAnalysis().getPrVersion();
        }
        
        return new AiRequestPreviousIssueDTO(
                String.valueOf(issue.getId()),
                categoryStr,
                issue.getSeverity() != null ? issue.getSeverity().name() : null,
                issue.getTitle(),
                issue.getReason(),
                issue.getSuggestedFixDescription(),
                issue.getSuggestedFixDiff(),
                issue.getFilePath(),
                issue.getLineNumber(),
                issue.getAnalysis() == null ? null : issue.getAnalysis().getBranchName(),
                issue.getAnalysis() == null || issue.getAnalysis().getPrNumber() == null ? null : String.valueOf(issue.getAnalysis().getPrNumber()),
                resolution == null ? "open" : "resolved",
                categoryStr,
                prVersion,
                resolution == null ? null : resolution.getResolvedDescription(),
                resolution == null ? null : resolution.getResolvedCommitHash(),
                resolution == null ? null : resolution.getResolvedAnalysisId(),
                issue.getAnchorSide() == org.rostilos.codecrow.core.model.codeanalysis.IssueAnchorSide.BASE ? "BASE" : "HEAD",
                issue.getCodeSnippet()
        );
    }

    /**
     * Factory method that reads all data from a BranchIssue's own fields.
     * Used for AI reconciliation of branch-level issues.
     * The BranchIssue is a fully independent entity — no CodeAnalysisIssue dereference needed.
     *
     * <p><b>ID handling:</b> The {@code id} field is set to the origin
     * {@link CodeAnalysisIssue} ID when available, because
     * reconciliation matches decisions to the request's branch-scoped issue map.
     * If there is no
     * origin issue (e.g. the BranchIssue was created directly), we fall back to
     * the BranchIssue's own PK.
     */
    public static AiRequestPreviousIssueDTO fromBranchIssue(BranchIssue bi) {
        String categoryStr = bi.getIssueCategory() != null
                ? bi.getIssueCategory().name()
                : IssueCategory.CODE_QUALITY.name();

        // Use the reconciled line number if available
        Integer lineNumber = bi.getCurrentLineNumber() != null
                ? bi.getCurrentLineNumber() : bi.getLineNumber();

        // Preserve the origin ID used by the request's branch-scoped decision map.
        // Hibernate allows getId() on a
        // lazy proxy without triggering full initialization.
        String issueId = bi.getOriginIssue() != null
                ? String.valueOf(bi.getOriginIssue().getId())
                : String.valueOf(bi.getId());

        return new AiRequestPreviousIssueDTO(
                issueId,
                categoryStr,
                bi.getSeverity() != null ? bi.getSeverity().name() : null,
                bi.getTitle(),
                bi.getReason(),
                bi.getSuggestedFixDescription(),
                bi.getSuggestedFixDiff(),
                bi.getFilePath(),
                lineNumber,
                bi.getOriginBranchName(),
                bi.getOriginPrNumber() != null ? String.valueOf(bi.getOriginPrNumber()) : null,
                bi.isResolved() ? "resolved" : "open",
                categoryStr,
                null,                        // prVersion — not applicable for branch issues
                bi.getResolvedDescription(),
                bi.getResolvedInCommitHash(),
                bi.getOriginAnalysisId(),    // resolvedInAnalysisId → use origin for provenance
                bi.getAnchorSide() == org.rostilos.codecrow.core.model.codeanalysis.IssueAnchorSide.BASE ? "BASE" : "HEAD",
                bi.getCodeSnippet()
        );
    }
}
