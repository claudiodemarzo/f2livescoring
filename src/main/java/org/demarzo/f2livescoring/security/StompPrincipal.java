package org.demarzo.f2livescoring.security;

import java.security.Principal;

public class StompPrincipal implements Principal {

    private final AuthPrincipal authPrincipal;

    public StompPrincipal(AuthPrincipal authPrincipal) {
        this.authPrincipal = authPrincipal != null ? authPrincipal : AuthPrincipal.ANONYMOUS;
    }

    @Override
    public String getName() {
        return authPrincipal.actor();
    }

    public AuthPrincipal getAuthPrincipal() {
        return authPrincipal;
    }
}
