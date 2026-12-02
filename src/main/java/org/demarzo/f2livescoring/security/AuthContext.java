package org.demarzo.f2livescoring.security;

public final class AuthContext {

    private static final ThreadLocal<AuthPrincipal> HOLDER = new ThreadLocal<>();

    private AuthContext() {
    }

    public static void set(AuthPrincipal principal) {
        HOLDER.set(principal != null ? principal : AuthPrincipal.ANONYMOUS);
    }

    public static AuthPrincipal current() {
        AuthPrincipal principal = HOLDER.get();
        return principal != null ? principal : AuthPrincipal.ANONYMOUS;
    }

    public static void clear() {
        HOLDER.remove();
    }
}
