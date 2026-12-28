package com.tokenhub.service;

import com.tokenhub.common.BizException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.security.*;
import java.util.*;
import java.nio.charset.StandardCharsets;

@Component
public class ProviderSecrets {
    private static final String PREFIX="enc:v1:";
    private final SecureRandom random=new SecureRandom();
    private final SecretKeySpec key;

    public ProviderSecrets(@Value("${PROVIDER_MASTER_KEY:}") String encoded) {
        byte[] raw=Base64.getDecoder().decode(encoded);
        if (raw.length!=0 && raw.length!=32) throw new IllegalStateException("Expected 32-byte provider master key");
        key=raw.length==0 ? null : new SecretKeySpec(raw,"AES");
    }

    public String seal(String plaintext) {
        if (plaintext==null || plaintext.isBlank()) return null;
        if (key==null) throw BizException.serviceUnavailable("MISSING_MASTER_KEY","请先配置 PROVIDER_MASTER_KEY");
        byte[] nonce=new byte[12];
        random.nextBytes(nonce);
        byte[] ciphertext=crypt(Cipher.ENCRYPT_MODE,nonce,plaintext.getBytes(StandardCharsets.UTF_8));
        return PREFIX+Base64.getEncoder().encodeToString(nonce)+":"+Base64.getEncoder().encodeToString(ciphertext);
    }

    public String open(String value) {
        if (value==null || !value.startsWith(PREFIX)) return value; // existing local providers
        var parts=value.substring(PREFIX.length()).split(":");
        return new String(crypt(Cipher.DECRYPT_MODE,Base64.getDecoder().decode(parts[0]),
            Base64.getDecoder().decode(parts[1])),StandardCharsets.UTF_8);
    }

    private byte[] crypt(int mode,byte[] nonce,byte[] value) {
        try {
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode,key,new GCMParameterSpec(128,nonce));
            return cipher.doFinal(value);
        } catch (GeneralSecurityException e) { throw new IllegalStateException("Provider secret unavailable",e); }
    }
}
