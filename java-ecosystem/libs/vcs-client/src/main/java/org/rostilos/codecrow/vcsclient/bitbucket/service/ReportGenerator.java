package org.rostilos.codecrow.vcsclient.bitbucket.service;

import org.rostilos.codecrow.core.model.codeanalysis.CodeAnalysis;
import org.rostilos.codecrow.core.model.codeanalysis.CodeAnalysisIssue;
import org.rostilos.codecrow.core.model.codeanalysis.IssueSeverity;
import org.rostilos.codecrow.core.model.project.Project;
import org.rostilos.codecrow.core.model.qualitygate.QualityGateResult;
import org.rostilos.codecrow.core.service.AnalysisStatusEvaluator;
import org.rostilos.codecrow.vcsclient.bitbucket.cloud.dto.request.CloudCreateReportRequest;
import org.rostilos.codecrow.vcsclient.bitbucket.model.report.*;
import org.rostilos.codecrow.vcsclient.bitbucket.model.report.formatters.MarkdownAnalysisFormatter;
import org.rostilos.codecrow.vcsclient.bitbucket.model.report.formatters.PlainTextAnalysisFormatter;
import org.rostilos.codecrow.vcsclient.utils.LinksGenerator;
import org.rostilos.codecrow.core.service.SiteSettingsProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;


import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static java.util.stream.Collectors.toSet;

@Component
public class ReportGenerator {
    private static final String TITLE = "CodeCrow";
    private static final String REPORTER = "CodeCrow";
    private static final String LINK_TEXT = "Go to CodeCrow";

    private final SiteSettingsProvider siteSettingsProvider;
    private final AnalysisStatusEvaluator analysisStatusEvaluator;
    private final org.rostilos.codecrow.core.service.reviewcheck.ReviewCheckResultService reviewChecks;

    private static final Logger log = LoggerFactory.getLogger(ReportGenerator.class);

    public ReportGenerator(SiteSettingsProvider siteSettingsProvider, AnalysisStatusEvaluator analysisStatusEvaluator,
                           org.rostilos.codecrow.core.service.reviewcheck.ReviewCheckResultService reviewChecks) {
        this.reviewChecks = reviewChecks;
        this.siteSettingsProvider = siteSettingsProvider;
        this.analysisStatusEvaluator = analysisStatusEvaluator;
    }

    private String getBaseUrl() {
        return siteSettingsProvider.getBaseUrlSettings().frontendUrl();
    }
    /**
     * Creates an AnalysisSummary from a CodeAnalysis entity
     *
     * @param analysis The code analysis entity
     * @return AnalysisSummary with formatted data
     */
    public AnalysisSummary createAnalysisSummary(CodeAnalysis analysis, Long platformPrEntityId) {
        try {
            Project project = analysis.getProject();
            List<CodeAnalysisIssue> issues = analysis.getIssues();

            // Split into resolved and unresolved
            List<CodeAnalysisIssue> resolvedIssues = issues.stream()
                    .filter(CodeAnalysisIssue::isResolved)
                    .toList();

            List<CodeAnalysisIssue> unresolvedIssues = issues.stream()
                    .filter(issue -> !issue.isResolved())
                    .toList();

            // Group unresolved issues by severity
            Map<IssueSeverity, List<CodeAnalysisIssue>> unresolvedBySeverity = unresolvedIssues.stream()
                    .collect(Collectors.groupingBy(CodeAnalysisIssue::getSeverity));

            // Count resolved issues
            int resolvedCount = resolvedIssues.size();

            // Lifecycle-only resolution records must not appear as current affected files.
            Map<String, Integer> fileIssueCount = unresolvedIssues.stream()
                    .collect(Collectors.groupingBy(
                            issue -> issue.getFilePath() != null ? issue.getFilePath() : "unknown",
                            Collectors.collectingAndThen(Collectors.counting(), Math::toIntExact)
                    ));

            // Create severity metrics for unresolved issues only
            AnalysisSummary.SeverityMetric highSeverityMetric = createSeverityMetric(
                    IssueSeverity.HIGH,
                    unresolvedBySeverity.getOrDefault(IssueSeverity.HIGH, List.of()).size(),
                    project,
                    platformPrEntityId,
                    analysis.getPrVersion()
            );

            AnalysisSummary.SeverityMetric mediumSeverityMetric = createSeverityMetric(
                    IssueSeverity.MEDIUM,
                    unresolvedBySeverity.getOrDefault(IssueSeverity.MEDIUM, List.of()).size(),
                    project,
                    platformPrEntityId,
                    analysis.getPrVersion()
            );

            AnalysisSummary.SeverityMetric lowSeverityMetric = createSeverityMetric(
                    IssueSeverity.LOW,
                    unresolvedBySeverity.getOrDefault(IssueSeverity.LOW, List.of()).size(),
                    project,
                    platformPrEntityId,
                    analysis.getPrVersion()
            );

            AnalysisSummary.SeverityMetric infoSeverityMetric = createSeverityMetric(
                    IssueSeverity.INFO,
                    unresolvedBySeverity.getOrDefault(IssueSeverity.INFO, List.of()).size(),
                    project,
                    platformPrEntityId,
                    analysis.getPrVersion()
            );

            AnalysisSummary.SeverityMetric resolvedSeverityMetric = createSeverityMetric(
                    IssueSeverity.RESOLVED,
                    resolvedCount,
                    project,
                    platformPrEntityId,
                    analysis.getPrVersion()
            );

            // Create issue summaries (for both resolved & unresolved)
            List<AnalysisSummary.IssueSummary> issueSummaries = issues.stream()
                    .filter(issue -> !issue.isResolved())
                    .map(issue -> new AnalysisSummary.IssueSummary(
                            issue.getSeverity(),
                            issue.getIssueCategory() != null ? issue.getIssueCategory().name() : null,
                            issue.getFilePath(),
                            issue.getLineNumber(),
                            issue.getTitle(),
                            issue.getReason(),
                            issue.getSuggestedFixDescription(),
                            issue.getSuggestedFixDiff(),
                            LinksGenerator.createIssueUrl(getBaseUrl(), project, issue.getId()),
                            issue.getId(),
                            issue.getCodeSnippet(),
                            issue.getAnchorSide()
                    ))
                    .toList();

            // Evaluate quality gate for the project
            QualityGateResult qualityGateResult;
            try {
                qualityGateResult = analysisStatusEvaluator.evaluateStatus(analysis, project);
            } catch (Exception e) {
                log.warn("Quality gate evaluation failed, marking as SKIPPED: {}", e.getMessage());
                qualityGateResult = QualityGateResult.skipped();
            }

            String reportUrl = LinksGenerator.createPlatformAnalysisUrl(getBaseUrl(), analysis, platformPrEntityId);
            String payload = analysis.getPrChangeSummaryPayload();
            String graphUrl = reportUrl != null && analysis.getPrVersion() != null && payload != null && !payload.isBlank()
                    ? reportUrl + "&version=" + analysis.getPrVersion() + "&subTab=changed-areas" : null;
            return AnalysisSummary.builder()
                    .withProjectNamespace(project.getNamespace())
                    .withPullRequestId(analysis.getPrNumber())
                    .withComment(analysis.getComment())
                    .withPlatformAnalysisUrl(reportUrl)
                    .withChangedAreasUrl(graphUrl)
                    .withPullRequestUrl(LinksGenerator.createPullRequestUrl(analysis))
                    .withAnalysisDate(analysis.getCreatedAt())
                    .withHighSeverityIssues(highSeverityMetric)
                    .withMediumSeverityIssues(mediumSeverityMetric)
                    .withLowSeverityIssues(lowSeverityMetric)
                    .withInfoSeverityIssues(infoSeverityMetric)
                    .withResolvedIssues(resolvedSeverityMetric)
                    .withTotalIssues(unresolvedIssues.size())
                    .withTotalUnresolvedIssues(unresolvedIssues.size())
                    .withIssues(issueSummaries)
                    .withFileIssueCount(fileIssueCount)
                    .withQualityGateResult(qualityGateResult)
                    .withReviewChecks(createMainReviewCheckSummaries(analysis, platformPrEntityId))
                    .build();

        } catch (Exception e) {
            log.error("Error creating analysis summary for analysis ID {}: {}", analysis.getId(), e.getMessage(), e);
            throw new RuntimeException("Failed to create analysis summary", e);
        }
    }

    /**
     * Creates a summary for a single issue
     *
     * @param issue The code analysis issue
     * @param project The project
     * @param analysisId The analysis ID
     * @return IssueSummary
     */
    public AnalysisSummary.IssueSummary createIssueSummary(CodeAnalysisIssue issue, Project project, Long analysisId) {
        return new AnalysisSummary.IssueSummary(
                issue.getSeverity(),
                issue.getIssueCategory() != null ? issue.getIssueCategory().name() : null,
                issue.getFilePath(),
                issue.getLineNumber(),
                issue.getTitle(),
                issue.getReason(),
                issue.getSuggestedFixDescription(),
                issue.getSuggestedFixDiff(),
                LinksGenerator.createIssueUrl(getBaseUrl(), project, issue.getId()),
                issue.getId(),
                issue.getCodeSnippet(),
                issue.getAnchorSide()
        );
    }

    /**
     * Creates severity metric with count and URL
     */
    private AnalysisSummary.SeverityMetric createSeverityMetric(IssueSeverity severity, int count, Project project, Long platformPrEntityId, int prVersion) {
        String url;
        if(severity == IssueSeverity.RESOLVED) {
            url = LinksGenerator.createStatusUrl(getBaseUrl(), project, platformPrEntityId, prVersion, "resolved");
        } else {
            url = LinksGenerator.createSeverityUrl(getBaseUrl(), project, platformPrEntityId, severity, prVersion);
        }

        return new AnalysisSummary.SeverityMetric(severity, count, url);
    }


    /**
     * Creates a markdown-formatted summary for pull request comments
     *
     * @param analysis The analysis to format
     * @param summary The analysis summary
     * @return Markdown-formatted string
     */
    public String createMarkdownSummary(CodeAnalysis analysis, AnalysisSummary summary) {
        return createMarkdownSummary(analysis, summary, false);
    }

    /**
     * Creates a markdown-formatted summary for pull request comments
     *
     * @param analysis The analysis to format
     * @param summary The analysis summary
     * @param useGitHubSpoilers true for GitHub (uses details/summary for collapsible fixes), false for Bitbucket
     * @return Markdown-formatted string
     */
    public String createMarkdownSummary(CodeAnalysis analysis, AnalysisSummary summary, boolean useGitHubSpoilers) {
        try {
            return new MarkdownAnalysisFormatter(useGitHubSpoilers).format(summary);
        } catch (Exception e) {
            log.error("Error creating markdown summary for analysis {}: {}", analysis.getId(), e.getMessage(), e);
            return createFallbackSummary(analysis);
        }
    }

    /**
     * Creates markdown-formatted detailed issues for posting as a separate comment.
     *
     * @param summary The analysis summary
     * @param useGitHubSpoilers true for GitHub (uses details/summary for collapsible fixes), false for Bitbucket
     * @return Markdown-formatted string with detailed issues, or empty string if no issues
     */
    public String createDetailedIssuesMarkdown(AnalysisSummary summary, boolean useGitHubSpoilers) {
        try {
            return new MarkdownAnalysisFormatter(useGitHubSpoilers).formatDetailedIssues(summary);
        } catch (Exception e) {
            log.error("Error creating detailed issues markdown: {}", e.getMessage(), e);
            return "";
        }
    }

    /**
     * Creates a plain text summary for pull request comments
     *
     * @param analysis The analysis to format
     * @return Plain text formatted string
     */
    public String createPlainTextSummary(CodeAnalysis analysis, Long platformPrEntityId) {
        try {
            AnalysisSummary summary = createAnalysisSummary(analysis, platformPrEntityId);
            return new PlainTextAnalysisFormatter().format(summary);
        } catch (Exception e) {
            log.error("Error creating plain text summary for analysis {}: {}", analysis.getId(), e.getMessage(), e);
            return createFallbackSummary(analysis);
        }
    }

    /**
     * Creates a fallback summary when formatting fails
     */
    private String createFallbackSummary(CodeAnalysis analysis) {
        int issueCount = (int) analysis.getIssues().stream()
                .filter(issue -> !issue.isResolved())
                .count();
        if (issueCount == 0) {
            return "✅ Code analysis completed - no issues found.";
        } else {
            return String.format("⚠️ Code analysis completed - found %d issue%s.",
                    issueCount, issueCount == 1 ? "" : "s");
        }
    }

    public CodeInsightsReport createCodeInsightsReport(AnalysisSummary summary, CodeAnalysis analysis) {
        // Determine report status from quality gate evaluation
        String reportStatus = resolveReportStatus(summary);

        return new CloudCreateReportRequest(
                toReport(summary),
                reportDescription(),
                TITLE,
                REPORTER,
                Date.from(analysis.getCreatedAt().toInstant()),
                summary.getPlatformAnalysisUrl(),
                LinksGenerator.createMediaFileUrl(getBaseUrl(), "logo.png"),
                "COVERAGE",
                reportStatus
        );

        //upload report action
    }

    /**
     * Resolves the PASSED/FAILED status from the quality gate result in the summary.
     * Falls back to a simple check when quality gate evaluation was skipped.
     */
    private String resolveReportStatus(AnalysisSummary summary) {
        QualityGateResult qgResult = summary.getQualityGateResult();
        if (qgResult != null && !qgResult.isSkipped()) {
            return qgResult.isPassed() ? "PASSED" : "FAILED";
        }
        // Fallback when no quality gate is configured
        return summary.getTotalUnresolvedIssues() > 0 ? "FAILED" : "PASSED";
    }

    private List<ReportData> toReport(AnalysisSummary summary) {
        List<ReportData> reportData = new ArrayList<>();
        reportData.add(new ReportData("New Issues", new DataValue.Text(
                issueLabel(summary.getTotalUnresolvedIssues()))
        ));
        reportData.add(new ReportData("High severity issues", new DataValue.Text(
                issueLabel(summary.getHighSeverityIssues().getCount()))
        ));
        reportData.add(new ReportData("Medium severity issues", new DataValue.Text(
                issueLabel(summary.getMediumSeverityIssues().getCount()))
        ));
        reportData.add(new ReportData("Low severity issues", new DataValue.Text(
                issueLabel(summary.getLowSeverityIssues().getCount()))
        ));
        reportData.add(new ReportData("Resolved issues", new DataValue.Text(
                issueLabel(summary.getResolvedIssues().getCount()))
        ));
        reportData.add(new ReportData("Analysis details", new DataValue.CloudLink(LINK_TEXT, summary.getPlatformAnalysisUrl())));
        return reportData;
    }

    private static String issueLabel(long count) {
        return count + (count == 1 ? " Issue" : " Issues");
    }

    private static String reportDescription() {
       return "Codecrow analysis processed.";
    }

    public Set<CodeInsightsAnnotation> createReportAnnotations(CodeAnalysis analysis, Project project) {
        final AtomicInteger chunkCounter = new AtomicInteger(0);
        int maxDescriptionLength = 400;
        //client.deleteAnnotations(analysisDetails.getCommitSha(), reportKey);
        //AnnotationUploadLimit uploadLimit = client.getAnnotationUploadLimit();

       return analysis.getIssues().stream()
                .filter(componentIssue -> !componentIssue.isResolved())
                .map(componentIssue -> {
                    String path = componentIssue.getFilePath();
                    // Use title as annotation description if available, fall back to truncated reason
                    String title = componentIssue.getTitle();
                    String description;
                    if (title != null && !title.isBlank()) {
                        description = title;
                    } else {
                        description = componentIssue.getReason().length() > maxDescriptionLength
                                ? componentIssue.getReason().substring(0, maxDescriptionLength)
                                : componentIssue.getReason();
                    }
                    //AnalysisIssueSummary analysisIssueSummary = reportGenerator.createAnalysisIssueSummary(componentIssue, analysisDetails);
                    //Map.Entry<SoftwareQuality, Severity> highestSeverity = findHighestSeverity(componentIssue.getIssue().impacts());
                    return createCodeInsightsAnnotation(
                            componentIssue.getId().toString(),
                            componentIssue.getLineNumber(),
                            LinksGenerator.createIssueUrl(getBaseUrl(), project, componentIssue.getId()),
                            description,
                            path,
                            toBitbucketSeverity(componentIssue.getSeverity()),
                            "CODE_SMELL");
                }).collect(toSet());
    }

    private List<AnalysisSummary.CheckSummary> createMainReviewCheckSummaries(CodeAnalysis analysis, Long platformPrEntityId) {
        try {
            return createReviewCheckSummaries(analysis, platformPrEntityId);
        } catch (RuntimeException unavailable) {
            log.warn("Review checks unavailable for analysis {}: {}", analysis.getId(), unavailable.getMessage());
            String url = LinksGenerator.createStatusUrl(getBaseUrl(), analysis.getProject(),
                    platformPrEntityId, analysis.getPrVersion(), "open") + "&subTab=checks";
            return List.of(new AnalysisSummary.CheckSummary("Dependency checks unavailable", url, false, 0, 0, 0, 0));
        }
    }

    private List<AnalysisSummary.CheckSummary> createReviewCheckSummaries(CodeAnalysis analysis, Long platformPrEntityId) {
        return reviewChecks.findForAnalysis(analysis).stream().map(result -> {
            var findings = result.getFindings().stream().filter(finding -> !finding.isResolved()).toList();
            String label = result.getCheckId().replace('-', ' ');
            label = Character.toUpperCase(label.charAt(0)) + label.substring(1);
            String url = LinksGenerator.createStatusUrl(getBaseUrl(), analysis.getProject(),
                    platformPrEntityId, analysis.getPrVersion(), "open")
                    + "&reviewCheckId=" + java.net.URLEncoder.encode(result.getCheckId(), java.nio.charset.StandardCharsets.UTF_8)
                    + "&subTab=checks";
            return new AnalysisSummary.CheckSummary(label, url, result.isComplete(),
                    (int) findings.stream().filter(f -> f.getSeverity() == IssueSeverity.HIGH).count(),
                    (int) findings.stream().filter(f -> f.getSeverity() == IssueSeverity.MEDIUM).count(),
                    (int) findings.stream().filter(f -> f.getSeverity() == IssueSeverity.LOW).count(),
                    (int) findings.stream().filter(f -> f.getSeverity() == IssueSeverity.INFO).count());
        }).toList();
    }

    /** Check findings retain individual platform records, but share one PR comment. */
    public String createReviewChecksMarkdown(CodeAnalysis analysis, Long platformPrEntityId) {
        List<AnalysisSummary.CheckSummary> summaries;
        try {
            summaries = createReviewCheckSummaries(analysis, platformPrEntityId);
        } catch (RuntimeException unavailable) {
            log.warn("Preserving previous check summary for analysis {}: {}", analysis.getId(), unavailable.getMessage());
            return null;
        }
        StringBuilder markdown = new StringBuilder();
        for (var check : summaries) {
            if (check.total() == 0 && check.complete()) continue;
            markdown.append("### ").append(check.label()).append("\n\n")
                    .append(check.total()).append(" open dependency advisories (")
                    .append(check.high()).append(" high, ").append(check.medium()).append(" medium, ")
                    .append(check.low()).append(" low).\n\n");
            if (!check.complete()) markdown.append("Audit coverage is incomplete; showing available and last-known findings.\n\n");
            markdown.append("[View all findings in CodeCrow](").append(check.url()).append(")\n\n");
        }
        return markdown.toString().strip();
    }

    public CodeInsightsAnnotation createCodeInsightsAnnotation(
            String issueKey,
            int line,
            String issueUrl,
            String message,
            String path,
            String severity,
            String type
    ) {
        return new CloudAnnotation(issueKey,
                line,
                issueUrl,
                message,
                path,
                severity,
                type);
    }

    private static String toBitbucketSeverity(IssueSeverity severity) {
        return switch (severity) {
            case HIGH -> "HIGH";
            case MEDIUM -> "MEDIUM";
            case LOW -> "LOW";
            case INFO -> "LOW"; // Bitbucket doesn't have INFO, map to LOW
            default -> "LOW";
        };
    }
}
