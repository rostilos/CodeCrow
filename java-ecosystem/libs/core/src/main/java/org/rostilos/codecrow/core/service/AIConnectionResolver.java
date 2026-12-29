package org.rostilos.codecrow.core.service;

import org.rostilos.codecrow.core.model.ai.AIConnection;
import org.rostilos.codecrow.core.model.project.Project;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.rostilos.codecrow.core.model.ai.AIProviderKey;
import org.rostilos.codecrow.core.model.ai.ReasoningPolicy;
import org.rostilos.codecrow.core.persistence.repository.ai.LlmModelRepository;
import org.rostilos.codecrow.core.persistence.repository.workspace.WorkspaceRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.Map;

/** Host extension for execution credentials. Resolved connections must never be serialized to clients. */
@Service
public class AIConnectionResolver {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(AIConnectionResolver.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private LlmModelRepository catalog;
    private WorkspaceRepository workspaces;

    @Autowired
    void repositories(LlmModelRepository catalog, WorkspaceRepository workspaces) {
        this.catalog = catalog;
        this.workspaces = workspaces;
    }

    public ReasoningPolicy.Profile profile(AIProviderKey provider, String model) {
        if (provider == AIProviderKey.OPENAI_COMPATIBLE || catalog == null)
            return ReasoningPolicy.profile(provider, model, null);
        AIProviderKey key = provider == AIProviderKey.GOOGLE_VERTEX ? AIProviderKey.GOOGLE : provider;
        String id = key == AIProviderKey.GOOGLE ? ReasoningPolicy.modelName(model) : model;
        var levels = catalog.findByProviderKeyAndModelId(key, id).map(m -> m.getReasoningLevels()).orElse(null);
        return ReasoningPolicy.profile(provider, model, levels);
    }

    /** Resolve a fresh request without mutating another project's shared connection. */
    public String parametersFor(Project project, AIConnection connection) {
        String raw = connection.getCustomParameters();
        if (connection.getProviderKey() == null || connection.getAiModel() == null) return raw;
        try {
            Map<String, String> workspace = null;
            if (workspaces != null && project.getWorkspace() != null && project.getWorkspace().getId() != null) {
                workspace = workspaces.findById(project.getWorkspace().getId())
                        .map(w -> w.getReasoningEffort()).orElse(null);
            }
            var profile = profile(connection.getProviderKey(), connection.getAiModel());
            var effective = ReasoningPolicy.resolve(profile, workspace, connection.getReasoningEffort(), project.getReasoningEffort());
            if (effective.isEmpty() && connection.getProviderKey() != AIProviderKey.OPENROUTER) return raw;
            ObjectNode parameters = raw == null || raw.isBlank() ? JSON.createObjectNode() : (ObjectNode) JSON.readTree(raw);
            parameters.set("codecrow_reasoning", JSON.valueToTree(effective));
            return JSON.writeValueAsString(parameters);
        } catch (Exception error) {
            LOG.warn("Using existing provider settings because reasoning preferences are unavailable ({})",
                    error.getClass().getSimpleName());
            return raw;
        }
    }

    public AIConnection resolve(Project project) {
        return project.getAiBinding() == null ? null : project.getAiBinding().getAiConnection();
    }

    public boolean isConfigured(Project project) { return project.getAiBinding() != null; }

    public boolean allowEnvironmentFallback(Project project) { return true; }
}
