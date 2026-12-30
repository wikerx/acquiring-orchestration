package com.scott.payment.admin.service.impl;

import com.scott.payment.admin.entity.fund.FundAccountEntities.MerchantFundAccountDO;
import com.scott.payment.admin.mapper.MerchantFundAccountMapper;
import com.scott.payment.admin.service.AdminTransactionFundQueryService;
import com.scott.payment.component.db.auth.entity.BaseMerchantInfoDO;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 商户资金账户开户测试，验证单结算币种和零余额初始状态。
 */
class AdminMerchantFundAccountProvisioningServiceTests {

    /**
     * 新商户只创建一个零余额、正常状态的结算币种账户。
     */
    @Test
    void shouldProvisionZeroBalanceSettlementAccount() {
        MerchantFundAccountMapper mapper = mock(MerchantFundAccountMapper.class);
        BaseMerchantInfoDO merchant = new BaseMerchantInfoDO();
        merchant.setMerchantId("M10001");
        merchant.setSettlementCurrency("usd");

        new AdminMerchantFundAccountProvisioningService(
                mapper, mock(AdminTransactionFundQueryService.class)).provision(merchant);

        verify(mapper).insertIfAbsent(argThat((MerchantFundAccountDO account) -> {
            assertThat(account.getAccountNo()).startsWith("FA");
            assertThat(account.getMerchantId()).isEqualTo("M10001");
            assertThat(account.getSettlementCurrency()).isEqualTo("USD");
            assertThat(account.getAvailableBalance()).isZero();
            assertThat(account.getAccountStatus()).isEqualTo("NORMAL");
            return true;
        }));
    }

    /**
     * 未产生余额或任何资金明细时，商户结算币种可以同步到账户。
     */
    @Test
    void shouldSynchronizeCurrencyForUnusedAccount() {
        MerchantFundAccountMapper mapper = mock(MerchantFundAccountMapper.class);
        AdminTransactionFundQueryService transactionQueryService = mock(AdminTransactionFundQueryService.class);
        MerchantFundAccountDO account = account("USD", BigDecimal.ZERO);
        when(mapper.selectList(any())).thenReturn(List.of(account));
        when(mapper.changeCurrency(eq(account), eq("EUR"), eq("merchant-profile"), any())).thenReturn(1);
        when(mapper.hasAccountRecords(1L, "M10001")).thenReturn(false);
        when(transactionQueryService.hasSuccessfulFundTransaction("M10001")).thenReturn(false);

        new AdminMerchantFundAccountProvisioningService(mapper, transactionQueryService)
                .synchronizeSettlementCurrency("M10001", "eur");

        verify(mapper).changeCurrency(eq(account), eq("EUR"), eq("merchant-profile"), any());
    }

    /**
     * 已有资金余额时禁止修改结算币种，避免账户明细币种与商户资料失配。
     */
    @Test
    void shouldRejectCurrencyChangeWhenAccountHasBalance() {
        MerchantFundAccountMapper mapper = mock(MerchantFundAccountMapper.class);
        when(mapper.selectList(any())).thenReturn(List.of(account("USD", BigDecimal.ONE)));

        assertThatThrownBy(() -> new AdminMerchantFundAccountProvisioningService(
                mapper, mock(AdminTransactionFundQueryService.class))
                .synchronizeSettlementCurrency("M10001", "EUR"))
                .isInstanceOf(com.scott.payment.component.core.exception.ServiceException.class)
                .hasMessageContaining("禁止直接修改");
    }

    /**
     * 成功资金动作已经存在时，即使账户尚未入账也禁止变更结算币种。
     */
    @Test
    void shouldRejectCurrencyChangeWhenTransactionActivityExists() {
        MerchantFundAccountMapper mapper = mock(MerchantFundAccountMapper.class);
        AdminTransactionFundQueryService transactionQueryService = mock(AdminTransactionFundQueryService.class);
        when(mapper.selectList(any())).thenReturn(List.of(account("USD", BigDecimal.ZERO)));
        when(mapper.hasAccountRecords(1L, "M10001")).thenReturn(false);
        when(transactionQueryService.hasSuccessfulFundTransaction("M10001")).thenReturn(true);

        assertThatThrownBy(() -> new AdminMerchantFundAccountProvisioningService(mapper, transactionQueryService)
                .synchronizeSettlementCurrency("M10001", "EUR"))
                .isInstanceOf(com.scott.payment.component.core.exception.ServiceException.class)
                .hasMessageContaining("禁止直接修改");

        verify(transactionQueryService).hasSuccessfulFundTransaction("M10001");
    }

    /** 在途申请阻止换币，同币种同步保持幂等，版本竞争时不能报告成功。 */
    @Test
    void pendingOrConcurrentUpdateCannotChangeCurrency() {
        MerchantFundAccountMapper mapper = mock(MerchantFundAccountMapper.class);
        var service = new AdminMerchantFundAccountProvisioningService(mapper, mock(AdminTransactionFundQueryService.class));
        when(mapper.selectList(any())).thenReturn(List.of(account("USD", BigDecimal.ZERO)));
        when(mapper.hasPendingRequests(1L)).thenReturn(true, false);
        service.synchronizeSettlementCurrency("M10001", "USD");
        assertThatThrownBy(() -> service.synchronizeSettlementCurrency("M10001", "EUR"))
                .hasMessageContaining("未完成");
        assertThatThrownBy(() -> service.synchronizeSettlementCurrency("M10001", "EUR"))
                .hasMessageContaining("刷新");
        verify(mapper).changeCurrency(any(), eq("EUR"), eq("merchant-profile"), any());
    }

    private MerchantFundAccountDO account(String currency, BigDecimal available) {
        MerchantFundAccountDO account = new MerchantFundAccountDO();
        account.setId(1L);
        account.setMerchantId("M10001");
        account.setSettlementCurrency(currency);
        account.setAvailableBalance(available);
        account.setDeleted(0L);
        return account;
    }
}
