package org.rostilos.codecrow.core.model.ai;

import java.util.Map;
import org.hibernate.type.SqlTypes;
import org.hibernate.annotations.JdbcTypeCode;
import java.time.OffsetDateTime;

import com.fasterxml.jackson.annotation.JsonBackReference;
import jakarta.persistence.*;
import org.rostilos.codecrow.core.model.workspace.Workspace;

@Entity
@Table(name = "ai_connection")
public class AIConnection {

    @Id
    @GeneratedValue
    @Column(nullable = false, updatable = false)
    private Long id;
    
    @Column(name = "name", length = 128)
    private String name;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "workspace_id", nullable = false)
    @JsonBackReference
    private Workspace workspace;

    @Enumerated(EnumType.STRING)
    @Column(name = "provider_key", nullable = false, length = 32)
    private AIProviderKey providerKey;

    @Column(name = "ai_model", length = 256)
    private String aiModel;

    @Column(name = "base_url", length = 512)
    private String baseUrl;

    @Column(name = "custom_parameters", columnDefinition = "TEXT")
    private String customParameters;

    @Column(name = "api_key_encrypted", nullable = false, columnDefinition = "TEXT")
    private String apiKeyEncrypted;

    @Column(name = "created_at", nullable = false, updatable = false)
    private final OffsetDateTime createdAt = OffsetDateTime.now();

    @Column(name = "updated_at", nullable = false)
    private OffsetDateTime updatedAt = OffsetDateTime.now();

    @PreUpdate
    public void onUpdate() {
        this.updatedAt = OffsetDateTime.now();
    }

    public Long getId() {
        return id;
    }
    
    public String getName() {
        return name;
    }
    
    public void setName(String name) {
        this.name = name;
    }

    public Workspace getWorkspace() {
        return workspace;
    }

    public void setWorkspace(Workspace workspace) {
        this.workspace = workspace;
    }

    public AIProviderKey getProviderKey() {
        return providerKey;
    }

    public void setProviderKey(AIProviderKey providerKey) {
        this.providerKey = providerKey;
    }

    public String getAiModel() {
        return aiModel;
    }

    public void setAiModel(String aiModel) {
        this.aiModel = aiModel;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String getCustomParameters() {
        return customParameters;
    }

    public void setCustomParameters(String customParameters) {
        this.customParameters = customParameters;
    }

    public String getApiKeyEncrypted() {
        return apiKeyEncrypted;
    }

    public void setApiKeyEncrypted(String apiKeyEncrypted) {
        this.apiKeyEncrypted = apiKeyEncrypted;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }

    public OffsetDateTime getUpdatedAt() {
        return updatedAt;
    }

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "reasoning_effort", columnDefinition = "jsonb")
    private Map<String, String> reasoningEffort;

    public Map<String, String> getReasoningEffort() { return reasoningEffort; }
    public void setReasoningEffort(Map<String, String> value) { reasoningEffort = value; }
}
