package org.rostilos.codecrow.platformmcp.tool.impl;

import org.junit.jupiter.api.Test;
import org.rostilos.codecrow.platformmcp.service.PlatformApiService;

import java.util.Map;
import java.util.HashMap;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class GetChangedAreasToolTest {
    @Test
    void askAdapterSendsNullForOmittedOptionalArguments() throws Exception {
        var api = mock(PlatformApiService.class);
        var args = new HashMap<String, Object>();
        args.put("prNumber", 42);
        args.put("prVersion", null);
        args.put("offset", null);
        new GetChangedAreasTool(api).execute(args);
        verify(api).getChangedAreas(42, null, 0);
    }

    @Test
    void onlyPassesPrVersionAndOffsetToTheBoundProject() throws Exception {
        var api = mock(PlatformApiService.class);
        var tool = new GetChangedAreasTool(api);
        var graph = Map.<String, Object>of("available", true, "prVersion", 3, "nextOffset", 20);
        when(api.getChangedAreas(42, null, 0)).thenReturn(graph);
        when(api.getChangedAreas(42, 3, 20)).thenReturn(null);
        assertThat(tool.execute(Map.of("projectId", 999, "prNumber", 42))).isEqualTo(graph);
        assertThat(tool.execute(Map.of("prNumber", 42, "prVersion", 3, "offset", 20)))
                .isEqualTo(Map.of("available", false, "prNumber", 42L, "diagnostic", "Review not found"));
        assertThatThrownBy(() -> tool.execute(Map.of("prNumber", "42?projectId=99")))
                .isInstanceOf(IllegalArgumentException.class);
        verify(api).getChangedAreas(42, null, 0);
        verify(api).getChangedAreas(42, 3, 20);
        verifyNoMoreInteractions(api);
    }
}
