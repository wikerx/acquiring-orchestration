package com.scott.payment.payment.service.impl;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.scott.payment.component.core.id.LuhnMod10Utils;
import com.scott.payment.component.db.sharding.TransactionShardingKeyParser;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.channel.payment.enums.ChannelCallbackKind;
import com.scott.payment.channel.payment.enums.ChannelTradeStatus;
import com.scott.payment.payment.api.internal.dto.TransactionChannelCallbackCommandDTO;
import com.scott.payment.payment.api.internal.dto.TransactionChannelCallbackResultDTO;
import com.scott.payment.payment.domain.state.PaymentProcessStageEnum;
import com.scott.payment.payment.domain.state.PaymentTransactionStatusEnum;
import com.scott.payment.payment.domain.state.PaymentTransactionTypeEnum;
import com.scott.payment.payment.entity.TransactionChannelCallbackDO;
import com.scott.payment.payment.entity.TransactionChannelRequestDO;
import com.scott.payment.payment.entity.TransactionEventOutboxDO;
import com.scott.payment.payment.entity.TransactionOperationDO;
import com.scott.payment.payment.entity.TransactionOrderDO;
import com.scott.payment.payment.entity.TransactionChannelCallbackLogDO;
import com.scott.payment.payment.mapper.TransactionChannelCallbackLogMapper;
import com.scott.payment.payment.mapper.TransactionChannelCallbackMapper;
import com.scott.payment.payment.mq.TransactionMqConstants;
import com.scott.payment.payment.service.TransactionEventOutboxService;
import com.scott.payment.payment.service.TransactionRecordService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 渠道回调服务单元测试，验证 MPGS 回调按 order.id 与 transaction.id 定位动作并推进平台状态。
 */
class DefaultTransactionCallbackServiceTests {

    @Test
    void unconfirmedScottCallbackUsesSeparateBusinessIdempotencyKey() {
        var callbackLogMapper = mock(TransactionChannelCallbackLogMapper.class);
        var callbackMapper = mock(TransactionChannelCallbackMapper.class);
        var recordService = mock(TransactionRecordService.class);
        when(callbackLogMapper.insertLogical(any())).thenReturn(1);
        when(callbackMapper.insertLogical(any())).thenReturn(1);
        when(callbackMapper.updateProcessResultLogical(anyString(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any())).thenReturn(1);
        var service = new DefaultTransactionCallbackService(callbackLogMapper, callbackMapper, recordService,
                new CapturingEventOutboxService(), new TransactionShardingKeyParser(),
                new DefaultChannelTransactionStatusResolver());
        var command = callbackCommand();
        command.setChannelCode("SCOTT_CHANNEL_A");
        command.setCallbackEventId("same-event");
        command.setScottIdentityUnresolved(true);

        service.recordChannelCallback(command);

        verify(callbackMapper).selectByIdempotency(eq("SCOTT_CHANNEL_A"),
                eq("SCOTT_CHANNEL_A:UNRESOLVED_EVENT:same-event"), any());
    }

    @Test
    void shouldApplyCardAuthorizationReferencesBeforeCompletingCallback() {
        TransactionChannelCallbackLogMapper callbackLogMapper = mock(TransactionChannelCallbackLogMapper.class);
        TransactionChannelCallbackMapper callbackMapper = mock(TransactionChannelCallbackMapper.class);
        TransactionRecordService recordService = mock(TransactionRecordService.class);
        when(callbackLogMapper.insertLogical(any())).thenReturn(1);
        when(callbackMapper.insertLogical(any())).thenReturn(1);
        when(callbackMapper.updateProcessResultLogical(anyString(), any(), any(), any(), anyString(),
                any(), any(), any(), anyString(), any(), any())).thenReturn(1);
        TransactionOperationDO operationDO = operation();
        operationDO.setChannelCode("SCOTT_CHANNEL_A");
        when(recordService.findScottCallbackOperation(any())).thenReturn(operationDO);
        when(recordService.resolveOrderDateTime(operationDO)).thenReturn(operationDO.getTransactionDateTime());
        when(recordService.findOrder(any(LocalDateTime.class), eq("OP202607141000000000001")))
                .thenReturn(order());
        when(recordService.completeByChannelCallback(any(), any(), anyString(),
                eq(PaymentTransactionStatusEnum.SUCCESS.getCode()), any(), any(),
                eq("succeeded"), eq("SUCCESS"), eq("Captured"))).thenReturn(true);
        DefaultTransactionCallbackService callbackService = new DefaultTransactionCallbackService(
                callbackLogMapper,
                callbackMapper,
                recordService,
                new CapturingEventOutboxService(),
                new TransactionShardingKeyParser(),
                new DefaultChannelTransactionStatusResolver());
        TransactionChannelCallbackCommandDTO commandDTO = callbackCommand();
        commandDTO.setChannelCode("SCOTT_CHANNEL_A");
        commandDTO.setCallbackEventId("CMT-CHANNEL-001:SUCCESS");
        commandDTO.setChannelOrderNo("CMA-001");
        commandDTO.setChannelTransactionId("CMT-CHANNEL-001");
        commandDTO.setRawChannelStatus("succeeded");
        commandDTO.setChannelTradeStatus(ChannelTradeStatus.SUCCESS.getCode());
        commandDTO.setChannelResponseCode("SUCCESS");
        commandDTO.setChannelResponseMessage("Captured");
        commandDTO.setCallbackKind("FINANCIAL_TRANSACTION");
        commandDTO.setGatewayAckHttpStatus(200);
        commandDTO.setGatewayAckBody("SUCCESS");
        commandDTO.setExtension(Map.of(
                "merchantOrderNo", "202607141000000000001",
                "authorizationId", "CMA-001",
                "operationType", "CAPTURE",
                "authorizationCode", "000101",
                "acquirerReferenceNumber", "20261031000000000000101"));
        ArgumentCaptor<TransactionOperationDO> operationCaptor =
                ArgumentCaptor.forClass(TransactionOperationDO.class);

        callbackService.recordChannelCallback(commandDTO);

        verify(recordService).completeByChannelCallback(
                operationCaptor.capture(),
                any(TransactionOrderDO.class),
                anyString(),
                eq(PaymentTransactionStatusEnum.SUCCESS.getCode()),
                any(),
                any(),
                eq("succeeded"),
                eq("SUCCESS"),
                eq("Captured"));
        assertThat(operationCaptor.getValue().getChannelOrderNo()).isEqualTo("CMT-CHANNEL-001");
        assertThat(operationCaptor.getValue().getCallbackAuthorizationId()).isEqualTo("CMA-001");
        assertThat(operationCaptor.getValue().getChannelTransactionId()).isEqualTo("CMT-CHANNEL-001");
        assertThat(operationCaptor.getValue().getAuthCode()).isEqualTo("000101");
        assertThat(operationCaptor.getValue().getAcquirerReferenceNo())
                .isEqualTo("20261031000000000000101");
        var auditCaptor = ArgumentCaptor.forClass(TransactionChannelCallbackLogDO.class);
        verify(callbackLogMapper).insertLogical(auditCaptor.capture());
        var audit = auditCaptor.getValue();
        assertThat(audit.getPlatformResponseCode()).isEqualTo("200");
        assertThat(audit.getPlatformResponseBody()).isEqualTo("SUCCESS");
        assertThat(audit.getRequestBodyJsonMasked()).contains(
                "sha256", "verifiedFields", "channelTradeStatus", "FINANCIAL_TRANSACTION");
        assertThat(audit.getRequestBodyJsonMasked()).doesNotContain("Captured", "authorizationCode",
                "merchantOrderNo", "acquirerReferenceNumber");
    }

    /** 终态冲突或回调 CAS 竞争只登记勾兑，不能生成商户通知事件。 */
    @ParameterizedTest
    @CsvSource({
            "SUCCESS,FAILED,SCOTT_CHANNEL_A,true,CHANNEL_MATCH_QUEUED",
            "FAILED,SUCCESS,SCOTT_CHANNEL_A,true,CHANNEL_MATCH_QUEUED",
            "PROCESSING,SUCCESS,SCOTT_CHANNEL_A,true,CHANNEL_MATCH_QUEUED",
            "SUCCESS,SUCCESS,SCOTT_CHANNEL_A,false,TERMINAL_IGNORED",
            "FAILED,SUCCESS,MPGS,false,SECURITY_REJECTED"
    })
    void shouldQueueScottTerminalConflictWithoutSendingAnotherNotification(
            String currentStatus, String incomingStatus, String storedChannel,
            boolean expectQueue, String processResult) {
        TransactionChannelCallbackLogMapper callbackLogMapper = mock(TransactionChannelCallbackLogMapper.class);
        TransactionChannelCallbackMapper callbackMapper = mock(TransactionChannelCallbackMapper.class);
        TransactionRecordService recordService = mock(TransactionRecordService.class);
        when(callbackLogMapper.insertLogical(any())).thenReturn(1);
        when(callbackMapper.insertLogical(any())).thenReturn(1);
        when(callbackMapper.updateProcessResultLogical(anyString(), any(), any(), any(), anyString(),
                any(), any(), any(), anyString(), any(), any())).thenReturn(1);
        TransactionOperationDO operation = operation();
        operation.setChannelCode(storedChannel);
        operation.setTransactionType("PAYMENT");
        operation.setTransactionStatus(currentStatus);
        TransactionOrderDO order = order();
        when(recordService.findScottCallbackOperation(any())).thenReturn(operation);
        when(recordService.resolveOrderDateTime(operation)).thenReturn(order.getTransactionDateTime());
        when(recordService.findOrder(order.getTransactionDateTime(), operation.getOperationId())).thenReturn(order);
        if (expectQueue) {
            when(recordService.enqueueTerminalCallbackMatch(eq(operation), eq(order), eq(incomingStatus), any()))
                    .thenReturn(true);
        }
        CapturingEventOutboxService outbox = new CapturingEventOutboxService();
        DefaultTransactionCallbackService callbackService = new DefaultTransactionCallbackService(
                callbackLogMapper, callbackMapper, recordService, outbox, new TransactionShardingKeyParser());
        TransactionChannelCallbackCommandDTO command = callbackCommand();
        command.setChannelCode("SCOTT_CHANNEL_A");
        command.setRawChannelStatus(incomingStatus);
        command.setChannelTradeStatus(incomingStatus.equals("SUCCESS")
                ? ChannelTradeStatus.SUCCESS.getCode() : ChannelTradeStatus.FAILED.getCode());

        TransactionChannelCallbackResultDTO result = callbackService.recordChannelCallback(command);

        assertThat(result.getProcessResult()).isEqualTo(processResult);
        assertThat(outbox.eventDO).isNull();
        verify(recordService, times(expectQueue ? 1 : 0))
                .enqueueTerminalCallbackMatch(eq(operation), eq(order), eq(incomingStatus), any());
        assertThat(operation.getTransactionStatus()).isEqualTo(currentStatus);
    }

    /**
     * 渠道回调正文属于不可信敏感数据，日志只允许记录长度和不可逆摘要。
     */
    @Test
    void shouldLogCallbackBodyMetadataWithoutRawPayload() {
        TransactionChannelCallbackLogMapper callbackLogMapper = mock(TransactionChannelCallbackLogMapper.class);
        TransactionChannelCallbackMapper callbackMapper = mock(TransactionChannelCallbackMapper.class);
        TransactionRecordService recordService = mock(TransactionRecordService.class);
        when(callbackLogMapper.insertLogical(any())).thenReturn(1);
        when(callbackMapper.insertLogical(any())).thenReturn(1);
        when(callbackMapper.updateProcessResultLogical(anyString(), any(), any(), any(), anyString(),
                any(), any(), any(), anyString(), any(), any())).thenReturn(1);
        when(recordService.findOriginalChannelRequestForQueryPrimary(any()))
                .thenAnswer(call -> originalRequest(call.getArgument(0)));
        when(recordService.findOperationByChannelTransaction(
                "MPGS", "202607141000000000001", "CH202607141000000000001")).thenReturn(operation());
        when(recordService.findOrder(any(LocalDateTime.class), eq("OP202607141000000000001"))).thenReturn(order());
        when(recordService.completeByChannelCallback(any(), any(), anyString(),
                eq(PaymentTransactionStatusEnum.SUCCESS.getCode()), any(), any(),
                eq("AUTHORIZED"), eq("00"), eq("Approved"))).thenReturn(true);
        DefaultTransactionCallbackService callbackService = new DefaultTransactionCallbackService(
                callbackLogMapper,
                callbackMapper,
                recordService,
                new CapturingEventOutboxService(),
                new TransactionShardingKeyParser(),
                new DefaultChannelTransactionStatusResolver());
        TransactionChannelCallbackCommandDTO commandDTO = callbackCommand();
        String rawBodyMarker = "callback-body-marker-6bd6f9b7";
        commandDTO.setRequestBodyLength(rawBodyMarker.length());
        commandDTO.setRequestBodySha256("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");

        Logger logger = (Logger) LoggerFactory.getLogger(DefaultTransactionCallbackService.class);
        boolean additive = logger.isAdditive();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.setAdditive(false);
        logger.addAppender(appender);
        try {
            callbackService.recordChannelCallback(commandDTO);

            ILoggingEvent startEvent = appender.list.stream()
                    .filter(event -> event.getFormattedMessage().contains("PAYMENT_CHANNEL_CALLBACK_START"))
                    .findFirst()
                    .orElseThrow();
            assertThat(startEvent.getFormattedMessage().contains(rawBodyMarker))
                    .as("channel callback log must not contain raw payload content")
                    .isFalse();
            assertThat(startEvent.getFormattedMessage())
                    .contains("bodyLength:")
                    .contains("bodySha256:")
                    .doesNotContain("bodySummary:");
        } finally {
            logger.detachAppender(appender);
            logger.setAdditive(additive);
            appender.stop();
        }
    }

    /**
     * ShardingSphere 模式必须在同一交易数据源事务中只使用逻辑表，并以分片时间、版本和当前状态完成回调 CAS。
     */
    @Test
    void shouldUseLogicalCallbackTableFamilyInShardingSphereMode() {
        TransactionChannelCallbackLogMapper callbackLogMapper = mock(TransactionChannelCallbackLogMapper.class);
        TransactionChannelCallbackMapper callbackMapper = mock(TransactionChannelCallbackMapper.class);
        TransactionRecordService recordService = mock(TransactionRecordService.class);
        LocalDateTime transactionDateTime = LocalDateTime.of(2026, 7, 14, 10, 0);
        when(callbackLogMapper.insertLogical(any())).thenReturn(1);
        when(callbackMapper.insertLogical(any())).thenReturn(1);
        when(callbackMapper.updateProcessResultLogical(anyString(), any(), any(), any(), anyString(),
                any(), any(), any(), anyString(), any(), any())).thenReturn(1);
        when(recordService.findOriginalChannelRequestForQueryPrimary(any()))
                .thenAnswer(call -> originalRequest(call.getArgument(0)));
        when(recordService.findOperationByChannelTransaction(
                "MPGS", "202607141000000000001", "CH202607141000000000001")).thenReturn(operation());
        when(recordService.findOrder(transactionDateTime, "OP202607141000000000001")).thenReturn(order());
        when(recordService.completeByChannelCallback(any(), any(), anyString(),
                eq(PaymentTransactionStatusEnum.SUCCESS.getCode()), any(), any(),
                eq("AUTHORIZED"), eq("00"), eq("Approved"))).thenReturn(true);
        DefaultTransactionCallbackService callbackService = new DefaultTransactionCallbackService(
                callbackLogMapper,
                callbackMapper,
                recordService,
                new CapturingEventOutboxService(),
                new TransactionShardingKeyParser(),
                new DefaultChannelTransactionStatusResolver());

        TransactionChannelCallbackResultDTO resultDTO = callbackService.recordChannelCallback(callbackCommand());

        assertThat(resultDTO.getCallbackStatus()).isEqualTo("PROCESSED");
        verify(callbackLogMapper).insertLogical(any());
        verify(callbackMapper).selectByIdempotency(
                eq("MPGS"), anyString(), eq(transactionDateTime));
        verify(callbackMapper).insertLogical(any());
        verify(callbackMapper).updateProcessResultLogical(
                anyString(),
                eq(transactionDateTime),
                eq(0),
                eq(List.of("RECEIVED", "FAILED")),
                eq("PROCESSED"),
                eq(PaymentTransactionStatusEnum.SUCCESS.getCode()),
                eq(PaymentTransactionStatusEnum.PROCESSING.getCode()),
                eq(PaymentTransactionStatusEnum.SUCCESS.getCode()),
                eq("STATUS_CHANGED"),
                any(),
                any(LocalDateTime.class));
    }

    /**
     * 并发请求在先查后插窗口命中唯一键时，应回查并返回已存在的回调，不得重复推进交易状态。
     */
    @Test
    void shouldRecoverConcurrentDuplicateByReloadingExistingCallback() {
        TransactionChannelCallbackLogMapper callbackLogMapper = mock(TransactionChannelCallbackLogMapper.class);
        TransactionChannelCallbackMapper callbackMapper = mock(TransactionChannelCallbackMapper.class);
        TransactionRecordService recordService = mock(TransactionRecordService.class);
        LocalDateTime transactionDateTime = LocalDateTime.of(2026, 7, 14, 10, 0);
        TransactionChannelCallbackDO existed = existingCallback();
        when(callbackLogMapper.insertLogical(any())).thenReturn(1);
        when(callbackMapper.selectByIdempotency(eq("MPGS"), anyString(), eq(transactionDateTime)))
                .thenReturn(null, existed);
        when(callbackMapper.insertLogical(any()))
                .thenThrow(new DuplicateKeyException("callback idempotency key conflict"));
        when(recordService.findOriginalChannelRequestForQueryPrimary(any()))
                .thenAnswer(call -> originalRequest(call.getArgument(0)));
        when(recordService.findOperationByChannelTransaction(
                "MPGS", "202607141000000000001", "CH202607141000000000001")).thenReturn(operation());
        when(recordService.findOrder(transactionDateTime, "OP202607141000000000001")).thenReturn(order());
        DefaultTransactionCallbackService callbackService = new DefaultTransactionCallbackService(
                callbackLogMapper,
                callbackMapper,
                recordService,
                new CapturingEventOutboxService(),
                new TransactionShardingKeyParser(),
                new DefaultChannelTransactionStatusResolver());

        TransactionChannelCallbackResultDTO resultDTO = callbackService.recordChannelCallback(callbackCommand());

        assertThat(resultDTO.getCallbackId()).isEqualTo("CCB202607141000000000001");
        assertThat(resultDTO.getCallbackStatus()).isEqualTo("PROCESSED");
        assertThat(resultDTO.getProcessResult()).isEqualTo("DUPLICATE");
        verify(callbackMapper, times(2)).selectByIdempotency(eq("MPGS"), anyString(), eq(transactionDateTime));
        verify(recordService, never()).completeByChannelCallback(any(), any(), anyString(),
                anyString(), any(), any(), any(), any(), any());
        verify(callbackMapper, never()).updateProcessResultLogical(
                anyString(), any(), any(), any(), anyString(), any(), any(), any(), anyString(), any(), any());
    }

    /**
     * 回调处理结果 CAS 冲突必须抛出异常，让外层事务回滚交易状态、Outbox 和回调记录。
     */
    @Test
    void shouldFailTransactionWhenLogicalCallbackCasConflicts() {
        TransactionChannelCallbackLogMapper callbackLogMapper = mock(TransactionChannelCallbackLogMapper.class);
        TransactionChannelCallbackMapper callbackMapper = mock(TransactionChannelCallbackMapper.class);
        TransactionRecordService recordService = mock(TransactionRecordService.class);
        LocalDateTime transactionDateTime = LocalDateTime.of(2026, 7, 14, 10, 0);
        when(callbackLogMapper.insertLogical(any())).thenReturn(1);
        when(callbackMapper.insertLogical(any())).thenReturn(1);
        when(callbackMapper.updateProcessResultLogical(anyString(), any(), any(), any(), anyString(),
                any(), any(), any(), anyString(), any(), any())).thenReturn(0);
        when(recordService.findOriginalChannelRequestForQueryPrimary(any()))
                .thenAnswer(call -> originalRequest(call.getArgument(0)));
        when(recordService.findOperationByChannelTransaction(
                "MPGS", "202607141000000000001", "CH202607141000000000001")).thenReturn(operation());
        when(recordService.findOrder(transactionDateTime, "OP202607141000000000001")).thenReturn(order());
        when(recordService.completeByChannelCallback(any(), any(), anyString(),
                eq(PaymentTransactionStatusEnum.SUCCESS.getCode()), any(), any(),
                eq("AUTHORIZED"), eq("00"), eq("Approved"))).thenReturn(true);
        DefaultTransactionCallbackService callbackService = new DefaultTransactionCallbackService(
                callbackLogMapper,
                callbackMapper,
                recordService,
                new CapturingEventOutboxService(),
                new TransactionShardingKeyParser(),
                new DefaultChannelTransactionStatusResolver());

        assertThatThrownBy(() -> callbackService.recordChannelCallback(callbackCommand()))
                .isInstanceOf(ServiceException.class)
                .hasMessage("callback process state has changed");
        verify(recordService).completeByChannelCallback(any(), any(), anyString(),
                eq(PaymentTransactionStatusEnum.SUCCESS.getCode()), any(), any(),
                eq("AUTHORIZED"), eq("00"), eq("Approved"));
    }

    /**
     * 金额、归属或原请求证据不符时保留待确认，不调用资金终态写入或发布通知。
     */
    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "amount", "currency", "missing", "orderTotal", "mid", "type", "channel", "request", "notSent"
    })
    void shouldLeaveInconsistentMpgsMoneyPendingWithoutPublishing(String conflict) {
        TransactionChannelCallbackMapper callbackMapper = mock(TransactionChannelCallbackMapper.class);
        TransactionRecordService recordService = mock(TransactionRecordService.class);
        when(callbackMapper.insertLogical(any(TransactionChannelCallbackDO.class))).thenReturn(1);
        when(callbackMapper.updateProcessResultLogical(anyString(), any(), any(), any(), anyString(),
                any(), any(), any(), anyString(), any(), any()))
                .thenReturn(1);
        var action = operation();
        var request = originalRequest(action);
        when(recordService.findOriginalChannelRequestForQueryPrimary(action)).thenReturn(request);
        when(recordService.findOperationByChannelTransaction("MPGS", "202607141000000000001", "CH202607141000000000001"))
                .thenReturn(action);
        when(recordService.findOrder(LocalDateTime.of(2026, 7, 14, 10, 0), "OP202607141000000000001"))
                .thenReturn(order());
        CapturingEventOutboxService eventOutboxService = new CapturingEventOutboxService();
        DefaultTransactionCallbackService callbackService = new DefaultTransactionCallbackService(
                mock(TransactionChannelCallbackLogMapper.class),
                callbackMapper,
                recordService,
                eventOutboxService,
                new TransactionShardingKeyParser());

        TransactionChannelCallbackCommandDTO command = callbackCommand();
        switch (conflict) {
            case "amount" -> command.setAmount(new BigDecimal("1.23"));
            case "currency" -> command.setCurrency("EUR");
            case "missing" -> command.setAmount(null);
            case "orderTotal" -> command.getExtension().remove("moneySource");
            case "mid" -> command.getExtension().put("merchant", "OTHER");
            case "type" -> command.getExtension().put("transactionType", "REFUND");
            case "channel" -> action.setChannelCode("WPGXML");
            case "request" -> request.setChannelMidConfigId(2002L);
            case "notSent" -> request.setRequestStatus("INIT");
            default -> throw new AssertionError(conflict);
        }
        assertThat(callbackService.recordChannelCallback(command).getProcessResult()).isEqualTo("PENDING_STATE_MAPPING");
        verify(recordService, never()).completeByChannelCallback(any(), any(), anyString(), anyString(),
                any(), any(), any(), any(), any());
        assertThat(eventOutboxService.eventDO).isNull();
    }

    /** MPGS 双号、动作和金额一致时，成功回调落终态并发布一次通知。 */
    @Test
    void shouldProcessMpgsApprovedCallbackByChannelOrderAndTransactionId() {
        TransactionChannelCallbackMapper callbackMapper = mock(TransactionChannelCallbackMapper.class);
        TransactionRecordService recordService = mock(TransactionRecordService.class);
        when(callbackMapper.insertLogical(any(TransactionChannelCallbackDO.class))).thenReturn(1);
        when(callbackMapper.updateProcessResultLogical(anyString(), any(), any(), any(), anyString(),
                any(), any(), any(), anyString(), any(), any()))
                .thenReturn(1);
        when(recordService.findOriginalChannelRequestForQueryPrimary(any()))
                .thenAnswer(call -> originalRequest(call.getArgument(0)));
        when(recordService.findOperationByChannelTransaction("MPGS", "202607141000000000001", "CH202607141000000000001"))
                .thenReturn(operation());
        when(recordService.findOrder(LocalDateTime.of(2026, 7, 14, 10, 0), "OP202607141000000000001"))
                .thenReturn(order());
        when(recordService.completeByChannelCallback(any(), any(), anyString(), eq(PaymentTransactionStatusEnum.SUCCESS.getCode()),
                any(), any(), eq("AUTHORIZED"), eq("00"), eq("Approved"))).thenReturn(true);
        CapturingEventOutboxService eventOutboxService = new CapturingEventOutboxService();
        DefaultTransactionCallbackService callbackService = new DefaultTransactionCallbackService(
                mock(TransactionChannelCallbackLogMapper.class),
                callbackMapper,
                recordService,
                eventOutboxService,
                new TransactionShardingKeyParser());

        TransactionChannelCallbackResultDTO resultDTO = callbackService.recordChannelCallback(callbackCommand());

        assertThat(resultDTO.getCallbackStatus()).isEqualTo("PROCESSED");
        assertThat(resultDTO.getProcessResult()).isEqualTo("STATUS_CHANGED");
        assertThat(resultDTO.getTransactionId()).isEqualTo("202607141000000000001");
        verify(recordService).completeByChannelCallback(any(), any(), anyString(),
                eq(PaymentTransactionStatusEnum.SUCCESS.getCode()), any(), any(),
                eq("AUTHORIZED"), eq("00"), eq("Approved"));
        assertThat(eventOutboxService.eventDO).isNotNull();
        assertThat(eventOutboxService.eventDO.getEventType())
                .isEqualTo(TransactionMqConstants.TRANSACTION_CALLBACK_PROCESSED_TAG);
        assertThat(eventOutboxService.eventDO.getTransactionId()).isEqualTo("202607141000000000001");
    }

    @Test
    void checkoutAnchorAndFundsNumberUseThePersistedCallbackPartition() {
        var callbackMapper = mock(TransactionChannelCallbackMapper.class);
        var recordService = mock(TransactionRecordService.class);
        String idBody = "261001000000000000001";
        String checkoutAnchor = idBody + LuhnMod10Utils.calculateCheckDigit(idBody);
        String fundsBody = "261001000100000000002";
        String id = fundsBody + LuhnMod10Utils.calculateCheckDigit(fundsBody);
        var originalTime = LocalDateTime.of(2026, 9, 30, 23, 59, 59, 999_000_000);
        var operation = operation();
        operation.setChannelOrderNo(checkoutAnchor);
        operation.setTransactionId(id);
        operation.setTransactionDateTime(originalTime);
        operation.setOperationId("OP202609302359599990001");
        when(callbackMapper.insertLogical(any(TransactionChannelCallbackDO.class))).thenReturn(1);
        when(callbackMapper.updateProcessResultLogical(anyString(), any(), any(), any(), anyString(),
                any(), any(), any(), anyString(), any(), any())).thenReturn(1);
        when(recordService.findOriginalChannelRequestForQueryPrimary(operation)).thenReturn(originalRequest(operation));
        when(recordService.findOperationByTrustedMpgsCallback(eq(checkoutAnchor), anyString())).thenReturn(operation);
        var original = order();
        original.setOperationId(operation.getOperationId());
        when(recordService.findOrder(originalTime, operation.getOperationId())).thenReturn(original);
        when(recordService.completeByChannelCallback(any(), any(), anyString(), eq(PaymentTransactionStatusEnum.SUCCESS.getCode()),
                any(), any(), eq("AUTHORIZED"), eq("00"), eq("Approved"))).thenReturn(true);
        var events = new CapturingEventOutboxService();
        var service = new DefaultTransactionCallbackService(mock(TransactionChannelCallbackLogMapper.class),
                callbackMapper, recordService, events, new TransactionShardingKeyParser());
        var command = callbackCommand();
        command.setChannelOrderNo(checkoutAnchor);
        command.setTransactionId(null);

        var result = service.recordChannelCallback(command);

        assertThat(result.getCallbackStatus()).isEqualTo("PROCESSED");
        assertThat(result.getTransactionId()).isEqualTo(id);
        assertThat(events.eventDO.getTransactionDateTime()).isEqualTo(originalTime);
    }

    @Test
    void unresolvedCheckoutChannelTupleNeverFallsBackToTheOriginalFundsNumber() {
        var callbackMapper = mock(TransactionChannelCallbackMapper.class);
        var recordService = mock(TransactionRecordService.class);
        String idBody = "261001000000000000001";
        String checkoutAnchor = idBody + LuhnMod10Utils.calculateCheckDigit(idBody);
        String fundsBody = "261001000100000000002";
        String originalFundsOrder = fundsBody + LuhnMod10Utils.calculateCheckDigit(fundsBody);
        when(callbackMapper.insertLogical(any(TransactionChannelCallbackDO.class))).thenReturn(1);
        when(callbackMapper.updateProcessResultLogical(anyString(), any(), any(), any(), anyString(),
                any(), any(), any(), any(), any(), any())).thenReturn(1);
        when(recordService.findOperationByTrustedMpgsCallback(checkoutAnchor, "UNMATCHED-ACTION"))
                .thenThrow(new DefaultTransactionRecordService.CheckoutChannelTupleUnresolvedException());
        var service = new DefaultTransactionCallbackService(mock(TransactionChannelCallbackLogMapper.class),
                callbackMapper, recordService, new CapturingEventOutboxService(), new TransactionShardingKeyParser());
        var command = callbackCommand();
        command.setChannelOrderNo(checkoutAnchor);
        command.setChannelTransactionId("UNMATCHED-ACTION");
        command.setTransactionId(originalFundsOrder);

        var result = service.recordChannelCallback(command);

        assertThat(result.getCallbackStatus()).isEqualTo("FAILED");
        assertThat(result.getTransactionId()).isEqualTo("UNKNOWN");
        verify(recordService, never()).findSourceOperationByTransactionId(anyString());
        verify(recordService, never()).completeByChannelCallback(any(), any(), anyString(),
                anyString(), any(), any(), any(), any(), any());
    }

    /**
     * WorldPay 同一订单可能先回调 AUTHORISED 再回调 CAPTURED，幂等键必须区分原始状态，不能吞掉后续 captured 终态事件。
     */
    @Test
    void shouldNotTreatWorldPayCapturedAsDuplicateAfterAuthorisedCallback() {
        TransactionChannelCallbackMapper callbackMapper = mock(TransactionChannelCallbackMapper.class);
        TransactionRecordService recordService = mock(TransactionRecordService.class);
        when(callbackMapper.insertLogical(any(TransactionChannelCallbackDO.class))).thenReturn(1);
        when(callbackMapper.updateProcessResultLogical(anyString(), any(), any(), any(), anyString(),
                any(), any(), any(), anyString(), any(), any()))
                .thenReturn(1);
        TransactionOperationDO operationDO = operation();
        operationDO.setTransactionType(PaymentTransactionTypeEnum.PAYMENT.getCode());
        when(recordService.findOriginalChannelRequestForQueryPrimary(any()))
                .thenAnswer(call -> originalRequest(call.getArgument(0)));
        when(recordService.findOperationByChannelTransaction("WPGXML", "202607141000000000001", "CH202607141000000000001"))
                .thenReturn(operationDO);
        when(recordService.findOrder(LocalDateTime.of(2026, 7, 14, 10, 0), "OP202607141000000000001"))
                .thenReturn(order());
        when(recordService.completeByChannelCallback(any(), any(), anyString(), eq(PaymentTransactionStatusEnum.SUCCESS.getCode()),
                any(), any(), eq("CAPTURED"), eq("CAPTURED"), eq("CAPTURED"))).thenReturn(true);
        DefaultTransactionCallbackService callbackService = new DefaultTransactionCallbackService(
                mock(TransactionChannelCallbackLogMapper.class),
                callbackMapper,
                recordService,
                new CapturingEventOutboxService(),
                new TransactionShardingKeyParser());

        TransactionChannelCallbackCommandDTO commandDTO = callbackCommand();
        commandDTO.setChannelCode("WPGXML");
        commandDTO.setRequestUri("/channel/v1/callbacks/WPGXML");
        commandDTO.setRequestBodyLength(10);
        commandDTO.setRequestBodySha256("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb");
        commandDTO.setCallbackEventId("wpg-authorised-event");
        commandDTO.setRawChannelStatus("AUTHORISED");
        commandDTO.setChannelTradeStatus(ChannelTradeStatus.AUTHORIZED.getCode());
        commandDTO.setChannelResponseCode("AUTHORISED");
        commandDTO.setChannelResponseMessage("AUTHORISED");
        TransactionChannelCallbackResultDTO authorised = callbackService.recordChannelCallback(commandDTO);
        commandDTO.setRequestBodyLength(8);
        commandDTO.setRequestBodySha256("cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc");
        commandDTO.setCallbackEventId("wpg-captured-event");
        commandDTO.setRawChannelStatus("CAPTURED");
        commandDTO.setChannelTradeStatus(ChannelTradeStatus.CAPTURED.getCode());
        commandDTO.setChannelResponseCode("CAPTURED");
        commandDTO.setChannelResponseMessage("CAPTURED");
        TransactionChannelCallbackResultDTO captured = callbackService.recordChannelCallback(commandDTO);

        assertThat(authorised.getCallbackStatus()).isEqualTo("RECEIVED");
        assertThat(authorised.getProcessResult()).isEqualTo("PENDING_STATE_MAPPING");
        assertThat(captured.getCallbackStatus()).isEqualTo("PROCESSED");
        assertThat(captured.getProcessResult()).isEqualTo("STATUS_CHANGED");
        verify(recordService, never()).completeByChannelCallback(any(), any(), anyString(),
                eq(PaymentTransactionStatusEnum.SUCCESS.getCode()), any(), any(),
                eq("AUTHORISED"), any(), any());
        verify(recordService).completeByChannelCallback(any(), any(), anyString(),
                eq(PaymentTransactionStatusEnum.SUCCESS.getCode()), any(), any(),
                eq("CAPTURED"), eq("CAPTURED"), eq("CAPTURED"));
    }

    /**
     * 未通过入口验签的事件不得进入 Inbox Worker，更不得写回调业务表或推进交易状态。
     */
    @Test
    void shouldRejectUnsafeCallbackWithoutChangingTransactionStatus() {
        TransactionChannelCallbackMapper callbackMapper = mock(TransactionChannelCallbackMapper.class);
        TransactionChannelCallbackLogMapper callbackLogMapper = mock(TransactionChannelCallbackLogMapper.class);
        TransactionRecordService recordService = mock(TransactionRecordService.class);
        when(callbackMapper.insertLogical(any(TransactionChannelCallbackDO.class))).thenReturn(1);
        when(callbackMapper.updateProcessResultLogical(anyString(), any(), any(), any(), anyString(),
                any(), any(), any(), anyString(), any(), any()))
                .thenReturn(1);
        when(recordService.findOriginalChannelRequestForQueryPrimary(any()))
                .thenAnswer(call -> originalRequest(call.getArgument(0)));
        when(recordService.findOperationByChannelTransaction("MPGS", "202607141000000000001", "CH202607141000000000001"))
                .thenReturn(operation());
        when(recordService.findOrder(LocalDateTime.of(2026, 7, 14, 10, 0), "OP202607141000000000001"))
                .thenReturn(order());
        CapturingEventOutboxService eventOutboxService = new CapturingEventOutboxService();
        DefaultTransactionCallbackService callbackService = new DefaultTransactionCallbackService(
                callbackLogMapper,
                callbackMapper,
                recordService,
                eventOutboxService,
                new TransactionShardingKeyParser());
        TransactionChannelCallbackCommandDTO commandDTO = callbackCommand();
        commandDTO.setSignatureValid(false);

        assertThatThrownBy(() -> callbackService.recordChannelCallback(commandDTO))
                .isInstanceOf(ServiceException.class);

        verify(callbackLogMapper, never()).insertLogical(any());
        verify(callbackMapper, never()).insertLogical(any());
        verify(recordService, never()).completeByChannelCallback(any(), any(), anyString(),
                anyString(), any(), any(), any(), any(), any());
        assertThat(eventOutboxService.eventDO).isNull();
    }

    @Test
    void shouldRecordUnresolvedCallbackWhenOperationIsMissing() {
        TransactionChannelCallbackLogMapper callbackLogMapper = mock(TransactionChannelCallbackLogMapper.class);
        TransactionChannelCallbackMapper callbackMapper = mock(TransactionChannelCallbackMapper.class);
        TransactionRecordService recordService = mock(TransactionRecordService.class);
        when(callbackLogMapper.insertLogical(any())).thenReturn(1);
        when(callbackMapper.insertLogical(any())).thenReturn(1);
        when(callbackMapper.updateProcessResultLogical(anyString(), any(), any(), any(), anyString(),
                any(), any(), any(), any(), any(), any())).thenReturn(1);
        DefaultTransactionCallbackService callbackService = new DefaultTransactionCallbackService(
                callbackLogMapper,
                callbackMapper,
                recordService,
                new CapturingEventOutboxService(),
                new TransactionShardingKeyParser());

        TransactionChannelCallbackResultDTO resultDTO = callbackService.recordChannelCallback(callbackCommand());

        assertThat(resultDTO.getCallbackStatus()).isEqualTo("FAILED");
        assertThat(resultDTO.getFailReason()).isEqualTo("transaction_id can not be resolved from callback");
        verify(recordService, never()).findSourceOperationByTransactionId(anyString());
        verify(recordService, never()).completeByChannelCallback(any(), any(), anyString(),
                anyString(), any(), any(), any(), any(), any());
    }

    /**
     * 3DS Method callback 只是认证前置通知，不得推进支付终态或发送商户通知事件。
     */
    @Test
    void shouldRecordThreeDsCallbackWithoutChangingTransactionStatus() {
        TransactionChannelCallbackMapper callbackMapper = mock(TransactionChannelCallbackMapper.class);
        TransactionRecordService recordService = mock(TransactionRecordService.class);
        when(callbackMapper.insertLogical(any(TransactionChannelCallbackDO.class))).thenReturn(1);
        when(callbackMapper.updateProcessResultLogical(anyString(), any(), any(), any(), anyString(),
                any(), any(), any(), anyString(), any(), any()))
                .thenReturn(1);
        when(recordService.findSourceOperationByTransactionId("202607141000000000001"))
                .thenReturn(operation());
        when(recordService.findOrder(LocalDateTime.of(2026, 7, 14, 10, 0), "OP202607141000000000001"))
                .thenReturn(order());
        CapturingEventOutboxService eventOutboxService = new CapturingEventOutboxService();
        DefaultTransactionCallbackService callbackService = new DefaultTransactionCallbackService(
                mock(TransactionChannelCallbackLogMapper.class),
                callbackMapper,
                recordService,
                eventOutboxService,
                new TransactionShardingKeyParser());
        TransactionChannelCallbackCommandDTO commandDTO = callbackCommand();
        commandDTO.setCallbackType("THREE_DS_AUTHENTICATION_CALLBACK");
        commandDTO.setChannelEventType("THREE_DS_CALLBACK");
        commandDTO.setRequestUri("/channel/v1/callbacks/MPGS/3ds");
        commandDTO.setRequestBodyLength(142);
        commandDTO.setRequestBodySha256("dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd");
        commandDTO.setCallbackKind(ChannelCallbackKind.THREE_DS_AUTHENTICATION.name());
        commandDTO.setCallbackEventId("7f880d1d-6d8d-4d7a-83af-7465d3f0c1b8");
        commandDTO.setChannelTransactionId("7f880d1d-6d8d-4d7a-83af-7465d3f0c1b8");
        commandDTO.setRawChannelStatus("3DS_METHOD_COMPLETED");
        commandDTO.setChannelTradeStatus(ChannelTradeStatus.PENDING.getCode());
        commandDTO.setChannelResponseCode("3DS_METHOD_COMPLETED");
        commandDTO.setChannelResponseMessage("3DS method completion callback received");

        TransactionChannelCallbackResultDTO resultDTO = callbackService.recordChannelCallback(commandDTO);

        assertThat(resultDTO.getCallbackStatus()).isEqualTo("RECEIVED");
        assertThat(resultDTO.getProcessResult()).isEqualTo("PENDING_STATE_MAPPING");
        verify(recordService, never()).completeByChannelCallback(any(), any(), anyString(),
                anyString(), any(), any(), any(), any(), any());
        verify(callbackMapper).updateProcessResultLogical(anyString(), any(), any(), any(),
                eq("RECEIVED"), any(), any(), any(), eq("PENDING_STATE_MAPPING"),
                eq("3ds authentication callback waits payer authentication or payment result confirmation"), any());
        assertThat(eventOutboxService.eventDO).isNull();
    }

    /**
     * MPGS order.notificationUrl 会把后续资金通知投递到原 /3ds URL；Provider 已识别为资金事件时，
     * 支付核心必须忽略入口的旧 3DS 标签并正常推进交易终态。
     */
    @Test
    void shouldProcessFinancialWebhookDeliveredToThreeDsNotificationUrl() {
        TransactionChannelCallbackMapper callbackMapper = mock(TransactionChannelCallbackMapper.class);
        TransactionRecordService recordService = mock(TransactionRecordService.class);
        when(callbackMapper.insertLogical(any(TransactionChannelCallbackDO.class))).thenReturn(1);
        when(callbackMapper.updateProcessResultLogical(anyString(), any(), any(), any(), anyString(),
                any(), any(), any(), anyString(), any(), any())).thenReturn(1);
        when(recordService.findOriginalChannelRequestForQueryPrimary(any()))
                .thenAnswer(call -> originalRequest(call.getArgument(0)));
        when(recordService.findOperationByChannelTransaction(
                "MPGS", "202607141000000000001", "CH202607141000000000001")).thenReturn(operation());
        when(recordService.findOrder(LocalDateTime.of(2026, 7, 14, 10, 0), "OP202607141000000000001"))
                .thenReturn(order());
        when(recordService.completeByChannelCallback(any(), any(), anyString(),
                eq(PaymentTransactionStatusEnum.SUCCESS.getCode()), any(), any(),
                eq("AUTHORIZED"), eq("00"), eq("Approved"))).thenReturn(true);
        CapturingEventOutboxService eventOutboxService = new CapturingEventOutboxService();
        DefaultTransactionCallbackService callbackService = new DefaultTransactionCallbackService(
                mock(TransactionChannelCallbackLogMapper.class),
                callbackMapper,
                recordService,
                eventOutboxService,
                new TransactionShardingKeyParser());
        TransactionChannelCallbackCommandDTO commandDTO = callbackCommand();
        commandDTO.setCallbackType("THREE_DS_AUTHENTICATION_CALLBACK");
        commandDTO.setChannelEventType("THREE_DS_CALLBACK");
        commandDTO.setRequestUri("/channel/v1/callbacks/MPGS/3ds");

        TransactionChannelCallbackResultDTO resultDTO = callbackService.recordChannelCallback(commandDTO);

        assertThat(resultDTO.getCallbackStatus()).isEqualTo("PROCESSED");
        assertThat(resultDTO.getProcessResult()).isEqualTo("STATUS_CHANGED");
        verify(recordService).completeByChannelCallback(any(), any(), anyString(),
                eq(PaymentTransactionStatusEnum.SUCCESS.getCode()), any(), any(),
                eq("AUTHORIZED"), eq("00"), eq("Approved"));
        assertThat(eventOutboxService.eventDO).isNotNull();
    }

    private TransactionChannelCallbackCommandDTO callbackCommand() {
        TransactionChannelCallbackCommandDTO commandDTO = new TransactionChannelCallbackCommandDTO();
        commandDTO.setChannelCode("MPGS");
        commandDTO.setRequestUri("/channel/v1/callbacks/MPGS");
        commandDTO.setHttpMethod("POST");
        commandDTO.setSourceIp("127.0.0.1");
        commandDTO.setSignatureValid(true);
        commandDTO.setIpAllowed(true);
        commandDTO.setCallbackKind(ChannelCallbackKind.FINANCIAL_TRANSACTION.name());
        commandDTO.setCallbackEventId("CH202607141000000000001");
        commandDTO.setChannelOrderNo("202607141000000000001");
        commandDTO.setChannelTransactionId("CH202607141000000000001");
        commandDTO.getExtension().put("moneySource", "TRANSACTION");
        commandDTO.getExtension().put("merchant", "MID-1");
        commandDTO.setAmount(new BigDecimal("12.340"));
        commandDTO.setCurrency("USD");
        commandDTO.getExtension().put("transactionType", "AUTHORIZATION");
        commandDTO.setRawChannelStatus("AUTHORIZED");
        commandDTO.setChannelTradeStatus(ChannelTradeStatus.AUTHORIZED.getCode());
        commandDTO.setChannelResponseCode("00");
        commandDTO.setChannelResponseMessage("Approved");
        commandDTO.setReceivedTime(LocalDateTime.of(2026, 7, 14, 10, 1));
        commandDTO.setRequestBodyLength(281);
        commandDTO.setRequestBodySha256("eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee");
        return commandDTO;
    }

    private TransactionOperationDO operation() {
        TransactionOperationDO operationDO = new TransactionOperationDO();
        operationDO.setId(1L);
        operationDO.setChannelCode("MPGS");
        operationDO.setChannelId(101L);
        operationDO.setChannelMidConfigId(1001L);
        operationDO.setOperationId("OP202607141000000000001");
        operationDO.setTransactionId("202607141000000000001");
        operationDO.setChannelOrderNo("202607141000000000001");
        operationDO.setChannelTransactionId("CH202607141000000000001");
        operationDO.setMerchantId("200001");
        operationDO.setMerchantOrderNo("M202607140001");
        operationDO.setMerchantOrderId("AUTH202607140001");
        operationDO.setTransactionType(PaymentTransactionTypeEnum.AUTHORIZATION.getCode());
        operationDO.setTransactionStatus(PaymentTransactionStatusEnum.PROCESSING.getCode());
        operationDO.setProcessStage(PaymentProcessStageEnum.CHANNEL_PROCESSING.getCode());
        operationDO.setTransactionCurrency("USD");
        operationDO.setTransactionAmount(new BigDecimal("12.34"));
        operationDO.setTransactionDateTime(LocalDateTime.of(2026, 7, 14, 10, 0));
        operationDO.setVersion(0);
        return operationDO;
    }

    private TransactionChannelRequestDO originalRequest(TransactionOperationDO action) {
        TransactionChannelRequestDO request = new TransactionChannelRequestDO();
        request.setChannelMatchFlag(0);
        request.setRequestStatus("SENT");
        request.setChannelCode(action.getChannelCode());
        request.setChannelId(action.getChannelId());
        request.setChannelMidConfigId(action.getChannelMidConfigId());
        request.setTransactionId(action.getTransactionId());
        request.setOperationId(action.getOperationId());
        request.setTransactionType(action.getTransactionType());
        request.setChannelOrderNo(action.getChannelOrderNo());
        request.setChannelTransactionId(action.getChannelTransactionId());
        request.setRequestAmount(action.getTransactionAmount());
        request.setRequestCurrency(action.getTransactionCurrency());
        return request;
    }

    private TransactionOrderDO order() {
        TransactionOrderDO orderDO = new TransactionOrderDO();
        orderDO.setOperationId("OP202607141000000000001");
        orderDO.setRootTransactionId("202607141000000000001");
        orderDO.setLatestTransactionId("202607141000000000001");
        orderDO.setTransactionType(PaymentTransactionTypeEnum.AUTHORIZATION.getCode());
        orderDO.setTransactionStatus(PaymentTransactionStatusEnum.PROCESSING.getCode());
        orderDO.setTransactionCurrency("USD");
        orderDO.setTransactionAmount(new BigDecimal("12.34"));
        orderDO.setChannelMerchantId("MID-1");
        orderDO.setCurrencyExponent(2);
        orderDO.setTransactionDateTime(LocalDateTime.of(2026, 7, 14, 10, 0));
        orderDO.setVersion(0);
        return orderDO;
    }

    private TransactionChannelCallbackDO existingCallback() {
        TransactionChannelCallbackDO callbackDO = new TransactionChannelCallbackDO();
        callbackDO.setCallbackId("CCB202607141000000000001");
        callbackDO.setTransactionId("202607141000000000001");
        callbackDO.setOperationId("OP202607141000000000001");
        callbackDO.setChannelCode("MPGS");
        callbackDO.setChannelOrderNo("202607141000000000001");
        callbackDO.setChannelTransactionId("CH202607141000000000001");
        callbackDO.setCallbackStatus("PROCESSED");
        return callbackDO;
    }

    private static class CapturingEventOutboxService implements TransactionEventOutboxService {

        private TransactionEventOutboxDO eventDO;

        /**
         * 捕获回调处理完成后创建的 Outbox 事件，供用例核对通知事实。
         */
        @Override
        public void save(TransactionEventOutboxDO eventDO) {
            this.eventDO = eventDO;
        }

        /**
         * 返回空集合以隔离回调事件创建测试，不在该替身中触发异步中继。
         */
        @Override
        public List<TransactionEventOutboxDO> listDueEvents(LocalDateTime eventTime, LocalDateTime now, int limit) {
            return List.of();
        }

        /**
         * 固定模拟发送状态更新成功；当前用例不验证 Outbox 中继的 CAS 行为。
         */
        @Override
        public boolean markSent(TransactionEventOutboxDO eventDO, LocalDateTime sentTime) {
            return true;
        }

        /**
         * 固定模拟失败状态更新成功；当前用例不验证 Outbox 重试持久化。
         */
        @Override
        public boolean markFailed(TransactionEventOutboxDO eventDO,
                                  LocalDateTime nextRetryTime,
                                  String failReason,
                                  LocalDateTime now) {
            return true;
        }
    }

}
