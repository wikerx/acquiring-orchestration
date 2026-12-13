package com.scott.payment.admin.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.scott.payment.admin.application.risk.cache.RiskRuleCacheInvalidationCoordinator;
import com.scott.payment.admin.dto.merchant.AdminMerchantIpWhitelistDTOs.MerchantIpWhitelistApprovalRequest;
import com.scott.payment.admin.dto.merchant.AdminMerchantIpWhitelistDTOs.MerchantIpWhitelistCreateRequest;
import com.scott.payment.admin.dto.merchant.AdminMerchantIpWhitelistDTOs.MerchantIpWhitelistUpdateRequest;
import com.scott.payment.admin.service.AdminMerchantDataScope;
import com.scott.payment.admin.service.MerchantAccessApprovalNotificationService;
import com.scott.payment.admin.support.approval.MerchantAccessApprovalStatus;
import com.scott.payment.component.core.auth.InternalAuthAccount;
import com.scott.payment.component.core.auth.InternalAuthContextHolder;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.db.auth.entity.BaseMerchantInfoDO;
import com.scott.payment.component.db.auth.entity.MerchantIpWhitelistDO;
import com.scott.payment.component.db.auth.mapper.BaseMerchantInfoMapper;
import com.scott.payment.component.db.auth.mapper.MerchantIpWhitelistMapper;
import com.scott.payment.component.db.cache.service.ManagedCacheInvalidationCoordinator;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 商户 IP 白名单审批状态、CAS 更新和通知参数测试。
 */
class AdminMerchantIpWhitelistServiceImplTests {

    @BeforeEach
    void initializeTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        assistant.setCurrentNamespace(getClass().getName());
        TableInfoHelper.initTableInfo(assistant, MerchantIpWhitelistDO.class);
    }

    @AfterEach
    void clearAuthContext() {
        InternalAuthContextHolder.clear();
    }

    @Test
    void shouldApprovePendingIpWithAllowedTransactionByDefault() {
        MerchantIpWhitelistMapper whitelistMapper = mock(MerchantIpWhitelistMapper.class);
        BaseMerchantInfoMapper merchantMapper = mock(BaseMerchantInfoMapper.class);
        MerchantAccessApprovalNotificationService notificationService =
                mock(MerchantAccessApprovalNotificationService.class);
        AdminMerchantIpWhitelistServiceImpl service = new AdminMerchantIpWhitelistServiceImpl(
                whitelistMapper,
                merchantMapper,
                mock(RiskRuleCacheInvalidationCoordinator.class),
                mock(ManagedCacheInvalidationCoordinator.class),
                notificationService
        );
        MerchantIpWhitelistDO pending = whitelist(0, 0);
        MerchantIpWhitelistDO approved = whitelist(1, 1);
        when(whitelistMapper.selectOne(any())).thenReturn(pending, approved);
        when(whitelistMapper.update(isNull(), any())).thenReturn(1);
        BaseMerchantInfoDO merchant = new BaseMerchantInfoDO();
        merchant.setMerchantId("M1001");
        when(merchantMapper.selectOne(any())).thenReturn(merchant);
        InternalAuthAccount operator = new InternalAuthAccount();
        operator.setRealName("Risk Reviewer");
        InternalAuthContextHolder.set(operator);
        MerchantIpWhitelistApprovalRequest request = new MerchantIpWhitelistApprovalRequest();
        request.setApprovalStatus(1);

        var response = service.approveWhitelist(21L, request, AdminMerchantDataScope.limited(Set.of("M1001")));

        assertThat(response.getApprovalStatus()).isEqualTo(1);
        assertThat(response.getStatus()).isEqualTo(1);
        verify(notificationService).sendAfterCommit(
                eq(merchant),
                eq(MerchantAccessApprovalNotificationService.TYPE_IP_WHITELIST),
                eq("198.51.100.24"),
                eq(MerchantAccessApprovalStatus.APPROVED),
                eq(1),
                isNull(),
                any(LocalDateTime.class)
        );
    }

    @Test
    void shouldRequireReasonWhenRejectingIpWhitelist() {
        MerchantIpWhitelistMapper whitelistMapper = mock(MerchantIpWhitelistMapper.class);
        AdminMerchantIpWhitelistServiceImpl service = new AdminMerchantIpWhitelistServiceImpl(
                whitelistMapper,
                mock(BaseMerchantInfoMapper.class),
                mock(RiskRuleCacheInvalidationCoordinator.class),
                mock(ManagedCacheInvalidationCoordinator.class),
                mock(MerchantAccessApprovalNotificationService.class)
        );
        MerchantIpWhitelistApprovalRequest request = new MerchantIpWhitelistApprovalRequest();
        request.setApprovalStatus(2);

        assertThatThrownBy(() -> service.approveWhitelist(21L, request, AdminMerchantDataScope.all()))
                .isInstanceOf(com.scott.payment.component.core.exception.ServiceException.class)
                .hasMessageContaining("拒绝原因");
        verify(whitelistMapper, never()).update(any(), any());
    }

    @Test
    void emptyScopeStopsReadsAndWritesBeforeAccessingMerchantsOrCache() {
        var whitelistMapper = mock(MerchantIpWhitelistMapper.class);
        var merchants = mock(BaseMerchantInfoMapper.class);
        var riskCache = mock(RiskRuleCacheInvalidationCoordinator.class);
        var securityCache = mock(ManagedCacheInvalidationCoordinator.class);
        var notifications = mock(MerchantAccessApprovalNotificationService.class);
        var service = new AdminMerchantIpWhitelistServiceImpl(whitelistMapper, merchants, riskCache, securityCache, notifications);
        var scope = AdminMerchantDataScope.limited(Set.of());
        var create = new MerchantIpWhitelistCreateRequest();
        create.setMerchantId("M1001");
        var approval = new MerchantIpWhitelistApprovalRequest();
        approval.setApprovalStatus(1);

        assertThat(service.pageWhitelists(null, scope).getTotal()).isZero();
        assertThat(service.listWhitelists(null, scope)).isEmpty();
        assertDenied(() -> service.getWhitelist(21L, scope), ApiResultEnum.NOT_FOUND);
        assertDenied(() -> service.createWhitelists(create, scope), ApiResultEnum.FORBIDDEN);
        assertDenied(() -> service.updateWhitelist(21L, new MerchantIpWhitelistUpdateRequest(), scope), ApiResultEnum.NOT_FOUND);
        assertDenied(() -> service.updateWhitelistStatus(21L, 1, scope), ApiResultEnum.NOT_FOUND);
        assertDenied(() -> service.approveWhitelist(21L, approval, scope), ApiResultEnum.NOT_FOUND);
        assertDenied(() -> service.deleteWhitelist(21L, scope), ApiResultEnum.NOT_FOUND);

        verifyNoInteractions(whitelistMapper, merchants, riskCache, securityCache, notifications);
    }

    private void assertDenied(Runnable operation, ApiResultEnum result) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(ServiceException.class,
                exception -> assertThat(exception.getCode()).isEqualTo(result.getCode()));
    }

    private MerchantIpWhitelistDO whitelist(int approvalStatus, int status) {
        MerchantIpWhitelistDO row = new MerchantIpWhitelistDO();
        row.setId(21L);
        row.setMerchantId("M1001");
        row.setIpType("IPv4");
        row.setIpValue("198.51.100.24");
        row.setApprovalStatus(approvalStatus);
        row.setStatus(status);
        row.setDeleted(0L);
        return row;
    }
}
