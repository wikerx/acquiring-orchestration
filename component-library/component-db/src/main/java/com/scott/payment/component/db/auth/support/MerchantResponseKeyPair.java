package com.scott.payment.component.db.auth.support;

import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;

import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/** 验证响应 RSA 公钥及可选托管私钥。公钥单独提交表示切换为商户自持。 */
public final class MerchantResponseKeyPair {

    private MerchantResponseKeyPair() {
    }

    /** 通过签名验签确认私钥确实对应所提交的公钥，返回公钥实际位数。 */
    public static int validate(String publicKey, String privateKey) {
        try {
            KeyFactory rsa = KeyFactory.getInstance("RSA");
            byte[] encoded = Base64.getDecoder().decode(publicKey);
            RSAPublicKey key = (RSAPublicKey) rsa.generatePublic(new X509EncodedKeySpec(encoded));
            int bits = key.getModulus().bitLength();
            if (bits < 2048 || bits > 4096) {
                throw new GeneralSecurityException();
            }
            if (privateKey != null) {
                Signature proof = Signature.getInstance("SHA256withRSA");
                proof.initSign(rsa.generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(privateKey))));
                proof.update(encoded);
                byte[] signed = proof.sign();
                proof.initVerify(key);
                proof.update(encoded);
                if (!proof.verify(signed)) {
                    throw new GeneralSecurityException();
                }
            }
            return bits;
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "响应 RSA 密钥格式、长度或配对不正确");
        }
    }
}
