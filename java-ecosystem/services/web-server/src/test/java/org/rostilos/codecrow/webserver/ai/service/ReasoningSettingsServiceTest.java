package org.rostilos.codecrow.webserver.ai.service;

import org.junit.jupiter.api.Test;
import org.rostilos.codecrow.core.model.project.Project;
import org.rostilos.codecrow.core.model.workspace.Workspace;
import org.rostilos.codecrow.core.persistence.repository.ai.AiConnectionRepository;
import org.rostilos.codecrow.core.persistence.repository.project.ProjectRepository;
import org.rostilos.codecrow.core.persistence.repository.workspace.WorkspaceRepository;
import org.rostilos.codecrow.core.service.AIConnectionResolver;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ReasoningSettingsServiceTest {
    private final WorkspaceRepository workspaces = mock(WorkspaceRepository.class);
    private final AiConnectionRepository connections = mock(AiConnectionRepository.class);
    private final ProjectRepository projects = mock(ProjectRepository.class);
    private final ReasoningSettingsService service = new ReasoningSettingsService(
            workspaces, connections, projects, new AIConnectionResolver());

    @Test void checksWorkspaceForBothReadAndWriteAndRejectsAmbiguousTargets() {
        var workspace = mock(Workspace.class);
        when(workspaces.findBySlug("alpha")).thenReturn(Optional.of(workspace));
        when(workspace.getId()).thenReturn(9L);
        assertThatThrownBy(() -> service.get("alpha",42L,null)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.save("alpha",null,42L,Map.of("all","low"))).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.save("alpha",1L,42L,Map.of())).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.save("alpha",null,null,Map.of("all","unknown"))).isInstanceOf(ResponseStatusException.class);
        verify(projects).findByWorkspaceIdAndId(9L,42L);
        verify(connections).findByWorkspace_IdAndId(9L,42L);
        verify(workspace,never()).setReasoningEffort(any());
    }

    @Test void emptyMapRemovesOnlyTheTargetOverride() {
        var workspace = mock(Workspace.class);
        var project = new Project();
        when(workspaces.findBySlug("alpha")).thenReturn(Optional.of(workspace));
        when(workspace.getId()).thenReturn(9L);
        when(workspace.getReasoningEffort()).thenReturn(Map.of("all","high"));
        when(projects.findByWorkspaceIdAndId(9L,42L)).thenReturn(Optional.of(project));
        assertThat(service.save("alpha",null,42L,Map.of("all","low","verification","auto")).effective())
            .containsEntry("verification","xhigh").containsEntry("planning","low");
        assertThat(service.save("alpha",null,42L,Map.of()).effective())
            .containsEntry("verification","high").containsEntry("planning","high");
        assertThat(project.getReasoningEffort()).isEmpty();
        verify(workspace,never()).setReasoningEffort(any());
    }
}
