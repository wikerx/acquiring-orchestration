package com.scott.payment.settlement.mapper;

import com.scott.payment.settlement.entity.SettlementOperationIdentityDO;
import com.scott.payment.settlement.entity.SettlementProjectionTaskDO;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;

/**
 * 纯固定风控费的投影证据。清分分片与结算结果分开读取，避免跨分片关联。
 */
public interface SettlementProjectionRateMapper {

    /**
     * 仅接受一条有效清分明细，且该明细为同币种固定费用。返回原明细号供核对跟踪行。
     */
    @Select("""
            SELECT MAX(clearing_detail_no)
            FROM transaction_clearing_detail
            WHERE transaction_id = #{task.transactionId}
              AND transaction_date_time = #{task.transactionDateTime}
              AND clearing_revision = #{task.clearingRevision} AND record_status = 'ACTIVE'
            HAVING COUNT(*) = 1 AND SUM(CASE WHEN merchant_id = #{task.merchantId}
              AND operation_id = #{task.operationId} AND item_type = 'PLATFORM_FEE'
              AND fee_category = 'RISK_FEE' AND component_type = 'FIXED'
              AND direction = 'DEBIT' AND currency = #{task.settlementCurrency}
              AND currency_exponent = 2 AND amount = -#{task.settlementAmount}
              THEN 1 ELSE 0 END) = 1
            """)
    String selectOnlyFixedFee(@Param("task") SettlementProjectionTaskDO task);

    /**
     * 同一候选只允许一条跟踪行和一条财务行，且两者使用原批次的恒等汇率。
     */
    @Select("""
            SELECT COUNT(*)
            FROM settlement_result_item i
            JOIN settlement_batch b ON b.settlement_batch_no = i.settlement_batch_no
            JOIN settlement_batch_rate r ON r.id = i.settlement_batch_rate_id
                AND r.settlement_batch_no = b.settlement_batch_no
            WHERE i.settlement_batch_no = #{task.settlementBatchNo} AND i.candidate_id = #{task.candidateId}
              AND b.batch_type = 'REGULAR' AND b.batch_status = 'POSTED'
              AND b.merchant_id = #{task.merchantId} AND i.merchant_id = b.merchant_id
              AND b.target_currency = #{task.settlementCurrency} AND b.target_currency_exponent = 2
              AND i.source_transaction_id = #{task.transactionId}
              AND i.source_transaction_date_time = #{task.transactionDateTime}
              AND i.source_detail_type = 'TRANSACTION_CLEARING' AND i.fee_group_no IS NOT NULL
              AND i.source_currency = b.target_currency AND i.target_currency = b.target_currency
              AND i.source_currency_exponent = 2 AND i.target_currency_exponent = 2
              AND i.source_amount = i.target_amount AND i.target_amount = -#{task.settlementAmount}
              AND i.fee_category = 'RISK_FEE' AND i.direction = 'DEBIT'
              AND r.rate_type = 'SETTLEMENT' AND r.rate_status = 'LOCKED' AND r.direct_rate = 1
              AND r.source_currency = b.target_currency AND r.target_currency = b.target_currency
              AND NOT EXISTS (SELECT 1 FROM settlement_batch_rate fx
                  WHERE fx.settlement_batch_no = b.settlement_batch_no AND fx.rate_type = 'SETTLEMENT'
                    AND fx.source_currency = #{source} AND fx.target_currency = b.target_currency)
              AND (SELECT COUNT(*) FROM settlement_result_item all_items
                  WHERE all_items.settlement_batch_no = i.settlement_batch_no
                    AND all_items.candidate_id = i.candidate_id) = 2
            HAVING COUNT(*) = 2 AND COUNT(DISTINCT i.fee_group_no) = 1
              AND SUM(CASE WHEN i.result_role = 'TRACE' AND i.result_item_type = 'FEE_COMPONENT'
                  AND i.source_detail_no = #{detailNo} THEN 1 ELSE 0 END) = 1
              AND SUM(CASE WHEN i.result_role = 'FINANCIAL_COMPONENT' AND i.result_item_type = 'FEE_GROUP_FINAL'
                  THEN 1 ELSE 0 END) = 1
            """)
    Integer countVerifiedFeeLines(@Param("task") SettlementProjectionTaskDO task,
                                  @Param("source") String source, @Param("detailNo") String detailNo);

    /** 参考价仅用于查询投影。异常记录与投影同事务，任务唯一键防止重复补录。 */
    @Insert("""
            INSERT INTO transaction_abnormal_event
            (abnormal_event_id, deduplication_key, transaction_id, operation_id, merchant_id,
             abnormal_type, abnormal_level, event_status, source_record_type, source_record_id,
             abnormal_description, raw_reference_json, first_seen_time, last_seen_time,
             resolved_time, resolved_by, resolution, transaction_date_time, transaction_utc_time,
             transaction_time_zone, create_time, update_time)
            VALUES (#{task.taskNo}, CONCAT('SETTLEMENT_FEE_RATE:', #{task.taskNo}),
                    #{task.transactionId}, #{task.operationId}, #{task.merchantId},
                    'SETTLEMENT_FEE_REFERENCE_RATE', 'MEDIUM', 'RESOLVED',
                    'SETTLEMENT_PROJECTION_TASK', #{task.taskNo},
                    '固定风控费未换汇，原批次无交易币种直汇率', #{reference}, #{now}, #{now},
                    #{now}, 'service-settlement', '按当日有效报价补充查询参考价，未重算金额',
                    #{task.transactionDateTime}, #{operation.transactionUtcTime},
                    #{operation.transactionTimeZone}, #{now}, #{now})
            """)
    int insertReferenceAudit(@Param("task") SettlementProjectionTaskDO task,
                             @Param("operation") SettlementOperationIdentityDO operation,
                             @Param("reference") String reference, @Param("now") LocalDateTime now);

    /** 冲正仅引用同一候选、原批次、动作及清分修订已经完成的结算任务。 */
    @Select("""
            SELECT task_no FROM settlement_projection_task
            WHERE settlement_batch_no = #{task.originalBatchNo} AND candidate_id = #{task.candidateId}
              AND transaction_id = #{task.transactionId} AND transaction_date_time = #{task.transactionDateTime}
              AND merchant_id = #{task.merchantId} AND operation_id = #{task.operationId}
              AND clearing_revision = #{task.clearingRevision} AND settlement_currency = #{task.settlementCurrency}
              AND settlement_amount = #{task.settlementAmount} AND settlement_date = #{task.settlementDate}
              AND projection_action = 'SETTLE' AND task_status = 'COMPLETED'
            """)
    String selectOriginalTaskNo(@Param("task") SettlementProjectionTaskDO task);

    /** 回读原始投影的异常审计，金额和汇率还须通过财务状态及动作单的冲正条件校验。 */
    @Select("""
            SELECT raw_reference_json FROM transaction_abnormal_event
            WHERE transaction_id = #{task.transactionId} AND transaction_date_time = #{task.transactionDateTime}
              AND operation_id = #{task.operationId} AND merchant_id = #{task.merchantId}
              AND abnormal_event_id = #{originalTaskNo} AND source_record_id = #{originalTaskNo}
              AND source_record_type = 'SETTLEMENT_PROJECTION_TASK' AND event_status = 'RESOLVED'
              AND abnormal_type = 'SETTLEMENT_FEE_REFERENCE_RATE' AND deleted = 0
            """)
    String selectReferenceAudit(@Param("task") SettlementProjectionTaskDO task,
                                @Param("originalTaskNo") String originalTaskNo);
}
