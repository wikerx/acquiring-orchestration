package com.scott.payment.clearing.service.impl;

import com.scott.payment.clearing.domain.model.ClearingCalculationModels.ClearingCalculationCommand;
import com.scott.payment.clearing.domain.model.ClearingCalculationModels.ClearingCalculationResult;
import com.scott.payment.clearing.domain.model.ClearingOperationFacts;
import com.scott.payment.clearing.domain.state.ClearingFailureCodeEnum;
import com.scott.payment.clearing.exception.ClearingProcessingException;
import com.scott.payment.finance.fee.core.FeeComponentCalculator;
import com.scott.payment.finance.fee.core.FeeRefundCalculator;
import com.scott.payment.finance.fee.model.FeeCalculationModels.FeeComponentType;
import com.scott.payment.finance.fee.model.FeeCalculationModels.FeeMode;
import com.scott.payment.finance.fee.model.FeeCalculationModels.FeeRuleSnapshot;
import com.scott.payment.finance.fee.model.FeeCalculationModels.FeeEvaluationStatus;
import com.scott.payment.finance.fee.model.FeeCalculationModels.TierContext;
import com.scott.payment.finance.fee.model.FeeCalculationModels.TierMetric;
import com.scott.payment.finance.fee.model.FeeCalculationModels.FeeTierSnapshot;
import com.scott.payment.finance.fee.model.FeeConfigurationSnapshotModels.FeeCurrencyPolicy;
import com.scott.payment.finance.fee.model.FeeConfigurationSnapshotModels.FeeRuleConfigurationSnapshot;
import com.scott.payment.finance.fee.model.FeeConfigurationSnapshotModels.FeeVersionSnapshot;
import com.scott.payment.finance.fee.model.FeeConfigurationSnapshotModels.PercentageBasis;
import com.scott.payment.finance.fee.model.FeeConfigurationSnapshotModels.RefundFeeReturnPolicy;
import com.scott.payment.finance.fee.model.FeeConfigurationSnapshotModels.ReserveBasis;
import com.scott.payment.finance.fee.model.FeeConfigurationSnapshotModels.ReservePolicySnapshot;
import com.scott.payment.finance.fee.model.FeeConfigurationSnapshotModels.ReserveRefundPolicy;
import com.scott.payment.finance.fee.model.FeeRefundCalculationModels.FeeRefundCommand;
import com.scott.payment.finance.fee.model.FeeRefundCalculationModels.FeeRefundPolicy;
import com.scott.payment.finance.fee.model.FeeRefundCalculationModels.RefundableFeeComponent;
import com.scott.payment.finance.money.model.Money;
import com.scott.payment.finance.reserve.model.ReserveCalculationModels.ReserveReturnCommand;
import com.scott.payment.finance.reserve.core.ReserveCalculator;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 验证清分编排保持标签币种百分比、USD固定费和上下限、独立标签币种保证金的业务边界。
 */
class DefaultClearingCalculationServiceTest {

    private final DefaultClearingCalculationService service = new DefaultClearingCalculationService();

    @Test
    void calculateShouldKeepPercentageInLabelCurrencyAndFixedFeeInUsd() {
        ClearingCalculationResult result = service.calculate(command("SUCCESS"));

        assertThat(result.required()).isTrue();
        assertThat(result.principal().amount()).isEqualByComparingTo("100.00");
        assertThat(result.principal().currency()).isEqualTo("EUR");
        assertThat(result.principalDirection().name()).isEqualTo("CREDIT");
        assertThat(result.fees()).hasSize(1);
        assertThat(result.fees().get(0).result().feeEvaluationStatus())
                .isEqualTo(FeeEvaluationStatus.PENDING_SETTLEMENT_RATE);
        assertThat(result.fees().get(0).result().components())
                .extracting(component -> component.componentType())
                .containsExactly(FeeComponentType.PERCENTAGE, FeeComponentType.FIXED);
        assertThat(result.fees().get(0).result().components())
                .extracting(component -> component.amount().currency())
                .containsExactly("EUR", "USD");
        assertThat(result.fees().get(0).result().components())
                .extracting(component -> component.amount().amount())
                .containsExactly(new BigDecimal("2.30"), new BigDecimal("0.30"));
        assertThat(result.reserve()).isNotNull();
        assertThat(result.reserve().amount().currency()).isEqualTo("EUR");
        assertThat(result.reserve().amount().amount()).isEqualByComparingTo("10.00");
    }

    @Test
    void calculateShouldNeverChargeDisputeEventFeesForTransactions() {
        ClearingCalculationCommand base = command("SUCCESS");
        FeeVersionSnapshot original = base.feeSnapshot();
        FeeRuleSnapshot eventAmount = new FeeRuleSnapshot(201L, FeeMode.STANDARD, BigDecimal.ZERO,
                new Money(new BigDecimal("15.00"), "USD", 2), null, null, null);
        FeeRuleConfigurationSnapshot rdr = new FeeRuleConfigurationSnapshot(
                201L, "RDR_FEE", "ALL", "ALL", "ALL", "NONE", "SUCCESS", eventAmount, List.of());
        FeeRuleConfigurationSnapshot ethoca = new FeeRuleConfigurationSnapshot(
                202L, "ETHOCA_ALERT_FEE", "NONE", "NONE", "ALL", "NONE", "NO_CHARGE",
                new FeeRuleSnapshot(202L, FeeMode.STANDARD, BigDecimal.ZERO, eventAmount.fixedFeeUsd(),
                        null, null, null), List.of());
        FeeVersionSnapshot snapshot = new FeeVersionSnapshot(
                original.schemaVersion(), original.merchantId(), original.feePlanId(), original.feePlanVersionId(),
                original.feePlanVersionNo(), original.pricingLockTime(), original.settlementCurrency(),
                original.percentageBasis(), original.feeCurrencyPolicy(), original.roundingMode(), original.reserve(),
                original.refundFeeReturnPolicy(), List.of(original.rules().get(0), rdr, ethoca), original.snapshotHash());

        ClearingCalculationResult result = service.calculate(new ClearingCalculationCommand(
                base.operation(), snapshot, base.paymentType(), base.paymentMethod(),
                base.occurredRiskServices(), base.tierContexts(), null, null));

        assertThat(result.fees()).extracting(fee -> fee.rule().feeCategory()).containsExactly("TRANSACTION_FEE");
    }

    @Test
    void calculateShouldNotChargeSuccessOnlyRuleForFailedPayment() {
        ClearingCalculationResult result = service.calculate(command("FAILED"));

        assertThat(result.required()).isFalse();
        assertThat(result.principal()).isNull();
        assertThat(result.fees()).isEmpty();
        assertThat(result.reserve()).isNull();
    }

    @Test
    void calculateShouldSkipSettlementFxFeeForSameLabelAndSettlementCurrency() {
        ClearingCalculationCommand base = command("SUCCESS");
        FeeRuleSnapshot fxRule = new FeeRuleSnapshot(
                202L, FeeMode.STANDARD, new BigDecimal("1.5"),
                new Money(new BigDecimal("0.20"), "USD", 2), null, null, null);
        FeeRuleConfigurationSnapshot configuredFxRule = new FeeRuleConfigurationSnapshot(
                202L, "SETTLEMENT_FX_FEE", "ALL", "ALL", "ALL", "NONE",
                "NOT_APPLICABLE", fxRule, List.of());
        FeeVersionSnapshot snapshot = new FeeVersionSnapshot(
                base.feeSnapshot().schemaVersion(), base.feeSnapshot().merchantId(),
                base.feeSnapshot().feePlanId(), base.feeSnapshot().feePlanVersionId(),
                base.feeSnapshot().feePlanVersionNo(), base.feeSnapshot().pricingLockTime(), "EUR",
                base.feeSnapshot().percentageBasis(), base.feeSnapshot().feeCurrencyPolicy(),
                base.feeSnapshot().roundingMode(), base.feeSnapshot().reserve(),
                base.feeSnapshot().refundFeeReturnPolicy(),
                List.of(base.feeSnapshot().rules().get(0), configuredFxRule),
                base.feeSnapshot().snapshotHash());

        ClearingCalculationResult result = service.calculate(new ClearingCalculationCommand(
                base.operation(), snapshot, base.paymentType(), base.paymentMethod(),
                base.occurredRiskServices(), base.tierContexts(), null, null));

        assertThat(result.fees()).extracting(fee -> fee.rule().feeCategory())
                .containsExactly("TRANSACTION_FEE");
    }

    @Test
    void calculateShouldChargeSettlementFxFeeForDifferentSettlementCurrency() {
        ClearingCalculationCommand base = command("SUCCESS");
        FeeRuleSnapshot fxRule = new FeeRuleSnapshot(
                202L, FeeMode.STANDARD, new BigDecimal("1.5"),
                new Money(new BigDecimal("0.20"), "USD", 2), null, null, null);
        FeeRuleConfigurationSnapshot configuredFxRule = new FeeRuleConfigurationSnapshot(
                202L, "SETTLEMENT_FX_FEE", "ALL", "ALL", "ALL", "NONE",
                "NOT_APPLICABLE", fxRule, List.of());
        FeeVersionSnapshot source = base.feeSnapshot();
        FeeVersionSnapshot snapshot = new FeeVersionSnapshot(
                source.schemaVersion(), source.merchantId(), source.feePlanId(), source.feePlanVersionId(),
                source.feePlanVersionNo(), source.pricingLockTime(), source.settlementCurrency(),
                source.percentageBasis(), source.feeCurrencyPolicy(), source.roundingMode(), source.reserve(),
                source.refundFeeReturnPolicy(), List.of(source.rules().get(0), configuredFxRule),
                source.snapshotHash());

        ClearingCalculationResult result = service.calculate(new ClearingCalculationCommand(
                base.operation(), snapshot, base.paymentType(), base.paymentMethod(),
                base.occurredRiskServices(), base.tierContexts(), null, null));

        assertThat(result.fees()).extracting(fee -> fee.rule().feeCategory())
                .containsExactly("TRANSACTION_FEE", "SETTLEMENT_FX_FEE");
    }

    @Test
    void calculateShouldNotChargeSettlementFxFeeForAuthorizationWithoutSettlementPrincipal() {
        ClearingCalculationCommand base = command("SUCCESS");
        ClearingOperationFacts source = base.operation();
        ClearingOperationFacts authorization = new ClearingOperationFacts(
                source.transactionId(), source.operationId(), source.sourceTransactionId(), source.merchantId(),
                source.merchantOrderNo(), "AUTHORIZATION", source.transactionStatus(), source.labelCurrency(),
                source.labelAmount(), source.approvedCurrency(), source.approvedAmount(),
                source.transactionCurrency(), source.transactionAmount(), source.currencyExponent(),
                source.transactionDateTime(), source.transactionUtcTime(), source.transactionTimeZone(),
                source.operationVersion());
        FeeRuleSnapshot fxRule = new FeeRuleSnapshot(
                202L, FeeMode.STANDARD, new BigDecimal("1.5"),
                new Money(new BigDecimal("0.20"), "USD", 2), null, null, null);
        FeeRuleConfigurationSnapshot configuredFxRule = new FeeRuleConfigurationSnapshot(
                202L, "SETTLEMENT_FX_FEE", "ALL", "ALL", "ALL", "NONE",
                "NOT_APPLICABLE", fxRule, List.of());
        FeeVersionSnapshot sourceSnapshot = base.feeSnapshot();
        FeeVersionSnapshot snapshot = new FeeVersionSnapshot(
                sourceSnapshot.schemaVersion(), sourceSnapshot.merchantId(), sourceSnapshot.feePlanId(),
                sourceSnapshot.feePlanVersionId(), sourceSnapshot.feePlanVersionNo(),
                sourceSnapshot.pricingLockTime(), sourceSnapshot.settlementCurrency(),
                sourceSnapshot.percentageBasis(), sourceSnapshot.feeCurrencyPolicy(),
                sourceSnapshot.roundingMode(), sourceSnapshot.reserve(),
                sourceSnapshot.refundFeeReturnPolicy(), List.of(configuredFxRule),
                sourceSnapshot.snapshotHash());

        ClearingCalculationResult result = service.calculate(new ClearingCalculationCommand(
                authorization, snapshot, base.paymentType(), base.paymentMethod(), Set.of(), Map.of(), null, null));

        assertThat(result.required()).isFalse();
        assertThat(result.principal()).isNull();
        assertThat(result.fees()).isEmpty();
    }

    @Test
    void calculateShouldKeepPrincipalInLabelCurrencyWhenApprovedCurrencyDiffers() {
        ClearingCalculationCommand base = command("SUCCESS");
        ClearingOperationFacts original = base.operation();
        ClearingOperationFacts operation = new ClearingOperationFacts(
                original.transactionId(), original.operationId(), original.sourceTransactionId(),
                original.merchantId(), original.merchantOrderNo(), original.transactionType(),
                original.transactionStatus(), original.labelCurrency(), original.labelAmount(),
                "JPY", new BigDecimal("100"), original.transactionCurrency(),
                original.transactionAmount(), original.currencyExponent(), original.transactionDateTime(),
                original.transactionUtcTime(), original.transactionTimeZone(), original.operationVersion());

        ClearingCalculationResult result = service.calculate(new ClearingCalculationCommand(
                operation, base.feeSnapshot(), base.paymentType(), base.paymentMethod(),
                base.occurredRiskServices(), base.tierContexts(), base.feeRefundCommand(),
                base.reserveReturnCommand()));

        assertThat(result.principal()).isEqualTo(new Money(new BigDecimal("100.00"), "EUR", 2));
    }

    @Test
    void calculateShouldIgnoreChannelApprovedAmountPrecisionForMerchantClearing() {
        ClearingCalculationCommand base = command("SUCCESS");
        ClearingOperationFacts original = base.operation();
        ClearingOperationFacts operation = new ClearingOperationFacts(
                original.transactionId(), original.operationId(), original.sourceTransactionId(),
                original.merchantId(), original.merchantOrderNo(), original.transactionType(),
                original.transactionStatus(), original.labelCurrency(), original.labelAmount(),
                "JPY", new BigDecimal("100.5"), original.transactionCurrency(),
                original.transactionAmount(), original.currencyExponent(), original.transactionDateTime(),
                original.transactionUtcTime(), original.transactionTimeZone(), original.operationVersion());

        ClearingCalculationResult result = service.calculate(new ClearingCalculationCommand(
                operation, base.feeSnapshot(), base.paymentType(), base.paymentMethod(),
                base.occurredRiskServices(), base.tierContexts(), base.feeRefundCommand(),
                base.reserveReturnCommand()));

        assertThat(result.principal()).isEqualTo(new Money(new BigDecimal("100.00"), "EUR", 2));
    }

    /**
     * 标签币种与系统交易币种不同时，各自使用自身 ISO exponent，不得交叉校验。
     */
    @Test
    void calculateShouldAcceptJpyLabelWithUsdTransactionExponent() {
        ClearingCalculationCommand base = command("SUCCESS");
        ClearingOperationFacts original = base.operation();
        ClearingOperationFacts operation = new ClearingOperationFacts(
                original.transactionId(), original.operationId(), original.sourceTransactionId(),
                original.merchantId(), original.merchantOrderNo(), original.transactionType(),
                original.transactionStatus(), "JPY", new BigDecimal("112"),
                "USD", new BigDecimal("0.71"), "USD", new BigDecimal("0.71"), 2,
                original.transactionDateTime(), original.transactionUtcTime(),
                original.transactionTimeZone(), original.operationVersion());

        ClearingCalculationResult result = service.calculate(new ClearingCalculationCommand(
                operation, base.feeSnapshot(), base.paymentType(), base.paymentMethod(),
                base.occurredRiskServices(), base.tierContexts(), null, null));

        assertThat(result.principal()).isEqualTo(new Money(new BigDecimal("112"), "JPY", 0));
        assertThat(result.fees().get(0).result().components().get(0).amount())
                .isEqualTo(new Money(new BigDecimal("3"), "JPY", 0));
        assertThat(result.reserve().amount()).isEqualTo(new Money(new BigDecimal("11"), "JPY", 0));
    }

    /**
     * JPY 标签金额不得携带有效小数，避免清分阶段隐式舍入资金事实。
     */
    @Test
    void calculateShouldRejectJpyLabelAmountWithFraction() {
        ClearingCalculationCommand base = command("SUCCESS");
        ClearingOperationFacts original = base.operation();
        ClearingOperationFacts operation = new ClearingOperationFacts(
                original.transactionId(), original.operationId(), original.sourceTransactionId(),
                original.merchantId(), original.merchantOrderNo(), original.transactionType(),
                original.transactionStatus(), "JPY", new BigDecimal("112.5"),
                "USD", new BigDecimal("0.71"), "USD", new BigDecimal("0.71"), 2,
                original.transactionDateTime(), original.transactionUtcTime(),
                original.transactionTimeZone(), original.operationVersion());

        assertThatThrownBy(() -> service.calculate(new ClearingCalculationCommand(
                operation, base.feeSnapshot(), base.paymentType(), base.paymentMethod(),
                base.occurredRiskServices(), base.tierContexts(), null, null)))
                .isInstanceOfSatisfying(ClearingProcessingException.class, failure ->
                        assertThat(failure.getFailureCode()).isEqualTo(ClearingFailureCodeEnum.AMOUNT_INVALID));
    }

    /**
     * 渠道金额完整时也不能替代缺失的商户标签金额。
     */
    @Test
    void calculateShouldRejectMissingLabelAmountInsteadOfFallingBackToChannelAmount() {
        ClearingCalculationCommand base = command("SUCCESS");
        ClearingOperationFacts original = base.operation();
        ClearingOperationFacts operation = new ClearingOperationFacts(
                original.transactionId(), original.operationId(), original.sourceTransactionId(),
                original.merchantId(), original.merchantOrderNo(), original.transactionType(),
                original.transactionStatus(), original.labelCurrency(), null,
                "USD", new BigDecimal("110.00"), "USD", new BigDecimal("110.00"), 2,
                original.transactionDateTime(), original.transactionUtcTime(),
                original.transactionTimeZone(), original.operationVersion());

        assertThatThrownBy(() -> service.calculate(new ClearingCalculationCommand(
                operation, base.feeSnapshot(), base.paymentType(), base.paymentMethod(),
                base.occurredRiskServices(), base.tierContexts(), null, null)))
                .isInstanceOfSatisfying(ClearingProcessingException.class, failure ->
                        assertThat(failure.getFailureCode()).isEqualTo(ClearingFailureCodeEnum.AMOUNT_INVALID));
    }

    /**
     * 渠道交易 exponent 不得影响商户标签币种本金、费用和保证金。
     */
    @Test
    void calculateShouldKeepMerchantClearingIndependentFromChannelTransactionExponent() {
        ClearingCalculationCommand base = command("SUCCESS");
        ClearingOperationFacts original = base.operation();
        ClearingOperationFacts operation = new ClearingOperationFacts(
                original.transactionId(), original.operationId(), original.sourceTransactionId(),
                original.merchantId(), original.merchantOrderNo(), original.transactionType(),
                original.transactionStatus(), "JPY", new BigDecimal("112"),
                "USD", new BigDecimal("0.71"), "USD", new BigDecimal("0.71"), 0,
                original.transactionDateTime(), original.transactionUtcTime(),
                original.transactionTimeZone(), original.operationVersion());

        ClearingCalculationResult result = service.calculate(new ClearingCalculationCommand(
                operation, base.feeSnapshot(), base.paymentType(), base.paymentMethod(),
                base.occurredRiskServices(), base.tierContexts(), null, null));

        assertThat(result.principal()).isEqualTo(new Money(new BigDecimal("112"), "JPY", 0));
    }

    @Test
    void calculateShouldAcceptThreeDecimalCurrencyFacts() {
        ClearingCalculationCommand base = command("SUCCESS");
        ClearingOperationFacts original = base.operation();
        ClearingOperationFacts operation = new ClearingOperationFacts(
                original.transactionId(), original.operationId(), original.sourceTransactionId(),
                original.merchantId(), original.merchantOrderNo(), original.transactionType(),
                original.transactionStatus(), "KWD", new BigDecimal("100.125"),
                "USD", new BigDecimal("0.71"), "USD", new BigDecimal("0.71"), 2,
                original.transactionDateTime(), original.transactionUtcTime(),
                original.transactionTimeZone(), original.operationVersion());

        ClearingCalculationResult result = service.calculate(new ClearingCalculationCommand(
                operation, base.feeSnapshot(), base.paymentType(), base.paymentMethod(),
                base.occurredRiskServices(), base.tierContexts(), base.feeRefundCommand(),
                base.reserveReturnCommand()));

        assertThat(result.principal()).isEqualTo(new Money(new BigDecimal("100.125"), "KWD", 3));
        assertThat(result.fees().get(0).result().components().get(0).amount().exponent()).isEqualTo(3);
        assertThat(result.reserve().amount().amount()).isEqualByComparingTo("10.013");
    }

    @Test
    void calculateRefundShouldSeparateRefundFeeOriginalFeeReturnAndReserveReturn() {
        ClearingCalculationCommand payment = command("SUCCESS");
        ClearingOperationFacts refund = new ClearingOperationFacts(
                "TX-R1", "OP-1", "TX-1", "M-1", "ORDER-1", "REFUND", "SUCCESS",
                "EUR", new BigDecimal("20.00"), "EUR", new BigDecimal("20.00"),
                "EUR", new BigDecimal("20.00"), 2,
                LocalDateTime.of(2026, 8, 27, 8, 30),
                LocalDateTime.of(2026, 8, 27, 0, 30), "Asia/Shanghai", 1);
        FeeRuleSnapshot refundRule = new FeeRuleSnapshot(
                201L, FeeMode.STANDARD, new BigDecimal("1"), null, null, null, null);
        FeeRuleConfigurationSnapshot configuredRefundRule = new FeeRuleConfigurationSnapshot(
                201L, "REFUND_FEE", "REFUND", "BANK_CARD", "VISA", "NONE", "SUCCESS",
                refundRule, List.of());
        FeeVersionSnapshot refundSnapshot = new FeeVersionSnapshot(
                3, "M-1", 20L, 21L, 1,
                LocalDateTime.of(2026, 8, 27, 8, 29), "USD",
                PercentageBasis.LABEL_AMOUNT,
                FeeCurrencyPolicy.LABEL_PERCENTAGE_USD_FIXED_LIMITS,
                RoundingMode.HALF_UP,
                payment.feeSnapshot().reserve(), RefundFeeReturnPolicy.NONE,
                List.of(configuredRefundRule), "b".repeat(64));
        FeeRefundCommand feeRefund = new FeeRefundCommand(
                FeeRefundPolicy.PROPORTIONAL, new Money(new BigDecimal("20.00"), "EUR", 2),
                new Money(new BigDecimal("100.00"), "EUR", 2),
                new Money(BigDecimal.ZERO, "EUR", 2),
                List.of(new RefundableFeeComponent("CD-SOURCE-FEE",
                        new Money(new BigDecimal("2.30"), "EUR", 2),
                        new Money(BigDecimal.ZERO, "EUR", 2))), RoundingMode.HALF_UP);
        ReserveReturnCommand reserveReturn = new ReserveReturnCommand(
                new Money(new BigDecimal("20.00"), "EUR", 2),
                new Money(new BigDecimal("100.00"), "EUR", 2),
                new Money(BigDecimal.ZERO, "EUR", 2), new BigDecimal("10"),
                new Money(new BigDecimal("10.00"), "EUR", 2),
                new Money(BigDecimal.ZERO, "EUR", 2), RoundingMode.HALF_UP);

        ClearingCalculationResult result = service.calculate(new ClearingCalculationCommand(
                refund, refundSnapshot, "BANK_CARD", "VISA", Set.of(), Map.of(),
                feeRefund, reserveReturn));

        assertThat(result.principalDirection()).isEqualTo(
                com.scott.payment.finance.fee.model.FeeCalculationModels.EntryDirection.DEBIT);
        assertThat(result.fees()).singleElement().satisfies(fee ->
                assertThat(fee.result().components()).singleElement().satisfies(component ->
                        assertThat(component.amount().amount()).isEqualByComparingTo("0.20")));
        assertThat(result.feeRefund().components()).singleElement().satisfies(component ->
                assertThat(component.amount().amount()).isEqualByComparingTo("0.46"));
        assertThat(result.reserve().amount().amount()).isEqualByComparingTo("2.00");
    }

    @Test
    void calculateShouldKeepMerchantClearingIndependentFromStoredChannelExponent() {
        ClearingCalculationCommand base = command("SUCCESS");
        ClearingOperationFacts original = base.operation();
        ClearingOperationFacts invalidOperation = new ClearingOperationFacts(
                original.transactionId(), original.operationId(), original.sourceTransactionId(),
                original.merchantId(), original.merchantOrderNo(), original.transactionType(),
                original.transactionStatus(), original.labelCurrency(), original.labelAmount(),
                original.approvedCurrency(), original.approvedAmount(), original.transactionCurrency(),
                original.transactionAmount(), 3, original.transactionDateTime(),
                original.transactionUtcTime(), original.transactionTimeZone(), original.operationVersion());

        ClearingCalculationResult result = service.calculate(new ClearingCalculationCommand(
                invalidOperation, base.feeSnapshot(), base.paymentType(), base.paymentMethod(),
                base.occurredRiskServices(), base.tierContexts(), base.feeRefundCommand(),
                base.reserveReturnCommand()));

        assertThat(result.principal()).isEqualTo(new Money(new BigDecimal("100.00"), "EUR", 2));
    }

    @Test
    void calculateShouldClassifyMerchantSnapshotMismatchAsHashMismatch() {
        ClearingCalculationCommand base = command("SUCCESS");
        FeeVersionSnapshot original = base.feeSnapshot();
        FeeVersionSnapshot mismatchedSnapshot = new FeeVersionSnapshot(
                original.schemaVersion(), "M-2", original.feePlanId(), original.feePlanVersionId(),
                original.feePlanVersionNo(), original.pricingLockTime(), original.settlementCurrency(),
                original.percentageBasis(), original.feeCurrencyPolicy(), original.roundingMode(),
                original.reserve(), original.refundFeeReturnPolicy(), original.rules(), original.snapshotHash());

        assertThatThrownBy(() -> service.calculate(new ClearingCalculationCommand(
                base.operation(), mismatchedSnapshot, base.paymentType(), base.paymentMethod(),
                base.occurredRiskServices(), base.tierContexts(), base.feeRefundCommand(),
                base.reserveReturnCommand())))
                .isInstanceOfSatisfying(ClearingProcessingException.class, failure ->
                        assertThat(failure.getFailureCode())
                                .isEqualTo(ClearingFailureCodeEnum.FEE_SNAPSHOT_HASH_MISMATCH));
    }

    @Test
    void calculateShouldClassifyNonTerminalTransactionSeparately() {
        ClearingCalculationCommand base = command("PROCESSING");

        assertThatThrownBy(() -> service.calculate(base))
                .isInstanceOfSatisfying(ClearingProcessingException.class, failure ->
                        assertThat(failure.getFailureCode())
                                .isEqualTo(ClearingFailureCodeEnum.TRANSACTION_NOT_TERMINAL));
    }

    @Test
    void calculateShouldClassifyInvalidFrozenFeeRuleAsControlledConfigurationFailure() {
        ClearingCalculationCommand base = command("SUCCESS");
        FeeRuleConfigurationSnapshot originalRule = base.feeSnapshot().rules().get(0);
        FeeRuleConfigurationSnapshot invalidRule = new FeeRuleConfigurationSnapshot(
                originalRule.ruleId(), originalRule.feeCategory(), originalRule.transactionType(),
                originalRule.paymentType(), originalRule.paymentMethod(), originalRule.riskServiceType(),
                "UNSUPPORTED_TRIGGER", originalRule.calculationRule(), originalRule.tiers());
        FeeVersionSnapshot invalidSnapshot = new FeeVersionSnapshot(
                base.feeSnapshot().schemaVersion(), base.feeSnapshot().merchantId(),
                base.feeSnapshot().feePlanId(), base.feeSnapshot().feePlanVersionId(),
                base.feeSnapshot().feePlanVersionNo(), base.feeSnapshot().pricingLockTime(),
                base.feeSnapshot().settlementCurrency(), base.feeSnapshot().percentageBasis(),
                base.feeSnapshot().feeCurrencyPolicy(), base.feeSnapshot().roundingMode(),
                base.feeSnapshot().reserve(), base.feeSnapshot().refundFeeReturnPolicy(),
                List.of(invalidRule), base.feeSnapshot().snapshotHash());

        assertThatThrownBy(() -> service.calculate(new ClearingCalculationCommand(
                base.operation(), invalidSnapshot, base.paymentType(), base.paymentMethod(),
                base.occurredRiskServices(), base.tierContexts(), base.feeRefundCommand(),
                base.reserveReturnCommand())))
                .isInstanceOfSatisfying(ClearingProcessingException.class, failure ->
                        assertThat(failure.getFailureCode())
                                .isEqualTo(ClearingFailureCodeEnum.FEE_RULE_NOT_CONFIGURED));
    }

    @Test
    void calculateShouldClassifyFeeRefundValidationAsControlledCurrencyFailure() {
        FeeRefundCalculator refundCalculator = mock(FeeRefundCalculator.class);
        DefaultClearingCalculationService calculationService = new DefaultClearingCalculationService(
                new FeeComponentCalculator(), refundCalculator, new ReserveCalculator());
        ClearingCalculationCommand payment = command("SUCCESS");
        ClearingOperationFacts refund = new ClearingOperationFacts(
                "TX-R2", "OP-1", "TX-1", "M-1", "ORDER-1", "REFUND", "SUCCESS",
                "EUR", new BigDecimal("20.00"), "EUR", new BigDecimal("20.00"),
                "EUR", new BigDecimal("20.00"), 2,
                LocalDateTime.of(2026, 8, 27, 8, 30),
                LocalDateTime.of(2026, 8, 27, 0, 30), "Asia/Shanghai", 1);
        FeeRefundCommand feeRefund = new FeeRefundCommand(
                FeeRefundPolicy.PROPORTIONAL, new Money(new BigDecimal("20.00"), "EUR", 2),
                new Money(new BigDecimal("100.00"), "EUR", 2),
                new Money(BigDecimal.ZERO, "EUR", 2), List.of(), RoundingMode.HALF_UP);
        when(refundCalculator.calculate(any())).thenThrow(new IllegalArgumentException(
                "source fee component currency is inconsistent"));

        assertThatThrownBy(() -> calculationService.calculate(new ClearingCalculationCommand(
                refund, payment.feeSnapshot(), payment.paymentType(), payment.paymentMethod(),
                payment.occurredRiskServices(), payment.tierContexts(), feeRefund, null)))
                .isInstanceOfSatisfying(ClearingProcessingException.class, failure ->
                        assertThat(failure.getFailureCode())
                                .isEqualTo(ClearingFailureCodeEnum.FEE_COMPONENT_CURRENCY_INVALID));
    }

    @Test
    void calculateShouldClassifyReserveValidationAsControlledStateFailure() {
        ReserveCalculator reserveCalculator = mock(ReserveCalculator.class);
        DefaultClearingCalculationService calculationService = new DefaultClearingCalculationService(
                new FeeComponentCalculator(), new FeeRefundCalculator(), reserveCalculator);
        ClearingCalculationCommand command = command("SUCCESS");
        when(reserveCalculator.hold(any())).thenThrow(
                new IllegalArgumentException("reserve state facts are inconsistent"));

        assertThatThrownBy(() -> calculationService.calculate(command))
                .isInstanceOfSatisfying(ClearingProcessingException.class, failure ->
                        assertThat(failure.getFailureCode())
                                .isEqualTo(ClearingFailureCodeEnum.RESERVE_STATE_CONFLICT));
    }

    @Test
    void calculateShouldRetainMatchedZeroFeeTierForAccumulator() {
        ClearingCalculationCommand base = command("SUCCESS");
        FeeRuleSnapshot tierRule = new FeeRuleSnapshot(
                301L, FeeMode.TIER, BigDecimal.ZERO, null, null, null, TierMetric.COUNT);
        FeeRuleConfigurationSnapshot configuredRule = new FeeRuleConfigurationSnapshot(
                301L, "TRANSACTION_FEE", "PAYMENT", "BANK_CARD", "VISA", "NONE", "SUCCESS",
                tierRule, List.of(new FeeTierSnapshot(
                        302L, BigDecimal.ZERO, null, BigDecimal.ZERO, null, null, null)));
        FeeVersionSnapshot snapshot = new FeeVersionSnapshot(
                base.feeSnapshot().schemaVersion(), base.feeSnapshot().merchantId(),
                base.feeSnapshot().feePlanId(), base.feeSnapshot().feePlanVersionId(),
                base.feeSnapshot().feePlanVersionNo(), base.feeSnapshot().pricingLockTime(),
                base.feeSnapshot().settlementCurrency(), base.feeSnapshot().percentageBasis(),
                base.feeSnapshot().feeCurrencyPolicy(), base.feeSnapshot().roundingMode(),
                base.feeSnapshot().reserve(), base.feeSnapshot().refundFeeReturnPolicy(),
                List.of(configuredRule), base.feeSnapshot().snapshotHash());
        TierContext tierContext = new TierContext(4L, BigDecimal.ZERO, BigDecimal.ZERO);

        ClearingCalculationResult result = service.calculate(new ClearingCalculationCommand(
                base.operation(), snapshot, base.paymentType(), base.paymentMethod(),
                base.occurredRiskServices(), Map.of(301L, tierContext), null, null));

        assertThat(result.fees()).hasSize(1);
        assertThat(result.fees().get(0).tierContext()).isEqualTo(tierContext);
        assertThat(result.fees().get(0).result().matchedTierId()).isEqualTo(302L);
        assertThat(result.fees().get(0).result().components()).isEmpty();
    }

    @Test
    void calculateShouldNotTreatMatchedZeroFeeTierAsFinancialDetail() {
        ClearingCalculationCommand base = command("FAILED");
        FeeRuleSnapshot tierRule = new FeeRuleSnapshot(
                401L, FeeMode.TIER, BigDecimal.ZERO, null, null, null, TierMetric.COUNT);
        FeeRuleConfigurationSnapshot configuredRule = new FeeRuleConfigurationSnapshot(
                401L, "TRANSACTION_FEE", "PAYMENT", "BANK_CARD", "VISA", "NONE",
                "SUCCESS_OR_FAILURE", tierRule, List.of(new FeeTierSnapshot(
                        402L, BigDecimal.ZERO, null, BigDecimal.ZERO, null, null, null)));
        FeeVersionSnapshot snapshot = new FeeVersionSnapshot(
                base.feeSnapshot().schemaVersion(), base.feeSnapshot().merchantId(),
                base.feeSnapshot().feePlanId(), base.feeSnapshot().feePlanVersionId(),
                base.feeSnapshot().feePlanVersionNo(), base.feeSnapshot().pricingLockTime(),
                base.feeSnapshot().settlementCurrency(), base.feeSnapshot().percentageBasis(),
                base.feeSnapshot().feeCurrencyPolicy(), base.feeSnapshot().roundingMode(),
                base.feeSnapshot().reserve(), base.feeSnapshot().refundFeeReturnPolicy(),
                List.of(configuredRule), base.feeSnapshot().snapshotHash());

        ClearingCalculationResult result = service.calculate(new ClearingCalculationCommand(
                base.operation(), snapshot, base.paymentType(), base.paymentMethod(),
                base.occurredRiskServices(), Map.of(401L, TierContext.empty()), null, null));

        assertThat(result.fees()).hasSize(1);
        assertThat(result.required()).isFalse();
    }

    /**
     * 授权类动作不产生应结本金或保证金，但仍可按明确配置收取动作手续费。
     */
    @Test
    void calculateShouldChargeConfiguredAuthorizationFeesWithoutPrincipal() {
        for (String transactionType : List.of(
                "AUTHORIZATION", "PRE_AUTHORIZATION", "INCREMENTAL_AUTHORIZATION")) {
            ClearingCalculationCommand command = commandForTransactionType(transactionType, transactionType);

            ClearingCalculationResult result = service.calculate(command);

            assertThat(result.principal()).as(transactionType).isNull();
            assertThat(result.reserve()).as(transactionType).isNull();
            assertThat(result.fees()).as(transactionType).hasSize(1);
            assertThat(result.required()).as(transactionType).isTrue();
        }
    }

    /** 授权额度只影响可请款上限，保证金按成功完成或分笔请款的实际金额计提。 */
    @Test
    void shouldHoldReserveOnlyOnActualSuccessfulAmounts() {
        assertThat(calculateAction("PRE_AUTHORIZATION", "SUCCESS", "100.00").reserve()).isNull();
        assertThat(calculateAction("INCREMENTAL_AUTHORIZATION", "SUCCESS", "50.00").reserve()).isNull();
        assertThat(calculateAction("PRE_AUTH_COMPLETION", "FAILED", "150.00").reserve()).isNull();
        assertThat(calculateAction("PRE_AUTH_COMPLETION", "SUCCESS", "120.00").reserve().amount())
                .isEqualTo(new Money(new BigDecimal("12.00"), "EUR", 2));

        assertThat(calculateAction("AUTHORIZATION", "SUCCESS", "100.00").reserve()).isNull();
        assertThat(calculateAction("CAPTURE", "FAILED", "100.00").reserve()).isNull();
        assertThat(calculateAction("CAPTURE", "SUCCESS", "40.00").reserve().amount().amount())
                .isEqualByComparingTo("4.00");
        assertThat(calculateAction("CAPTURE", "SUCCESS", "60.00").reserve().amount().amount())
                .isEqualByComparingTo("6.00");
    }

    /** 将商户本次动作金额和渠道换算金额分开，防止计提基数误用渠道币种。 */
    private ClearingCalculationResult calculateAction(String type, String status, String amount) {
        ClearingCalculationCommand base = command(status);
        ClearingOperationFacts source = base.operation();
        ClearingOperationFacts operation = new ClearingOperationFacts(
                type + "-" + amount, source.operationId(), source.sourceTransactionId(),
                source.merchantId(), source.merchantOrderNo(), type, status,
                "EUR", new BigDecimal(amount), "USD", new BigDecimal("145.00"),
                "USD", new BigDecimal("145.00"), 2, source.transactionDateTime(),
                source.transactionUtcTime(), source.transactionTimeZone(), source.operationVersion());
        return service.calculate(new ClearingCalculationCommand(
                operation, base.feeSnapshot(), base.paymentType(), base.paymentMethod(), Set.of(), Map.of(), null, null));
    }

    /**
     * 请款和拒付申诉形成贷记本金，退款和拒付形成借记本金，均使用动作自身标签金额。
     */
    @Test
    void calculateShouldClassifySettlementBearingActionPrincipalDirection() {
        for (String transactionType : List.of("CAPTURE", "PRE_AUTH_COMPLETION", "REPRESENTMENT")) {
            ClearingCalculationResult result = service.calculate(
                    commandForTransactionType(transactionType, "UNMATCHED"));
            assertThat(result.principalDirection()).as(transactionType)
                    .isEqualTo(com.scott.payment.finance.fee.model.FeeCalculationModels.EntryDirection.CREDIT);
        }
        for (String transactionType : List.of("REFUND", "CHARGEBACK")) {
            ClearingCalculationResult result = service.calculate(
                    commandForTransactionType(transactionType, "UNMATCHED"));
            assertThat(result.principalDirection()).as(transactionType)
                    .isEqualTo(com.scott.payment.finance.fee.model.FeeCalculationModels.EntryDirection.DEBIT);
        }
    }

    /**
     * Apple Pay 拒付必须命中冻结的拒付费规则，并以借记本金和独立费用事实进入清分结果。
     */
    @Test
    void calculateShouldChargeConfiguredApplePayDisputeFeeForChargeback() {
        ClearingCalculationCommand base = command("SUCCESS");
        ClearingOperationFacts source = base.operation();
        ClearingOperationFacts chargeback = new ClearingOperationFacts(
                "TX-APPLE-PAY-CHARGEBACK", source.operationId(), source.sourceTransactionId(),
                source.merchantId(), source.merchantOrderNo(), "CHARGEBACK", "SUCCESS",
                source.labelCurrency(), source.labelAmount(), source.approvedCurrency(), source.approvedAmount(),
                source.transactionCurrency(), source.transactionAmount(), source.currencyExponent(),
                source.transactionDateTime(), source.transactionUtcTime(), source.transactionTimeZone(),
                source.operationVersion());
        FeeRuleSnapshot disputeCalculation = new FeeRuleSnapshot(
                501L, FeeMode.STANDARD, BigDecimal.ZERO,
                new Money(new BigDecimal("15.00"), "USD", 2), null, null, null);
        FeeRuleConfigurationSnapshot disputeRule = new FeeRuleConfigurationSnapshot(
                501L, "DISPUTE_FEE", "CHARGEBACK", "APPLE_PAY", "ALL", "NONE",
                "NOT_APPLICABLE", disputeCalculation, List.of());
        FeeVersionSnapshot sourceSnapshot = base.feeSnapshot();
        FeeVersionSnapshot snapshot = new FeeVersionSnapshot(
                sourceSnapshot.schemaVersion(), sourceSnapshot.merchantId(), sourceSnapshot.feePlanId(),
                sourceSnapshot.feePlanVersionId(), sourceSnapshot.feePlanVersionNo(),
                sourceSnapshot.pricingLockTime(), sourceSnapshot.settlementCurrency(),
                sourceSnapshot.percentageBasis(), sourceSnapshot.feeCurrencyPolicy(),
                sourceSnapshot.roundingMode(), sourceSnapshot.reserve(), sourceSnapshot.refundFeeReturnPolicy(),
                List.of(disputeRule), sourceSnapshot.snapshotHash());

        ClearingCalculationResult result = service.calculate(new ClearingCalculationCommand(
                chargeback, snapshot, "APPLE_PAY", "ALL", Set.of(), Map.of(), null, null));

        assertThat(result.principalDirection())
                .isEqualTo(com.scott.payment.finance.fee.model.FeeCalculationModels.EntryDirection.DEBIT);
        assertThat(result.fees()).singleElement().satisfies(fee -> {
            assertThat(fee.rule().feeCategory()).isEqualTo("DISPUTE_FEE");
            assertThat(fee.rule().paymentType()).isEqualTo("APPLE_PAY");
            assertThat(fee.result().components()).singleElement()
                    .satisfies(component -> assertThat(component.amount())
                            .isEqualTo(new Money(new BigDecimal("15.00"), "USD", 2)));
        });
    }

    /**
     * 撤销成功不形成应结本金；没有明确撤销收费规则时清分结果为不需要清分。
     */
    @Test
    void calculateShouldLeaveVoidWithoutFinancialFactsWhenNoRuleMatches() {
        ClearingCalculationResult result = service.calculate(commandForTransactionType("VOID", "UNMATCHED"));

        assertThat(result.principal()).isNull();
        assertThat(result.fees()).isEmpty();
        assertThat(result.reserve()).isNull();
        assertThat(result.required()).isFalse();
    }

    private ClearingCalculationCommand commandForTransactionType(String transactionType,
                                                                  String configuredTransactionType) {
        ClearingCalculationCommand base = command("SUCCESS");
        ClearingOperationFacts source = base.operation();
        ClearingOperationFacts operation = new ClearingOperationFacts(
                source.transactionId() + "-" + transactionType, source.operationId(), source.sourceTransactionId(),
                source.merchantId(), source.merchantOrderNo(), transactionType, source.transactionStatus(),
                source.labelCurrency(), source.labelAmount(), source.approvedCurrency(), source.approvedAmount(),
                source.transactionCurrency(), source.transactionAmount(), source.currencyExponent(),
                source.transactionDateTime(), source.transactionUtcTime(), source.transactionTimeZone(),
                source.operationVersion());
        FeeRuleConfigurationSnapshot originalRule = base.feeSnapshot().rules().get(0);
        FeeRuleConfigurationSnapshot configuredRule = new FeeRuleConfigurationSnapshot(
                originalRule.ruleId(), originalRule.feeCategory(), configuredTransactionType,
                originalRule.paymentType(), originalRule.paymentMethod(), originalRule.riskServiceType(),
                originalRule.chargeTrigger(), originalRule.calculationRule(), originalRule.tiers());
        FeeVersionSnapshot sourceSnapshot = base.feeSnapshot();
        FeeVersionSnapshot snapshot = new FeeVersionSnapshot(
                sourceSnapshot.schemaVersion(), sourceSnapshot.merchantId(), sourceSnapshot.feePlanId(),
                sourceSnapshot.feePlanVersionId(), sourceSnapshot.feePlanVersionNo(),
                sourceSnapshot.pricingLockTime(), sourceSnapshot.settlementCurrency(),
                sourceSnapshot.percentageBasis(), sourceSnapshot.feeCurrencyPolicy(),
                sourceSnapshot.roundingMode(), sourceSnapshot.reserve(), sourceSnapshot.refundFeeReturnPolicy(),
                List.of(configuredRule), sourceSnapshot.snapshotHash());
        return new ClearingCalculationCommand(operation, snapshot, base.paymentType(), base.paymentMethod(),
                Set.of(), Map.of(), null, null);
    }

    private ClearingCalculationCommand command(String transactionStatus) {
        ClearingOperationFacts operation = new ClearingOperationFacts(
                "TX-1", "OP-1", null, "M-1", "ORDER-1", "PAYMENT", transactionStatus,
                "EUR", new BigDecimal("100.00"), "EUR", new BigDecimal("100.00"),
                "EUR", new BigDecimal("100.00"), 2,
                LocalDateTime.of(2026, 8, 26, 8, 30),
                LocalDateTime.of(2026, 8, 26, 0, 30), "Asia/Shanghai", 3);
        FeeRuleSnapshot rule = new FeeRuleSnapshot(
                101L, FeeMode.STANDARD, new BigDecimal("2.3"),
                new Money(new BigDecimal("0.30"), "USD", 2),
                new Money(new BigDecimal("0.50"), "USD", 2),
                new Money(new BigDecimal("5.00"), "USD", 2), null);
        FeeRuleConfigurationSnapshot configuredRule = new FeeRuleConfigurationSnapshot(
                101L, "TRANSACTION_FEE", "PAYMENT", "BANK_CARD", "VISA", "NONE", "NOT_APPLICABLE",
                rule, List.of());
        FeeVersionSnapshot snapshot = new FeeVersionSnapshot(
                3, "M-1", 10L, 11L, 2,
                LocalDateTime.of(2026, 8, 26, 8, 29), "USD",
                PercentageBasis.LABEL_AMOUNT,
                FeeCurrencyPolicy.LABEL_PERCENTAGE_USD_FIXED_LIMITS,
                RoundingMode.HALF_UP,
                new ReservePolicySnapshot(new BigDecimal("10"), ReserveBasis.LABEL_AMOUNT,
                        "D", 180, ReserveRefundPolicy.PROPORTIONAL_RETURN),
                RefundFeeReturnPolicy.NONE, List.of(configuredRule), "a".repeat(64));
        return new ClearingCalculationCommand(operation, snapshot, "BANK_CARD", "VISA",
                Set.of(), Map.of(101L, TierContext.empty()), null, null);
    }
}
