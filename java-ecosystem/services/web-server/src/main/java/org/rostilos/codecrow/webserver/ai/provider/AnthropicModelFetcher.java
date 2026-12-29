package org.rostilos.codecrow.webserver.ai.provider;

import com.fasterxml.jackson.databind.JsonNode;
import org.rostilos.codecrow.core.model.ai.ReasoningPolicy;
import org.rostilos.codecrow.core.model.ai.AIProviderKey;
import org.rostilos.codecrow.core.model.ai.LlmModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import org.rostilos.codecrow.core.service.SiteSettingsProvider;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@Component
public class AnthropicModelFetcher implements LlmModelFetcher {

    private static final Logger logger = LoggerFactory.getLogger(AnthropicModelFetcher.class);

    // Anthropic models with tool support and their context windows
    // Offline fallback when the site has no Anthropic sync credential.
    private static final List<AnthropicModelInfo> ANTHROPIC_MODELS = List.of(
            // Claude 4.5 family (latest)
            new AnthropicModelInfo("claude-opus-4-5-20260115", "Claude Opus 4.5", 200000, true),
            new AnthropicModelInfo("claude-sonnet-4-5-20260110", "Claude Sonnet 4.5", 200000, true),
            
            // Claude 4 family
            new AnthropicModelInfo("claude-sonnet-4-20250514", "Claude Sonnet 4", 200000, true),
            new AnthropicModelInfo("claude-opus-4-20250514", "Claude Opus 4", 200000, true),
            
            // Claude 3.5 family
            new AnthropicModelInfo("claude-3-5-sonnet-20241022", "Claude 3.5 Sonnet (Oct 2024)", 200000, true),
            new AnthropicModelInfo("claude-3-5-haiku-20241022", "Claude 3.5 Haiku (Oct 2024)", 200000, true),
            
            // Claude 3 family
            new AnthropicModelInfo("claude-3-opus-20240229", "Claude 3 Opus", 200000, true),
            new AnthropicModelInfo("claude-3-sonnet-20240229", "Claude 3 Sonnet", 200000, true),
            new AnthropicModelInfo("claude-3-haiku-20240307", "Claude 3 Haiku", 200000, true),
            
            // Latest aliases
            new AnthropicModelInfo("claude-opus-4-5-latest", "Claude Opus 4.5 (Latest)", 200000, true),
            new AnthropicModelInfo("claude-sonnet-4-5-latest", "Claude Sonnet 4.5 (Latest)", 200000, true),
            new AnthropicModelInfo("claude-sonnet-4-latest", "Claude Sonnet 4 (Latest)", 200000, true),
            new AnthropicModelInfo("claude-3-5-sonnet-latest", "Claude 3.5 Sonnet (Latest)", 200000, true)
    );

    private final RestTemplate restTemplate;
    private final SiteSettingsProvider siteSettingsProvider;

    public AnthropicModelFetcher(RestTemplate restTemplate, SiteSettingsProvider siteSettingsProvider) {
        this.restTemplate = restTemplate;
        this.siteSettingsProvider = siteSettingsProvider;
    }

    @Override
    public AIProviderKey getProviderKey() {
        return AIProviderKey.ANTHROPIC;
    }

    @Override
    public boolean isConfigured() {
        return true;
    }

    @Override
    public List<LlmModel> fetchModels(int minContextWindow) {
        List<LlmModel> models = new ArrayList<>();
        OffsetDateTime now = OffsetDateTime.now();

        var settings = siteSettingsProvider.getLlmSyncSettings();
        String key = settings == null ? null : settings.anthropicApiKey();
        if (key != null && !key.isBlank()) return fetchCatalog(key, minContextWindow);

        for (AnthropicModelInfo modelInfo : ANTHROPIC_MODELS) {
            if (modelInfo.contextWindow < minContextWindow) {
                continue;
            }

            if (!modelInfo.supportsTools) {
                continue;
            }

            LlmModel llmModel = new LlmModel();
            llmModel.setProviderKey(AIProviderKey.ANTHROPIC);
            llmModel.setModelId(modelInfo.modelId);
            llmModel.setDisplayName(modelInfo.displayName);
            llmModel.setContextWindow(modelInfo.contextWindow);
            llmModel.setSupportsTools(true);
            llmModel.setLastSyncedAt(now);

            models.add(llmModel);
        }

        logger.info("Loaded {} Anthropic models from static list", models.size());
        return models;
    }

    private List<LlmModel> fetchCatalog(String key, int minContextWindow) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("x-api-key", key);
        headers.set("anthropic-version", "2023-06-01");
        List<LlmModel> models = new ArrayList<>();
        Set<String> cursors = new java.util.HashSet<>();
        String cursor = null;
        do {
            String url = "https://api.anthropic.com/v1/models?limit=1000";
            var response = restTemplate.exchange(cursor == null ? url : url + "&after_id={cursor}",
                    HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class, cursor);
            JsonNode page = response.getBody();
            if (page == null || !page.path("data").isArray())
                throw new IllegalStateException("Missing Anthropic model catalogue");
            for (JsonNode row : page.path("data")) {
                String id = row.path("id").asText("");
                int context = row.path("max_input_tokens").asInt(0);
                if (!id.startsWith("claude-") || context < minContextWindow) continue;
                LlmModel model = new LlmModel();
                model.setModelId(id);
                model.setDisplayName(row.path("display_name").asText(id));
                model.setProviderKey(AIProviderKey.ANTHROPIC);
                model.setContextWindow(context);
                model.setSupportsTools(true);
                model.setLastSyncedAt(OffsetDateTime.now());
                JsonNode effort = row.path("capabilities").path("effort");
                if (effort.isObject()) {
                    var levels = ReasoningPolicy.LEVELS.stream()
                            .filter(l -> effort.path(l).path("supported").asBoolean()).toList();
                    if (!levels.isEmpty() || !effort.path("supported").asBoolean(true))
                        model.setReasoningLevels(levels);
                }
                models.add(model);
            }
            cursor = page.path("has_more").asBoolean() ? page.path("last_id").asText("") : null;
            if (cursor != null && (cursor.isBlank() || !cursors.add(cursor)))
                throw new IllegalStateException("Invalid Anthropic model cursor");
        } while (cursor != null);
        if (models.isEmpty()) throw new IllegalStateException("No compatible Anthropic models returned");
        return models;
    }

    private record AnthropicModelInfo(
            String modelId,
            String displayName,
            int contextWindow,
            boolean supportsTools
    ) {}
}
