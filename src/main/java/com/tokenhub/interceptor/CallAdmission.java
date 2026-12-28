package com.tokenhub.interceptor;

import jakarta.servlet.http.HttpServletRequest;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The two admission checks share one lifecycle. Until transfer, MVC owns cleanup (including parse
 * errors and an exception thrown by the second interceptor). The worker receives only the release
 * callback, never the servlet request.
 */
public final class CallAdmission {
    private static final String ATTRIBUTE = CallAdmission.class.getName();
    private final AtomicBoolean released = new AtomicBoolean();
    private Runnable releaseNode = () -> {};
    private Runnable releaseKey = () -> {};
    private String slotId;

    private CallAdmission() {}

    static CallAdmission current(HttpServletRequest request) {
        if (request.getAttribute(ATTRIBUTE) instanceof CallAdmission admission) return admission;
        var admission = new CallAdmission();
        request.setAttribute(ATTRIBUTE, admission);
        return admission;
    }

    void node(Runnable release) {
        releaseNode = release;
    }

    void key(String id, Runnable release) {
        slotId = id;
        releaseKey = release;
    }

    public static String slotId(HttpServletRequest request) {
        return request.getAttribute(ATTRIBUTE) instanceof CallAdmission admission
                ? admission.slotId
                : null;
    }

    /** Only the original request thread touches the servlet attributes. */
    public static Runnable transfer(HttpServletRequest request) {
        if (!(request.getAttribute(ATTRIBUTE) instanceof CallAdmission admission)) return () -> {};
        request.removeAttribute(ATTRIBUTE);
        return admission::release;
    }

    static void finishRequest(HttpServletRequest request) {
        transfer(request).run();
    }

    private void release() {
        if (!released.compareAndSet(false, true)) return;
        try {
            releaseKey.run();
        } finally {
            releaseNode.run();
        }
    }
}
