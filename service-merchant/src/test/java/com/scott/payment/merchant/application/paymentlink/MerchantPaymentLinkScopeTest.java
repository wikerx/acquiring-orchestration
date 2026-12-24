package com.scott.payment.merchant.application.paymentlink;

import com.scott.payment.component.core.auth.InternalAuthAccount;
import com.scott.payment.component.core.auth.InternalAuthContextHolder;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.link.model.PaymentLinkManagementModels;
import com.scott.payment.link.model.PaymentLinkManagementModels.AmountCheck;
import com.scott.payment.link.service.ChannelSingleAmountLimits;
import com.scott.payment.link.service.PaymentLinkManagementPolicy;
import com.scott.payment.link.service.PaymentLinkManagementService;
import com.scott.payment.merchant.dto.paymentlink.PaymentLinkDTOs.Actor;
import com.scott.payment.merchant.dto.paymentlink.PaymentLinkDTOs.Create;
import com.scott.payment.merchant.dto.paymentlink.PaymentLinkDTOs.Query;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 验证支付链接的操作主体及限额检查只使用服务端会话所属的商户。 */
class MerchantPaymentLinkScopeTest {

    private final PaymentLinkManagementService management = mock(PaymentLinkManagementService.class);
    private final PaymentLinkManagementPolicy policy = mock(PaymentLinkManagementPolicy.class);
    private final MerchantPaymentLinkQueryService queries = mock(MerchantPaymentLinkQueryService.class);
    private final ChannelSingleAmountLimits limits = mock(ChannelSingleAmountLimits.class);
    private final MerchantPaymentLinkApplicationService service = new MerchantPaymentLinkApplicationService(
            management, policy, mock(MerchantPaymentLinkOperatorProjection.class), queries, limits);
    private final InternalAuthAccount account = new InternalAuthAccount();

    @BeforeEach
    void setup() {
        account.setAppCode("MERCHANT");
        account.setAccountId(42L);
        account.setMerchantId("m1");
        InternalAuthContextHolder.set(account);
    }

    @AfterEach
    void cleanup() {
        InternalAuthContextHolder.clear();
    }

    @Test
    void amountCheckUsesSessionMerchantAndInjectedLimits() {
        var input = new AmountCheck("USD", "10.00", List.of("METHOD:APPLE_PAY"));
        when(policy.amountUnavailableMethods(any(), eq("m1"), same(input), same(limits)))
                .thenReturn(List.of("METHOD:APPLE_PAY"));

        assertThat(service.amountUnavailableMethods(input)).containsExactly("METHOD:APPLE_PAY");
    }

    @Test
    void callerIdentityAndScopeAreFrozenInLocalQuery() {
        service.search(new Query());

        var actor = ArgumentCaptor.forClass(Actor.class);
        verify(queries).search(actor.capture(), any());
        assertThat(actor.getValue().getActorId()).isEqualTo("42");
        assertThat(actor.getValue().getAppCode()).isEqualTo("MERCHANT");
        assertThat(actor.getValue().getMerchantIds()).containsExactly("m1");
        assertThat(actor.getValue().isAllMerchants()).isFalse();
        verifyNoInteractions(management, limits);
    }

    @Test
    void writesExecuteLocallyWithTrustedScope() {
        when(management.create(any(), eq("m1"), any())).thenReturn("link");
        service.create("m1", new Create());

        var actor = ArgumentCaptor.forClass(PaymentLinkManagementModels.Actor.class);
        verify(management).create(actor.capture(), eq("m1"), any());
        assertThat(actor.getValue().getMerchantIds()).containsExactly("m1");
        verify(queries).detail(any(), eq("link"));
    }

    @Test
    void missingAuthenticationRejectsBeforeOwnerCall() {
        InternalAuthContextHolder.clear();
        assertThatThrownBy(() -> service.search(new Query())).isInstanceOf(ServiceException.class);
        verifyNoInteractions(management, policy, queries, limits);
    }

    @Test
    void wrongApplicationCannotUseFacade() {
        account.setAppCode("OTHER");
        assertThatThrownBy(() -> service.search(new Query())).isInstanceOf(ServiceException.class);
        verifyNoInteractions(management, policy, queries, limits);
    }

    @Test
    void requestCannotSelectAnotherMerchant() {
        assertThatThrownBy(() -> service.options("m2")).isInstanceOf(ServiceException.class);
        verifyNoInteractions(management, policy, queries, limits);
    }
}
