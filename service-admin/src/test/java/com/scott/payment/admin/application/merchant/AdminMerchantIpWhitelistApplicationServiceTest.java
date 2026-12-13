package com.scott.payment.admin.application.merchant;

import com.scott.payment.admin.dto.merchant.AdminMerchantIpWhitelistDTOs.MerchantIpWhitelistApprovalRequest;
import com.scott.payment.admin.dto.merchant.AdminMerchantIpWhitelistDTOs.MerchantIpWhitelistCreateRequest;
import com.scott.payment.admin.dto.merchant.AdminMerchantIpWhitelistDTOs.MerchantIpWhitelistQuery;
import com.scott.payment.admin.dto.merchant.AdminMerchantIpWhitelistDTOs.MerchantIpWhitelistUpdateRequest;
import com.scott.payment.admin.service.AdminMerchantDataScope;
import com.scott.payment.admin.service.AdminMerchantDataScopeResolver;
import com.scott.payment.admin.service.AdminMerchantIpWhitelistService;
import com.scott.payment.component.core.auth.InternalAuthAccount;
import com.scott.payment.component.core.auth.InternalAuthContextHolder;
import com.scott.payment.component.excel.service.ExcelExportService;
import com.scott.payment.component.excel.support.ExcelI18nMessageResolver;
import com.scott.payment.component.excel.support.ExcelLocaleResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Set;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 验证后台入口使用当前登录范围，异步取数沿用任务冻结范围。 */
class AdminMerchantIpWhitelistApplicationServiceTest {

    private final AdminMerchantIpWhitelistService whitelist = mock(AdminMerchantIpWhitelistService.class);
    private final AdminMerchantDataScopeResolver scopes = mock(AdminMerchantDataScopeResolver.class);
    private final AdminMerchantIpWhitelistApplicationService application = new AdminMerchantIpWhitelistApplicationService(
            whitelist, scopes, mock(ExcelExportService.class), mock(ExcelI18nMessageResolver.class), new ExcelLocaleResolver());

    @AfterEach
    void clearSession() {
        InternalAuthContextHolder.clear();
    }

    @Test
    void managementEntrypointsUseTheCurrentOperatorsScope() {
        var operator = new InternalAuthAccount();
        operator.setAppCode("ADMIN");
        operator.setAppId(1L);
        operator.setAccountId(100L);
        InternalAuthContextHolder.set(operator);
        var scope = AdminMerchantDataScope.limited(Set.of("M1001"));
        when(scopes.resolve(operator)).thenReturn(scope);
        var query = new MerchantIpWhitelistQuery();
        var create = new MerchantIpWhitelistCreateRequest();
        var update = new MerchantIpWhitelistUpdateRequest();
        var approval = new MerchantIpWhitelistApprovalRequest();

        application.pageWhitelists(query);
        application.exportWhitelists(query, "QA", new MockHttpServletResponse());
        application.getWhitelist(10L);
        application.createWhitelists(create);
        application.updateWhitelist(10L, update);
        application.updateWhitelistStatus(10L, 1);
        application.approveWhitelist(10L, approval);
        application.deleteWhitelist(10L);

        verify(whitelist).pageWhitelists(query, scope);
        verify(whitelist).listWhitelists(query, scope);
        verify(whitelist).getWhitelist(10L, scope);
        verify(whitelist).createWhitelists(create, scope);
        verify(whitelist).updateWhitelist(10L, update, scope);
        verify(whitelist).updateWhitelistStatus(10L, 1, scope);
        verify(whitelist).approveWhitelist(10L, approval, scope);
        verify(whitelist).deleteWhitelist(10L, scope);
    }

    @Test
    void asynchronousExportReadsWithFrozenScopeWithoutResolvingAnAdminSession() {
        var query = new MerchantIpWhitelistQuery();
        var frozenScope = AdminMerchantDataScope.limited(Set.of("M1001", "M1002"));

        application.pageWhitelistsForExport(query, frozenScope);

        verify(whitelist).pageWhitelists(query, frozenScope);
        verifyNoInteractions(scopes);
    }
}
