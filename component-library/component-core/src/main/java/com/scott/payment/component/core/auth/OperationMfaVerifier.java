package com.scott.payment.component.core.auth;

/** 仅为已通过登录及接口鉴权的操作签发挑战，校验结果不构成通用授权。 */
public interface OperationMfaVerifier {

    /** 生成与当前会话、处理方法及参数摘要关联的短期随机挑战。 */
    String issue(InternalAuthAccount actor, String action, String binding);

    /** 在独立事务中消费挑战并验证操作者的当前动态码。 */
    Result consume(InternalAuthAccount actor, String action, String binding, String ticket, String code);

    enum Result {
        VERIFIED, INVALID, EXPIRED, LOCKED
    }
}
