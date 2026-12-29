package org.rostilos.codecrow.webserver.ai.service;

import org.rostilos.codecrow.core.model.ai.AIConnection;
import org.rostilos.codecrow.core.model.ai.ReasoningPolicy;
import org.rostilos.codecrow.core.model.project.Project;
import org.rostilos.codecrow.core.model.workspace.Workspace;
import org.rostilos.codecrow.core.persistence.repository.ai.AiConnectionRepository;
import org.rostilos.codecrow.core.persistence.repository.project.ProjectRepository;
import org.rostilos.codecrow.core.persistence.repository.workspace.WorkspaceRepository;
import org.rostilos.codecrow.core.service.AIConnectionResolver;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

@Service
public class ReasoningSettingsService {
    private final WorkspaceRepository workspaces;
    private final AiConnectionRepository connections;
    private final ProjectRepository projects;
    private final AIConnectionResolver resolver;

    public ReasoningSettingsService(WorkspaceRepository workspaces, AiConnectionRepository connections,
                                    ProjectRepository projects, AIConnectionResolver resolver) {
        this.workspaces = workspaces;
        this.connections = connections;
        this.projects = projects;
        this.resolver = resolver;
    }

    public record Settings(ReasoningPolicy.Profile profile, Map<String, String> overrides,
                           Map<String, String> inherited, Map<String, String> effective) {}

    @Transactional(readOnly = true)
    public Settings get(String slug, Long connectionId, Long projectId) {
        return settings(slug, connectionId, projectId, null);
    }

    @Transactional
    public Settings save(String slug, Long connectionId, Long projectId, Map<String, String> overrides) {
        if (!ReasoningPolicy.valid(overrides))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown reasoning task or level");
        return settings(slug, connectionId, projectId, Map.copyOf(overrides));
    }

    private Settings settings(String slug, Long connectionId, Long projectId, Map<String, String> changes) {
        if (connectionId != null && projectId != null)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Select one settings scope");
        Workspace workspace = workspaces.findBySlug(slug).orElseThrow(ReasoningSettingsService::missing);
        Project project = projectId == null ? null :
                projects.findByWorkspaceIdAndId(workspace.getId(), projectId).orElseThrow(ReasoningSettingsService::missing);
        if (project != null && project.getAiBinding() != null) {
            connectionId = project.getAiBinding().getAiConnection().getId();
        }
        AIConnection connection = connectionId == null ? null :
                connections.findByWorkspace_IdAndId(workspace.getId(), connectionId).orElseThrow(ReasoningSettingsService::missing);
        var profile = connection == null
                ? new ReasoningPolicy.Profile("model", ReasoningPolicy.LEVELS, ReasoningPolicy.TASKS)
                : resolver.profile(connection.getProviderKey(), connection.getAiModel());
        if (changes != null) {
            if (project != null) project.setReasoningEffort(changes);
            else if (connection != null) connection.setReasoningEffort(changes);
            else workspace.setReasoningEffort(changes);
        }
        var parent = connection != null || project != null ? workspace.getReasoningEffort() : null;
        var model = project != null && connection != null ? connection.getReasoningEffort() : null;
        var current = project != null ? project.getReasoningEffort()
                : connection != null ? connection.getReasoningEffort() : workspace.getReasoningEffort();
        return new Settings(profile, current == null ? Map.of() : current, ReasoningPolicy.resolve(profile, parent, model),
                ReasoningPolicy.resolve(profile, parent, model, current));
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Reasoning settings scope not found");
    }
}
