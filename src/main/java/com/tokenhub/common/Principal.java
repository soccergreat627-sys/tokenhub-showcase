package com.tokenhub.common;

public record Principal(Long userId, String role, Long keyId,
                        @com.fasterxml.jackson.annotation.JsonIgnore String credentialHash) {
    public Principal(Long userId, String role, Long keyId) {
        this(userId, role, keyId, null);
    }

    @Override
    public String toString() {
        return "Principal[userId=" + userId + ", role=" + role + ", keyId=" + keyId + "]";
    }
}
