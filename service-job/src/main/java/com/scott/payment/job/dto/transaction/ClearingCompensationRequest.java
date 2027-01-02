package com.scott.payment.job.dto.transaction;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 清分补偿 Job 参数；默认 DRY_RUN，显式指定 SHADOW_WRITE 才写影子恢复。
 */
@Data
public class ClearingCompensationRequest {
    /**
     * 请求中的运行模式，用于限定本次操作的输入和校验范围。
     */
    private String mode;
    /**
     * 请求中的{@code beginTime}，用于限定本次操作的输入和校验范围。
     */
    private LocalDateTime beginTime;
    /**
     * 请求中的结束时间，用于限定本次操作的输入和校验范围。
     */
    private LocalDateTime endTime;

    private Integer limit;

    private Integer maxPages;

    /** 人工续扫必须显式指定原季度窗口及完整复合游标。 */
    private LocalDateTime cursorTransactionDateTime;

    /** 同一交易时间内的最后已确认动作主键，须与时间一起传入。 */
    private Long cursorId;
}
