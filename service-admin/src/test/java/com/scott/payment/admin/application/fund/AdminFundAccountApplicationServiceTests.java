package com.scott.payment.admin.application.fund;

import com.scott.payment.admin.dto.fund.AdminFundAccountDTOs.FundRechargeCreateRequest;
import com.scott.payment.admin.dto.fund.AdminFundAccountDTOs.FundDeductionCreateRequest;
import com.scott.payment.admin.dto.fund.AdminFundAccountDTOs.FundAccountQuery;
import com.scott.payment.admin.dto.fund.AdminFundAccountDTOs.FundDetailQuery;
import com.scott.payment.admin.dto.fund.AdminFundAccountDTOs.FundRechargeQuery;
import com.scott.payment.admin.dto.fund.AdminFundAccountDTOs.FundDeductionQuery;
import com.scott.payment.admin.service.AdminFundAccountService;
import com.scott.payment.admin.service.AdminMerchantDataScope;
import com.scott.payment.admin.service.AdminMerchantDataScopeResolver;
import com.scott.payment.component.core.auth.InternalAuthAccount;
import com.scott.payment.component.core.auth.InternalAuthContextHolder;
import com.scott.payment.component.core.model.PageResult;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.excel.service.ExcelExportService;
import com.scott.payment.component.excel.model.ExcelPagedExportRequest;
import com.scott.payment.component.excel.support.ExcelI18nMessageResolver;
import com.scott.payment.component.excel.support.ExcelLocaleResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;

/**
 * 资金账户应用服务身份边界测试，禁止缺失认证上下文时执行资金操作。
 */
class AdminFundAccountApplicationServiceTests {

    /**
     * 每个测试后清理线程认证上下文。
     */
    @AfterEach
    void clearAuthenticationContext() {
        InternalAuthContextHolder.clear();
    }

    /**
     * 缺少认证账号时必须拒绝创建充值，不能静默降级为 admin。
     */
    @Test
    void shouldRejectRechargeWhenAuthenticationContextIsMissing() {
        AdminFundAccountService accountService = mock(AdminFundAccountService.class);
        AdminFundAccountApplicationService applicationService = new AdminFundAccountApplicationService(
                accountService,
                mock(ExcelExportService.class),
                mock(ExcelI18nMessageResolver.class),
                mock(ExcelLocaleResolver.class),
                mock(AdminMerchantDataScopeResolver.class));

        assertThatThrownBy(() -> applicationService.createRecharge(new FundRechargeCreateRequest()))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("登录账号上下文缺失");
        verify(accountService, never()).createRecharge(any(), any(), any(), any(), any());
    }

    /**
     * 缺少认证账号时必须拒绝创建账户扣减，不能产生匿名资金申请。
     */
    @Test
    void shouldRejectDeductionWhenAuthenticationContextIsMissing() {
        AdminFundAccountService accountService = mock(AdminFundAccountService.class);
        AdminFundAccountApplicationService applicationService = new AdminFundAccountApplicationService(
                accountService,
                mock(ExcelExportService.class),
                mock(ExcelI18nMessageResolver.class),
                mock(ExcelLocaleResolver.class),
                mock(AdminMerchantDataScopeResolver.class));

        assertThatThrownBy(() -> applicationService.createDeduction(new FundDeductionCreateRequest()))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("登录账号上下文缺失");
        verify(accountService, never()).createDeduction(any(), any(), any(), any(), any());
    }

    @Test
    void allSynchronousExportsFreezeOperatorScopeForEveryPage() {
        var service = mock(AdminFundAccountService.class);
        var excel = mock(ExcelExportService.class);
        var resolver = mock(AdminMerchantDataScopeResolver.class);
        var operator = new InternalAuthAccount();
        operator.setAppId(1L);
        operator.setAppCode("ADMIN");
        operator.setAccountId(100L);
        operator.setLoginAccount("qa");
        InternalAuthContextHolder.set(operator);
        var scope = AdminMerchantDataScope.limited(Set.of("M10001"));
        when(resolver.resolve(operator)).thenReturn(scope);
        when(service.pageAccounts(any(), eq(scope))).thenReturn(PageResult.of(0, 1, 200, List.of()));
        when(service.pageLedgers(eq(100L), any(), eq(scope))).thenReturn(PageResult.of(0, 1, 200, List.of()));
        when(service.pageAllLedgers(any(), eq(scope))).thenReturn(PageResult.of(0, 1, 200, List.of()));
        when(service.pageRecharges(any(), eq(scope))).thenReturn(PageResult.of(0, 1, 200, List.of()));
        when(service.pageDeductions(any(), eq(scope))).thenReturn(PageResult.of(0, 1, 200, List.of()));
        var app = new AdminFundAccountApplicationService(service, excel, mock(ExcelI18nMessageResolver.class),
                mock(ExcelLocaleResolver.class), resolver);
        var response = new MockHttpServletResponse();
        app.exportAccounts(new FundAccountQuery(), response);
        app.exportLedgers(100L, new FundDetailQuery(), response);
        app.exportAllLedgers(new FundDetailQuery(), response);
        app.exportRecharges(new FundRechargeQuery(), response);
        app.exportDeductions(new FundDeductionQuery(), response);

        @SuppressWarnings("rawtypes")
        var requests = ArgumentCaptor.forClass(ExcelPagedExportRequest.class);
        verify(excel, times(5)).exportPaged(requests.capture(), eq(response));

        for (ExcelPagedExportRequest<?> request : requests.getAllValues()) {
            assertThat(request.getPageLoader().apply(1)).isEmpty();
            assertThat(request.getPageLoader().apply(2)).isEmpty();
        }
        verify(resolver, times(5)).resolve(operator);
        verify(service, times(2)).pageAccounts(any(), eq(scope));
        verify(service, times(2)).pageLedgers(eq(100L), any(), eq(scope));
        verify(service, times(2)).pageAllLedgers(any(), eq(scope));
        verify(service, times(2)).pageRecharges(any(), eq(scope));
        verify(service, times(2)).pageDeductions(any(), eq(scope));
    }
}
