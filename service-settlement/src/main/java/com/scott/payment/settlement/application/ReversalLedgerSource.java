package com.scott.payment.settlement.application;

import com.scott.payment.settlement.entity.MerchantFundLedgerDO;
import com.scott.payment.settlement.entity.SettlementBatchDO;
import com.scott.payment.settlement.entity.SettlementResultItemDO;
import com.scott.payment.settlement.mapper.SettlementFundMapper;

import java.util.Objects;

/** 申请、复核及实际冲正共用原净结果和余额流水的锁读规则。 */
final class ReversalLedgerSource {

    private ReversalLedgerSource() {
    }

    /** 以原批次的净结果为准，只有零净额且批次确实没有余额流水时返回空。 */
    static MerchantFundLedgerDO lockOriginal(SettlementFundMapper funds, SettlementBatchDO batch,
                                             SettlementResultItemDO net) {
        if (net == null || net.getId() == null || net.getId() <= 0 || net.getTargetAmount() == null
                || net.getTargetAmount().signum() < 0
                || !("CREDIT".equals(net.getDirection()) || "DEBIT".equals(net.getDirection()))
                || !Objects.equals(batch.getSettlementBatchNo(), net.getSettlementBatchNo())
                || !Objects.equals(batch.getMerchantId(), net.getMerchantId())
                || !Objects.equals(batch.getSettlementAccountId(), net.getSettlementAccountId())
                || !Objects.equals(batch.getTargetCurrency(), net.getTargetCurrency())
                || !Objects.equals(batch.getTargetCurrencyExponent(), net.getTargetCurrencyExponent())
                || !("SETTLEMENT:" + batch.getSettlementBatchNo()).equals(net.getLedgerIdempotencyKey())) {
            throw new IllegalStateException("settlement reversal original net result is invalid");
        }
        MerchantFundLedgerDO ledger = funds.selectLedgerByIdempotencyForUpdate(net.getLedgerIdempotencyKey());
        if (net.getTargetAmount().signum() == 0) {
            if (ledger != null || funds.selectLedgerIdByBatchForUpdate(batch.getSettlementBatchNo()) != null) {
                throw new IllegalStateException("zero net settlement has an unexpected fund ledger");
            }
            return null;
        }
        if (ledger == null || ledger.getId() == null || ledger.getId() <= 0
                || !Objects.equals(net.getLedgerIdempotencyKey(), ledger.getIdempotencyKey())
                || !Objects.equals(net.getSettlementBatchNo(), ledger.getSettlementBatchNo())
                || !Objects.equals(net.getMerchantId(), ledger.getMerchantId())
                || !Objects.equals(net.getSettlementAccountId(), ledger.getAccountId())
                || !Objects.equals(net.getTargetCurrency(), ledger.getCurrency())
                || !Objects.equals(net.getDirection(), ledger.getDirection())
                || ledger.getAmount() == null || net.getTargetAmount().compareTo(ledger.getAmount()) != 0) {
            throw new IllegalStateException("settlement reversal original fund ledger is invalid");
        }
        return ledger;
    }
}
