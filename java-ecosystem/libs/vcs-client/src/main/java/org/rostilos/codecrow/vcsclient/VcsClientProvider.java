package org.rostilos.codecrow.vcsclient;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Jwts;
import okhttp3.FormBody;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.rostilos.codecrow.core.model.vcs.BitbucketConnectInstallation;
import org.rostilos.codecrow.core.model.vcs.EVcsConnectionType;
import org.rostilos.codecrow.core.model.vcs.EVcsProvider;
import org.rostilos.codecrow.core.model.vcs.VcsConnection;
import org.rostilos.codecrow.core.persistence.repository.vcs.BitbucketConnectInstallationRepository;
import org.rostilos.codecrow.core.persistence.repository.vcs.VcsConnectionRepository;
import org.rostilos.codecrow.core.service.SiteSettingsProvider;
import org.rostilos.codecrow.security.oauth.TokenEncryptionService;
import org.rostilos.codecrow.vcsclient.bitbucket.cloud.BitbucketCloudClient;
import org.rostilos.codecrow.vcsclient.github.GitHubClient;
import org.rostilos.codecrow.vcsclient.gitlab.GitLabClient;
import org.rostilos.codecrow.vcsclient.gitlab.GitLabClientFactory;
import org.rostilos.codecrow.vcsclient.gitlab.GitLabOAuthProvider;
import org.rostilos.codecrow.vcsclient.gitlab.GitLabOAuthTokens;
import org.rostilos.codecrow.vcsclient.utils.VcsConnectionCredentialsExtractor;
import org.rostilos.codecrow.vcsclient.utils.VcsConnectionCredentialsExtractor.VcsConnectionCredentials;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.SecretKey;
import io.jsonwebtoken.security.Keys;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Unified VCS Client Provider.
 * 
 * This service provides authorized VCS clients for any provider and connection type.
 * It handles:
 * - OAuth2 bearer tokens (APP connections)
 * - OAuth Consumer credentials (OAUTH_MANUAL connections)
 * - Token refresh when needed
 * 
 * Usage:
 *   VcsClient client = vcsClientProvider.getClient(connectionId);
 *   // or
 *   VcsClient client = vcsClientProvider.getClient(connection);
 */
@Service
public class VcsClientProvider {
    
    private static final Logger log = LoggerFactory.getLogger(VcsClientProvider.class);
    private static final String BITBUCKET_TOKEN_URL = "https://bitbucket.org/site/oauth2/access_token";
    private static final MediaType FORM_MEDIA_TYPE = MediaType.parse("application/x-www-form-urlencoded");
    private static final ObjectMapper objectMapper = new ObjectMapper();

    /** Cached authorized transport entry + creation timestamp. */
    private record CachedTransport(AuthorizedVcsTransport transport, Instant createdAt) {}

    /** TTL for cached HTTP clients (2 minutes). */
    private static final long CLIENT_CACHE_TTL_SECONDS = 120;

    /** Per-connection authorized transport cache (connection-id → transport). */
    private final ConcurrentHashMap<Long, CachedTransport> transportCache = new ConcurrentHashMap<>();

    @org.springframework.beans.factory.annotation.Autowired
    private VcsRateLimits rateLimits = new VcsRateLimits();

    private final ThreadLocal<RepositoryScope> repositoryScope = new ThreadLocal<>();

    public RepositoryScope openRepositoryScope() {
        var scope = new RepositoryScope(repositoryScope.get());
        repositoryScope.set(scope);
        return scope;
    }

    /** Repository data must never enter the shared HTTP transport cache. */
    public final class RepositoryScope implements AutoCloseable {
        private final RepositoryScope previous;
        private final Map<Object, BitbucketCloudClient.GitScope> stores = new HashMap<>();

        private RepositoryScope(RepositoryScope previous) {
            this.previous = previous;
        }

        private BitbucketCloudClient.GitScope store(VcsConnection connection) {
            Object key = connection.getId() == null ? connection : List.of(
                    connection.getWorkspace() == null ? "unknown" : String.valueOf(connection.getWorkspace().getId()),
                    connection.getId());
            return stores.computeIfAbsent(key, ignored -> new BitbucketCloudClient.GitScope());
        }

        @Override
        public void close() {
            if (previous == null) repositoryScope.remove();
            else repositoryScope.set(previous);
            stores.values().forEach(BitbucketCloudClient.GitScope::close);
        }
    }

    private final VcsConnectionRepository connectionRepository;
    private final BitbucketConnectInstallationRepository connectInstallationRepository;
    private final TokenEncryptionService encryptionService;
    private final HttpAuthorizedClientFactory httpClientFactory;
    private final VcsConnectionCredentialsExtractor credentialsExtractor;
    private final SiteSettingsProvider siteSettingsProvider;

    public VcsClientProvider(
            VcsConnectionRepository connectionRepository,
            BitbucketConnectInstallationRepository connectInstallationRepository,
            TokenEncryptionService encryptionService,
            HttpAuthorizedClientFactory httpClientFactory,
            SiteSettingsProvider siteSettingsProvider
    ) {
        this.connectionRepository = connectionRepository;
        this.connectInstallationRepository = connectInstallationRepository;
        this.encryptionService = encryptionService;
        this.httpClientFactory = httpClientFactory;
        this.credentialsExtractor = new VcsConnectionCredentialsExtractor(encryptionService);
        this.siteSettingsProvider = siteSettingsProvider;
    }


    /**
     * Get an authorized VCS client for the given connection entity.
     * Automatically refreshes token if needed for APP connections.
     * 
     * @param connection the VCS connection entity
     * @return authorized VcsClient
     * @throws VcsClientException if client creation fails
     */
    public VcsClient getClient(VcsConnection connection) {
        AuthorizedVcsTransport transport = getAuthorizedTransport(connection);
        return createVcsClient(connection, transport);
    }

    /**
     * Get an authorized OkHttpClient for the given connection entity.
     * Automatically refreshes token if needed for APP connections.
     * Use this when you already have the connection entity.
     * 
     * @param connection the VCS connection entity
     * @return authorized OkHttpClient
     */
    public OkHttpClient getHttpClient(VcsConnection connection) {
        return getAuthorizedTransport(connection).httpClient();
    }

    private AuthorizedVcsTransport getAuthorizedTransport(VcsConnection connection) {
        try {
            log.debug("getHttpClient called for connection: id={}, type={}, provider={}, hasRefreshToken={}, tokenExpiresAt={}", 
                    connection.getId(), 
                    connection.getConnectionType(), 
                    connection.getProviderType(),
                    connection.getRefreshToken() != null && !connection.getRefreshToken().isBlank(),
                    connection.getTokenExpiresAt());

            // Return cached client if still valid (avoids redundant token decrypt + client construction)
            Long connId = connection.getId();
            CachedTransport cached = connId != null ? transportCache.get(connId) : null;
            if (cached != null && Instant.now().isBefore(cached.createdAt().plusSeconds(CLIENT_CACHE_TTL_SECONDS))) {
                // Still within TTL — but check if a token refresh is needed first
                if (!needsTokenRefresh(connection)) {
                    log.debug("getHttpClient: returning cached client for connection={}", connId);
                    return cached.transport();
                }
                // Token needs refresh — evict and fall through
                transportCache.remove(connId);
            }

            // Refresh token if needed for APP connections
            VcsConnection activeConnection = ensureValidToken(connection);
            AuthorizedVcsTransport transport = createAuthorizedTransport(activeConnection);
            String apiHost = switch (activeConnection.getProviderType()) {
                case GITHUB -> "api.github.com";
                case BITBUCKET_CLOUD -> "api.bitbucket.org";
                case GITLAB -> java.net.URI.create(org.rostilos.codecrow.vcsclient.gitlab.GitLabConfig
                        .instanceBaseUrl(activeConnection)).getHost();
                default -> "";
            };
            transport = transport.withHttpClient(transport.httpClient().newBuilder().retryOnConnectionFailure(false)
                    .addNetworkInterceptor(new VcsRateLimitInterceptor(rateLimits, quotaIdentity(activeConnection),
                            apiHost, String.valueOf(activeConnection.getId())))
                    .build());

            // Cache the client
            if (connId != null) {
                transportCache.put(connId, new CachedTransport(transport, Instant.now()));
            }
            return transport;
        } catch (GeneralSecurityException e) {
            throw new VcsClientException("Failed to decrypt credentials for connection: " + connection.getId(), e);
        }
    }

    /**
     * Evict a connection's cached HTTP client.
     * Call this after token refresh to ensure the next call creates a fresh client.
     */
    public void evictCachedClient(Long connectionId) {
        if (connectionId != null) {
            transportCache.remove(connectionId);
        }
    }

    public static String quotaIdentity(VcsConnection connection) {
        String principal = connection.getInstallationId();
        if ((principal == null || principal.isBlank()) && connection.getProviderType() == EVcsProvider.GITHUB
                && (connection.getConnectionType() == EVcsConnectionType.APP
                || connection.getConnectionType() == EVcsConnectionType.GITHUB_APP)) {
            principal = connection.getExternalWorkspaceId();
        }
        if (principal == null || principal.isBlank()) principal = "connection-" + connection.getId();
        String instance = connection.getProviderType() == EVcsProvider.GITLAB
                ? org.rostilos.codecrow.vcsclient.gitlab.GitLabConfig.instanceBaseUrl(connection) : "cloud";
        String tenant = connection.getWorkspace() != null ? String.valueOf(connection.getWorkspace().getId()) : "unknown";
        String identity = tenant + ":" + connection.getProviderType() + ":" + instance + ":" + principal;
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(identity.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
    
    /**
     * Ensure the connection has a valid (non-expired) token.
     * Automatically refreshes tokens if they're about to expire.
     * Supports both APP and OAUTH_MANUAL connections with refresh tokens.
     * 
     * @param connection the VCS connection
     * @return the connection with valid tokens (may be refreshed)
     */
    private VcsConnection ensureValidToken(VcsConnection connection) {
        // Check if token needs refresh
        if (needsTokenRefresh(connection)) {
            log.info("Token for connection {} is expired or about to expire, refreshing...", connection.getId());
            return refreshToken(connection);
        }
        
        return connection;
    }
    
    /**
     * Check if a connection's token needs refresh.
     * 
     * @param connection the VCS connection
     * @return true if token is expired or will expire within 5 minutes
     */
    public boolean needsTokenRefresh(VcsConnection connection) {
        // Check if connection has a refresh token - required for token refresh
        if (connection.getRefreshToken() == null || connection.getRefreshToken().isBlank()) {
            // For APP connections without refresh token, check if it's a Connect App
            if (connection.getConnectionType() == EVcsConnectionType.APP) {
                // For Bitbucket Connect Apps, we can refresh using JWT (checked in refreshBitbucketConnection)
                // For GitHub Apps, we can refresh using the app credentials
                if (connection.getTokenExpiresAt() != null && 
                    connection.getTokenExpiresAt().isBefore(LocalDateTime.now().plusMinutes(5))) {
                    log.info("needsTokenRefresh: Connection {} (APP without refresh token) - token expired, needs refresh", 
                            connection.getId());
                    return true;
                }
            }
            log.debug("needsTokenRefresh: Connection {} has no refresh token, skipping refresh check", connection.getId());
            return false;
        }
        
        // If no expiration is set but we have a refresh token, assume token might be stale
        // This handles cases where tokenExpiresAt wasn't properly set during migration/import
        if (connection.getTokenExpiresAt() == null) {
            log.info("needsTokenRefresh: Connection {} has refresh token but no expiration time set, forcing refresh", 
                    connection.getId());
            return true;
        }
        
        // Refresh if token expires within 5 minutes
        boolean needsRefresh = connection.getTokenExpiresAt().isBefore(LocalDateTime.now().plusMinutes(5));
        if (needsRefresh) {
            log.info("needsTokenRefresh: Connection {} token expires at {}, needs refresh", 
                    connection.getId(), connection.getTokenExpiresAt());
        }
        return needsRefresh;
    }
    
    /**
     * Refresh the access token for a connection.
     * Handles both APP connections (Connect Apps, GitHub Apps) and OAUTH_MANUAL connections with refresh tokens.
     * 
     * @param connection the VCS connection
     * @return updated connection with new tokens
     * @throws VcsClientException if refresh fails
     */
    @Transactional(timeout = 30)  // 30 second timeout to prevent deadlocks
    public VcsConnection refreshToken(VcsConnection connection) {
        log.info("Refreshing access token for connection: {} (provider: {}, type: {})", 
                connection.getId(), connection.getProviderType(), connection.getConnectionType());
        
        // Evict cached client so the refreshed token is picked up
        evictCachedClient(connection.getId());
        
        try {
            return switch (connection.getProviderType()) {
                case BITBUCKET_CLOUD -> refreshBitbucketConnection(connection);
                case GITHUB -> refreshGitHubAppConnection(connection);
                case GITLAB -> refreshGitLabConnection(connection);
                default -> throw new VcsClientException("Token refresh not supported for provider: " + connection.getProviderType());
            };
        } catch (GeneralSecurityException e) {
            throw new VcsClientException("Failed to encrypt/decrypt tokens for connection: " + connection.getId(), e);
        } catch (IOException e) {
            throw new VcsClientException("Failed to refresh token for connection: " + connection.getId(), e);
        } catch (Exception e) {
            throw new VcsClientException("Failed to refresh token for connection: " + connection.getId(), e);
        }
    }
    
    /**
     * Refresh Bitbucket Cloud connection.
     * For Connect Apps (APP type without refresh token), uses JWT Bearer grant.
     * For OAuth apps with refresh token, uses standard refresh_token grant.
     */
    private VcsConnection refreshBitbucketConnection(VcsConnection connection) 
            throws GeneralSecurityException, IOException {
        
        // Check if this is a Connect App connection (linked to BitbucketConnectInstallation)
        Optional<BitbucketConnectInstallation> installationOpt = 
                connectInstallationRepository.findByVcsConnection_Id(connection.getId());
        
        if (installationOpt.isPresent()) {
            // Use JWT Bearer grant for Connect Apps
            return refreshBitbucketConnectAppConnection(connection, installationOpt.get());
        }
        
        // Standard OAuth refresh token flow
        if (connection.getRefreshToken() == null) {
            throw new VcsClientException("No refresh token available for connection: " + connection.getId());
        }
        
        String decryptedRefreshToken = encryptionService.decrypt(connection.getRefreshToken());
        TokenResponse newTokens = refreshBitbucketToken(decryptedRefreshToken);
        
        // Update connection with new tokens
        connection.setAccessToken(encryptionService.encrypt(newTokens.accessToken()));
        if (newTokens.refreshToken() != null) {
            connection.setRefreshToken(encryptionService.encrypt(newTokens.refreshToken()));
        }
        connection.setTokenExpiresAt(newTokens.expiresAt());
        connection = connectionRepository.save(connection);
        
        log.info("Successfully refreshed Bitbucket access token for connection: {}", connection.getId());
        return connection;
    }
    
    /**
     * Refresh Bitbucket Connect App connection using JWT Bearer grant.
     * Connect Apps use shared secret to create JWT and exchange for access token.
     */
    private VcsConnection refreshBitbucketConnectAppConnection(VcsConnection connection, 
            BitbucketConnectInstallation installation) throws GeneralSecurityException, IOException {
        
        String sharedSecret = installation.getSharedSecret();
        if (sharedSecret == null || sharedSecret.isBlank()) {
            throw new VcsClientException("No shared secret available for Connect App installation: " + 
                    installation.getClientKey());
        }
        
        // Decrypt the shared secret
        String decryptedSecret;
        try {
            decryptedSecret = encryptionService.decrypt(sharedSecret);
        } catch (Exception e) {
            // Shared secret might be stored unencrypted (old installation) - use as-is
            log.warn("Could not decrypt shared secret, using as stored: {}", e.getMessage());
            decryptedSecret = sharedSecret;
        }
        
        // Create JWT for authentication
        long now = System.currentTimeMillis() / 1000;
        SecretKey key = Keys.hmacShaKeyFor(decryptedSecret.getBytes(StandardCharsets.UTF_8));
        
        String jwt = Jwts.builder()
                .setIssuer(installation.getClientKey())
                .setSubject(installation.getClientKey())
                .setIssuedAt(new java.util.Date(now * 1000))
                .setExpiration(new java.util.Date((now + 180) * 1000)) // 3 minutes validity
                .signWith(key)
                .compact();
        
        log.debug("Created JWT for token exchange, iss: {}", installation.getClientKey());
        
        // Exchange JWT for access token using JWT Bearer grant
        OkHttpClient httpClient = new OkHttpClient();
        Request request = new Request.Builder()
                .url(BITBUCKET_TOKEN_URL)
                .addHeader("Authorization", "JWT " + jwt)
                .addHeader("Content-Type", "application/x-www-form-urlencoded")
                .post(RequestBody.create("grant_type=urn:bitbucket:oauth2:jwt", FORM_MEDIA_TYPE))
                .build();
        
        try (Response response = httpClient.newCall(request).execute()) {
            String responseBody = response.body() != null ? response.body().string() : "";
            
            if (!response.isSuccessful()) {
                log.error("Failed to get access token via JWT Bearer: {} - {}", response.code(), responseBody);
                throw new IOException("Failed to refresh Connect App token: " + response.code() + " - " + responseBody);
            }
            
            JsonNode json = objectMapper.readTree(responseBody);
            String accessToken = json.path("access_token").asText();
            int expiresIn = json.path("expires_in").asInt(3600);
            LocalDateTime expiresAt = LocalDateTime.now().plusSeconds(expiresIn);
            
            // Update connection with new token
            connection.setAccessToken(encryptionService.encrypt(accessToken));
            connection.setTokenExpiresAt(expiresAt);
            connection = connectionRepository.save(connection);
            
            // Also update the installation's cached token
            installation.setAccessToken(encryptionService.encrypt(accessToken));
            installation.setTokenExpiresAt(expiresAt);
            connectInstallationRepository.save(installation);
            
            log.info("Successfully refreshed Bitbucket Connect App token for connection: {}", connection.getId());
            return connection;
        }
    }
    
    /**
     * Refresh GitHub App connection using installation access token.
     * GitHub App installation tokens expire after 1 hour.
     */
    private VcsConnection refreshGitHubAppConnection(VcsConnection connection) throws Exception {
        String installationIdStr = connection.getInstallationId();
        if (installationIdStr == null || installationIdStr.isBlank()) {
            // Older GitHub App rows stored the installation ID in externalWorkspaceId.
            installationIdStr = connection.getExternalWorkspaceId();
        }
        if (installationIdStr == null || installationIdStr.isBlank()) {
            throw new VcsClientException("No installation ID found for GitHub App connection: " + connection.getId());
        }
        
        long installationId;
        try {
            installationId = Long.parseLong(installationIdStr);
        } catch (NumberFormatException e) {
            throw new VcsClientException("Invalid installation ID for connection: " + connection.getId());
        }
        
        // Use VCS credentials provider for GitHub App credentials
        String ghAppId = siteSettingsProvider.getGitHubSettings().appId();
        String ghPrivateKeyPath = siteSettingsProvider.getGitHubSettings().privateKeyPath();
        String ghPrivateKeyContent = siteSettingsProvider.getGitHubSettings().privateKeyContent();
        if (ghAppId == null || ghAppId.isBlank()) {
            throw new VcsClientException("GitHub App credentials not configured for token refresh. " +
                    "Configure GitHub App settings in Site Admin.");
        }
        
        // Create auth service — prefer PEM content from DB (works across containers),
        // fall back to filesystem path (legacy / static mount).
        org.rostilos.codecrow.vcsclient.github.GitHubAppAuthService authService;
        if (ghPrivateKeyContent != null && !ghPrivateKeyContent.isBlank()) {
            java.security.PrivateKey privateKey =
                    org.rostilos.codecrow.vcsclient.github.GitHubAppAuthService
                            .parsePrivateKeyContent(ghPrivateKeyContent);
            authService = new org.rostilos.codecrow.vcsclient.github.GitHubAppAuthService(ghAppId, privateKey);
            log.debug("Using DB-stored PEM content for GitHub App token refresh (connection: {})", connection.getId());
        } else if (ghPrivateKeyPath != null && !ghPrivateKeyPath.isBlank()) {
            authService = new org.rostilos.codecrow.vcsclient.github.GitHubAppAuthService(ghAppId, ghPrivateKeyPath);
            log.debug("Using filesystem PEM path for GitHub App token refresh (connection: {})", connection.getId());

            // Auto-migrate: persist PEM content to DB so other services (pipeline-agent)
            // can access it without needing the same filesystem mount.
            try {
                String pemContent = java.nio.file.Files.readString(java.nio.file.Path.of(ghPrivateKeyPath));
                siteSettingsProvider.updateSettingsGroup(
                        org.rostilos.codecrow.core.model.admin.ESiteSettingsGroup.VCS_GITHUB,
                        java.util.Map.of(org.rostilos.codecrow.core.dto.admin.GitHubSettingsDTO.KEY_PRIVATE_KEY_CONTENT, pemContent));
                log.info("Auto-migrated PEM content from filesystem to DB for cross-service access");
            } catch (Exception e) {
                log.warn("Could not auto-migrate PEM content to DB: {}", e.getMessage());
            }
        } else {
            throw new VcsClientException("GitHub App private key not configured for token refresh. " +
                    "Upload a .pem file in Site Admin → GitHub settings.");
        }
        var installationToken = authService.getInstallationAccessToken(installationId);
        
        // Update connection with new token
        connection.setAccessToken(encryptionService.encrypt(installationToken.token()));
        connection.setTokenExpiresAt(installationToken.expiresAt());
        connection = connectionRepository.save(connection);
        
        log.info("Successfully refreshed GitHub App installation token for connection: {}", connection.getId());
        return connection;
    }
    
    /**
     * Refresh GitLab OAuth connection using refresh token.
     */
    private VcsConnection refreshGitLabConnection(VcsConnection connection) 
            throws GeneralSecurityException, IOException {
        
        if (connection.getRefreshToken() == null) {
            throw new VcsClientException("No refresh token available for GitLab connection: " + connection.getId());
        }
        
        GitLabOAuthProvider oAuthProvider = GitLabOAuthProvider
                .from(siteSettingsProvider.getGitLabSettings())
                .requireConnectionIssuer(connection);
        String decryptedRefreshToken = encryptionService.decrypt(connection.getRefreshToken());
        TokenResponse newTokens = refreshGitLabToken(
                decryptedRefreshToken,
                oAuthProvider);
        
        // Update connection with new tokens
        connection.setAccessToken(encryptionService.encrypt(newTokens.accessToken()));
        if (newTokens.refreshToken() != null) {
            connection.setRefreshToken(encryptionService.encrypt(newTokens.refreshToken()));
        }
        connection.setTokenExpiresAt(newTokens.expiresAt());
        connection = connectionRepository.save(connection);
        
        log.info("Successfully refreshed GitLab access token for connection: {}", connection.getId());
        return connection;
    }
    
    /**
     * Refresh GitLab access token using refresh token.
     */
    private TokenResponse refreshGitLabToken(
            String refreshToken,
            GitLabOAuthProvider oAuthProvider
    ) throws IOException {
        String callbackUrl = siteSettingsProvider.getBaseUrlSettings().baseUrl() +
                "/api/integrations/gitlab/app/callback";

        GitLabOAuthTokens tokens = GitLabClientFactory.createOAuthClient().refreshToken(
                oAuthProvider,
                refreshToken,
                callbackUrl);
        log.debug("GitLab token refreshed successfully. New token expires at: {}",
                tokens.expiresAt());
        return new TokenResponse(
                tokens.accessToken(),
                tokens.refreshToken(),
                tokens.expiresAt());
    }
    
    /**
     * Refresh Bitbucket access token using refresh token.
     */
    private TokenResponse refreshBitbucketToken(String refreshToken) throws IOException {
        String bbClientId = siteSettingsProvider.getBitbucketSettings().clientId();
        String bbClientSecret = siteSettingsProvider.getBitbucketSettings().clientSecret();
        if (bbClientId == null || bbClientId.isBlank() ||
            bbClientSecret == null || bbClientSecret.isBlank()) {
            throw new IOException("Bitbucket App credentials not configured. Configure Bitbucket settings in Site Admin.");
        }
        
        OkHttpClient httpClient = new OkHttpClient();
        
        String credentials = Base64.getEncoder().encodeToString(
                (bbClientId + ":" + bbClientSecret).getBytes(StandardCharsets.UTF_8));
        
        RequestBody body = new FormBody.Builder()
                .add("grant_type", "refresh_token")
                .add("refresh_token", refreshToken)
                .build();
        
        Request request = new Request.Builder()
                .url(BITBUCKET_TOKEN_URL)
                .header("Authorization", "Basic " + credentials)
                .post(body)
                .build();
        
        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                String errorBody = response.body() != null ? response.body().string() : "";
                throw new IOException("Failed to refresh token: " + response.code() + " - " + errorBody);
            }
            
            String responseBody = response.body().string();
            JsonNode json = objectMapper.readTree(responseBody);
            
            String accessToken = json.get("access_token").asText();
            String newRefreshToken = json.has("refresh_token") ? json.get("refresh_token").asText() : null;
            int expiresIn = json.has("expires_in") ? json.get("expires_in").asInt() : 7200;
            
            LocalDateTime expiresAt = LocalDateTime.now().plusSeconds(expiresIn);
            
            log.debug("Token refreshed successfully. New token expires at: {}", expiresAt);
            
            return new TokenResponse(accessToken, newRefreshToken, expiresAt);
        }
    }
    
    /**
     * Token response from OAuth provider.
     */
    private record TokenResponse(String accessToken, String refreshToken, LocalDateTime expiresAt) {}
    
    // ==================== Private Methods ====================
    
    private AuthorizedVcsTransport createAuthorizedTransport(VcsConnection connection) throws GeneralSecurityException {
        EVcsConnectionType connectionType = connection.getConnectionType();
        
        // Handle null connectionType as OAUTH_MANUAL (legacy connections)
        if (connectionType == null) {
            log.warn("Connection {} has null connectionType, treating as OAUTH_MANUAL", connection.getId());
            connectionType = EVcsConnectionType.OAUTH_MANUAL;
        }
        
        log.debug("createHttpClient: connection={}, connectionType={}, provider={}", 
                connection.getId(), connectionType, connection.getProviderType());
        
        return switch (connectionType) {
            case APP, GITHUB_APP, CONNECT_APP -> createAppTransport(connection);
            case OAUTH_MANUAL -> createOAuthManualTransport(connection);
            case PERSONAL_TOKEN, REPOSITORY_TOKEN -> createPersonalTokenTransport(connection);
            default -> throw new VcsClientException("Unsupported connection type: " + connectionType);
        };
    }
    
    /**
     * Create HTTP client for APP-type connections.
     * Uses OAuth2 access token (bearer token authentication).
     */
    private AuthorizedVcsTransport createAppTransport(VcsConnection connection) throws GeneralSecurityException {
        String accessToken = connection.getAccessToken();
        if (accessToken == null || accessToken.isBlank()) {
            throw new VcsClientException("No access token found for APP connection: " + connection.getId());
        }
        
        // Decrypt the access token
        String decryptedToken = encryptionService.decrypt(accessToken);
        
        return httpClientFactory.createTransportWithBearerToken(decryptedToken);
    }
    
    /**
     * Create HTTP client for OAUTH_MANUAL connections.
     * Uses OAuth Consumer key/secret (OAuth 1.0 style or OAuth 2.0 client credentials).
     */
    private AuthorizedVcsTransport createOAuthManualTransport(VcsConnection connection) throws GeneralSecurityException {
        VcsConnectionCredentials credentials = credentialsExtractor.extractCredentials(connection);
        
        if (VcsConnectionCredentialsExtractor.hasOAuthCredentials(credentials)) {
            return httpClientFactory.createTransport(
                    credentials.oAuthClient(), 
                    credentials.oAuthSecret(), 
                    connection.getProviderType().getId()
            );
        }
        
        throw new VcsClientException("No OAuth credentials found for OAUTH_MANUAL connection: " + connection.getId());
    }
    
    /**
     * Create HTTP client for PERSONAL_TOKEN and REPOSITORY_TOKEN connections.
     * Uses personal/repository access token (bearer token authentication).
     */
    private AuthorizedVcsTransport createPersonalTokenTransport(VcsConnection connection) throws GeneralSecurityException {
        VcsConnectionCredentials credentials = credentialsExtractor.extractCredentials(connection);
        
        if (!VcsConnectionCredentialsExtractor.hasAccessToken(credentials)) {
            throw new VcsClientException("No access token found for connection: " + connection.getId());
        }
        
        String accessToken = credentials.accessToken();
        
        // Use provider-specific client factory for proper headers
        return switch (connection.getProviderType()) {
            case GITHUB -> AuthorizedVcsTransport.withAccessToken(
                    httpClientFactory.createGitHubClient(accessToken), accessToken);
            case GITLAB -> AuthorizedVcsTransport.withAccessToken(
                    httpClientFactory.createGitLabClient(accessToken), accessToken);
            default -> httpClientFactory.createTransportWithBearerToken(accessToken);
        };
    }
    
    /**
     * Create a VcsClient for the given provider with the authorized HTTP client.
     */
    private VcsClient createVcsClient(
            VcsConnection connection,
            AuthorizedVcsTransport transport
    ) {
        return switch (connection.getProviderType()) {
            case BITBUCKET_CLOUD -> new BitbucketCloudClient(
                    transport.httpClient(), null, transport.accessToken().orElse(null),
                    repositoryScope.get() == null ? null : repositoryScope.get().store(connection));
            case GITHUB -> new GitHubClient(transport.httpClient());
            case GITLAB -> new GitLabClient(
                    transport.httpClient(),
                    org.rostilos.codecrow.vcsclient.gitlab.GitLabConfig
                            .instanceBaseUrl(connection));
            default -> throw new VcsClientException(
                    "Unsupported provider: " + connection.getProviderType());
        };
    }

}
