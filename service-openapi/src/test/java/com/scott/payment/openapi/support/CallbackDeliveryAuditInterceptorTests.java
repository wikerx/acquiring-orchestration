package com.scott.payment.openapi.support;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.scott.payment.openapi.client.payment.PaymentInternalRestClient;
import com.scott.payment.openapi.client.payment.dto.CallbackDeliveryResponseRequest;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** HTTP 应答审计只回写已提交的投递，失败日志不能泄露应答和下游异常正文。 */
class CallbackDeliveryAuditInterceptorTests {

    private final PaymentInternalRestClient client = mock(PaymentInternalRestClient.class);
    private final CallbackDeliveryAuditInterceptor interceptor = new CallbackDeliveryAuditInterceptor(client);
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private final MockHttpServletResponse response = new MockHttpServletResponse();

    @Test
    void unsubmittedDeliveryDoesNotTriggerAnAuditWrite() {
        interceptor.preHandle(request, response, this);
        interceptor.afterCompletion(request, response, this, null);
        verifyNoInteractions(client);
    }

    @Test
    void changedHttpStatusDiscardsPreviouslyRecordedBody() {
        interceptor.preHandle(request, response, this);
        CallbackDeliveryAuditInterceptor.delivery(request).recordSafeBody(200, "ACK");
        response.setStatus(503);
        when(client.completeCallbackDelivery(any())).thenReturn(true);

        interceptor.afterCompletion(request, response, this, null);

        var sent = ArgumentCaptor.forClass(CallbackDeliveryResponseRequest.class);
        verify(client).completeCallbackDelivery(sent.capture());
        assertThat(sent.getValue().httpStatus()).isEqualTo(503);
        assertThat(sent.getValue().responseBody()).isNull();
    }

    @Test
    void auditFailuresRemainDistinguishableWithoutLoggingSensitiveText() {
        when(client.completeCallbackDelivery(any())).thenReturn(false)
                .thenThrow(new IllegalStateException("private-diagnostic-marker"));
        Logger logger = (Logger) LoggerFactory.getLogger(CallbackDeliveryAuditInterceptor.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            for (int attempt = 0; attempt < 2; attempt++) {
                var deliveryRequest = new MockHttpServletRequest();
                interceptor.preHandle(deliveryRequest, response, this);
                var delivery = CallbackDeliveryAuditInterceptor.delivery(deliveryRequest);
                delivery.recordSafeBody(200, "private-response-marker");
                interceptor.afterCompletion(deliveryRequest, response, this, null);

                assertThat(response.getStatus()).isEqualTo(200);
                assertThat(appender.list).hasSize(attempt + 1);
                var event = appender.list.get(attempt);
                assertThat(event.getFormattedMessage())
                        .contains("deliveryId: " + delivery.id(), "httpStatus: 200")
                        .doesNotContain("private-response-marker", "private-diagnostic-marker");
                assertThat(event.getThrowableProxy()).isNull();
            }
            assertThat(appender.list.get(0).getFormattedMessage()).contains("event: OPENAPI_CALLBACK_DELIVERY_NOT_FOUND");
            assertThat(appender.list.get(1).getFormattedMessage())
                    .contains("event: OPENAPI_CALLBACK_DELIVERY_WRITE_FAILED", "errorType: IllegalStateException");
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }
}
