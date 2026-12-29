package org.rostilos.codecrow.webserver.analysis.service;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import org.rostilos.codecrow.core.model.codeanalysis.CodeAnalysis;
import org.rostilos.codecrow.core.persistence.repository.codeanalysis.CodeAnalysisRepository;
import org.rostilos.codecrow.plugins.RepositoryFileScope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.*;

@Service
public class PrChangeGraphService {
    private static final Logger log = LoggerFactory.getLogger(PrChangeGraphService.class);
    private static final int PAGE_SIZE = 20;
    private final ObjectReader reader;
    private final CodeAnalysisRepository analyses;

    public PrChangeGraphService(ObjectMapper mapper, CodeAnalysisRepository analyses) {
        this.analyses = analyses;
        // Skip toolContext (including the entire diff), query receipts and plugin attributes while reading.
        reader = mapper.readerFor(Summary.class).without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }

    public record Graph(String overview, String coverage, boolean partial, int unresolved,
                        List<Area> areas, List<ChangedFile> files, List<Link> links) {}
    public record Result(Long prNumber, Integer prVersion, String commitHash, boolean available,
                         Integer nextOffset, @JsonUnwrapped Graph graph) {}
    public record Area(String title, List<String> paths, List<String> changes) {}
    public record ChangedFile(String path, String oldPath, String changeType, String summary, List<String> changes,
                              Set<String> symbols) {}
    public record Link(String source, String target, String relationship, String change, int count, String evidence) {}

    private record Summary(String projectId, String pullRequestId, String sourceRevision, String overview,
                           String status, List<Area> changeAreas, List<FileRecord> files,
                           Structure graph, List<Inference> relationships) {}
    private record FileRecord(String path, String oldPath, String changeType, String summary, List<String> changes) {}
    private record Structure(Coverage coverage, List<Node> nodes, List<Edge> edges) {}
    private record Coverage(String status) {}
    private record Node(String id, String path, String name, String kind, String resolution, boolean overlapsChangedLines) {}
    private record Edge(String relationship, String change, List<Observation> observations) {}
    private record Observation(String source, String target) {}
    private record Inference(String source, String target, String relationship, String provenance, String evidence) {}
    private record Relation(String source, String target, String relationship, String change) {}

    private static final Graph EMPTY = new Graph(null, "unavailable", true, 0, List.of(), List.of(), List.of());

    public Optional<Result> find(Long projectId, Long prNumber, Integer version, Integer offset) {
        var match = version == null
                ? analyses.findLatestPrWithoutIssues(projectId, prNumber)
                : analyses.findByProjectIdAndPrNumberAndPrVersion(projectId, prNumber, version);
        return match.map(analysis -> {
            Graph graph = read(analysis);
            boolean available = !graph.files.isEmpty();
            Integer next = null;
            // The web canvas needs all endpoints. MCP clients page each list in parallel.
            if (offset != null) {
                int from = Math.max(0, offset);
                int size = Math.max(graph.areas.size(), Math.max(graph.files.size(), graph.links.size()));
                if (size - from > PAGE_SIZE) next = from + PAGE_SIZE;
                graph = new Graph(graph.overview, graph.coverage, graph.partial, graph.unresolved,
                        page(graph.areas, from), page(graph.files, from), page(graph.links, from));
            }
            return new Result(prNumber, analysis.getPrVersion(), analysis.getCommitHash(), available, next, graph);
        });
    }

    private static <T> List<T> page(List<T> values, int from) {
        if (from >= values.size()) return List.of();
        return values.subList(from, from + Math.min(PAGE_SIZE, values.size() - from));
    }

    public Graph read(CodeAnalysis analysis) {
        if (analysis.getPrChangeSummaryPayload() == null) return EMPTY;
        try {
            Summary saved = reader.readValue(analysis.getPrChangeSummaryPayload());
            if (saved == null || !String.valueOf(analysis.getProject().getId()).equals(saved.projectId)
                    || !String.valueOf(analysis.getPrNumber()).equals(saved.pullRequestId)
                    || !present(saved.sourceRevision) || !saved.sourceRevision.equals(analysis.getCommitHash())) {
                log.warn("Ignoring mismatched PR change graph for analysis {}", analysis.getId());
                return EMPTY;
            }
            return project(saved);
        } catch (IOException | RuntimeException error) {
            log.warn("Ignoring unreadable PR change graph for analysis {} ({})", analysis.getId(), error.getClass().getSimpleName());
            return EMPTY;
        }
    }

    private Graph project(Summary saved) {
        Map<String, ChangedFile> files = new LinkedHashMap<>();
        Map<String, String> aliases = new HashMap<>();
        for (var file : items(saved.files)) {
            if (file == null || !allowed(file.path)) continue;
            String oldPath = allowed(file.oldPath) && !file.path.equals(file.oldPath) ? file.oldPath : null;
            if (oldPath != null && "renamed".equals(file.changeType)) aliases.put(oldPath, file.path);
            files.put(file.path, new ChangedFile(file.path, oldPath, file.changeType, file.summary,
                    items(file.changes), new LinkedHashSet<>()));
        }
        if (files.isEmpty()) return EMPTY;
        List<Area> areas = new ArrayList<>();
        for (var area : items(saved.changeAreas)) {
            if (area == null || !present(area.title)) continue;
            var paths = items(area.paths).stream().map(path -> aliases.getOrDefault(path, path))
                    .filter(files::containsKey).distinct().toList();
            if (!paths.isEmpty()) areas.add(new Area(area.title, paths, items(area.changes)));
        }

        var graph = saved.graph != null ? saved.graph : new Structure(null, List.of(), List.of());
        Map<String, String> paths = new HashMap<>();
        int unresolved = 0;
        for (var node : items(graph.nodes)) {
            if (node == null || !present(node.id)) continue;
            if ("unresolved".equals(node.resolution)) {
                unresolved++;
                continue;
            }
            if (!allowed(node.path)) continue;
            String path = aliases.getOrDefault(node.path, node.path);
            paths.put(node.id, path);
            var file = files.get(path);
            if (file != null && node.overlapsChangedLines && present(node.name)
                    && !"file".equals(node.kind) && !"simplified".equals(node.kind)) {
                file.symbols.add(node.name);
            }
        }

        // ChangeGraph.render stores endpoints on observations. A retained edge can occur in both snapshots.
        Map<Relation, Integer> counts = new LinkedHashMap<>();
        for (var edge : items(graph.edges)) {
            if (edge == null || !present(edge.relationship)) continue;
            Set<Relation> seen = new HashSet<>();
            for (var observation : items(edge.observations)) {
                if (observation == null) continue;
                String source = paths.get(observation.source);
                String target = paths.get(observation.target);
                if (source == null || target == null || !(files.containsKey(source) || files.containsKey(target))) continue;
                var relation = new Relation(source, target, edge.relationship, edge.change);
                if (seen.add(relation)) counts.merge(relation, 1, Integer::sum);
            }
        }
        List<Link> links = new ArrayList<>();
        counts.forEach((r, count) -> links.add(new Link(r.source, r.target, r.relationship, r.change, count, null)));
        for (var inference : items(saved.relationships)) {
            if (inference == null || !"model_inferred".equals(inference.provenance) || !present(inference.relationship)) continue;
            String source = aliases.getOrDefault(inference.source, inference.source);
            String target = aliases.getOrDefault(inference.target, inference.target);
            if (files.containsKey(source) && files.containsKey(target)) {
                links.add(new Link(source, target, inference.relationship, "inferred", 1, inference.evidence));
            }
        }
        return new Graph(saved.overview, graph.coverage != null ? graph.coverage.status : "unavailable",
                "degraded".equals(saved.status), unresolved, areas, List.copyOf(files.values()), links);
    }

    private static boolean present(String text) { return text != null && !text.isBlank(); }
    private static boolean allowed(String path) { return present(path) && !RepositoryFileScope.excludes(path); }
    private static <T> List<T> items(List<T> values) { return values == null ? List.of() : values; }
}
