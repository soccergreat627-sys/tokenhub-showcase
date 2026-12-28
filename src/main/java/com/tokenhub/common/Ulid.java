package com.tokenhub.common;

import java.security.SecureRandom;

/** ULID：26 个字符。前 10 位是毫秒时间戳，后 16 位随机。按时间有序、不暴露自增 id、插库前就能生成。 */
public final class Ulid {

    // Crockford base32：32 个字符，去掉了容易看混的 I L O U
    private static final char[] ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();

    private Ulid() {}

    public static String next() {
        long time = System.currentTimeMillis();
        byte[] rand = new byte[10];                 // 80 bit 随机
        RANDOM.nextBytes(rand);

        char[] out = new char[26];
        for (int i = 9; i >= 0; i--) {              // 时间：每个字符 5 bit，从低位往高位填
            out[i] = ALPHABET[(int) (time & 0x1F)];
            time >>>= 5;
        }
        long hi = 0, lo = 0;                        // 80 bit 拆成两个 40 bit 的 long
        for (int i = 0; i < 5; i++)  hi = (hi << 8) | (rand[i] & 0xFF);
        for (int i = 5; i < 10; i++) lo = (lo << 8) | (rand[i] & 0xFF);
        for (int i = 17; i >= 10; i--) { out[i] = ALPHABET[(int) (hi & 0x1F)]; hi >>>= 5; }
        for (int i = 25; i >= 18; i--) { out[i] = ALPHABET[(int) (lo & 0x1F)]; lo >>>= 5; }
        return new String(out);
    }
}