package org.rostilos.codecrow.core.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.rostilos.codecrow.core.model.ai.*;
import org.rostilos.codecrow.core.model.project.Project;
import org.rostilos.codecrow.core.model.workspace.Workspace;
import org.rostilos.codecrow.core.persistence.repository.ai.LlmModelRepository;
import org.rostilos.codecrow.core.persistence.repository.workspace.WorkspaceRepository;

import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ReasoningPolicyTest {
    @Test void levelsFollowProviderFamilyAndCatalog() {
        var profile = ReasoningPolicy.profile(AIProviderKey.GOOGLE_VERTEX, "publishers/google/models/gemini-3-pro-preview", null);
        assertThat(profile.levels()).containsExactly("low","high");
        assertThat(profile.defaults()).containsEntry("planning","low").containsEntry("verification","high");
        assertThat(ReasoningPolicy.profile(AIProviderKey.OPENAI, "gpt-4o", null).levels()).isEmpty();
        assertThat(ReasoningPolicy.profile(AIProviderKey.ANTHROPIC,"claude-opus-4-6",null).levels()).contains("max");
        var synced = ReasoningPolicy.profile(AIProviderKey.OPENROUTER,"vendor/new", List.of("high","experimental","medium"));
        assertThat(synced.levels()).containsExactly("medium","high");
        assertThat(synced.defaults()).containsEntry("planning","medium").containsEntry("verification","high");
        assertThat(ReasoningPolicy.valid(Map.of("invalid","low"))).isFalse();
        assertThat(ReasoningPolicy.valid(Map.of("all","arbitrary"))).isFalse();
    }

    @Test void resolutionIsPerProjectAndPreservesRoutingAndConnection() throws Exception {
        var resolver = new AIConnectionResolver();
        var catalog = mock(LlmModelRepository.class);
        var workspaces = mock(WorkspaceRepository.class);
        resolver.repositories(catalog,workspaces);
        var workspace = mock(Workspace.class);
        when(workspace.getId()).thenReturn(123L);
        when(workspace.getReasoningEffort()).thenReturn(Map.of("all","high"));
        when(workspaces.findById(123L)).thenReturn(Optional.of(workspace));
        var conn = new AIConnection();
        conn.setProviderKey(AIProviderKey.OPENROUTER);
        conn.setAiModel("vendor/new");
        conn.setReasoningEffort(Map.of("verification","max"));
        String raw = "{\"extra_body\":{\"provider\":{\"only\":[\"route\"]}}}";
        conn.setCustomParameters(raw);
        var model = new LlmModel();
        model.setReasoningLevels(List.of("low","medium","high","max"));
        when(catalog.findByProviderKeyAndModelId(AIProviderKey.OPENROUTER, "vendor/new")).thenReturn(Optional.of(model));
        var project = mock(Project.class);
        when(project.getWorkspace()).thenReturn(workspace);
        when(project.getReasoningEffort()).thenReturn(Map.of("planning","auto","command","medium"));
        var json = new ObjectMapper();
        var params = json.readTree(resolver.parametersFor(project,conn));
        assertThat(params.at("/codecrow_reasoning/planning").asText()).isEqualTo("low");
        assertThat(params.at("/codecrow_reasoning/command").asText()).isEqualTo("medium");
        assertThat(params.at("/codecrow_reasoning/exploration").asText()).isEqualTo("high");
        assertThat(params.at("/codecrow_reasoning/verification").asText()).isEqualTo("max");
        assertThat(params.at("/extra_body/provider/only/0").asText()).isEqualTo("route");
        assertThat(conn.getCustomParameters()).isEqualTo(raw);
        when(project.getReasoningEffort()).thenReturn(Map.of("all","low"));
        assertThat(json.readTree(resolver.parametersFor(project,conn)).at("/codecrow_reasoning/verification").asText()).isEqualTo("low");
    }

    @Test void compatibleProviderOnlyUsesManualPreferences() {
        var resolver = new AIConnectionResolver();
        var catalog = mock(LlmModelRepository.class);
        resolver.repositories(catalog, mock(WorkspaceRepository.class));
        var conn = new AIConnection();
        conn.setProviderKey(AIProviderKey.OPENAI_COMPATIBLE);
        conn.setAiModel("gpt-5.2");
        var project = new Project();
        assertThat(resolver.parametersFor(project,conn)).isNull();
        conn.setReasoningEffort(Map.of("exploration","xhigh"));
        assertThat(resolver.parametersFor(project,conn)).isEqualTo("{\"codecrow_reasoning\":{\"exploration\":\"xhigh\"}}");
        verifyNoInteractions(catalog);
    }
}
