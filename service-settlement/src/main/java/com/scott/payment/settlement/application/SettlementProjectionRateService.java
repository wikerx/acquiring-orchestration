package com.scott.payment.settlement.application;

import com.scott.payment.component.core.json.JsonUtils;
import com.scott.payment.finance.settlement.model.SettlementRateModels.LockedRate;
import com.scott.payment.settlement.dto.SettlementCurrency;
import com.scott.payment.settlement.entity.SettlementOperationIdentityDO;
import com.scott.payment.settlement.entity.SettlementProjectionTaskDO;
import com.scott.payment.settlement.mapper.SettlementProjectionRateMapper;
import com.scott.payment.settlement.service.SettlementRateResolutionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 失败交易只收取固定美元风控费时，交易原币没有参与换汇。
 * 在原投影事务内记录查询参考价，金额始终来自已经入账的任务。
 */
@Service
public class SettlementProjectionRateService {

    private static final Logger LOGGER = LoggerFactory.getLogger(SettlementProjectionRateService.class);
    private final SettlementProjectionRateMapper mapper;
    private final SettlementRateResolutionService rates;

    public SettlementProjectionRateService(SettlementProjectionRateMapper mapper,
                                           SettlementRateResolutionService rates) {
        this.mapper = mapper;
        this.rates = rates;
    }

    /**
     * 原批缺少交易币种直汇率时才调用。冲正只读原审计，重试时由任务认领和审计唯一键保护。
     *
     * @param task 已在当前事务认领的任务
     * @param operation 已核对身份的交易动作
     * @param now 本轮投影业务时间
     * @return 可写入查询投影的参考汇率
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public BigDecimal referenceRate(SettlementProjectionTaskDO task, SettlementOperationIdentityDO operation,
                                    LocalDateTime now) {
        String source = operation.getTransactionCurrency();
        if (!"FAILED".equals(operation.getTransactionStatus())
                || !("PAYMENT".equals(operation.getTransactionType())
                    || "PRE_AUTHORIZATION".equals(operation.getTransactionType()))
                || !"USD".equals(task.getSettlementCurrency()) || "USD".equals(source)
                || task.getSettlementAmount() == null || task.getSettlementAmount().signum() >= 0) {
            throw new IllegalStateException("settlement projection requires the original locked rate");
        }
        if ("REVERSE".equals(task.getProjectionAction())) {
            return originalReference(task, source);
        }
        if (!"SETTLE".equals(task.getProjectionAction()) || operation.getCurrencyExponent() == null) {
            throw new IllegalStateException("settlement projection action or currency exponent is invalid");
        }
        String detailNo = mapper.selectOnlyFixedFee(task);
        if (detailNo == null || detailNo.isBlank()
                || !Integer.valueOf(2).equals(mapper.countVerifiedFeeLines(task, source, detailNo))) {
            throw new IllegalStateException("settlement projection fee evidence is incomplete");
        }
        LockedRate rate = rates.resolveTodayReference(
                new SettlementCurrency(source, operation.getCurrencyExponent()),
                new SettlementCurrency(task.getSettlementCurrency(), 2), now)
                .orElseThrow(ReferenceRateUnavailable::new);
        ReferenceAudit audit = new ReferenceAudit(task.getSettlementBatchNo(), source,
                task.getSettlementCurrency(), rate.directRate().toPlainString(), rate.rateSource(),
                rate.quoteId(), rate.sourceQuoteDirection().name(), rate.effectiveTime(), now);
        if (mapper.insertReferenceAudit(task, operation, JsonUtils.toJsonString(audit), now) != 1) {
            throw new IllegalStateException("settlement reference audit was not recorded");
        }
        LOGGER.warn("固定风控费投影采用当日参考价，等待投影事务提交, event: SETTLEMENT_FEE_REFERENCE_RATE, taskNo: {}, source: {}, target: {}, quoteId: {}",
                task.getTaskNo(), source, task.getSettlementCurrency(), rate.quoteId());
        return rate.directRate();
    }

    /** 冲正禁止重新估值，原财务、动作及主单更新仍逐项核对已投影的金额和汇率。 */
    private BigDecimal originalReference(SettlementProjectionTaskDO task, String source) {
        String original = mapper.selectOriginalTaskNo(task);
        ReferenceAudit audit = original == null ? null
                : JsonUtils.parseObject(mapper.selectReferenceAudit(task, original), ReferenceAudit.class);
        if (audit == null || !task.getOriginalBatchNo().equals(audit.batchNo())
                || !source.equals(audit.source()) || !task.getSettlementCurrency().equals(audit.target())
                || audit.quoteId() == null || audit.quoteId().isBlank()
                || audit.rateSource() == null || audit.rateSource().isBlank()
                || !("DIRECT".equals(audit.direction()) || "INVERSE".equals(audit.direction()))
                || audit.effectiveTime() == null || audit.projectedAt() == null || audit.directRate() == null
                || !audit.effectiveTime().toLocalDate().equals(audit.projectedAt().toLocalDate())
                || audit.effectiveTime().isAfter(audit.projectedAt())) {
            throw new IllegalStateException("original settlement reference audit is missing or inconsistent");
        }
        return new BigDecimal(audit.directRate());
    }

    /** 以十进制字符串保存直接汇率，避免 JSON 数值往返造成精度变化。 */
    record ReferenceAudit(String batchNo, String source, String target, String directRate,
                          String rateSource, String quoteId, String direction,
                          LocalDateTime effectiveTime, LocalDateTime projectedAt) {
    }

    /** 当天无生效报价时由投影任务独立记录稳定失败码，继续走既有退避。 */
    static final class ReferenceRateUnavailable extends IllegalStateException {
        ReferenceRateUnavailable() {
            super("no effective settlement reference quote for the current day");
        }
    }
}
