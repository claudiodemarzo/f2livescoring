package org.demarzo.f2livescoring.dto;

import org.demarzo.f2livescoring.security.Role;

public final class AuthDtos {

    private AuthDtos() {
    }

    public record AuthMeResponse(
            Role role,
            String actor,
            String judgeCode,
            boolean securityEnabled,
            boolean canJudge,
            boolean canHeadJudge,
            boolean canAdmin
    ) {
    }
}
