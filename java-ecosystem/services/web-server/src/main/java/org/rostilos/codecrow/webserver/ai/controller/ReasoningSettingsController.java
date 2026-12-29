package org.rostilos.codecrow.webserver.ai.controller;

import org.rostilos.codecrow.security.annotations.HasOwnerOrAdminRights;
import org.rostilos.codecrow.webserver.ai.service.ReasoningSettingsService;
import org.rostilos.codecrow.webserver.ai.service.ReasoningSettingsService.Settings;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/{workspaceSlug}/ai/reasoning")
public class ReasoningSettingsController {
    private final ReasoningSettingsService service;

    public ReasoningSettingsController(ReasoningSettingsService service) {
        this.service = service;
    }

    @GetMapping
    @HasOwnerOrAdminRights
    public Settings get(@PathVariable String workspaceSlug, @RequestParam(required = false) Long connectionId,
                        @RequestParam(required = false) Long projectId) {
        return service.get(workspaceSlug, connectionId, projectId);
    }

    @PutMapping
    @HasOwnerOrAdminRights
    public Settings save(@PathVariable String workspaceSlug, @RequestParam(required = false) Long connectionId,
                         @RequestParam(required = false) Long projectId, @RequestBody Map<String, String> overrides) {
        return service.save(workspaceSlug, connectionId, projectId, overrides);
    }
}
