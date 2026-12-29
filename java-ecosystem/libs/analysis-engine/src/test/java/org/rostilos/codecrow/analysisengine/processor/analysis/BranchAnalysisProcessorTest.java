package org.rostilos.codecrow.analysisengine.processor.analysis;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.rostilos.codecrow.analysisengine.aiclient.AiAnalysisClient;
import org.rostilos.codecrow.commitgraph.dag.CommitRangeContext;
import org.rostilos.codecrow.analysisengine.dto.request.ai.AiAnalysisRequest;
import org.rostilos.codecrow.analysisengine.dto.request.ai.LocalRepositorySnapshot;
import org.rostilos.codecrow.analysisengine.dto.request.processor.BranchProcessRequest;
import org.rostilos.codecrow.analysisengine.exception.AnalysisLockedException;
import org.rostilos.codecrow.analysisengine.exception.DiffTooLargeException;
import org.rostilos.codecrow.analysisengine.processor.VcsRepoInfoImpl;
import org.rostilos.codecrow.analysisengine.service.branch.BranchDiffFetcher;
import org.rostilos.codecrow.analysisengine.service.branch.BranchAnalysisGateService;
import org.rostilos.codecrow.analysisengine.service.branch.BranchFileOperationsService;
import org.rostilos.codecrow.analysisengine.service.branch.BranchFullReconciliationService;
import org.rostilos.codecrow.analysisengine.service.branch.BranchHealthService;
import org.rostilos.codecrow.analysisengine.service.branch.BranchIssueMappingService;
import org.rostilos.codecrow.analysisengine.service.branch.BranchIssueReconciliationService;
import org.rostilos.codecrow.commitgraph.service.BranchCommitService;
import org.rostilos.codecrow.commitgraph.service.AnalyzedCommitService;
import org.rostilos.codecrow.analysisengine.service.AstScopeEnricher;
import org.rostilos.codecrow.analysisengine.service.AnalysisLockService;
import org.rostilos.codecrow.analysisengine.service.BranchArchiveService;
import org.rostilos.codecrow.analysisengine.service.LocalRepositorySnapshotService;
import org.rostilos.codecrow.analysisengine.service.ProjectValidationService;
import org.rostilos.codecrow.analysisengine.service.PullRequestService;
import org.rostilos.codecrow.analysisengine.service.PullRequestStatusSyncService;
import org.rostilos.codecrow.commitgraph.service.CommitCoverageService;
import org.rostilos.codecrow.analysisengine.service.vcs.VcsServiceFactory;
import org.rostilos.codecrow.analysisengine.service.vcs.VcsAiClientService;
import org.rostilos.codecrow.analysisengine.util.DiffParsingUtils;
import org.rostilos.codecrow.analysisengine.util.AnalysisLimitEnforcer;
import org.rostilos.codecrow.analysisengine.util.ProjectVcsInfoRetriever;
import org.rostilos.codecrow.analysisapi.rag.RagOperationsService;
import org.rostilos.codecrow.core.model.branch.Branch;
import org.rostilos.codecrow.core.model.codeanalysis.CodeAnalysis;
import org.rostilos.codecrow.core.model.project.Project;
import org.rostilos.codecrow.core.model.vcs.EVcsProvider;
import org.rostilos.codecrow.core.model.vcs.VcsConnection;
import org.rostilos.codecrow.core.model.vcs.VcsRepoInfo;
import org.rostilos.codecrow.core.persistence.repository.branch.BranchRepository;
import org.rostilos.codecrow.core.service.CodeAnalysisService;
import org.rostilos.codecrow.vcsclient.VcsClient;
import org.rostilos.codecrow.vcsclient.VcsClientProvider;
import org.rostilos.codecrow.vcsclient.model.VcsCommit;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.util.*;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = org.mockito.quality.Strictness.LENIENT)
@DisplayName("BranchAnalysisProcessor")
class BranchAnalysisProcessorTest {

    @Mock
    private ProjectValidationService projectService;

    @Mock
    private BranchRepository branchRepository;

    @Mock
    private VcsClientProvider vcsClientProvider;

    @Mock
    private VcsServiceFactory vcsServiceFactory;

    @Mock
    private AnalysisLockService analysisLockService;

    @Mock
    private AnalysisLockService.LockLease lockLease;

    @Mock
    private BranchAnalysisGateService branchAnalysisGateService;

    @Mock
    private BranchFullReconciliationService branchFullReconciliationService;

    @Mock
    private AnalysisLimitEnforcer analysisLimitEnforcer;

    @Mock
    private BranchFileOperationsService branchFileOperationsService;

    @Mock
    private BranchHealthService branchHealthService;

    @Mock
    private BranchDiffFetcher branchDiffFetcher;

    @Mock
    private BranchCommitService branchCommitService;

    @Mock
    private AnalyzedCommitService analyzedCommitService;

    @Mock
    private BranchIssueMappingService branchIssueMappingService;

    @Mock
    private BranchIssueReconciliationService branchIssueReconciliationService;

    @Mock
    private CommitCoverageService commitCoverageService;

    @Mock
    private CodeAnalysisService codeAnalysisService;

    @Mock
    private AiAnalysisClient aiAnalysisClient;

    @Mock
    private PullRequestService pullRequestService;

    @Mock
    private PullRequestStatusSyncService pullRequestStatusSyncService;

    @Mock
    private AstScopeEnricher astScopeEnricher;

    @Mock
    private LocalRepositorySnapshotService localRepositorySnapshotService;

    @Mock
    private RagOperationsService ragOperationsService;

    @Mock
    private Project project;

    @Mock
    private VcsConnection vcsConnection;

    @Mock
    private VcsClient authorizedClient;

    @Mock
    private Branch branch;

    private BranchAnalysisProcessor processor;

    @BeforeEach
    void setUp() {
        when(analysisLockService.withOwnedLocks(any(), any())).thenAnswer(inv -> ((java.util.function.Supplier<?>) inv.getArgument(1)).get());
        when(branchRepository.findById(anyLong())).thenAnswer(inv -> branchRepository.findByIdWithIssues(inv.getArgument(0)));
        when(branchRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(branchIssueReconciliationService.reanalyzeCandidateIssues(any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any()))
                .thenReturn(new BranchIssueReconciliationService.ReconciliationResult(true, null));
        when(branchFileOperationsService.prepareBranchFiles(anySet(), any(), any(), any())).thenAnswer(inv -> {
            BranchFileOperationsService.BranchFileSnapshot snapshot = inv.getArgument(3);
            return new BranchFileOperationsService.PreparedBranchFiles(snapshot.presentFiles(), snapshot.contents());
        });
        lenient().when(branchIssueReconciliationService.findReconciliationPaths(any(), anySet()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        when(vcsClientProvider.getClient(vcsConnection)).thenReturn(authorizedClient);
        lenient().when(analysisLockService.getLeaseMinutes(any()))
                .thenReturn(30);
        lenient().when(analysisLockService.maintainLockLease(anyString(), anyInt()))
                .thenReturn(lockLease);
        lenient().when(lockLease.confirmOwnership()).thenReturn(true);
        processor = new BranchAnalysisProcessor(
                projectService,
                branchRepository,
                vcsClientProvider,
                vcsServiceFactory,
                analysisLockService,
                branchAnalysisGateService,
                branchFullReconciliationService,
                analysisLimitEnforcer,
                branchFileOperationsService,
                branchIssueMappingService,
                branchIssueReconciliationService,
                branchHealthService,
                branchDiffFetcher,
                branchCommitService,
                analyzedCommitService,
                commitCoverageService,
                codeAnalysisService,
                aiAnalysisClient,
                pullRequestService,
                pullRequestStatusSyncService,
                astScopeEnricher,
                localRepositorySnapshotService,
                ragOperationsService
        );
    }

    private BranchProcessRequest createRequest() {
        BranchProcessRequest request = new BranchProcessRequest();
        request.projectId = 1L;
        request.targetBranchName = "main";
        request.commitHash = "abc123";
        return request;
    }

    @Nested
    @DisplayName("VcsRepoInfoImpl record")
    class VcsRepoInfoImplTests {

        @Test
        @DisplayName("should create VcsRepoInfoImpl with all fields")
        void shouldCreateVcsRepoInfoImplWithAllFields() {
            VcsRepoInfoImpl vcsInfo = new VcsRepoInfoImpl(
                    vcsConnection, "workspace", "repo-slug"
            );

            assertThat(vcsInfo.vcsConnection()).isEqualTo(vcsConnection);
            assertThat(vcsInfo.workspace()).isEqualTo("workspace");
            assertThat(vcsInfo.repoSlug()).isEqualTo("repo-slug");
        }
    }

    @Nested
    @DisplayName("ProjectVcsInfoRetriever.getVcsInfo()")
    class GetVcsInfoTests {

        @Test
        @DisplayName("should return VcsRepoInfoImpl when VCS connection is configured")
        void shouldReturnVcsInfoWhenConfigured() {
            VcsRepoInfo repoInfo = mock(VcsRepoInfo.class);
            when(project.getEffectiveVcsRepoInfo()).thenReturn(repoInfo);
            when(repoInfo.getVcsConnection()).thenReturn(vcsConnection);
            when(repoInfo.getRepoWorkspace()).thenReturn("test-workspace");
            when(repoInfo.getRepoSlug()).thenReturn("test-repo");

            VcsRepoInfoImpl result = ProjectVcsInfoRetriever.getVcsInfo(project);

            assertThat(result.vcsConnection()).isEqualTo(vcsConnection);
            assertThat(result.workspace()).isEqualTo("test-workspace");
            assertThat(result.repoSlug()).isEqualTo("test-repo");
        }

        @Test
        @DisplayName("should throw when no VCS connection configured")
        void shouldThrowWhenNoVcsConnectionConfigured() {
            when(project.getEffectiveVcsRepoInfo()).thenReturn(null);
            when(project.getId()).thenReturn(1L);

            assertThatThrownBy(() -> ProjectVcsInfoRetriever.getVcsInfo(project))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("No VCS connection configured");
        }

        @Test
        @DisplayName("should throw when VcsRepoInfo has null connection")
        void shouldThrowWhenVcsRepoInfoHasNullConnection() {
            VcsRepoInfo repoInfo = mock(VcsRepoInfo.class);
            when(project.getEffectiveVcsRepoInfo()).thenReturn(repoInfo);
            when(repoInfo.getVcsConnection()).thenReturn(null);
            when(project.getId()).thenReturn(1L);

            assertThatThrownBy(() -> ProjectVcsInfoRetriever.getVcsInfo(project))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("No VCS connection configured");
        }
    }

    @Nested
    @DisplayName("DiffParsingUtils.parseFilePathsFromDiff()")
    class ParseFilePathsFromDiffTests {

        @Test
        @DisplayName("should parse file paths from valid diff")
        void shouldParseFilePathsFromValidDiff() {
            String diff = """
                    diff --git a/src/main/java/Test.java b/src/main/java/Test.java
                    index abc123..def456 100644
                    --- a/src/main/java/Test.java
                    +++ b/src/main/java/Test.java
                    @@ -1,5 +1,6 @@
                    +import java.util.List;
                    diff --git a/README.md b/README.md
                    index 111222..333444 100644
                    """;

            Set<String> result = DiffParsingUtils.parseFilePathsFromDiff(diff);

            assertThat(result).containsExactlyInAnyOrder("src/main/java/Test.java", "README.md");
        }

        @Test
        @DisplayName("should return empty set for null diff")
        void shouldReturnEmptySetForNullDiff() {
            Set<String> result = DiffParsingUtils.parseFilePathsFromDiff(null);
            assertThat(result).isEmpty();
        }

        @Test
        @DisplayName("should return empty set for blank diff")
        void shouldReturnEmptySetForBlankDiff() {
            Set<String> result = DiffParsingUtils.parseFilePathsFromDiff("   ");
            assertThat(result).isEmpty();
        }

        @Test
        @DisplayName("should return empty set for diff without git headers")
        void shouldReturnEmptySetForDiffWithoutGitHeaders() {
            String diff = """
                    +++ some content
                    --- other content
                    """;

            Set<String> result = DiffParsingUtils.parseFilePathsFromDiff(diff);
            assertThat(result).isEmpty();
        }

        @Test
        @DisplayName("should handle renamed files")
        void shouldHandleRenamedFiles() {
            String diff = "diff --git a/old-name.java b/new-name.java\n";

            Set<String> result = DiffParsingUtils.parseFilePathsFromDiff(diff);

            // Should use the 'b/' path (destination)
            assertThat(result).containsExactly("new-name.java");
        }
    }

    @Nested
    @DisplayName("process()")
    class ProcessTests {

        @org.junit.jupiter.params.ParameterizedTest
        @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
        void expandsOnlyMatchingBitbucketPushBeforeLockAndDiff(boolean matching) throws IOException {
            BranchProcessRequest request = createRequest();
            request.commitHash = "abcdef123456";
            String tip = (matching ? request.commitHash : "0123456789ab") + "0".repeat(28);
            when(projectService.getProjectWithConnections(1L)).thenReturn(project);
            VcsRepoInfo repo = mock(VcsRepoInfo.class);
            when(project.getEffectiveVcsRepoInfo()).thenReturn(repo);
            when(repo.getVcsConnection()).thenReturn(vcsConnection);
            when(repo.getRepoWorkspace()).thenReturn("ws");
            when(repo.getRepoSlug()).thenReturn("repo");
            when(vcsConnection.getProviderType()).thenReturn(EVcsProvider.BITBUCKET_CLOUD);
            when(authorizedClient.getLatestCommitHash("ws", "repo", "main")).thenReturn(tip);

            assertThatThrownBy(() -> processor.process(request, ignored -> {}))
                    .isInstanceOf(AnalysisLockedException.class);
            verify(analysisLockService).acquireLockWithWait(eq(project), eq("main"), any(),
                    eq(matching ? tip : "abcdef123456"), any(), any());
        }

        @Test
        @DisplayName("should throw AnalysisLockedException when lock cannot be acquired")
        void shouldThrowAnalysisLockedExceptionWhenLockCannotBeAcquired() throws IOException {
            BranchProcessRequest request = createRequest();
            Consumer<Map<String, Object>> consumer = mock(Consumer.class);

            when(projectService.getProjectWithConnections(1L)).thenReturn(project);
            when(project.getId()).thenReturn(1L);
            when(analysisLockService.acquireLockWithWait(any(), anyString(), any(), anyString(), any(), any()))
                    .thenReturn(Optional.empty());

            assertThatThrownBy(() -> processor.process(request, consumer))
                    .isInstanceOf(AnalysisLockedException.class);

            // No consumer or event interactions should occur when lock is not acquired
            verifyNoInteractions(consumer);
        }

        @Test
        @DisplayName("should skip when commit already analyzed")
        void shouldSkipWhenCommitAlreadyAnalyzed() throws IOException {
            BranchProcessRequest request = createRequest();
            request.commitHash = "abc123";
            Consumer<Map<String, Object>> consumer = mock(Consumer.class);

            when(projectService.getProjectWithConnections(1L)).thenReturn(project);
            when(project.getId()).thenReturn(1L);
            when(analysisLockService.acquireLockWithWait(any(), anyString(), any(), anyString(), any(), any()))
                    .thenReturn(Optional.of("lock-key"));

            // Branch exists with same commit hash already successfully analyzed
            Branch existingBranch = new Branch();
            existingBranch.setLastSuccessfulCommitHash("abc123");
            when(branchRepository.findByProjectIdAndBranchName(1L, "main"))
                    .thenReturn(Optional.of(existingBranch));

            // matchCache refreshes snapshots — need branchFileOperationsService stubs
            when(branchFileOperationsService.getBranchFilePaths(1L, "main"))
                    .thenReturn(Collections.emptySet());

            Map<String, Object> result = processor.process(request, consumer);

            assertThat(result).containsEntry("status", "skipped");
            assertThat(result).containsEntry("reason", "commit_already_analyzed");
            verify(analysisLockService).maintainLockLease("lock-key", 30);
            verify(lockLease).close();
            verify(analysisLockService).releaseLock("lock-key");
        }

        @Test
        @DisplayName("cleanup failures cannot override a successful branch outcome")
        void cleanupFailuresCannotOverrideSuccessfulBranchOutcome() throws IOException {
            BranchProcessRequest request = createRequest();
            when(projectService.getProjectWithConnections(1L)).thenReturn(project);
            when(project.getId()).thenReturn(1L);
            when(analysisLockService.acquireLockWithWait(
                    any(), anyString(), any(), anyString(), any(), any()))
                    .thenReturn(Optional.of("lock-key"));
            Branch existingBranch = new Branch();
            existingBranch.setLastSuccessfulCommitHash("abc123");
            when(branchRepository.findByProjectIdAndBranchName(1L, "main"))
                    .thenReturn(Optional.of(existingBranch));
            when(branchFileOperationsService.getBranchFilePaths(1L, "main"))
                    .thenReturn(Collections.emptySet());
            doThrow(new IllegalStateException("lease executor unavailable"))
                    .when(lockLease).close();
            doThrow(new IllegalStateException("lock database unavailable"))
                    .when(analysisLockService).releaseLock("lock-key");

            Map<String, Object> result = processor.process(request, null);

            assertThat(result).containsEntry("status", "skipped");
            assertThat(result).containsEntry("reason", "commit_already_analyzed");
            verify(lockLease).close();
            verify(analysisLockService).releaseLock("lock-key");
        }

        @Test
        @DisplayName("should fence cached snapshot publication when branch lease is lost")
        void shouldFenceCachedSnapshotPublicationWhenLeaseIsLost() throws IOException {
            BranchProcessRequest request = createRequest();

            when(projectService.getProjectWithConnections(1L)).thenReturn(project);
            when(project.getId()).thenReturn(1L);
            when(analysisLockService.acquireLockWithWait(
                    any(), anyString(), any(), anyString(), any(), any()))
                    .thenReturn(Optional.of("lock-key"));
            when(lockLease.confirmOwnership()).thenReturn(true, false);

            Branch existingBranch = new Branch();
            existingBranch.setLastSuccessfulCommitHash("abc123");
            when(branchRepository.findByProjectIdAndBranchName(1L, "main"))
                    .thenReturn(Optional.of(existingBranch));

            VcsRepoInfo repoInfo = mock(VcsRepoInfo.class);
            when(project.getEffectiveVcsRepoInfo()).thenReturn(repoInfo);
            when(repoInfo.getVcsConnection()).thenReturn(vcsConnection);
            when(repoInfo.getRepoWorkspace()).thenReturn("ws");
            when(repoInfo.getRepoSlug()).thenReturn("repo");
            when(branchFileOperationsService.getBranchFilePaths(1L, "main"))
                    .thenReturn(new HashSet<>(Set.of("src/App.java")));
            when(branchFileOperationsService.downloadBranchFileSnapshot(
                    any(), eq("abc123"), anySet()))
                    .thenReturn(archiveSnapshot(Map.of("src/App.java", "content")));

            assertThatThrownBy(() -> processor.process(request, null))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("lost its lock lease");

            verify(branchFileOperationsService, never()).updateFileSnapshotsForBranch(
                    anySet(), any(), any(),
                    isA(BranchFileOperationsService.BranchFileSnapshot.class));
            verify(branchHealthService, never()).handleProcessFailure(any(), any(), anyList(), any());
            verify(lockLease).close();
            verify(analysisLockService).releaseLock("lock-key");
        }

        @Test
        @DisplayName("should mark branch stale on exception and rethrow")
        void shouldMarkBranchStaleOnException() throws IOException {
            BranchProcessRequest request = createRequest();
            Consumer<Map<String, Object>> consumer = mock(Consumer.class);

            when(projectService.getProjectWithConnections(1L)).thenReturn(project);
            when(project.getId()).thenReturn(1L);
            when(analysisLockService.acquireLockWithWait(any(), anyString(), any(), anyString(), any(), any()))
                    .thenReturn(Optional.of("lock-key"));
            when(branchRepository.findByProjectIdAndBranchName(1L, "main"))
                    .thenReturn(Optional.empty())
                    .thenReturn(Optional.empty());
            // getVcsInfo throws because no VCS configured
            when(project.getEffectiveVcsRepoInfo()).thenReturn(null);

            assertThatThrownBy(() -> processor.process(request, consumer))
                    .isInstanceOf(IllegalStateException.class);

            verify(analysisLockService).releaseLock("lock-key");
        }

        @Test
        @DisplayName("should reconcile all PRs completed before the coalesced branch run")
        void shouldCompleteFullHappyPath() throws Exception {
            BranchProcessRequest request = createRequest();
            request.commitHash = "new-commit";
            request.sourcePrNumber = 42L;
            Consumer<Map<String, Object>> consumer = mock(Consumer.class);

            when(projectService.getProjectWithConnections(1L)).thenReturn(project);
            when(project.getId()).thenReturn(1L);
            when(pullRequestStatusSyncService.syncOpenPullRequestStates(project, "main", consumer))
                    .thenReturn(new PullRequestStatusSyncService.SyncResult(
                            2, 0, 2, 0, 0, Set.of(40L, 41L)));
            when(analysisLockService.acquireLockWithWait(any(), anyString(), any(), anyString(), any(), any()))
                    .thenReturn(Optional.of("lock-key"));

            // No existing branch -> first analysis
            when(branchRepository.findByProjectIdAndBranchName(1L, "main"))
                    .thenReturn(Optional.empty())  // first call in process()
                    .thenReturn(Optional.empty())  // branchForVerify
                    .thenReturn(Optional.empty());  // markHealthy lookup

            // VCS info setup
            VcsRepoInfo repoInfo = mock(VcsRepoInfo.class);
            when(project.getEffectiveVcsRepoInfo()).thenReturn(repoInfo);
            when(repoInfo.getVcsConnection()).thenReturn(vcsConnection);
            when(repoInfo.getRepoWorkspace()).thenReturn("ws");
            when(repoInfo.getRepoSlug()).thenReturn("repo");
            when(vcsConnection.getProviderType()).thenReturn(EVcsProvider.BITBUCKET_CLOUD);
            // DAG sync
            when(branchCommitService.resolveCommitRange(any(), any(), any(), any()))
                    .thenReturn(new CommitRangeContext(Collections.emptyList(), null, true));

            // Diff fetcher returns the raw diff
            String rawDiff = "diff --git a/src/App.java b/src/App.java\n+new code\n";
            when(branchDiffFetcher.fetchDiff(any(), any(), any(), any(), any(), any(), any()))
                    .thenReturn(rawDiff);

            // Support services return values
            Map<String, String> archiveContents = Map.of("src/App.java", "file content");
            var archiveSnapshot = archiveSnapshot(archiveContents);
            when(branchFileOperationsService.downloadBranchFileSnapshot(any(), eq("new-commit"), anySet()))
                    .thenReturn(archiveSnapshot);
            when(branchFileOperationsService.updateBranchFiles(anySet(), eq(project), eq("main"), eq(archiveSnapshot)))
                    .thenReturn(Set.of("src/App.java"));

            Branch savedBranch = mock(Branch.class);
            when(savedBranch.getId()).thenReturn(10L);
            when(savedBranch.getBranchName()).thenReturn("main");
            when(branchFileOperationsService.createOrUpdateProjectBranch(eq(project), eq(request), any()))
                    .thenReturn(savedBranch);

            // refreshAndSaveIssueCounts
            when(branchRepository.findByIdWithIssues(10L)).thenReturn(Optional.of(savedBranch));
            when(branchRepository.save(any(Branch.class))).thenReturn(savedBranch);

            // RAG update
            when(ragOperationsService.isRagEnabled(project)).thenReturn(false);

            Map<String, Object> result = processor.process(request, consumer);

            assertThat(result).containsEntry("status", "accepted");
            assertThat(result).containsEntry("cached", false);

            // Verify orchestration calls to support services
            verify(branchFileOperationsService).downloadBranchFileSnapshot(any(), eq("new-commit"), anySet());
            verify(branchFileOperationsService).prepareBranchFiles(anySet(), eq(project), eq(request), eq(archiveSnapshot));
            verify(branchFileOperationsService).createOrUpdateProjectBranch(eq(project), eq(request), any());
            verify(branchDiffFetcher).fetchDiff(
                    any(), any(), any(), any(), any(), isNull(), any());
            var order = org.mockito.Mockito.inOrder(branchIssueReconciliationService, branchIssueMappingService);
            order.verify(branchIssueReconciliationService).reconcileIssueLineNumbers(eq(rawDiff), anySet(), eq(savedBranch));
            order.verify(branchIssueMappingService).mapCodeAnalysisIssuesToBranch(
                    anySet(), anySet(), eq(savedBranch), eq(project), eq(Set.of(40L, 41L, 42L)));
            verify(branchIssueReconciliationService).reanalyzeCandidateIssues(
                    anySet(), anySet(), eq(savedBranch), eq(project), eq(request), eq(consumer),
                    eq(archiveContents), eq(rawDiff), eq(false), any());
            verify(branchIssueReconciliationService, never()).sweepDeterministicResolutions(
                    anySet(), any(), any(), any(), anyMap());
            verify(branchFileOperationsService).persistPreparedFiles(
                    eq(savedBranch), eq(project), eq(request), any());
            verify(branchIssueReconciliationService).verifyIssueLineNumbersWithSnippets(anySet(), eq(project), any());
            verify(analysisLockService).releaseLock("lock-key");
        }

        @Test
        @DisplayName("should use delta diff when last successful commit exists")
        void shouldUseDeltaDiffWhenLastSuccessfulCommitExists() throws Exception {
            BranchProcessRequest request = createRequest();
            request.commitHash = "new-commit";
            Consumer<Map<String, Object>> consumer = mock(Consumer.class);

            when(projectService.getProjectWithConnections(1L)).thenReturn(project);
            when(project.getId()).thenReturn(1L);
            when(analysisLockService.acquireLockWithWait(any(), anyString(), any(), anyString(), any(), any()))
                    .thenReturn(Optional.of("lock-key"));

            // Existing branch with prior successful commit
            Branch existingBranch = new Branch();
            existingBranch.setLastSuccessfulCommitHash("old-commit");
            existingBranch.setBranchName("main");
            try { var f = Branch.class.getDeclaredField("id"); f.setAccessible(true); f.set(existingBranch, 10L); } catch (Exception e) { throw new RuntimeException(e); }
            when(branchRepository.findByProjectIdAndBranchName(1L, "main"))
                    .thenReturn(Optional.of(existingBranch));

            VcsRepoInfo repoInfo = mock(VcsRepoInfo.class);
            when(project.getEffectiveVcsRepoInfo()).thenReturn(repoInfo);
            when(repoInfo.getVcsConnection()).thenReturn(vcsConnection);
            when(repoInfo.getRepoWorkspace()).thenReturn("ws");
            when(repoInfo.getRepoSlug()).thenReturn("repo");
            when(vcsConnection.getProviderType()).thenReturn(EVcsProvider.BITBUCKET_CLOUD);
            // DAG sync
            when(branchCommitService.resolveCommitRange(any(), any(), any(), any()))
                    .thenReturn(new CommitRangeContext(Collections.emptyList(), null, false));

            // Diff fetcher returns delta diff
            String rawDiff = "diff --git a/src/App.java b/src/App.java\n+delta change\n";
            when(branchDiffFetcher.fetchDiff(any(), any(), any(), any(), any(), any(), any()))
                    .thenReturn(rawDiff);

            // Support services
            Map<String, String> archiveContents = Map.of("src/App.java", "content");
            var archiveSnapshot = archiveSnapshot(archiveContents);
            when(branchFileOperationsService.downloadBranchFileSnapshot(any(), eq("new-commit"), anySet()))
                    .thenReturn(archiveSnapshot);
            when(branchFileOperationsService.updateBranchFiles(anySet(), eq(project), eq("main"), eq(archiveSnapshot)))
                    .thenReturn(Set.of("src/App.java"));
            when(branchFileOperationsService.createOrUpdateProjectBranch(eq(project), eq(request), any()))
                    .thenReturn(existingBranch);
            when(branchRepository.findByIdWithIssues(10L)).thenReturn(Optional.of(existingBranch));
            when(branchRepository.save(any(Branch.class))).thenAnswer(inv -> inv.getArgument(0));
            when(ragOperationsService.isRagEnabled(project)).thenReturn(false);

            Map<String, Object> result = processor.process(request, consumer);

            assertThat(result).containsEntry("status", "accepted");
            verify(branchDiffFetcher).fetchDiff(any(), any(), any(), any(), any(), any(), any());
        }

        @Test
        @DisplayName("should skip oversized direct-push review and scope maintenance to files with issues")
        void shouldScopeOversizedDirectPushToFilesWithPreviousIssues() throws Exception {
            BranchProcessRequest request = createRequest();
            request.targetBranchName = "feature-x";
            request.commitHash = "new-commit";
            request.sourcePrNumber = null;
            List<Map<String, Object>> events = new ArrayList<>();

            when(projectService.getProjectWithConnections(1L)).thenReturn(project);
            when(project.getId()).thenReturn(1L);
            when(analysisLockService.acquireLockWithWait(any(), anyString(), any(), anyString(), any(), any()))
                    .thenReturn(Optional.of("lock-key"));

            Branch existingBranch = new Branch();
            existingBranch.setLastSuccessfulCommitHash("old-commit");
            existingBranch.setBranchName("feature-x");
            try {
                var id = Branch.class.getDeclaredField("id");
                id.setAccessible(true);
                id.set(existingBranch, 10L);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            when(branchRepository.findByProjectIdAndBranchName(1L, "feature-x"))
                    .thenReturn(Optional.of(existingBranch));

            VcsRepoInfo repoInfo = mock(VcsRepoInfo.class);
            when(project.getEffectiveVcsRepoInfo()).thenReturn(repoInfo);
            when(repoInfo.getVcsConnection()).thenReturn(vcsConnection);
            when(repoInfo.getRepoWorkspace()).thenReturn("ws");
            when(repoInfo.getRepoSlug()).thenReturn("repo");
            when(vcsConnection.getProviderType()).thenReturn(EVcsProvider.BITBUCKET_CLOUD);
            when(branchCommitService.resolveCommitRange(any(), any(), any(), any()))
                    .thenReturn(new CommitRangeContext(List.of("new-commit"), "old-commit", false));

            String rawDiff = """
                    diff --git a/src/Issue.java b/src/Issue.java
                    --- a/src/Issue.java
                    +++ b/src/Issue.java
                    @@ -1 +1 @@
                    -old issue code
                    +new issue code
                    diff --git a/src/Unrelated.java b/src/Unrelated.java
                    --- a/src/Unrelated.java
                    +++ b/src/Unrelated.java
                    @@ -1 +1 @@
                    -old unrelated code
                    +new unrelated code
                    """;
            when(branchDiffFetcher.fetchDiff(any(), any(), any(), any(), any(), any(), any()))
                    .thenReturn(rawDiff);
            doThrow(new DiffTooLargeException(
                    DiffTooLargeException.LimitType.FILES, 851, 150, 1L, null, null))
                    .when(analysisLimitEnforcer).enforce(project, null, rawDiff);
            when(branchIssueReconciliationService.findChangedFilesWithUnresolvedIssues(
                    eq(existingBranch), anySet()))
                    .thenReturn(Set.of("src/Issue.java"));

            Map<String, String> archiveContents = Map.of("src/Issue.java", "new issue code");
            var archiveSnapshot = archiveSnapshot(archiveContents);
            when(branchFileOperationsService.downloadBranchFileSnapshot(any(), eq("new-commit"), anySet()))
                    .thenReturn(archiveSnapshot);
            when(branchFileOperationsService.updateBranchFiles(
                    anySet(), eq(project), eq("feature-x"), eq(archiveSnapshot)))
                    .thenReturn(Set.of("src/Issue.java"));
            when(branchFileOperationsService.createOrUpdateProjectBranch(eq(project), eq(request), any()))
                    .thenReturn(existingBranch);
            when(branchRepository.findByIdWithIssues(10L)).thenReturn(Optional.of(existingBranch));
            when(branchRepository.save(any(Branch.class))).thenAnswer(inv -> inv.getArgument(0));

            when(ragOperationsService.isRagEnabled(project)).thenReturn(true);
            when(ragOperationsService.isRagIndexReady(project)).thenReturn(true);
            when(ragOperationsService.getBaseBranch(project)).thenReturn("main");
            when(ragOperationsService.shouldHaveBranchIndex(project, "feature-x")).thenReturn(true);
            when(ragOperationsService.isRagPipelineHealthy()).thenReturn(true);
            Map<String, Object> result = processor.process(request, events::add);

            assertThat(result).containsEntry("status", "accepted");
            assertThat(events).anySatisfy(event ->
                    assertThat(event).containsEntry("state", "direct_push_analysis_skipped_limit"));
            verify(aiAnalysisClient, never()).performAnalysis(any(), any());
            verify(commitCoverageService, never()).checkCoverage(any(), any(), anyList());
            verify(branchFileOperationsService).downloadBranchFileSnapshot(
                    any(), eq("new-commit"), eq(Set.of("src/Issue.java")));
            verify(branchIssueReconciliationService).reanalyzeCandidateIssues(
                    eq(Set.of("src/Issue.java")), eq(Set.of("src/Issue.java")),
                    eq(existingBranch), eq(project), eq(request), any(), eq(archiveContents),
                    argThat(diff -> diff.contains("src/Issue.java")
                            && !diff.contains("src/Unrelated.java")), eq(false), any());
            verify(branchIssueReconciliationService, never()).sweepDeterministicResolutions(
                    anySet(), any(), any(), any(), anyMap());
            verify(ragOperationsService).refreshBranchGeneration(
                    eq(project), eq("feature-x"), eq("new-commit"), any());
        }

        @Test
        @DisplayName("should fall back to commit diff when delta and PR diff unavailable")
        void shouldFallBackToCommitDiff() throws Exception {
            BranchProcessRequest request = createRequest();
            request.commitHash = "new-commit";
            request.sourcePrNumber = null;
            Consumer<Map<String, Object>> consumer = mock(Consumer.class);

            when(projectService.getProjectWithConnections(1L)).thenReturn(project);
            when(project.getId()).thenReturn(1L);
            when(analysisLockService.acquireLockWithWait(any(), anyString(), any(), anyString(), any(), any()))
                    .thenReturn(Optional.of("lock-key"));

            when(branchRepository.findByProjectIdAndBranchName(1L, "main"))
                    .thenReturn(Optional.empty());

            VcsRepoInfo repoInfo = mock(VcsRepoInfo.class);
            when(project.getEffectiveVcsRepoInfo()).thenReturn(repoInfo);
            when(repoInfo.getVcsConnection()).thenReturn(vcsConnection);
            when(repoInfo.getRepoWorkspace()).thenReturn("ws");
            when(repoInfo.getRepoSlug()).thenReturn("repo");
            when(vcsConnection.getProviderType()).thenReturn(EVcsProvider.BITBUCKET_CLOUD);
            // DAG sync
            when(branchCommitService.resolveCommitRange(any(), any(), any(), any()))
                    .thenReturn(new CommitRangeContext(Collections.emptyList(), null, false));

            // Diff fetcher returns commit diff
            String rawDiff = "diff --git a/README.md b/README.md\n+updated\n";
            when(branchDiffFetcher.fetchDiff(any(), any(), any(), any(), any(), any(), any()))
                    .thenReturn(rawDiff);

            // Support services
            Map<String, String> archiveContents = Map.of("README.md", "content");
            var archiveSnapshot = archiveSnapshot(archiveContents);
            when(branchFileOperationsService.downloadBranchFileSnapshot(any(), eq("new-commit"), anySet()))
                    .thenReturn(archiveSnapshot);
            when(branchFileOperationsService.updateBranchFiles(anySet(), eq(project), eq("main"), eq(archiveSnapshot)))
                    .thenReturn(Set.of("README.md"));

            Branch savedBranch = mock(Branch.class);
            when(savedBranch.getId()).thenReturn(10L);
            when(savedBranch.getBranchName()).thenReturn("main");
            when(branchFileOperationsService.createOrUpdateProjectBranch(eq(project), eq(request), any()))
                    .thenReturn(savedBranch);
            when(branchRepository.findByIdWithIssues(10L)).thenReturn(Optional.of(savedBranch));
            when(branchRepository.save(any(Branch.class))).thenReturn(savedBranch);
            when(ragOperationsService.isRagEnabled(project)).thenReturn(false);

            Map<String, Object> result = processor.process(request, consumer);

            assertThat(result).containsEntry("status", "accepted");
            verify(branchDiffFetcher).fetchDiff(any(), any(), any(), any(), any(), any(), any());
        }

        @Test
        @DisplayName("should perform RAG update on main branch push")
        void shouldPerformRagUpdateOnMainBranch() throws Exception {
            BranchProcessRequest request = createRequest();
            request.commitHash = "new-commit";
            request.sourcePrNumber = 42L;
            Consumer<Map<String, Object>> consumer = mock(Consumer.class);

            when(projectService.getProjectWithConnections(1L)).thenReturn(project);
            when(project.getId()).thenReturn(1L);
            when(analysisLockService.acquireLockWithWait(any(), anyString(), any(), anyString(), any(), any()))
                    .thenReturn(Optional.of("lock-key"));
            when(branchRepository.findByProjectIdAndBranchName(1L, "main"))
                    .thenReturn(Optional.empty());

            VcsRepoInfo repoInfo = mock(VcsRepoInfo.class);
            when(project.getEffectiveVcsRepoInfo()).thenReturn(repoInfo);
            when(repoInfo.getVcsConnection()).thenReturn(vcsConnection);
            when(repoInfo.getRepoWorkspace()).thenReturn("ws");
            when(repoInfo.getRepoSlug()).thenReturn("repo");
            when(vcsConnection.getProviderType()).thenReturn(EVcsProvider.BITBUCKET_CLOUD);
            // DAG sync
            when(branchCommitService.resolveCommitRange(any(), any(), any(), any()))
                    .thenReturn(new CommitRangeContext(Collections.emptyList(), null, false));

            String rawDiff = "diff --git a/f.java b/f.java\n+x\n";
            when(branchDiffFetcher.fetchDiff(any(), any(), any(), any(), any(), any(), any()))
                    .thenReturn(rawDiff);

            Map<String, String> archiveContents = Map.of("f.java", "content");
            var archiveSnapshot = archiveSnapshot(archiveContents);
            when(branchFileOperationsService.downloadBranchFileSnapshot(any(), eq("new-commit"), anySet()))
                    .thenReturn(archiveSnapshot);
            when(branchFileOperationsService.updateBranchFiles(anySet(), eq(project), eq("main"), eq(archiveSnapshot)))
                    .thenReturn(Set.of("f.java"));

            Branch savedBranch = mock(Branch.class);
            when(savedBranch.getId()).thenReturn(10L);
            when(savedBranch.getBranchName()).thenReturn("main");
            when(branchFileOperationsService.createOrUpdateProjectBranch(eq(project), eq(request), any()))
                    .thenReturn(savedBranch);
            when(branchRepository.findByIdWithIssues(10L)).thenReturn(Optional.of(savedBranch));
            when(branchRepository.save(any(Branch.class))).thenReturn(savedBranch);

            // RAG enabled, index ready, main branch, pipeline healthy
            when(ragOperationsService.isRagEnabled(project)).thenReturn(true);
            when(ragOperationsService.isRagIndexReady(project)).thenReturn(true);
            when(ragOperationsService.getBaseBranch(project)).thenReturn("main");
            when(ragOperationsService.isRagPipelineHealthy()).thenReturn(true);
            when(ragOperationsService.refreshBranchGeneration(
                    eq(project), eq("main"), eq("new-commit"), any()))
                    .thenReturn(true);

            // Final markHealthy
            when(branchRepository.findByProjectIdAndBranchName(1L, "main"))
                    .thenReturn(Optional.empty())
                    .thenReturn(Optional.of(savedBranch));

            processor.process(request, consumer);

            verify(ragOperationsService).refreshBranchGeneration(
                    eq(project), eq("main"), eq("new-commit"), any());
        }

        @Test
        @DisplayName("should not emit repository-index success after a generation failure")
        void shouldNotEmitRagSuccessAfterGenerationFailure() {
            BranchProcessRequest request = createRequest();
            request.commitHash = "failed-commit";
            request.targetBranchName = "main";
            List<Map<String, Object>> events = new ArrayList<>();

            when(project.getId()).thenReturn(1L);
            when(ragOperationsService.isRagEnabled(project)).thenReturn(true);
            when(ragOperationsService.isRagIndexReady(project)).thenReturn(true);
            when(ragOperationsService.isRagPipelineHealthy()).thenReturn(true);
            when(ragOperationsService.getBaseBranch(project)).thenReturn("main");
            when(ragOperationsService.refreshBranchGeneration(
                    eq(project), eq("main"), eq("failed-commit"), any()))
                    .thenReturn(false);

            ReflectionTestUtils.invokeMethod(
                    processor,
                    "performRagGenerationRefresh",
                    request,
                    project,
                    (Consumer<Map<String, Object>>) events::add);

            assertThat(events)
                    .noneSatisfy(event ->
                            assertThat(event).containsEntry("state", "rag_update_complete"));
        }

        @Test
        @DisplayName("should let RAG service report the precise successful outcome")
        void shouldNotSynthesizeRagUpdatedFromBooleanSuccess() {
            BranchProcessRequest request = createRequest();
            request.commitHash = "current-commit";
            request.targetBranchName = "main";
            List<Map<String, Object>> events = new ArrayList<>();

            when(project.getId()).thenReturn(1L);
            when(ragOperationsService.isRagEnabled(project)).thenReturn(true);
            when(ragOperationsService.isRagIndexReady(project)).thenReturn(true);
            when(ragOperationsService.isRagPipelineHealthy()).thenReturn(true);
            when(ragOperationsService.getBaseBranch(project)).thenReturn("main");
            when(ragOperationsService.refreshBranchGeneration(
                    eq(project), eq("main"), eq("current-commit"), any()))
                    .thenReturn(true);

            ReflectionTestUtils.invokeMethod(
                    processor,
                    "performRagGenerationRefresh",
                    request,
                    project,
                    (Consumer<Map<String, Object>>) events::add);

            assertThat(events)
                    .noneSatisfy(event ->
                            assertThat(event).containsEntry("state", "rag_update_complete"));
        }

        @Test
        @DisplayName("should reconcile an empty base-branch diff through the durable RAG operation")
        void shouldDelegateEmptyBaseBranchDiff() {
            BranchProcessRequest request = createRequest();
            request.commitHash = "empty-range-commit";
            request.targetBranchName = "main";

            when(project.getId()).thenReturn(1L);
            when(ragOperationsService.isRagEnabled(project)).thenReturn(true);
            when(ragOperationsService.isRagIndexReady(project)).thenReturn(true);
            when(ragOperationsService.isRagPipelineHealthy()).thenReturn(true);
            when(ragOperationsService.getBaseBranch(project)).thenReturn("main");
            when(ragOperationsService.refreshBranchGeneration(
                    eq(project), eq("main"), eq("empty-range-commit"), any()))
                    .thenReturn(true);

            ReflectionTestUtils.invokeMethod(
                    processor,
                    "performRagGenerationRefresh",
                    request,
                    project,
                    (Consumer<Map<String, Object>>) ignored -> { });

            verify(ragOperationsService).refreshBranchGeneration(
                    eq(project), eq("main"), eq("empty-range-commit"), any());
        }

        @Test
        @DisplayName("should refresh an exact generation for a retained non-main branch")
        void shouldRefreshExactGenerationForNonMainBranch() throws Exception {
            BranchProcessRequest request = createRequest();
            request.targetBranchName = "feature-x";
            request.commitHash = "new-commit";
            request.sourcePrNumber = 42L;
            Consumer<Map<String, Object>> consumer = mock(Consumer.class);

            when(projectService.getProjectWithConnections(1L)).thenReturn(project);
            when(project.getId()).thenReturn(1L);
            when(analysisLockService.acquireLockWithWait(any(), anyString(), any(), anyString(), any(), any()))
                    .thenReturn(Optional.of("lock-key"));
            when(branchRepository.findByProjectIdAndBranchName(1L, "feature-x"))
                    .thenReturn(Optional.empty());

            VcsRepoInfo repoInfo = mock(VcsRepoInfo.class);
            when(project.getEffectiveVcsRepoInfo()).thenReturn(repoInfo);
            when(repoInfo.getVcsConnection()).thenReturn(vcsConnection);
            when(repoInfo.getRepoWorkspace()).thenReturn("ws");
            when(repoInfo.getRepoSlug()).thenReturn("repo");
            when(vcsConnection.getProviderType()).thenReturn(EVcsProvider.BITBUCKET_CLOUD);
            // DAG sync
            when(branchCommitService.resolveCommitRange(any(), any(), any(), any()))
                    .thenReturn(new CommitRangeContext(Collections.emptyList(), null, false));

            String rawDiff = "diff --git a/f.java b/f.java\n+x\n";
            when(branchDiffFetcher.fetchDiff(any(), any(), any(), any(), any(), any(), any()))
                    .thenReturn(rawDiff);

            Map<String, String> archiveContents = Map.of("f.java", "content");
            var archiveSnapshot = archiveSnapshot(archiveContents);
            when(branchFileOperationsService.downloadBranchFileSnapshot(any(), eq("new-commit"), anySet()))
                    .thenReturn(archiveSnapshot);
            when(branchFileOperationsService.updateBranchFiles(anySet(), eq(project), eq("feature-x"), eq(archiveSnapshot)))
                    .thenReturn(Set.of("f.java"));

            Branch savedBranch = mock(Branch.class);
            when(savedBranch.getId()).thenReturn(10L);
            when(savedBranch.getBranchName()).thenReturn("feature-x");
            when(branchFileOperationsService.createOrUpdateProjectBranch(eq(project), eq(request), any()))
                    .thenReturn(savedBranch);
            when(branchRepository.findByIdWithIssues(10L)).thenReturn(Optional.of(savedBranch));
            when(branchRepository.save(any(Branch.class))).thenReturn(savedBranch);

            when(ragOperationsService.isRagEnabled(project)).thenReturn(true);
            when(ragOperationsService.isRagIndexReady(project)).thenReturn(true);
            when(ragOperationsService.getBaseBranch(project)).thenReturn("main");
            when(ragOperationsService.shouldHaveBranchIndex(project, "feature-x")).thenReturn(true);
            when(ragOperationsService.isRagPipelineHealthy()).thenReturn(true);

            when(branchRepository.findByProjectIdAndBranchName(1L, "feature-x"))
                    .thenReturn(Optional.empty())
                    .thenReturn(Optional.of(savedBranch));

            processor.process(request, consumer);

            verify(ragOperationsService).refreshBranchGeneration(
                    eq(project), eq("feature-x"), eq("new-commit"), any());
        }

        @Test
        @DisplayName("should not mutate RAG for an analyzed branch that is not retained")
        void shouldSkipRagForNonRetainedBranch() {
            BranchProcessRequest request = createRequest();
            request.targetBranchName = "release/preview";
            request.commitHash = "release-commit";
            List<Map<String, Object>> events = new ArrayList<>();

            when(project.getId()).thenReturn(1L);
            when(ragOperationsService.isRagEnabled(project)).thenReturn(true);
            when(ragOperationsService.isRagIndexReady(project)).thenReturn(true);
            when(ragOperationsService.getBaseBranch(project)).thenReturn("master");
            when(ragOperationsService.shouldHaveBranchIndex(project, "release/preview")).thenReturn(false);

            ReflectionTestUtils.invokeMethod(
                    processor,
                    "performRagGenerationRefresh",
                    request,
                    project,
                    (Consumer<Map<String, Object>>) events::add);

            verify(ragOperationsService, never()).isRagPipelineHealthy();
            verify(ragOperationsService, never()).refreshBranchGeneration(
                    any(), any(), any(), any());
            assertThat(events).anySatisfy(event ->
                    assertThat(event).containsEntry("state", "rag_skipped"));
        }

        @Test
        @DisplayName("should handle delta diff failure and fall back to PR diff")
        void shouldFallBackToPrDiffWhenDeltaDiffFails() throws Exception {
            BranchProcessRequest request = createRequest();
            request.commitHash = "new-commit";
            request.sourcePrNumber = 42L;
            Consumer<Map<String, Object>> consumer = mock(Consumer.class);

            when(projectService.getProjectWithConnections(1L)).thenReturn(project);
            when(project.getId()).thenReturn(1L);
            when(analysisLockService.acquireLockWithWait(any(), anyString(), any(), anyString(), any(), any()))
                    .thenReturn(Optional.of("lock-key"));

            Branch existingBranch = new Branch();
            existingBranch.setLastSuccessfulCommitHash("old-commit");
            existingBranch.setBranchName("main");
            try { var f = Branch.class.getDeclaredField("id"); f.setAccessible(true); f.set(existingBranch, 10L); } catch (Exception e) { throw new RuntimeException(e); }
            when(branchRepository.findByProjectIdAndBranchName(1L, "main"))
                    .thenReturn(Optional.of(existingBranch));

            VcsRepoInfo repoInfo = mock(VcsRepoInfo.class);
            when(project.getEffectiveVcsRepoInfo()).thenReturn(repoInfo);
            when(repoInfo.getVcsConnection()).thenReturn(vcsConnection);
            when(repoInfo.getRepoWorkspace()).thenReturn("ws");
            when(repoInfo.getRepoSlug()).thenReturn("repo");
            when(vcsConnection.getProviderType()).thenReturn(EVcsProvider.BITBUCKET_CLOUD);
            // DAG sync
            when(branchCommitService.resolveCommitRange(any(), any(), any(), any()))
                    .thenReturn(new CommitRangeContext(Collections.emptyList(), null, false));

            // Diff fetcher returns diff (handles fallback internally)
            String rawDiff = "diff --git a/f.java b/f.java\n+x\n";
            when(branchDiffFetcher.fetchDiff(any(), any(), any(), any(), any(), any(), any()))
                    .thenReturn(rawDiff);

            Map<String, String> archiveContents = Map.of("f.java", "content");
            var archiveSnapshot = archiveSnapshot(archiveContents);
            when(branchFileOperationsService.downloadBranchFileSnapshot(any(), eq("new-commit"), anySet()))
                    .thenReturn(archiveSnapshot);
            when(branchFileOperationsService.updateBranchFiles(anySet(), eq(project), eq("main"), eq(archiveSnapshot)))
                    .thenReturn(Set.of("f.java"));
            when(branchFileOperationsService.createOrUpdateProjectBranch(eq(project), eq(request), any()))
                    .thenReturn(existingBranch);
            when(branchRepository.findByIdWithIssues(10L)).thenReturn(Optional.of(existingBranch));
            when(branchRepository.save(any(Branch.class))).thenAnswer(inv -> inv.getArgument(0));
            when(ragOperationsService.isRagEnabled(project)).thenReturn(false);

            processor.process(request, consumer);

            verify(branchDiffFetcher).fetchDiff(any(), any(), any(), any(), any(), any(), any());
        }

        @Test
        @DisplayName("should recover source PR from local reviewed merge parent when webhook lost PR number")
        void shouldRecoverSourcePrFromLocalReviewedMergeParent() throws Exception {
            BranchProcessRequest request = createRequest();
            request.commitHash = "merge-commit";
            request.sourcePrNumber = null;
            Consumer<Map<String, Object>> consumer = mock(Consumer.class);

            when(projectService.getProjectWithConnections(1L)).thenReturn(project);
            when(project.getId()).thenReturn(1L);
            when(analysisLockService.acquireLockWithWait(any(), anyString(), any(), anyString(), any(), any()))
                    .thenReturn(Optional.of("lock-key"));

            Branch existingBranch = new Branch();
            existingBranch.setLastSuccessfulCommitHash("old-commit");
            existingBranch.setBranchName("main");
            try { var f = Branch.class.getDeclaredField("id"); f.setAccessible(true); f.set(existingBranch, 10L); } catch (Exception e) { throw new RuntimeException(e); }
            when(branchRepository.findByProjectIdAndBranchName(1L, "main"))
                    .thenReturn(Optional.of(existingBranch));

            VcsRepoInfo repoInfo = mock(VcsRepoInfo.class);
            when(project.getEffectiveVcsRepoInfo()).thenReturn(repoInfo);
            when(repoInfo.getVcsConnection()).thenReturn(vcsConnection);
            when(repoInfo.getRepoWorkspace()).thenReturn("ws");
            when(repoInfo.getRepoSlug()).thenReturn("repo");
            when(vcsConnection.getProviderType()).thenReturn(EVcsProvider.BITBUCKET_CLOUD);
            when(branchCommitService.resolveCommitRange(any(), any(), any(), any()))
                    .thenReturn(new CommitRangeContext(List.of("source-head"), "old-commit", false));

            when(authorizedClient.getCommitHistory("ws", "repo", "merge-commit", 1))
                    .thenReturn(List.of(new VcsCommit(
                            "merge-commit", "Merge PR", null, null, null,
                            List.of("target-parent", "source-head"))));
            when(authorizedClient.findPullRequestForCommit("ws", "repo", "merge-commit"))
                    .thenReturn(null);
            when(authorizedClient.findPullRequestForCommit("ws", "repo", "source-head"))
                    .thenReturn(null);
            when(codeAnalysisService.findReviewedPrNumberByCommitHash(1L, "main", "merge-commit"))
                    .thenReturn(Optional.empty());
            when(codeAnalysisService.findReviewedPrNumberByCommitHash(1L, "main", "source-head"))
                    .thenReturn(Optional.of(42L));

            String rawDiff = "diff --git a/src/App.java b/src/App.java\n+change\n";
            when(branchDiffFetcher.fetchDiff(any(), any(), any(), any(), any(), any(), any()))
                    .thenReturn(rawDiff);

            Map<String, String> archiveContents = Map.of("src/App.java", "content");
            var archiveSnapshot = archiveSnapshot(archiveContents);
            when(branchFileOperationsService.downloadBranchFileSnapshot(any(), eq("merge-commit"), anySet()))
                    .thenReturn(archiveSnapshot);
            when(branchFileOperationsService.updateBranchFiles(anySet(), eq(project), eq("main"), eq(archiveSnapshot)))
                    .thenReturn(Set.of("src/App.java"));
            when(branchFileOperationsService.createOrUpdateProjectBranch(eq(project), eq(request), any()))
                    .thenReturn(existingBranch);
            when(branchRepository.findByIdWithIssues(10L)).thenReturn(Optional.of(existingBranch));
            when(branchRepository.save(any(Branch.class))).thenAnswer(inv -> inv.getArgument(0));
            when(ragOperationsService.isRagEnabled(project)).thenReturn(false);

            processor.process(request, consumer);

            verify(branchDiffFetcher).fetchDiff(any(), any(), any(), any(), any(), eq(42L), any());
            verify(branchIssueMappingService).mapCodeAnalysisIssuesToBranch(
                    anySet(), anySet(), eq(existingBranch), eq(project), eq(42L));
            verify(pullRequestService).markPullRequestMerged(1L, 42L);
            assertThat(request.getSourcePrNumber()).isEqualTo(42L);
        }
    }

    @Nested
    @DisplayName("direct-push repository tools")
    class DirectPushRepositoryToolsTests {

        @Test
        @DisplayName("should queue the exact generation before inference and close the local snapshot")
        void shouldUseAndCloseExactLocalSnapshot() throws Exception {
            BranchProcessRequest request = createRequest();
            String exactRevision = "eb59a730e56532cc96d0e9fbb6b7616d6ca9897e";
            request.commitHash = exactRevision;
            VcsAiClientService aiClientService = mock(VcsAiClientService.class);
            AiAnalysisRequest aiRequest = mock(AiAnalysisRequest.class);
            VcsRepoInfo repoInfo = mock(VcsRepoInfo.class);
            LocalRepositorySnapshotService.PreparedSnapshot prepared =
                    mock(LocalRepositorySnapshotService.PreparedSnapshot.class);
            LocalRepositorySnapshot transport = new LocalRepositorySnapshot(
                    "/tmp/codecrow-branch-review-test", "main", exactRevision);

            when(project.getId()).thenReturn(1L);
            when(project.getEffectiveVcsRepoInfo()).thenReturn(repoInfo);
            when(repoInfo.getVcsConnection()).thenReturn(vcsConnection);
            when(repoInfo.getRepoWorkspace()).thenReturn("team");
            when(repoInfo.getRepoSlug()).thenReturn("repo");
            when(commitCoverageService.checkCoverage(
                    eq(1L), eq("main"), eq(List.of(exactRevision)), eq(true)))
                    .thenReturn(new CommitCoverageService.CoverageResult(
                            CommitCoverageService.CoverageStatus.NOT_COVERED,
                            List.of(exactRevision)));
            when(vcsServiceFactory.getAiClientService(EVcsProvider.GITHUB))
                    .thenReturn(aiClientService);
            when(aiClientService.buildDirectPushAnalysisRequests(
                    eq(project), eq(request), anyString(), anyMap(), anyList()))
                    .thenReturn(List.of(aiRequest));
            when(aiRequest.getUseMcpTools()).thenReturn(true);
            when(aiRequest.getTargetHeadCommitHash()).thenReturn(exactRevision);
            when(ragOperationsService.isRagEnabled(project)).thenReturn(true);
            when(ragOperationsService.getBaseBranch(project)).thenReturn("main");
            when(ragOperationsService.refreshBranchGeneration(
                    eq(project), eq("main"), eq(exactRevision), any()))
                    .thenReturn(true);
            when(branchFileOperationsService.downloadBranchFileSnapshot(
                    any(), eq(exactRevision), eq(Set.of("src/App.java"))))
                    .thenReturn(archiveSnapshot(Map.of("src/App.java", "class App {}")));
            when(localRepositorySnapshotService.prepare(
                    eq(vcsConnection), eq("team"), eq("repo"), eq("main"), eq(exactRevision)))
                    .thenReturn(Optional.of(prepared));
            when(prepared.transport()).thenReturn(transport);
            when(aiAnalysisClient.performAnalysis(eq(aiRequest), eq(transport), any()))
                    .thenThrow(new IOException("inference unavailable"));

            Boolean refreshAttempted = ReflectionTestUtils.invokeMethod(
                    processor,
                    "performDirectPushAnalysisIfNeeded",
                    project,
                    request,
                    List.of(exactRevision),
                    "diff --git a/src/App.java b/src/App.java\n+class App {}\n",
                    Set.of("src/App.java"),
                    EVcsProvider.GITHUB,
                    (Consumer<Map<String, Object>>) ignored -> { },
                    null,
                    false,
                    lockLease);

            assertThat(refreshAttempted).isTrue();
            var ordered = inOrder(ragOperationsService, localRepositorySnapshotService, aiAnalysisClient);
            ordered.verify(ragOperationsService).refreshBranchGeneration(
                    eq(project), eq("main"), eq(exactRevision), any());
            ordered.verify(localRepositorySnapshotService).prepare(
                    vcsConnection, "team", "repo", "main", exactRevision);
            ordered.verify(aiAnalysisClient).performAnalysis(
                    eq(aiRequest), eq(transport), any());
            verify(prepared).close();
        }

        @Test
        @DisplayName("should keep direct-push review working when the local snapshot is unavailable")
        void shouldFallBackWhenLocalSnapshotIsUnavailable() throws Exception {
            BranchProcessRequest request = createRequest();
            VcsAiClientService aiClientService = mock(VcsAiClientService.class);
            AiAnalysisRequest aiRequest = mock(AiAnalysisRequest.class);
            VcsRepoInfo repoInfo = mock(VcsRepoInfo.class);
            CodeAnalysis analysis = mock(CodeAnalysis.class);

            when(project.getId()).thenReturn(1L);
            when(project.getEffectiveVcsRepoInfo()).thenReturn(repoInfo);
            when(repoInfo.getVcsConnection()).thenReturn(vcsConnection);
            when(repoInfo.getRepoWorkspace()).thenReturn("team");
            when(repoInfo.getRepoSlug()).thenReturn("repo");
            when(commitCoverageService.checkCoverage(
                    eq(1L), eq("main"), eq(List.of("abc123")), eq(true)))
                    .thenReturn(new CommitCoverageService.CoverageResult(
                            CommitCoverageService.CoverageStatus.NOT_COVERED,
                            List.of("abc123")));
            when(vcsServiceFactory.getAiClientService(EVcsProvider.GITHUB))
                    .thenReturn(aiClientService);
            when(aiClientService.buildDirectPushAnalysisRequests(
                    eq(project), eq(request), anyString(), anyMap(), anyList()))
                    .thenReturn(List.of(aiRequest));
            when(aiRequest.getUseMcpTools()).thenReturn(true);
            when(aiRequest.getTargetHeadCommitHash()).thenReturn("abc123");
            when(ragOperationsService.isRagEnabled(project)).thenReturn(false);
            when(branchFileOperationsService.downloadBranchFileSnapshot(
                    any(), eq("abc123"), anySet()))
                    .thenReturn(archiveSnapshot(Map.of("src/App.java", "class App {}")));
            when(localRepositorySnapshotService.prepare(
                    eq(vcsConnection), eq("team"), eq("repo"), eq("main"), eq("abc123")))
                    .thenReturn(Optional.empty());
            when(aiAnalysisClient.performAnalysis(eq(aiRequest), any(Consumer.class)))
                    .thenReturn(Map.of("issues", List.of()));
            when(codeAnalysisService.createDirectPushAnalysisFromAiResponse(
                    eq(project), anyMap(), eq("main"), eq("abc123"), anyMap()))
                    .thenReturn(analysis);

            ReflectionTestUtils.invokeMethod(
                    processor,
                    "performDirectPushAnalysisIfNeeded",
                    project,
                    request,
                    List.of("abc123"),
                    "diff --git a/src/App.java b/src/App.java\n+class App {}\n",
                    Set.of("src/App.java"),
                    EVcsProvider.GITHUB,
                    (Consumer<Map<String, Object>>) ignored -> { },
                    null,
                    false,
                    lockLease);

            verify(aiAnalysisClient).performAnalysis(eq(aiRequest), any(Consumer.class));
            verify(aiAnalysisClient, never()).performAnalysis(
                    eq(aiRequest), any(LocalRepositorySnapshot.class), any());
        }
    }

    @Nested
    @DisplayName("fullReconcile()")
    class FullReconcileTests {

        @Test
        @DisplayName("should delegate to full reconciliation service")
        void shouldDelegateToFullReconciliationService() throws IOException {
            Consumer<Map<String, Object>> consumer = mock(Consumer.class);
            Map<String, Object> expected = Map.of("status", "completed");
            when(branchFullReconciliationService.fullReconcile(1L, "main", consumer))
                    .thenReturn(expected);

            Map<String, Object> result = processor.fullReconcile(1L, "main", consumer);

            assertThat(result).isSameAs(expected);
            verify(branchFullReconciliationService).fullReconcile(1L, "main", consumer);
        }
    }

    @Nested
    @DisplayName("performRagGenerationRefresh()")
    class RagUpdateTests {
        // These are tested through process() behavior since the method is private.
        // The key scenarios: ragOperationsService null, rag not enabled, rag index not ready,
        // main branch vs non-main branch are all covered indirectly.
    }

    private static BranchFileOperationsService.BranchFileSnapshot archiveSnapshot(
            Map<String, String> contents) {
        return BranchFileOperationsService.BranchFileSnapshot.fromArchive(
                new BranchArchiveService.ArchiveSnapshot(contents, contents.keySet()));
    }

    @Nested
    @DisplayName("Constructor")
    class ConstructorTests {

        @Test
        @DisplayName("should work without optional dependencies")
        void shouldWorkWithoutOptionalDependencies() {
            BranchAnalysisProcessor processorWithoutOptional = new BranchAnalysisProcessor(
                    projectService,
                    branchRepository,
                    vcsClientProvider,
                    vcsServiceFactory,
                    analysisLockService,
                    branchAnalysisGateService,
                    branchFullReconciliationService,
                    analysisLimitEnforcer,
                    branchFileOperationsService,
                    branchIssueMappingService,
                    branchIssueReconciliationService,
                    branchHealthService,
                    branchDiffFetcher,
                    branchCommitService,
                    analyzedCommitService,
                    commitCoverageService,
                    codeAnalysisService,
                    aiAnalysisClient,
                    pullRequestService,
                    pullRequestStatusSyncService,
                    null, // astScopeEnricher
                    localRepositorySnapshotService,
                    null // ragOperationsService
            );

            assertThat(processorWithoutOptional).isNotNull();
        }
    }
}
