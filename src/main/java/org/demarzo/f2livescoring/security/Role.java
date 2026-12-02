package org.demarzo.f2livescoring.security;

public enum Role {
    PUBLIC(0),
    JUDGE(1),
    HEAD_JUDGE(2),
    ADMIN(3);

    private final int level;

    Role(int level) {
        this.level = level;
    }

    public boolean atLeast(Role required) {
        return this.level >= required.level;
    }
}
