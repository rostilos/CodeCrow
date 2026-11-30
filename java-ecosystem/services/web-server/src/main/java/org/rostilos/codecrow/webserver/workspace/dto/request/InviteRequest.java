package org.rostilos.codecrow.webserver.workspace.dto.request;

import jakarta.validation.constraints.Email;
import org.rostilos.codecrow.core.util.EnumNamePattern;

public record InviteRequest(
        String username,
        @Email String email,
        @EnumNamePattern(
                regexp = "ADMIN|MEMBER|REVIEWER",
                message = "Role must be one of the following: ADMIN, MEMBER, REVIEWER"
        )
        String role
) {
}
