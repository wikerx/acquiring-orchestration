package com.scott.payment.clearing.exception;

/** 仅标记可定位至单个动作的确定性数据冲突。基础设施和未知写入异常必须中止当前页。 */
public final class ClearingRecoveryConflictException extends IllegalStateException {

    /** 分类码只用于异常案件，不得携带原始报文或数据库异常文本。 */
    public enum Reason {
        /** 相同重试事件号指向不同业务身份。 */
        RETRY_OUTBOX_IDENTITY_CONFLICT,
        /** 财务状态无法映射，禁止推断下一状态。 */
        INVALID_CLEARING_STATE,
        /** 财务状态的持久化版本非法。 */
        INVALID_FINANCE_VERSION
    }

    private final Reason reason;

    public ClearingRecoveryConflictException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    /** 供失败事务之外的独立异常登记使用。 */
    public Reason reason() {
        return reason;
    }
}
