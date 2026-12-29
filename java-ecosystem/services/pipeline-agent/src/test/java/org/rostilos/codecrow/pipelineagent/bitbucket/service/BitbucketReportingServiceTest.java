package org.rostilos.codecrow.pipelineagent.bitbucket.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.rostilos.codecrow.core.model.codeanalysis.CodeAnalysis;
import org.rostilos.codecrow.core.model.codeanalysis.IssueSeverity;
import org.rostilos.codecrow.core.model.project.Project;
import org.rostilos.codecrow.core.model.vcs.VcsConnection;
import org.rostilos.codecrow.core.model.vcs.VcsRepoInfo;
import org.rostilos.codecrow.core.persistence.repository.vcs.VcsRepoBindingRepository;
import org.rostilos.codecrow.vcsclient.VcsClientProvider;
import org.rostilos.codecrow.vcsclient.bitbucket.model.report.AnalysisSummary;
import org.rostilos.codecrow.vcsclient.bitbucket.model.report.CodeInsightsReport;
import org.rostilos.codecrow.vcsclient.bitbucket.service.ReportGenerator;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BitbucketReportingServiceTest {
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    @Mock
    private ReportGenerator reportGenerator;
    @Mock
    private VcsClientProvider vcsClientProvider;
    @Mock
    private VcsRepoBindingRepository vcsRepoBindingRepository;

    private BitbucketReportingService service;
    private CodeAnalysis analysis;
    private Project project;
    private AnalysisSummary summary;

    @BeforeEach
    void setUp() {
        service = new BitbucketReportingService(
                reportGenerator, vcsClientProvider, vcsRepoBindingRepository);

        analysis = new CodeAnalysis();
        project = mock(Project.class);

        VcsRepoInfo repoInfo = mock(VcsRepoInfo.class);
        VcsConnection connection = mock(VcsConnection.class);
        when(project.getEffectiveVcsRepoInfo()).thenReturn(repoInfo);
        when(repoInfo.getRepoWorkspace()).thenReturn("workspace");
        when(repoInfo.getRepoSlug()).thenReturn("repo");
        when(repoInfo.getVcsConnection()).thenReturn(connection);
        analysis.setCommitHash("head-sha");

        AnalysisSummary.IssueSummary issue = issue("src/App.java", 12, "Validate the caller");
        summary = org.mockito.Mockito.spy(AnalysisSummary.builder().withIssues(List.of(issue)).build());
        when(reportGenerator.createAnalysisSummary(analysis, 77L)).thenReturn(summary);
        when(reportGenerator.createMarkdownSummary(analysis, summary)).thenReturn("summary only");
        when(reportGenerator.createCodeInsightsReport(summary, analysis)).thenReturn(
                new CodeInsightsReport(List.of(), "details", "CodeCrow", "CodeCrow", null, "FAILED"));
        when(reportGenerator.createReportAnnotations(analysis, project)).thenReturn(Set.of());
    }

    @Test
    void postsComposerAdvisoriesOnTheirManifestAndLockfileAnchors() throws IOException {
        List<CapturedRequest> requests = new ArrayList<>();
        when(vcsClientProvider.getHttpClient(org.mockito.ArgumentMatchers.any()))
                .thenReturn(capturingClient(requests, false));
        when(summary.getIssues()).thenReturn(List.of(
                new AnalysisSummary.IssueSummary(IssueSeverity.HIGH, "SECURITY", "composer.json", 3,
                        "phpmailer/phpmailer: TEST-001", "Known dependency vulnerability", "Update", null,
                        null, 1L, "    \"phpmailer/phpmailer\": \"6.4.1\","),
                new AnalysisSummary.IssueSummary(IssueSeverity.HIGH, "SECURITY", "app/composer.lock", 7,
                        "a/change: TEST-002", "Known dependency vulnerability", "Update", null,
                        null, 2L, "    \"version\": \"1.1.0\",")));

        service.postAnalysisResults(analysis, project, 42L, 77L, "99");

        var comments = requests.stream().filter(request -> request.method().equals("POST"))
                .filter(request -> request.path().endsWith("/comments")).toList();
        assertThat(comments).hasSize(2);
        var manifest = OBJECT_MAPPER.readTree(comments.get(0).body()).path("inline");
        var lock = OBJECT_MAPPER.readTree(comments.get(1).body()).path("inline");
        assertThat(manifest.path("path").asText()).isEqualTo("composer.json");
        assertThat(manifest.path("to").asInt()).isEqualTo(3);
        assertThat(lock.path("path").asText()).isEqualTo("app/composer.lock");
        assertThat(lock.path("to").asInt()).isEqualTo(7);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"new", "existing", "resolved", "read-failure", "lost-response"})
    void publishesOneCheckSummaryAndDoesNotRetryAmbiguousWrites(String scenario) throws Exception {
        List<CapturedRequest> requests = new ArrayList<>();
        var builder = capturingClient(requests, false).newBuilder();
        builder.interceptors().add(0, chain -> {
            var request = chain.request();
            String path = request.url().encodedPath();
            if (request.method().equals("GET") && path.endsWith("/pullrequests/42/comments")) {
                String json = scenario.equals("existing") || scenario.equals("resolved")
                        ? "{\"values\":[{\"id\":700,\"content\":{\"raw\":\"[codecrow-review-checks]: # old report\"}}]}"
                        : "{\"values\":[]}";
                return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                        .code(scenario.equals("read-failure") ? 503 : 200).message("fixture")
                        .body(ResponseBody.create(json, MediaType.get("application/json"))).build();
            }
            if (scenario.equals("lost-response") && request.method().equals("POST")) {
                Buffer buffer = new Buffer(); request.body().writeTo(buffer);
                String body = buffer.readUtf8();
                if (body.contains("codecrow-review-checks")) {
                    requests.add(new CapturedRequest(request.method(), path, body));
                    throw new IOException("Response lost after write");
                }
            }
            return chain.proceed(request);
        });
        when(vcsClientProvider.getHttpClient(org.mockito.ArgumentMatchers.any())).thenReturn(builder.build());
        if (!scenario.equals("read-failure")) {
            when(reportGenerator.createReviewChecksMarkdown(analysis, 77L)).thenReturn(
                    scenario.equals("resolved") ? "" : "### Composer audit\n20 open dependency advisories\n[View](https://app.example?reviewCheckId=composer-audit)");
        }

        service.postAnalysisResults(analysis, project, 42L, 77L, "99");

        var grouped = requests.stream().filter(request -> request.body().contains("codecrow-review-checks")
                || request.path().endsWith("/comments/700")).toList();
        assertThat(grouped).hasSize(scenario.equals("read-failure") ? 0 : 1);
        if (!grouped.isEmpty()) assertThat(grouped.get(0).method()).isEqualTo(
                scenario.equals("existing") ? "PUT" : scenario.equals("resolved") ? "DELETE" : "POST");
        if (scenario.equals("read-failure")) {
            verify(summary, never()).getIssues();
            assertThat(requests).noneMatch(request -> request.method().equals("POST"));
            assertThat(requests).anyMatch(request -> request.method().equals("PUT") && request.path().endsWith("/comments/99"));
        } else {
            assertThat(requests).anyMatch(request -> request.method().equals("POST") && request.body().contains("\"inline\""));
        }
        assertThat(requests).anyMatch(request -> request.path().endsWith("/commit/head-sha/reports/org.rostilos.codecrow"));
    }

    @Test
    void postsNativeInlineCommentsWithoutDetailedIssuesReply() throws IOException {
        List<CapturedRequest> requests = new ArrayList<>();
        when(vcsClientProvider.getHttpClient(org.mockito.ArgumentMatchers.any()))
                .thenReturn(capturingClient(requests, false));

        service.postAnalysisResults(analysis, project, 42L, 77L, "99");

        CapturedRequest summaryRequest = requestAt(
                requests, "PUT", "/2.0/repositories/workspace/repo/pullrequests/42/comments/99");
        assertThat(OBJECT_MAPPER.readTree(summaryRequest.body())
                .path("content").path("raw").asText())
                .contains("summary only")
                .doesNotContain("Detailed Issues");

        List<CapturedRequest> commentPosts = requests.stream()
                .filter(request -> request.method().equals("POST"))
                .filter(request -> request.path().equals(
                        "/2.0/repositories/workspace/repo/pullrequests/42/comments"))
                .toList();
        assertThat(commentPosts).hasSize(1);

        JsonNode inlinePayload = OBJECT_MAPPER.readTree(commentPosts.get(0).body());
        assertThat(inlinePayload.path("inline").path("path").asText())
                .isEqualTo("src/App.java");
        assertThat(inlinePayload.path("inline").path("to").asInt()).isEqualTo(12);
        assertThat(inlinePayload.path("content").path("raw").asText())
                .contains("🔴 **HIGH** | Security")
                .contains("**Validate the caller**")
                .contains("[codecrow-inline-issue]: #")
                .doesNotContain("<!-- codecrow-inline-issue -->");
        assertThat(inlinePayload.has("parent")).isFalse();

        assertThat(indexOf(requests, "POST",
                "/2.0/repositories/workspace/repo/pullrequests/42/comments"))
                .isLessThan(indexOf(requests, "PUT",
                        "/2.0/repositories/workspace/repo/pullrequests/42/comments/99"));

        verify(reportGenerator, never()).createDetailedIssuesMarkdown(summary, false);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void bodyOnlyDeleteCooldownStopsAllPublication(boolean previousComment) {
        List<String> calls = new ArrayList<>();
        var http = new OkHttpClient.Builder().addInterceptor(chain -> {
            var request = chain.request();
            calls.add(request.method() + " " + request.url().encodedPath());
            boolean limited = request.method().equals("DELETE");
            String json = limited ? "API rate limit exceeded"
                    : request.method().equals("GET") && previousComment
                    ? "{\"values\":[{\"id\":70,\"content\":{\"raw\":\"[codecrow-inline-issue]: # old\"}}]}"
                    : "{\"values\":[],\"id\":71}";
            return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(limited ? 403 : 200).message("fixture")
                    .body(ResponseBody.create(json, MediaType.get("application/json"))).build();
        }).build();
        when(vcsClientProvider.getHttpClient(org.mockito.ArgumentMatchers.any())).thenReturn(http);
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                service.postAnalysisResults(analysis, project, 42L, 77L, "99"))
                .isInstanceOf(org.rostilos.codecrow.vcsclient.VcsRateLimitException.class);
        assertThat(calls.get(calls.size() - 1)).startsWith("DELETE ").endsWith(
                previousComment ? "/comments/70" : "/reports/org.rostilos.codecrow");
    }

    @Test
    void rateLimitedInlinePublicationStopsBeforeAnotherWrite() {
        when(summary.getIssues()).thenReturn(List.of(issue("a.java", 1, "One"), issue("b.java", 2, "Two")));
        List<String> calls = new ArrayList<>();
        var http = new OkHttpClient.Builder().addInterceptor(chain -> {
            calls.add(chain.request().method());
            return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(calls.size() == 1 ? 200 : 429).message("fixture")
                    .body(ResponseBody.create("{\"values\":[]}", MediaType.get("application/json"))).build();
        }).build();
        when(vcsClientProvider.getHttpClient(org.mockito.ArgumentMatchers.any())).thenReturn(http);
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                service.postAnalysisResults(analysis, project, 42L, 77L, "99"))
                .isInstanceOf(org.rostilos.codecrow.vcsclient.VcsRateLimitException.class);
        assertThat(calls).containsExactly("GET", "POST");
    }

    @Test
    void oneRejectedAnchorDoesNotPreventOtherInlineCommentsOrReport() {
        when(summary.getIssues()).thenReturn(List.of(
                issue("src/First.java", 10, "First issue"),
                issue("src/Second.java", 20, "Second issue")
        ));

        List<CapturedRequest> requests = new ArrayList<>();
        when(vcsClientProvider.getHttpClient(org.mockito.ArgumentMatchers.any()))
                .thenReturn(capturingClient(requests, true));

        assertThatCode(() -> service.postAnalysisResults(
                analysis, project, 42L, 77L, "99"))
                .doesNotThrowAnyException();

        assertThat(requests.stream()
                .filter(request -> request.method().equals("POST"))
                .filter(request -> request.path().endsWith("/pullrequests/42/comments")))
                .hasSize(2);
        assertThat(requests).anyMatch(request ->
                request.method().equals("PUT")
                        && request.path().endsWith("/commit/head-sha/reports/org.rostilos.codecrow"));
    }

    @Test
    void removesCurrentAndLegacyGeneratedIssueCommentsBeforePublishingCurrentIssues()
            throws IOException {
        List<CapturedRequest> requests = new ArrayList<>();
        when(vcsClientProvider.getHttpClient(org.mockito.ArgumentMatchers.any()))
                .thenReturn(cleanupCapturingClient(requests));
        when(reportGenerator.createReviewChecksMarkdown(analysis, 77L)).thenReturn("updated checks");

        service.postAnalysisResults(analysis, project, 42L, 77L, "99");

        assertThat(requests.stream().filter(r -> r.method().equals("GET"))).hasSize(2);
        assertThat(requests.subList(0, 2)).allMatch(r -> r.method().equals("GET"));
        assertThat(requests).anyMatch(r -> r.method().equals("PUT") && r.path().endsWith("/605"));
        assertThat(indexOf(requests, "DELETE", "/2.0/repositories/workspace/repo/pullrequests/42/comments/604"))
                .isGreaterThan(indexOf(requests, "PUT", "/2.0/repositories/workspace/repo/pullrequests/42/comments/99"));

        assertThat(requests).anyMatch(request ->
                request.method().equals("DELETE")
                        && request.path().endsWith("/pullrequests/42/comments/600"));
        assertThat(requests).anyMatch(request ->
                request.method().equals("DELETE")
                        && request.path().endsWith("/pullrequests/42/comments/601"));
        assertThat(requests).anyMatch(request ->
                request.method().equals("DELETE")
                        && request.path().endsWith("/pullrequests/42/comments/602"));

        List<CapturedRequest> currentCommentPosts = requests.stream()
                .filter(request -> request.method().equals("POST"))
                .filter(request -> request.path().endsWith("/pullrequests/42/comments"))
                .toList();
        assertThat(currentCommentPosts).hasSize(1);
        assertThat(OBJECT_MAPPER.readTree(currentCommentPosts.get(0).body())
                .path("inline").path("to").asInt()).isEqualTo(12);
    }

    private AnalysisSummary.IssueSummary issue(String path, int line, String title) {
        return new AnalysisSummary.IssueSummary(
                IssueSeverity.HIGH,
                "SECURITY",
                path,
                line,
                title,
                "This path accepts an untrusted caller.",
                "Check authorization before reading the resource.",
                null,
                "https://codecrow.example/issues/7",
                7L,
                "return repository.findById(id);"
        );
    }

    private OkHttpClient capturingClient(
            List<CapturedRequest> requests,
            boolean rejectFirstInlineComment
    ) {
        AtomicInteger inlineCommentPosts = new AtomicInteger();
        Interceptor interceptor = chain -> {
            Request request = chain.request();
            Buffer buffer = new Buffer();
            if (request.body() != null) {
                request.body().writeTo(buffer);
            }
            String path = request.url().encodedPath();
            String body = buffer.readUtf8();
            requests.add(new CapturedRequest(request.method(), path, body));

            boolean inlinePost = request.method().equals("POST")
                    && path.endsWith("/pullrequests/42/comments")
                    && body.contains("\"inline\"");
            boolean rejected = inlinePost
                    && rejectFirstInlineComment
                    && inlineCommentPosts.getAndIncrement() == 0;

            String responseJson;
            if (request.method().equals("GET") && path.endsWith("/pullrequests/42/comments")) {
                responseJson = "{\"values\":[],\"next\":null}";
            } else if (inlinePost && !rejected) {
                responseJson = "{\"id\":501}";
            } else if (rejected) {
                responseJson = "{\"error\":{\"message\":\"line is not in the diff\"}}";
            } else {
                responseJson = "{}";
            }

            return new Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(rejected ? 400 : 200)
                    .message(rejected ? "Bad Request" : "OK")
                    .body(ResponseBody.create(
                            responseJson, MediaType.parse("application/json")))
                    .build();
        };
        return new OkHttpClient.Builder().addInterceptor(interceptor).build();
    }

    private OkHttpClient cleanupCapturingClient(List<CapturedRequest> requests) {
        Interceptor interceptor = chain -> {
            Request request = chain.request();
            Buffer buffer = new Buffer();
            if (request.body() != null) {
                request.body().writeTo(buffer);
            }
            String path = request.url().encodedPath();
            String body = buffer.readUtf8();
            requests.add(new CapturedRequest(request.method(), path, body));

            String responseJson = "{}";
            if (request.method().equals("GET") && path.endsWith("/pullrequests/42/comments")) {
                responseJson = request.url().queryParameter("page") == null ? """
                        {"values":[{"id":600,"content":{"raw":"old [codecrow-inline-issue]: #"}},
                                   {"id":601,"content":{"raw":"old <!-- codecrow-inline-issue -->"}}],
                         "next":"https://api.bitbucket.org/2.0/repositories/workspace/repo/pullrequests/42/comments?page=2"}
                        """ : """
                        {"values":[{"id":602,"content":{"raw":"old <!-- codecrow-issues -->"}},
                                   {"id":604,"content":{"raw":"[codecrow-review]: #"}},
                                   {"id":605,"content":{"raw":"[codecrow-review-checks]: #"}}]}
                        """;
            } else if (request.method().equals("POST")
                    && path.endsWith("/pullrequests/42/comments")) {
                responseJson = "{\"id\":603}";
            }

            return new Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(ResponseBody.create(
                            responseJson, MediaType.parse("application/json")))
                    .build();
        };
        return new OkHttpClient.Builder().addInterceptor(interceptor).build();
    }

    private CapturedRequest requestAt(
            List<CapturedRequest> requests,
            String method,
            String path
    ) {
        return requests.stream()
                .filter(request -> request.method().equals(method))
                .filter(request -> request.path().equals(path))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing request to " + path));
    }

    private int indexOf(List<CapturedRequest> requests, String method, String path) {
        for (int index = 0; index < requests.size(); index++) {
            CapturedRequest request = requests.get(index);
            if (request.method().equals(method) && request.path().equals(path)) {
                return index;
            }
        }
        return -1;
    }

    private record CapturedRequest(String method, String path, String body) {
    }
}
