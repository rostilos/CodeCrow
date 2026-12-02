package org.rostilos.codecrow.pipelineagent.generic.processor.command;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.rostilos.codecrow.core.model.codeanalysis.CodeAnalysis;
import org.rostilos.codecrow.core.model.codeanalysis.CodeAnalysisIssue;
import org.rostilos.codecrow.core.model.project.Project;
import org.rostilos.codecrow.core.model.project.config.ProjectConfig;
import org.rostilos.codecrow.core.model.project.config.QaAutoDocConfig;
import org.rostilos.codecrow.core.model.project.config.TaskManagementConfig;
import org.rostilos.codecrow.core.model.taskmanagement.ETaskManagementProvider;
import org.rostilos.codecrow.core.model.taskmanagement.TaskManagementConnection;
import org.rostilos.codecrow.core.model.qadoc.QaDocDocument;
import org.rostilos.codecrow.core.model.qadoc.QaDocState;
import org.rostilos.codecrow.core.model.vcs.EVcsProvider;
import org.rostilos.codecrow.core.persistence.repository.taskmanagement.TaskManagementConnectionRepository;
import org.rostilos.codecrow.core.service.CodeAnalysisService;
import org.rostilos.codecrow.core.service.QaDocDocumentService;
import org.rostilos.codecrow.vcsclient.VcsClientProvider;
import org.rostilos.codecrow.pipelineagent.generic.dto.webhook.WebhookPayload;
import org.rostilos.codecrow.pipelineagent.generic.webhookhandler.WebhookHandler.WebhookResult;
import org.rostilos.codecrow.pipelineagent.qadoc.QaDocGenerationContext;
import org.rostilos.codecrow.pipelineagent.qadoc.QaDocGenerationService;
import org.rostilos.codecrow.pipelineagent.qadoc.QaDocPublicPreviewService;
import org.rostilos.codecrow.core.persistence.repository.qadoc.QaDocStateRepository;
import org.rostilos.codecrow.analysisengine.service.pr.PrFileEnrichmentService;
import org.rostilos.codecrow.analysisengine.dto.request.ai.enrichment.FileContentDto;
import org.rostilos.codecrow.analysisengine.dto.request.ai.enrichment.FileRelationshipDto;
import org.rostilos.codecrow.analysisengine.dto.request.ai.enrichment.PrEnrichmentDataDto;
import org.rostilos.codecrow.taskmanagement.ETaskManagementPlatform;
import org.rostilos.codecrow.taskmanagement.TaskManagementClient;
import org.rostilos.codecrow.taskmanagement.TaskManagementClientFactory;
import org.rostilos.codecrow.taskmanagement.TaskManagementException;
import org.rostilos.codecrow.taskmanagement.model.TaskComment;
import org.rostilos.codecrow.taskmanagement.model.TaskCommentVisibility;
import org.rostilos.codecrow.taskmanagement.model.TaskDetails;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("QaDocCommandProcessor")
class QaDocCommandProcessorTest {

    @Mock private TaskManagementConnectionRepository connectionRepository;
    @Mock private TaskManagementClientFactory clientFactory;
    @Mock private QaDocGenerationService qaDocGenerationService;
    @Mock private CodeAnalysisService codeAnalysisService;
    @Mock private TaskManagementClient taskManagementClient;
    @Mock private VcsClientProvider vcsClientProvider;
    @Mock private QaDocStateRepository qaDocStateRepository;
    @Mock private QaDocDocumentService qaDocDocumentService;
    @Mock private QaDocPublicPreviewService qaDocPublicPreviewService;
    @Mock private PrFileEnrichmentService enrichmentService;
    @Mock private org.rostilos.codecrow.analysisengine.service.LocalRepositorySnapshotService snapshots;
    @Mock private org.rostilos.codecrow.pipelineagent.qadoc.QaDocOperationService operationService;
    @Mock private org.rostilos.codecrow.pipelineagent.qadoc.QaDocOperationService.Operation operation;
    @Mock private org.rostilos.codecrow.core.service.PrChangeSummaryService prChangeSummaryService;

    private QaDocCommandProcessor processor;
    private Project project;
    private final ObjectMapper mapper = new ObjectMapper();
    private Consumer<Map<String, Object>> eventConsumer;
    private List<Map<String, Object>> capturedEvents;

    // ── Shared fixtures ──

    private static final Long PROJECT_ID = 42L;
    private static final Long CONNECTION_ID = 100L;
    private static final String TASK_ID = "PROJ-123";
    private static final String PR_ID = "7";
    private static final String GENERATED_QA_DOC = """
            ### 1. Change Summary
            Login validation changed.

            ### 2. Scope
            Web login flow.

            <!-- codecrow-test-cases:start -->
            ### 3. Test Scenarios
            <!-- codecrow-test-cases:content -->
            **Reject an invalid password** (HIGH)
            - **Expected Result:** Test steps here
            <!-- codecrow-test-cases:end -->

            ### 4. Edge Cases
            Verify an empty password.

            <!-- codecrow-environment:start -->
            ### 6. Environment and Setup Notes
            <!-- codecrow-environment:content -->
            No special setup is required.
            <!-- codecrow-environment:end -->
            """;

    @BeforeEach
    void setUp() {
        processor = new QaDocCommandProcessor(
                connectionRepository,
                clientFactory,
                qaDocGenerationService,
                codeAnalysisService,
                vcsClientProvider,
                qaDocStateRepository,
                qaDocDocumentService,
                qaDocPublicPreviewService,
                enrichmentService
        , prChangeSummaryService, operationService);
        ReflectionTestUtils.setField(processor, "snapshots", snapshots);
        lenient().when(operationService.open(any(), any(), anyString(), any())).thenReturn(operation);
        lenient().when(operation.commit(any())).thenAnswer(inv -> ((java.util.function.Supplier<?>) inv.getArgument(0)).get());

        project = new Project();
        ReflectionTestUtils.setField(project, "id", PROJECT_ID);
        var workspace = new org.rostilos.codecrow.core.model.workspace.Workspace();
        ReflectionTestUtils.setField(workspace, "id", 9L); project.setWorkspace(workspace);
        ReflectionTestUtils.setField(project, "name", "Test Project");

        QaDocDocument persistedDocument = new QaDocDocument(project, 7L);
        ReflectionTestUtils.setField(persistedDocument, "id", 701L);
        lenient().when(qaDocDocumentService.upsertLatestDocument(
                any(), anyLong(), anyString(), nullable(Long.class), nullable(String.class), anyString()
        )).thenReturn(persistedDocument);
        lenient().when(qaDocPublicPreviewService.createPreviewUrl(any()))
                .thenReturn("https://app.codecrow.example/share#token=ccs_test-token");
        lenient().when(qaDocPublicPreviewService.buildPrivateTaskComment(any(), anyLong()))
                .thenReturn("<!-- codecrow-qa-autodoc -->\n\n[View QA documentation (sign-in required)]"
                        + "(https://app.codecrow.example/dashboard/acme/projects/checkout?prNumber=7&subTab=qa-doc)");
        lenient().when(qaDocPublicPreviewService.buildTaskComment(anyString(), anyString()))
                .thenReturn("<!-- codecrow-qa-autodoc -->\n\n"
                        + "### 1. Change Summary\nLogin validation changed.\n\n"
                        + "### 2. Scope\nWeb login flow.\n\n"
                        + "### 3. Test Scenarios\n\n"
                        + "https://app.codecrow.example/share#token=ccs_test-token\n\n"
                        + "### 4. Edge Cases\nVerify an empty password.");

        capturedEvents = new ArrayList<>();
        eventConsumer = capturedEvents::add;
    }

    // ── Helpers ──

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(EVcsProvider.class)
    void recoverableFormattingKeepsThePublicPreviewWithoutAnotherGeneration(EVcsProvider provider) throws IOException {
        setupHappyPath();
        String guide = GENERATED_QA_DOC.replace("<!-- codecrow-test-cases:content -->", "")
                .replace("<!-- codecrow-environment:content -->", "")
                .replace("**Reject an invalid password** (HIGH)", "1. **Reject an invalid password (HIGH)**")
                .replace("<!-- codecrow-", "<!--CODECROW-");
        var saved = new QaDocDocument(project, 7L);
        saved.replaceContent(TASK_ID, null, "abc123", guide); saved.setId(701L);
        when(qaDocDocumentService.upsertLatestDocument(any(), anyLong(), anyString(), any(), any(), eq(guide)))
                .thenReturn(saved);
        when(qaDocGenerationService.generateQaDocumentation(any(), anyLong(), anyInt(), anyInt(), anyMap(), any()))
                .thenReturn(guide);
        var shares = mock(org.rostilos.codecrow.publicshare.service.PublicShareLinkService.class);
        when(shares.issue(anyString(), anyString())).thenReturn(
                new org.rostilos.codecrow.publicshare.api.IssuedPublicShare("ccs_format-test"));
        var settings = mock(org.rostilos.codecrow.core.service.SiteSettingsProvider.class);
        when(settings.getBaseUrlSettings()).thenReturn(new org.rostilos.codecrow.core.dto.admin.BaseUrlSettingsDTO(
                "https://api.example", "https://app.example/", "https://hooks.example"));
        ReflectionTestUtils.setField(processor, "qaDocPublicPreviewService", new QaDocPublicPreviewService(shares, settings));
        var payload = new WebhookPayload(provider, "qa_documentation", "repo-id", "my-repo", "my-org",
                PR_ID, "feature/PROJ-123", "main", "abc123", null);

        assertThat(processor.process(payload, project, eventConsumer, Map.of()).success()).isTrue();

        verify(qaDocGenerationService).generateQaDocumentation(any(), eq(7L), anyInt(), anyInt(), anyMap(), any());
        verify(qaDocDocumentService).upsertLatestDocument(eq(project), eq(7L), eq(TASK_ID), any(), eq("abc123"), eq(guide));
        var comment = ArgumentCaptor.forClass(String.class);
        verify(taskManagementClient).postComment(eq(TASK_ID), comment.capture());
        assertThat(comment.getValue()).contains("/share#token=ccs_format-test&tab=test-cases", "&tab=environment")
                .doesNotContain("Test steps here", "No special setup is required.", "sign-in required");
        assertThat(capturedEvents).noneMatch(event -> "qa_preview_unavailable".equals(event.get("state")));
        verify(shares).issue(anyString(), anyString());
        verify(qaDocStateRepository).save(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(EVcsProvider.class)
    void unmarkedGuideIsSavedAndDeliveredPrivatelyWithoutAnotherGeneration(EVcsProvider provider) throws IOException {
        setupHappyPath();
        String guide = "# QA guide\n\n**Check login** (HIGH)\nVerify invalid passwords show an error.";
        when(qaDocGenerationService.generateQaDocumentation(any(), anyLong(), anyInt(), anyInt(), anyMap(), any()))
                .thenReturn(guide);
        var shares = mock(org.rostilos.codecrow.publicshare.service.PublicShareLinkService.class);
        var settings = mock(org.rostilos.codecrow.core.service.SiteSettingsProvider.class);
        when(settings.getBaseUrlSettings()).thenReturn(new org.rostilos.codecrow.core.dto.admin.BaseUrlSettingsDTO(
                "https://api.example", "https://app.example/", "https://hooks.example"));
        project.setNamespace("checkout"); project.getWorkspace().setSlug("acme");
        ReflectionTestUtils.setField(processor, "qaDocPublicPreviewService", new QaDocPublicPreviewService(shares, settings));
        var payload = new WebhookPayload(provider, "qa_documentation", "repo-id", "my-repo", "my-org",
                PR_ID, "feature/PROJ-123", "main", "abc123", null);

        var result = processor.process(payload, project, eventConsumer, Map.of());

        assertThat(result.success()).isTrue();
        verify(qaDocGenerationService).generateQaDocumentation(any(), eq(7L), anyInt(), anyInt(), anyMap(), any());
        verify(qaDocDocumentService).upsertLatestDocument(eq(project), eq(7L), eq(TASK_ID), any(), eq("abc123"), eq(guide));
        var comment = ArgumentCaptor.forClass(String.class);
        verify(taskManagementClient).postComment(eq(TASK_ID), comment.capture());
        assertThat(comment.getValue()).contains("sign-in required", "/dashboard/acme/projects/checkout?prNumber=7&subTab=qa-doc")
                .doesNotContain("Check login", "invalid passwords", "/share", "token=");
        assertThat(capturedEvents).anyMatch(event -> "qa_preview_unavailable".equals(event.get("state")));
        verify(qaDocStateRepository).save(any());
        verifyNoInteractions(shares);
    }

    @Test
    void explicitHandoffRetryReusesUnmarkedGuideAfterALostPublicationResponse() throws IOException {
        setupHappyPath();
        String guide = "# QA guide\n\n**Check login** (HIGH)\nVerify invalid passwords show an error.";
        when(qaDocGenerationService.generateQaDocumentation(any(), anyLong(), anyInt(), anyInt(), anyMap(), any()))
                .thenReturn(guide);
        var saved = new QaDocDocument(project, 7L);
        saved.replaceContent(TASK_ID, null, "abc123", guide); saved.setId(701L);
        when(qaDocDocumentService.upsertLatestDocument(any(), anyLong(), anyString(), any(), any(), eq(guide)))
                .thenReturn(saved);
        when(qaDocDocumentService.findLatestDocument(PROJECT_ID, 7L))
                .thenReturn(Optional.empty(), Optional.of(saved));
        String privateComment = "<!-- codecrow-qa-autodoc -->\n\nSign in to CodeCrow to read the saved guide.";
        when(qaDocPublicPreviewService.buildPrivateTaskComment(project, 7L)).thenReturn(privateComment);
        when(taskManagementClient.postComment(TASK_ID, privateComment)).thenThrow(new IOException("response lost"));
        var payload = createPayload("feature/PROJ-123");

        assertThat(processor.process(payload, project, eventConsumer, Map.of()).success()).isFalse();
        verify(qaDocStateRepository, never()).save(any());
        when(taskManagementClient.findCommentByMarker(eq(TASK_ID), anyString())).thenReturn(Optional.of(
                new TaskComment("accepted-comment", "bot", privateComment, OffsetDateTime.now(), null)));

        assertThat(processor.process(payload, project, eventConsumer, Map.of()).success()).isTrue();
        verify(qaDocGenerationService).generateQaDocumentation(any(), eq(7L), anyInt(), anyInt(), anyMap(), any());
        verify(qaDocDocumentService).upsertLatestDocument(any(), eq(7L), eq(TASK_ID), any(), eq("abc123"), eq(guide));
        verify(taskManagementClient).postComment(TASK_ID, privateComment);
        verify(taskManagementClient).updateComment(TASK_ID, "accepted-comment", privateComment);
        verify(qaDocPublicPreviewService, never()).createPreviewUrl(any());
        verify(qaDocStateRepository).save(any());
    }

    private static String sourceAndMapDiff() {
        return "diff --git a/src/A.java b/src/A.java\n--- a/src/A.java\n+++ b/src/A.java\n@@ -1 +1 @@\n-old\n+source\n"
                + "diff --git a/web/checkout.js.map b/web/checkout.js.map\n--- a/web/checkout.js.map\n+++ b/web/checkout.js.map\n@@ -1 +1 @@\n-old\n+generated-source-map\n";
    }

    @Test
    void savedQaDiffUsesReviewExclusionsBeforeBuildingModelInputs() throws IOException {
        setupHappyPath();
        when(prChangeSummaryService.reviewSource(any())).thenReturn(Map.of("rawDiff", sourceAndMapDiff()));
        assertThat(processor.process(createPayload("feature/PROJ-123"), project, eventConsumer, Map.of()).success()).isTrue();
        var context = ArgumentCaptor.forClass(QaDocGenerationContext.class);
        verify(qaDocGenerationService).generateQaDocumentation(any(), eq(7L), anyInt(), anyInt(), anyMap(), context.capture());
        assertThat(context.getValue().diff()).contains("+source").doesNotContain("checkout.js.map", "generated-source-map");
        assertThat(context.getValue().changedFilePaths()).containsExactly("src/A.java");
    }

    @Test
    void samePrDeltaUsesItsOwnDocumentCommitAfterAnotherPrUpdatedTheTask() throws IOException {
        setupHappyPath();
        when(prChangeSummaryService.find(eq(PROJECT_ID), eq(7L), eq("abc123"), isNull())).thenReturn(null);
        project = spy(project);
        var repo = mock(org.rostilos.codecrow.core.model.vcs.VcsRepoInfo.class);
        var connection = mock(org.rostilos.codecrow.core.model.vcs.VcsConnection.class);
        doReturn(repo).when(project).getEffectiveVcsRepoInfo();
        when(repo.getVcsConnection()).thenReturn(connection);
        when(repo.getRepoWorkspace()).thenReturn("workspace");
        when(repo.getRepoSlug()).thenReturn("repo");
        when(connection.getProviderType()).thenReturn(EVcsProvider.GITHUB);
        var vcs = mock(org.rostilos.codecrow.vcsclient.VcsClient.class);
        when(vcsClientProvider.getClient(connection)).thenReturn(vcs);
        when(vcs.getPullRequest("workspace", "repo", 7L)).thenReturn(new org.rostilos.codecrow.vcsclient.model.VcsPullRequest(7L, "title", "body", "feature", "main", "base", "abc123", "open", false, "url"));
        when(vcs.getCommitRangeDiff(eq("workspace"), eq("repo"), anyString(), eq("abc123"))).thenReturn(sourceAndMapDiff());
        var source = mock(org.rostilos.codecrow.analysisengine.service.LocalRepositorySnapshotService.PreparedSnapshot.class);
        when(snapshots.prepare(connection, "workspace", "repo", "abc123", "abc123")).thenReturn(Optional.of(source));
        var contents = new PrEnrichmentDataDto(List.of(FileContentDto.of("src/A.java", "class A {}")),
                List.of(), List.of(), PrEnrichmentDataDto.EnrichmentStats.empty());
        var enriched = new PrEnrichmentDataDto(contents.fileContents(), List.of(),
                List.of(FileRelationshipDto.imports("src/A.java", "src/B.java", "B")), contents.stats());
        when(enrichmentService.fetchFileContentsOnly(source, List.of("src/A.java"))).thenReturn(contents);
        when(enrichmentService.enrichContents(contents, List.of("src/A.java"))).thenReturn(enriched);
        var previousPrDoc = new QaDocDocument(project, 7L);
        previousPrDoc.replaceContent(TASK_ID, null, "pr-a-old", GENERATED_QA_DOC);
        var state = new QaDocState(project, TASK_ID);
        state.recordGeneration("pr-a-old", null, 7L);
        state.recordGeneration("pr-b-new", null, 8L);
        when(qaDocStateRepository.findByProjectIdAndTaskId(PROJECT_ID, TASK_ID)).thenReturn(Optional.of(state));
        when(qaDocDocumentService.findLatestDocument(PROJECT_ID, 7L)).thenReturn(Optional.of(previousPrDoc));

        assertThat(processor.process(createPayload("feature/PROJ-123"), project, eventConsumer, Map.of()).success()).isTrue();
        verify(vcs).getCommitRangeDiff("workspace", "repo", "pr-a-old", "abc123");
        verify(vcs, never()).getCommitRangeDiff("workspace", "repo", "pr-b-new", "abc123");
        var context = ArgumentCaptor.forClass(QaDocGenerationContext.class);
        verify(qaDocGenerationService).generateQaDocumentation(any(), eq(7L), anyInt(), anyInt(), anyMap(), context.capture());
        assertThat(context.getValue().deltaDiff()).contains("+source").doesNotContain("checkout.js.map");
        assertThat(context.getValue().enrichmentData()).isSameAs(enriched);
        verify(enrichmentService).fetchFileContentsOnly(any(), eq(List.of("src/A.java")));
        verify(enrichmentService).enrichContents(contents, List.of("src/A.java"));
        verify(vcs, never()).getFileContent(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void samePrRerunKeepsTheLatestTaskAccumulationFromOtherPrs() throws IOException {
        setupHappyPath();
        var state = new QaDocState(project, TASK_ID);
        state.recordGeneration("pr-a-old", null, 7L);
        state.recordGeneration("pr-b-new", null, 8L);
        when(qaDocStateRepository.findByProjectIdAndTaskId(PROJECT_ID, TASK_ID)).thenReturn(Optional.of(state));
        var own = new QaDocDocument(project, 7L);
        own.replaceContent(TASK_ID, null, "pr-a-old", "PR A only");
        when(qaDocDocumentService.findLatestDocument(PROJECT_ID, 7L)).thenReturn(Optional.of(own));
        var accumulated = new QaDocDocument(project, 8L);
        accumulated.replaceContent(TASK_ID, null, "pr-b-new", "PR A and PR B coverage");
        lenient().when(qaDocDocumentService.findLatestDocumentForTask(PROJECT_ID, TASK_ID, null))
                .thenReturn(Optional.of(accumulated));

        assertThat(processor.process(createPayload("feature/PROJ-123"), project, eventConsumer, Map.of()).success()).isTrue();
        ArgumentCaptor<QaDocGenerationContext> context = ArgumentCaptor.forClass(QaDocGenerationContext.class);
        verify(qaDocGenerationService).generateQaDocumentation(any(), eq(7L), anyInt(), anyInt(), anyMap(), context.capture());
        assertThat(context.getValue().previousDocumentation()).isEqualTo("PR A and PR B coverage");
    }

    @Test
    void olderReviewCannotRegenerateOrPublishOverANewerPrDocument() throws IOException {
        setupHappyPath();
        var older = createAnalysisWithIssues(0, "src/A.java");
        ReflectionTestUtils.setField(older, "id", 100L);
        when(codeAnalysisService.getAnalysisForReview(PROJECT_ID, 7L, "abc123", null)).thenReturn(Optional.of(older));
        var newer = new QaDocDocument(project, 7L);
        newer.replaceContent(TASK_ID, 101L, "newer-head", GENERATED_QA_DOC);
        when(qaDocDocumentService.findLatestDocument(PROJECT_ID, 7L)).thenReturn(Optional.of(newer));
        assertThat(processor.process(createPayload("feature/PROJ-123"), project, eventConsumer, Map.of()).status()).isEqualTo("ignored");
        verifyNoInteractions(qaDocGenerationService);
        verify(taskManagementClient, never()).postComment(anyString(), anyString());
    }

    @Test
    void failedStateCommitRemainsAnExplicitFailureAfterDocumentAndHandoff() throws IOException {
        setupHappyPath();
        when(qaDocStateRepository.save(any())).thenThrow(new IllegalStateException("state database write unavailable"));
        var result = processor.process(createPayload("feature/PROJ-123"), project, eventConsumer, Map.of());
        assertThat(result.success()).isFalse();
        verify(qaDocDocumentService).upsertLatestDocument(any(), eq(7L), eq(TASK_ID), any(), eq("abc123"), eq(GENERATED_QA_DOC));
        verify(taskManagementClient).postComment(eq(TASK_ID), anyString());
    }

    @Test
    void lostOperationLeasePreservesStoredDocumentationAndSkipsExternalPublication() throws IOException {
        setupHappyPath();
        doThrow(new IllegalStateException("QA operation lease lost")).when(operation).assertOwnership();
        assertThat(processor.process(createPayload("feature/PROJ-123"), project, eventConsumer, Map.of()).success()).isFalse();
        verify(qaDocDocumentService, never()).upsertLatestDocument(any(), any(), any(), any(), any(), any());
        verify(taskManagementClient, never()).postComment(anyString(), anyString());
        verify(operation).close();
        var order = inOrder(operationService, qaDocStateRepository);
        order.verify(operationService).open(eq(project), eq(7L), eq(TASK_ID), any());
        order.verify(qaDocStateRepository).findByProjectIdAndTaskId(PROJECT_ID, TASK_ID);
    }

    @Test void handoffRetryRegeneratesWhenAnotherPrHasNewerPendingTaskCoverage() throws IOException {
        setupHappyPath();
        var own=new QaDocDocument(project,7L); own.replaceContent(TASK_ID,null,"abc123",GENERATED_QA_DOC);
        ReflectionTestUtils.setField(own,"id",7L);
        var latest=new QaDocDocument(project,8L); latest.replaceContent(TASK_ID,null,"b-head","PR A and PR B pending coverage");
        ReflectionTestUtils.setField(latest,"id",8L);
        when(qaDocDocumentService.findLatestDocument(PROJECT_ID,7L)).thenReturn(Optional.of(own));
        when(qaDocDocumentService.findLatestDocumentForTask(PROJECT_ID,TASK_ID,null)).thenReturn(Optional.of(latest));
        assertThat(processor.process(createPayload("feature/PROJ-123"),project,eventConsumer,Map.of()).success()).isTrue();
        var context=ArgumentCaptor.forClass(QaDocGenerationContext.class);
        verify(qaDocGenerationService).generateQaDocumentation(any(),eq(7L),anyInt(),anyInt(),anyMap(),context.capture());
        assertThat(context.getValue().previousDocumentation()).isEqualTo("PR A and PR B pending coverage");
    }

    @Test void handoffRetryCannotReuseAnotherReviewAtTheSameHead() throws IOException {
        setupHappyPath();
        var analysis=createAnalysisWithIssues(0,"src/A.java"); ReflectionTestUtils.setField(analysis,"id",101L);
        when(codeAnalysisService.getAnalysisForReview(PROJECT_ID,7L,"abc123",null)).thenReturn(Optional.of(analysis));
        var own=new QaDocDocument(project,7L); own.replaceContent(TASK_ID,100L,"abc123",GENERATED_QA_DOC);
        when(qaDocDocumentService.findLatestDocument(PROJECT_ID,7L)).thenReturn(Optional.of(own));
        assertThat(processor.process(createPayload("feature/PROJ-123"),project,eventConsumer,Map.of()).success()).isTrue();
        verify(qaDocGenerationService).generateQaDocumentation(any(),eq(7L),anyInt(),anyInt(),anyMap(),any());
    }

    @Test void unavailableHistoryRetainsStoredCoverageAndMakesTheQaJobRetryable() throws IOException {
        setupHappyPath();
        when(qaDocDocumentService.findLatestDocumentForTask(PROJECT_ID,TASK_ID,null)).thenThrow(new IllegalStateException("history unavailable"));
        assertThat(processor.process(createPayload("feature/PROJ-123"),project,eventConsumer,Map.of()).success()).isFalse();
        verifyNoInteractions(qaDocGenerationService);
        verify(qaDocDocumentService,never()).upsertLatestDocument(any(),any(),any(),any(),any(),any());
        verify(taskManagementClient,never()).postComment(anyString(),anyString());
    }

    @Test void taskConnectionReadIsScopedToTheProjectsWorkspace() throws IOException {
        configureProject(enabledConfig());
        var workspace=new org.rostilos.codecrow.core.model.workspace.Workspace();
        ReflectionTestUtils.setField(workspace,"id",9L); project.setWorkspace(workspace);
        when(connectionRepository.findByIdAndWorkspaceId(CONNECTION_ID,9L)).thenReturn(Optional.empty());
        assertThat(processor.process(createPayload("feature/PROJ-123"),project,eventConsumer,Map.of()).success()).isFalse();
        verify(connectionRepository).findByIdAndWorkspaceId(CONNECTION_ID,9L);
        verifyNoInteractions(qaDocGenerationService);
    }

    private QaAutoDocConfig enabledConfig() {
        return new QaAutoDocConfig(
                true, QaAutoDocConfig.TemplateMode.BASE, null, null, null
        );
    }

    private QaAutoDocConfig enabledConfigWithVisibility() {
        return new QaAutoDocConfig(
                true, QaAutoDocConfig.TemplateMode.BASE, null, null,
                new QaAutoDocConfig.CommentVisibilityConfig(
                        "group", "group-id-1", "qa-team", "QA Team")
        );
    }

    private void configureProject(QaAutoDocConfig qaConfig) {
        configureProject(qaConfig, qaConfig.enabled() ? defaultTaskConfig() : null);
    }

    private void configureProject(QaAutoDocConfig qaConfig, TaskManagementConfig taskConfig) {
        ProjectConfig config = new ProjectConfig();
        config.setQaAutoDoc(qaConfig);
        config.setTaskManagement(taskConfig);
        ReflectionTestUtils.setField(project, "configuration", config);
    }

    private TaskManagementConfig defaultTaskConfig() {
        return new TaskManagementConfig(
                CONNECTION_ID,
                TaskManagementConfig.DEFAULT_TASK_ID_PATTERN,
                TaskManagementConfig.TaskIdSource.BRANCH_NAME
        );
    }

    private WebhookPayload createPayload(String sourceBranch) {
        return new WebhookPayload(
                EVcsProvider.GITHUB, "issue_comment", "repo-id", "my-repo", "my-org",
                PR_ID, sourceBranch, "main", "abc123", null
        );
    }

    private WebhookPayload createPayloadWithRawPr(String prTitle) {
        ObjectNode root = mapper.createObjectNode();
        ObjectNode pr = root.putObject("pull_request");
        pr.put("title", prTitle);
        pr.put("body", "Description of the PR");

        return new WebhookPayload(
                EVcsProvider.GITHUB, "issue_comment", "repo-id", "my-repo", "my-org",
                PR_ID, "feature/PROJ-999", "main", "abc123", root
        );
    }

    private TaskManagementConnection createConnection() {
        TaskManagementConnection conn = new TaskManagementConnection();
        ReflectionTestUtils.setField(conn, "id", CONNECTION_ID);
        conn.setProviderType(ETaskManagementProvider.JIRA_CLOUD);
        conn.setBaseUrl("https://test.atlassian.net");
        conn.setCredentials(Map.of("email", "user@test.com", "apiToken", "token123"));
        return conn;
    }

    private TaskDetails sampleTaskDetails() {
        return new TaskDetails(
                TASK_ID, "Implement feature X", "Full description",
                "In Progress", "dev@test.com", "pm@test.com",
                "High", "Story", OffsetDateTime.now(), OffsetDateTime.now(),
                "https://test.atlassian.net/browse/PROJ-123"
        );
    }

    private CodeAnalysis createAnalysisWithIssues(int totalIssues, String... filePaths) {
        CodeAnalysis analysis = new CodeAnalysis();
        ReflectionTestUtils.setField(analysis, "totalIssues", totalIssues);
        List<CodeAnalysisIssue> issues = new ArrayList<>();
        for (String path : filePaths) {
            CodeAnalysisIssue issue = new CodeAnalysisIssue();
            ReflectionTestUtils.setField(issue, "filePath", path);
            issues.add(issue);
        }
        ReflectionTestUtils.setField(analysis, "issues", issues);
        return analysis;
    }

    private void setupHappyPath() throws IOException {
        configureProject(enabledConfig());

        TaskManagementConnection conn = createConnection();
        when(connectionRepository.findByIdAndWorkspaceId(CONNECTION_ID, 9L)).thenReturn(Optional.of(conn));
        when(clientFactory.createClient(
                eq(ETaskManagementPlatform.JIRA_CLOUD), anyString(), anyString(), anyString()
        )).thenReturn(taskManagementClient);

        TaskDetails td = sampleTaskDetails();
        when(taskManagementClient.getTaskDetails(TASK_ID)).thenReturn(td);
        lenient().when(taskManagementClient.findCommentByMarker(eq(TASK_ID), anyString()))
                .thenReturn(Optional.empty());
        lenient().when(taskManagementClient.postComment(eq(TASK_ID), anyString()))
                .thenReturn(new TaskComment("c-1", "bot", "doc", OffsetDateTime.now(), null));

        CodeAnalysis analysis = createAnalysisWithIssues(5, "src/A.java", "src/B.java", "src/A.java");
        when(codeAnalysisService.getAnalysisForReview(PROJECT_ID, 7L, "abc123", null))
                .thenReturn(Optional.of(analysis));

        lenient().when(qaDocGenerationService.generateQaDocumentation(
                any(Project.class), anyLong(), anyInt(), anyInt(),
                anyMap(), any(QaDocGenerationContext.class)
        )).thenReturn(GENERATED_QA_DOC);
    }

    // ════════════════════════════════════════════════════════════════
    // Tests
    // ════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("process() — configuration validation")
    class ConfigValidation {

        @Test
        @DisplayName("should return error when project has no config")
        void shouldReturnErrorWhenNoConfig() {
            ReflectionTestUtils.setField(project, "configuration", null);
            WebhookPayload payload = createPayload("feature/PROJ-123");

            WebhookResult result = processor.process(payload, project, eventConsumer, Map.of());

            assertThat(result.success()).isFalse();
            assertThat(result.message()).contains("not enabled");
        }

        @Test
        @DisplayName("should return error when QA auto-doc is disabled")
        void shouldReturnErrorWhenDisabled() {
            configureProject(new QaAutoDocConfig()); // defaults: disabled
            WebhookPayload payload = createPayload("feature/PROJ-123");

            WebhookResult result = processor.process(payload, project, eventConsumer, Map.of());

            assertThat(result.success()).isFalse();
            assertThat(result.message()).contains("not enabled");
        }

        @Test
        @DisplayName("should return error when project task management is not bound")
        void shouldReturnErrorWhenNotFullyConfigured() {
            configureProject(enabledConfig(), null);
            WebhookPayload payload = createPayload("feature/PROJ-123");

            WebhookResult result = processor.process(payload, project, eventConsumer, Map.of());

            assertThat(result.success()).isFalse();
            assertThat(result.message()).contains("bind a task management connection");
        }
    }

    @Nested
    @DisplayName("process() — connection resolution")
    class ConnectionResolution {

        @Test
        @DisplayName("should return error when connection not found")
        void shouldReturnErrorWhenConnectionNotFound() {
            configureProject(enabledConfig());
            when(connectionRepository.findByIdAndWorkspaceId(CONNECTION_ID, 9L)).thenReturn(Optional.empty());
            WebhookPayload payload = createPayload("feature/PROJ-123");

            WebhookResult result = processor.process(payload, project, eventConsumer, Map.of());

            assertThat(result.success()).isFalse();
            assertThat(result.message()).contains("connection not found");
        }
    }

    @Nested
    @DisplayName("process() — task ID extraction")
    class TaskIdExtraction {

        @BeforeEach
        void setUpConnection() {
            configureProject(enabledConfig());
            TaskManagementConnection conn = createConnection();
            when(connectionRepository.findByIdAndWorkspaceId(CONNECTION_ID, 9L)).thenReturn(Optional.of(conn));
            lenient().when(clientFactory.createClient(any(), anyString(), anyString(), anyString()))
                    .thenReturn(taskManagementClient);
        }

        @Test
        @DisplayName("should use explicit task ID from additionalData")
        void shouldUseExplicitTaskId() throws IOException {
            when(taskManagementClient.getTaskDetails("EXPLICIT-999")).thenReturn(sampleTaskDetails());
            when(taskManagementClient.findCommentByMarker(eq("EXPLICIT-999"), anyString()))
                    .thenReturn(Optional.empty());
            when(taskManagementClient.postComment(eq("EXPLICIT-999"), anyString()))
                    .thenReturn(new TaskComment("c-1", "bot", "doc", OffsetDateTime.now(), null));
            when(qaDocGenerationService.generateQaDocumentation(
                    any(), anyLong(), anyInt(), anyInt(), anyMap(), any(QaDocGenerationContext.class)
            )).thenReturn("doc content");

            WebhookPayload payload = createPayload("feature/OTHER-456");

            WebhookResult result = processor.process(
                    payload, project, eventConsumer, Map.of("taskId", "EXPLICIT-999"));

            assertThat(result.success()).isTrue();
            verify(taskManagementClient).getTaskDetails("EXPLICIT-999");
        }

        @Test
        @DisplayName("should extract task ID from branch name by default")
        void shouldExtractFromBranchName() throws IOException {
            when(taskManagementClient.getTaskDetails("PROJ-123")).thenReturn(sampleTaskDetails());
            when(taskManagementClient.findCommentByMarker(eq("PROJ-123"), anyString()))
                    .thenReturn(Optional.empty());
            when(taskManagementClient.postComment(eq("PROJ-123"), anyString()))
                    .thenReturn(new TaskComment("c-1", "bot", "doc", OffsetDateTime.now(), null));
            when(qaDocGenerationService.generateQaDocumentation(
                    any(), anyLong(), anyInt(), anyInt(), anyMap(), any(QaDocGenerationContext.class)
            )).thenReturn("doc content");

            WebhookPayload payload = createPayload("feature/PROJ-123-add-login");

            WebhookResult result = processor.process(payload, project, eventConsumer, Map.of());

            assertThat(result.success()).isTrue();
            verify(taskManagementClient).getTaskDetails("PROJ-123");
        }

        @Test
        @DisplayName("should extract task ID from PR title when configured")
        void shouldExtractFromPrTitle() throws IOException {
            configureProject(
                    enabledConfig(),
                    new TaskManagementConfig(
                            CONNECTION_ID,
                            TaskManagementConfig.DEFAULT_TASK_ID_PATTERN,
                            TaskManagementConfig.TaskIdSource.PR_TITLE
                    )
            );

            when(taskManagementClient.getTaskDetails("FEAT-42")).thenReturn(sampleTaskDetails());
            when(taskManagementClient.findCommentByMarker(eq("FEAT-42"), anyString()))
                    .thenReturn(Optional.empty());
            when(taskManagementClient.postComment(eq("FEAT-42"), anyString()))
                    .thenReturn(new TaskComment("c-1", "bot", "doc", OffsetDateTime.now(), null));
            when(qaDocGenerationService.generateQaDocumentation(
                    any(), anyLong(), anyInt(), anyInt(), anyMap(), any(QaDocGenerationContext.class)
            )).thenReturn("doc content");

            ObjectNode root = mapper.createObjectNode();
            ObjectNode pr = root.putObject("pullrequest"); // Bitbucket format
            pr.put("title", "FEAT-42: Add login feature");

            WebhookPayload payload = new WebhookPayload(
                    EVcsProvider.BITBUCKET_CLOUD, "pullrequest:comment_created",
                    "repo-id", "my-repo", "my-org",
                    PR_ID, "feature/other", "main", "abc123", root
            );

            WebhookResult result = processor.process(payload, project, eventConsumer, Map.of());

            assertThat(result.success()).isTrue();
            verify(taskManagementClient).getTaskDetails("FEAT-42");
        }

        @Test
        @DisplayName("should extract task ID from GitHub PR title when configured")
        void shouldExtractFromGitHubPrTitle() throws IOException {
            configureProject(
                    enabledConfig(),
                    new TaskManagementConfig(
                            CONNECTION_ID,
                            TaskManagementConfig.DEFAULT_TASK_ID_PATTERN,
                            TaskManagementConfig.TaskIdSource.PR_TITLE
                    )
            );

            when(taskManagementClient.getTaskDetails("GH-77")).thenReturn(sampleTaskDetails());
            when(taskManagementClient.findCommentByMarker(eq("GH-77"), anyString()))
                    .thenReturn(Optional.empty());
            when(taskManagementClient.postComment(eq("GH-77"), anyString()))
                    .thenReturn(new TaskComment("c-1", "bot", "doc", OffsetDateTime.now(), null));
            when(qaDocGenerationService.generateQaDocumentation(
                    any(), anyLong(), anyInt(), anyInt(), anyMap(), any(QaDocGenerationContext.class)
            )).thenReturn("doc content");

            ObjectNode root = mapper.createObjectNode();
            ObjectNode pr = root.putObject("pull_request"); // GitHub format
            pr.put("title", "GH-77: Implement OAuth flow");
            pr.put("body", "Adds OAuth2 support");

            WebhookPayload payload = new WebhookPayload(
                    EVcsProvider.GITHUB, "issue_comment",
                    "repo-id", "my-repo", "my-org",
                    PR_ID, "feature/other", "main", "abc123", root
            );

            WebhookResult result = processor.process(payload, project, eventConsumer, Map.of());

            assertThat(result.success()).isTrue();
            verify(taskManagementClient).getTaskDetails("GH-77");
        }

        @Test
        @DisplayName("should extract task ID from GitHub PR description when configured")
        void shouldExtractFromGitHubPrDescription() throws IOException {
            configureProject(
                    enabledConfig(),
                    new TaskManagementConfig(
                            CONNECTION_ID,
                            TaskManagementConfig.DEFAULT_TASK_ID_PATTERN,
                            TaskManagementConfig.TaskIdSource.PR_DESCRIPTION
                    )
            );

            when(taskManagementClient.getTaskDetails("BACK-55")).thenReturn(sampleTaskDetails());
            when(taskManagementClient.findCommentByMarker(eq("BACK-55"), anyString()))
                    .thenReturn(Optional.empty());
            when(taskManagementClient.postComment(eq("BACK-55"), anyString()))
                    .thenReturn(new TaskComment("c-1", "bot", "doc", OffsetDateTime.now(), null));
            when(qaDocGenerationService.generateQaDocumentation(
                    any(), anyLong(), anyInt(), anyInt(), anyMap(), any(QaDocGenerationContext.class)
            )).thenReturn("doc content");

            ObjectNode root = mapper.createObjectNode();
            ObjectNode pr = root.putObject("pull_request"); // GitHub format
            pr.put("title", "Some PR title");
            pr.put("body", "Resolves BACK-55 by adding caching layer");

            WebhookPayload payload = new WebhookPayload(
                    EVcsProvider.GITHUB, "issue_comment",
                    "repo-id", "my-repo", "my-org",
                    PR_ID, "feature/other", "main", "abc123", root
            );

            WebhookResult result = processor.process(payload, project, eventConsumer, Map.of());

            assertThat(result.success()).isTrue();
            verify(taskManagementClient).getTaskDetails("BACK-55");
        }

        @Test
        @DisplayName("should skip QA when task ID cannot be extracted")
        void shouldSkipWhenNoTaskId() {
            WebhookPayload payload = createPayload("feature/no-ticket-here");

            WebhookResult result = processor.process(payload, project, eventConsumer, Map.of());

            assertThat(result.status()).isEqualTo("ignored");
            assertThat(result.message()).contains("Could not extract a task ID");
            verifyNoInteractions(clientFactory, taskManagementClient, operationService, qaDocGenerationService);
        }

        @Test
        @DisplayName("should skip QA when branch is null")
        void shouldSkipWhenBranchNull() {
            WebhookPayload payload = new WebhookPayload(
                    EVcsProvider.GITHUB, "issue_comment", "repo-id", "my-repo", "my-org",
                    PR_ID, null, "main", "abc123", null
            );

            WebhookResult result = processor.process(payload, project, eventConsumer, Map.of());

            assertThat(result.status()).isEqualTo("ignored");
            assertThat(result.message()).contains("Could not extract a task ID");
            verifyNoInteractions(clientFactory, taskManagementClient, operationService, qaDocGenerationService);
        }
    }

    @Nested
    @DisplayName("process() — happy path")
    class HappyPath {

        @Test
        @DisplayName("should generate doc and post new comment")
        void shouldGenerateAndPostNewComment() throws IOException {
            setupHappyPath();
            WebhookPayload payload = createPayload("feature/PROJ-123-add-login");

            WebhookResult result = processor.process(payload, project, eventConsumer, Map.of());

            assertThat(result.success()).isTrue();
            assertThat(result.message()).contains("posted");
            assertThat(result.data()).containsEntry("taskId", TASK_ID);
            assertThat(result.data()).containsEntry("action", "posted");
            assertThat(result.data()).containsEntry("documentationNeeded", true);

            String content = (String) result.data().get("content");
            assertThat(content).contains("QA Documentation");
            assertThat(content).contains(TASK_ID);

            // Verify generation was called with correct analysis metrics
            verify(qaDocGenerationService).generateQaDocumentation(
                    eq(project), eq(7L), eq(5), eq(2),
                    anyMap(), any(QaDocGenerationContext.class)
            );

            // Every section remains in Jira except the broad test-case body.
            ArgumentCaptor<String> commentCaptor = ArgumentCaptor.forClass(String.class);
            verify(taskManagementClient).postComment(eq(TASK_ID), commentCaptor.capture());
            assertThat(commentCaptor.getValue())
                    .contains(
                            "codecrow-qa-autodoc",
                            "### 1. Change Summary",
                            "Login validation changed",
                            "### 2. Scope",
                            "### 3. Test Scenarios",
                            "/share#token=ccs_",
                            "### 4. Edge Cases",
                            "Verify an empty password")
                    .doesNotContain("Reject an invalid password")
                    .doesNotContain("Test steps here");
            verify(taskManagementClient, never()).updateComment(anyString(), anyString(), anyString());
            verify(qaDocDocumentService).upsertLatestDocument(
                    eq(project), eq(7L), eq(TASK_ID), isNull(), eq("abc123"),
                    eq(GENERATED_QA_DOC)
            );
        }

        @Test
        @DisplayName("should post new comment with configured Jira group visibility")
        void shouldPostNewCommentWithConfiguredVisibility() throws IOException {
            setupHappyPath();
            configureProject(enabledConfigWithVisibility());
            WebhookPayload payload = createPayload("feature/PROJ-123-add-login");

            WebhookResult result = processor.process(payload, project, eventConsumer, Map.of());

            assertThat(result.success()).isTrue();

            ArgumentCaptor<TaskCommentVisibility> visibilityCaptor =
                    ArgumentCaptor.forClass(TaskCommentVisibility.class);
            verify(taskManagementClient).postComment(
                    eq(TASK_ID),
                    contains("codecrow-qa-autodoc"),
                    visibilityCaptor.capture()
            );

            TaskCommentVisibility visibility = visibilityCaptor.getValue();
            assertThat(visibility.type()).isEqualTo("group");
            assertThat(visibility.identifier()).isEqualTo("group-id-1");
            assertThat(visibility.value()).isEqualTo("qa-team");
        }

        @Test
        @DisplayName("should update existing comment when marker found")
        void shouldUpdateExistingComment() throws IOException {
            setupHappyPath();
            // Override: existing comment found
            TaskComment existing = new TaskComment("c-existing", "bot", "old doc",
                    OffsetDateTime.now().minusHours(1), null);
            when(taskManagementClient.findCommentByMarker(eq(TASK_ID), anyString()))
                    .thenReturn(Optional.of(existing));
            when(taskManagementClient.updateComment(eq(TASK_ID), eq("c-existing"), anyString()))
                    .thenReturn(existing);

            WebhookPayload payload = createPayload("feature/PROJ-123-add-login");

            WebhookResult result = processor.process(payload, project, eventConsumer, Map.of());

            assertThat(result.success()).isTrue();
            assertThat(result.data()).containsEntry("action", "updated");
            verify(taskManagementClient).updateComment(eq(TASK_ID), eq("c-existing"), contains("codecrow-qa-autodoc"));
            verify(taskManagementClient, never()).postComment(anyString(), anyString());
        }

        @Test
        @DisplayName("should reuse a current document when only the Jira handoff is pending")
        void shouldRetryPendingHandoffWithoutRegenerating() throws IOException {
            setupHappyPath();
            QaDocDocument pendingDocument = new QaDocDocument(project, 7L);
            ReflectionTestUtils.setField(pendingDocument, "id", 702L);
            pendingDocument.setCommitHash("abc123");
            pendingDocument.setTaskId(TASK_ID);
            pendingDocument.setMarkdownContent(GENERATED_QA_DOC);
            pendingDocument.setGeneratedAt(OffsetDateTime.now());
            QaDocState state = new QaDocState(project, TASK_ID);
            state.recordGeneration("previous-commit", null, 7L);
            state.setLastGeneratedAt(OffsetDateTime.now().minusMinutes(5));
            when(qaDocStateRepository.findByProjectIdAndTaskId(PROJECT_ID, TASK_ID))
                    .thenReturn(Optional.of(state));
            when(qaDocDocumentService.findLatestDocument(PROJECT_ID, 7L))
                    .thenReturn(Optional.of(pendingDocument));

            WebhookResult result = processor.process(
                    createPayload("feature/PROJ-123-add-login"), project, eventConsumer, Map.of());

            assertThat(result.success()).isTrue();
            verify(qaDocGenerationService, never()).generateQaDocumentation(
                    any(), anyLong(), anyInt(), anyInt(), anyMap(), any());
            verify(qaDocDocumentService, never()).upsertLatestDocument(
                    any(), anyLong(), anyString(), any(), any(), anyString());
            verify(qaDocPublicPreviewService).createPreviewUrl(pendingDocument);
            verify(taskManagementClient).postComment(eq(TASK_ID), contains("codecrow-qa-autodoc"));
            verify(qaDocStateRepository).save(state);
        }

        @Test
        @DisplayName("should regenerate when the pending document belongs to another task")
        void shouldNotReusePendingHandoffForAnotherTask() throws IOException {
            setupHappyPath();
            QaDocDocument pendingDocument = new QaDocDocument(project, 7L);
            pendingDocument.setCommitHash("abc123");
            pendingDocument.setTaskId("OTHER-456");
            pendingDocument.setMarkdownContent(GENERATED_QA_DOC);
            pendingDocument.setGeneratedAt(OffsetDateTime.now());
            when(qaDocDocumentService.findLatestDocument(PROJECT_ID, 7L))
                    .thenReturn(Optional.of(pendingDocument));

            WebhookResult result = processor.process(
                    createPayload("feature/PROJ-123-add-login"), project, eventConsumer, Map.of());

            assertThat(result.success()).isTrue();
            verify(qaDocGenerationService).generateQaDocumentation(
                    any(), anyLong(), anyInt(), anyInt(), anyMap(), any());
            verify(qaDocDocumentService).upsertLatestDocument(
                    eq(project), eq(7L), eq(TASK_ID), any(), eq("abc123"), anyString());
        }

        @Test
        @DisplayName("should emit correct status events in order")
        void shouldEmitStatusEventsInOrder() throws IOException {
            setupHappyPath();
            WebhookPayload payload = createPayload("feature/PROJ-123-add-login");

            processor.process(payload, project, eventConsumer, Map.of());

            assertThat(capturedEvents).hasSizeGreaterThanOrEqualTo(4);
            assertThat(capturedEvents.get(0)).containsEntry("state", "resolving_task");
            assertThat(capturedEvents.get(1)).containsEntry("state", "fetching_task");
            assertThat(capturedEvents.get(2)).containsEntry("state", "generating_documentation");
            assertThat(capturedEvents.get(3)).containsEntry("state", "posting_comment");
        }
    }

    @Nested
    @DisplayName("process() — edge cases")
    class EdgeCases {

        @BeforeEach
        void setUpBase() {
            configureProject(enabledConfig());
            TaskManagementConnection conn = createConnection();
            when(connectionRepository.findByIdAndWorkspaceId(CONNECTION_ID, 9L)).thenReturn(Optional.of(conn));
            when(clientFactory.createClient(any(), anyString(), anyString(), anyString()))
                    .thenReturn(taskManagementClient);
        }

        @Test
        @DisplayName("should return error when Jira task returns 404")
        void shouldReturnErrorWhenTaskNotFound() throws IOException {
            when(taskManagementClient.getTaskDetails(TASK_ID))
                    .thenThrow(new TaskManagementException("Not found: get task details for " + TASK_ID, 404, ""));

            WebhookPayload payload = createPayload("feature/PROJ-123");

            WebhookResult result = processor.process(payload, project, eventConsumer, Map.of());

            assertThat(result.success()).isFalse();
            assertThat(result.message()).contains("not found in Jira");
            // Should NOT proceed to generate documentation
            verifyNoInteractions(qaDocGenerationService);
        }

        @Test
        @DisplayName("should return error when Jira auth fails (401/403)")
        void shouldReturnErrorWhenJiraAuthFails() throws IOException {
            when(taskManagementClient.getTaskDetails(TASK_ID))
                    .thenThrow(new TaskManagementException("Authentication failed", 401, ""));

            WebhookPayload payload = createPayload("feature/PROJ-123");

            WebhookResult result = processor.process(payload, project, eventConsumer, Map.of());

            assertThat(result.success()).isFalse();
            assertThat(result.message()).contains("authentication failed");
            verifyNoInteractions(qaDocGenerationService);
        }

        @Test
        @DisplayName("should handle task details fetch failure gracefully")
        void shouldHandleTaskDetailsFetchFailure() throws IOException {
            when(taskManagementClient.getTaskDetails(TASK_ID)).thenThrow(new IOException("Network error"));
            when(qaDocGenerationService.generateQaDocumentation(
                    any(), anyLong(), anyInt(), anyInt(), anyMap(), any(QaDocGenerationContext.class)
            )).thenReturn("doc without task context");
            when(taskManagementClient.findCommentByMarker(eq(TASK_ID), anyString()))
                    .thenReturn(Optional.empty());
            when(taskManagementClient.postComment(eq(TASK_ID), anyString()))
                    .thenReturn(new TaskComment("c-1", "bot", "doc", OffsetDateTime.now(), null));

            WebhookPayload payload = createPayload("feature/PROJ-123");

            WebhookResult result = processor.process(payload, project, eventConsumer, Map.of());

            assertThat(result.success()).isTrue();
            // Should still proceed with null taskDetails
            verify(qaDocGenerationService).generateQaDocumentation(
                    any(), anyLong(), anyInt(), anyInt(), anyMap(), any(QaDocGenerationContext.class)
            );
        }

        @Test
        @DisplayName("should skip command when AI returns no-doc-needed")
        void shouldHandleNullDocumentation() throws IOException {
            when(taskManagementClient.getTaskDetails(TASK_ID)).thenReturn(sampleTaskDetails());
            when(qaDocGenerationService.generateQaDocumentation(
                    any(), anyLong(), anyInt(), anyInt(), anyMap(), any(QaDocGenerationContext.class)
            )).thenReturn(null);

            WebhookPayload payload = createPayload("feature/PROJ-123");

            WebhookResult result = processor.process(payload, project, eventConsumer, Map.of());

            assertThat(result.success()).isTrue();
            assertThat(result.status()).isEqualTo("ignored");
            assertThat(result.message()).contains("no QA documentation is needed");
            verify(taskManagementClient, never()).postComment(anyString(), anyString());
        }

        @Test
        @DisplayName("should skip command when AI returns blank")
        void shouldHandleBlankDocumentation() throws IOException {
            when(taskManagementClient.getTaskDetails(TASK_ID)).thenReturn(sampleTaskDetails());
            when(qaDocGenerationService.generateQaDocumentation(
                    any(), anyLong(), anyInt(), anyInt(), anyMap(), any(QaDocGenerationContext.class)
            )).thenReturn("   ");

            WebhookPayload payload = createPayload("feature/PROJ-123");

            WebhookResult result = processor.process(payload, project, eventConsumer, Map.of());

            assertThat(result.success()).isTrue();
            assertThat(result.status()).isEqualTo("ignored");
            assertThat(result.message()).contains("no QA documentation is needed");
        }

        @Test
        @DisplayName("should handle no PR analysis data gracefully")
        void shouldHandleNoAnalysisData() throws IOException {
            when(codeAnalysisService.getAnalysisForReview(PROJECT_ID, 7L, "abc123", null))
                    .thenReturn(Optional.empty());
            when(taskManagementClient.getTaskDetails(TASK_ID)).thenReturn(sampleTaskDetails());
            when(qaDocGenerationService.generateQaDocumentation(
                    any(), eq(7L), eq(0), eq(0), anyMap(), any(QaDocGenerationContext.class)
            )).thenReturn("doc content");
            when(taskManagementClient.findCommentByMarker(eq(TASK_ID), anyString()))
                    .thenReturn(Optional.empty());
            when(taskManagementClient.postComment(eq(TASK_ID), anyString()))
                    .thenReturn(new TaskComment("c-1", "bot", "doc", OffsetDateTime.now(), null));

            WebhookPayload payload = createPayload("feature/PROJ-123");

            WebhookResult result = processor.process(payload, project, eventConsumer, Map.of());

            assertThat(result.success()).isTrue();
            // Issues and files should default to 0
            verify(qaDocGenerationService).generateQaDocumentation(
                    any(), eq(7L), eq(0), eq(0), anyMap(), any(QaDocGenerationContext.class)
            );
        }

        @Test
        @DisplayName("should handle generation service IOException")
        void shouldHandleGenerationServiceException() throws IOException {
            when(taskManagementClient.getTaskDetails(TASK_ID)).thenReturn(sampleTaskDetails());
            when(qaDocGenerationService.generateQaDocumentation(
                    any(), anyLong(), anyInt(), anyInt(), anyMap(), any(QaDocGenerationContext.class)
            )).thenThrow(new IOException("Inference orchestrator timeout"));

            WebhookPayload payload = createPayload("feature/PROJ-123");

            WebhookResult result = processor.process(payload, project, eventConsumer, Map.of());

            assertThat(result.success()).isFalse();
            assertThat(result.message()).contains("Failed to generate QA documentation");
        }

        @Test
        @DisplayName("should include Jira provider response when posting comment fails")
        void shouldIncludeProviderResponseWhenPostingCommentFails() throws IOException {
            when(taskManagementClient.getTaskDetails(TASK_ID)).thenReturn(sampleTaskDetails());
            when(codeAnalysisService.getAnalysisForReview(PROJECT_ID, 7L, "abc123", null))
                    .thenReturn(Optional.empty());
            when(qaDocGenerationService.generateQaDocumentation(
                    any(), anyLong(), anyInt(), anyInt(), anyMap(), any(QaDocGenerationContext.class)
            )).thenReturn("doc content");
            when(taskManagementClient.findCommentByMarker(eq(TASK_ID), anyString()))
                    .thenReturn(Optional.empty());
            when(taskManagementClient.postComment(eq(TASK_ID), anyString()))
                    .thenThrow(new TaskManagementException(
                            "Failed to post comment on " + TASK_ID + " (HTTP 400)",
                            400,
                            "{\"errorMessages\":[\"Group visibility is invalid\"]}"
                    ));

            WebhookPayload payload = createPayload("feature/PROJ-123");

            WebhookResult result = processor.process(payload, project, eventConsumer, Map.of());

            assertThat(result.success()).isFalse();
            assertThat(result.message()).contains("Jira response");
            assertThat(result.message()).contains("Group visibility is invalid");
        }

        @Test
        @DisplayName("should handle null PR number gracefully")
        void shouldHandleNullPrNumber() throws IOException {
            WebhookPayload payload = new WebhookPayload(
                    EVcsProvider.GITHUB, "issue_comment", "repo-id", "my-repo", "my-org",
                    null, "feature/PROJ-123", "main", "abc123", null
            );

            when(taskManagementClient.getTaskDetails(TASK_ID)).thenReturn(sampleTaskDetails());
            when(qaDocGenerationService.generateQaDocumentation(
                    any(), isNull(), eq(0), eq(0), anyMap(), any(QaDocGenerationContext.class)
            )).thenReturn("doc content");
            when(taskManagementClient.findCommentByMarker(eq(TASK_ID), anyString()))
                    .thenReturn(Optional.empty());
            WebhookResult result = processor.process(payload, project, eventConsumer, Map.of());

            assertThat(result.success()).isFalse();
            assertThat(result.message()).contains("could not be saved");
            // Should not attempt to look up analysis when PR number is null
            verify(codeAnalysisService, never()).getPreviousVersionCodeAnalysis(anyLong(), anyLong());
        }
    }

    @Nested
    @DisplayName("process() — PR metadata building")
    class PrMetadata {

        @BeforeEach
        void setUpBase() {
            configureProject(enabledConfig());
            TaskManagementConnection conn = createConnection();
            when(connectionRepository.findByIdAndWorkspaceId(CONNECTION_ID, 9L)).thenReturn(Optional.of(conn));
            when(clientFactory.createClient(any(), anyString(), anyString(), anyString()))
                    .thenReturn(taskManagementClient);
        }

        @Test
        @DisplayName("should include GitHub PR metadata in generation call")
        void shouldIncludeGitHubPrMetadata() throws IOException {
            ObjectNode root = mapper.createObjectNode();
            ObjectNode pr = root.putObject("pull_request");
            pr.put("title", "PROJ-123: Add feature");
            pr.put("body", "This PR implements feature X");

            WebhookPayload payload = new WebhookPayload(
                    EVcsProvider.GITHUB, "issue_comment", "repo-id", "my-repo", "my-org",
                    PR_ID, "feature/PROJ-123", "main", "abc123", root
            );

            when(taskManagementClient.getTaskDetails(TASK_ID)).thenReturn(sampleTaskDetails());
            when(taskManagementClient.findCommentByMarker(eq(TASK_ID), anyString()))
                    .thenReturn(Optional.empty());
            when(taskManagementClient.postComment(eq(TASK_ID), anyString()))
                    .thenReturn(new TaskComment("c-1", "bot", "doc", OffsetDateTime.now(), null));
            when(qaDocGenerationService.generateQaDocumentation(
                    any(), anyLong(), anyInt(), anyInt(), anyMap(), any(QaDocGenerationContext.class)
            )).thenReturn("doc content");

            processor.process(payload, project, eventConsumer, Map.of());

            @SuppressWarnings("unchecked")
            ArgumentCaptor<Map<String, Object>> metadataCaptor = ArgumentCaptor.forClass(Map.class);
            verify(qaDocGenerationService).generateQaDocumentation(
                    any(), anyLong(), anyInt(), anyInt(), metadataCaptor.capture(), any(QaDocGenerationContext.class)
            );

            Map<String, Object> metadata = metadataCaptor.getValue();
            assertThat(metadata).containsEntry("sourceBranch", "feature/PROJ-123");
            assertThat(metadata).containsEntry("targetBranch", "main");
            assertThat(metadata).containsEntry("commitHash", "abc123");
            assertThat(metadata).containsEntry("prTitle", "PROJ-123: Add feature");
            assertThat(metadata).containsEntry("prDescription", "This PR implements feature X");
        }
    }

    @Nested
    @DisplayName("process() via single-arg overload")
    class SingleArgOverload {

        @Test
        @DisplayName("should delegate to multi-arg overload with empty additionalData")
        void shouldDelegateToMultiArgOverload() {
            configureProject(enabledConfig());
            when(connectionRepository.findByIdAndWorkspaceId(CONNECTION_ID, 9L)).thenReturn(Optional.empty());
            WebhookPayload payload = createPayload("feature/PROJ-123");

            // Call the 3-arg overload (no additionalData)
            WebhookResult result = processor.process(payload, project, eventConsumer);

            // Verification: it delegates internally → hits connection-not-found path
            assertThat(result.success()).isFalse();
            assertThat(result.message()).contains("connection not found");
        }
    }
}
