package com.scott.payment.settlement.service;

import com.scott.payment.finance.settlement.model.SettlementRateModels.LockedRate;
import com.scott.payment.finance.settlement.model.SettlementRateModels.RateMatrix;
import com.scott.payment.settlement.dto.SettlementCurrency;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.Set;

/**
 * 批次统一汇率解析边界，批量选择直接、反向或系统恒等报价并返回可持久化不可变矩阵。
 */
public interface SettlementRateResolutionService {

    /**
     * 仅为未发生换汇的费用投影查找当日已生效、未过期的参考价，沿用结算来源优先级和方向规则。
     *
     * @param source 动作原币种
     * @param target 实际费用结算币种
     * @param now 与结算报价表一致的业务时间
     * @return 当日可用的跨币种直接汇率，无合规报价时为空
     */
    Optional<LockedRate> resolveTodayReference(SettlementCurrency source, SettlementCurrency target,
                                               LocalDateTime now);


    /**
     * 解析全部原币种到单一目标币种的完整矩阵。
     *
     * @param currencies 原币种和 ISO exponent 集合
     * @param targetCurrency 批次目标币种
     * @param targetCurrencyExponent 目标币种 exponent
     * @param valuationTime 本批统一估值时间
     * @return 可持久化锁定矩阵
     */
    RateMatrix resolve(Set<SettlementCurrency> currencies,
                       String targetCurrency,
                       int targetCurrencyExponent,
                       LocalDateTime valuationTime);
}
