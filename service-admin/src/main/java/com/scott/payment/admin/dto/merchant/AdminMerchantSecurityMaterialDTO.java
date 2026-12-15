package com.scott.payment.admin.dto.merchant;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;

/**
 * 管理后台商户 OpenAPI 对接材料响应 DTO
 *
 * <p>初始化或轮换只返回摘要及公钥，旧版敏感字段保留兼容但禁止序列化。</p>
 */
@Data
public class AdminMerchantSecurityMaterialDTO {

    /**
     * 商户号。
     */
    private String merchantId;

    /**
     * 商户名称。
     */
    private String merchantName;

    /**
     * 商户 JWT 对称密钥原文，属于高敏感字段。
     */
    @JsonIgnore
    private String merchantKey;

    /**
     * 商户 JWT 对称密钥脱敏值，用于页面提示与二次确认。
     */
    private String merchantKeyMasked;

    /**
     * JWT 算法名称。
     */
    private String jwtAlgorithm;

    /**
     * JWT 有效期，单位秒。
     */
    private Long jwtExpiresSeconds;

    /**
     * 平台请求体公钥，X.509 Base64 编码。
     */
    private String platformPublicKeyX509Base64;

    /**
     * 商户响应公钥，X.509 Base64 编码。
     */
    private String merchantResponsePublicKeyX509Base64;

    /**
     * 商户响应私钥，PKCS8 Base64 编码，属于高敏感字段。
     */
    @JsonIgnore
    private String merchantResponsePrivateKeyPkcs8Base64;

    /**
     * 兼容字段，初始化和轮换固定返回 false。
     */
    private Boolean oneTimeSecret;
}
