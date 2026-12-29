package org.rostilos.codecrow.webserver.analysis.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.rostilos.codecrow.core.model.codeanalysis.CodeAnalysis;
import org.rostilos.codecrow.core.model.project.Project;
import org.rostilos.codecrow.core.persistence.repository.codeanalysis.CodeAnalysisRepository;

import java.util.Optional;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PrChangeGraphServiceTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final CodeAnalysisRepository analyses = mock(CodeAnalysisRepository.class);
    private final PrChangeGraphService service = new PrChangeGraphService(mapper, analyses);

    private CodeAnalysis review(String payload) {
        Project project = mock(Project.class);
        when(project.getId()).thenReturn(7L);
        CodeAnalysis analysis = new CodeAnalysis();
        analysis.setProject(project);
        analysis.setPrNumber(42L);
        analysis.setPrVersion(3);
        analysis.setCommitHash("head");
        analysis.setPrChangeSummaryPayload(payload);
        return analysis;
    }

    private PrChangeGraphService.Graph read(String payload) {
        return service.read(review(payload));
    }

    @Test
    void pagesTheSameGraphForAgentsAndPinsContinuationToTheReportedVersion() throws Exception {
        var files = IntStream.range(0, 21).mapToObj(i -> java.util.Map.of("path", i + ".ts")).toList();
        var analysis = review("""
                {"projectId":7,"pullRequestId":42,"sourceRevision":"head","files":%s}
                """.formatted(mapper.writeValueAsString(files)));
        when(analyses.findLatestPrWithoutIssues(7L, 42L)).thenReturn(Optional.of(analysis));
        when(analyses.findByProjectIdAndPrNumberAndPrVersion(7L, 42L, 3)).thenReturn(Optional.of(analysis));
        var first = service.find(7L, 42L, null, 0).orElseThrow();
        assertThat(first.available()).isTrue();
        assertThat(first.prVersion()).isEqualTo(3);
        assertThat(first.nextOffset()).isEqualTo(20);
        assertThat(mapper.valueToTree(first).path("files").size()).isEqualTo(20);
        var last = service.find(7L, 42L, first.prVersion(), first.nextOffset()).orElseThrow();
        assertThat(last.graph().files()).extracting(PrChangeGraphService.ChangedFile::path).containsExactly("20.ts");
        assertThat(last.nextOffset()).isNull();
        assertThat(service.find(7L, 42L, 3, null).orElseThrow().graph().files()).hasSize(21);
        assertThat(service.find(7L, 42L, 2, 0)).isEmpty();
        assertThat(service.find(8L, 42L, null, 0)).isEmpty();
    }

    @Test
    void groupsSnapshotObservationsByFileAndPreservesInferenceAndPartialCoverage() throws Exception {
        var result = read("""
                {"projectId":7,"pullRequestId":"42","sourceRevision":"head","status":"degraded",
                 "toolContext":{"reviewSource":{"rawDiff":"private receipt"}},
                 "files":[{"path":"a.ts","oldPath":"old.ts","changeType":"renamed"},{"path":"b.ts"},{"path":"icon.svg"}],
                 "changeAreas":[{"title":"Search","paths":["old.ts","a.ts","b.ts","icon.svg","invented"]}],
                 "graph":{"coverage":{"status":"partial"},"nodes":[
                   {"id":"base:a","path":"old.ts","name":"search","overlapsChangedLines":true},
                   {"id":"head:a","path":"a.ts","name":"search","overlapsChangedLines":true},
                   {"id":"base:b","path":"b.ts"},{"id":"head:b","path":"b.ts","resolution":"file_only"},
                   {"id":"unresolved","resolution":"unresolved","origin":{"path":"b.ts"}}],
                  "edges":[
                   {"relationship":"calls","change":"retained","observations":[
                     {"source":"base:a","target":"base:b"},{"source":"head:a","target":"head:b"}]},
                   {"relationship":"calls","change":"retained","observations":[{"source":"head:a","target":"head:b"}]},
                   {"relationship":"calls","change":"added","observations":[
                     {"source":"head:a","target":"unresolved"},{"source":"head:a","target":"missing"}]}]},
                 "relationships":[{"source":"b.ts","target":"a.ts","provenance":"model_inferred",
                    "relationship":"tests","evidence":"assertion"}]}
                """);
        assertThat(result.areas().get(0).paths()).containsExactly("a.ts", "b.ts");
        assertThat(result.files().get(0).symbols()).containsExactly("search");
        assertThat(result.links()).containsExactly(
                new PrChangeGraphService.Link("a.ts", "b.ts", "calls", "retained", 2, null),
                new PrChangeGraphService.Link("b.ts", "a.ts", "tests", "inferred", 1, "assertion"));
        assertThat(result.partial()).isTrue();
        assertThat(result.coverage()).isEqualTo("partial");
        assertThat(result.unresolved()).isOne();
        assertThat(mapper.writeValueAsString(result)).doesNotContain("toolContext", "private receipt", "icon.svg", "invented");
    }

    @Test
    void requiresAnExactOwnerButCanShowFilesWithoutGraphEnrichment() {
        String payload = """
                {"projectId":"7","pullRequestId":42,"sourceRevision":"head","files":[{"path":"a.ts"}]}
                """;
        assertThat(read(payload).files()).hasSize(1);
        assertThat(read(payload.replace("7", "8")).files()).isEmpty();
        assertThat(read(payload.replace("42", "41")).files()).isEmpty();
        assertThat(read(payload.replace("head", "old")).files()).isEmpty();
        assertThat(read(null).files()).isEmpty();
        assertThat(read("{").files()).isEmpty();
    }
}
