package com.scott.payment.payment.service.impl;

import com.scott.payment.payment.api.internal.dto.TransactionChannelCallbackCommandDTO;
import com.scott.payment.channel.payment.api.HostedWalletSimulator.State;
import com.scott.payment.channel.payment.dto.response.ChannelPaymentResponse;
import com.scott.payment.channel.payment.dto.request.ChannelPaymentRequest;
import com.scott.payment.component.core.id.LuhnMod10Utils;
import com.scott.payment.component.core.id.GlobalIdGenerator;
import com.scott.payment.component.core.json.JsonUtils;
import com.scott.payment.component.core.openapi.result.OpenApiResultCode;
import com.scott.payment.component.db.sharding.TransactionShardingKeyParser;
import com.scott.payment.component.db.sharding.TransactionShardingProperties;
import com.scott.payment.payment.api.internal.dto.PaymentCreateCommandDTO;
import com.scott.payment.payment.api.internal.dto.PaymentCreateResultDTO;
import com.scott.payment.payment.api.internal.dto.TransactionMerchantApiResponseLogUpdateCommandDTO;
import com.scott.payment.payment.config.MerchantNotificationProperties;
import com.scott.payment.payment.domain.state.PaymentFailureReasonEnum;
import com.scott.payment.payment.domain.state.PaymentProcessStageEnum;
import com.scott.payment.payment.domain.state.PaymentRiskDecisionEnum;
import com.scott.payment.payment.domain.state.PaymentTransactionStatusEnum;
import com.scott.payment.payment.domain.state.PaymentTransactionTypeEnum;
import com.scott.payment.payment.entity.TransactionOperationDO;
import com.scott.payment.payment.entity.PaymentCheckoutAttemptDO;
import com.scott.payment.payment.entity.PaymentCheckoutSessionDO;
import com.scott.payment.payment.entity.TransactionOrderDO;
import com.scott.payment.payment.entity.TransactionAmountChangeLogDO;
import com.scott.payment.payment.entity.TransactionChannelRequestDO;
import com.scott.payment.payment.entity.TransactionChannelInteractionLogDO;
import com.scott.payment.payment.entity.TransactionMerchantApiInteractionLogDO;
import com.scott.payment.payment.entity.TransactionMerchantNotificationDO;
import com.scott.payment.payment.entity.TransactionIdempotencyDO;
import com.scott.payment.payment.entity.TransactionLocatorDO;
import com.scott.payment.payment.entity.TransactionPaymentMethodInfoDO;
import com.scott.payment.payment.entity.TransactionStatusHistoryDO;
import com.scott.payment.payment.entity.TransactionFlowEventDO;
import com.scott.payment.payment.mapper.TransactionOperationMapper;
import com.scott.payment.payment.mapper.TransactionOrderMapper;
import com.scott.payment.payment.mapper.TransactionStatusHistoryMapper;
import com.scott.payment.payment.mapper.TransactionChannelRequestMapper;
import com.scott.payment.payment.mapper.TransactionChannelInteractionLogMapper;
import com.scott.payment.payment.mapper.TransactionFlowEventMapper;
import com.scott.payment.payment.mapper.TransactionAmountChangeLogMapper;
import com.scott.payment.payment.mapper.TransactionMerchantApiInteractionLogMapper;
import com.scott.payment.payment.mapper.TransactionMerchantNotificationMapper;
import com.scott.payment.payment.mapper.TransactionLocatorMapper;
import com.scott.payment.payment.mapper.TransactionPaymentMethodInfoMapper;
import com.scott.payment.payment.service.MerchantTransactionSnapshotService;
import com.scott.payment.payment.service.PaymentChannelRouteService;
import com.scott.payment.payment.service.TransactionIdempotencyService;
import com.scott.payment.payment.service.TransactionLifecycleEventService;
import com.scott.payment.payment.service.dto.PaymentRouteResultDTO;
import com.scott.payment.payment.service.dto.TransactionFollowUpRecordDTO;
import com.scott.payment.payment.service.dto.PaymentChannelInvokeResultDTO;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 交易事实记录服务单元测试，验证逻辑表写入携带 transaction_date_time，并保护金额、状态和通知语义。
 */
class DefaultTransactionRecordServiceTests {

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void walletLedgerWritesStandardFactsAndActivatesOneMerchantNotificationWithThePlatformNumber(boolean legacy) {
        var orderMapper = mock(TransactionOrderMapper.class);
        var operations = mock(TransactionOperationMapper.class);
        var requests = mock(TransactionChannelRequestMapper.class);
        var interactions = mock(TransactionChannelInteractionLogMapper.class);
        var notifications = mock(TransactionMerchantNotificationMapper.class);
        var locators = mock(TransactionLocatorMapper.class);
        var flowEvents = mock(TransactionFlowEventMapper.class);
        var delivery = mock(MerchantNotificationInitialDeliveryService.class);
        var records = new DefaultTransactionRecordService(orderMapper, operations,
                mock(TransactionStatusHistoryMapper.class), requests, interactions,
                flowEvents, mock(TransactionAmountChangeLogMapper.class), notifications,
                mock(TransactionMerchantApiInteractionLogMapper.class), mock(TransactionPaymentMethodInfoMapper.class),
                locators, new TransactionShardingKeyParser(), logicalShardingProperties());
        ReflectionTestUtils.setField(records, "merchantNotificationInitialDeliveryService", delivery);
        var snapshots = mock(MerchantTransactionSnapshotService.class);
        ReflectionTestUtils.setField(records, "merchantTransactionSnapshotService", snapshots);
        var ids = mock(GlobalIdGenerator.class);
        String attemptId = fixtureGlobalId("261124110123345000001");
        String legacyPlatformId = fixtureGlobalId("261124110123346000001");
        String operationId = fixtureGlobalId("261124110123346000002");
        String platformId = legacy ? legacyPlatformId : attemptId;
        when(ids.nextId()).thenReturn(legacy ? legacyPlatformId : operationId, operationId);
        var idempotency = mock(TransactionIdempotencyService.class);
        when(idempotency.tryBegin(any())).thenReturn(true);
        var lifecycleEvents = mock(TransactionLifecycleEventService.class);
        var ledger = new CheckoutWalletTransactionLedger(ids, records, idempotency, interactions, lifecycleEvents);
        var time = LocalDateTime.of(2026, 11, 24, 11, 1, 23, 346_000_000);
        var checkout = new PaymentCheckoutSessionDO();
        checkout.setMerchantRequestId("MERCHANT-REQUEST");
        checkout.setMerchantNotifyUrl("https://example.test/notify");
        var attempt = new PaymentCheckoutAttemptDO();
        attempt.setCheckoutAttemptId(attemptId);
        attempt.setMerchantId("200099");
        attempt.setMerchantOrderNo("SDKHC-WALLET-TEST");
        attempt.setPaymentMethod("APPLE_PAY");
        attempt.setLabelAmount(new BigDecimal("92.28"));
        attempt.setLabelCurrency("CAD");
        attempt.setChannelRequestAmount(new BigDecimal("65.730000"));
        attempt.setChannelRequestCurrency("USD");
        attempt.setChannelCode("SCOTT_CHANNEL_A");
        String simulationMarker = "DEV-IW-" + attemptId;
        attempt.setChannelOrderNo(legacy ? simulationMarker : platformId);
        attempt.setChannelTransactionId("CMT-WALLET-TEST");
        attempt.setTransactionDateTime(time);
        var endpoints = new CheckoutWalletTransactionLedger.WalletEndpoints(
                "http://127.0.0.1:58090", "http://127.0.0.1:8000", "http://127.0.0.1:8000");
        var quote = new CheckoutWalletTransactionLedger.Quote(2, 2, new BigDecimal("0.71231"), "TEST_RATE", time, endpoints, "CA");
        attempt.setResultSnapshot(JsonUtils.toJsonString(quote));
        var route = PaymentRouteResultDTO.routed("SCOTT_CHANNEL_A");
        route.setChannelId(5L);
        route.setMidConfigId(10L);
        route.setMetadataValues(Map.of("apiKey", "test-key-must-not-be-stored"));

        var identity = ledger.open(checkout, attempt, route, quote, false);

        verify(snapshots).recordInitialSnapshots(argThat(command -> "APPLE_PAY".equals(command.getPaymentMethod())),
                argThat(result -> platformId.equals(result.getTransactionId())), any());
        var order = ArgumentCaptor.forClass(TransactionOrderDO.class);
        var operation = ArgumentCaptor.forClass(TransactionOperationDO.class);
        var locator = ArgumentCaptor.forClass(TransactionLocatorDO.class);
        var notification = ArgumentCaptor.forClass(TransactionMerchantNotificationDO.class);
        var request = ArgumentCaptor.forClass(TransactionChannelRequestDO.class);
        var interaction = ArgumentCaptor.forClass(TransactionChannelInteractionLogDO.class);
        verify(orderMapper).insert(order.capture());
        verify(operations).insert(operation.capture());
        verify(locators).insert(locator.capture());
        verify(notifications).insertLogical(notification.capture());
        verify(requests).insertLogical(request.capture());
        verify(interactions).insertLogical(interaction.capture());
        assertThat(interaction.getValue().getInteractionType()).isEqualTo("REQUEST");
        assertThat(interaction.getValue().getResponseBodyJsonMasked()).isNull();
        assertThat(order.getValue().getRootTransactionId()).isEqualTo(platformId);
        assertThat(order.getValue().getChannelOrderNo()).isEqualTo(simulationMarker);
        assertThat(order.getValue().getTransactionRate()).isEqualByComparingTo("0.71231");
        assertThat(operation.getValue().getChannelTransactionId()).isEqualTo(attempt.getChannelTransactionId());
        assertThat(operation.getValue().getChannelMatchStatus()).isEqualTo("NOT_REQUIRED");
        assertThat(operation.getValue().getChannelRouteSnapshotJson()).doesNotContain("test-key-must-not-be-stored");
        assertThat(locator.getValue().getTransactionId()).isEqualTo(platformId);
        assertThat(locator.getValue().getMerchantOrderNo()).isEqualTo(attempt.getMerchantOrderNo());
        assertThat(notification.getValue().getTransactionId()).isEqualTo(platformId);
        assertThat(notification.getValue().getNextRetryTime()).isNull();
        assertThat(request.getValue().getChannelMerchantReference()).isEqualTo(attempt.getChannelOrderNo());
        assertThat(request.getValue().getChannelNotifyUrl())
                .isEqualTo("http://127.0.0.1:8000/channel/v1/callbacks/SCOTT_CHANNEL_A");
        assertThat(request.getValue().getChannelTransactionId()).isEqualTo(attempt.getChannelTransactionId());
        verify(delivery, never()).schedule(any(), any(Integer.class), any());
        var routes = mock(PaymentChannelRouteService.class);
        assertThatThrownBy(() -> OriginalTransactionRouteResolver.plan(routes, order.getValue(), operation.getValue()))
                .isInstanceOf(com.scott.payment.component.core.exception.ServiceException.class);
        verify(routes, never()).restore(any(), any(), any(), any());

        attempt.setTransactionId(identity.transactionId());
        attempt.setOperationId(identity.operationId());
        attempt.setChannelRequestId(identity.requestId());
        operation.getValue().setId(11L);
        notification.getValue().setId(51L);
        when(operations.selectByTransactionId(platformId, time)).thenReturn(operation.getValue());
        when(orderMapper.selectByOperationId(identity.operationId(), time)).thenReturn(order.getValue());
        when(requests.selectByRequestId(identity.requestId(), time)).thenReturn(channelRequestFact("SENT", 0));
        when(requests.updateStatusLogical(any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any())).thenReturn(1);
        when(interactions.updateByRequestIdLogical(any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any())).thenReturn(1);
        when(operations.completeStatus(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any())).thenReturn(1);
        when(orderMapper.markInitialSuccess(any(), any(), any(), any(), any(), any(), any())).thenReturn(1);
        when(notifications.selectPendingActivation(platformId, time, 0)).thenReturn(notification.getValue());
        when(notifications.activateByTransactionId(eq(51L), eq(platformId), eq(time), eq(0),
                any(), any(), any(), any())).thenReturn(1);

        ledger.complete(checkout, attempt, route, State.SUCCESS, null, null, false);

        verify(lifecycleEvents).saveStatusChanged(platformId, identity.operationId(), "200099", "SDKHC-WALLET-TEST",
                "PAYMENT", "SUCCESS", time);
        var auditOrder = org.mockito.Mockito.inOrder(interactions);
        auditOrder.verify(interactions, times(legacy ? 1 : 0)).resetWalletPreparationPlaceholder(
                identity.requestId(), time, platformId, attempt.getChannelOrderNo(), attempt.getChannelTransactionId());
        auditOrder.verify(interactions).updateByRequestIdLogical(eq(identity.requestId()), eq(time), eq("REQUEST_RESPONSE"),
                any(), any(), any(), any(), any(), any(), contains("SUCCESS"), any(), any(), any(), any());

        var payload = ArgumentCaptor.forClass(String.class);
        verify(notifications).activateByTransactionId(eq(51L), eq(platformId), eq(time), eq(0),
                payload.capture(), any(), any(), any());
        assertThat(payload.getValue()).contains("\"transactionId\":\"" + platformId + "\"",
                "\"transactionStatus\":\"SUCCESS\"", "\"paymentMethod\":\"APPLE_PAY\"",
                "\"currency\":\"CAD\"", "\"amount\":92.28")
                .doesNotContain(simulationMarker, attempt.getChannelTransactionId());
        verify(delivery).schedule(eq(notification.getValue()), eq(1), any());
    }

    @Test
    void globalTransactionNumberUsesLocatorTimeEvenWhenIssuedInTheNextQuarter() {
        var operationMapper = mock(TransactionOperationMapper.class);
        var locatorMapper = mock(TransactionLocatorMapper.class);
        var recordService = lookupService(operationMapper, locatorMapper);
        String nextQuarterIdBody = "261001000000000000001";
        String id = nextQuarterIdBody + LuhnMod10Utils.calculateCheckDigit(nextQuarterIdBody);
        var originalTime = LocalDateTime.of(2026, 9, 30, 23, 59, 59, 999_000_000);
        var locator = new TransactionLocatorDO();
        locator.setTransactionDateTime(originalTime);
        var operation = new TransactionOperationDO();
        when(locatorMapper.selectByTransactionIdForTrustedService(id)).thenReturn(locator);
        when(operationMapper.selectByTransactionId(id, originalTime)).thenReturn(operation);
        when(operationMapper.selectByChannelTransaction(eq("MPGS"), eq(id), eq("CHANNEL-ACTION"), eq(originalTime), any()))
                .thenReturn(java.util.List.of(operation));

        assertThat(recordService.findSourceOperationByTransactionId(id)).isSameAs(operation);
        assertThat(recordService.findOperationByChannelTransaction("MPGS", id, "CHANNEL-ACTION")).isSameAs(operation);
    }

    @Test
    void legacyTransactionNumberWithoutLocatorRetainsEncodedTimeFallback() {
        var operationMapper = mock(TransactionOperationMapper.class);
        var locatorMapper = mock(TransactionLocatorMapper.class);
        var recordService = lookupService(operationMapper, locatorMapper);
        String legacyId = "202609302359599990001";
        var originalTime = LocalDateTime.of(2026, 9, 30, 23, 59, 59, 999_000_000);
        var operation = new TransactionOperationDO();
        when(operationMapper.selectByTransactionId(legacyId, originalTime)).thenReturn(operation);

        assertThat(recordService.findSourceOperationByTransactionId(legacyId)).isSameAs(operation);
        verify(locatorMapper).selectByTransactionIdForTrustedService(legacyId);
    }

    @Test
    void trustedMpgsCheckoutAliasUsesItsOriginalQuarterAndKeepsTheExactActionIdentity() {
        var operationMapper = mock(TransactionOperationMapper.class);
        var locatorMapper = mock(TransactionLocatorMapper.class);
        var idempotency = mock(TransactionIdempotencyService.class);
        var recordService = lookupService(operationMapper, locatorMapper, idempotency);
        String checkoutAnchor = fixtureGlobalId("261001000000000000001");
        String fundsOrder = fixtureGlobalId("261001000100000000002");
        var originalTime = LocalDateTime.of(2026, 9, 30, 23, 59, 59, 999_000_000);
        var lifecycleId = "OP202609302359599990001";
        var head = checkoutHead(fundsOrder, originalTime);
        var locator = new TransactionLocatorDO();
        locator.setTransactionId(fundsOrder);
        locator.setTransactionDateTime(originalTime);
        locator.setOperationId(lifecycleId);
        locator.setMerchantId(head.getMerchantId());
        locator.setMerchantOrderNo(head.getMerchantOrderNo());

        var payment = new TransactionOperationDO();
        payment.setTransactionId(fundsOrder);
        payment.setTransactionDateTime(originalTime);
        var capture = new TransactionOperationDO();
        capture.setTransactionId("202610010005000000001");
        capture.setTransactionDateTime(LocalDateTime.of(2026, 10, 1, 0, 5));
        when(idempotency.findAttachedCheckoutPreparations(checkoutAnchor)).thenReturn(List.of(head));
        when(locatorMapper.selectByTransactionIdForTrustedService(fundsOrder)).thenReturn(locator);
        when(operationMapper.selectByChannelTransactionInLifecycle(eq("MPGS"), eq(checkoutAnchor), eq("FUNDS"),
                eq(lifecycleId), eq(originalTime), any())).thenReturn(List.of(payment));
        when(operationMapper.selectByChannelTransactionInLifecycle(eq("MPGS"), eq(checkoutAnchor), eq("CAPTURE"),
                eq(lifecycleId), eq(originalTime), any())).thenReturn(List.of(capture));

        assertThat(recordService.findOperationByTrustedMpgsCallback(checkoutAnchor, "FUNDS")).isSameAs(payment);
        assertThat(recordService.findOperationByTrustedMpgsCallback(checkoutAnchor, "CAPTURE")).isSameAs(capture);
        assertThatThrownBy(() -> recordService.findOperationByTrustedMpgsCallback(checkoutAnchor, "UNKNOWN"))
                .isInstanceOf(DefaultTransactionRecordService.CheckoutChannelTupleUnresolvedException.class);
        verify(operationMapper, never()).selectByTransactionId(anyString(), any());
    }

    @Test
    void trustedMpgsCheckoutAliasRequiresOneAttachedHeadAndTheAuthoritativeFundsLocator() {
        var operationMapper = mock(TransactionOperationMapper.class);
        var locatorMapper = mock(TransactionLocatorMapper.class);
        var idempotency = mock(TransactionIdempotencyService.class);
        var recordService = lookupService(operationMapper, locatorMapper, idempotency);
        String checkoutAnchor = fixtureGlobalId("261001000000000000001");
        String fundsOrder = fixtureGlobalId("261001000100000000002");
        var originalTime = LocalDateTime.of(2026, 9, 30, 23, 59, 59, 999_000_000);
        var head = checkoutHead(fundsOrder, originalTime);
        when(idempotency.findAttachedCheckoutPreparations(checkoutAnchor))
                .thenReturn(List.of(), List.of(head, head), List.of(head));

        for (int scenario = 0; scenario < 3; scenario++) {
            assertThatThrownBy(() -> recordService.findOperationByTrustedMpgsCallback(checkoutAnchor, "FUNDS"))
                    .isInstanceOf(DefaultTransactionRecordService.CheckoutChannelTupleUnresolvedException.class);
        }
        org.mockito.Mockito.verifyNoInteractions(operationMapper);
    }

    @Test
    void resolvesScottPreparedPaymentReferenceWithinItsVerifiedMid() {
        var requestMapper = mock(TransactionChannelRequestMapper.class);
        var operationMapper = mock(TransactionOperationMapper.class);
        var service = lookupService(operationMapper, mock(TransactionLocatorMapper.class), null, requestMapper);
        var time = LocalDateTime.parse("2026-11-21T18:16:57.354");
        String reference = "CR202611211816573540077";
        var request = new TransactionChannelRequestDO();
        request.setChannelCode("SCOTT_CHANNEL_A");
        request.setTransactionType("PAYMENT");
        request.setTransactionId("202611211816573540075");
        request.setOperationId("OP202611211816573540074");
        request.setTransactionDateTime(time);
        when(requestMapper.selectByRequestId(reference, time)).thenReturn(request);
        var payment = new TransactionOperationDO();
        payment.setChannelCode(request.getChannelCode());
        payment.setOperationId(request.getOperationId());
        payment.setChannelOrderNo(reference);
        payment.setChannelRouteSnapshotJson("{\"midNo\":\"TEST-MID-A\"}");
        when(operationMapper.selectByTransactionId(request.getTransactionId(), time)).thenReturn(payment);

        assertThat(service.findOperationByScottPayinReference(reference, "CMT-1", "CMT-1", "TEST-MID-A", false))
                .isSameAs(payment);
        assertThat(service.findOperationByScottPayinReference(reference, "CMT-1", "CMT-1", "TEST-MID-B", false))
                .isNull();
        payment.setChannelOrderNo("CMT-1");
        assertThat(service.findOperationByScottPayinReference(reference, "CMT-2", "CMT-2", "TEST-MID-A", false))
                .isNull();
    }

    @Test
    void resolvesScottRefundBeforeSynchronousResponseOnlyForItsFrozenReferenceAndFundingAction() {
        var requestMapper = mock(TransactionChannelRequestMapper.class);
        var operationMapper = mock(TransactionOperationMapper.class);
        var service = lookupService(operationMapper, mock(TransactionLocatorMapper.class), null, requestMapper);
        var funding = new TransactionOperationDO();
        funding.setTransactionId("202611211847086000198");
        funding.setTransactionDateTime(LocalDateTime.parse("2026-11-21T18:47:08.600"));
        funding.setTransactionType("PAYMENT");
        funding.setChannelCode("SCOTT_CHANNEL_A");
        funding.setChannelRouteSnapshotJson("{\"midNo\":\"TEST-MID-A\"}");
        funding.setChannelTransactionId("CMT-ORIGINAL");
        var refund = new TransactionOperationDO();
        refund.setTransactionId("202611211849178300230");
        refund.setTransactionDateTime(LocalDateTime.parse("2026-11-21T18:49:17.830"));
        refund.setSourceTransactionId(funding.getTransactionId());
        refund.setChannelCode("SCOTT_CHANNEL_A");
        refund.setChannelRouteSnapshotJson(funding.getChannelRouteSnapshotJson());
        refund.setTransactionType("REFUND");
        var request = new TransactionChannelRequestDO();
        request.setChannelMerchantReference(refund.getTransactionId());
        when(operationMapper.selectByTransactionId(eq(refund.getTransactionId()), any())).thenReturn(refund);
        when(operationMapper.selectByTransactionId(eq(funding.getTransactionId()), any())).thenReturn(funding);
        when(requestMapper.selectOriginalByTransaction(refund.getTransactionId(), "SCOTT_CHANNEL_A",
                refund.getTransactionDateTime())).thenReturn(request);
        var fundingRequest = new TransactionChannelRequestDO();
        fundingRequest.setChannelMerchantReference(funding.getTransactionId());
        when(requestMapper.selectOriginalByTransaction(funding.getTransactionId(), "SCOTT_CHANNEL_A",
                funding.getTransactionDateTime())).thenReturn(fundingRequest);
        var command = new TransactionChannelCallbackCommandDTO();
        command.setPathTransactionId(refund.getTransactionId());
        command.setChannelCredentialHint("TEST-MID-A");
        command.setExtension(new java.util.HashMap<>(java.util.Map.of(
                "merchantRefundNo", refund.getTransactionId(), "refundId", "CMR-REFUND",
                "merchantOrderNo", funding.getTransactionId(), "originalChannelTransactionId", "CMT-ORIGINAL")));

        assertThat(service.findScottCallbackOperation(command)).isSameAs(refund);
        command.setPathTransactionId(funding.getTransactionId());
        assertThat(service.findScottCallbackOperation(command)).isNull();
        command.setPathTransactionId(refund.getTransactionId());
        command.getExtension().put("originalChannelTransactionId", "CMT-OTHER");
        assertThat(service.findScottCallbackOperation(command)).isNull();
        command.getExtension().put("originalChannelTransactionId", "CMT-ORIGINAL");
        command.setChannelCredentialHint("TEST-MID-B");
        assertThat(service.findScottCallbackOperation(command)).isNull();
        command.setChannelCredentialHint("TEST-MID-A");
        refund.setChannelTransactionId("CMR-DIFFERENT");
        assertThat(service.findScottCallbackOperation(command)).isNull();
    }

    private static String fixtureGlobalId(String body) {
        return body + LuhnMod10Utils.calculateCheckDigit(body);
    }

    private static TransactionIdempotencyDO checkoutHead(String fundsOrder, LocalDateTime originalTime) {
        var head = new TransactionIdempotencyDO();
        head.setTransactionId(fundsOrder);
        head.setTransactionDateTime(originalTime);
        head.setMerchantId("FIXTURE-CHECKOUT");
        head.setMerchantOrderNo("checkout-order");
        return head;
    }

    private DefaultTransactionRecordService lookupService(TransactionOperationMapper operationMapper,
                                                            TransactionLocatorMapper locatorMapper) {
        return lookupService(operationMapper, locatorMapper, null);
    }

    private DefaultTransactionRecordService lookupService(TransactionOperationMapper operationMapper,
                                                            TransactionLocatorMapper locatorMapper,
                                                            TransactionIdempotencyService idempotency) {
        return lookupService(operationMapper, locatorMapper, idempotency, mock(TransactionChannelRequestMapper.class));
    }

    private DefaultTransactionRecordService lookupService(TransactionOperationMapper operationMapper,
                                                          TransactionLocatorMapper locatorMapper,
                                                          TransactionIdempotencyService idempotency,
                                                          TransactionChannelRequestMapper requestMapper) {
        return new DefaultTransactionRecordService(mock(TransactionOrderMapper.class), operationMapper,
                mock(TransactionStatusHistoryMapper.class), requestMapper,
                mock(TransactionChannelInteractionLogMapper.class), mock(TransactionFlowEventMapper.class),
                mock(TransactionAmountChangeLogMapper.class), mock(TransactionMerchantNotificationMapper.class),
                mock(TransactionMerchantApiInteractionLogMapper.class), mock(TransactionPaymentMethodInfoMapper.class),
                locatorMapper, null, new TransactionShardingKeyParser(), logicalShardingProperties(),
                new MerchantNotificationProperties(), idempotency, null);
    }

    @Test
    void merchantApiResponseLogShouldUseExplicitTransactionDateTime() {
        TransactionMerchantApiInteractionLogMapper merchantApiLogMapper =
                mock(TransactionMerchantApiInteractionLogMapper.class);
        LocalDateTime transactionDateTime = LocalDateTime.of(2026, 7, 14, 12, 30, 45, 123_000_000);
        when(merchantApiLogMapper.updateResponseCipherLogical(
                eq("opaque-transaction-id"),
                eq(transactionDateTime),
                eq("request-a"),
                any(),
                eq("digest-a"),
                eq("cipher-mask-a"),
                any(LocalDateTime.class)))
                .thenReturn(1);
        DefaultTransactionRecordService recordService = new DefaultTransactionRecordService(
                mock(TransactionOrderMapper.class),
                mock(TransactionOperationMapper.class),
                mock(TransactionStatusHistoryMapper.class),
                mock(TransactionChannelRequestMapper.class),
                mock(TransactionChannelInteractionLogMapper.class),
                mock(TransactionFlowEventMapper.class),
                mock(TransactionAmountChangeLogMapper.class),
                mock(TransactionMerchantNotificationMapper.class),
                merchantApiLogMapper,
                mock(TransactionPaymentMethodInfoMapper.class),
                new TransactionShardingKeyParser(),
                logicalShardingProperties());
        TransactionMerchantApiResponseLogUpdateCommandDTO command =
                new TransactionMerchantApiResponseLogUpdateCommandDTO();
        command.setTransactionId("opaque-transaction-id");
        command.setTransactionDateTime(transactionDateTime);
        command.setRequestId("request-a");
        command.setResponseCipherDigest("digest-a");
        command.setResponseCipherMasked("cipher-mask-a");

        assertThat(recordService.updateMerchantApiResponseLog(command)).isTrue();

        verify(merchantApiLogMapper).updateResponseCipherLogical(
                eq("opaque-transaction-id"),
                eq(transactionDateTime),
                eq("request-a"),
                any(),
                eq("digest-a"),
                eq("cipher-mask-a"),
                any(LocalDateTime.class));
    }

    @Test
    void shouldPersistAuthorizationReferencesReturnedByChannelQuery() {
        TransactionOrderMapper orderMapper = mock(TransactionOrderMapper.class);
        TransactionOperationMapper operationMapper = mock(TransactionOperationMapper.class);
        TransactionChannelRequestMapper channelRequestMapper = mock(TransactionChannelRequestMapper.class);
        when(channelRequestMapper.updateStatusLogical(
                anyString(), any(LocalDateTime.class), any(), any(List.class), anyString(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(LocalDateTime.class), any()))
                .thenReturn(1);
        DefaultTransactionRecordService recordService = new DefaultTransactionRecordService(
                orderMapper,
                operationMapper,
                mock(TransactionStatusHistoryMapper.class),
                channelRequestMapper,
                mock(TransactionChannelInteractionLogMapper.class),
                mock(TransactionFlowEventMapper.class),
                mock(TransactionAmountChangeLogMapper.class),
                mock(TransactionMerchantNotificationMapper.class),
                mock(TransactionMerchantApiInteractionLogMapper.class),
                mock(TransactionPaymentMethodInfoMapper.class),
                new TransactionShardingKeyParser(),
                logicalShardingProperties());
        LocalDateTime transactionDateTime = LocalDateTime.of(2026, 10, 31, 12, 0);
        TransactionOperationDO operationDO = new TransactionOperationDO();
        operationDO.setId(11L);
        operationDO.setOperationId("OP202610311200000000001");
        operationDO.setTransactionId("TX202610311200000000001");
        operationDO.setTransactionType(PaymentTransactionTypeEnum.AUTHORIZATION.getCode());
        operationDO.setTransactionDateTime(transactionDateTime);
        operationDO.setVersion(3);
        TransactionChannelRequestDO originalRequestDO = new TransactionChannelRequestDO();
        originalRequestDO.setRequestId("CR202610311200000000001");
        originalRequestDO.setRequestStatus("TIMEOUT");
        originalRequestDO.setVersion(7);
        ChannelPaymentResponse response = new ChannelPaymentResponse();
        response.setChannelOrderNo("CMA-001");
        response.setChannelTransactionId("CMT-CHANNEL-001");
        response.setAuthCode("000101");
        response.setAcquirerReferenceNo("20261031000000000000101");
        response.setRawChannelStatus("SUCCESS");
        PaymentChannelInvokeResultDTO invokeResultDTO = new PaymentChannelInvokeResultDTO();
        invokeResultDTO.setRequestStatus("SUCCESS");
        invokeResultDTO.setChannelResponse(response);
        invokeResultDTO.setResponseTime(transactionDateTime.plusSeconds(1));

        boolean updated = recordService.updateOriginalChannelRequestByQuery(
                operationDO,
                originalRequestDO,
                invokeResultDTO,
                PaymentTransactionStatusEnum.SUCCESS.getCode(),
                null);

        assertThat(updated).isTrue();
        verify(operationMapper).updateChannelReferencesLogical(
                11L,
                transactionDateTime,
                3,
                "CMA-001",
                "CMT-CHANNEL-001",
                "000101",
                null,
                "20261031000000000000101");
        verify(channelRequestMapper).updateChannelIdentityLogical(
                "CR202610311200000000001",
                transactionDateTime,
                8,
                "CMA-001",
                "CMT-CHANNEL-001");
        verify(orderMapper).updateInitialChannelOrderNoIfUnresolved(
                "OP202610311200000000001",
                transactionDateTime,
                "CMA-001");
    }

    /**
     * 首次交易事实应写入逻辑表，并保留业务时区与 UTC 时间字段供 ShardingSphere 路由。
     */
    @Test
    void shouldRecordInitialTransactionThroughLogicalTablesWithShardTime() {
        TransactionOrderMapper orderMapper = mock(TransactionOrderMapper.class);
        TransactionOperationMapper operationMapper = mock(TransactionOperationMapper.class);
        TransactionStatusHistoryMapper historyMapper = mock(TransactionStatusHistoryMapper.class);
        TransactionPaymentMethodInfoMapper paymentMethodInfoMapper = mock(TransactionPaymentMethodInfoMapper.class);
        TransactionFlowEventMapper flowEventMapper = mock(TransactionFlowEventMapper.class);
        TransactionLocatorMapper locatorMapper = mock(TransactionLocatorMapper.class);
        Captured<TransactionOrderDO> orderCapture = new Captured<>();
        Captured<TransactionOperationDO> operationCapture = new Captured<>();
        Captured<TransactionStatusHistoryDO> historyCapture = new Captured<>();
        Captured<TransactionPaymentMethodInfoDO> paymentInfoCapture = new Captured<>();
        Captured<TransactionLocatorDO> locatorCapture = new Captured<>();
        when(orderMapper.insert(any(TransactionOrderDO.class))).thenAnswer(invocation -> {
            orderCapture.value = invocation.getArgument(0);
            return 1;
        });
        when(operationMapper.insert(any(TransactionOperationDO.class))).thenAnswer(invocation -> {
            operationCapture.value = invocation.getArgument(0);
            return 1;
        });
        when(historyMapper.insertLogical(any(TransactionStatusHistoryDO.class))).thenAnswer(invocation -> {
            historyCapture.value = invocation.getArgument(0);
            return 1;
        });
        when(paymentMethodInfoMapper.insertLogical(any(TransactionPaymentMethodInfoDO.class))).thenAnswer(invocation -> {
            paymentInfoCapture.value = invocation.getArgument(0);
            return 1;
        });
        when(locatorMapper.insert(any(TransactionLocatorDO.class))).thenAnswer(invocation -> {
            locatorCapture.value = invocation.getArgument(0);
            return 1;
        });
        DefaultTransactionRecordService recordService = new DefaultTransactionRecordService(
                orderMapper,
                operationMapper,
                historyMapper,
                mock(TransactionChannelRequestMapper.class),
                mock(TransactionChannelInteractionLogMapper.class),
                flowEventMapper,
                mock(TransactionAmountChangeLogMapper.class),
                mock(TransactionMerchantNotificationMapper.class),
                mock(TransactionMerchantApiInteractionLogMapper.class),
                paymentMethodInfoMapper,
                locatorMapper,
                new TransactionShardingKeyParser(),
                logicalShardingProperties());

        PaymentRouteResultDTO execution = routeResult();
        execution.setMetadataValues(Map.of("newField", "sensitive-value"));
        execution.setRequestUrl("https://channel.invalid/?token=sensitive-value");
        recordService.recordInitialTransaction(baseCommand(), execution, channelInvokeResult(), resultDTO(),
                PaymentRiskDecisionEnum.PASS, 2);

        assertThat(orderCapture.value.getOperationId()).isEqualTo("OP260714180001");
        assertThat(orderCapture.value.getRootTransactionId()).isEqualTo("TX260714180001");
        assertThat(orderCapture.value.getChannelOrderNo()).isEqualTo("CODX260714180001");
        assertThat(orderCapture.value.getCallbackUrl()).isEqualTo("https://merchant.example.com/callback");
        assertThat(orderCapture.value.getRedirectUrl()).isEqualTo("https://merchant.example.com/result");
        assertThat(orderCapture.value.getTransactionUtcTime()).isEqualTo(LocalDateTime.of(2026, 6, 30, 16, 30));
        assertThat(orderCapture.value.getAuthorizedAmount()).isEqualByComparingTo("12.34");
        assertThat(orderCapture.value.getAvailableCaptureAmount()).isEqualByComparingTo("12.34");
        assertThat(orderCapture.value.getMerchantWebsite()).isEqualTo("https://merchant.example.com/checkout");
        assertThat(operationCapture.value.getChannelRouteSnapshotJson())
                .contains("TESTDEVMER031", "MPGS", "1001")
                .doesNotContain("metadataValues", "requestUrl", "sensitive-value");
        assertThat(execution.getMetadataValues()).containsKey("newField");
        assertThat(operationCapture.value.getChannelOrderNo()).isEqualTo("CODX260714180001");
        assertThat(operationCapture.value.getChannelTransactionId()).isEqualTo("CH260714180001");
        assertThat(operationCapture.value.getChannelResponseCode()).isEqualTo("00");
        assertThat(operationCapture.value.getAuthCode()).isEqualTo("123456");
        assertThat(operationCapture.value.getRrn()).isEqualTo("RCPT001");
        assertThat(operationCapture.value.getAcquirerReferenceNo()).isEqualTo("REF001");
        assertThat(operationCapture.value.getApprovedAmount()).isEqualByComparingTo("12.34");
        assertThat(operationCapture.value.getMerchantOperationNo()).isEqualTo("M202607140001");
        assertThat(operationCapture.value.getRequestSource()).isEqualTo("HOSTED_CHECKOUT");
        assertThat(operationCapture.value.getIngressClientIp()).isEqualTo("198.51.100.11");
        assertThat(operationCapture.value.getIngressClientIpHash()).hasSize(64).doesNotContain("198.51.100.11");
        assertThat(locatorCapture.value.getTransactionId()).isEqualTo("TX260714180001");
        assertThat(locatorCapture.value.getRootTransactionId()).isEqualTo("TX260714180001");
        assertThat(locatorCapture.value.getMerchantId()).isEqualTo("200001");
        assertThat(locatorCapture.value.getMerchantOrderNo()).isEqualTo("M202607140001");
        assertThat(locatorCapture.value.getTransactionDateTime())
                .isEqualTo(LocalDateTime.of(2026, 7, 1, 0, 30));
        assertThat(locatorCapture.value.getRootTransactionDateTime())
                .isEqualTo(LocalDateTime.of(2026, 7, 1, 0, 30));
        assertThat(paymentInfoCapture.value.getPaymentMethod()).isEqualTo("BANK_CARD");
        assertThat(paymentInfoCapture.value.getPaymentBrand()).isEqualTo("MASTERCARD");
        assertThat(paymentInfoCapture.value.getIssuerCountry()).isEqualTo("AE");
        assertThat(paymentInfoCapture.value.getCardBin()).isEqualTo("51234567");
        assertThat(paymentInfoCapture.value.getCardLast4()).isEqualTo("0008");
        assertThat(paymentInfoCapture.value.getCardNumberMasked()).doesNotContain("5123456789010008");
        assertThat(paymentInfoCapture.value.getPaymentAccountHash()).isNotBlank();
        verify(historyMapper, times(2)).insertLogical(any(TransactionStatusHistoryDO.class));
    }

    /**
     * ShardingSphere 单写模式应将首次交易全表族交给逻辑 Mapper，禁止回退到动态物理表 SQL。
     */
    @Test
    void shouldRecordInitialTransactionTableFamilyThroughLogicalMappers() {
        TransactionOrderMapper orderMapper = mock(TransactionOrderMapper.class);
        TransactionOperationMapper operationMapper = mock(TransactionOperationMapper.class);
        TransactionStatusHistoryMapper historyMapper = mock(TransactionStatusHistoryMapper.class);
        TransactionChannelRequestMapper channelRequestMapper = mock(TransactionChannelRequestMapper.class);
        TransactionChannelInteractionLogMapper interactionLogMapper = mock(TransactionChannelInteractionLogMapper.class);
        TransactionFlowEventMapper flowEventMapper = mock(TransactionFlowEventMapper.class);
        TransactionMerchantNotificationMapper notificationMapper = mock(TransactionMerchantNotificationMapper.class);
        TransactionMerchantApiInteractionLogMapper merchantApiLogMapper = mock(TransactionMerchantApiInteractionLogMapper.class);
        TransactionPaymentMethodInfoMapper paymentMethodInfoMapper = mock(TransactionPaymentMethodInfoMapper.class);
        TransactionShardingProperties properties = logicalShardingProperties();
        DefaultTransactionRecordService recordService = new DefaultTransactionRecordService(
                orderMapper,
                operationMapper,
                historyMapper,
                channelRequestMapper,
                interactionLogMapper,
                flowEventMapper,
                mock(TransactionAmountChangeLogMapper.class),
                notificationMapper,
                merchantApiLogMapper,
                paymentMethodInfoMapper,
                new TransactionShardingKeyParser(),
                properties);
        PaymentCreateCommandDTO commandDTO = baseCommand();
        commandDTO.setMerchantRequestPlainJsonMasked("{\"orderNo\":\"M202607140001\"}");
        commandDTO.setCallbackUrl("https://merchant.example/callback");

        recordService.recordInitialTransaction(
                commandDTO, routeResult(), channelInvokeResult(), resultDTO(), PaymentRiskDecisionEnum.PASS, 2);

        verify(orderMapper).insert(any(TransactionOrderDO.class));
        verify(operationMapper).insert(any(TransactionOperationDO.class));
        verify(historyMapper, times(2)).insertLogical(any(TransactionStatusHistoryDO.class));
        verify(channelRequestMapper).insertLogical(any(TransactionChannelRequestDO.class));
        verify(interactionLogMapper).insertLogical(any(TransactionChannelInteractionLogDO.class));
        verify(flowEventMapper, times(5)).insertLogical(any(TransactionFlowEventDO.class));
        verify(paymentMethodInfoMapper).insertLogical(any(TransactionPaymentMethodInfoDO.class));
        verify(merchantApiLogMapper).insertLogical(any(TransactionMerchantApiInteractionLogDO.class));
        verify(notificationMapper).insertLogical(any(TransactionMerchantNotificationDO.class));
    }

    /**
     * 锁查询必须携带精确交易分片时间，确保 FOR UPDATE 只路由到一个季度节点。
     */
    @Test
    void shouldLockOrderThroughSingleLogicalShard() {
        TransactionOrderMapper orderMapper = mock(TransactionOrderMapper.class);
        LocalDateTime transactionDateTime = LocalDateTime.of(2026, 7, 1, 0, 30);
        TransactionOrderDO orderDO = processingInitialOrder();
        when(orderMapper.selectByOperationIdForUpdate("OP202607010030000000001", transactionDateTime))
                .thenReturn(orderDO);
        TransactionShardingProperties properties = logicalShardingProperties();
        DefaultTransactionRecordService recordService = new DefaultTransactionRecordService(
                orderMapper,
                mock(TransactionOperationMapper.class),
                mock(TransactionStatusHistoryMapper.class),
                mock(TransactionChannelRequestMapper.class),
                mock(TransactionChannelInteractionLogMapper.class),
                mock(TransactionFlowEventMapper.class),
                mock(TransactionAmountChangeLogMapper.class),
                mock(TransactionMerchantNotificationMapper.class),
                mock(TransactionMerchantApiInteractionLogMapper.class),
                mock(TransactionPaymentMethodInfoMapper.class),
                new TransactionShardingKeyParser(),
                properties);

        TransactionOrderDO locked = recordService.lockOrder(
                transactionDateTime, "OP202607010030000000001");

        assertThat(locked).isSameAs(orderDO);
        verify(orderMapper).selectByOperationIdForUpdate("OP202607010030000000001", transactionDateTime);
    }

    /**
     * 回调终态推进必须在逻辑表上同时保护动作版本、主单版本和通知初始版本。
     */
    @Test
    void shouldCompleteCallbackWithLogicalOperationOrderAndNotificationCas() {
        TransactionOrderMapper orderMapper = mock(TransactionOrderMapper.class);
        TransactionOperationMapper operationMapper = mock(TransactionOperationMapper.class);
        TransactionStatusHistoryMapper historyMapper = mock(TransactionStatusHistoryMapper.class);
        TransactionFlowEventMapper flowEventMapper = mock(TransactionFlowEventMapper.class);
        TransactionMerchantNotificationMapper notificationMapper = mock(TransactionMerchantNotificationMapper.class);
        MerchantNotificationInitialDeliveryService initialDeliveryService =
                mock(MerchantNotificationInitialDeliveryService.class);
        LocalDateTime transactionDateTime = LocalDateTime.of(2026, 7, 1, 0, 30);
        TransactionMerchantNotificationDO pendingNotification = new TransactionMerchantNotificationDO();
        pendingNotification.setId(97L);
        when(operationMapper.completeStatus(any(), any(), any(), anyString(), anyString(), any(), any(),
                any(), any(), any(), any(), any(), any(), anyString())).thenReturn(1);
        when(orderMapper.markInitialSuccess(anyString(), any(), anyString(),
                any(BigDecimal.class), any(BigDecimal.class), any(), anyString()))
                .thenReturn(1);
        when(historyMapper.insertLogical(any(TransactionStatusHistoryDO.class))).thenReturn(1);
        when(flowEventMapper.insertLogical(any(TransactionFlowEventDO.class))).thenReturn(1);
        when(notificationMapper.selectPendingActivation(
                "TX202607010030000000001", transactionDateTime, 0))
                .thenReturn(pendingNotification);
        when(notificationMapper.activateByTransactionId(
                any(), anyString(), any(), any(), anyString(), anyString(), any(), any()))
                .thenReturn(1);
        ArgumentCaptor<String> callbackPayloadCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> notificationAuditPayloadCaptor = ArgumentCaptor.forClass(String.class);
        TransactionShardingProperties properties = logicalShardingProperties();
        DefaultTransactionRecordService recordService = new DefaultTransactionRecordService(
                orderMapper,
                operationMapper,
                historyMapper,
                mock(TransactionChannelRequestMapper.class),
                mock(TransactionChannelInteractionLogMapper.class),
                flowEventMapper,
                mock(TransactionAmountChangeLogMapper.class),
                notificationMapper,
                mock(TransactionMerchantApiInteractionLogMapper.class),
                mock(TransactionPaymentMethodInfoMapper.class),
                new TransactionShardingKeyParser(),
                properties);
        ReflectionTestUtils.setField(recordService, "merchantNotificationInitialDeliveryService",
                initialDeliveryService);

        TransactionOperationDO operationDO = processingInitialOperation();
        operationDO.setProcessStage(PaymentProcessStageEnum.CHANNEL_REQUESTING.getCode());
        boolean changed = recordService.completeByChannelCallback(
                operationDO,
                processingInitialOrder(),
                "CCB202607010030000000001",
                PaymentTransactionStatusEnum.SUCCESS.getCode(),
                null,
                null,
                "AUTHORIZED",
                "00",
                "Approved");

        assertThat(changed).isTrue();
        verify(operationMapper).completeStatus(
                11L,
                transactionDateTime,
                0,
                PaymentTransactionStatusEnum.SUCCESS.getCode(),
                PaymentProcessStageEnum.FINISHED.getCode(),
                null,
                null,
                "AUTHORIZED",
                "00",
                "Approved",
                null,
                null,
                null,
                "MATCHED");
        verify(orderMapper).markInitialSuccess(
                "OP202607010030000000001",
                transactionDateTime,
                "TX202607010030000000001",
                new BigDecimal("12.34"),
                new BigDecimal("12.34"),
                0,
                "MATCHED");
        verify(notificationMapper).activateByTransactionId(
                eq(97L),
                eq("TX202607010030000000001"),
                eq(transactionDateTime),
                eq(0),
                callbackPayloadCaptor.capture(),
                notificationAuditPayloadCaptor.capture(),
                any(LocalDateTime.class),
                any(LocalDateTime.class));
        verify(initialDeliveryService).schedule(
                eq(pendingNotification), eq(1), any(LocalDateTime.class));
        assertThat(callbackPayloadCaptor.getValue())
                .contains("\"transactionStatus\":\"SUCCESS\"")
                .contains("\"processStage\":\"FINISHED\"")
                .doesNotContain("\"processStage\":\"CHANNEL_REQUESTING\"");
        assertThat(notificationAuditPayloadCaptor.getValue())
                .contains("\"transactionStatus\":\"SUCCESS\"");
    }

    /**
     * 渠道 HTTP 调用完成但渠道业务返回失败时，流程事件必须按业务失败落库，避免后台时间轴显示绿色成功。
     */
    @Test
    void shouldMarkChannelFlowEventFailedWhenChannelBusinessResultFailed() {
        TransactionOrderMapper orderMapper = mock(TransactionOrderMapper.class);
        TransactionFlowEventMapper flowEventMapper = mock(TransactionFlowEventMapper.class);
        Captured<TransactionOrderDO> orderCapture = new Captured<>();
        when(orderMapper.insert(any(TransactionOrderDO.class))).thenAnswer(invocation -> {
            orderCapture.value = invocation.getArgument(0);
            return 1;
        });
        CapturedList<TransactionFlowEventDO> flowEventCapture = new CapturedList<>();
        when(flowEventMapper.insertLogical(any(TransactionFlowEventDO.class))).thenAnswer(invocation -> {
            flowEventCapture.values.add(invocation.getArgument(0));
            return 1;
        });
        DefaultTransactionRecordService recordService = new DefaultTransactionRecordService(
                orderMapper,
                mock(TransactionOperationMapper.class),
                mock(TransactionStatusHistoryMapper.class),
                mock(TransactionChannelRequestMapper.class),
                mock(TransactionChannelInteractionLogMapper.class),
                flowEventMapper,
                mock(TransactionAmountChangeLogMapper.class),
                mock(TransactionMerchantNotificationMapper.class),
                mock(TransactionMerchantApiInteractionLogMapper.class),
                mock(TransactionPaymentMethodInfoMapper.class),
                new TransactionShardingKeyParser(),
                logicalShardingProperties());
        PaymentChannelInvokeResultDTO invokeResultDTO = channelInvokeResult();
        invokeResultDTO.getChannelResponse().setRawChannelStatus("ERROR");
        invokeResultDTO.getChannelResponse().setChannelTradeStatus("FAILED");
        invokeResultDTO.getChannelResponse().setChannelResponseCode("INVALID_REQUEST");
        invokeResultDTO.getChannelResponse().setChannelResponseMessage("Unexpected parameter 'authentication.threeDs.acsEci'");
        PaymentCreateResultDTO resultDTO = resultDTO();
        resultDTO.setStatus(PaymentTransactionStatusEnum.FAILED.getCode());
        resultDTO.setFailReasonCode(PaymentFailureReasonEnum.CHANNEL_DECLINED.getCode());
        resultDTO.setFailReasonMessage("Channel request failed");

        recordService.recordInitialTransaction(baseCommand(), routeResult(), invokeResultDTO, resultDTO,
                PaymentRiskDecisionEnum.PASS, 2);

        TransactionFlowEventDO channelEvent = flowEventCapture.values.stream()
                .filter(event -> "CHANNEL_CALLED".equals(event.getEventType()))
                .findFirst()
                .orElseThrow();
        TransactionFlowEventDO statusEvent = flowEventCapture.values.stream()
                .filter(event -> "STATUS_RECORDED".equals(event.getEventType()))
                .findFirst()
                .orElseThrow();
        assertThat(channelEvent.getEventStatus()).isEqualTo(PaymentTransactionStatusEnum.FAILED.getCode());
        assertThat(channelEvent.getEventContent()).contains("渠道交易状态：FAILED");
        assertThat(channelEvent.getErrorMessage()).contains("Unexpected parameter");
        assertThat(statusEvent.getEventStatus()).isEqualTo("SUCCESS");
        assertThat(statusEvent.getCurrentStatus()).isEqualTo(PaymentTransactionStatusEnum.FAILED.getCode());
        assertThat(statusEvent.getEventName()).isEqualTo("交易失败");
        assertThat(statusEvent.getEventContent())
                .isEqualTo(OpenApiResultCode.CHANNEL_RETURNED_ERROR.getCode()
                        + "：The transaction was declined by the issuer bank. "
                        + "Check the original order, then ask the payer to contact their bank "
                        + "or use another payment method when applicable.");
        assertThat(statusEvent.getErrorCode()).isEqualTo(OpenApiResultCode.CHANNEL_RETURNED_ERROR.getCode());
        assertThat(statusEvent.getErrorCode()).isNotEqualTo(resultDTO.getFailReasonCode());
        assertThat(orderCapture.value.getMerchantVisibleMessage())
                .isEqualTo("The transaction was declined by the issuer bank. "
                        + "Check the original order, then ask the payer to contact their bank "
                        + "or use another payment method when applicable.");
    }

    @Test
    void shouldKeepChannelFlowEventProcessingWhenTimeoutOutcomeIsUncertain() {
        DefaultTransactionRecordService recordService = new DefaultTransactionRecordService(
                mock(TransactionOrderMapper.class),
                mock(TransactionOperationMapper.class),
                mock(TransactionStatusHistoryMapper.class),
                mock(TransactionChannelRequestMapper.class),
                mock(TransactionChannelInteractionLogMapper.class),
                mock(TransactionFlowEventMapper.class),
                mock(TransactionAmountChangeLogMapper.class),
                mock(TransactionMerchantNotificationMapper.class),
                mock(TransactionMerchantApiInteractionLogMapper.class),
                mock(TransactionPaymentMethodInfoMapper.class),
                new TransactionShardingKeyParser(),
                logicalShardingProperties());
        PaymentChannelInvokeResultDTO invokeResultDTO = channelInvokeResult();
        invokeResultDTO.setRequestStatus("TIMEOUT");
        invokeResultDTO.setExceptionType("ChannelTimeoutException");
        invokeResultDTO.setExceptionMessage("channel result is unknown");
        invokeResultDTO.setOutcomeUncertain(true);
        PaymentCreateResultDTO resultDTO = resultDTO();
        resultDTO.setStatus(PaymentTransactionStatusEnum.PROCESSING.getCode());

        String eventStatus = ReflectionTestUtils.invokeMethod(
                recordService, "resolveChannelFlowEventStatus", invokeResultDTO, resultDTO);

        assertThat(eventStatus).isEqualTo(PaymentTransactionStatusEnum.PROCESSING.getCode());
    }

    /**
     * 风控拒绝属于交易失败，应写入交易列表事实和流程时间轴，并保留风控记录号供后台详情关联。
     */
    @Test
    void shouldRecordRiskBlockedInitialTransactionAsFailedWithRiskTimeline() {
        TransactionOrderMapper orderMapper = mock(TransactionOrderMapper.class);
        TransactionOperationMapper operationMapper = mock(TransactionOperationMapper.class);
        TransactionStatusHistoryMapper historyMapper = mock(TransactionStatusHistoryMapper.class);
        TransactionFlowEventMapper flowEventMapper = mock(TransactionFlowEventMapper.class);
        Captured<TransactionOrderDO> orderCapture = new Captured<>();
        Captured<TransactionOperationDO> operationCapture = new Captured<>();
        CapturedList<TransactionFlowEventDO> flowEventCapture = new CapturedList<>();
        when(orderMapper.insert(any(TransactionOrderDO.class))).thenAnswer(invocation -> {
            orderCapture.value = invocation.getArgument(0);
            return 1;
        });
        when(operationMapper.insert(any(TransactionOperationDO.class))).thenAnswer(invocation -> {
            operationCapture.value = invocation.getArgument(0);
            return 1;
        });
        when(historyMapper.insertLogical(any(TransactionStatusHistoryDO.class))).thenReturn(1);
        when(flowEventMapper.insertLogical(any(TransactionFlowEventDO.class))).thenAnswer(invocation -> {
            flowEventCapture.values.add(invocation.getArgument(0));
            return 1;
        });
        DefaultTransactionRecordService recordService = new DefaultTransactionRecordService(
                orderMapper,
                operationMapper,
                historyMapper,
                mock(TransactionChannelRequestMapper.class),
                mock(TransactionChannelInteractionLogMapper.class),
                flowEventMapper,
                mock(TransactionAmountChangeLogMapper.class),
                mock(TransactionMerchantNotificationMapper.class),
                mock(TransactionMerchantApiInteractionLogMapper.class),
                mock(TransactionPaymentMethodInfoMapper.class),
                new TransactionShardingKeyParser(),
                logicalShardingProperties());
        PaymentCreateCommandDTO commandDTO = baseCommand();
        commandDTO.setRiskRecordNo("RK202607280001");
        commandDTO.setRiskCode("AML_HIT");
        commandDTO.setRiskMessage("aml rule is hit");
        PaymentCreateResultDTO resultDTO = resultDTO();
        resultDTO.setStatus(PaymentTransactionStatusEnum.FAILED.getCode());
        resultDTO.setFailReasonCode(PaymentFailureReasonEnum.RISK_REJECTED.getCode());
        resultDTO.setFailReasonMessage(PaymentRiskDecisionSupport.MERCHANT_RISK_BLOCKED_MESSAGE);
        resultDTO.setMerchantResponseCode(OpenApiResultCode.PLATFORM_RISK_REJECTED.getCode());
        resultDTO.setMerchantResponseMessage(PaymentRiskDecisionSupport.MERCHANT_RISK_BLOCKED_MESSAGE);

        recordService.recordInitialTransaction(commandDTO, null, null, resultDTO, PaymentRiskDecisionEnum.REJECT, 2);

        TransactionFlowEventDO riskEvent = flowEventCapture.values.stream()
                .filter(event -> "RISK_CHECKED".equals(event.getEventType()))
                .findFirst()
                .orElseThrow();
        TransactionFlowEventDO statusEvent = flowEventCapture.values.stream()
                .filter(event -> "STATUS_RECORDED".equals(event.getEventType()))
                .findFirst()
                .orElseThrow();
        assertThat(orderCapture.value.getTransactionStatus()).isEqualTo(PaymentTransactionStatusEnum.FAILED.getCode());
        assertThat(orderCapture.value.getFailReasonMessage()).isEqualTo(PaymentRiskDecisionSupport.MERCHANT_RISK_BLOCKED_MESSAGE);
        assertThat(orderCapture.value.getMerchantVisibleMessage())
                .isEqualTo(OpenApiResultCode.PLATFORM_RISK_REJECTED.getMessage());
        assertThat(orderCapture.value.getInternalRiskRecordNo()).isEqualTo("RK202607280001");
        assertThat(operationCapture.value.getFailReasonMessage()).isEqualTo(PaymentRiskDecisionSupport.MERCHANT_RISK_BLOCKED_MESSAGE);
        assertThat(riskEvent.getEventStatus()).isEqualTo(PaymentTransactionStatusEnum.FAILED.getCode());
        assertThat(riskEvent.getEventContent()).contains("REJECT").contains("RK202607280001").contains("AML_HIT");
        assertThat(riskEvent.getErrorCode()).isEqualTo(PaymentFailureReasonEnum.RISK_REJECTED.getCode());
        assertThat(statusEvent.getEventName()).isEqualTo("交易失败");
        assertThat(statusEvent.getEventContent())
                .isEqualTo(OpenApiResultCode.PLATFORM_RISK_REJECTED.getCode()
                        + "：" + OpenApiResultCode.PLATFORM_RISK_REJECTED.getMessage());
        assertThat(statusEvent.getErrorCode()).isEqualTo(OpenApiResultCode.PLATFORM_RISK_REJECTED.getCode());
        assertThat(statusEvent.getErrorMessage()).isEqualTo(OpenApiResultCode.PLATFORM_RISK_REJECTED.getMessage());
        assertThat(statusEvent.getErrorCode()).isNotEqualTo(PaymentFailureReasonEnum.RISK_REJECTED.getCode());
        assertThat(flowEventCapture.values)
                .noneMatch(event -> "ROUTE_SELECTED".equals(event.getEventType()))
                .noneMatch(event -> "CHANNEL_CALLED".equals(event.getEventType()));
        verify(historyMapper, times(2)).insertLogical(any(TransactionStatusHistoryDO.class));
    }

    /**
     * 后续交易动作应按本次动作时间写入动作和日志分表，原生命周期主单仍按根交易时间 CAS 更新。
     */
    @Test
    void shouldRecordFollowUpOperationByCurrentTransactionTimeAndUpdateSourceOrderByRootTime() {
        TransactionOrderMapper orderMapper = mock(TransactionOrderMapper.class);
        TransactionOperationMapper operationMapper = mock(TransactionOperationMapper.class);
        TransactionStatusHistoryMapper historyMapper = mock(TransactionStatusHistoryMapper.class);
        TransactionChannelRequestMapper channelRequestMapper = mock(TransactionChannelRequestMapper.class);
        TransactionChannelInteractionLogMapper interactionLogMapper = mock(TransactionChannelInteractionLogMapper.class);
        TransactionFlowEventMapper flowEventMapper = mock(TransactionFlowEventMapper.class);
        TransactionAmountChangeLogMapper amountChangeLogMapper = mock(TransactionAmountChangeLogMapper.class);
        TransactionMerchantNotificationMapper notificationMapper = mock(TransactionMerchantNotificationMapper.class);
        TransactionPaymentMethodInfoMapper paymentMethodInfoMapper = mock(TransactionPaymentMethodInfoMapper.class);
        Captured<TransactionOperationDO> operationCapture = new Captured<>();
        Captured<TransactionStatusHistoryDO> historyCapture = new Captured<>();
        when(operationMapper.countByOperationId(anyString(), any(LocalDateTime.class), any(LocalDateTime.class))).thenReturn(1);
        when(operationMapper.insert(any(TransactionOperationDO.class))).thenAnswer(invocation -> {
            operationCapture.value = invocation.getArgument(0);
            return 1;
        });
        when(historyMapper.insertLogical(any(TransactionStatusHistoryDO.class))).thenAnswer(invocation -> {
            historyCapture.value = invocation.getArgument(0);
            return 1;
        });
        when(orderMapper.increaseCapturedAmount(anyString(), any(LocalDateTime.class), anyString(),
                any(BigDecimal.class), any(BigDecimal.class), any()))
                .thenReturn(1);
        DefaultTransactionRecordService recordService = new DefaultTransactionRecordService(
                orderMapper,
                operationMapper,
                historyMapper,
                channelRequestMapper,
                interactionLogMapper,
                flowEventMapper,
                amountChangeLogMapper,
                notificationMapper,
                mock(TransactionMerchantApiInteractionLogMapper.class),
                paymentMethodInfoMapper,
                new TransactionShardingKeyParser(),
                logicalShardingProperties());
        MerchantTransactionSnapshotService snapshotService = mock(MerchantTransactionSnapshotService.class);
        ReflectionTestUtils.setField(recordService, "merchantTransactionSnapshotService", snapshotService);

        TransactionFollowUpRecordDTO recordDTO = followUpRecord();
        recordService.recordFollowUpTransaction(recordDTO);

        assertThat(operationCapture.value.getTransactionId()).isEqualTo("TX202610011000000000001");
        assertThat(operationCapture.value.getTransactionDateTime()).isEqualTo(LocalDateTime.of(2026, 10, 1, 10, 0));
        assertThat(operationCapture.value.getSourceOperationId()).isEqualTo("OP202607010030000000001");
        assertThat(operationCapture.value.getMerchantOperationNo()).isEqualTo("CAPTURE202610010001");
        verify(orderMapper).increaseCapturedAmount(
                "OP202607010030000000001",
                LocalDateTime.of(2026, 7, 1, 0, 30),
                "TX202610011000000000001",
                new BigDecimal("5.00"),
                new BigDecimal("5.00"),
                0);
        verify(snapshotService).recordActionSnapshot(
                eq(recordDTO.getCommandDTO()), eq(recordDTO.getResultDTO()), any(LocalDateTime.class));
    }

    /**
     * 后续交易不适用内风控，流程事件必须记录 SKIP，不能伪造 PASS 或继承外部误传决策。
     */
    @Test
    void shouldRecordSkipRiskDecisionForFollowUpFlowEvent() {
        TransactionOrderMapper orderMapper = mock(TransactionOrderMapper.class);
        TransactionOperationMapper operationMapper = mock(TransactionOperationMapper.class);
        TransactionStatusHistoryMapper historyMapper = mock(TransactionStatusHistoryMapper.class);
        TransactionFlowEventMapper flowEventMapper = mock(TransactionFlowEventMapper.class);
        CapturedList<TransactionFlowEventDO> flowEventCapture = new CapturedList<>();
        when(operationMapper.countByOperationId(anyString(), any(LocalDateTime.class), any(LocalDateTime.class))).thenReturn(1);
        when(operationMapper.insert(any(TransactionOperationDO.class))).thenReturn(1);
        when(orderMapper.increaseCapturedAmount(anyString(), any(LocalDateTime.class), anyString(),
                any(BigDecimal.class), any(BigDecimal.class), any()))
                .thenReturn(1);
        when(historyMapper.insertLogical(any(TransactionStatusHistoryDO.class))).thenReturn(1);
        when(flowEventMapper.insertLogical(any(TransactionFlowEventDO.class))).thenAnswer(invocation -> {
            flowEventCapture.values.add(invocation.getArgument(0));
            return 1;
        });
        DefaultTransactionRecordService recordService = new DefaultTransactionRecordService(
                orderMapper,
                operationMapper,
                historyMapper,
                mock(TransactionChannelRequestMapper.class),
                mock(TransactionChannelInteractionLogMapper.class),
                flowEventMapper,
                mock(TransactionAmountChangeLogMapper.class),
                mock(TransactionMerchantNotificationMapper.class),
                mock(TransactionMerchantApiInteractionLogMapper.class),
                mock(TransactionPaymentMethodInfoMapper.class),
                new TransactionShardingKeyParser(),
                logicalShardingProperties());
        TransactionFollowUpRecordDTO recordDTO = followUpRecord();
        recordDTO.setRiskDecisionEnum(PaymentRiskDecisionEnum.REVIEW);

        recordService.recordFollowUpTransaction(recordDTO);

        TransactionFlowEventDO riskEvent = flowEventCapture.values.stream()
                .filter(event -> "RISK_CHECKED".equals(event.getEventType()))
                .findFirst()
                .orElseThrow();
        assertThat(riskEvent.getEventStatus()).isEqualTo(PaymentTransactionStatusEnum.SUCCESS.getCode());
        assertThat(riskEvent.getEventContent()).contains("SKIP").contains("不适用");
        assertThat(flowEventCapture.values)
                .anyMatch(event -> "ROUTE_SELECTED".equals(event.getEventType()))
                .anyMatch(event -> "CHANNEL_CALLED".equals(event.getEventType()));
    }

    /**
     * 商户后台发起退款时不接触原始回调地址，Payment 必须按源交易精确分片时间继承通知配置。
     */
    @Test
    void shouldInheritSourceTransactionCallbackWhenRecordingRefund() {
        TransactionOrderMapper orderMapper = mock(TransactionOrderMapper.class);
        TransactionOperationMapper operationMapper = mock(TransactionOperationMapper.class);
        TransactionStatusHistoryMapper historyMapper = mock(TransactionStatusHistoryMapper.class);
        TransactionMerchantNotificationMapper notificationMapper = mock(TransactionMerchantNotificationMapper.class);
        Captured<TransactionMerchantNotificationDO> notificationCapture = new Captured<>();
        LocalDateTime sourceTransactionDateTime = LocalDateTime.of(2026, 7, 1, 0, 30);
        TransactionMerchantNotificationDO sourceNotification = new TransactionMerchantNotificationDO();
        sourceNotification.setCallbackUrl("https://merchant.example/refund-callback?source=qa");
        when(operationMapper.countByOperationId(anyString(), any(LocalDateTime.class), any(LocalDateTime.class)))
                .thenReturn(1);
        when(operationMapper.insert(any(TransactionOperationDO.class))).thenReturn(1);
        when(historyMapper.insertLogical(any(TransactionStatusHistoryDO.class))).thenReturn(1);
        when(orderMapper.increaseRefundedAmount(anyString(), any(LocalDateTime.class), anyString(),
                any(BigDecimal.class), any(BigDecimal.class), any())).thenReturn(1);
        when(notificationMapper.selectLatestConfigByTransactionId(
                "200001", "TX202607010030000000001", sourceTransactionDateTime))
                .thenReturn(sourceNotification);
        when(notificationMapper.insertLogical(any(TransactionMerchantNotificationDO.class))).thenAnswer(invocation -> {
            notificationCapture.value = invocation.getArgument(0);
            return 1;
        });
        DefaultTransactionRecordService recordService = new DefaultTransactionRecordService(
                orderMapper,
                operationMapper,
                historyMapper,
                mock(TransactionChannelRequestMapper.class),
                mock(TransactionChannelInteractionLogMapper.class),
                mock(TransactionFlowEventMapper.class),
                mock(TransactionAmountChangeLogMapper.class),
                notificationMapper,
                mock(TransactionMerchantApiInteractionLogMapper.class),
                mock(TransactionPaymentMethodInfoMapper.class),
                new TransactionShardingKeyParser(),
                logicalShardingProperties());
        TransactionFollowUpRecordDTO recordDTO = followUpRecord();
        recordDTO.getSourceOrderDO().setCapturedAmount(new BigDecimal("12.34"));
        recordDTO.getSourceOrderDO().setAvailableRefundAmount(new BigDecimal("12.34"));
        recordDTO.getCommandDTO().setTransactionType(PaymentTransactionTypeEnum.REFUND.getCode());
        recordDTO.getCommandDTO().getTransactionInfo().setSourceTransactionDateTime(sourceTransactionDateTime);
        recordDTO.getResultDTO().setTransactionType(PaymentTransactionTypeEnum.REFUND.getCode());

        recordService.recordFollowUpTransaction(recordDTO);

        assertThat(notificationCapture.value).isNotNull();
        assertPlaintextCallbackTask(
                notificationCapture.value, "https://merchant.example/refund-callback?source=qa");
        assertThat(notificationCapture.value.getTargetUrlMasked())
                .isEqualTo("https://merchant.example/refund-callback?***");
        verify(notificationMapper).selectLatestConfigByTransactionId(
                "200001", "TX202607010030000000001", sourceTransactionDateTime);
    }

    /**
     * 源通知地址为空时不得回滚已经落库的退款动作，也不得创建缺少有效地址的通知任务。
     */
    @Test
    void shouldKeepRefundFactsWhenSourceNotificationCallbackIsEmpty() {
        TransactionOrderMapper orderMapper = mock(TransactionOrderMapper.class);
        TransactionOperationMapper operationMapper = mock(TransactionOperationMapper.class);
        TransactionStatusHistoryMapper historyMapper = mock(TransactionStatusHistoryMapper.class);
        TransactionMerchantNotificationMapper notificationMapper = mock(TransactionMerchantNotificationMapper.class);
        LocalDateTime sourceTransactionDateTime = LocalDateTime.of(2026, 7, 1, 0, 30);
        TransactionMerchantNotificationDO sourceNotification = new TransactionMerchantNotificationDO();
        when(operationMapper.countByOperationId(anyString(), any(LocalDateTime.class), any(LocalDateTime.class)))
                .thenReturn(1);
        when(operationMapper.insert(any(TransactionOperationDO.class))).thenReturn(1);
        when(historyMapper.insertLogical(any(TransactionStatusHistoryDO.class))).thenReturn(1);
        when(orderMapper.increaseRefundedAmount(anyString(), any(LocalDateTime.class), anyString(),
                any(BigDecimal.class), any(BigDecimal.class), any())).thenReturn(1);
        when(notificationMapper.selectLatestConfigByTransactionId(
                "200001", "TX202607010030000000001", sourceTransactionDateTime))
                .thenReturn(sourceNotification);
        DefaultTransactionRecordService recordService = new DefaultTransactionRecordService(
                orderMapper,
                operationMapper,
                historyMapper,
                mock(TransactionChannelRequestMapper.class),
                mock(TransactionChannelInteractionLogMapper.class),
                mock(TransactionFlowEventMapper.class),
                mock(TransactionAmountChangeLogMapper.class),
                notificationMapper,
                mock(TransactionMerchantApiInteractionLogMapper.class),
                mock(TransactionPaymentMethodInfoMapper.class),
                new TransactionShardingKeyParser(),
                logicalShardingProperties());
        TransactionFollowUpRecordDTO recordDTO = followUpRecord();
        recordDTO.getSourceOrderDO().setCapturedAmount(new BigDecimal("12.34"));
        recordDTO.getSourceOrderDO().setAvailableRefundAmount(new BigDecimal("12.34"));
        recordDTO.getCommandDTO().setTransactionType(PaymentTransactionTypeEnum.REFUND.getCode());
        recordDTO.getCommandDTO().getTransactionInfo().setSourceTransactionDateTime(sourceTransactionDateTime);
        recordDTO.getResultDTO().setTransactionType(PaymentTransactionTypeEnum.REFUND.getCode());

        recordService.recordFollowUpTransaction(recordDTO);

        verify(operationMapper).insert(any(TransactionOperationDO.class));
        verify(notificationMapper, never()).insertLogical(any(TransactionMerchantNotificationDO.class));
    }

    /**
     * 授权撤销成功后，主单可请款金额必须被清零，避免页面和后续请款校验继续显示可用额度。
     */
    @Test
    void shouldClearAvailableCaptureAmountWhenVoidSucceeds() {
        TransactionOrderMapper orderMapper = mock(TransactionOrderMapper.class);
        TransactionOperationMapper operationMapper = mock(TransactionOperationMapper.class);
        TransactionStatusHistoryMapper historyMapper = mock(TransactionStatusHistoryMapper.class);
        when(operationMapper.countByOperationId(anyString(), any(LocalDateTime.class), any(LocalDateTime.class))).thenReturn(1);
        when(operationMapper.insert(any(TransactionOperationDO.class))).thenReturn(1);
        when(orderMapper.markVoidSuccess(anyString(), any(LocalDateTime.class), anyString(),
                any(BigDecimal.class), any(BigDecimal.class), any()))
                .thenReturn(1);
        DefaultTransactionRecordService recordService = new DefaultTransactionRecordService(
                orderMapper,
                operationMapper,
                historyMapper,
                mock(TransactionChannelRequestMapper.class),
                mock(TransactionChannelInteractionLogMapper.class),
                mock(TransactionFlowEventMapper.class),
                mock(TransactionAmountChangeLogMapper.class),
                mock(TransactionMerchantNotificationMapper.class),
                mock(TransactionMerchantApiInteractionLogMapper.class),
                mock(TransactionPaymentMethodInfoMapper.class),
                new TransactionShardingKeyParser(),
                logicalShardingProperties());

        TransactionFollowUpRecordDTO recordDTO = followUpRecord();
        recordDTO.getCommandDTO().setTransactionType(PaymentTransactionTypeEnum.VOID.getCode());
        recordDTO.getCommandDTO().setAmount(null);
        recordDTO.getResultDTO().setTransactionType(PaymentTransactionTypeEnum.VOID.getCode());
        recordDTO.getResultDTO().setTransactionId("TX202610011000000000002");
        recordDTO.getResultDTO().setAmount(1234L);

        recordService.recordFollowUpTransaction(recordDTO);

        verify(orderMapper).markVoidSuccess(
                "OP202607010030000000001",
                LocalDateTime.of(2026, 7, 1, 0, 30),
                "TX202610011000000000002",
                new BigDecimal("12.34"),
                new BigDecimal("12.34"),
                0);
    }

    /**
     * 增量授权成功后应累计原授权生命周期主单金额，同时保留本次增量金额变动日志。
     */
    @Test
    void shouldIncreaseAuthorizationLifecycleAmountWhenIncrementalAuthorizationSucceeds() {
        TransactionOrderMapper orderMapper = mock(TransactionOrderMapper.class);
        TransactionOperationMapper operationMapper = mock(TransactionOperationMapper.class);
        TransactionStatusHistoryMapper historyMapper = mock(TransactionStatusHistoryMapper.class);
        TransactionAmountChangeLogMapper amountChangeLogMapper = mock(TransactionAmountChangeLogMapper.class);
        Captured<TransactionAmountChangeLogDO> amountChangeCapture = new Captured<>();
        when(operationMapper.countByOperationId(anyString(), any(LocalDateTime.class), any(LocalDateTime.class))).thenReturn(1);
        when(operationMapper.insert(any(TransactionOperationDO.class))).thenReturn(1);
        when(orderMapper.increaseAuthorizedAmount(anyString(), any(LocalDateTime.class), anyString(),
                any(BigDecimal.class), any(BigDecimal.class), any()))
                .thenReturn(1);
        when(amountChangeLogMapper.insertLogical(any(TransactionAmountChangeLogDO.class))).thenAnswer(invocation -> {
            amountChangeCapture.value = invocation.getArgument(0);
            return 1;
        });
        DefaultTransactionRecordService recordService = new DefaultTransactionRecordService(
                orderMapper,
                operationMapper,
                historyMapper,
                mock(TransactionChannelRequestMapper.class),
                mock(TransactionChannelInteractionLogMapper.class),
                mock(TransactionFlowEventMapper.class),
                amountChangeLogMapper,
                mock(TransactionMerchantNotificationMapper.class),
                mock(TransactionMerchantApiInteractionLogMapper.class),
                mock(TransactionPaymentMethodInfoMapper.class),
                new TransactionShardingKeyParser(),
                logicalShardingProperties());
        TransactionFollowUpRecordDTO recordDTO = followUpRecord();
        recordDTO.getCommandDTO().setTransactionType(PaymentTransactionTypeEnum.INCREMENTAL_AUTHORIZATION.getCode());
        recordDTO.getCommandDTO().setAmount(new BigDecimal("20.00"));
        recordDTO.getCommandDTO().setLabelAmount(new BigDecimal("20.00"));
        recordDTO.getCommandDTO().setTransactionAmount(new BigDecimal("20.00"));
        recordDTO.getResultDTO().setTransactionType(PaymentTransactionTypeEnum.INCREMENTAL_AUTHORIZATION.getCode());
        recordDTO.getResultDTO().setTransactionId("TX202610011000000000003");
        recordDTO.getResultDTO().setAmount(2000L);

        recordService.recordFollowUpTransaction(recordDTO);

        verify(orderMapper).increaseAuthorizedAmount(
                "OP202607010030000000001",
                LocalDateTime.of(2026, 7, 1, 0, 30),
                "TX202610011000000000003",
                new BigDecimal("20.00"),
                new BigDecimal("20.00"),
                0);
        assertThat(amountChangeCapture.value.getChangeAmount()).isEqualByComparingTo("20.00");
        assertThat(amountChangeCapture.value.getAuthorizedBefore()).isEqualByComparingTo("12.34");
        assertThat(amountChangeCapture.value.getAuthorizedAfter()).isEqualByComparingTo("32.34");
        assertThat(amountChangeCapture.value.getAvailableCaptureBefore()).isEqualByComparingTo("12.34");
        assertThat(amountChangeCapture.value.getAvailableCaptureAfter()).isEqualByComparingTo("32.34");
    }

    /**
     * Incremental Authorization 回调和主动查询并发确认成功时，只允许 CAS 成功的一方增加授权金额。
     */
    @Test
    void shouldIncreaseIncrementalAuthorizationAmountOnlyOnceWhenCallbackAndQueryRace() {
        TransactionOrderMapper orderMapper = mock(TransactionOrderMapper.class);
        TransactionOperationMapper operationMapper = mock(TransactionOperationMapper.class);
        TransactionStatusHistoryMapper historyMapper = mock(TransactionStatusHistoryMapper.class);
        TransactionAmountChangeLogMapper amountChangeLogMapper = mock(TransactionAmountChangeLogMapper.class);
        TransactionFlowEventMapper flowEventMapper = mock(TransactionFlowEventMapper.class);
        when(operationMapper.completeStatus(any(), any(LocalDateTime.class), any(), anyString(), anyString(), any(), any(), any(), any(), any(), any(), any(), any(), anyString()))
                .thenReturn(1)
                .thenReturn(0);
        when(orderMapper.increaseAuthorizedAmount(anyString(), any(LocalDateTime.class), anyString(),
                any(BigDecimal.class), any(BigDecimal.class), any()))
                .thenReturn(1);
        when(historyMapper.insertLogical(any(TransactionStatusHistoryDO.class))).thenReturn(1);
        when(amountChangeLogMapper.insertLogical(any(TransactionAmountChangeLogDO.class))).thenReturn(1);
        when(flowEventMapper.insertLogical(any(TransactionFlowEventDO.class))).thenReturn(1);
        DefaultTransactionRecordService recordService = new DefaultTransactionRecordService(
                orderMapper,
                operationMapper,
                historyMapper,
                mock(TransactionChannelRequestMapper.class),
                mock(TransactionChannelInteractionLogMapper.class),
                flowEventMapper,
                amountChangeLogMapper,
                mock(TransactionMerchantNotificationMapper.class),
                mock(TransactionMerchantApiInteractionLogMapper.class),
                mock(TransactionPaymentMethodInfoMapper.class),
                new TransactionShardingKeyParser(),
                logicalShardingProperties());
        TransactionOperationDO operationDO = processingInitialOperation();
        operationDO.setTransactionId("TX202610011000000000003");
        operationDO.setSourceTransactionId("TX202607010030000000001");
        operationDO.setTransactionType(PaymentTransactionTypeEnum.INCREMENTAL_AUTHORIZATION.getCode());
        operationDO.setLabelAmount(new BigDecimal("20.00"));
        operationDO.setTransactionAmount(new BigDecimal("20.00"));
        operationDO.setTransactionStatus(PaymentTransactionStatusEnum.PROCESSING.getCode());
        operationDO.setTransactionDateTime(LocalDateTime.of(2026, 10, 1, 10, 0));
        TransactionOrderDO orderDO = processingInitialOrder();
        orderDO.setTransactionStatus(PaymentTransactionStatusEnum.SUCCESS.getCode());
        orderDO.setAuthorizedAmount(new BigDecimal("12.34"));
        orderDO.setAvailableCaptureAmount(new BigDecimal("12.34"));

        boolean callbackChanged = recordService.completeByChannelCallback(
                operationDO,
                orderDO,
                "CCB202610011000000000003",
                PaymentTransactionStatusEnum.SUCCESS.getCode(),
                null,
                null,
                "AUTHORIZED",
                "00",
                "Approved");
        boolean queryChanged = recordService.completeByChannelCallback(
                operationDO,
                orderDO,
                "CR202610011000000000003",
                PaymentTransactionStatusEnum.SUCCESS.getCode(),
                null,
                null,
                "AUTHORIZED",
                "00",
                "Approved by query");

        assertThat(callbackChanged).isTrue();
        assertThat(queryChanged).isFalse();
        verify(operationMapper, times(2)).completeStatus(
                any(), any(LocalDateTime.class), any(), anyString(), anyString(), any(), any(), any(), any(), any(), any(), any(), any(), anyString());
        verify(orderMapper, times(1)).increaseAuthorizedAmount(
                "OP202607010030000000001",
                LocalDateTime.of(2026, 7, 1, 0, 30),
                "TX202610011000000000003",
                new BigDecimal("20.00"),
                new BigDecimal("20.00"),
                0);
        verify(amountChangeLogMapper, times(1)).insertLogical(any(TransactionAmountChangeLogDO.class));
    }

    /**
     * 首次授权同步处理中时，渠道回调成功应按动作时间推进动作单，并初始化主单授权金额和可请款金额。
     */
    @Test
    void shouldCompleteInitialAuthorizationByChannelCallbackAndInitializeOrderAmounts() {
        TransactionOrderMapper orderMapper = mock(TransactionOrderMapper.class);
        TransactionOperationMapper operationMapper = mock(TransactionOperationMapper.class);
        TransactionStatusHistoryMapper historyMapper = mock(TransactionStatusHistoryMapper.class);
        TransactionFlowEventMapper flowEventMapper = mock(TransactionFlowEventMapper.class);
        TransactionMerchantNotificationMapper notificationMapper = mock(TransactionMerchantNotificationMapper.class);
        ArgumentCaptor<TransactionFlowEventDO> flowEventCaptor = ArgumentCaptor.forClass(TransactionFlowEventDO.class);
        when(operationMapper.completeStatus(any(), any(LocalDateTime.class), any(), anyString(), anyString(), any(), any(), any(), any(), any(), any(), any(), any(), anyString()))
                .thenReturn(1);
        when(orderMapper.markInitialSuccess(anyString(), any(LocalDateTime.class), anyString(),
                any(BigDecimal.class), any(BigDecimal.class), any(), anyString()))
                .thenReturn(1);
        DefaultTransactionRecordService recordService = new DefaultTransactionRecordService(
                orderMapper,
                operationMapper,
                historyMapper,
                mock(TransactionChannelRequestMapper.class),
                mock(TransactionChannelInteractionLogMapper.class),
                flowEventMapper,
                mock(TransactionAmountChangeLogMapper.class),
                notificationMapper,
                mock(TransactionMerchantApiInteractionLogMapper.class),
                mock(TransactionPaymentMethodInfoMapper.class),
                new TransactionShardingKeyParser(),
                logicalShardingProperties());

        boolean changed = recordService.completeByChannelCallback(
                processingInitialOperation(),
                processingInitialOrder(),
                "CCB202607010030000000001",
                PaymentTransactionStatusEnum.SUCCESS.getCode(),
                null,
                null,
                "AUTHORIZED",
                "00",
                "Approved");

        assertThat(changed).isTrue();
        verify(operationMapper).completeStatus(
                11L,
                LocalDateTime.of(2026, 7, 1, 0, 30),
                0,
                PaymentTransactionStatusEnum.SUCCESS.getCode(),
                PaymentProcessStageEnum.FINISHED.getCode(),
                null,
                null,
                "AUTHORIZED",
                "00",
                "Approved",
                null,
                null,
                null,
                "MATCHED");
        verify(orderMapper).markInitialSuccess(
                "OP202607010030000000001",
                LocalDateTime.of(2026, 7, 1, 0, 30),
                "TX202607010030000000001",
                new BigDecimal("12.34"),
                new BigDecimal("12.34"),
                0,
                "MATCHED");
        verify(historyMapper, times(2)).insertLogical(any(TransactionStatusHistoryDO.class));
        verify(flowEventMapper).insertLogical(flowEventCaptor.capture());
        assertThat(flowEventCaptor.getValue().getEventType()).isEqualTo("CHANNEL_CALLBACK_PROCESSED");
        assertThat(flowEventCaptor.getValue().getEventStage()).isEqualTo("CHANNEL");
        verify(notificationMapper).activateByTransactionId(
                isNull(), anyString(), any(LocalDateTime.class), any(), anyString(), anyString(),
                any(LocalDateTime.class), any(LocalDateTime.class));
    }

    /**
     * 后续退款失败只终结退款动作，不覆盖原支付主单，但仍必须激活该退款动作的商户通知。
     */
    @Test
    void shouldNotifyFailedFollowUpCallbackWithoutOverwritingSourceOrder() {
        TransactionOrderMapper orderMapper = mock(TransactionOrderMapper.class);
        TransactionOperationMapper operationMapper = mock(TransactionOperationMapper.class);
        TransactionStatusHistoryMapper historyMapper = mock(TransactionStatusHistoryMapper.class);
        TransactionFlowEventMapper flowEventMapper = mock(TransactionFlowEventMapper.class);
        TransactionMerchantNotificationMapper notificationMapper = mock(TransactionMerchantNotificationMapper.class);
        ArgumentCaptor<TransactionStatusHistoryDO> historyCaptor = ArgumentCaptor.forClass(TransactionStatusHistoryDO.class);
        ArgumentCaptor<TransactionFlowEventDO> flowEventCaptor = ArgumentCaptor.forClass(TransactionFlowEventDO.class);
        when(operationMapper.completeStatus(any(), any(LocalDateTime.class), any(), anyString(), anyString(),
                any(), any(), any(), any(), any(), any(), any(), any(), anyString())).thenReturn(1);
        when(historyMapper.insertLogical(any(TransactionStatusHistoryDO.class))).thenReturn(1);
        when(flowEventMapper.insertLogical(any(TransactionFlowEventDO.class))).thenReturn(1);
        when(notificationMapper.activateByTransactionId(
                any(), anyString(), any(LocalDateTime.class), any(), anyString(), anyString(), any(), any()))
                .thenReturn(1);
        DefaultTransactionRecordService recordService = new DefaultTransactionRecordService(
                orderMapper,
                operationMapper,
                historyMapper,
                mock(TransactionChannelRequestMapper.class),
                mock(TransactionChannelInteractionLogMapper.class),
                flowEventMapper,
                mock(TransactionAmountChangeLogMapper.class),
                notificationMapper,
                mock(TransactionMerchantApiInteractionLogMapper.class),
                mock(TransactionPaymentMethodInfoMapper.class),
                new TransactionShardingKeyParser(),
                logicalShardingProperties());
        TransactionOperationDO refund = processingInitialOperation();
        refund.setTransactionId("RF202610250001");
        refund.setSourceTransactionId("TX202607010030000000001");
        refund.setTransactionType(PaymentTransactionTypeEnum.REFUND.getCode());
        TransactionOrderDO sourceOrder = processingInitialOrder();
        sourceOrder.setTransactionStatus(PaymentTransactionStatusEnum.SUCCESS.getCode());

        boolean changed = recordService.completeByChannelCallback(
                refund,
                sourceOrder,
                "CCB202610250001",
                PaymentTransactionStatusEnum.FAILED.getCode(),
                PaymentFailureReasonEnum.CHANNEL_REQUEST_FAILED.getCode(),
                "Declined",
                "FAILED",
                "05",
                "Declined");

        assertThat(changed).isTrue();
        verify(orderMapper, never()).completeStatus(anyString(), any(LocalDateTime.class), anyString(),
                any(), anyString(), anyString(), any(), any(), any(), any(), anyString());
        verify(notificationMapper).activateByTransactionId(
                isNull(),
                eq("RF202610250001"),
                eq(refund.getTransactionDateTime()),
                eq(0),
                anyString(),
                anyString(),
                any(LocalDateTime.class),
                any(LocalDateTime.class));
        verify(historyMapper, times(2)).insertLogical(historyCaptor.capture());
        TransactionStatusHistoryDO orderHistory = historyCaptor.getAllValues().stream()
                .filter(history -> "ORDER".equals(history.getStatusObject()))
                .findFirst()
                .orElseThrow();
        assertThat(orderHistory.getTransitionResult()).isEqualTo("IGNORED");
        assertThat(orderHistory.getFailReason()).isEqualTo(
                "lifecycle order change is not required for this operation result");
        verify(flowEventMapper).insertLogical(flowEventCaptor.capture());
        assertThat(flowEventCaptor.getValue().getEventStatus()).isEqualTo("SUCCESS");
    }

    /**
     * 首次交易动作已 CAS 成功但主单 CAS 失败时必须抛错，使外层事务回滚动作终态。
     */
    @Test
    void shouldFailClosedWhenInitialCallbackCannotUpdateLifecycleOrder() {
        TransactionOrderMapper orderMapper = mock(TransactionOrderMapper.class);
        TransactionOperationMapper operationMapper = mock(TransactionOperationMapper.class);
        when(operationMapper.completeStatus(any(), any(LocalDateTime.class), any(), anyString(), anyString(),
                any(), any(), any(), any(), any(), any(), any(), any(), anyString())).thenReturn(1);
        when(orderMapper.markInitialSuccess(anyString(), any(LocalDateTime.class), anyString(),
                any(BigDecimal.class), any(BigDecimal.class), any(), anyString())).thenReturn(0);
        TransactionMerchantNotificationMapper notificationMapper = mock(TransactionMerchantNotificationMapper.class);
        DefaultTransactionRecordService recordService = new DefaultTransactionRecordService(
                orderMapper,
                operationMapper,
                mock(TransactionStatusHistoryMapper.class),
                mock(TransactionChannelRequestMapper.class),
                mock(TransactionChannelInteractionLogMapper.class),
                mock(TransactionFlowEventMapper.class),
                mock(TransactionAmountChangeLogMapper.class),
                notificationMapper,
                mock(TransactionMerchantApiInteractionLogMapper.class),
                mock(TransactionPaymentMethodInfoMapper.class),
                new TransactionShardingKeyParser(),
                logicalShardingProperties());

        assertThatThrownBy(() -> recordService.completeByChannelCallback(
                processingInitialOperation(),
                processingInitialOrder(),
                "CCB202610250002",
                PaymentTransactionStatusEnum.SUCCESS.getCode(),
                null,
                null,
                "AUTHORIZED",
                "00",
                "Approved"))
                .hasMessageContaining("order state has changed");
        verify(notificationMapper, never()).activateByTransactionId(
                any(), anyString(), any(LocalDateTime.class), any(), anyString(), anyString(), any(), any());
    }

    /**
     * S3-02：首次交易同步结果明确成功时，应在结果事务内先更新渠道请求，再通过动作单和主单 CAS 推进成功终态。
     */
    @Test
    void shouldCompleteInitialChannelResultWithCasWhenChannelApproved() {
        TransactionOrderMapper orderMapper = mock(TransactionOrderMapper.class);
        TransactionOperationMapper operationMapper = mock(TransactionOperationMapper.class);
        TransactionStatusHistoryMapper historyMapper = mock(TransactionStatusHistoryMapper.class);
        TransactionChannelRequestMapper channelRequestMapper = mock(TransactionChannelRequestMapper.class);
        TransactionChannelInteractionLogMapper interactionLogMapper = mock(TransactionChannelInteractionLogMapper.class);
        TransactionFlowEventMapper flowEventMapper = mock(TransactionFlowEventMapper.class);
        TransactionMerchantNotificationMapper notificationMapper = mock(TransactionMerchantNotificationMapper.class);
        TransactionMerchantApiInteractionLogMapper merchantApiLogMapper = mock(TransactionMerchantApiInteractionLogMapper.class);
        TransactionIdempotencyService idempotencyService = mock(TransactionIdempotencyService.class);
        when(operationMapper.selectByTransactionId(
                "202607010030000000001", LocalDateTime.of(2026, 7, 1, 0, 30)))
                .thenReturn(processingInitialOperation());
        when(orderMapper.selectByOperationId(
                "OP202607010030000000001", LocalDateTime.of(2026, 7, 1, 0, 30)))
                .thenReturn(processingInitialOrder());
        when(channelRequestMapper.selectByRequestId(
                "CR202607010030000000001", LocalDateTime.of(2026, 7, 1, 0, 30)))
                .thenReturn(channelRequestFact("INIT", 0));
        when(channelRequestMapper.updateStatusLogical(anyString(), any(LocalDateTime.class), any(), any(), anyString(), any(), any(), any(), any(), any(), any(), anyString(), any(), any(), any()))
                .thenReturn(1);
        when(interactionLogMapper.updateByRequestIdLogical(anyString(), any(LocalDateTime.class), anyString(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(1);
        when(operationMapper.completeStatus(any(), any(LocalDateTime.class), any(), anyString(), anyString(), any(), any(), any(), any(), any(), any(), any(), any(), anyString()))
                .thenReturn(1);
        when(orderMapper.markInitialSuccess(anyString(), any(LocalDateTime.class), anyString(),
                any(BigDecimal.class), any(BigDecimal.class), any(), anyString()))
                .thenReturn(1);
        DefaultTransactionRecordService recordService = new DefaultTransactionRecordService(
                orderMapper,
                operationMapper,
                historyMapper,
                channelRequestMapper,
                interactionLogMapper,
                flowEventMapper,
                mock(TransactionAmountChangeLogMapper.class),
                notificationMapper,
                merchantApiLogMapper,
                mock(TransactionPaymentMethodInfoMapper.class),
                new TransactionShardingKeyParser(),
                logicalShardingProperties());
        ReflectionTestUtils.setField(recordService, "transactionIdempotencyService", idempotencyService);
        PaymentCreateCommandDTO commandDTO = baseCommand();
        commandDTO.setRequestId(commandDTO.getMerchantOrderId());
        commandDTO.setMerchantRequestPlainJsonMasked("{\"orderInfo\":{\"orderNo\":\"M202607140001\"}}");
        commandDTO.setOpenApiRequestTime(LocalDateTime.of(2026, 7, 1, 0, 29, 59));

        recordService.completeInitialChannelResult(
                commandDTO,
                routeResult(),
                initialResultInvokeResult("SUCCESS", channelResponse()),
                initialResultDTO(PaymentTransactionStatusEnum.SUCCESS.getCode(), PaymentProcessStageEnum.FINISHED.getCode()),
                PaymentRiskDecisionEnum.PASS,
                2);

        verify(channelRequestMapper).updateStatusLogical(
                "CR202607010030000000001",
                LocalDateTime.of(2026, 7, 1, 0, 30),
                0,
                List.of("INIT", "SENT", "TIMEOUT", "FAILED"),
                "SUCCESS",
                null,
                null,
                null,
                null,
                null,
                1,
                PaymentTransactionStatusEnum.SUCCESS.getCode(),
                null,
                LocalDateTime.of(2026, 7, 1, 0, 30, 2),
                1000);
        verify(interactionLogMapper).updateByRequestIdLogical(
                eq("CR202607010030000000001"),
                eq(LocalDateTime.of(2026, 7, 1, 0, 30)),
                eq("REQUEST_RESPONSE"),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                eq(1000),
                eq(LocalDateTime.of(2026, 7, 1, 0, 30, 2)));
        verify(operationMapper).completeStatus(
                11L,
                LocalDateTime.of(2026, 7, 1, 0, 30),
                0,
                PaymentTransactionStatusEnum.SUCCESS.getCode(),
                PaymentProcessStageEnum.FINISHED.getCode(),
                null,
                null,
                null,
                "00",
                "Approved",
                "123456",
                "RCPT001",
                "REF001",
                "NOT_REQUIRED");
        verify(orderMapper).markInitialSuccess(
                "OP202607010030000000001",
                LocalDateTime.of(2026, 7, 1, 0, 30),
                "202607010030000000001",
                new BigDecimal("12.34"),
                new BigDecimal("12.34"),
                0,
                "NOT_REQUIRED");
        verify(historyMapper, times(2)).insertLogical(any(TransactionStatusHistoryDO.class));
        verify(flowEventMapper).insertLogical(any(TransactionFlowEventDO.class));
        verify(notificationMapper).activateByTransactionId(
                isNull(), anyString(), any(LocalDateTime.class), any(), anyString(), anyString(),
                any(LocalDateTime.class), any(LocalDateTime.class));
        verify(merchantApiLogMapper).updateFinalResultLogical(
                eq("202607010030000000001"),
                eq(LocalDateTime.of(2026, 7, 1, 0, 30)),
                eq("AUTH202607140001"),
                eq(PaymentTransactionStatusEnum.SUCCESS.getCode()),
                eq(PaymentTransactionStatusEnum.SUCCESS.getCode()),
                eq(OpenApiResultCode.TRANSACTION_SUCCESS.getCode()),
                eq("Success"),
                contains("\"transactionStatus\":\"SUCCESS\""),
                any(),
                any());
        verify(idempotencyService).synchronizeInitialTransactionStatus(
                "202607010030000000001", PaymentTransactionStatusEnum.SUCCESS.getCode());
    }

    /**
     * 后续动作终态只允许 CAS 成功方在当前事务内同步幂等状态。
     */
    @Test
    void shouldSynchronizeFollowUpIdempotencyOnlyForTerminalCasWinner() {
        TransactionOrderMapper orderMapper = mock(TransactionOrderMapper.class);
        TransactionOperationMapper operationMapper = mock(TransactionOperationMapper.class);
        TransactionChannelRequestMapper channelRequestMapper = mock(TransactionChannelRequestMapper.class);
        TransactionChannelInteractionLogMapper interactionLogMapper = mock(TransactionChannelInteractionLogMapper.class);
        TransactionIdempotencyService idempotencyService = mock(TransactionIdempotencyService.class);
        TransactionFollowUpRecordDTO followUp = followUpRecord();
        PaymentCreateCommandDTO commandDTO = followUp.getCommandDTO();
        PaymentCreateResultDTO resultDTO = followUp.getResultDTO();
        PaymentChannelInvokeResultDTO invokeResultDTO = followUp.getChannelInvokeResultDTO();
        TransactionOperationDO operationDO = processingInitialOperation();
        operationDO.setTransactionId(resultDTO.getTransactionId());
        operationDO.setSourceTransactionId(resultDTO.getSourceTransactionId());
        operationDO.setTransactionType(resultDTO.getTransactionType());
        operationDO.setLabelAmount(new BigDecimal("5.00"));
        operationDO.setTransactionAmount(new BigDecimal("5.00"));
        operationDO.setTransactionDateTime(commandDTO.getTransactionDateTime());
        when(channelRequestMapper.selectByRequestId(
                invokeResultDTO.getRequestId(), commandDTO.getTransactionDateTime()))
                .thenReturn(channelRequestFact("INIT", 0));
        when(channelRequestMapper.updateStatusLogical(anyString(), any(LocalDateTime.class), any(), any(), anyString(),
                any(), any(), any(), any(), any(), any(), anyString(), any(), any(), any()))
                .thenReturn(1);
        when(interactionLogMapper.updateByRequestIdLogical(anyString(), any(LocalDateTime.class), anyString(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(1);
        when(operationMapper.completeStatus(any(), any(LocalDateTime.class), any(), anyString(), anyString(), any(),
                any(), any(), any(), any(), any(), any(), any(), anyString()))
                .thenReturn(1, 0);
        when(orderMapper.increaseCapturedAmount(anyString(), any(LocalDateTime.class), anyString(),
                any(BigDecimal.class), any(BigDecimal.class), any())).thenReturn(1);
        DefaultTransactionRecordService recordService = new DefaultTransactionRecordService(
                orderMapper,
                operationMapper,
                mock(TransactionStatusHistoryMapper.class),
                channelRequestMapper,
                interactionLogMapper,
                mock(TransactionFlowEventMapper.class),
                mock(TransactionAmountChangeLogMapper.class),
                mock(TransactionMerchantNotificationMapper.class),
                mock(TransactionMerchantApiInteractionLogMapper.class),
                mock(TransactionPaymentMethodInfoMapper.class),
                new TransactionShardingKeyParser(),
                logicalShardingProperties());
        ReflectionTestUtils.setField(recordService, "transactionIdempotencyService", idempotencyService);

        boolean winnerChanged = recordService.completeCaptureChannelResult(
                operationDO, followUp.getSourceOrderDO(), commandDTO, followUp.getRouteResultDTO(),
                invokeResultDTO, resultDTO, followUp.getCurrencyExponent());
        boolean loserChanged = recordService.completeCaptureChannelResult(
                operationDO, followUp.getSourceOrderDO(), commandDTO, followUp.getRouteResultDTO(),
                invokeResultDTO, resultDTO, followUp.getCurrencyExponent());

        assertThat(winnerChanged).isTrue();
        assertThat(loserChanged).isFalse();
        verify(idempotencyService, times(1)).synchronizeInitialTransactionStatus(
                resultDTO.getTransactionId(), PaymentTransactionStatusEnum.SUCCESS.getCode());
        verify(orderMapper, times(1)).increaseCapturedAmount(
                followUp.getSourceOrderDO().getOperationId(),
                followUp.getSourceOrderDO().getTransactionDateTime(),
                resultDTO.getTransactionId(),
                new BigDecimal("5.00"),
                new BigDecimal("5.00"),
                followUp.getSourceOrderDO().getVersion());
    }

    @Test
    void shouldAcceptSameSuccessfulChannelRequestResultAfterConcurrentCasMiss() {
        TransactionOrderMapper orderMapper = mock(TransactionOrderMapper.class);
        TransactionOperationMapper operationMapper = mock(TransactionOperationMapper.class);
        TransactionChannelRequestMapper channelRequestMapper = mock(TransactionChannelRequestMapper.class);
        TransactionChannelInteractionLogMapper interactionLogMapper = mock(TransactionChannelInteractionLogMapper.class);
        when(operationMapper.selectByTransactionId(
                "202607010030000000001", LocalDateTime.of(2026, 7, 1, 0, 30)))
                .thenReturn(processingInitialOperation());
        when(orderMapper.selectByOperationId(
                "OP202607010030000000001", LocalDateTime.of(2026, 7, 1, 0, 30)))
                .thenReturn(processingInitialOrder());
        when(channelRequestMapper.selectByRequestId(
                "CR202607010030000000001", LocalDateTime.of(2026, 7, 1, 0, 30)))
                .thenReturn(channelRequestFact("SENT", 0), channelRequestFact("SUCCESS", 1));
        when(channelRequestMapper.updateStatusLogical(anyString(), any(LocalDateTime.class), any(), any(), anyString(),
                any(), any(), any(), any(), any(), any(), anyString(), any(), any(), any()))
                .thenReturn(0);
        when(interactionLogMapper.updateByRequestIdLogical(anyString(), any(LocalDateTime.class), anyString(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(1);
        when(operationMapper.completeStatus(any(), any(LocalDateTime.class), any(), anyString(), anyString(), any(),
                any(), any(), any(), any(), any(), any(), any(), anyString()))
                .thenReturn(1);
        when(orderMapper.markInitialSuccess(anyString(), any(LocalDateTime.class), anyString(),
                any(BigDecimal.class), any(BigDecimal.class), any(), anyString()))
                .thenReturn(1);
        DefaultTransactionRecordService recordService = new DefaultTransactionRecordService(
                orderMapper,
                operationMapper,
                mock(TransactionStatusHistoryMapper.class),
                channelRequestMapper,
                interactionLogMapper,
                mock(TransactionFlowEventMapper.class),
                mock(TransactionAmountChangeLogMapper.class),
                mock(TransactionMerchantNotificationMapper.class),
                mock(TransactionMerchantApiInteractionLogMapper.class),
                mock(TransactionPaymentMethodInfoMapper.class),
                new TransactionShardingKeyParser(),
                logicalShardingProperties());

        boolean changed = recordService.completeInitialChannelResultAndReport(
                baseCommand(),
                routeResult(),
                initialResultInvokeResult("SUCCESS", channelResponse()),
                initialResultDTO(PaymentTransactionStatusEnum.SUCCESS.getCode(), PaymentProcessStageEnum.FINISHED.getCode()),
                PaymentRiskDecisionEnum.PASS,
                2);

        assertThat(changed).isTrue();
        verify(channelRequestMapper, times(2)).selectByRequestId(
                "CR202607010030000000001", LocalDateTime.of(2026, 7, 1, 0, 30));
        verify(operationMapper).completeStatus(any(), any(LocalDateTime.class), any(), anyString(), anyString(), any(),
                any(), any(), any(), any(), any(), any(), any(), anyString());
    }

    @Test
    void shouldRejectConflictingChannelRequestTerminalAfterConcurrentCasMiss() {
        TransactionOrderMapper orderMapper = mock(TransactionOrderMapper.class);
        TransactionOperationMapper operationMapper = mock(TransactionOperationMapper.class);
        TransactionChannelRequestMapper channelRequestMapper = mock(TransactionChannelRequestMapper.class);
        TransactionChannelInteractionLogMapper interactionLogMapper = mock(TransactionChannelInteractionLogMapper.class);
        when(operationMapper.selectByTransactionId(
                "202607010030000000001", LocalDateTime.of(2026, 7, 1, 0, 30)))
                .thenReturn(processingInitialOperation());
        when(orderMapper.selectByOperationId(
                "OP202607010030000000001", LocalDateTime.of(2026, 7, 1, 0, 30)))
                .thenReturn(processingInitialOrder());
        TransactionChannelRequestDO concurrentFailure = channelRequestFact("FAILED", 1);
        concurrentFailure.setPlatformResultCode(PaymentTransactionStatusEnum.FAILED.getCode());
        when(channelRequestMapper.selectByRequestId(
                "CR202607010030000000001", LocalDateTime.of(2026, 7, 1, 0, 30)))
                .thenReturn(channelRequestFact("SENT", 0), concurrentFailure);
        when(channelRequestMapper.updateStatusLogical(anyString(), any(LocalDateTime.class), any(), any(), anyString(),
                any(), any(), any(), any(), any(), any(), anyString(), any(), any(), any()))
                .thenReturn(0);
        DefaultTransactionRecordService recordService = new DefaultTransactionRecordService(
                orderMapper,
                operationMapper,
                mock(TransactionStatusHistoryMapper.class),
                channelRequestMapper,
                interactionLogMapper,
                mock(TransactionFlowEventMapper.class),
                mock(TransactionAmountChangeLogMapper.class),
                mock(TransactionMerchantNotificationMapper.class),
                mock(TransactionMerchantApiInteractionLogMapper.class),
                mock(TransactionPaymentMethodInfoMapper.class),
                new TransactionShardingKeyParser(),
                logicalShardingProperties());

        assertThatThrownBy(() -> recordService.completeInitialChannelResult(
                baseCommand(),
                routeResult(),
                initialResultInvokeResult("SUCCESS", channelResponse()),
                initialResultDTO(PaymentTransactionStatusEnum.SUCCESS.getCode(), PaymentProcessStageEnum.FINISHED.getCode()),
                PaymentRiskDecisionEnum.PASS,
                2))
                .isInstanceOf(com.scott.payment.component.core.exception.ServiceException.class)
                .hasMessageContaining("channel request state has changed");

        verify(interactionLogMapper, never()).updateByRequestIdLogical(anyString(), any(LocalDateTime.class), anyString(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(operationMapper, never()).completeStatus(any(), any(LocalDateTime.class), any(), anyString(), anyString(),
                any(), any(), any(), any(), any(), any(), any(), any(), anyString());
    }

    /**
     * 渠道结果回写必须复用受理阶段冻结的原始分片时间，不能从交易号重新解析后丢失微秒精度。
     */
    @Test
    void shouldLocateInitialOperationByOriginalTransactionDateTime() {
        LocalDateTime originalTransactionDateTime =
                LocalDateTime.of(2026, 7, 1, 0, 30, 0, 123_456_000);
        TransactionOrderMapper orderMapper = mock(TransactionOrderMapper.class);
        TransactionOperationMapper operationMapper = mock(TransactionOperationMapper.class);
        TransactionOperationDO terminalOperation = processingInitialOperation();
        terminalOperation.setTransactionDateTime(originalTransactionDateTime);
        terminalOperation.setTransactionStatus(PaymentTransactionStatusEnum.SUCCESS.getCode());
        TransactionOrderDO orderDO = processingInitialOrder();
        orderDO.setTransactionDateTime(originalTransactionDateTime);
        when(operationMapper.selectByTransactionId(
                "202607010030000000001", originalTransactionDateTime))
                .thenReturn(terminalOperation);
        when(orderMapper.selectByOperationId(
                "OP202607010030000000001", originalTransactionDateTime))
                .thenReturn(orderDO);
        DefaultTransactionRecordService recordService = new DefaultTransactionRecordService(
                orderMapper,
                operationMapper,
                mock(TransactionStatusHistoryMapper.class),
                mock(TransactionChannelRequestMapper.class),
                mock(TransactionChannelInteractionLogMapper.class),
                mock(TransactionFlowEventMapper.class),
                mock(TransactionAmountChangeLogMapper.class),
                mock(TransactionMerchantNotificationMapper.class),
                mock(TransactionMerchantApiInteractionLogMapper.class),
                mock(TransactionPaymentMethodInfoMapper.class),
                new TransactionShardingKeyParser(),
                logicalShardingProperties());
        PaymentCreateCommandDTO commandDTO = baseCommand();
        commandDTO.setTransactionDateTime(originalTransactionDateTime);

        boolean changed = recordService.completeInitialChannelResultAndReport(
                commandDTO,
                routeResult(),
                initialResultInvokeResult("SUCCESS", channelResponse()),
                initialResultDTO(PaymentTransactionStatusEnum.SUCCESS.getCode(), PaymentProcessStageEnum.FINISHED.getCode()),
                PaymentRiskDecisionEnum.PASS,
                2);

        assertThat(changed).isFalse();
        verify(operationMapper).selectByTransactionId(
                "202607010030000000001", originalTransactionDateTime);
    }

    /**
     * 本地准备阶段的渠道交互事实缺失时必须回滚结果事务，禁止用结果阶段补插第二种事实模型。
     */
    @Test
    void shouldRejectChannelResultWhenPreparedInteractionFactIsMissing() {
        TransactionOrderMapper orderMapper = mock(TransactionOrderMapper.class);
        TransactionOperationMapper operationMapper = mock(TransactionOperationMapper.class);
        TransactionStatusHistoryMapper historyMapper = mock(TransactionStatusHistoryMapper.class);
        TransactionChannelRequestMapper channelRequestMapper = mock(TransactionChannelRequestMapper.class);
        TransactionChannelInteractionLogMapper interactionLogMapper = mock(TransactionChannelInteractionLogMapper.class);
        when(operationMapper.selectByTransactionId(
                "202607010030000000001", LocalDateTime.of(2026, 7, 1, 0, 30)))
                .thenReturn(processingInitialOperation());
        when(orderMapper.selectByOperationId(
                "OP202607010030000000001", LocalDateTime.of(2026, 7, 1, 0, 30)))
                .thenReturn(processingInitialOrder());
        when(channelRequestMapper.selectByRequestId(
                "CR202607010030000000001", LocalDateTime.of(2026, 7, 1, 0, 30)))
                .thenReturn(channelRequestFact("INIT", 0));
        when(channelRequestMapper.updateStatusLogical(anyString(), any(LocalDateTime.class), any(), any(), anyString(),
                any(), any(), any(), any(), any(), any(), anyString(), any(), any(), any()))
                .thenReturn(1);
        when(interactionLogMapper.updateByRequestIdLogical(anyString(), any(LocalDateTime.class), anyString(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(0);
        DefaultTransactionRecordService recordService = new DefaultTransactionRecordService(
                orderMapper,
                operationMapper,
                historyMapper,
                channelRequestMapper,
                interactionLogMapper,
                mock(TransactionFlowEventMapper.class),
                mock(TransactionAmountChangeLogMapper.class),
                mock(TransactionMerchantNotificationMapper.class),
                mock(TransactionMerchantApiInteractionLogMapper.class),
                mock(TransactionPaymentMethodInfoMapper.class),
                new TransactionShardingKeyParser(),
                logicalShardingProperties());

        assertThatThrownBy(() -> recordService.completeInitialChannelResult(
                baseCommand(),
                routeResult(),
                initialResultInvokeResult("SUCCESS", channelResponse()),
                initialResultDTO(PaymentTransactionStatusEnum.SUCCESS.getCode(), PaymentProcessStageEnum.FINISHED.getCode()),
                PaymentRiskDecisionEnum.PASS,
                2))
                .isInstanceOf(com.scott.payment.component.core.exception.ServiceException.class)
                .hasMessageContaining("channel interaction fact can not be found");

        verify(interactionLogMapper, never()).insertLogical(any(TransactionChannelInteractionLogDO.class));
        verify(operationMapper, never()).completeStatus(any(), any(LocalDateTime.class), any(), anyString(), anyString(),
                any(), any(), any(), any(), any(), any(), any(), any(), anyString());
    }

    /**
     * 渠道结果 CAS 未命中但首个审计事实完全一致时，应按幂等重放继续推进交易状态。
     */
    @Test
    void shouldAcceptIdenticalChannelInteractionResultAfterCasMiss() {
        TransactionOrderMapper orderMapper = mock(TransactionOrderMapper.class);
        TransactionOperationMapper operationMapper = mock(TransactionOperationMapper.class);
        TransactionStatusHistoryMapper historyMapper = mock(TransactionStatusHistoryMapper.class);
        TransactionChannelRequestMapper channelRequestMapper = mock(TransactionChannelRequestMapper.class);
        TransactionChannelInteractionLogMapper interactionLogMapper = mock(TransactionChannelInteractionLogMapper.class);
        Captured<TransactionChannelInteractionLogDO> persistedInteraction = new Captured<>();
        when(operationMapper.selectByTransactionId(
                "202607010030000000001", LocalDateTime.of(2026, 7, 1, 0, 30)))
                .thenReturn(processingInitialOperation());
        when(orderMapper.selectByOperationId(
                "OP202607010030000000001", LocalDateTime.of(2026, 7, 1, 0, 30)))
                .thenReturn(processingInitialOrder());
        when(channelRequestMapper.selectByRequestId(
                "CR202607010030000000001", LocalDateTime.of(2026, 7, 1, 0, 30)))
                .thenReturn(channelRequestFact("INIT", 0));
        when(channelRequestMapper.updateStatusLogical(anyString(), any(LocalDateTime.class), any(), any(), anyString(),
                any(), any(), any(), any(), any(), any(), anyString(), any(), any(), any()))
                .thenReturn(1);
        when(interactionLogMapper.updateByRequestIdLogical(anyString(), any(LocalDateTime.class), anyString(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(invocation -> {
                    persistedInteraction.value = interactionResultFromUpdate(invocation.getArguments());
                    return 0;
                });
        when(interactionLogMapper.selectByRequestId(
                "CR202607010030000000001", LocalDateTime.of(2026, 7, 1, 0, 30)))
                .thenAnswer(invocation -> persistedInteraction.value);
        when(operationMapper.completeStatus(any(), any(LocalDateTime.class), any(), anyString(), anyString(), any(),
                any(), any(), any(), any(), any(), any(), any(), anyString()))
                .thenReturn(1);
        when(orderMapper.markInitialSuccess(anyString(), any(LocalDateTime.class), anyString(),
                any(BigDecimal.class), any(BigDecimal.class), any(), anyString()))
                .thenReturn(1);
        DefaultTransactionRecordService recordService = new DefaultTransactionRecordService(
                orderMapper,
                operationMapper,
                historyMapper,
                channelRequestMapper,
                interactionLogMapper,
                mock(TransactionFlowEventMapper.class),
                mock(TransactionAmountChangeLogMapper.class),
                mock(TransactionMerchantNotificationMapper.class),
                mock(TransactionMerchantApiInteractionLogMapper.class),
                mock(TransactionPaymentMethodInfoMapper.class),
                new TransactionShardingKeyParser(),
                logicalShardingProperties());

        boolean changed = recordService.completeInitialChannelResultAndReport(
                baseCommand(),
                routeResult(),
                initialResultInvokeResult("SUCCESS", channelResponse()),
                initialResultDTO(PaymentTransactionStatusEnum.SUCCESS.getCode(), PaymentProcessStageEnum.FINISHED.getCode()),
                PaymentRiskDecisionEnum.PASS,
                2);

        assertThat(changed).isTrue();
        verify(operationMapper).completeStatus(any(), any(LocalDateTime.class), any(), anyString(), anyString(), any(),
                any(), any(), any(), any(), any(), any(), any(), anyString());
        verify(orderMapper).markInitialSuccess(anyString(), any(LocalDateTime.class), anyString(),
                any(BigDecimal.class), any(BigDecimal.class), any(), anyString());
    }

    /**
     * 渠道结果 CAS 未命中且首个审计事实不一致时，必须拒绝覆盖并停止交易状态推进。
     */
    @Test
    void shouldRejectChangedChannelInteractionResultAfterCasMiss() {
        TransactionOrderMapper orderMapper = mock(TransactionOrderMapper.class);
        TransactionOperationMapper operationMapper = mock(TransactionOperationMapper.class);
        TransactionChannelRequestMapper channelRequestMapper = mock(TransactionChannelRequestMapper.class);
        TransactionChannelInteractionLogMapper interactionLogMapper = mock(TransactionChannelInteractionLogMapper.class);
        Captured<TransactionChannelInteractionLogDO> persistedInteraction = new Captured<>();
        when(operationMapper.selectByTransactionId(
                "202607010030000000001", LocalDateTime.of(2026, 7, 1, 0, 30)))
                .thenReturn(processingInitialOperation());
        when(orderMapper.selectByOperationId(
                "OP202607010030000000001", LocalDateTime.of(2026, 7, 1, 0, 30)))
                .thenReturn(processingInitialOrder());
        when(channelRequestMapper.selectByRequestId(
                "CR202607010030000000001", LocalDateTime.of(2026, 7, 1, 0, 30)))
                .thenReturn(channelRequestFact("INIT", 0));
        when(channelRequestMapper.updateStatusLogical(anyString(), any(LocalDateTime.class), any(), any(), anyString(),
                any(), any(), any(), any(), any(), any(), anyString(), any(), any(), any()))
                .thenReturn(1);
        when(interactionLogMapper.updateByRequestIdLogical(anyString(), any(LocalDateTime.class), anyString(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(invocation -> {
                    persistedInteraction.value = interactionResultFromUpdate(invocation.getArguments());
                    persistedInteraction.value.setResponseBodyJsonMasked("{\"result\":\"DIFFERENT\"}");
                    return 0;
                });
        when(interactionLogMapper.selectByRequestId(
                "CR202607010030000000001", LocalDateTime.of(2026, 7, 1, 0, 30)))
                .thenAnswer(invocation -> persistedInteraction.value);
        DefaultTransactionRecordService recordService = new DefaultTransactionRecordService(
                orderMapper,
                operationMapper,
                mock(TransactionStatusHistoryMapper.class),
                channelRequestMapper,
                interactionLogMapper,
                mock(TransactionFlowEventMapper.class),
                mock(TransactionAmountChangeLogMapper.class),
                mock(TransactionMerchantNotificationMapper.class),
                mock(TransactionMerchantApiInteractionLogMapper.class),
                mock(TransactionPaymentMethodInfoMapper.class),
                new TransactionShardingKeyParser(),
                logicalShardingProperties());

        assertThatThrownBy(() -> recordService.completeInitialChannelResult(
                baseCommand(),
                routeResult(),
                initialResultInvokeResult("SUCCESS", channelResponse()),
                initialResultDTO(PaymentTransactionStatusEnum.SUCCESS.getCode(), PaymentProcessStageEnum.FINISHED.getCode()),
                PaymentRiskDecisionEnum.PASS,
                2))
                .isInstanceOf(com.scott.payment.component.core.exception.ServiceException.class)
                .hasMessageContaining("channel interaction result has changed");

        verify(operationMapper, never()).completeStatus(any(), any(LocalDateTime.class), any(), anyString(), anyString(),
                any(), any(), any(), any(), any(), any(), any(), any(), anyString());
        verify(orderMapper, never()).markInitialSuccess(anyString(), any(LocalDateTime.class), anyString(),
                any(BigDecimal.class), any(BigDecimal.class), any(), anyString());
    }

    /**
     * S3-04：首次交易同步结果仍为处理中时，应保留原 requestId 和渠道身份作为后续查询恢复入口。
     */
    @Test
    void shouldKeepInitialChannelResultRecoverableWhenChannelStillProcessing() {
        TransactionOrderMapper orderMapper = mock(TransactionOrderMapper.class);
        TransactionOperationMapper operationMapper = mock(TransactionOperationMapper.class);
        TransactionStatusHistoryMapper historyMapper = mock(TransactionStatusHistoryMapper.class);
        TransactionChannelRequestMapper channelRequestMapper = mock(TransactionChannelRequestMapper.class);
        TransactionChannelInteractionLogMapper interactionLogMapper = mock(TransactionChannelInteractionLogMapper.class);
        TransactionFlowEventMapper flowEventMapper = mock(TransactionFlowEventMapper.class);
        TransactionIdempotencyService idempotencyService = mock(TransactionIdempotencyService.class);
        ArgumentCaptor<TransactionStatusHistoryDO> historyCaptor = ArgumentCaptor.forClass(TransactionStatusHistoryDO.class);
        ArgumentCaptor<TransactionFlowEventDO> flowEventCaptor = ArgumentCaptor.forClass(TransactionFlowEventDO.class);
        when(operationMapper.selectByTransactionId(
                "202607010030000000001", LocalDateTime.of(2026, 7, 1, 0, 30)))
                .thenReturn(processingInitialOperation());
        when(orderMapper.selectByOperationId(
                "OP202607010030000000001", LocalDateTime.of(2026, 7, 1, 0, 30)))
                .thenReturn(processingInitialOrder());
        when(channelRequestMapper.selectByRequestId(
                "CR202607010030000000001", LocalDateTime.of(2026, 7, 1, 0, 30)))
                .thenReturn(channelRequestFact("INIT", 0));
        when(channelRequestMapper.updateStatusLogical(anyString(), any(LocalDateTime.class), any(), any(), anyString(), any(), any(), any(), any(), any(), any(), anyString(), any(), any(), any()))
                .thenReturn(1);
        when(interactionLogMapper.updateByRequestIdLogical(anyString(), any(LocalDateTime.class), anyString(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(1);
        when(operationMapper.updateNonTerminalChannelResult(any(), any(LocalDateTime.class), any(), anyString(), anyString(), any(), any(), any(), any(), any(), any(), anyString(), any()))
                .thenReturn(1);
        DefaultTransactionRecordService recordService = new DefaultTransactionRecordService(
                orderMapper,
                operationMapper,
                historyMapper,
                channelRequestMapper,
                interactionLogMapper,
                flowEventMapper,
                mock(TransactionAmountChangeLogMapper.class),
                mock(TransactionMerchantNotificationMapper.class),
                mock(TransactionMerchantApiInteractionLogMapper.class),
                mock(TransactionPaymentMethodInfoMapper.class),
                new TransactionShardingKeyParser(),
                logicalShardingProperties());
        ReflectionTestUtils.setField(recordService, "transactionIdempotencyService", idempotencyService);

        PaymentCreateResultDTO resultDTO = initialResultDTO(
                PaymentTransactionStatusEnum.PROCESSING.getCode(),
                PaymentProcessStageEnum.CHANNEL_PROCESSING.getCode());
        recordService.completeInitialChannelResult(
                baseCommand(),
                routeResult(),
                initialResultInvokeResult("SUCCESS", processingChannelResponse()),
                resultDTO,
                PaymentRiskDecisionEnum.PASS,
                2);

        ArgumentCaptor<LocalDateTime> matchTimeCaptor = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(operationMapper).updateNonTerminalChannelResult(
                any(),
                any(LocalDateTime.class),
                any(),
                anyString(),
                anyString(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                anyString(),
                matchTimeCaptor.capture());
        assertThat(matchTimeCaptor.getValue()).isNotNull();
        verify(operationMapper).updateNonTerminalChannelResult(
                11L,
                LocalDateTime.of(2026, 7, 1, 0, 30),
                0,
                PaymentTransactionStatusEnum.PROCESSING.getCode(),
                PaymentProcessStageEnum.CHANNEL_PROCESSING.getCode(),
                null,
                null,
                null,
                "PENDING",
                "PENDING",
                "Processing",
                "CR202607010030000000001",
                matchTimeCaptor.getValue());
        verify(orderMapper, never()).markInitialSuccess(anyString(), any(LocalDateTime.class), anyString(),
                any(BigDecimal.class), any(BigDecimal.class), any(), anyString());
        verify(operationMapper, never()).completeStatus(any(), any(LocalDateTime.class), any(), anyString(), anyString(), any(), any(), any(), any(), any(), any(), any(), any(), anyString());
        verify(historyMapper, times(2)).insertLogical(historyCaptor.capture());
        TransactionStatusHistoryDO orderHistory = historyCaptor.getAllValues().stream()
                .filter(history -> "ORDER".equals(history.getStatusObject()))
                .findFirst()
                .orElseThrow();
        assertThat(orderHistory.getTransitionResult()).isEqualTo("IGNORED");
        assertThat(orderHistory.getFailReason()).isEqualTo(
                "lifecycle order change is not required for this operation result");
        verify(flowEventMapper).insertLogical(flowEventCaptor.capture());
        assertThat(flowEventCaptor.getValue().getEventStatus()).isEqualTo("SUCCESS");
        verify(idempotencyService, never()).synchronizeInitialTransactionStatus(anyString(), anyString());
    }

    /**
     * S3-03：首次交易已经成功终态时，迟到失败同步结果不得覆盖动作单或主单终态。
     */
    @Test
    void shouldIgnoreInitialChannelResultWhenOperationAlreadyTerminalSuccess() {
        TransactionOrderMapper orderMapper = mock(TransactionOrderMapper.class);
        TransactionOperationMapper operationMapper = mock(TransactionOperationMapper.class);
        TransactionStatusHistoryMapper historyMapper = mock(TransactionStatusHistoryMapper.class);
        TransactionChannelRequestMapper channelRequestMapper = mock(TransactionChannelRequestMapper.class);
        Captured<TransactionStatusHistoryDO> historyCapture = new Captured<>();
        TransactionOperationDO terminalOperation = processingInitialOperation();
        terminalOperation.setTransactionStatus(PaymentTransactionStatusEnum.SUCCESS.getCode());
        when(operationMapper.selectByTransactionId(
                "202607010030000000001", LocalDateTime.of(2026, 7, 1, 0, 30)))
                .thenReturn(terminalOperation);
        when(orderMapper.selectByOperationId(
                "OP202607010030000000001", LocalDateTime.of(2026, 7, 1, 0, 30)))
                .thenReturn(processingInitialOrder());
        when(channelRequestMapper.selectByRequestId(
                "CR202607010030000000001", LocalDateTime.of(2026, 7, 1, 0, 30)))
                .thenReturn(channelRequestFact("SUCCESS", 1));
        when(historyMapper.insertLogical(any(TransactionStatusHistoryDO.class))).thenAnswer(invocation -> {
            historyCapture.value = invocation.getArgument(0);
            return 1;
        });
        DefaultTransactionRecordService recordService = new DefaultTransactionRecordService(
                orderMapper,
                operationMapper,
                historyMapper,
                channelRequestMapper,
                mock(TransactionChannelInteractionLogMapper.class),
                mock(TransactionFlowEventMapper.class),
                mock(TransactionAmountChangeLogMapper.class),
                mock(TransactionMerchantNotificationMapper.class),
                mock(TransactionMerchantApiInteractionLogMapper.class),
                mock(TransactionPaymentMethodInfoMapper.class),
                new TransactionShardingKeyParser(),
                logicalShardingProperties());

        recordService.completeInitialChannelResult(
                baseCommand(),
                routeResult(),
                initialResultInvokeResult("SUCCESS", failedChannelResponse()),
                initialResultDTO(PaymentTransactionStatusEnum.FAILED.getCode(), PaymentProcessStageEnum.FINISHED.getCode()),
                PaymentRiskDecisionEnum.PASS,
                2);

        assertThat(historyCapture.value.getTransitionResult()).isEqualTo("IGNORED");
        assertThat(historyCapture.value.getFailReason()).isEqualTo("operation is already terminal or state has changed");
        verify(operationMapper, never()).completeStatus(any(), any(LocalDateTime.class), any(), anyString(), anyString(), any(), any(), any(), any(), any(), any(), any(), any(), anyString());
        verify(operationMapper, never()).updateNonTerminalChannelResult(any(), any(LocalDateTime.class), any(), anyString(), anyString(), any(), any(), any(), any(), any(), any(), anyString(), any());
        verify(orderMapper, never()).completeStatus(anyString(), any(LocalDateTime.class), anyString(), any(), anyString(), anyString(), any(), any(), any(), any(), anyString());
        verify(orderMapper, never()).markInitialSuccess(anyString(), any(LocalDateTime.class), anyString(),
                any(BigDecimal.class), any(BigDecimal.class), any(), anyString());
    }

    /**
     * T-P0-09：交易动作已经进入成功终态后，迟到失败回调、超时结果或补偿结果不得覆盖成功终态。
     */
    @Test
    void shouldIgnoreCallbackWhenOperationAlreadyTerminalSuccess() {
        TransactionOperationMapper operationMapper = mock(TransactionOperationMapper.class);
        TransactionOrderMapper orderMapper = mock(TransactionOrderMapper.class);
        TransactionStatusHistoryMapper historyMapper = mock(TransactionStatusHistoryMapper.class);
        Captured<TransactionStatusHistoryDO> historyCapture = new Captured<>();
        when(historyMapper.insertLogical(any(TransactionStatusHistoryDO.class))).thenAnswer(invocation -> {
            historyCapture.value = invocation.getArgument(0);
            return 1;
        });
        DefaultTransactionRecordService recordService = new DefaultTransactionRecordService(
                orderMapper,
                operationMapper,
                historyMapper,
                mock(TransactionChannelRequestMapper.class),
                mock(TransactionChannelInteractionLogMapper.class),
                mock(TransactionFlowEventMapper.class),
                mock(TransactionAmountChangeLogMapper.class),
                mock(TransactionMerchantNotificationMapper.class),
                mock(TransactionMerchantApiInteractionLogMapper.class),
                mock(TransactionPaymentMethodInfoMapper.class),
                new TransactionShardingKeyParser(),
                logicalShardingProperties());
        TransactionOperationDO operationDO = processingInitialOperation();
        operationDO.setTransactionStatus(PaymentTransactionStatusEnum.SUCCESS.getCode());

        boolean changed = recordService.completeByChannelCallback(
                operationDO,
                processingInitialOrder(),
                "CCB202607010030000000002",
                PaymentTransactionStatusEnum.FAILED.getCode(),
                "CHANNEL_REQUEST_FAILED",
                "late failed callback",
                "FAILED",
                "05",
                "Declined");

        assertThat(changed).isFalse();
        assertThat(historyCapture.value.getTransitionResult()).isEqualTo("IGNORED");
        assertThat(historyCapture.value.getFailReason()).isEqualTo("operation is already terminal");
        verify(operationMapper, never()).completeStatus(any(), any(LocalDateTime.class), any(), anyString(), anyString(), any(), any(), any(), any(), any(), any(), any(), any(), anyString());
        verify(orderMapper, never()).markInitialSuccess(anyString(), any(LocalDateTime.class), anyString(),
                any(BigDecimal.class), any(BigDecimal.class), any(), anyString());
    }

    /**
     * 商户和渠道交互日志应按一笔交互一条记录保存，商户可见响应和通知载荷保持嵌套结构。
     */
    @Test
    void shouldRecordNestedMerchantPayloadAndCombinedChannelInteractionLog() {
        TransactionChannelInteractionLogMapper interactionLogMapper = mock(TransactionChannelInteractionLogMapper.class);
        TransactionMerchantApiInteractionLogMapper merchantApiLogMapper = mock(TransactionMerchantApiInteractionLogMapper.class);
        TransactionMerchantNotificationMapper notificationMapper = mock(TransactionMerchantNotificationMapper.class);
        Captured<TransactionChannelInteractionLogDO> interactionCapture = new Captured<>();
        Captured<TransactionMerchantApiInteractionLogDO> merchantApiCapture = new Captured<>();
        Captured<TransactionMerchantNotificationDO> notificationCapture = new Captured<>();
        when(interactionLogMapper.insertLogical(any(TransactionChannelInteractionLogDO.class))).thenAnswer(invocation -> {
            interactionCapture.value = invocation.getArgument(0);
            return 1;
        });
        when(merchantApiLogMapper.insertLogical(any(TransactionMerchantApiInteractionLogDO.class))).thenAnswer(invocation -> {
            merchantApiCapture.value = invocation.getArgument(0);
            return 1;
        });
        when(notificationMapper.insertLogical(any(TransactionMerchantNotificationDO.class))).thenAnswer(invocation -> {
            notificationCapture.value = invocation.getArgument(0);
            return 1;
        });
        DefaultTransactionRecordService recordService = new DefaultTransactionRecordService(
                mock(TransactionOrderMapper.class),
                mock(TransactionOperationMapper.class),
                mock(TransactionStatusHistoryMapper.class),
                mock(TransactionChannelRequestMapper.class),
                interactionLogMapper,
                mock(TransactionFlowEventMapper.class),
                mock(TransactionAmountChangeLogMapper.class),
                notificationMapper,
                merchantApiLogMapper,
                mock(TransactionPaymentMethodInfoMapper.class),
                new TransactionShardingKeyParser(),
                logicalShardingProperties());
        MerchantNotificationInitialDeliveryService initialDeliveryService =
                mock(MerchantNotificationInitialDeliveryService.class);
        ReflectionTestUtils.setField(recordService, "merchantNotificationInitialDeliveryService",
                initialDeliveryService);
        PaymentCreateCommandDTO commandDTO = baseCommand();
        commandDTO.setRequestId(commandDTO.getMerchantOrderId());
        commandDTO.setMerchantRequestCipherMasked("cipher***tail");
        commandDTO.setRequestFingerprint("request-digest");
        commandDTO.setMerchantRequestPlainJsonMasked("""
                {"orderInfo":{"orderNo":"M202607140001"},"cardInfo":{"cardNo":"512345******0008","securityCode":"***"}}
                """);
        commandDTO.setOpenApiRequestPath("/api/rest/payment/v1/authorization");
        commandDTO.setOpenApiRequestTime(LocalDateTime.of(2026, 7, 1, 0, 29, 59));
        commandDTO.setCallbackUrl("https://merchant.example/callback?source=qa");
        PaymentChannelInvokeResultDTO invokeResultDTO = channelInvokeResult();
        invokeResultDTO.setHttpMethod("POST");
        invokeResultDTO.setRequestUrlMasked("https://test-gateway.mastercard.com/api/rest/order/CODX260714180001/transaction/CH260714180001");
        invokeResultDTO.getChannelResponse().setHttpStatus(201);
        invokeResultDTO.getChannelResponse().setHttpMethod("PUT");
        invokeResultDTO.getChannelResponse().setRequestUrlMasked(
                "https://test-gateway.mastercard.com/api/rest/version/100/merchant/TESTDEVMER031/order/CODX260714180001/transaction/CH260714180001");
        invokeResultDTO.getChannelResponse().setRequestHeaderJsonMasked("{\"Authorization\":\"Basic ***\"}");
        invokeResultDTO.getChannelResponse().setRequestBodyJsonMasked(
                "{\"apiOperation\":\"AUTHORIZE\",\"sourceOfFunds\":{\"provided\":{\"card\":{\"number\":\"512345******0008\",\"securityCode\":\"***\"}}}}");
        invokeResultDTO.getChannelResponse().setResponseBodyJsonMasked(
                "{\"result\":\"SUCCESS\",\"order\":{\"id\":\"CODX260714180001\"},\"transaction\":{\"id\":\"CH260714180001\"},\"response\":{\"gatewayCode\":\"APPROVED\",\"acquirerCode\":\"00\"}}");
        invokeResultDTO.getChannelResponse().getRawResponse().put("httpStatus", "200");
        invokeResultDTO.getChannelResponse().getRawResponse().put("requestHeaderJsonMasked", "{\"Authorization\":\"Basic ***\"}");
        invokeResultDTO.getChannelResponse().getRawResponse().put("requestBodyJsonMasked",
                "{\"apiOperation\":\"AUTHORIZE\",\"sourceOfFunds\":{\"provided\":{\"card\":{\"number\":\"512345******0008\",\"securityCode\":\"***\"}}}}");
        invokeResultDTO.getChannelResponse().getRawResponse().put("responseBodyJsonMasked",
                "{\"result\":\"SUCCESS\",\"order\":{\"id\":\"CODX260714180001\"},\"transaction\":{\"id\":\"CH260714180001\"},\"response\":{\"gatewayCode\":\"APPROVED\",\"acquirerCode\":\"00\"}}");
        invokeResultDTO.setRequestStartTime(LocalDateTime.of(2026, 7, 1, 0, 30, 1));
        invokeResultDTO.setResponseTime(LocalDateTime.of(2026, 7, 1, 0, 30, 2));
        invokeResultDTO.setDurationMillis(1000);
        PaymentCreateResultDTO resultDTO = resultDTO();
        resultDTO.setMerchantId(commandDTO.getMerchantId());
        resultDTO.setMerchantOrderId(commandDTO.getMerchantOrderId());
        resultDTO.setMerchantResponseCode("T200");
        resultDTO.setMerchantResponseMessage("Success");
        resultDTO.setOrderAmount(commandDTO.getAmount());
        resultDTO.setOrderCurrency(commandDTO.getCurrency());
        resultDTO.setLabelAmount(commandDTO.getAmount());
        resultDTO.setLabelCurrency(commandDTO.getCurrency());
        resultDTO.setTransactionAmount(commandDTO.getAmount());
        resultDTO.setTransactionCurrency(commandDTO.getCurrency());
        resultDTO.setTransactionRate(new BigDecimal("1.00000000"));
        resultDTO.setTransactionDateTime(commandDTO.getTransactionDateTime());
        resultDTO.setTransactionTimeZone("Asia/Shanghai");
        resultDTO.setPaymentMethod(commandDTO.getPaymentMethod());
        resultDTO.setPaymentBrand("MASTERCARD");
        resultDTO.setCardBin("512345****0008");

        recordService.recordInitialTransaction(commandDTO, routeResult(), invokeResultDTO, resultDTO,
                PaymentRiskDecisionEnum.PASS, 2);

        assertThat(interactionCapture.value.getInteractionType()).isEqualTo("REQUEST_RESPONSE");
        assertThat(interactionCapture.value.getHttpMethod()).isEqualTo("PUT");
        assertThat(interactionCapture.value.getRequestUrlMasked()).contains("/version/100/merchant/TESTDEVMER031/order/CODX260714180001/transaction/CH260714180001");
        assertThat(interactionCapture.value.getRequestUrlMasked()).doesNotContain("/api/rest/order/");
        assertThat(interactionCapture.value.getHttpStatus()).isEqualTo(201);
        assertThat(interactionCapture.value.getRequestHeaderJsonMasked()).contains("Basic ***");
        assertThat(interactionCapture.value.getRequestBodyJsonMasked()).contains("\"apiOperation\":\"AUTHORIZE\"");
        assertThat(interactionCapture.value.getResponseBodyJsonMasked()).contains("\"result\":\"SUCCESS\"");
        assertThat(interactionCapture.value.getResponseBodyJsonMasked()).contains("\"transaction\":{\"id\":\"CH260714180001\"}");
        assertThat(interactionCapture.value.getDurationMillis()).isEqualTo(1000);
        assertNestedMerchantPayload(merchantApiCapture.value.getResponsePlainJsonMasked());
        assertThat(merchantApiCapture.value.getResponsePlainJsonMasked()).doesNotContain("\"merchantId\":\"200001\",");
        assertThat(merchantApiCapture.value.getResponsePlainJsonMasked()).doesNotContain("\"status\":\"SUCCESS\"");
        assertThat(merchantApiCapture.value.getResponsePlainJsonMasked()).doesNotContain("dccEnabled");
        assertThat(merchantApiCapture.value.getResponseCipherDigest()).isNull();
        assertThat(notificationCapture.value.getTargetUrlMasked()).isEqualTo("https://merchant.example/callback?***");
        assertPlaintextCallbackTask(
                notificationCapture.value, "https://merchant.example/callback?source=qa");
        assertThat(notificationCapture.value.getMaxRetryCount()).isEqualTo(5);
        assertThat(notificationCapture.value.getNextRetryTime())
                .isEqualTo(notificationCapture.value.getCreateTime().plusSeconds(5));
        verify(initialDeliveryService).schedule(
                eq(notificationCapture.value), eq(0), eq(notificationCapture.value.getCreateTime()));
        assertNestedMerchantPayload(notificationCapture.value.getPayloadJsonMasked());
    }

    /**
     * 渠道已生成并发出请求但网络异常时，应从请求扩展保存真实脱敏渠道报文。
     */
    @Test
    void shouldRecordGeneratedChannelPayloadFromRequestWhenResponseIsMissing() {
        PaymentChannelInvokeResultDTO invokeResultDTO = channelInvokeResult();
        invokeResultDTO.setChannelResponse(null);
        invokeResultDTO.setExceptionType("ChannelRequestException");
        invokeResultDTO.setExceptionMessage("MPGS network request failed");
        invokeResultDTO.getChannelRequest().getExtension().put("httpMethod", "PUT");
        invokeResultDTO.getChannelRequest().getExtension().put("requestUrlMasked",
                "https://test-gateway.mastercard.com/api/rest/version/100/merchant/TESTDEVMER031/order/TX260714180001/transaction/CH260714180001");
        invokeResultDTO.getChannelRequest().getExtension().put("requestHeaderJsonMasked",
                "{\"Authorization\":\"Basic ***\"}");
        invokeResultDTO.getChannelRequest().getExtension().put("requestBodyJsonMasked",
                "{\"apiOperation\":\"AUTHORIZE\",\"sourceOfFunds\":{\"provided\":{\"card\":{\"number\":\"512345******0008\",\"securityCode\":\"***\"}}}}");

        TransactionChannelInteractionLogDO interactionDO = recordInitialInteraction(invokeResultDTO);

        assertThat(interactionDO.getHttpMethod()).isEqualTo("PUT");
        assertThat(interactionDO.getRequestUrlMasked()).contains("/version/100/merchant/TESTDEVMER031/");
        assertThat(interactionDO.getRequestHeaderJsonMasked()).isEqualTo("{\"Authorization\":\"Basic ***\"}");
        assertThat(interactionDO.getRequestBodyJsonMasked()).contains("\"apiOperation\":\"AUTHORIZE\"");
        assertThat(interactionDO.getRequestBodyJsonMasked()).doesNotContain("\"channelCode\"");
    }

    /**
     * 渠道发送前校验失败时没有真实 HTTP 请求，后台不得把内部统一请求对象冒充渠道报文。
     */
    @Test
    void shouldLeaveChannelPayloadEmptyWhenRequestWasNotGenerated() {
        PaymentChannelInvokeResultDTO invokeResultDTO = channelInvokeResult();
        invokeResultDTO.setChannelResponse(null);
        invokeResultDTO.setExceptionType("ChannelRequestException");
        invokeResultDTO.setExceptionMessage("MPGS merchantId is required");

        TransactionChannelInteractionLogDO interactionDO = recordInitialInteraction(invokeResultDTO);

        assertThat(interactionDO.getRequestHeaderJsonMasked()).isNull();
        assertThat(interactionDO.getRequestBodyJsonMasked()).isNull();
    }

    /**
     * 执行首次交易事实写入并捕获渠道交互日志。
     */
    private TransactionChannelInteractionLogDO recordInitialInteraction(PaymentChannelInvokeResultDTO invokeResultDTO) {
        TransactionChannelInteractionLogMapper interactionLogMapper = mock(TransactionChannelInteractionLogMapper.class);
        Captured<TransactionChannelInteractionLogDO> interactionCapture = new Captured<>();
        when(interactionLogMapper.insertLogical(any(TransactionChannelInteractionLogDO.class))).thenAnswer(invocation -> {
            interactionCapture.value = invocation.getArgument(0);
            return 1;
        });
        DefaultTransactionRecordService recordService = new DefaultTransactionRecordService(
                mock(TransactionOrderMapper.class),
                mock(TransactionOperationMapper.class),
                mock(TransactionStatusHistoryMapper.class),
                mock(TransactionChannelRequestMapper.class),
                interactionLogMapper,
                mock(TransactionFlowEventMapper.class),
                mock(TransactionAmountChangeLogMapper.class),
                mock(TransactionMerchantNotificationMapper.class),
                mock(TransactionMerchantApiInteractionLogMapper.class),
                mock(TransactionPaymentMethodInfoMapper.class),
                new TransactionShardingKeyParser(),
                logicalShardingProperties());

        recordService.recordInitialTransaction(baseCommand(), routeResult(), invokeResultDTO, resultDTO(),
                PaymentRiskDecisionEnum.PASS, 2);
        return interactionCapture.value;
    }

    private PaymentCreateCommandDTO baseCommand() {
        PaymentCreateCommandDTO commandDTO = new PaymentCreateCommandDTO();
        commandDTO.setMerchantId("200001");
        commandDTO.setMerchantOrderNo("M202607140001");
        commandDTO.setMerchantOrderId("AUTH202607140001");
        commandDTO.setPaymentMethod("BANK_CARD");
        commandDTO.setAmount(new BigDecimal("12.34"));
        commandDTO.setCurrency("USD");
        commandDTO.setLabelAmount(new BigDecimal("12.34"));
        commandDTO.setLabelCurrency("USD");
        commandDTO.setLabelCurrencyExponent(2);
        commandDTO.setTransactionAmount(new BigDecimal("12.34"));
        commandDTO.setTransactionCurrency("USD");
        commandDTO.setTransactionRate(BigDecimal.ONE);
        commandDTO.setDccEnabled(0);
        commandDTO.setEdcEnabled(0);
        commandDTO.setTransactionDateTime(LocalDateTime.of(2026, 7, 1, 0, 30));
        commandDTO.setRequestSource("HOSTED_CHECKOUT");
        commandDTO.setIngressClientIp("198.51.100.11");
        PaymentCreateCommandDTO.TransactionInfoDTO transactionInfoDTO = new PaymentCreateCommandDTO.TransactionInfoDTO();
        transactionInfoDTO.setCardBrand("MASTERCARD");
        transactionInfoDTO.setIssuerCountry("AE");
        transactionInfoDTO.setMerchantWebsite("https://merchant.example.com/checkout");
        transactionInfoDTO.setCallbackUrl("https://merchant.example.com/callback");
        transactionInfoDTO.setRedirectUrl("https://merchant.example.com/result");
        commandDTO.setTransactionInfo(transactionInfoDTO);
        PaymentCreateCommandDTO.CardInfoDTO cardInfoDTO = new PaymentCreateCommandDTO.CardInfoDTO();
        cardInfoDTO.setCardNo("5123456789010008");
        cardInfoDTO.setExpirationMonth("01");
        cardInfoDTO.setExpirationYear("39");
        commandDTO.setCardInfo(cardInfoDTO);
        return commandDTO;
    }

    private TransactionFollowUpRecordDTO followUpRecord() {
        TransactionOrderDO sourceOrderDO = new TransactionOrderDO();
        sourceOrderDO.setOperationId("OP202607010030000000001");
        sourceOrderDO.setRootTransactionId("TX202607010030000000001");
        sourceOrderDO.setMerchantId("200001");
        sourceOrderDO.setMerchantOrderNo("M202607140001");
        sourceOrderDO.setMerchantOrderId("AUTH202607140001");
        sourceOrderDO.setTransactionType(PaymentTransactionTypeEnum.AUTHORIZATION.getCode());
        sourceOrderDO.setTransactionStatus(PaymentTransactionStatusEnum.SUCCESS.getCode());
        sourceOrderDO.setLabelCurrency("USD");
        sourceOrderDO.setLabelAmount(new BigDecimal("12.34"));
        sourceOrderDO.setLabelCurrencyExponent(2);
        sourceOrderDO.setLabelAuthorizedAmount(new BigDecimal("12.34"));
        sourceOrderDO.setLabelAuthorizedCancelAmount(BigDecimal.ZERO);
        sourceOrderDO.setLabelCapturedAmount(BigDecimal.ZERO);
        sourceOrderDO.setLabelRefundedAmount(BigDecimal.ZERO);
        sourceOrderDO.setLabelChargebackAmount(BigDecimal.ZERO);
        sourceOrderDO.setLabelAvailableCaptureAmount(new BigDecimal("12.34"));
        sourceOrderDO.setLabelAvailableRefundAmount(BigDecimal.ZERO);
        sourceOrderDO.setTransactionCurrency("USD");
        sourceOrderDO.setTransactionAmount(new BigDecimal("12.34"));
        sourceOrderDO.setAuthorizedAmount(new BigDecimal("12.34"));
        sourceOrderDO.setAuthorizedCancelAmount(BigDecimal.ZERO);
        sourceOrderDO.setCapturedAmount(BigDecimal.ZERO);
        sourceOrderDO.setRefundedAmount(BigDecimal.ZERO);
        sourceOrderDO.setAvailableCaptureAmount(new BigDecimal("12.34"));
        sourceOrderDO.setAvailableRefundAmount(BigDecimal.ZERO);
        sourceOrderDO.setCurrencyExponent(2);
        sourceOrderDO.setTransactionDateTime(LocalDateTime.of(2026, 7, 1, 0, 30));
        sourceOrderDO.setTransactionUtcTime(LocalDateTime.of(2026, 6, 30, 16, 30));
        sourceOrderDO.setTransactionTimeZone("Asia/Shanghai");
        sourceOrderDO.setVersion(0);

        PaymentCreateCommandDTO commandDTO = baseCommand();
        commandDTO.setMerchantOrderId("CAPTURE202610010001");
        commandDTO.setTransactionType(PaymentTransactionTypeEnum.CAPTURE.getCode());
        commandDTO.setAmount(new BigDecimal("5.00"));
        commandDTO.setLabelAmount(new BigDecimal("5.00"));
        commandDTO.setTransactionAmount(new BigDecimal("5.00"));
        commandDTO.setTransactionDateTime(LocalDateTime.of(2026, 10, 1, 10, 0));
        PaymentCreateCommandDTO.TransactionInfoDTO transactionInfoDTO = new PaymentCreateCommandDTO.TransactionInfoDTO();
        transactionInfoDTO.setSourceTransactionId(sourceOrderDO.getRootTransactionId());
        commandDTO.setTransactionInfo(transactionInfoDTO);

        PaymentCreateResultDTO resultDTO = new PaymentCreateResultDTO();
        resultDTO.setOperationId(sourceOrderDO.getOperationId());
        resultDTO.setTransactionId("TX202610011000000000001");
        resultDTO.setSourceTransactionId(sourceOrderDO.getRootTransactionId());
        resultDTO.setMerchantOrderNo(sourceOrderDO.getMerchantOrderNo());
        resultDTO.setMerchantOrderId(commandDTO.getMerchantOrderId());
        resultDTO.setTransactionType(PaymentTransactionTypeEnum.CAPTURE.getCode());
        resultDTO.setStatus(PaymentTransactionStatusEnum.SUCCESS.getCode());
        resultDTO.setProcessStage(PaymentProcessStageEnum.FINISHED.getCode());
        resultDTO.setAmount(500L);
        resultDTO.setCurrency("USD");

        TransactionFollowUpRecordDTO recordDTO = new TransactionFollowUpRecordDTO();
        recordDTO.setSourceOrderDO(sourceOrderDO);
        recordDTO.setCommandDTO(commandDTO);
        recordDTO.setRouteResultDTO(routeResult());
        recordDTO.setChannelInvokeResultDTO(channelInvokeResult());
        recordDTO.setChannelResponse(channelResponse());
        recordDTO.setResultDTO(resultDTO);
        recordDTO.setCurrencyExponent(2);
        return recordDTO;
    }

    private TransactionOperationDO processingInitialOperation() {
        TransactionOperationDO operationDO = new TransactionOperationDO();
        operationDO.setId(11L);
        operationDO.setOperationId("OP202607010030000000001");
        operationDO.setTransactionId("TX202607010030000000001");
        operationDO.setMerchantId("200001");
        operationDO.setMerchantOrderNo("M202607140001");
        operationDO.setMerchantOrderId("AUTH202607140001");
        operationDO.setTransactionType(PaymentTransactionTypeEnum.AUTHORIZATION.getCode());
        operationDO.setTransactionStatus(PaymentTransactionStatusEnum.PROCESSING.getCode());
        operationDO.setLabelCurrency("USD");
        operationDO.setLabelAmount(new BigDecimal("12.34"));
        operationDO.setLabelCurrencyExponent(2);
        operationDO.setTransactionCurrency("USD");
        operationDO.setTransactionAmount(new BigDecimal("12.34"));
        operationDO.setTransactionDateTime(LocalDateTime.of(2026, 7, 1, 0, 30));
        operationDO.setVersion(0);
        return operationDO;
    }

    private TransactionOrderDO processingInitialOrder() {
        TransactionOrderDO orderDO = new TransactionOrderDO();
        orderDO.setOperationId("OP202607010030000000001");
        orderDO.setRootTransactionId("TX202607010030000000001");
        orderDO.setLatestTransactionId("TX202607010030000000001");
        orderDO.setMerchantId("200001");
        orderDO.setMerchantOrderNo("M202607140001");
        orderDO.setMerchantOrderId("AUTH202607140001");
        orderDO.setTransactionType(PaymentTransactionTypeEnum.AUTHORIZATION.getCode());
        orderDO.setTransactionStatus(PaymentTransactionStatusEnum.PROCESSING.getCode());
        orderDO.setLabelCurrency("USD");
        orderDO.setLabelAmount(new BigDecimal("12.34"));
        orderDO.setLabelCurrencyExponent(2);
        orderDO.setLabelAuthorizedAmount(BigDecimal.ZERO);
        orderDO.setLabelAuthorizedCancelAmount(BigDecimal.ZERO);
        orderDO.setLabelCapturedAmount(BigDecimal.ZERO);
        orderDO.setLabelRefundedAmount(BigDecimal.ZERO);
        orderDO.setLabelChargebackAmount(BigDecimal.ZERO);
        orderDO.setLabelAvailableCaptureAmount(BigDecimal.ZERO);
        orderDO.setLabelAvailableRefundAmount(BigDecimal.ZERO);
        orderDO.setTransactionCurrency("USD");
        orderDO.setTransactionAmount(new BigDecimal("12.34"));
        orderDO.setAuthorizedAmount(BigDecimal.ZERO);
        orderDO.setAuthorizedCancelAmount(BigDecimal.ZERO);
        orderDO.setCapturedAmount(BigDecimal.ZERO);
        orderDO.setRefundedAmount(BigDecimal.ZERO);
        orderDO.setChargebackAmount(BigDecimal.ZERO);
        orderDO.setCurrencyExponent(2);
        orderDO.setTransactionDateTime(LocalDateTime.of(2026, 7, 1, 0, 30));
        orderDO.setVersion(0);
        return orderDO;
    }

    private PaymentCreateResultDTO resultDTO() {
        PaymentCreateResultDTO resultDTO = new PaymentCreateResultDTO();
        resultDTO.setOperationId("OP260714180001");
        resultDTO.setTransactionId("TX260714180001");
        resultDTO.setMerchantOrderNo("M202607140001");
        resultDTO.setTransactionType(PaymentTransactionTypeEnum.AUTHORIZATION.getCode());
        resultDTO.setStatus(PaymentTransactionStatusEnum.SUCCESS.getCode());
        resultDTO.setProcessStage(PaymentProcessStageEnum.FINISHED.getCode());
        resultDTO.setAmount(1234L);
        resultDTO.setCurrency("USD");
        resultDTO.setLabelAmount(new BigDecimal("12.34"));
        resultDTO.setLabelCurrency("USD");
        resultDTO.setTransactionAmount(new BigDecimal("12.34"));
        resultDTO.setTransactionCurrency("USD");
        resultDTO.setTransactionRate(BigDecimal.ONE);
        return resultDTO;
    }

    private com.scott.payment.payment.service.dto.PaymentRouteResultDTO routeResult() {
        com.scott.payment.payment.service.dto.PaymentRouteResultDTO routeResultDTO =
                com.scott.payment.payment.service.dto.PaymentRouteResultDTO.routed("MPGS");
        routeResultDTO.setChannelId(101L);
        routeResultDTO.setMidConfigId(1001L);
        routeResultDTO.setMidNo("TESTDEVMER031");
        return routeResultDTO;
    }

    private ChannelPaymentResponse channelResponse() {
        ChannelPaymentResponse response = new ChannelPaymentResponse();
        response.setChannelCode("MPGS");
        response.setChannelOrderNo("CODX260714180001");
        response.setChannelResponseCode("00");
        response.setChannelResponseMessage("Approved");
        response.setAuthCode("123456");
        response.setRrn("RCPT001");
        response.setAcquirerReferenceNo("REF001");
        return response;
    }

    private PaymentChannelInvokeResultDTO channelInvokeResult() {
        PaymentChannelInvokeResultDTO resultDTO = new PaymentChannelInvokeResultDTO();
        resultDTO.setRequestId("CR260714180001");
        resultDTO.setRequestStatus("SUCCESS");
        resultDTO.setChannelRequest(channelRequest());
        resultDTO.setChannelResponse(channelResponse());
        return resultDTO;
    }

    private PaymentCreateResultDTO initialResultDTO(String status, String processStage) {
        PaymentCreateResultDTO resultDTO = new PaymentCreateResultDTO();
        resultDTO.setOperationId("OP202607010030000000001");
        resultDTO.setTransactionId("202607010030000000001");
        resultDTO.setMerchantOrderNo("M202607140001");
        resultDTO.setTransactionType(PaymentTransactionTypeEnum.AUTHORIZATION.getCode());
        resultDTO.setStatus(status);
        resultDTO.setProcessStage(processStage);
        resultDTO.setAmount(1234L);
        resultDTO.setCurrency("USD");
        resultDTO.setLabelAmount(new BigDecimal("12.34"));
        resultDTO.setLabelCurrency("USD");
        resultDTO.setTransactionAmount(new BigDecimal("12.34"));
        resultDTO.setTransactionCurrency("USD");
        resultDTO.setTransactionRate(BigDecimal.ONE);
        return resultDTO;
    }

    private PaymentChannelInvokeResultDTO initialResultInvokeResult(String requestStatus, ChannelPaymentResponse response) {
        PaymentChannelInvokeResultDTO resultDTO = new PaymentChannelInvokeResultDTO();
        resultDTO.setRequestId("CR202607010030000000001");
        resultDTO.setRequestStatus(requestStatus);
        ChannelPaymentRequest request = channelRequest();
        request.setChannelOrderNo("202607010030000000001");
        request.setChannelTransactionId("CH202607010030000000001");
        resultDTO.setChannelRequest(request);
        resultDTO.setChannelResponse(response);
        resultDTO.setResponseTime(LocalDateTime.of(2026, 7, 1, 0, 30, 2));
        resultDTO.setDurationMillis(1000);
        return resultDTO;
    }

    private TransactionChannelRequestDO channelRequestFact(String requestStatus, int version) {
        TransactionChannelRequestDO requestDO = new TransactionChannelRequestDO();
        requestDO.setRequestId("CR202607010030000000001");
        requestDO.setRequestStatus(requestStatus);
        requestDO.setPlatformResultCode(PaymentTransactionStatusEnum.SUCCESS.getCode().equals(requestStatus)
                ? PaymentTransactionStatusEnum.SUCCESS.getCode()
                : PaymentTransactionStatusEnum.PROCESSING.getCode());
        requestDO.setVersion(version);
        return requestDO;
    }

    private TransactionChannelInteractionLogDO interactionResultFromUpdate(Object[] arguments) {
        TransactionChannelInteractionLogDO interactionDO = new TransactionChannelInteractionLogDO();
        interactionDO.setInteractionType((String) arguments[2]);
        interactionDO.setHttpMethod((String) arguments[3]);
        interactionDO.setRequestUrlMasked((String) arguments[4]);
        interactionDO.setHttpStatus((Integer) arguments[5]);
        interactionDO.setRequestHeaderJsonMasked((String) arguments[6]);
        interactionDO.setRequestBodyJsonMasked((String) arguments[7]);
        interactionDO.setResponseHeaderJsonMasked((String) arguments[8]);
        interactionDO.setResponseBodyJsonMasked((String) arguments[9]);
        interactionDO.setExceptionType((String) arguments[10]);
        interactionDO.setExceptionMessage((String) arguments[11]);
        interactionDO.setDurationMillis((Integer) arguments[12]);
        return interactionDO;
    }

    private ChannelPaymentResponse processingChannelResponse() {
        ChannelPaymentResponse response = new ChannelPaymentResponse();
        response.setChannelCode("MPGS");
        response.setChannelOrderNo("202607010030000000001");
        response.setChannelTransactionId("CH202607010030000000001");
        response.setChannelTradeStatus("PROCESSING");
        response.setRawChannelStatus("PENDING");
        response.setChannelResponseCode("PENDING");
        response.setChannelResponseMessage("Processing");
        return response;
    }

    private ChannelPaymentResponse failedChannelResponse() {
        ChannelPaymentResponse response = new ChannelPaymentResponse();
        response.setChannelCode("MPGS");
        response.setChannelOrderNo("202607010030000000001");
        response.setChannelTransactionId("CH202607010030000000001");
        response.setChannelTradeStatus("FAILED");
        response.setRawChannelStatus("FAILED");
        response.setChannelResponseCode("05");
        response.setChannelResponseMessage("Declined");
        return response;
    }

    private ChannelPaymentRequest channelRequest() {
        ChannelPaymentRequest request = new ChannelPaymentRequest();
        request.setChannelCode("MPGS");
        request.setChannelOrderNo("TX260714180001");
        request.setChannelTransactionId("CH260714180001");
        request.setTransactionType(PaymentTransactionTypeEnum.AUTHORIZATION.getCode());
        request.setAmount(new BigDecimal("12.34"));
        request.setCurrency("USD");
        return request;
    }

    private TransactionShardingProperties logicalShardingProperties() {
        TransactionShardingProperties properties = new TransactionShardingProperties();
        properties.setPhysicalNodes(List.of("202603", "202604"));
        return properties;
    }

    private static void assertPlaintextCallbackTask(TransactionMerchantNotificationDO notification,
                                                    String expectedCallbackUrl) {
        assertThat(notification.getCallbackUrl()).isEqualTo(expectedCallbackUrl);
        assertThat(notification.getPayloadJson()).contains("transactionInfo", "transactionId");
    }

    private static class Captured<T> {

        private T value;
    }

    private static class CapturedList<T> {

        private final List<T> values = new ArrayList<>();
    }

    @SuppressWarnings("unchecked")
    private void assertNestedMerchantPayload(String payloadJson) {
        Map<String, Object> payload = com.scott.payment.component.core.json.JsonUtils.parseObject(payloadJson, new com.alibaba.fastjson2.TypeReference<>() {
        });
        assertThat(payload).containsKeys("merchantInfo", "orderInfo", "transactionInfo", "billingInfo");
        assertThat(payload).doesNotContainKeys("merchantId", "orderNo", "orderId", "transactionId", "status", "currency", "amount");
        assertThat((Map<String, Object>) payload.get("merchantInfo")).containsEntry("merchantId", "200001");
        assertThat((Map<String, Object>) payload.get("orderInfo")).containsEntry("orderNo", "M202607140001");
        assertThat((Map<String, Object>) payload.get("transactionInfo")).containsEntry("transactionId", "TX260714180001");
        Map<String, Object> billingInfo = (Map<String, Object>) payload.get("billingInfo");
        assertThat(billingInfo).containsEntry("labelCurrency", "USD");
        assertThat(billingInfo).doesNotContainKeys(
                "transactionAmount", "transactionCurrency", "transactionRate", "rateSource", "rateTime");
    }
}
