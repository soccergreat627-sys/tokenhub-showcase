package com.tokenhub.common;

public final class AuthContext {

    private static final ThreadLocal<Principal> CURRENT = new ThreadLocal<>();

    private AuthContext() {}

    public static void set(Principal p) { CURRENT.set(p); }

    public static Principal current() { return CURRENT.get(); }

    public static Long currentUserId() {
        Principal p = CURRENT.get();
        if (p == null) {
            throw new IllegalStateException("no authenticated principal on this thread");
        }
        return p.userId();
    }

    public static void clear() { CURRENT.remove(); }
}
