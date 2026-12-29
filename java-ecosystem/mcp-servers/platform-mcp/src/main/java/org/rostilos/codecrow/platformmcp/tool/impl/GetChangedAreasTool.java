package org.rostilos.codecrow.platformmcp.tool.impl;

import org.rostilos.codecrow.platformmcp.service.PlatformApiService;
import org.rostilos.codecrow.platformmcp.tool.PlatformTool;

import java.io.IOException;
import java.util.Map;

public class GetChangedAreasTool implements PlatformTool {
    public static final String DESCRIPTION = "Read the saved PR graph of changed areas, files, symbols and links. "
            + "Use prVersion for a specific review or omit for latest. Continue with the returned prVersion and nextOffset "
            + "as offset. Check coverage and distinguish inferred links from indexed evidence.";
    private final PlatformApiService api;

    public GetChangedAreasTool() {
        this(null);
    }

    GetChangedAreasTool(PlatformApiService api) {
        this.api = api;
    }

    @Override public String getName() { return "getChangedAreas"; }
    @Override public String getDescription() { return DESCRIPTION; }

    @Override
    public Object execute(Map<String, Object> arguments) throws IOException {
        long pr = Long.parseLong(String.valueOf(arguments.get("prNumber")));
        Integer version = arguments.get("prVersion") == null ? null : Integer.valueOf(arguments.get("prVersion").toString());
        int offset = arguments.get("offset") == null ? 0 : Integer.parseInt(arguments.get("offset").toString());
        if (pr < 1 || (version != null && version < 1) || offset < 0) {
            throw new IllegalArgumentException("Expected a positive PR number and version, and a non-negative offset");
        }
        var service = api == null ? PlatformApiService.getInstance() : api;
        var result = service.getChangedAreas(pr, version, offset);
        return result != null ? result : Map.of("available", false, "prNumber", pr, "diagnostic", "Review not found");
    }
}
