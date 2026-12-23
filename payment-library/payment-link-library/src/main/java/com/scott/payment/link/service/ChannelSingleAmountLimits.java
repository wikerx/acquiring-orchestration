package com.scott.payment.link.service;

import com.baomidou.dynamic.datasource.annotation.DS;
import com.scott.payment.component.core.openapi.result.OpenApiResultCode;
import com.scott.payment.component.db.constant.DataSourceName;
import com.scott.payment.link.service.ChannelSingleAmountLimitRepository.Rule;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;

/** 对已换算的渠道金额应用启用的单笔限额，限额数值仅在服务端使用。 */
@Service
public class ChannelSingleAmountLimits {

    /** 内部交易失败标识，用于区分单笔限额与其他渠道拒绝原因。 */
    public static final String FAILURE_CODE = "SINGLE_AMOUNT_LIMIT_EXCEEDED";

    /** 对外响应沿用 OpenAPI 统一的单笔限额错误码。 */
    public static final String PUBLIC_CODE = OpenApiResultCode.SINGLE_AMOUNT_LIMIT_EXCEEDED.getCode();

    /** 向付款人提示更换支付方式，不披露渠道阈值。 */
    public static final String FAILURE_MESSAGE = "Choose another payment method or contact the merchant.";

    private static final BigDecimal DEVELOPMENT_WALLET_MAX = new BigDecimal("10000.00");

    private final ChannelSingleAmountLimitRepository repository;

    public ChannelSingleAmountLimits(JdbcTemplate jdbc) {
        this.repository = new ChannelSingleAmountLimitRepository(jdbc);
    }

    /** 开发钱包的单笔上限按主单位比较，金额等于 10000.00 时仍可继续校验。 */
    public static boolean exceedsDevelopmentWalletMaximum(BigDecimal amount) {
        return amount.compareTo(DEVELOPMENT_WALLET_MAX) > 0;
    }

    /**
     * 在独立主库只读事务中读取指定渠道和币种已启用的收单单笔限额。
     * 渠道集合为空或币种未指定时返回空规则集，由调用方处理其他准入条件。
     */
    @DS(DataSourceName.MASTER)
    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    public Rules load(Collection<Long> channelIds, String currency) {
        if (channelIds.isEmpty() || currency == null) {
            return new Rules(List.of());
        }
        return new Rules(repository.findEnabled(channelIds, currency));
    }

    /** 一次查询得到的不可变限额集合，可在同币种的候选渠道间复用。 */
    public static final class Rules {

        private final List<Rule> rules;

        private Rules(List<Rule> rules) {
            this.rules = List.copyOf(rules);
        }

        /**
         * 按渠道、支付方式和品牌匹配规则，其中 ALL 覆盖该维度的任意取值。
         * 已换算的渠道金额低于下限或高于上限时拒绝，边界值和未提供金额均不触发本项拒绝。
         */
        public boolean rejects(Long channelId, String method, String brand, BigDecimal amount) {
            if (amount == null || channelId == null) {
                return false;
            }
            return rules.stream().anyMatch(rule -> rule.channelId() == channelId
                    && matches(rule.method(), method) && matches(rule.brand(), brand)
                    && (rule.minimum() ? amount.compareTo(rule.amount()) < 0 : amount.compareTo(rule.amount()) > 0));
        }

        private static boolean matches(String scope, String value) {
            return "ALL".equalsIgnoreCase(scope) || scope.equalsIgnoreCase(value);
        }
    }
}
