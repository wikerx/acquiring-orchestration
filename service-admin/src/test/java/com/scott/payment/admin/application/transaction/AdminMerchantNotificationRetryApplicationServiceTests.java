package com.scott.payment.admin.application.transaction;

import com.scott.payment.admin.dto.transaction.MerchantNotificationRetryRequest;
import com.scott.payment.admin.service.AdminMerchantDataScope;
import com.scott.payment.admin.service.AdminMerchantDataScopeResolver;
import com.scott.payment.admin.service.AdminTransactionQueryService;
import com.scott.payment.admin.service.AdminTransactionQueryService.RetryableMerchantNotification;
import com.scott.payment.component.core.auth.InternalAuthAccount;
import com.scott.payment.component.core.auth.InternalAuthContextHolder;
import com.scott.payment.component.core.exception.ApiException;
import com.scott.payment.component.mq.constant.MqTag;
import com.scott.payment.component.mq.constant.MqTopic;
import com.scott.payment.component.mq.message.MerchantNotificationRetryMessage;
import com.scott.payment.component.mq.publisher.ReliableMqPublisher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 验证人工重发冻结已授权的通知任务，并保持请求幂等身份。 */
class AdminMerchantNotificationRetryApplicationServiceTests {

    private static final LocalDateTime TRANSACTION_TIME = LocalDateTime.of(2026, 8, 1, 16, 0, 0, 255_000_000);
    private final ReliableMqPublisher publisher = mock(ReliableMqPublisher.class);
    private final AdminTransactionQueryService queryService = mock(AdminTransactionQueryService.class);
    private final AdminMerchantDataScopeResolver resolver = mock(AdminMerchantDataScopeResolver.class);
    private final AdminMerchantNotificationRetryApplicationService service =
            new AdminMerchantNotificationRetryApplicationService(publisher, queryService, resolver);
    private final InternalAuthAccount operator = new InternalAuthAccount();

    @BeforeEach
    void authenticateOperator() {
        operator.setAppId(1L);
        operator.setAppCode("ADMIN");
        operator.setAccountId(100L);
        InternalAuthContextHolder.set(operator);
    }

    @AfterEach
    void clearOperator() {
        InternalAuthContextHolder.clear();
    }

    @Test
    void publishesExactlyLocatedTaskWithStableOperatorAndEventIdentity() {
        var scope = AdminMerchantDataScope.limited(Set.of("M10001"));
        when(resolver.resolve(operator)).thenReturn(scope);
        var request = request();
        when(queryService.findRetryableMerchantNotification("TX-1", TRANSACTION_TIME, scope))
                .thenReturn(new RetryableMerchantNotification("NOTIFY-A", "M10001"));
        when(publisher.publish(eq(MqTopic.PAYMENT_EVENT), eq(MqTag.MERCHANT_NOTIFICATION_RETRY_REQUESTED), any()))
                .thenAnswer(call -> call.getArgument(2, MerchantNotificationRetryMessage.class).getMessageId());

        assertThat(service.retry(request)).isEqualTo("MNR-REQ-1");
        assertThat(service.retry(request)).isEqualTo("MNR-REQ-1");

        var captor = ArgumentCaptor.forClass(MerchantNotificationRetryMessage.class);
        verify(publisher, times(2)).publish(
                eq(MqTopic.PAYMENT_EVENT), eq(MqTag.MERCHANT_NOTIFICATION_RETRY_REQUESTED), captor.capture());
        assertThat(captor.getAllValues()).allSatisfy(message -> {
            assertThat(message.getMessageId()).isEqualTo("MNR-REQ-1");
            assertThat(message.getTransactionId()).isEqualTo("TX-1");
            assertThat(message.getTransactionDateTime()).isEqualTo(TRANSACTION_TIME);
            assertThat(message.getNotifyId()).isEqualTo("NOTIFY-A");
            assertThat(message.getMerchantId()).isEqualTo("M10001");
            assertThat(message.getRequestId()).isEqualTo("REQ-1");
            assertThat(message.getRequestedBy()).isEqualTo("admin:1:100");
        });
    }

    @Test
    void noAuthorizedRetryTargetDoesNotPublish() {
        for (var scope : Set.of(AdminMerchantDataScope.all(),
                AdminMerchantDataScope.limited(Set.of("M10002")), AdminMerchantDataScope.limited(Set.of()))) {
            when(resolver.resolve(operator)).thenReturn(scope);

            assertThatThrownBy(() -> service.retry(request()))
                    .isInstanceOf(ApiException.class)
                    .hasMessageContaining("terminal transaction");
            verify(queryService).findRetryableMerchantNotification("TX-1", TRANSACTION_TIME, scope);
        }
        verifyNoInteractions(publisher);
    }

    private MerchantNotificationRetryRequest request() {
        var request = new MerchantNotificationRetryRequest();
        request.setTransactionId("TX-1");
        request.setTransactionDateTime(TRANSACTION_TIME);
        request.setRequestId("REQ-1");
        return request;
    }
}
