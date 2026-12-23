package com.scott.payment.link.service;

import com.scott.payment.component.db.route.model.MerchantRouteProfile;
import com.scott.payment.link.model.PaymentLinkManagementModels.AllowedMethod;
import com.scott.payment.link.model.PaymentLinkManagementModels.AmountCheck;

import java.math.BigDecimal;
import java.util.List;

/** 基于一次准入快照判断链接金额是否明确超限，不访问数据库，也不替代付款时的实时选路。 */
final class PaymentLinkAmountPolicy {

    private final boolean developmentLinkScopeEnabled;
    private final PaymentLinkCapabilityResolver resolver = new PaymentLinkCapabilityResolver();

    PaymentLinkAmountPolicy(boolean developmentLinkScopeEnabled) {
        this.developmentLinkScopeEnabled = developmentLinkScopeEnabled;
    }

    /** 仅过滤已准入方式，按请求顺序去重。没有合适候选与候选金额超限分开处理。 */
    List<String> unavailable(AmountCheck input, BigDecimal amount, List<String> eligibleKeys,
            PaymentLinkMethodScope.Snapshot snapshot, ChannelSingleAmountLimits.Rules rules) {
        return input.paymentMethodKeys().stream().distinct().filter(eligibleKeys::contains)
                .filter(key -> rejectsEveryCandidate(key, input.currency(), amount, snapshot, rules))
                .toList();
    }

    /** 至少命中一个候选且全部明确超限才排除该方式，币种或报价不确定时留给付款链路判断。 */
    private boolean rejectsEveryCandidate(String key, String currency, BigDecimal amount,
            PaymentLinkMethodScope.Snapshot snapshot,
            ChannelSingleAmountLimits.Rules rules) {
        boolean card = key.startsWith("CARD_BRAND:");
        String code = key.substring(key.indexOf(':') + 1);
        String method = card ? "BANK_CARD" : code;
        var requested = new AllowedMethod();
        requested.setPaymentMethod(method);
        requested.setBrands(card ? List.of(code) : List.of());
        var requestedMethods = List.of(requested);
        boolean found = false;
        for (var route : snapshot.profile().getRouteOptions()) {
            var candidate = new MerchantRouteProfile();
            candidate.setRouteOptions(List.of(route));
            if (resolver.resolve(candidate, requestedMethods, null, snapshot.evaluatedAt()).isEmpty()) {
                continue;
            }
            // 创建链接时没有付款国家及换汇报价。存在不确定的候选时由付款时的实际路由判断。
            if (resolver.resolve(candidate, requestedMethods, currency, snapshot.evaluatedAt()).isEmpty()
                    || (route.getDefaultTransactionCurrency() != null
                            && !currency.equalsIgnoreCase(route.getDefaultTransactionCurrency()))) {
                return false;
            }
            if (!exceedsWalletLimit(method, route.getChannelCode(), amount)
                    && !rules.rejects(route.getChannelId(), method, card ? code : null, amount)) {
                return false;
            }
            found = true;
        }
        return found;
    }

    /** 开发钱包上限仅约束指定的模拟渠道，不能套到其他渠道或生产环境。 */
    private boolean exceedsWalletLimit(String method, String channelCode, BigDecimal amount) {
        return developmentLinkScopeEnabled && PaymentLinkMethodScope.supportsDevelopmentWallet(method)
                && "SCOTT_CHANNEL_A".equals(channelCode)
                && ChannelSingleAmountLimits.exceedsDevelopmentWalletMaximum(amount);
    }
}
