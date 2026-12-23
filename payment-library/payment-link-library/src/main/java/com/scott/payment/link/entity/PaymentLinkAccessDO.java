package com.scott.payment.link.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 可重建签名的不可变上下文；数据库只保留完整访问凭据的不可逆摘要。 */
@Data
@TableName("payment_link_access")
public class PaymentLinkAccessDO {

    @TableId(type = IdType.AUTO)
    private Long id;
    private String linkId;

    /** 创建时使用的签名密钥版本，轮换后重建原链接仍按该版本取密钥。 */
    private String keyVersion;

    /** 用于核对访问凭据的摘要，不存储令牌明文。 */
    private String tokenHash;
    private LocalDateTime createTime;
}
