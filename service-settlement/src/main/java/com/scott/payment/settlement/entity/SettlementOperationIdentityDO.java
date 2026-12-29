package com.scott.payment.settlement.entity;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 交易动作投影和结算完成消息所需的最小非敏感身份；不包含卡号、密钥或渠道原始报文。
 */
@Data
public class SettlementOperationIdentityDO {
    /**
     * 平台交易主单号，不允许为空。
     */
    private String transactionId;
    /**
     * 真实清分修订对应的交易动作单号，不允许为空。
     */
    private String operationId;
    /**
     * 交易所属平台商户号。
     */
    private String merchantId;
    /**
     * 商户订单号，用于结算事件关联。
     */
    private String merchantOrderNo;
    /**
     * 平台统一交易类型，不使用渠道原始状态。
     */
    private String transactionType;
    /**
     * 投影前平台交易状态。
     */
    private String transactionStatus;
    /**
     * 原交易 ISO 币种。
     */
    private String transactionCurrency;
    /** 交易币种精度，用于校验和归一跨币种参考报价。 */
    private Integer currencyExponent;
    /** 动作原始 UTC 时间，异常审计与交易共用同一时间身份。 */
    private LocalDateTime transactionUtcTime;
    /** 动作发生时的业务时区。 */
    private String transactionTimeZone;
    /**
     * 清分标签金额使用的 ISO 币种。
     */
    private String labelCurrency;
    /**
     * 投影前结算状态。
     */
    private String settlementStatus;
    /**
     * 根交易分片时间，查询交易分表时不允许为空。
     */
    private LocalDateTime rootTransactionDateTime;
}
