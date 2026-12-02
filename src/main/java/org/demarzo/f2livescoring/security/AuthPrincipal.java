package org.demarzo.f2livescoring.security;

public record AuthPrincipal(Role role, String actor, String judgeCode) {
    public static final AuthPrincipal ANONYMOUS = new AuthPrincipal(Role.PUBLIC, "anonymous", null);

    public boolean atLeast(Role required) {
        return role.atLeast(required);
    }
}
