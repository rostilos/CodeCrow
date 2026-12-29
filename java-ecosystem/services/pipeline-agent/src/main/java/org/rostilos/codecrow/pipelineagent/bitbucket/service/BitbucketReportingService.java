package org.rostilos.codecrow.pipelineagent.bitbucket.service;

import okhttp3.OkHttpClient;
import org.rostilos.codecrow.core.model.codeanalysis.CodeAnalysis;
import org.rostilos.codecrow.core.model.project.Project;
import org.rostilos.codecrow.core.model.vcs.EVcsProvider;
import org.rostilos.codecrow.core.model.vcs.VcsRepoBinding;
import org.rostilos.codecrow.core.model.vcs.VcsRepoInfo;
import org.rostilos.codecrow.core.persistence.repository.vcs.VcsRepoBindingRepository;
import org.rostilos.codecrow.analysisengine.service.vcs.VcsReportingService;
import org.rostilos.codecrow.vcsclient.VcsClientProvider;
import org.rostilos.codecrow.vcsclient.bitbucket.cloud.actions.CommentOnBitbucketCloudAction;
import org.rostilos.codecrow.vcsclient.bitbucket.cloud.actions.PostReportOnBitbucketCloudAction;
import org.rostilos.codecrow.vcsclient.bitbucket.model.report.AnalysisSummary;
import org.rostilos.codecrow.vcsclient.bitbucket.model.report.CodeInsightsAnnotation;
import org.rostilos.codecrow.vcsclient.bitbucket.model.report.CodeInsightsReport;
import org.rostilos.codecrow.vcsclient.bitbucket.service.ReportGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.rostilos.codecrow.vcsclient.VcsRateLimitException;
import java.util.Set;

/**
 * Bitbucket-specific implementation of VcsReportingService.
 * Handles posting code analysis results to Bitbucket Cloud,
 * including comments and Code Insights annotations.
 */
@Service
public class BitbucketReportingService implements VcsReportingService {
    private static final Logger log = LoggerFactory.getLogger(BitbucketReportingService.class);
    
    private static final String CODECROW_REVIEW_MARKER = "<!-- codecrow-review -->";
    private static final String CODECROW_INLINE_ISSUE_MARKER = "[codecrow-inline-issue]: #";
    private static final String LEGACY_CODECROW_INLINE_ISSUE_MARKER =
            "<!-- codecrow-inline-issue -->";
    private static final String LEGACY_CODECROW_ISSUES_MARKER = "<!-- codecrow-issues -->";

    private static final String CHECKS_MARKER = "<!-- codecrow-review-checks -->";
    private static final Map<String, List<String>> COMMENT_GROUPS = Map.of(
            "review", List.of(CODECROW_REVIEW_MARKER, "[codecrow-ai-summarize]: #", "[Codecrow AI Summarize]"),
            "issues", List.of(CODECROW_INLINE_ISSUE_MARKER, LEGACY_CODECROW_INLINE_ISSUE_MARKER, LEGACY_CODECROW_ISSUES_MARKER),
            "checks", List.of(CHECKS_MARKER));

    private final ReportGenerator reportGenerator;
    private final VcsClientProvider vcsClientProvider;
    private final VcsRepoBindingRepository vcsRepoBindingRepository;
    private final BitbucketInlineCommentFormatter inlineCommentFormatter =
            new BitbucketInlineCommentFormatter();

    public BitbucketReportingService(
            ReportGenerator reportGenerator,
            VcsClientProvider vcsClientProvider,
            VcsRepoBindingRepository vcsRepoBindingRepository
    ) {
        this.reportGenerator = reportGenerator;
        this.vcsClientProvider = vcsClientProvider;
        this.vcsRepoBindingRepository = vcsRepoBindingRepository;
    }

    @Override
    public EVcsProvider getProvider() {
        return EVcsProvider.BITBUCKET_CLOUD;
    }

    /**
     * Gets VcsRepoInfo from project using the unified accessor.
     */
    private VcsRepoInfo getVcsRepoInfo(Project project) {
        // Use unified method that prefers VcsRepoBinding over legacy vcsBinding
        VcsRepoInfo vcsInfo = project.getEffectiveVcsRepoInfo();
        if (vcsInfo != null) {
            return vcsInfo;
        }

        // Fallback to repository lookup (shouldn't be needed normally)
        VcsRepoBinding vcsRepoBinding = vcsRepoBindingRepository.findByProject_Id(project.getId())
                .orElseThrow(() -> new IllegalStateException(
                        "No VCS binding found for project " + project.getId() +
                        ". Neither ProjectVcsConnectionBinding nor VcsRepoBinding is configured."
                ));

        log.debug("Using VcsRepoBinding repository fallback for project {}: {}/{}",
                project.getId(), vcsRepoBinding.getRepoWorkspace(), vcsRepoBinding.getRepoSlug());

        return vcsRepoBinding;
    }

    /**
     * Posts complete analysis results to Bitbucket including summary comment,
     * Code Insights report, and annotations.
     *
     * @param codeAnalysis The code analysis results
     * @param project The project entity
     * @param pullRequestNumber The PR number on Bitbucket
     * @param platformPrEntityId The internal PR entity ID
     */
    @Override
    @Transactional(readOnly = true)
    public void postAnalysisResults(
            CodeAnalysis codeAnalysis,
            Project project,
            Long pullRequestNumber,
            Long platformPrEntityId
    ) throws IOException {
        postAnalysisResults(codeAnalysis, project, pullRequestNumber, platformPrEntityId, null);
    }
    
    /**
     * Posts complete analysis results to the Bitbucket platform.
     * If placeholderCommentId is provided, updates that comment instead of posting new.
     *
     * @param codeAnalysis The code analysis results
     * @param project The project entity
     * @param pullRequestNumber The PR number on Bitbucket
     * @param platformPrEntityId The internal PR entity ID
     * @param placeholderCommentId Optional ID of placeholder comment to update
     */
    @Override
    @Transactional(readOnly = true)
    public void postAnalysisResults(
            CodeAnalysis codeAnalysis,
            Project project,
            Long pullRequestNumber,
            Long platformPrEntityId,
            String placeholderCommentId
    ) throws IOException {

        log.info("Posting analysis results to Bitbucket for PR {} (placeholderCommentId={})", 
            pullRequestNumber, placeholderCommentId);

        AnalysisSummary summary = reportGenerator.createAnalysisSummary(codeAnalysis, platformPrEntityId);
        String markdownSummary = reportGenerator.createMarkdownSummary(codeAnalysis, summary);
        CodeInsightsReport report = reportGenerator.createCodeInsightsReport(
                summary,
                codeAnalysis
        );
        Set<CodeInsightsAnnotation> annotations = reportGenerator.createReportAnnotations(
                codeAnalysis,
                project
        );

        VcsRepoInfo vcsRepoInfo = getVcsRepoInfo(project);

        OkHttpClient httpClient = vcsClientProvider.getHttpClient(
                vcsRepoInfo.getVcsConnection()
        );

        var action = new CommentOnBitbucketCloudAction(httpClient, vcsRepoInfo, pullRequestNumber);
        Map<String, List<String>> existing;
        try {
            existing = action.findCommentGroups(COMMENT_GROUPS);
        } catch (IOException unavailable) {
            VcsRateLimitException.rethrowIfRateLimited(unavailable);
            if (placeholderCommentId == null) throw unavailable;
            log.warn("Could not list previous reports, skipping cleanup, inline issues and review checks: {}", unavailable.getMessage());
            existing = Map.of("review", List.of());
        }
        for (String id : existing.getOrDefault("issues", List.of())) {
            if (id.equals(placeholderCommentId) || existing.get("review").contains(id)
                    || existing.getOrDefault("checks", List.of()).contains(id)) continue;
            try {
                action.deleteCommentById(id);
            } catch (IOException failed) {
                VcsRateLimitException.rethrowIfRateLimited(failed);
                log.warn("Could not remove previous issue comment {}: {}", id, failed.getMessage());
            }
        }
        if (existing.containsKey("issues")) postInlineIssueComments(action, pullRequestNumber, summary);

        // Keep the previous report until its replacement has been acknowledged.
        postOrUpdateComment(action, existing.get("review"), markdownSummary, placeholderCommentId);
        if (existing.containsKey("checks")) {
            postReviewCheckSummary(action, pullRequestNumber, existing.get("checks").stream().findFirst().orElse(null),
                    reportGenerator.createReviewChecksMarkdown(codeAnalysis, platformPrEntityId));
        }

        postReport(httpClient, vcsRepoInfo, codeAnalysis.getCommitHash(), report);
        postAnnotations(httpClient, vcsRepoInfo, codeAnalysis.getCommitHash(), annotations);

        log.info("Successfully posted analysis results to Bitbucket");
    }

    private void postReviewCheckSummary(CommentOnBitbucketCloudAction action, Long prNumber,
                                        String id, String markdown) throws IOException {
        if (markdown == null) return;
        try {
            if (markdown.isBlank()) {
                if (id != null) action.deleteCommentById(id);
            } else if (id != null) {
                action.updateComment(id, CHECKS_MARKER + "\n" + markdown);
            } else {
                action.postSimpleComment(CHECKS_MARKER + "\n" + markdown);
            }
        } catch (IOException unavailable) {
            VcsRateLimitException.rethrowIfRateLimited(unavailable);
            log.warn("Could not publish review-check summary on Bitbucket PR {}: {}", prNumber, unavailable.getMessage());
        }
    }

    private void postOrUpdateComment(CommentOnBitbucketCloudAction commentAction, List<String> existing,
                                     String markdownSummary, String placeholderCommentId) throws IOException {
        String keep = placeholderCommentId != null ? placeholderCommentId : existing.stream().findFirst().orElse(null);
        String content = markdownSummary + "\n\n" + CODECROW_REVIEW_MARKER;
        if (keep == null) keep = commentAction.postSimpleComment(content);
        else commentAction.updateComment(keep, content);
        // Preserve the prior report until the replacement write is acknowledged.
        for (String id : existing) {
            if (!id.equals(keep)) {
                try { commentAction.deleteCommentById(id); }
                catch (IOException failed) {
                    VcsRateLimitException.rethrowIfRateLimited(failed);
                    log.warn("Could not remove superseded review comment {}: {}", id, failed.getMessage());
                }
            }
        }
    }

    private void postInlineIssueComments(CommentOnBitbucketCloudAction commentAction,
                                         Long pullRequestNumber, AnalysisSummary summary) throws IOException {
        List<BitbucketInlineCommentFormatter.InlineComment> comments =
                inlineCommentFormatter.formatComments(
                        summary.getIssues(), CODECROW_INLINE_ISSUE_MARKER);
        if (comments.isEmpty()) {
            log.debug("No confidently anchored issues to post as Bitbucket inline comments");
            return;
        }

        int posted = 0;
        try {
            for (BitbucketInlineCommentFormatter.InlineComment comment : comments) {
                try {
                    commentAction.postInlineComment(
                            comment.path(), comment.line(), comment.body(), comment.anchorSide());
                    posted++;
                } catch (Exception e) {
                    VcsRateLimitException.rethrowIfRateLimited(e);
                    // A stale or non-diff line can be rejected independently.
                    // Continue so one invalid anchor does not hide other findings.
                    log.warn("Failed to post Bitbucket inline issue on PR {} at {}:{}: {}",
                            pullRequestNumber, comment.path(), comment.line(), e.getMessage());
                }
            }
        } finally {
            log.info("Posted {}/{} Bitbucket inline issue comment(s) on PR {}",
                    posted, comments.size(), pullRequestNumber);
        }
    }

    private void postReport(
            OkHttpClient httpClient,
            VcsRepoInfo vcsRepoInfo,
            String commitHash,
            CodeInsightsReport report
    ) throws IOException {

        log.debug("Posting Code Insights report for commit {}", commitHash);

        PostReportOnBitbucketCloudAction reportAction = new PostReportOnBitbucketCloudAction(
                vcsRepoInfo,
                httpClient
        );

        reportAction.uploadReport(commitHash, report);
    }

    private void postAnnotations(
            OkHttpClient httpClient,
            VcsRepoInfo vcsRepoInfo,
            String commitHash,
            Set<CodeInsightsAnnotation> annotations
    ) throws IOException {

        log.debug("Posting {} annotations for commit {}", annotations.size(), commitHash);

        PostReportOnBitbucketCloudAction reportAction = new PostReportOnBitbucketCloudAction(
                vcsRepoInfo,
                httpClient
        );

        reportAction.uploadAnnotations(commitHash, annotations);
    }
    
    // ==================== Comment Command Support Methods ====================
    
    @Override
    public String postComment(Project project, Long pullRequestNumber, String content, String marker) throws IOException {
        log.info("Posting comment to Bitbucket PR {}", pullRequestNumber);
        
        VcsRepoInfo vcsRepoInfo = getVcsRepoInfo(project);
        OkHttpClient httpClient = vcsClientProvider.getHttpClient(vcsRepoInfo.getVcsConnection());
        
        CommentOnBitbucketCloudAction commentAction = new CommentOnBitbucketCloudAction(
                httpClient,
                vcsRepoInfo,
                pullRequestNumber
        );
        
        // Add marker at the END as HTML comment (invisible to users) if provided
        // The marker itself is already an HTML comment, so just append it
        String fullContent = content;
        if (marker != null && !marker.isEmpty()) {
            fullContent = content + "\n\n" + marker;
        }
        
        // Use postSimpleComment - does NOT delete old comments or add summarize marker
        return commentAction.postSimpleComment(fullContent);
    }
    
    @Override
    public String postCommentReply(Project project, Long pullRequestNumber, String parentCommentId, String content) throws IOException {
        log.info("Posting comment reply to Bitbucket PR {} (parent: {})", pullRequestNumber, parentCommentId);
        
        VcsRepoInfo vcsRepoInfo = getVcsRepoInfo(project);
        OkHttpClient httpClient = vcsClientProvider.getHttpClient(vcsRepoInfo.getVcsConnection());
        
        CommentOnBitbucketCloudAction commentAction = new CommentOnBitbucketCloudAction(
                httpClient,
                vcsRepoInfo,
                pullRequestNumber
        );
        
        // Use the new postCommentReply method that properly creates a threaded reply
        return commentAction.postCommentReply(parentCommentId, content);
    }
    
    @Override
    public int deleteCommentsByMarker(Project project, Long pullRequestNumber, String marker) throws IOException {
        log.info("Deleting comments with marker {} from Bitbucket PR {}", marker, pullRequestNumber);
        
        VcsRepoInfo vcsRepoInfo = getVcsRepoInfo(project);
        OkHttpClient httpClient = vcsClientProvider.getHttpClient(vcsRepoInfo.getVcsConnection());
        
        CommentOnBitbucketCloudAction commentAction = new CommentOnBitbucketCloudAction(
                httpClient,
                vcsRepoInfo,
                pullRequestNumber
        );
        
        return commentAction.deleteCommentsByMarker(marker);
    }

    @Override
    public void deleteComment(Project project, Long pullRequestNumber, String commentId) throws IOException {
        log.info("Deleting comment {} from Bitbucket PR {}", commentId, pullRequestNumber);

        VcsRepoInfo vcsRepoInfo = getVcsRepoInfo(project);
        OkHttpClient httpClient = vcsClientProvider.getHttpClient(vcsRepoInfo.getVcsConnection());
        
        CommentOnBitbucketCloudAction commentAction = new CommentOnBitbucketCloudAction(
                httpClient,
                vcsRepoInfo,
                pullRequestNumber
        );
        
        commentAction.deleteCommentById(commentId);
    }
    
    @Override
    public void updateComment(Project project, Long pullRequestNumber, String commentId, String newContent, String marker) throws IOException {
        log.info("Updating comment {} on Bitbucket PR {}", commentId, pullRequestNumber);
        
        VcsRepoInfo vcsRepoInfo = getVcsRepoInfo(project);
        OkHttpClient httpClient = vcsClientProvider.getHttpClient(vcsRepoInfo.getVcsConnection());
        
        CommentOnBitbucketCloudAction commentAction = new CommentOnBitbucketCloudAction(
                httpClient,
                vcsRepoInfo,
                pullRequestNumber
        );
        
        // Add marker at the END as HTML comment (invisible to users) if provided
        String fullContent = newContent;
        if (marker != null && !marker.isEmpty()) {
            fullContent = newContent + "\n\n" + marker;
        }
        
        commentAction.updateComment(commentId, fullContent);
    }
    
    @Override
    public boolean supportsMermaidDiagrams() {
        // Bitbucket Cloud does not natively render Mermaid diagrams in comments
        return false;
    }
}
