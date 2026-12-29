package org.rostilos.codecrow.webserver.workspace.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import org.rostilos.codecrow.core.model.project.Project;
import org.rostilos.codecrow.core.model.project.config.AnalysisLimitsConfig;
import org.rostilos.codecrow.core.model.workspace.EMembershipStatus;
import org.rostilos.codecrow.core.model.workspace.EWorkspaceRole;
import org.rostilos.codecrow.core.model.workspace.Workspace;
import org.rostilos.codecrow.core.model.workspace.WorkspaceMember;
import org.rostilos.codecrow.core.model.user.User;
import org.rostilos.codecrow.core.persistence.repository.workspace.WorkspaceMemberRepository;
import org.rostilos.codecrow.core.persistence.repository.workspace.WorkspaceRepository;
import org.rostilos.codecrow.core.persistence.repository.user.UserRepository;
import org.rostilos.codecrow.core.service.SiteSettingsProvider;
import org.rostilos.codecrow.email.config.EmailProperties;
import org.rostilos.codecrow.email.service.EmailService;
import org.rostilos.codecrow.webserver.project.service.ProjectService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.util.UriComponentsBuilder;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;

@Service
public class WorkspaceService implements IWorkspaceService {

    @PersistenceContext
    private EntityManager entityManager;

    private final WorkspaceRepository workspaceRepository;
    private final WorkspaceMemberRepository workspaceMemberRepository;
    private final UserRepository userRepository;
    private final ProjectService projectService;
    private final EmailService emailService;
    private final EmailProperties emailProperties;
    private final SiteSettingsProvider siteSettingsProvider;

    public WorkspaceService(WorkspaceRepository workspaceRepository,
            WorkspaceMemberRepository workspaceMemberRepository,
            UserRepository userRepository,
            ProjectService projectService,
            EmailService emailService,
            EmailProperties emailProperties,
            SiteSettingsProvider siteSettingsProvider) {
        this.workspaceRepository = workspaceRepository;
        this.workspaceMemberRepository = workspaceMemberRepository;
        this.userRepository = userRepository;
        this.projectService = projectService;
        this.emailService = emailService;
        this.emailProperties = emailProperties;
        this.siteSettingsProvider = siteSettingsProvider;
    }

    @Transactional
    public Workspace createWorkspace(Long actorUserId, String slug, String name, String description) {
        if (workspaceRepository.existsBySlug(slug)) {
            throw new IllegalArgumentException("Workspace with slug '" + slug + "' already exists");
        }

        Workspace w = new Workspace();
        w.setSlug(slug);
        w.setName(name);
        w.setDescription(description);
        Workspace saved = workspaceRepository.save(w);

        // actor becomes OWNER
        User actor = entityManager.getReference(User.class, actorUserId);
        WorkspaceMember wm = new WorkspaceMember();
        wm.setWorkspace(saved);
        wm.setUser(actor);
        wm.setRole(EWorkspaceRole.OWNER);
        wm.setStatus(EMembershipStatus.ACTIVE);
        workspaceMemberRepository.save(wm);
        return saved;
    }

    @Transactional(readOnly = true)
    public Workspace getWorkspaceBySlug(String slug) {
        return workspaceRepository.findBySlug(slug)
                .orElseThrow(() -> new IllegalArgumentException("Workspace not found: " + slug));
    }

    @Transactional(readOnly = true)
    public Workspace getWorkspaceById(Long id) {
        return workspaceRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Workspace not found"));
    }

    @Transactional
    public void removeMemberFromWorkspace(Long actorUserId, Long workspaceId, String username) {
        WorkspaceMember actor = requireManager(workspaceId, actorUserId);
        WorkspaceMember targetMember = editableMember(workspaceId, username);
        if (actor.getId().equals(targetMember.getId())) {
            throw new SecurityException("You cannot remove yourself from the workspace.");
        }
        workspaceMemberRepository.delete(targetMember);
    }

    private WorkspaceMember requireManager(Long workspaceId, Long userId) {
        return workspaceMemberRepository.findByWorkspaceIdAndUserId(workspaceId, userId)
                .filter(m -> m.getStatus() == EMembershipStatus.ACTIVE)
                .filter(m -> m.getRole() == EWorkspaceRole.OWNER || m.getRole() == EWorkspaceRole.ADMIN)
                .orElseThrow(() -> new SecurityException("The current user does not have editing privileges."));
    }

    private WorkspaceMember editableMember(Long workspaceId, String username) {
        WorkspaceMember member = workspaceMemberRepository.findByWorkspaceIdAndUser_Username(workspaceId, username)
                .filter(m -> m.getStatus() == EMembershipStatus.ACTIVE)
                .orElseThrow(() -> new IllegalArgumentException("Active workspace member not found."));
        if (member.getRole() == EWorkspaceRole.OWNER) {
            throw new SecurityException("Transfer workspace ownership first.");
        }
        return member;
    }

    @Transactional
    public void removeMemberFromWorkspace(Long actorUserId, String workspaceSlug, String username) {
        Workspace workspace = getWorkspaceBySlug(workspaceSlug);
        removeMemberFromWorkspace(actorUserId, workspace.getId(), username);
    }

    @Transactional
    public WorkspaceMember inviteToWorkspace(Long actorUserId, Long workspaceId, String username, EWorkspaceRole role) {
        Workspace w = workspaceRepository.findById(workspaceId)
                .orElseThrow(() -> new IllegalArgumentException("Workspace not found"));
        // check actor is owner/admin of workspace or site admin is checked by caller
        User target = userRepository.findByUsername(username)
                .orElseThrow(() -> new IllegalArgumentException("User not found"));

        WorkspaceMember wm = new WorkspaceMember();
        wm.setWorkspace(w);
        wm.setUser(target);
        wm.setRole(role == null ? EWorkspaceRole.MEMBER : role);
        wm.setStatus(EMembershipStatus.ACTIVE);
        return workspaceMemberRepository.save(wm);
    }

    @Transactional
    public WorkspaceMember inviteToWorkspace(Long actorUserId, String workspaceSlug, String username,
            EWorkspaceRole role) {
        Workspace workspace = getWorkspaceBySlug(workspaceSlug);
        return inviteToWorkspace(actorUserId, workspace.getId(), username, role);
    }

    @Transactional
    public void inviteToWorkspaceByEmail(String workspaceSlug, String email, EWorkspaceRole role) {
        Workspace workspace = getWorkspaceBySlug(workspaceSlug);
        List<User> matches = userRepository.findTop2ByEmailIgnoreCase(email);
        if (matches.size() != 1) {
            throw new IllegalArgumentException("No unique CodeCrow account matches this email address");
        }
        User target = matches.get(0);
        if (workspaceMemberRepository.findByWorkspaceIdAndUserId(workspace.getId(), target.getId()).isPresent()) {
            throw new IllegalArgumentException("This user is already a workspace member or has an invitation");
        }
        if (!emailProperties.isEnabled()) {
            throw new IllegalArgumentException("Email delivery is disabled on this instance");
        }

        String recipient = target.getEmail();
        String token = UUID.randomUUID().toString();
        String link = UriComponentsBuilder.fromUriString(siteSettingsProvider.getBaseUrlSettings().frontendUrl())
                .pathSegment("workspace", "invite", workspaceSlug).fragment(token).build().encode().toUriString();
        WorkspaceMember member = new WorkspaceMember(workspace, target,
                role == null ? EWorkspaceRole.MEMBER : role, EMembershipStatus.PENDING);
        member.setInviteToken(hashInviteToken(token, recipient), Instant.now().plus(2, ChronoUnit.DAYS));
        workspaceMemberRepository.save(member);

        String message = "You have been invited to join " + workspace.getName()
                + " on CodeCrow. Sign in and accept within 48 hours:\n\n" + link;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                emailService.sendSimpleEmail(recipient, "CodeCrow workspace invitation", message);
            }
        });
    }

    @Transactional
    public void revokeInvite(String workspaceSlug, Long memberId) {
        Workspace workspace = getWorkspaceBySlug(workspaceSlug);
        if (workspaceMemberRepository.deletePendingInvite(workspace.getId(), memberId) == 0) {
            throw new IllegalArgumentException("This invitation is no longer pending");
        }
    }

    @Transactional
    public void changeWorkspaceRole(Long actorUserId, Long workspaceId, String targetUsername, EWorkspaceRole newRole) {
        WorkspaceMember actor = requireManager(workspaceId, actorUserId);
        if (newRole == EWorkspaceRole.OWNER
                || (actor.getRole() == EWorkspaceRole.ADMIN && newRole == EWorkspaceRole.ADMIN)) {
            throw new SecurityException("The current user does not have editing privileges.");
        }

        WorkspaceMember workspaceMember = editableMember(workspaceId, targetUsername);
        workspaceMember.setRole(newRole);
        workspaceMemberRepository.save(workspaceMember);
    }

    @Transactional
    public void changeWorkspaceRole(Long actorUserId, String workspaceSlug, String targetUsername,
            EWorkspaceRole newRole) {
        Workspace workspace = getWorkspaceBySlug(workspaceSlug);
        changeWorkspaceRole(actorUserId, workspace.getId(), targetUsername, newRole);
    }

    @Transactional
    public WorkspaceMember acceptInvite(Long userId, Long workspaceId) {
        return acceptInvite(userId, workspaceId, null);
    }

    private WorkspaceMember acceptInvite(Long userId, Long workspaceId, String token) {
        WorkspaceMember member = workspaceMemberRepository.findForInviteAcceptance(workspaceId, userId)
                .orElseThrow(() -> new IllegalArgumentException("Invite not found for this account"));
        if (member.getStatus() != EMembershipStatus.PENDING) {
            throw new IllegalArgumentException("No pending invite for this account");
        }

        String recipient = member.getUser().getEmail();
        String expected = member.getInviteTokenHash();
        if (expected != null || token != null) {
            if (expected == null || token == null || token.length() != 36 ||
                    member.getInviteExpiresAt() == null || !member.getInviteExpiresAt().isAfter(Instant.now()) ||
                    !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                            hashInviteToken(token, recipient).getBytes(StandardCharsets.UTF_8))) {
                throw new IllegalArgumentException("The invitation link is invalid or expired");
            }
        }

        member.setInviteToken(null, null);
        member.setStatus(EMembershipStatus.ACTIVE);
        return workspaceMemberRepository.save(member);
    }

    @Transactional
    public WorkspaceMember acceptInvite(Long userId, String workspaceSlug) {
        return acceptInvite(userId, workspaceSlug, null);
    }

    @Transactional
    public WorkspaceMember acceptInvite(Long userId, String workspaceSlug, String token) {
        Workspace workspace = getWorkspaceBySlug(workspaceSlug);
        return acceptInvite(userId, workspace.getId(), token);
    }

    private static String hashInviteToken(String token, String email) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((token + email).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Returns all members for a workspace (keeps existing behaviour).
     */
    @Transactional(readOnly = true)
    public List<WorkspaceMember> listMembers(Long workspaceId) {
        return listMembers(workspaceId, null);
    }

    /**
     * Returns workspace members by slug.
     */
    @Transactional(readOnly = true)
    public List<WorkspaceMember> listMembers(String workspaceSlug) {
        Workspace workspace = getWorkspaceBySlug(workspaceSlug);
        return listMembers(workspace.getId(), null);
    }

    /**
     * Returns workspace members and optionally excludes members whose usernames are
     * in excludeUsernames.
     * excludeUsernames can be null or empty (no exclusions).
     */
    @Transactional(readOnly = true)
    public List<WorkspaceMember> listMembers(Long workspaceId, List<String> excludeUsernames) {
        Workspace w = workspaceRepository.findById(workspaceId)
                .orElseThrow(() -> new IllegalArgumentException("Workspace not found"));
        List<WorkspaceMember> members = workspaceMemberRepository.findByWorkspace_Id(w.getId());
        if (excludeUsernames == null || excludeUsernames.isEmpty()) {
            return members;
        }
        members.removeIf(m -> m.getUser() != null && excludeUsernames.contains(m.getUser().getUsername()));
        return members;
    }

    @Transactional(readOnly = true)
    public List<Workspace> listUserWorkspaces(Long userId) {
        return workspaceMemberRepository.findActiveWorkspacesByUserId(userId);
    }

    @Transactional(readOnly = true)
    public EWorkspaceRole getUserRole(Long workspaceId, Long userId) {
        return workspaceMemberRepository.findByWorkspaceIdAndUserId(workspaceId, userId)
                .filter(wm -> wm.getStatus() == EMembershipStatus.ACTIVE)
                .map(WorkspaceMember::getRole)
                .orElse(null);
    }

    @Transactional(readOnly = true)
    public EWorkspaceRole getUserRole(String workspaceSlug, Long userId) {
        Workspace workspace = getWorkspaceBySlug(workspaceSlug);
        return getUserRole(workspace.getId(), userId);
    }

    @Transactional
    public Workspace updateAnalysisLimits(String workspaceSlug,
            AnalysisLimitsConfig analysisLimits) {
        Workspace workspace = getWorkspaceBySlug(workspaceSlug);
        workspace.setAnalysisLimits(analysisLimits);
        return workspaceRepository.save(workspace);
    }

    @Transactional
    public void deleteWorkspace(Long actorUserId, String workspaceSlug) {
        Workspace workspace = getWorkspaceBySlug(workspaceSlug);

        // Verify actor is the owner
        WorkspaceMember actorMember = workspaceMemberRepository
                .findByWorkspaceIdAndUserId(workspace.getId(), actorUserId)
                .orElseThrow(() -> new SecurityException("User is not a member of this workspace"));

        if (actorMember.getRole() != EWorkspaceRole.OWNER) {
            throw new SecurityException("Only the workspace owner can delete a workspace");
        }

        // Delete every project and its deep children first
        // (Project cascade only covers bindings, not analysis/branch/PR/snapshot trees)
        for (Project project : workspace.getProjects()) {
            projectService.deleteProject(workspace.getId(), project.getId());
        }

        // Delete all workspace members
        workspaceMemberRepository.deleteAllByWorkspaceId(workspace.getId());

        // Delete the workspace itself
        workspaceRepository.delete(workspace);
    }

    /**
     * Schedule a workspace for deletion after a 1-week grace period.
     */
    @Transactional
    public Workspace scheduleDeletion(Long actorUserId, String workspaceSlug) {
        Workspace workspace = getWorkspaceBySlug(workspaceSlug);

        // Verify actor is the owner
        WorkspaceMember actorMember = workspaceMemberRepository
                .findByWorkspaceIdAndUserId(workspace.getId(), actorUserId)
                .orElseThrow(() -> new SecurityException("User is not a member of this workspace"));

        if (actorMember.getRole() != EWorkspaceRole.OWNER) {
            throw new SecurityException("Only the workspace owner can schedule workspace deletion");
        }

        if (workspace.isScheduledForDeletion()) {
            throw new IllegalStateException("Workspace is already scheduled for deletion");
        }

        workspace.scheduleDeletion(actorUserId);
        return workspaceRepository.save(workspace);
    }

    /**
     * Cancel a scheduled workspace deletion.
     */
    @Transactional
    public Workspace cancelScheduledDeletion(Long actorUserId, String workspaceSlug) {
        Workspace workspace = getWorkspaceBySlug(workspaceSlug);

        // Verify actor is the owner
        WorkspaceMember actorMember = workspaceMemberRepository
                .findByWorkspaceIdAndUserId(workspace.getId(), actorUserId)
                .orElseThrow(() -> new SecurityException("User is not a member of this workspace"));

        if (actorMember.getRole() != EWorkspaceRole.OWNER) {
            throw new SecurityException("Only the workspace owner can cancel workspace deletion");
        }

        if (!workspace.isScheduledForDeletion()) {
            throw new IllegalStateException("Workspace is not scheduled for deletion");
        }

        workspace.cancelDeletion();
        return workspaceRepository.save(workspace);
    }
}
