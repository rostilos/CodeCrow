package org.rostilos.codecrow.pipelineagent.qadoc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.rostilos.codecrow.analysisengine.service.LocalRepositorySnapshotService;
import org.rostilos.codecrow.vcsclient.VcsClientProvider;
import org.rostilos.codecrow.analysisengine.util.DiffParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import org.rostilos.codecrow.core.model.ai.AIConnection;
import org.rostilos.codecrow.core.model.codeanalysis.AnalysisStatus;
import org.rostilos.codecrow.core.model.codeanalysis.CodeAnalysis;
import org.rostilos.codecrow.core.model.codeanalysis.CodeAnalysisIssue;
import org.rostilos.codecrow.core.model.project.Project;
import org.rostilos.codecrow.core.model.project.ProjectAiConnectionBinding;
import org.rostilos.codecrow.core.model.project.config.QaAutoDocConfig;
import org.rostilos.codecrow.analysisengine.dto.request.ai.enrichment.PrEnrichmentDataDto;
import org.rostilos.codecrow.events.analysis.AnalysisCompletedEvent;
import org.rostilos.codecrow.security.oauth.TokenEncryptionService;
import org.rostilos.codecrow.taskmanagement.model.TaskDetails;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Service that calls the inference-orchestrator's {@code /qa-documentation} endpoint
 * to generate a QA-oriented summary of PR changes.
 * <p>
 * This service is responsible for:
 * <ul>
 *   <li>Assembling the request payload (analysis summary, task context, template config)</li>
 *   <li>Making one HTTP call without replaying paid generation on failure</li>
 *   <li>Parsing the response into the full document stored by CodeCrow</li>
 * </ul>
 */
@Service
public class QaDocGenerationService {
    @org.springframework.beans.factory.annotation.Autowired
    protected org.rostilos.codecrow.core.service.AIConnectionResolver aiConnectionResolver =
            new org.rostilos.codecrow.core.service.AIConnectionResolver();


    private static final Logger log = LoggerFactory.getLogger(QaDocGenerationService.class);

    private final String inferenceOrchestratorUrl;
    private final String serviceSecret;
    private final Duration requestTimeout;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final TokenEncryptionService tokenEncryptionService;
    private final LocalRepositorySnapshotService snapshots;
    private final VcsClientProvider vcsClients;

    public QaDocGenerationService(
            @Value("${codecrow.inference-orchestrator.url:http://inference-orchestrator:8000}") String inferenceOrchestratorUrl,
            @Value("${codecrow.inference-orchestrator.service-secret:${codecrow.internal.api.secret:}}") String serviceSecret,
            @Value("${QA_DOC_REQUEST_TIMEOUT_SECONDS:1800}") long requestTimeoutSeconds,
            TokenEncryptionService tokenEncryptionService,
            LocalRepositorySnapshotService snapshots,
            VcsClientProvider vcsClients) {
        if (requestTimeoutSeconds < 1) throw new IllegalArgumentException("QA_DOC_REQUEST_TIMEOUT_SECONDS must be positive");
        this.requestTimeout = Duration.ofSeconds(requestTimeoutSeconds);
        this.snapshots = snapshots;
        this.vcsClients = vcsClients;
        this.inferenceOrchestratorUrl = inferenceOrchestratorUrl;
        this.serviceSecret = serviceSecret == null ? "" : serviceSecret.trim();
        this.tokenEncryptionService = tokenEncryptionService;
        this.objectMapper = new ObjectMapper();
        this.httpClient = HttpClient.newBuilder()
                // Uvicorn serves HTTP/1.1 on the internal clear-text endpoint.
                // Prevent the JDK client from attempting an h2c upgrade.
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(30))
                .build();
    }

    /**
     * Generate QA documentation for a completed analysis.
     * <p>
     * Accepts a fully-populated {@link QaDocGenerationContext} carrying the diff,
     * delta-diff, enrichment data, VCS credentials, task context, and all metadata
     * needed by the inference-orchestrator's multi-stage pipeline.
     *
     * @param project the project
     * @param event   the analysis completed event (contains metrics with issue count, files, etc.)
     * @param ctx     the immutable generation context with all data
     * @return generated QA document text, or null if the LLM decided documentation isn't needed
     * @throws IOException if the inference orchestrator call fails (the generation POST is never automatically retried)
     */
    public String generateQaDocumentation(Project project,
                                           AnalysisCompletedEvent event,
                                           QaDocGenerationContext ctx) throws IOException {
        Map<String, Object> payload = buildPayloadFromContext(project, event.getPrNumber(),
                event.getIssuesFound(), event.getFilesAnalyzed(), event.getMetrics(), ctx);
        return generateWithRepositorySnapshot(project, ctx, payload);
    }

    /**
     * Generate QA documentation from raw PR metadata — used by the {@code /codecrow qa-doc} command
     * processor when no {@link AnalysisCompletedEvent} is available.
     *
     * @param project       the project
     * @param prNumber      pull request number (may be null for branch-only PRs)
     * @param issuesFound   number of issues found in the latest analysis (0 if none)
     * @param filesAnalyzed number of files analyzed (0 if none)
     * @param prMetadata    a map with optional keys: sourceBranch, targetBranch, prTitle, prDescription
     * @param ctx           the immutable generation context with all data
     * @return generated QA document text, or null if the LLM decided documentation isn't needed
     * @throws IOException if the inference orchestrator call fails (the generation POST is never automatically retried)
     */
    public String generateQaDocumentation(Project project,
                                           Long prNumber,
                                           int issuesFound,
                                           int filesAnalyzed,
                                           Map<String, Object> prMetadata,
                                           QaDocGenerationContext ctx) throws IOException {
        Map<String, Object> payload = buildPayloadFromContext(
                project, prNumber, issuesFound, filesAnalyzed, prMetadata, ctx);
        return generateWithRepositorySnapshot(project, ctx, payload);
    }

    private String generateWithRepositorySnapshot(Project project, QaDocGenerationContext ctx,
                                                   Map<String, Object> payload) throws IOException {
        LocalRepositorySnapshotService.PreparedSnapshot snapshot = null;
        try (var acquisition = snapshots.openAcquisition(project.getId())) {
            // Saved paths belong to a completed review; every QA operation owns fresh paths.
            if (ctx.prChangeSummary() != null || ctx.reviewSource() != null && !ctx.reviewSource().isEmpty()) {
                ObjectNode summary = ctx.prChangeSummary() != null ? objectMapper.valueToTree(ctx.prChangeSummary()) : objectMapper.createObjectNode();
                ObjectNode tools = summary.get("toolContext") instanceof ObjectNode savedTools ? savedTools : objectMapper.createObjectNode();
                summary.set("toolContext", tools);
                ObjectNode repository = tools.get("repository") instanceof ObjectNode savedRepository ? savedRepository : objectMapper.createObjectNode();
                tools.set("repository", repository);
                String targetRevision = ctx.reviewSource() != null && ctx.reviewSource().get("targetRevision") instanceof String target ? target : null;
                if (targetRevision == null) targetRevision = repository.path("localRepoRevision").asText(null);
                repository.remove(List.of("localRepoPath", "localReviewOverlayPath", "mcpLocalOnly"));
                if (ctx.prChangeSummary() != null) payload.put("pr_change_summary", summary);
                payload.put("tool_context", tools);
                var repo = project.getEffectiveVcsRepoInfo();
                if (repo != null && repo.getVcsConnection() != null && ctx.sourceRevision() != null
                        && targetRevision != null && !targetRevision.isBlank()) {
                    repository.put("vcsQuotaIdentity", VcsClientProvider.quotaIdentity(repo.getVcsConnection()));
                    repository.put("vcsJobId", org.slf4j.MDC.get("jobId"));
                    var changed = new LinkedHashSet<String>();
                    var deleted = new LinkedHashSet<String>();
                    if (ctx.changedFilePaths() != null) changed.addAll(ctx.changedFilePaths());
                    if (ctx.reviewSource() != null) {
                        if (ctx.reviewSource().get("changedFiles") instanceof List<?> paths) {
                            paths.stream().filter(String.class::isInstance).map(String.class::cast).forEach(changed::add);
                        }
                        if (ctx.reviewSource().get("deletedFiles") instanceof List<?> paths) {
                            paths.stream().filter(String.class::isInstance).map(String.class::cast).forEach(deleted::add);
                        }
                    }
                    for (JsonNode file : summary.path("files")) {
                        String path = file.path("path").asText(null);
                        if (path == null || path.isBlank()) continue;
                        changed.add(path);
                        if ("deleted".equalsIgnoreCase(file.path("changeType").asText())) deleted.add(path);
                    }
                    if (ctx.diff() != null) deleted.addAll(DiffParser.extractDeletedFiles(ctx.diff()));
                    var contents = new LinkedHashMap<String, String>();
                    if (ctx.enrichmentData() != null && ctx.enrichmentData().fileContents() != null) {
                        for (var file : ctx.enrichmentData().fileContents()) {
                            if (!file.skipped() && file.content() != null) contents.put(file.path(), file.content());
                        }
                    }
                    var missing = new LinkedHashSet<>(changed);
                    missing.removeAll(deleted);
                    missing.removeAll(contents.keySet());
                    try {
                        contents.putAll(snapshots.readSourceFiles(repo.getVcsConnection(), repo.getRepoWorkspace(),
                                repo.getRepoSlug(), ctx.sourceRevision(), missing, 5 * 1024 * 1024));
                    } catch (Exception unavailable) {
                        log.warn("QA proposed archive unavailable; continuing with saved source: {}", unavailable.getMessage());
                    }
                    String targetBranch = ctx.targetBranch() != null ? ctx.targetBranch()
                            : repository.path("localRepoTargetBranch").asText(null);
                    snapshot = snapshots.prepareForReview(repo.getVcsConnection(), repo.getRepoWorkspace(),
                            repo.getRepoSlug(), targetBranch, targetRevision, contents, changed, deleted).orElse(null);
                    if (snapshot != null) {
                        var binding = snapshot.transport();
                        repository.put("localRepoPath", binding.path());
                        repository.put("localRepoTargetBranch", binding.targetBranch());
                        repository.put("localRepoRevision", binding.revision());
                        if (binding.reviewOverlayPath() != null) repository.put("localReviewOverlayPath", binding.reviewOverlayPath());
                    }
                }
                if (snapshot == null) log.warn("QA exact source snapshot unavailable; continuing with saved context and provider tools");
            }
        } catch (Exception unavailable) {
            log.warn("QA exact source snapshot preparation failed; continuing from available context: {}", unavailable.getMessage());
        }
        try {
            return callInferenceOrchestrator(payload);
        } finally {
            if (snapshot != null) snapshot.close();
        }
    }

    /**
     * Shared HTTP call to the inference-orchestrator's /qa-documentation endpoint.
     */
    private String callInferenceOrchestrator(Map<String, Object> payload) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException("QA submission cancelled");
        HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                .uri(URI.create(inferenceOrchestratorUrl + "/qa-documentation"))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload)))
                .timeout(requestTimeout);
        if (serviceSecret.isBlank()) {
            log.warn("QA doc generation service secret is not configured; inference orchestrator may reject the request");
        } else {
            requestBuilder.header("x-service-secret", serviceSecret);
        }

        // A lost response does not mean generation stopped; retrying this POST repeats paid work.
        HttpResponse<String> response;
        try {
            response = httpClient.send(requestBuilder.build(), HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("QA doc generation interrupted; not automatically retried", e);
        } catch (java.net.http.HttpTimeoutException e) {
            throw new IOException("QA doc generation timed out (" + e.getMessage() + ", request deadline "
                    + requestTimeout.toSeconds() + "s); not automatically retried", e);
        } catch (IOException e) {
            throw new IOException("QA doc generation response unavailable; not automatically retried: " + e.getMessage(), e);
        }
        if (response.statusCode() != 200) {
            throw new IOException("Inference orchestrator returned " + response.statusCode()
                    + failureDiagnostics(response.body()) + "; not automatically retried");
        }
        String responseBody = response.body();

        if (responseBody == null || responseBody.isBlank()) {
            throw new IOException("Inference orchestrator returned an empty response");
        }

        // Parse the response
        try {
            JsonNode root = objectMapper.readTree(responseBody);
            String documentation = root.path("documentation").asText(null);
            boolean needed = root.path("documentation_needed").asBoolean(true);

            if (!needed) {
                log.info("QA auto-doc: LLM determined documentation is not needed");
                return null;
            }

            // Guard: reject null, blank, or error-sentinel documentation
            if (documentation == null || documentation.isBlank()
                    || documentation.contains("could not be generated")) {
                throw new IOException("Inference orchestrator returned no QA documentation content");
            }

            return documentation;
        } catch (JsonProcessingException e) {
            // Reject unparseable responses — posting raw HTML/error pages to Jira
            // would corrupt the ticket. Fail the command instead of marking it
            // complete without a document.
            log.error("Failed to parse QA doc response as JSON (length={}): {}",
                    responseBody.length(), e.getMessage());
            throw new IOException("Inference orchestrator returned an invalid QA documentation response", e);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            log.error("Failed to parse QA doc response (length={}): {}",
                    responseBody.length(), e.getMessage());
            throw new IOException("Inference orchestrator returned an invalid QA documentation response", e);
        }
    }

    private String failureDiagnostics(String body) {
        if (body == null || body.length() > 16_384) return "";
        try {
            JsonNode detail = objectMapper.readTree(body).path("detail");
            if (!"qa_generation_failed".equals(detail.path("error").asText())) return "";
            String errorId = detail.path("error_id").asText();
            if (!errorId.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) return "";
            String diagnostics = " (error_id=" + errorId;
            String errorType = detail.path("error_type").asText();
            if (errorType.matches("[A-Za-z_][A-Za-z0-9_]{0,99}")) diagnostics += ", error_type=" + errorType;
            JsonNode status = detail.path("upstream_status");
            if (status.isIntegralNumber() && status.asInt() >= 400 && status.asInt() <= 599) {
                diagnostics += ", upstream_status=" + status.asInt();
            }
            return diagnostics + ")";
        } catch (Exception ignored) {
            // Older servers and proxies may return plain text; never expose their raw body.
            return "";
        }
    }

    /**
     * Build the full HTTP payload from a {@link QaDocGenerationContext}.
     * <p>
     * This is the single payload-building method used by both the event-driven listener
     * and the command processor. It sends ALL data needed by the multi-stage Python pipeline:
     * diff (untruncated), delta-diff, enrichment data, VCS credentials, branch info, etc.
     */
    private Map<String, Object> buildPayloadFromContext(Project project,
                                                         Long prNumber,
                                                         int issuesFound,
                                                         int filesAnalyzed,
                                                         Map<String, Object> prMetadata,
                                                         QaDocGenerationContext ctx) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("project_id", project.getId());
        payload.put("job_id", org.slf4j.MDC.get("jobId"));
        payload.put("project_name", project.getName());
        payload.put("pr_number", prNumber);
        payload.put("issues_found", issuesFound);
        payload.put("files_analyzed", filesAnalyzed);

        payload.put("pr_change_summary", ctx.prChangeSummary());
        payload.put("source_revision", ctx.sourceRevision());
        payload.put("project_workspace", project.getWorkspace() != null ? project.getWorkspace().getName() : "");
        payload.put("project_namespace", project.getNamespace());
        var repoInfo = project.getEffectiveVcsRepoInfo();
        if (repoInfo != null && repoInfo.getVcsConnection() != null) {
            try {
                var credentials = new org.rostilos.codecrow.vcsclient.utils.VcsConnectionCredentialsExtractor(tokenEncryptionService)
                        .extractCredentials(repoInfo.getVcsConnection());
                payload.put("access_token", credentials.accessToken());
                payload.put("oauth_client", credentials.oAuthClient());
                payload.put("oauth_secret", credentials.oAuthSecret());
                payload.put("vcs_base_url", credentials.vcsBaseUrl());
            } catch (Exception exception) {
                log.warn("QA repository tools credentials unavailable; documentation continues from saved context");
            }
        }

        // ── AI credentials ──────────────────────────────────────────
        addAiCredentials(payload, project);

        // ── Full diff — NO truncation; the Python pipeline batches intelligently ──
        if (ctx.diff() != null && !ctx.diff().isBlank()) {
            payload.put("diff", ctx.diff());
        }

        // ── Delta diff (same-PR re-run: only the new changes since last analysis) ──
        if (ctx.deltaDiff() != null && !ctx.deltaDiff().isBlank()) {
            payload.put("delta_diff", ctx.deltaDiff());
        }

        // ── Enrichment data (file contents + AST metadata + dependency graph) ──
        // Serialized as-is by Jackson — PrEnrichmentDataDto is a record hierarchy
        if (ctx.enrichmentData() != null && ctx.enrichmentData().hasData()) {
            payload.put("enrichment_data", ctx.enrichmentData());
        }

        // ── Previous documentation (for multi-PR accumulation or same-PR delta) ──
        if (ctx.previousDocumentation() != null && !ctx.previousDocumentation().isBlank()) {
            payload.put("previous_documentation", ctx.previousDocumentation());
        }

        // ── Same-PR re-run flag ──
        payload.put("is_same_pr_rerun", ctx.isSamePrRerun());

        // ── Changed file paths (extracted from diff) ──
        if (ctx.changedFilePaths() != null && !ctx.changedFilePaths().isEmpty()) {
            payload.put("changed_file_paths", ctx.changedFilePaths());
        }

        // ── Non-secret VCS identifiers used in the generated document ──
        if (ctx.vcsProvider() != null) {
            payload.put("vcs_provider", ctx.vcsProvider());
        }
        if (ctx.workspaceSlug() != null) {
            payload.put("workspace_slug", ctx.workspaceSlug());
        }
        if (ctx.repoSlug() != null) {
            payload.put("repo_slug", ctx.repoSlug());
        }
        if (ctx.sourceBranch() != null) {
            payload.put("source_branch", ctx.sourceBranch());
        }
        if (ctx.targetBranch() != null) {
            payload.put("target_branch", ctx.targetBranch());
        }

        // ── PR metadata enriched with analysis summary ──
        Map<String, Object> prMeta = (prMetadata != null)
                ? new LinkedHashMap<>(prMetadata)
                : new LinkedHashMap<>();
        prMeta.put("maxAllowedTokens", project.getEffectiveConfig().maxAnalysisTokenLimit());
        if (ctx.analysis() != null) {
            String summary = buildAnalysisSummary(ctx.analysis());
            if (ctx.analysis().getStatus() == AnalysisStatus.PARTIAL) {
                summary = "Partial PR review. These are the saved findings. Use the available PR changes to plan testing.\n\n" + summary;
            }
            prMeta.put("analysisSummary", summary);
        }
        if (!prMeta.isEmpty()) {
            payload.put("pr_metadata", prMeta);
        }

        // ── Template configuration ──
        QaAutoDocConfig qaConfig = ctx.qaConfig();
        if (qaConfig != null) {
            payload.put("template_mode", qaConfig.effectiveTemplateMode().name());
            if (qaConfig.effectiveTemplateMode() == QaAutoDocConfig.TemplateMode.CUSTOM
                    && qaConfig.customTemplate() != null) {
                payload.put("custom_template", qaConfig.customTemplate());
            }
            payload.put("output_language", qaConfig.effectiveOutputLanguage());
        }

        // ── Task context (if available) — keys match Python placeholder names ──
        TaskDetails taskDetails = ctx.taskDetails();
        if (taskDetails != null) {
            Map<String, String> taskContext = new LinkedHashMap<>();
            taskContext.put("task_key", taskDetails.taskId());
            taskContext.put("task_summary", taskDetails.summary());
            taskContext.put("description", taskDetails.description());
            taskContext.put("status", taskDetails.status());
            taskContext.put("task_type", taskDetails.taskType());
            taskContext.put("priority", taskDetails.priority());
            payload.put("task_context", taskContext);
        }

        return payload;
    }

    /**
     * Extract and decrypt the project's AI credentials, adding them to the payload
     * so the inference-orchestrator can create an LLM without server-level env vars.
     */
    private void addAiCredentials(Map<String, Object> payload, Project project) {
        try {
            AIConnection aiConn = aiConnectionResolver.resolve(project);
            if (aiConn == null) {
                if (!aiConnectionResolver.allowEnvironmentFallback(project)) throw new IllegalStateException("AI connection is not configured");
                log.warn("No AI connection configured for project {} — inference-orchestrator will fall back to env vars",
                        project.getId());
                return;
            }
            payload.put("ai_provider", aiConn.getProviderKey().name().toLowerCase());
            payload.put("ai_model", aiConn.getAiModel());
            payload.put("ai_api_key", tokenEncryptionService.decrypt(aiConn.getApiKeyEncrypted()));
            String parameters = aiConnectionResolver.parametersFor(project, aiConn);
            if (parameters != null) {
                payload.put("ai_custom_parameters", objectMapper.readTree(parameters));
            }
            if (aiConn.getBaseUrl() != null) {
                payload.put("ai_base_url", aiConn.getBaseUrl());
            }
        } catch (Exception e) {
            if (!aiConnectionResolver.allowEnvironmentFallback(project)) throw new IllegalStateException("AI credentials are unavailable", e);
            log.warn("Failed to extract AI credentials for project {} — inference-orchestrator will fall back to env vars: {}",
                    project.getId(), e.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // Analysis summary builder
    // ------------------------------------------------------------------

    /**
     * Build a rich, structured text summary from the code analysis issues.
     * This is what gets sent to the LLM as the {@code {analysis_summary}} placeholder,
     * replacing the previous "No analysis summary available." fallback.
     * <p>
     * The output is Markdown-formatted and grouped by file, with severity breakdown,
     * issue titles, reasons, and suggested fixes. Every active issue record is retained;
     * request-aware prompt packing is handled by the inference orchestrator.
     */
    static String buildAnalysisSummary(CodeAnalysis analysis) {
        if (analysis == null) {
            return "No analysis data available.";
        }

        List<CodeAnalysisIssue> issues = analysis.getIssues();
        if (issues == null || issues.isEmpty()) {
            return "No issues found in this analysis.";
        }

        List<CodeAnalysisIssue> activeIssues = issues.stream()
                .filter(i -> !i.isResolved())
                .toList();

        if (activeIssues.isEmpty()) {
            return "All " + issues.size() + " issues from this analysis have been resolved.";
        }

        StringBuilder sb = new StringBuilder();

        // ── Severity breakdown ──────────────────────────────────────
        sb.append("## Severity Breakdown\n");
        sb.append("- **HIGH**: ").append(analysis.getHighSeverityCount()).append('\n');
        sb.append("- **MEDIUM**: ").append(analysis.getMediumSeverityCount()).append('\n');
        sb.append("- **LOW**: ").append(analysis.getLowSeverityCount()).append('\n');
        sb.append("- **INFO**: ").append(analysis.getInfoSeverityCount()).append('\n');
        if (analysis.getResolvedCount() > 0) {
            sb.append("- **Resolved**: ").append(analysis.getResolvedCount()).append('\n');
        }
        sb.append('\n');

        // ── Issues grouped by file ──────────────────────────────────
        Map<String, List<CodeAnalysisIssue>> byFile = activeIssues.stream()
                .collect(Collectors.groupingBy(
                        CodeAnalysisIssue::getFilePath,
                        LinkedHashMap::new,
                        Collectors.toList()));

        sb.append("## Issues by File (").append(activeIssues.size())
          .append(" active across ").append(byFile.size()).append(" files)\n\n");

        for (Map.Entry<String, List<CodeAnalysisIssue>> entry : byFile.entrySet()) {
            sb.append("### `").append(entry.getKey()).append("`\n");

            for (CodeAnalysisIssue issue : entry.getValue()) {
                sb.append("- **[").append(issue.getSeverity()).append("]**");
                if (issue.getTitle() != null && !issue.getTitle().isBlank()) {
                    sb.append(' ').append(issue.getTitle());
                }
                if (issue.getIssueCategory() != null) {
                    sb.append(" _(").append(issue.getIssueCategory().getDisplayName()).append(")_");
                }
                sb.append('\n');

                // Reason / description
                if (issue.getReason() != null && !issue.getReason().isBlank()) {
                    sb.append("  ").append(issue.getReason()).append('\n');
                }

                // Suggested fix
                if (issue.getSuggestedFixDescription() != null && !issue.getSuggestedFixDescription().isBlank()) {
                    sb.append("  **Suggested fix**: ").append(issue.getSuggestedFixDescription()).append('\n');
                }

                // Line location
                if (issue.getLineNumber() != null) {
                    sb.append("  Line: ").append(issue.getLineNumber());
                    if (issue.getEndLineNumber() != null && !issue.getEndLineNumber().equals(issue.getLineNumber())) {
                        sb.append('-').append(issue.getEndLineNumber());
                    }
                    sb.append('\n');
                }
            }
            sb.append('\n');
        }

        return sb.toString();
    }
}
