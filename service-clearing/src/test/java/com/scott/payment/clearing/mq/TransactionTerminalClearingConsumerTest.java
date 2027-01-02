package com.scott.payment.clearing.mq;

import com.scott.payment.clearing.application.ClearingProcessingApplicationService;
import com.scott.payment.clearing.application.ClearingProcessingResult;
import com.scott.payment.clearing.config.ClearingProperties;
import com.scott.payment.clearing.support.ClearingOperationalMetrics;
import com.scott.payment.component.core.id.GlobalIdGenerator;
import com.scott.payment.component.core.json.JsonUtils;
import com.scott.payment.component.mq.constant.MqTag;
import com.scott.payment.component.mq.constant.MqTopic;
import com.scott.payment.component.mq.message.PaymentTransactionEventMessage;
import org.apache.rocketmq.spring.annotation.ConsumeMode;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证交易终态消费者使用顺序消费并把完整动作身份交给清分应用编排。
 */
class TransactionTerminalClearingConsumerTest {

    @Test
    void shouldConsumeTerminalEventThroughApplicationService() {
        ClearingProcessingApplicationService applicationService = mock(ClearingProcessingApplicationService.class);
        GlobalIdGenerator idGenerator = mock(GlobalIdGenerator.class);
        when(idGenerator.nextId()).thenReturn("1001");
        when(applicationService.process(any(), any(), any()))
                .thenReturn(ClearingProcessingResult.COMPLETED);
        Clock clock = Clock.fixed(Instant.parse("2026-11-03T08:39:18.175Z"), ZoneOffset.UTC);
        TransactionTerminalClearingConsumer consumer = new TransactionTerminalClearingConsumer(
                applicationService, idGenerator, new ClearingProperties(),
                mock(ClearingOperationalMetrics.class), clock);
        PaymentTransactionEventMessage message = message();

        consumer.onMessage(JsonUtils.toJsonString(message));

        verify(applicationService).process(
                org.mockito.ArgumentMatchers.argThat(parsed ->
                        "TX-1".equals(parsed.getTransactionId())
                                && TRANSACTION_TIME.equals(parsed.getTransactionDateTime())),
                org.mockito.ArgumentMatchers.eq("service-clearing:1001"),
                org.mockito.ArgumentMatchers.eq(
                        LocalDateTime.of(2026, 11, 3, 16, 39, 18, 175_000_000)));
    }

    @Test
    void listenerContractShouldUsePaymentTransactionFifoTopicAndOrderlyMode() {
        RocketMQMessageListener listener = TransactionTerminalClearingConsumer.class
                .getAnnotation(RocketMQMessageListener.class);

        assertThat(listener.topic()).isEqualTo(MqTopic.PAYMENT_TRANSACTION_FIFO);
        assertThat(listener.selectorExpression()).isEqualTo(
                MqTag.TRANSACTION_STATUS_CHANGED + " || " + MqTag.TRANSACTION_CALLBACK_PROCESSED);
        assertThat(listener.consumeMode()).isEqualTo(ConsumeMode.ORDERLY);
    }

    /**
     * 畸形 JSON 不记录原文，只按固定来源和原因累计拒绝指标并触发 Broker 重试。
     */
    @Test
    void malformedPayloadShouldRecordLowCardinalityMetric() {
        ClearingOperationalMetrics metrics = mock(ClearingOperationalMetrics.class);
        TransactionTerminalClearingConsumer consumer = new TransactionTerminalClearingConsumer(
                mock(ClearingProcessingApplicationService.class), mock(GlobalIdGenerator.class),
                new ClearingProperties(), metrics);

        assertThatThrownBy(() -> consumer.onMessage("{invalid-json"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("transaction terminal clearing payload is invalid");

        verify(metrics).recordMessageRejected("TERMINAL", "DESERIALIZATION");
    }

    private static final LocalDateTime TRANSACTION_TIME =
            LocalDateTime.of(2026, 8, 26, 8, 30, 0, 123_000_000);

    private PaymentTransactionEventMessage message() {
        PaymentTransactionEventMessage message = new PaymentTransactionEventMessage();
        message.setMessageId("MSG-1");
        message.setTraceId("TRACE-1");
        message.setTransactionId("TX-1");
        message.setOperationId("OP-1");
        message.setMerchantId("M-1");
        message.setMerchantOrderNo("ORDER-1");
        message.setTransactionType("PAYMENT");
        message.setTransactionStatus("SUCCESS");
        message.setEventType(MqTag.TRANSACTION_STATUS_CHANGED);
        message.setTransactionDateTime(TRANSACTION_TIME);
        return message;
    }

    @Test
    void lateCallbackUsesOriginalQuarterAndOperationIdentity() {
        ClearingProcessingApplicationService application = mock(ClearingProcessingApplicationService.class);
        GlobalIdGenerator ids = mock(GlobalIdGenerator.class);
        when(ids.nextId()).thenReturn("1002");
        TransactionTerminalClearingConsumer consumer = new TransactionTerminalClearingConsumer(
                application, ids, new ClearingProperties(), mock(ClearingOperationalMetrics.class),
                Clock.fixed(Instant.parse("2027-01-02T03:00:00Z"), ZoneOffset.UTC));
        PaymentTransactionEventMessage callback = message();
        callback.setEventType(MqTag.TRANSACTION_CALLBACK_PROCESSED);
        callback.setMessageId("CALLBACK-1");
        callback.setOperationId("OP-1");
        callback.setTransactionStatus("FAILED");

        consumer.onMessage(JsonUtils.toJsonString(callback));

        verify(application).process(org.mockito.ArgumentMatchers.argThat(event ->
                MqTag.TRANSACTION_CALLBACK_PROCESSED.equals(event.getEventType())
                        && "CALLBACK-1".equals(event.getMessageId()) && "OP-1".equals(event.getOperationId())
                        && TRANSACTION_TIME.equals(event.getTransactionDateTime())), any(), any());
    }
}
