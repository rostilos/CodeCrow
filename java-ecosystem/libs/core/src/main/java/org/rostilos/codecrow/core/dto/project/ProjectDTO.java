package org.rostilos.codecrow.core.dto.project;

import org.rostilos.codecrow.core.model.branch.Branch;
import org.rostilos.codecrow.core.model.project.Project;
import org.rostilos.codecrow.core.model.project.config.CommentCommandsConfig;
import org.rostilos.codecrow.core.model.project.config.ProjectConfig;
import org.rostilos.codecrow.core.model.project.config.ProjectRulesConfig;
import org.rostilos.codecrow.core.model.project.config.QaAutoDocConfig;
import org.rostilos.codecrow.core.model.project.config.RagConfig;
import org.rostilos.codecrow.core.model.project.config.TaskManagementConfig;
import org.rostilos.codecrow.core.model.vcs.VcsConnection;
import org.rostilos.codecrow.core.model.vcs.VcsRepoInfo;
import org.rostilos.codecrow.core.model.vcs.config.gitlab.GitLabConfig;

import java.time.OffsetDateTime;
import java.util.List;

public record ProjectDTO(
        Long id,
        String name,
        String description,
        boolean isActive,
        Long vcsConnectionId,
        String vcsConnectionType,
        String vcsProvider,
        String vcsBaseUrl,
        String projectVcsWorkspace,
        String projectVcsRepoSlug,
        Long aiConnectionId,
        String aiConnectionName,
        OffsetDateTime lastAnalysisAt,
        String namespace,
        String mainBranch,
        String defaultBranch, // Deprecated: use mainBranch. Kept for backward compatibility.
        Long defaultBranchId,
        DefaultBranchStats defaultBranchStats,
        RagConfigDTO ragConfig,
        Boolean prAnalysisEnabled,
        Boolean branchAnalysisEnabled,
        String installationMethod,
        CommentCommandsConfigDTO commentCommandsConfig,
        Boolean webhooksConfigured,
        Long qualityGateId,
        Integer maxAnalysisTokenLimit,
        Boolean useMcpTools,
        Boolean taskContextAnalysisEnabled,
        String projectType,
        String sourceRoot,
        ProjectRulesConfigDTO projectRulesConfig,
        TaskManagementConfigDTO taskManagementConfig,
        QaAutoDocConfigDTO qaAutoDocConfig,
        java.util.Map<String, Boolean> reviewChecks) {
    public static ProjectDTO fromProject(Project project) {
        return fromProject(project, null);
    }

    public static ProjectDTO fromProject(Project project, OffsetDateTime lastAnalysisAt) {
        Long vcsConnectionId = null;
        String vcsConnectionType = null;
        String vcsProvider = null;
        String vcsBaseUrl = null;
        String vcsWorkspace = null;
        String repoSlug = null;

        // Use unified method to get VCS info (prefers VcsRepoBinding over legacy
        // vcsBinding)
        VcsRepoInfo vcsInfo = project.getEffectiveVcsRepoInfo();
        if (vcsInfo != null) {
            VcsConnection conn = vcsInfo.getVcsConnection();
            if (conn != null) {
                vcsConnectionId = conn.getId();
                if (conn.getConnectionType() != null) {
                    vcsConnectionType = conn.getConnectionType().name();
                }
                if (conn.getProviderType() != null) {
                    vcsProvider = conn.getProviderType().name();
                    if (conn.getProviderType() == org.rostilos.codecrow.core.model.vcs.EVcsProvider.GITLAB) {
                        vcsBaseUrl = conn.getConfiguration() instanceof GitLabConfig gitLabConfig
                                ? gitLabConfig.effectiveBaseUrl()
                                : GitLabConfig.DEFAULT_BASE_URL;
                    }
                }
            }
            vcsWorkspace = vcsInfo.getRepoWorkspace();
            repoSlug = vcsInfo.getRepoSlug();
        }

        Long aiConnectionId = null;
        String aiConnectionName = null;
        if (project.getAiBinding() != null && project.getAiBinding().getAiConnection() != null) {
            var connection = project.getAiBinding().getAiConnection();
            if (project.getWorkspace() != null && project.getWorkspace().getId() != null
                    && connection.getWorkspace() != null
                    && project.getWorkspace().getId().equals(connection.getWorkspace().getId())) {
                aiConnectionId = connection.getId();
                aiConnectionName = connection.getName() == null || connection.getName().isBlank()
                        ? connection.getAiModel() : connection.getName();
            }
        }

        Long defaultBranchId = null;
        String defaultBranch = null;
        DefaultBranchStats stats = null;
        if (project.getDefaultBranch() != null) {
            Branch branch = project.getDefaultBranch();
            defaultBranchId = branch.getId();
            defaultBranch = branch.getBranchName();

            stats = new DefaultBranchStats(
                    branch.getBranchName(),
                    branch.getTotalIssues(),
                    branch.getHighSeverityCount(),
                    branch.getMediumSeverityCount(),
                    branch.getLowSeverityCount(),
                    branch.getResolvedCount());
        }

        String mainBranch = null;
        RagConfigDTO ragConfigDTO = null;
        // Use entity-level settings as default, then override from config if present
        Boolean prAnalysisEnabled = project.isPrAnalysisEnabled();
        Boolean branchAnalysisEnabled = project.isBranchAnalysisEnabled();
        String installationMethod = null;
        Boolean useMcpTools = ProjectConfig.DEFAULT_USE_MCP_TOOLS;
        Boolean taskContextAnalysisEnabled = true;

        ProjectConfig config = project.getConfiguration();
        if (config != null) {
            mainBranch = config.mainBranch();

            if (config.ragConfig() != null) {
                RagConfig rc = config.ragConfig();
                ragConfigDTO = new RagConfigDTO(
                        rc.enabled(),
                        rc.branch(),
                        rc.includePatterns(),
                        rc.excludePatterns(),
                        rc.branchPatterns());
            }
            if (config.prAnalysisEnabled() != null) {
                prAnalysisEnabled = config.prAnalysisEnabled();
            }
            if (config.branchAnalysisEnabled() != null) {
                branchAnalysisEnabled = config.branchAnalysisEnabled();
            }
            if (config.installationMethod() != null) {
                installationMethod = config.installationMethod().name();
            }
            useMcpTools = config.useMcpTools();
            taskContextAnalysisEnabled = config.isTaskContextAnalysisEnabled();
        }

        CommentCommandsConfigDTO commentCommandsConfigDTO = null;
        if (config != null) {
            commentCommandsConfigDTO = CommentCommandsConfigDTO.fromConfig(config.getCommentCommandsConfig());
        }

        // Get webhooksConfigured from VcsRepoBinding
        Boolean webhooksConfigured = null;
        if (project.getVcsRepoBinding() != null) {
            webhooksConfigured = project.getVcsRepoBinding().isWebhooksConfigured();
        }

        // Get maxAnalysisTokenLimit from config
        Integer maxAnalysisTokenLimit = config != null ? config.maxAnalysisTokenLimit()
                : ProjectConfig.DEFAULT_MAX_ANALYSIS_TOKEN_LIMIT;

        // Get project rules config
        ProjectRulesConfigDTO projectRulesConfigDTO = null;
        if (config != null && config.projectRules() != null) {
            projectRulesConfigDTO = ProjectRulesConfigDTO.fromConfig(config.projectRules());
        }

        // Get QA auto-doc config
        TaskManagementConfigDTO taskManagementConfigDTO = null;
        if (config != null) {
            taskManagementConfigDTO = TaskManagementConfigDTO.fromConfig(config.getTaskManagementConfig());
        }

        QaAutoDocConfigDTO qaAutoDocConfigDTO = null;
        if (config != null && config.qaAutoDoc() != null) {
            qaAutoDocConfigDTO = QaAutoDocConfigDTO.fromConfig(config.qaAutoDoc());
        }

        return new ProjectDTO(
                project.getId(),
                project.getName(),
                project.getDescription(),
                project.getIsActive(),
                vcsConnectionId,
                vcsConnectionType,
                vcsProvider,
                vcsBaseUrl,
                vcsWorkspace,
                repoSlug,
                aiConnectionId,
                aiConnectionName,
                lastAnalysisAt,
                project.getNamespace(),
                mainBranch,
                defaultBranch,
                defaultBranchId,
                stats,
                ragConfigDTO,
                prAnalysisEnabled,
                branchAnalysisEnabled,
                installationMethod,
                commentCommandsConfigDTO,
                webhooksConfigured,
                project.getQualityGate() != null ? project.getQualityGate().getId() : null,
                maxAnalysisTokenLimit,
                useMcpTools,
                taskContextAnalysisEnabled,
                config != null ? config.analysisProfile().projectType() : null,
                config != null ? config.analysisProfile().sourceRoot() : null,
                projectRulesConfigDTO,
                taskManagementConfigDTO,
                qaAutoDocConfigDTO,
                config != null ? config.reviewChecks() : java.util.Map.of());
    }

    public record DefaultBranchStats(
            String branchName,
            int totalIssues,
            int highSeverityCount,
            int mediumSeverityCount,
            int lowSeverityCount,
            int resolvedCount) {
    }

    public record RagConfigDTO(
            boolean enabled,
            String branch,
            java.util.List<String> includePatterns,
            java.util.List<String> excludePatterns,
            java.util.List<String> branchPatterns) {

        /**
         * Backward-compatible constructor without include patterns and multi-branch
         * fields.
         */
        public RagConfigDTO(boolean enabled, String branch, java.util.List<String> excludePatterns) {
            this(enabled, branch, null, excludePatterns, null);
        }

        public RagConfigDTO(boolean enabled, String branch, java.util.List<String> includePatterns,
                java.util.List<String> excludePatterns) {
            this(enabled, branch, includePatterns, excludePatterns, null);
        }
    }

    public record CommentCommandsConfigDTO(
            boolean enabled,
            Integer rateLimit,
            Integer rateLimitWindowMinutes,
            Boolean allowPublicRepoCommands,
            List<String> allowedCommands,
            String authorizationMode,
            Boolean allowPrAuthor) {
        public static CommentCommandsConfigDTO fromConfig(CommentCommandsConfig config) {
            if (config == null) {
                return new CommentCommandsConfigDTO(false, null, null, null, null, null, null);
            }
            String authMode = config.authorizationMode() != null
                    ? config.authorizationMode().name()
                    : CommentCommandsConfig.DEFAULT_AUTHORIZATION_MODE.name();
            return new CommentCommandsConfigDTO(
                    config.enabled(),
                    config.rateLimit(),
                    config.rateLimitWindowMinutes(),
                    config.allowPublicRepoCommands(),
                    config.allowedCommands(),
                    authMode,
                    config.allowPrAuthor());
        }
    }

    /**
     * DTO for project custom review rules configuration.
     */
    public record ProjectRulesConfigDTO(
            List<CustomRuleDTO> rules
    ) {
        public static ProjectRulesConfigDTO fromConfig(ProjectRulesConfig config) {
            if (config == null || config.rules() == null) {
                return new ProjectRulesConfigDTO(List.of());
            }
            List<CustomRuleDTO> ruleDTOs = config.rules().stream()
                    .map(r -> new CustomRuleDTO(
                            r.id(),
                            r.title(),
                            r.description(),
                            r.ruleType() != null ? r.ruleType().name() : "ENFORCE",
                            r.filePatterns(),
                            r.enabled(),
                            r.priority()
                    ))
                    .toList();
            return new ProjectRulesConfigDTO(ruleDTOs);
        }
    }

    public record CustomRuleDTO(
            String id,
            String title,
            String description,
            String ruleType,
            List<String> filePatterns,
            boolean enabled,
            int priority
    ) {}

    /**
     * DTO for project task-management binding and task key extraction.
     */
    public record TaskManagementConfigDTO(
            Long taskManagementConnectionId,
            String taskIdPattern,
            String taskIdSource
    ) {
        public static TaskManagementConfigDTO fromConfig(TaskManagementConfig config) {
            if (config == null) {
                config = new TaskManagementConfig();
            }
            return new TaskManagementConfigDTO(
                    config.taskManagementConnectionId(),
                    config.effectiveTaskIdPattern(),
                    config.effectiveTaskIdSource().name()
            );
        }
    }

    /**
     * DTO for QA auto-documentation configuration.
     */
    public record QaAutoDocConfigDTO(
            boolean enabled,
            String templateMode,
            String customTemplate,
            String outputLanguage,
            QaAutoDocConfig.CommentVisibilityConfig commentVisibility
    ) {
        public static QaAutoDocConfigDTO fromConfig(QaAutoDocConfig config) {
            if (config == null) {
                return new QaAutoDocConfigDTO(false, null, null, null, null);
            }
            return new QaAutoDocConfigDTO(
                    config.enabled(),
                    config.templateMode() != null ? config.templateMode().name() : null,
                    config.customTemplate(),
                    config.outputLanguage(),
                    config.commentVisibility()
            );
        }
    }
}
