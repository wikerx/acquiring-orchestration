package com.scott.payment.component.db.auth.support;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 商户凭据字段的版本化认证加密。JWT 绑定密钥版本，RSA 私钥绑定其公钥。
 * 三种用途使用不同的关联数据，切换商户、用途或版本均无法通过认证。
 */
public final class MerchantKeyCipher {

    private static final String PREFIX = "vexra:1:";
    private static final int IV_BYTES = 12;
    private static final SecureRandom RANDOM = new SecureRandom();
    private final SecretKeySpec key;
    private final boolean legacyRead;

    public MerchantKeyCipher(byte[] masterKey, boolean legacyRead) {
        if (masterKey == null || masterKey.length != 32) {
            throw new IllegalArgumentException("商户材料主密钥必须为 32 字节");
        }
        this.key = new SecretKeySpec(masterKey, "AES");
        this.legacyRead = legacyRead;
    }

    /** 落库前加密。空私钥仅用于商户自持模式，调用方显式写入 SQL NULL。 */
    public String seal(Purpose purpose, String merchantId, String revision, String value) {
        if (value == null || value.isBlank() || value.startsWith("vexra:")) {
            throw new IllegalArgumentException("商户材料缺失或已封装");
        }
        byte[] iv = new byte[IV_BYTES];
        RANDOM.nextBytes(iv);
        byte[] plain = value.getBytes(StandardCharsets.UTF_8);
        try {
            Cipher cipher = cipher(Cipher.ENCRYPT_MODE, purpose, merchantId, revision, iv);
            byte[] body = cipher.doFinal(plain);
            byte[] encoded = Arrays.copyOf(iv, iv.length + body.length);
            System.arraycopy(body, 0, encoded, iv.length, body.length);
            String sealed = PREFIX + Base64.getEncoder().encodeToString(encoded);
            if (purpose == Purpose.JWT && sealed.length() > 256) {
                throw new IllegalArgumentException("商户签名密钥密文超过当前列容量");
            }
            return sealed;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("商户材料加密失败", e);
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    /** 仅迁移期兼容旧格式。未知版本或认证失败始终拒绝，不把坏密文当成明文。 */
    public String open(Purpose purpose, String merchantId, String revision, String stored) {
        if (stored == null || stored.isBlank()) {
            return null;
        }
        if (!stored.startsWith(PREFIX)) {
            if (legacyRead && !stored.contains(":")) {
                return stored;
            }
            throw new IllegalStateException("商户材料格式不受支持");
        }
        try {
            byte[] encoded = Base64.getDecoder().decode(stored.substring(PREFIX.length()));
            if (encoded.length <= IV_BYTES + 16) {
                throw new IllegalStateException("商户材料长度不正确");
            }
            Cipher cipher = cipher(Cipher.DECRYPT_MODE, purpose, merchantId, revision,
                    Arrays.copyOf(encoded, IV_BYTES));
            byte[] plain = cipher.doFinal(encoded, IV_BYTES, encoded.length - IV_BYTES);
            try {
                return new String(plain, StandardCharsets.UTF_8);
            } finally {
                Arrays.fill(plain, (byte) 0);
            }
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalStateException("商户材料认证失败");
        }
    }

    private Cipher cipher(int mode, Purpose purpose, String merchantId, String revision, byte[] iv)
            throws GeneralSecurityException {
        if (purpose == null || merchantId == null || merchantId.isBlank() || revision == null || revision.isBlank()) {
            throw new IllegalArgumentException("商户密钥归属或版本缺失");
        }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(128, iv));
        String aad = PREFIX + purpose + ":" + merchantId.length() + ":" + merchantId + ":" + revision;
        cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
        return cipher;
    }

    public enum Purpose {
        JWT, PLATFORM_REQUEST, MERCHANT_RESPONSE
    }
}
