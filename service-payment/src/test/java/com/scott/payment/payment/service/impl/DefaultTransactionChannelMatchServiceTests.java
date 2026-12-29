package com.scott.payment.payment.service.impl;

import com.scott.payment.channel.payment.dto.request.ChannelPaymentRequest;
import com.scott.payment.channel.payment.dto.response.ChannelPaymentResponse;
import com.scott.payment.channel.payment.enums.ChannelTradeStatus;
import com.scott.payment.payment.api.internal.dto.PaymentCreateCommandDTO;
import com.scott.payment.payment.api.internal.dto.PaymentCreateResultDTO;
import com.scott.payment.payment.api.internal.dto.TransactionChannelMatchCommandDTO;
import com.scott.payment.payment.api.internal.dto.TransactionChannelMatchResultDTO;
import com.scott.payment.payment.api.internal.dto.TransactionMerchantApiResponseLogUpdateCommandDTO;
import com.scott.payment.component.core.json.JsonUtils;
import com.scott.payment.payment.config.ChannelMatchAbnormalProperties;
import com.scott.payment.payment.config.ChannelMatchRecoveryProperties;
import com.scott.payment.payment.domain.reconciliation.ChannelMatchAbnormalTypeEnum;
import com.scott.payment.payment.domain.state.PaymentProcessStageEnum;
import com.scott.payment.payment.domain.state.PaymentRiskDecisionEnum;
import com.scott.payment.payment.domain.state.PaymentTransactionStatusEnum;
import com.scott.payment.payment.domain.state.PaymentTransactionTypeEnum;
import com.scott.payment.payment.entity.TransactionChannelRequestDO;
import com.scott.payment.payment.entity.TransactionOperationDO;
import com.scott.payment.payment.entity.TransactionOrderDO;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.payment.service.ChannelMatchAbnormalService;
import com.scott.payment.payment.service.PaymentChannelInvokeService;
import com.scott.payment.payment.service.PaymentChannelRouteService;
import com.scott.payment.payment.service.TransactionChannelMatchResultTransactionService;
import com.scott.payment.payment.service.TransactionLifecycleEventService;
import com.scott.payment.payment.service.TransactionRecordService;
import com.scott.payment.payment.service.dto.ChannelTransactionStatusResolution;
import com.scott.payment.payment.service.dto.PaymentChannelInvokeResultDTO;
import com.scott.payment.payment.service.dto.PaymentPreparedChannelRequestDTO;
import com.scott.payment.payment.service.dto.PaymentRouteResultDTO;
import com.scott.payment.payment.service.dto.TransactionFollowUpRecordDTO;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 主动渠道查询勾兑测试，验证 BUG-VERIFY-001-001 05B 的渠道真实身份选择、恢复和 CAS 保护。
 */
class DefaultTransactionChannelMatchServiceTests {

    private static final LocalDateTime TRANSACTION_TIME = LocalDateTime.of(2026, 7, 23, 12, 0);

    @Test
    void shouldQueryWithRealChannelTransactionIdInsteadOfPlatformTransactionId() {
        InMemoryRecordService recordService = new InMemoryRecordService(pendingOperation());
        QueryCaptureInvokeService invokeService = new QueryCaptureInvokeService(ChannelTradeStatus.SUCCESS);
        CapturingMatchResultTransactionService resultTransactionService = new CapturingMatchResultTransactionService(recordService);

        TransactionChannelMatchResultDTO resultDTO = matchService(recordService, invokeService, resultTransactionService).matchDue(matchCommand());

        assertThat(resultDTO.getMatchedCount()).isEqualTo(1);
        assertThat(invokeService.queryInvokeCount()).isEqualTo(1);
        assertThat(invokeService.paymentInvokeCount()).isZero();
        assertThat(invokeService.lastRequest.getTransactionId()).isEqualTo("TX-PLATFORM-001");
        assertThat(invokeService.lastRequest.getChannelOrderNo()).isEqualTo("ORDER-MPGS-001");
        assertThat(invokeService.lastRequest.getChannelTransactionId()).isEqualTo("CH-MPGS-001");
        assertThat(invokeService.lastRequest.getChannelTransactionId()).isNotEqualTo("TX-PLATFORM-001");
        assertThat(recordService.completedStatus).isEqualTo(PaymentTransactionStatusEnum.SUCCESS.getCode());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"CMR-KNOWN", "CH-PREPARED"})
    void scottRefundQuerySelectsOneIdentifierAndDoesNotApplyMismatchedEvidence(String knownId) {
        TransactionOperationDO operation = pendingOperation();
        operation.setTransactionType("REFUND");
        operation.setChannelCode("SCOTT_CHANNEL_A");
        operation.setChannelOrderNo("SCOTT-ORDER");
        operation.setChannelTransactionId(knownId);
        TransactionChannelRequestDO request = originalRequest(operation);
        request.setChannelMerchantReference(operation.getTransactionId());
        InMemoryRecordService records = new InMemoryRecordService(operation, request);
        QueryCaptureInvokeService invoke = new QueryCaptureInvokeService(ChannelTradeStatus.SUCCESS);
        var result = matchService(records, invoke, new CapturingMatchResultTransactionService(records))
                .matchOne(operation.getTransactionId(), TRANSACTION_TIME);

        if (knownId.startsWith("CMR")) {
            assertThat(invoke.lastRequest.getExtension()).containsEntry("refundId", knownId)
                    .doesNotContainKey("merchantRefundNo");
        } else {
            assertThat(invoke.lastRequest.getExtension()).containsEntry("merchantRefundNo", operation.getTransactionId())
                    .doesNotContainKey("refundId");
        }
        assertThat(result.getPendingCount()).isEqualTo(1);
        assertThat(operation.getChannelTransactionId()).isEqualTo(knownId);
        assertThat(records.completeAttemptCount).isZero();
    }

    @Test
    void shouldKeepScottRefundPendingWhenQueryDoesNotConfirmMoney() {
        var operation = pendingOperation();
        operation.setTransactionType("REFUND");
        operation.setChannelCode("SCOTT_CHANNEL_A");
        operation.setChannelTransactionId("CMR-KNOWN");
        var records = new InMemoryRecordService(operation, originalRequest(operation));
        var invoke = new QueryCaptureInvokeService(ChannelTradeStatus.SUCCESS);
        var result = matchService(records, invoke, new CapturingMatchResultTransactionService(records))
                .matchOne(operation.getTransactionId(), TRANSACTION_TIME);
        assertThat(invoke.queryInvokeCount.get()).isOne();
        assertThat(result.getPendingCount()).isOne();
        assertThat(records.completeAttemptCount).isZero();
    }

    @Test
    void shouldCarryOriginalTransactionTypeIntoChannelQuery() {
        TransactionOperationDO operationDO = pendingOperation();
        operationDO.setTransactionType(PaymentTransactionTypeEnum.CAPTURE.getCode());
        InMemoryRecordService recordService = new InMemoryRecordService(operationDO);
        QueryCaptureInvokeService invokeService = new QueryCaptureInvokeService(ChannelTradeStatus.SUCCESS);
        CapturingMatchResultTransactionService resultTransactionService =
                new CapturingMatchResultTransactionService(recordService);

        matchService(recordService, invokeService, resultTransactionService).matchDue(matchCommand());

        assertThat(invokeService.lastRequest.getExtension())
                .containsEntry("originalTransactionType", PaymentTransactionTypeEnum.CAPTURE.getCode());
    }

    @Test
    void shouldRestoreOnlyTheOriginalMidFromReferenceWithoutCopyingCredentials() {
        var operation = pendingOperation();
        operation.setChannelId(101L);
        operation.setChannelMidConfigId(1001L);
        var route = PaymentRouteResultDTO.routed("MPGS");
        route.setChannelId(101L);
        route.setMidConfigId(1001L);
        route.setMidNo("MID-A");
        route.getMetadataValues().put("merchantId", "MERCHANT-A");
        route.getMetadataValues().put("password", "fixture-original");
        operation.setChannelRouteSnapshotJson(OriginalTransactionRouteResolver.store(route));
        assertThat(operation.getChannelRouteSnapshotJson()).doesNotContain("password", "fixture-original");
        var routes = mock(PaymentChannelRouteService.class);
        when(routes.restore("MPGS", 101L, 1001L, "MID-A")).thenReturn(route);
        route.getMetadataValues().put("password", "fixture-replaced");
        assertThat(OriginalTransactionRouteResolver.restore(routes, null, operation).getMetadataValues())
                .containsEntry("password", "fixture-replaced");
        route.getMetadataValues().put("merchantId", "MERCHANT-B");
        assertThatThrownBy(() -> OriginalTransactionRouteResolver.restore(routes, null, operation))
                .isInstanceOf(ServiceException.class);
        route.getMetadataValues().put("merchantId", "MERCHANT-A");
        route.setMidNo("MID-B");
        assertThatThrownBy(() -> OriginalTransactionRouteResolver.restore(routes, null, operation))
                .isInstanceOf(ServiceException.class);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"SCOTT_CHANNEL_A,merchant_id", "WPGJSON,worldpayMerchantCode",
            "WPGXML,merchantNo"})
    void shouldRejectChangedMerchantOnSameMid(String channel, String key) {
        var operation = pendingOperation();
        operation.setChannelCode(channel);
        operation.setChannelId(101L);
        operation.setChannelMidConfigId(1001L);
        var route = PaymentRouteResultDTO.routed(channel);
        route.setChannelId(101L);
        route.setMidConfigId(1001L);
        route.setMidNo("MID-A");
        route.getMetadataValues().put(key, "FIRST");
        operation.setChannelRouteSnapshotJson(OriginalTransactionRouteResolver.store(route));
        var routes = mock(PaymentChannelRouteService.class);
        when(routes.restore(channel, 101L, 1001L, "MID-A")).thenReturn(route);
        route.getMetadataValues().put(key, "SECOND");
        assertThatThrownBy(() -> OriginalTransactionRouteResolver.restore(routes, null, operation))
                .isInstanceOf(ServiceException.class);
    }

    @Test
    void shouldUseFrozenRouteSnapshotWhenCurrentMidWouldResolveDifferently() {
        TransactionOperationDO operationDO = pendingOperation();
        PaymentRouteResultDTO frozenRoute = PaymentRouteResultDTO.routed("MPGS");
        frozenRoute.setChannelId(101L);
        frozenRoute.setMidConfigId(1001L);
        frozenRoute.setMidNo("ORIGINAL-MID");
        frozenRoute.setRequestUrl("https://original.example");
        frozenRoute.getMetadataValues().put("apiKey", "original-key");
        operationDO.setChannelRouteSnapshotJson(JsonUtils.toJsonString(frozenRoute));
        InMemoryRecordService recordService = new InMemoryRecordService(operationDO);
        QueryCaptureInvokeService invokeService = new QueryCaptureInvokeService(ChannelTradeStatus.SUCCESS);
        CapturingMatchResultTransactionService resultTransactionService = new CapturingMatchResultTransactionService(recordService);

        TransactionChannelMatchResultDTO resultDTO = matchService(recordService, invokeService, resultTransactionService)
                .matchDue(matchCommand());

        assertThat(resultDTO.getMatchedCount()).isEqualTo(1);
        assertThat(invokeService.lastRoute.getRequestUrl()).isEqualTo("https://original.example");
        assertThat(invokeService.lastRoute.getMidNo()).isEqualTo("ORIGINAL-MID");
        assertThat(invokeService.lastRoute.getMetadataValues()).containsEntry("apiKey", "original-key");
    }

    @Test
    void shouldKeepCorruptedRouteSnapshotOutOfChannelQuery() {
        TransactionOperationDO operationDO = pendingOperation();
        operationDO.setChannelRouteSnapshotJson("{corrupted-route");
        InMemoryRecordService recordService = new InMemoryRecordService(operationDO);
        QueryCaptureInvokeService invokeService = new QueryCaptureInvokeService(ChannelTradeStatus.SUCCESS);
        CapturingMatchResultTransactionService resultTransactionService =
                new CapturingMatchResultTransactionService(recordService);

        TransactionChannelMatchResultDTO resultDTO = matchService(recordService, invokeService, resultTransactionService)
                .matchDue(matchCommand());

        assertThat(resultDTO.getFailedCount()).isEqualTo(1);
        assertThat(resultTransactionService.pendingCount).isEqualTo(1);
        assertThat(invokeService.queryInvokeCount()).isZero();
    }

    @Test
    void shouldLoadRootOrderBySourceTransactionIdForFollowUpChannelMatch() {
        TransactionRecordService recordService = mock(TransactionRecordService.class);
        TransactionLifecycleEventService lifecycleEventService = mock(TransactionLifecycleEventService.class);
        DefaultTransactionChannelMatchResultTransactionService resultTransactionService =
                new DefaultTransactionChannelMatchResultTransactionService(recordService, lifecycleEventService);
        LocalDateTime refundTime = LocalDateTime.of(2026, 9, 20, 16, 4, 59, 877_000_000);
        LocalDateTime paymentTime = LocalDateTime.of(2026, 9, 20, 15, 58, 53, 112_000_000);
        TransactionOperationDO refundOperation = new TransactionOperationDO();
        refundOperation.setTransactionId("REFUND-001");
        refundOperation.setOperationId("OP-001");
        refundOperation.setSourceTransactionId("PAYMENT-001");
        refundOperation.setMerchantId("MERCHANT-001");
        refundOperation.setMerchantOrderNo("ORDER-001");
        refundOperation.setTransactionType(PaymentTransactionTypeEnum.REFUND.getCode());
        refundOperation.setTransactionDateTime(refundTime);
        TransactionChannelRequestDO originalRequest = new TransactionChannelRequestDO();
        originalRequest.setRequestId("QUERY-001");
        TransactionOrderDO rootOrder = new TransactionOrderDO();
        rootOrder.setOperationId("OP-001");
        rootOrder.setTransactionDateTime(paymentTime);
        rootOrder.setTransactionStatus(PaymentTransactionStatusEnum.SUCCESS.getCode());
        when(recordService.findSourceOrderByTransactionId("PAYMENT-001")).thenReturn(rootOrder);
        when(recordService.completeByChannelCallback(
                eq(refundOperation), eq(rootOrder), eq("QUERY-001"),
                eq(PaymentTransactionStatusEnum.FAILED.getCode()), eq("CHANNEL_REQUEST_FAILED"),
                eq("Refund does not exist"), eq("REFUND_NOT_FOUND"), eq("REFUND_NOT_FOUND"),
                eq("Refund does not exist"))).thenReturn(true);
        ChannelTransactionStatusResolution resolution = new ChannelTransactionStatusResolution();
        resolution.setTargetStatus(PaymentTransactionStatusEnum.FAILED.getCode());
        resolution.setFailReasonCode("CHANNEL_REQUEST_FAILED");
        resolution.setFailReasonMessage("Refund does not exist");
        resolution.setChannelStatus("REFUND_NOT_FOUND");
        resolution.setChannelResponseCode("REFUND_NOT_FOUND");
        resolution.setChannelResponseMessage("Refund does not exist");
        PaymentChannelInvokeResultDTO invokeResult = new PaymentChannelInvokeResultDTO();
        invokeResult.setRequestId("QUERY-001");

        boolean completed = resultTransactionService.completeByQuery(
                refundOperation, originalRequest, invokeResult, resolution, refundTime);

        assertThat(completed).isTrue();
        verify(recordService).findSourceOrderByTransactionId("PAYMENT-001");
        verify(recordService, never()).findOrder(refundTime, "OP-001");
        verify(lifecycleEventService).saveStatusChanged(
                "REFUND-001", "OP-001", "MERCHANT-001", "ORDER-001",
                PaymentTransactionTypeEnum.REFUND.getCode(),
                PaymentTransactionStatusEnum.FAILED.getCode(), refundTime);
    }

    @Test
    void shouldNotQueryChannelBeforeOriginalFundsRequestWasSent() {
        TransactionOperationDO operationDO = pendingOperation();
        TransactionChannelRequestDO originalRequest = originalRequest(operationDO);
        originalRequest.setRequestStatus("INIT");
        originalRequest.setCreateTime(LocalDateTime.now());
        InMemoryRecordService recordService = new InMemoryRecordService(operationDO, originalRequest);
        QueryCaptureInvokeService invokeService = new QueryCaptureInvokeService(ChannelTradeStatus.SUCCESS);
        CapturingMatchResultTransactionService resultTransactionService =
                new CapturingMatchResultTransactionService(recordService);

        TransactionChannelMatchResultDTO resultDTO = matchService(
                recordService, invokeService, resultTransactionService).matchDue(matchCommand());

        assertThat(resultDTO.getPendingCount()).isEqualTo(1);
        assertThat(invokeService.queryInvokeCount()).isZero();
        assertThat(invokeService.paymentInvokeCount()).isZero();
        assertThat(recordService.completedStatus).isNull();
    }

    @Test
    void shouldNotQueryRecentSentRequestWhileSynchronousChannelCallIsInFlight() {
        TransactionOperationDO operationDO = pendingOperation();
        TransactionChannelRequestDO originalRequest = originalRequest(operationDO);
        originalRequest.setRequestStatus("SENT");
        originalRequest.setCreateTime(LocalDateTime.now());
        InMemoryRecordService recordService = new InMemoryRecordService(operationDO, originalRequest);
        QueryCaptureInvokeService invokeService = new QueryCaptureInvokeService(ChannelTradeStatus.SUCCESS);
        CapturingMatchResultTransactionService resultTransactionService =
                new CapturingMatchResultTransactionService(recordService);

        TransactionChannelMatchResultDTO resultDTO = matchService(
                recordService, invokeService, resultTransactionService).matchDue(matchCommand());

        assertThat(resultDTO.getPendingCount()).isEqualTo(1);
        assertThat(invokeService.queryInvokeCount()).isZero();
        assertThat(recordService.completedStatus).isNull();
    }

    @Test
    void shouldQueryStaleInitRequestWhenChannelIdentityAlreadyExists() {
        TransactionOperationDO operationDO = pendingOperation();
        TransactionChannelRequestDO originalRequest = originalRequest(operationDO);
        originalRequest.setRequestStatus("INIT");
        originalRequest.setCreateTime(LocalDateTime.now().minusMinutes(10));
        InMemoryRecordService recordService = new InMemoryRecordService(operationDO, originalRequest);
        QueryCaptureInvokeService invokeService = new QueryCaptureInvokeService(ChannelTradeStatus.SUCCESS);
        CapturingMatchResultTransactionService resultTransactionService =
                new CapturingMatchResultTransactionService(recordService);

        TransactionChannelMatchResultDTO resultDTO = matchService(
                recordService, invokeService, resultTransactionService).matchDue(matchCommand());

        assertThat(resultDTO.getMatchedCount()).isEqualTo(1);
        assertThat(invokeService.queryInvokeCount()).isEqualTo(1);
        assertThat(recordService.completedStatus).isEqualTo(PaymentTransactionStatusEnum.SUCCESS.getCode());
    }

    @Test
    void shouldSkipManualAndScheduledMpgsCheckoutQueryUntilFundsSubmission() {
        TransactionOperationDO operation = pendingOperation();
        operation.setRequestSource("HOSTED_CHECKOUT");
        TransactionChannelRequestDO request = originalRequest(operation);
        request.setRequestStatus("INIT");
        request.setCreateTime(LocalDateTime.now().minusMinutes(10));
        InMemoryRecordService records = new InMemoryRecordService(operation, request);
        QueryCaptureInvokeService invoke = new QueryCaptureInvokeService(ChannelTradeStatus.SUCCESS);
        var service = matchService(records, invoke, new CapturingMatchResultTransactionService(records));

        assertThat(service.matchDue(matchCommand()).getPendingCount()).isEqualTo(1);
        assertThat(service.matchOne(operation.getTransactionId(), TRANSACTION_TIME).getPendingCount()).isEqualTo(1);
        assertThat(invoke.queryInvokeCount()).isZero();
        assertThat(records.completedStatus).isNull();

        request.setRequestStatus("SENT");
        assertThat(service.matchDue(matchCommand()).getMatchedCount()).isEqualTo(1);
        assertThat(invoke.queryInvokeCount()).isEqualTo(1);
    }

    @Test
    void shouldQueryStaleSentRequestWhenSynchronousChannelCallDidNotFinish() {
        TransactionOperationDO operationDO = pendingOperation();
        TransactionChannelRequestDO originalRequest = originalRequest(operationDO);
        originalRequest.setRequestStatus("SENT");
        originalRequest.setCreateTime(LocalDateTime.now().minusMinutes(10));
        InMemoryRecordService recordService = new InMemoryRecordService(operationDO, originalRequest);
        QueryCaptureInvokeService invokeService = new QueryCaptureInvokeService(ChannelTradeStatus.SUCCESS);
        CapturingMatchResultTransactionService resultTransactionService =
                new CapturingMatchResultTransactionService(recordService);

        TransactionChannelMatchResultDTO resultDTO = matchService(
                recordService, invokeService, resultTransactionService).matchDue(matchCommand());

        assertThat(resultDTO.getMatchedCount()).isEqualTo(1);
        assertThat(invokeService.queryInvokeCount()).isEqualTo(1);
        assertThat(recordService.completedStatus).isEqualTo(PaymentTransactionStatusEnum.SUCCESS.getCode());
    }

    @Test
    void shouldRestoreMissingChannelTransactionIdFromOriginalChannelRequest() {
        TransactionOperationDO operationDO = pendingOperation();
        operationDO.setChannelTransactionId(null);
        TransactionChannelRequestDO originalRequest = originalRequest(operationDO);
        originalRequest.setChannelTransactionId("CH-MPGS-FROM-REQUEST");
        InMemoryRecordService recordService = new InMemoryRecordService(operationDO, originalRequest);
        QueryCaptureInvokeService invokeService = new QueryCaptureInvokeService(ChannelTradeStatus.SUCCESS);
        CapturingMatchResultTransactionService resultTransactionService = new CapturingMatchResultTransactionService(recordService);

        TransactionChannelMatchResultDTO resultDTO = matchService(recordService, invokeService, resultTransactionService).matchDue(matchCommand());

        assertThat(resultDTO.getMatchedCount()).isEqualTo(1);
        assertThat(invokeService.lastRequest.getChannelOrderNo()).isEqualTo("ORDER-MPGS-001");
        assertThat(invokeService.lastRequest.getChannelTransactionId()).isEqualTo("CH-MPGS-FROM-REQUEST");
        assertThat(recordService.originalRequestUpdatedCount).isEqualTo(1);
        assertThat(recordService.lastUpdatedOriginalRequest.getRequestId()).isEqualTo("CR-ORIGINAL-001");
    }

    @Test
    void shouldNotUseLocalRequestIdAsChannelIdentityWhenMpgsTransactionIdIsMissing() {
        TransactionOperationDO operationDO = pendingOperation();
        operationDO.setChannelOrderNo(null);
        operationDO.setChannelTransactionId(null);
        operationDO.setLastChannelMatchRequestId("CR-LOCAL-ONLY");
        TransactionChannelRequestDO originalRequest = originalRequest(operationDO);
        originalRequest.setChannelOrderNo(null);
        originalRequest.setChannelTransactionId(null);
        InMemoryRecordService recordService = new InMemoryRecordService(operationDO, originalRequest);
        QueryCaptureInvokeService invokeService = new QueryCaptureInvokeService(ChannelTradeStatus.SUCCESS);
        CapturingMatchResultTransactionService resultTransactionService = new CapturingMatchResultTransactionService(recordService);

        TransactionChannelMatchResultDTO resultDTO = matchService(recordService, invokeService, resultTransactionService).matchDue(matchCommand());

        assertThat(resultDTO.getFailedCount()).isEqualTo(1);
        assertThat(invokeService.queryInvokeCount()).isZero();
        assertThat(invokeService.paymentInvokeCount()).isZero();
        assertThat(resultTransactionService.pendingCount).isEqualTo(1);
        assertThat(recordService.lastMatchResult).isEqualTo("QUERY_IDENTITY_MISSING");
        assertThat(recordService.lastFailReason).contains("transactionId=TX-PLATFORM-001")
                .contains("requestId=CR-ORIGINAL-001")
                .contains("channelCode=MPGS")
                .contains("channelMidConfigId=1001");
    }

    @Test
    void shouldNotCallChannelWhenNoSupportedIdentityExists() {
        TransactionOperationDO operationDO = pendingOperation();
        operationDO.setChannelOrderNo(null);
        operationDO.setChannelTransactionId(null);
        InMemoryRecordService recordService = new InMemoryRecordService(operationDO, null);
        QueryCaptureInvokeService invokeService = new QueryCaptureInvokeService(ChannelTradeStatus.SUCCESS);
        CapturingMatchResultTransactionService resultTransactionService = new CapturingMatchResultTransactionService(recordService);

        TransactionChannelMatchResultDTO resultDTO = matchService(recordService, invokeService, resultTransactionService).matchDue(matchCommand());

        assertThat(resultDTO.getFailedCount()).isEqualTo(1);
        assertThat(invokeService.queryInvokeCount()).isZero();
        assertThat(invokeService.paymentInvokeCount()).isZero();
        assertThat(recordService.lastMatchResult).isEqualTo("QUERY_IDENTITY_MISSING");
        assertThat(recordService.lastNextMatchTime).isAfter(TRANSACTION_TIME);
    }

    @Test
    void shouldRecoverExplicitFailureButNotOverwriteSuccessTerminal() {
        InMemoryRecordService recordService = new InMemoryRecordService(pendingOperation());
        recordService.completeShouldSucceed = false;
        QueryCaptureInvokeService invokeService = new QueryCaptureInvokeService(ChannelTradeStatus.FAILED);
        CapturingMatchResultTransactionService resultTransactionService = new CapturingMatchResultTransactionService(recordService);

        TransactionChannelMatchResultDTO resultDTO = matchService(recordService, invokeService, resultTransactionService).matchDue(matchCommand());

        assertThat(resultDTO.getPendingCount()).isEqualTo(1);
        assertThat(recordService.completeAttemptCount).isEqualTo(1);
        assertThat(recordService.completedStatus).isNull();
        assertThat(recordService.originalRequestUpdatedCount).isEqualTo(1);
        assertThat(invokeService.queryInvokeCount()).isEqualTo(1);
    }

    @Test
    void shouldKeepRecoverableStateWhenQueryIsStillUnknown() {
        InMemoryRecordService recordService = new InMemoryRecordService(pendingOperation());
        QueryCaptureInvokeService invokeService = new QueryCaptureInvokeService(ChannelTradeStatus.PROCESSING);
        CapturingMatchResultTransactionService resultTransactionService = new CapturingMatchResultTransactionService(recordService);

        TransactionChannelMatchResultDTO resultDTO = matchService(recordService, invokeService, resultTransactionService).matchDue(matchCommand());

        assertThat(resultDTO.getPendingCount()).isEqualTo(1);
        assertThat(recordService.completeAttemptCount).isZero();
        assertThat(recordService.lastMatchResult).isEqualTo(PaymentTransactionStatusEnum.PROCESSING.getCode());
        assertThat(recordService.lastNextMatchTime).isNotNull();
        assertThat(invokeService.queryInvokeCount()).isEqualTo(1);
    }

    @Test
    void shouldMarkChannelMatchFailedAndCreateCaseAfterUnknownResultThreshold() {
        TransactionOperationDO operation = pendingOperation();
        operation.setChannelMatchCount(11);
        InMemoryRecordService recordService = new InMemoryRecordService(operation);
        QueryCaptureInvokeService invokeService = new QueryCaptureInvokeService(ChannelTradeStatus.PROCESSING);
        CapturingMatchResultTransactionService resultTransactionService =
                new CapturingMatchResultTransactionService(recordService);
        ChannelMatchAbnormalService abnormalService = mock(ChannelMatchAbnormalService.class);

        matchService(recordService, invokeService, resultTransactionService, abnormalService).matchDue(matchCommand());

        assertThat(recordService.lastMatchStatus).isEqualTo("FAILED");
        assertThat(recordService.completedStatus).isNull();
        verify(abnormalService).recordReviewRequired(
                eq(operation),
                eq(ChannelMatchAbnormalTypeEnum.QUERY_RESULT_UNKNOWN.getCode()),
                any(),
                any(),
                eq("CR-ORIGINAL-001"),
                any());
    }

    @Test
    void shouldCreateReviewCaseInsteadOfCompletingWhenChannelCurrencyDiffers() {
        TransactionOperationDO operation = pendingOperation();
        InMemoryRecordService recordService = new InMemoryRecordService(operation);
        QueryCaptureInvokeService invokeService = new QueryCaptureInvokeService(ChannelTradeStatus.SUCCESS)
                .withChannelMoney("EUR", new BigDecimal("12.34"));
        CapturingMatchResultTransactionService resultTransactionService =
                new CapturingMatchResultTransactionService(recordService);
        ChannelMatchAbnormalService abnormalService = mock(ChannelMatchAbnormalService.class);

        TransactionChannelMatchResultDTO resultDTO = matchService(
                recordService, invokeService, resultTransactionService, abnormalService).matchDue(matchCommand());

        assertThat(resultDTO.getFailedCount()).isEqualTo(1);
        assertThat(recordService.completeAttemptCount).isZero();
        assertThat(recordService.lastMatchStatus).isEqualTo("MISMATCHED");
        assertThat(recordService.lastMatchResult).isEqualTo(ChannelMatchAbnormalTypeEnum.CURRENCY_MISMATCH.getCode());
        verify(abnormalService).recordReviewRequired(
                eq(operation),
                eq(ChannelMatchAbnormalTypeEnum.CURRENCY_MISMATCH.getCode()),
                any(),
                eq(ChannelMatchAbnormalTypeEnum.CURRENCY_MISMATCH.getCode()),
                eq("CR-ORIGINAL-001"),
                any(ChannelPaymentResponse.class),
                any());
    }

    @Test
    void shouldCreateReviewCaseInsteadOfCompletingWhenChannelAmountDiffers() {
        TransactionOperationDO operation = pendingOperation();
        InMemoryRecordService recordService = new InMemoryRecordService(operation);
        QueryCaptureInvokeService invokeService = new QueryCaptureInvokeService(ChannelTradeStatus.SUCCESS)
                .withChannelMoney("USD", new BigDecimal("12.35"));
        CapturingMatchResultTransactionService resultTransactionService =
                new CapturingMatchResultTransactionService(recordService);
        ChannelMatchAbnormalService abnormalService = mock(ChannelMatchAbnormalService.class);

        TransactionChannelMatchResultDTO resultDTO = matchService(
                recordService, invokeService, resultTransactionService, abnormalService).matchDue(matchCommand());

        assertThat(resultDTO.getFailedCount()).isEqualTo(1);
        assertThat(recordService.completeAttemptCount).isZero();
        assertThat(recordService.lastMatchStatus).isEqualTo("MISMATCHED");
        assertThat(recordService.lastMatchResult).isEqualTo(ChannelMatchAbnormalTypeEnum.AMOUNT_MISMATCH.getCode());
        verify(abnormalService).recordReviewRequired(
                eq(operation),
                eq(ChannelMatchAbnormalTypeEnum.AMOUNT_MISMATCH.getCode()),
                any(),
                eq(ChannelMatchAbnormalTypeEnum.AMOUNT_MISMATCH.getCode()),
                eq("CR-ORIGINAL-001"),
                any(ChannelPaymentResponse.class),
                any());
    }

    @Test
    void shouldReduceQueryFrequencyForLongRunningUnknownTransactions() {
        LocalDateTime now = LocalDateTime.of(2026, 7, 29, 12, 0);
        TransactionOperationDO operationDO = pendingOperation();

        operationDO.setChannelMatchCount(12);
        assertThat(DefaultTransactionChannelMatchService.nextMatchTime(operationDO, now))
                .isEqualTo(now.plusHours(6));

        operationDO.setChannelMatchCount(48);
        assertThat(DefaultTransactionChannelMatchService.nextMatchTime(operationDO, now))
                .isEqualTo(now.plusHours(24));
    }

    @Test
    void shouldNotRescanTerminalTransactionForRepeatedScheduledMatch() {
        TransactionOperationDO scheduledOperation = pendingOperation();
        InMemoryRecordService recordService = new InMemoryRecordService(scheduledOperation) {
            @Override
            public List<TransactionOperationDO> listPendingChannelMatch(LocalDateTime transactionDateTime,
                                                                        String channelCode,
                                                                        LocalDateTime now,
                                                                        int limit) {
                if (PaymentTransactionStatusEnum.SUCCESS.getCode().equals(scheduledOperation.getTransactionStatus())
                        || PaymentTransactionStatusEnum.FAILED.getCode().equals(scheduledOperation.getTransactionStatus())) {
                    return List.of();
                }
                return super.listPendingChannelMatch(transactionDateTime, channelCode, now, limit);
            }
        };
        QueryCaptureInvokeService invokeService = new QueryCaptureInvokeService(ChannelTradeStatus.SUCCESS);
        CapturingMatchResultTransactionService resultTransactionService = new CapturingMatchResultTransactionService(recordService);
        DefaultTransactionChannelMatchService matchService = matchService(recordService, invokeService, resultTransactionService);

        TransactionChannelMatchResultDTO first = matchService.matchDue(matchCommand());
        TransactionChannelMatchResultDTO second = matchService.matchDue(matchCommand());

        assertThat(first.getMatchedCount()).isEqualTo(1);
        assertThat(second.getScannedCount()).isZero();
        assertThat(recordService.successfulTerminalCount).isEqualTo(1);
        assertThat(recordService.completeAttemptCount).isEqualTo(1);
        assertThat(invokeService.queryInvokeCount()).isEqualTo(1);
        assertThat(invokeService.paymentInvokeCount()).isZero();
    }

    /**
     * 主动查询异常只能保存稳定异常类型，禁止把渠道异常正文写入勾兑记录。
     */
    @Test
    void shouldPersistOnlyExceptionTypeWhenActiveQueryFails() {
        InMemoryRecordService recordService = new InMemoryRecordService(pendingOperation());
        QueryCaptureInvokeService invokeService = new QueryCaptureInvokeService(ChannelTradeStatus.SUCCESS)
                .withFailure(new IllegalStateException("secretKey=must-not-be-persisted"));
        CapturingMatchResultTransactionService resultTransactionService =
                new CapturingMatchResultTransactionService(recordService);

        TransactionChannelMatchResultDTO resultDTO = matchService(
                recordService, invokeService, resultTransactionService).matchDue(matchCommand());

        assertThat(resultDTO.getFailedCount()).isEqualTo(1);
        assertThat(recordService.lastMatchResult).isEqualTo("QUERY_EXCEPTION");
        assertThat(recordService.lastFailReason).isEqualTo("IllegalStateException");
    }

    @Test
    void matchOneShouldRejectNotRequiredAndMatchedStatusesBeforeChannelQuery() {
        for (String status : List.of("NOT_REQUIRED", "MATCHED")) {
            TransactionOperationDO operation = pendingOperation();
            operation.setChannelMatchStatus(status);
            InMemoryRecordService recordService = new InMemoryRecordService(operation);
            QueryCaptureInvokeService invokeService = new QueryCaptureInvokeService(ChannelTradeStatus.SUCCESS);

            assertThatThrownBy(() -> matchService(
                    recordService,
                    invokeService,
                    new CapturingMatchResultTransactionService(recordService))
                    .matchOne(operation.getTransactionId(), TRANSACTION_TIME))
                    .isInstanceOf(ServiceException.class)
                    .hasMessageContaining("does not allow requery");
            assertThat(invokeService.queryInvokeCount()).isZero();
        }
    }

    @Test
    void matchOneShouldOnlyMarkTerminalSummaryWhenPlatformAndChannelStatusesMatch() {
        TransactionOperationDO operation = pendingOperation();
        operation.setTransactionStatus(PaymentTransactionStatusEnum.SUCCESS.getCode());
        InMemoryRecordService recordService = new InMemoryRecordService(operation);
        QueryCaptureInvokeService invokeService = new QueryCaptureInvokeService(ChannelTradeStatus.SUCCESS);

        TransactionChannelMatchResultDTO result = matchService(
                recordService,
                invokeService,
                new CapturingMatchResultTransactionService(recordService))
                .matchOne(operation.getTransactionId(), TRANSACTION_TIME);

        assertThat(result.getMatchedCount()).isEqualTo(1);
        assertThat(recordService.lastMatchStatus).isEqualTo("MATCHED");
        assertThat(operation.getTransactionStatus()).isEqualTo(PaymentTransactionStatusEnum.SUCCESS.getCode());
        assertThat(recordService.completeAttemptCount).isZero();
    }

    @Test
    void matchOneShouldMarkMismatchWithoutOverwritingTerminalTransaction() {
        TransactionOperationDO operation = pendingOperation();
        operation.setTransactionStatus(PaymentTransactionStatusEnum.SUCCESS.getCode());
        InMemoryRecordService recordService = new InMemoryRecordService(operation);
        QueryCaptureInvokeService invokeService = new QueryCaptureInvokeService(ChannelTradeStatus.FAILED);

        TransactionChannelMatchResultDTO result = matchService(
                recordService,
                invokeService,
                new CapturingMatchResultTransactionService(recordService))
                .matchOne(operation.getTransactionId(), TRANSACTION_TIME);

        assertThat(result.getFailedCount()).isEqualTo(1);
        assertThat(recordService.lastMatchStatus).isEqualTo("MISMATCHED");
        assertThat(recordService.lastFailReason).isEqualTo(ChannelMatchAbnormalTypeEnum.STATUS_MISMATCH.getCode());
        assertThat(operation.getTransactionStatus()).isEqualTo(PaymentTransactionStatusEnum.SUCCESS.getCode());
        assertThat(recordService.completeAttemptCount).isZero();
    }

    @Test
    void matchOneShouldKeepTerminalTransactionWhenChannelQueryThrows() {
        TransactionOperationDO operation = pendingOperation();
        operation.setTransactionStatus(PaymentTransactionStatusEnum.FAILED.getCode());
        InMemoryRecordService recordService = new InMemoryRecordService(operation);
        QueryCaptureInvokeService invokeService = new QueryCaptureInvokeService(ChannelTradeStatus.SUCCESS)
                .withFailure(new IllegalStateException("sensitive-detail"));

        TransactionChannelMatchResultDTO result = matchService(
                recordService,
                invokeService,
                new CapturingMatchResultTransactionService(recordService))
                .matchOne(operation.getTransactionId(), TRANSACTION_TIME);

        assertThat(result.getFailedCount()).isEqualTo(1);
        assertThat(recordService.lastMatchStatus).isEqualTo("PENDING");
        assertThat(recordService.lastFailReason).isEqualTo("IllegalStateException");
        assertThat(operation.getTransactionStatus()).isEqualTo(PaymentTransactionStatusEnum.FAILED.getCode());
    }

    @Test
    void shouldLetCasKeepOnlyOneTerminalWhenCallbackAndQueryRace() {
        InMemoryRecordService recordService = new InMemoryRecordService(pendingOperation());
        recordService.operation.setTransactionStatus(PaymentTransactionStatusEnum.SUCCESS.getCode());
        recordService.terminalUpdateShouldSucceed = false;
        QueryCaptureInvokeService invokeService = new QueryCaptureInvokeService(ChannelTradeStatus.FAILED);
        CapturingMatchResultTransactionService resultTransactionService = new CapturingMatchResultTransactionService(recordService);

        TransactionChannelMatchResultDTO resultDTO = matchService(recordService, invokeService, resultTransactionService).matchDue(matchCommand());

        assertThat(resultDTO.getPendingCount()).isEqualTo(1);
        assertThat(recordService.completedStatus).isNull();
        assertThat(recordService.operation.getTransactionStatus()).isEqualTo(PaymentTransactionStatusEnum.SUCCESS.getCode());
        assertThat(invokeService.paymentInvokeCount()).isZero();
    }

    @Test
    void shouldUseIndependentTransactionForActiveQueryResultPersistence() throws NoSuchMethodException {
        Method completeMethod = DefaultTransactionChannelMatchResultTransactionService.class.getMethod(
                "completeByQuery",
                TransactionOperationDO.class,
                TransactionChannelRequestDO.class,
                PaymentChannelInvokeResultDTO.class,
                ChannelTransactionStatusResolution.class,
                LocalDateTime.class);
        Method pendingMethod = DefaultTransactionChannelMatchResultTransactionService.class.getMethod(
                "markPendingByQuery",
                TransactionOperationDO.class,
                TransactionChannelRequestDO.class,
                PaymentChannelInvokeResultDTO.class,
                String.class,
                LocalDateTime.class,
                LocalDateTime.class,
                String.class);

        assertRequiresNew(completeMethod);
        assertRequiresNew(pendingMethod);
    }

    private void assertRequiresNew(Method method) {
        Transactional transactional = method.getAnnotation(Transactional.class);
        assertThat(transactional).isNotNull();
        assertThat(transactional.propagation()).isEqualTo(Propagation.REQUIRES_NEW);
        assertThat(transactional.rollbackFor()).contains(Exception.class);
    }

    private DefaultTransactionChannelMatchService matchService(InMemoryRecordService recordService,
                                                               QueryCaptureInvokeService invokeService,
                                                               TransactionChannelMatchResultTransactionService resultTransactionService) {
        return new DefaultTransactionChannelMatchService(
                recordService,
                invokeService,
                resultTransactionService,
                restoreRouteService(),
                new DefaultChannelTransactionStatusResolver());
    }

    @SuppressWarnings("unchecked")
    private DefaultTransactionChannelMatchService matchService(
            InMemoryRecordService recordService,
            QueryCaptureInvokeService invokeService,
            TransactionChannelMatchResultTransactionService resultTransactionService,
            ChannelMatchAbnormalService abnormalService) {
        ChannelMatchAbnormalProperties properties = new ChannelMatchAbnormalProperties();
        properties.setEnabled(true);
        ObjectProvider<ChannelMatchAbnormalService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(abnormalService);
        return new DefaultTransactionChannelMatchService(
                recordService,
                invokeService,
                resultTransactionService,
                restoreRouteService(),
                new DefaultChannelTransactionStatusResolver(),
                properties,
                new ChannelMatchRecoveryProperties(),
                provider);
    }

    private TransactionChannelMatchCommandDTO matchCommand() {
        TransactionChannelMatchCommandDTO commandDTO = new TransactionChannelMatchCommandDTO();
        commandDTO.setTransactionDateTime(TRANSACTION_TIME);
        commandDTO.setChannelCode("MPGS");
        commandDTO.setLimit(10);
        return commandDTO;
    }

    private PaymentChannelRouteService restoreRouteService() {
        return new PaymentChannelRouteService() {
            @Override
            public PaymentRouteResultDTO route(PaymentCreateCommandDTO commandDTO) {
                return PaymentRouteResultDTO.routed("MPGS");
            }

            @Override
            public PaymentRouteResultDTO restore(String channelCode, Long channelId, Long midConfigId, String fallbackMidNo) {
                PaymentRouteResultDTO routeResultDTO = PaymentRouteResultDTO.routed(channelCode);
                routeResultDTO.setChannelId(channelId);
                routeResultDTO.setMidConfigId(midConfigId);
                routeResultDTO.setMidNo(fallbackMidNo);
                return routeResultDTO;
            }
        };
    }

    private TransactionOperationDO pendingOperation() {
        TransactionOperationDO operationDO = new TransactionOperationDO();
        operationDO.setId(1L);
        operationDO.setOperationId("OP-001");
        operationDO.setTransactionId("TX-PLATFORM-001");
        operationDO.setSourceTransactionId("SRC-PLATFORM-001");
        operationDO.setMerchantId("200001");
        operationDO.setMerchantOrderNo("M-ORDER-001");
        operationDO.setMerchantOperationNo("M-ACTION-001");
        operationDO.setTransactionType(PaymentTransactionTypeEnum.PAYMENT.getCode());
        operationDO.setTransactionStatus(PaymentTransactionStatusEnum.PROCESSING.getCode());
        operationDO.setProcessStage(PaymentProcessStageEnum.CHANNEL_PROCESSING.getCode());
        operationDO.setTransactionAmount(new BigDecimal("12.34"));
        operationDO.setTransactionCurrency("USD");
        operationDO.setChannelId(101L);
        operationDO.setChannelCode("MPGS");
        operationDO.setChannelMidConfigId(1001L);
        operationDO.setChannelTerminalId("MID-001");
        operationDO.setChannelOrderNo("ORDER-MPGS-001");
        operationDO.setChannelTransactionId("CH-MPGS-001");
        operationDO.setChannelMatchCount(0);
        operationDO.setChannelMatchStatus("PENDING");
        operationDO.setLastChannelMatchRequestId("CR-ORIGINAL-001");
        operationDO.setTransactionDateTime(TRANSACTION_TIME);
        operationDO.setVersion(0);
        return operationDO;
    }

    private TransactionChannelRequestDO originalRequest(TransactionOperationDO operationDO) {
        TransactionChannelRequestDO requestDO = new TransactionChannelRequestDO();
        requestDO.setRequestId("CR-ORIGINAL-001");
        requestDO.setTransactionId(operationDO.getTransactionId());
        requestDO.setOperationId(operationDO.getOperationId());
        requestDO.setChannelCode(operationDO.getChannelCode());
        requestDO.setChannelOrderNo(operationDO.getChannelOrderNo());
        requestDO.setChannelTransactionId(operationDO.getChannelTransactionId());
        requestDO.setRequestStatus("TIMEOUT");
        requestDO.setPlatformResultCode(PaymentTransactionStatusEnum.PROCESSING.getCode());
        requestDO.setChannelMatchFlag(0);
        requestDO.setTransactionDateTime(operationDO.getTransactionDateTime());
        requestDO.setVersion(0);
        return requestDO;
    }

    private static class QueryCaptureInvokeService implements PaymentChannelInvokeService {

        private final ChannelTradeStatus queryStatus;

        private final AtomicInteger queryInvokeCount = new AtomicInteger();

        private final AtomicInteger paymentInvokeCount = new AtomicInteger();

        private ChannelPaymentRequest lastRequest;
        private PaymentRouteResultDTO lastRoute;
        private String channelCurrency;
        private BigDecimal channelAmount;
        private RuntimeException failure;

        private QueryCaptureInvokeService(ChannelTradeStatus queryStatus) {
            this.queryStatus = queryStatus;
        }

        private QueryCaptureInvokeService withChannelMoney(String currency, BigDecimal amount) {
            this.channelCurrency = currency;
            this.channelAmount = amount;
            return this;
        }

        private QueryCaptureInvokeService withFailure(RuntimeException failure) {
            this.failure = failure;
            return this;
        }

        /**
         * 禁止主动查询退化为普通支付调用；若该重载被调用则立即使测试失败。
         */
        @Override
        public PaymentChannelInvokeResultDTO invoke(PaymentCreateCommandDTO commandDTO,
                                                    PaymentRouteResultDTO routeResult,
                                                    String operationId,
                                                    String transactionId,
                                                    String channelOrderNo) {
            paymentInvokeCount.incrementAndGet();
            throw new AssertionError("active query must use prepared channel identity");
        }

        /**
         * 捕获已持久化的渠道标识，并按预设查询状态构造确定性的渠道响应。
         */
        @Override
        public PaymentChannelInvokeResultDTO invoke(PaymentCreateCommandDTO commandDTO,
                                                    PaymentRouteResultDTO routeResult,
                                                    String operationId,
                                                    String transactionId,
                                                    PaymentPreparedChannelRequestDTO preparedChannelRequest) {
            queryInvokeCount.incrementAndGet();
            lastRoute = routeResult;
            if (failure != null) {
                throw failure;
            }
            ChannelPaymentRequest request = new ChannelPaymentRequest();
            request.setChannelCode(routeResult.getChannelCode());
            request.setOperationId(operationId);
            request.setTransactionId(transactionId);
            request.setChannelOrderNo(preparedChannelRequest.getChannelOrderNo());
            request.setChannelTransactionId(preparedChannelRequest.getChannelTransactionId());
            request.setTransactionType(commandDTO.getTransactionType());
            request.setAmount(commandDTO.getTransactionAmount());
            request.setCurrency(commandDTO.getTransactionCurrency());
            request.getExtension().putAll(preparedChannelRequest.getExtension());
            lastRequest = request;
            ChannelPaymentResponse response = new ChannelPaymentResponse();
            response.setChannelCode(routeResult.getChannelCode());
            response.setChannelOrderNo(preparedChannelRequest.getChannelOrderNo());
            response.setChannelTransactionId(preparedChannelRequest.getChannelTransactionId());
            response.setChannelTradeStatus(queryStatus.getCode());
            response.setRawChannelStatus(queryStatus.getCode());
            response.setChannelResponseCode(queryStatus == ChannelTradeStatus.SUCCESS ? "00" : "05");
            response.setChannelResponseMessage(queryStatus == ChannelTradeStatus.SUCCESS ? "Approved by query" : "Query not successful");
            response.setChannelCurrency(channelCurrency);
            response.setChannelAmount(channelAmount);
            PaymentChannelInvokeResultDTO resultDTO = new PaymentChannelInvokeResultDTO();
            resultDTO.setRequestId(preparedChannelRequest.getRequestId());
            resultDTO.setRequestStatus("SUCCESS");
            resultDTO.setChannelRequest(request);
            resultDTO.setChannelResponse(response);
            resultDTO.setRequestStartTime(LocalDateTime.now());
            resultDTO.setResponseTime(LocalDateTime.now());
            resultDTO.setDurationMillis(10);
            resultDTO.setHttpMethod("GET");
            resultDTO.setRequestScene("RETRIEVE");
            return resultDTO;
        }

        /**
         * 仅当原渠道订单号和渠道交易号均存在时允许主动查询。
         */
        @Override
        public boolean supportsQueryReference(PaymentCreateCommandDTO commandDTO,
                                              PaymentRouteResultDTO routeResult,
                                              String operationId,
                                              String transactionId,
                                              PaymentPreparedChannelRequestDTO preparedChannelRequest) {
            return preparedChannelRequest != null
                    && org.springframework.util.StringUtils.hasText(preparedChannelRequest.getChannelOrderNo())
                    && org.springframework.util.StringUtils.hasText(preparedChannelRequest.getChannelTransactionId());
        }

        private int queryInvokeCount() {
            return queryInvokeCount.get();
        }

        private int paymentInvokeCount() {
            return paymentInvokeCount.get();
        }
    }

    private static class CapturingMatchResultTransactionService implements TransactionChannelMatchResultTransactionService {

        private final TransactionRecordService recordService;

        private int pendingCount;

        private CapturingMatchResultTransactionService(TransactionRecordService recordService) {
            this.recordService = recordService;
        }

        /**
         * 将查询终态写入原请求并委托内存仓储执行终态 CAS，供用例观察竞态结果。
         */
        @Override
        public boolean completeByQuery(TransactionOperationDO operationDO,
                                       TransactionChannelRequestDO originalRequestDO,
                                       PaymentChannelInvokeResultDTO invokeResultDTO,
                                       ChannelTransactionStatusResolution resolution,
                                       LocalDateTime matchTime) {
            recordService.updateOriginalChannelRequestByQuery(operationDO,
                    originalRequestDO,
                    invokeResultDTO,
                    resolution.getTargetStatus(),
                    resolution.getFailReasonCode());
            return recordService.completeByChannelCallback(
                    operationDO,
                    ((InMemoryRecordService) recordService).order,
                    originalRequestDO == null ? null : originalRequestDO.getRequestId(),
                    resolution.getTargetStatus(),
                    resolution.getFailReasonCode(),
                    resolution.getFailReasonMessage(),
                    resolution.getChannelStatus(),
                    resolution.getChannelResponseCode(),
                    resolution.getChannelResponseMessage());
        }

        @Override
        public boolean updateTerminalByQuery(TransactionOperationDO operationDO,
                                             TransactionChannelRequestDO originalRequestDO,
                                             PaymentChannelInvokeResultDTO invokeResultDTO,
                                             String matchStatus,
                                             String matchResult,
                                             LocalDateTime matchTime,
                                             String failReason) {
            recordService.updateOriginalChannelRequestByQuery(
                    operationDO, originalRequestDO, invokeResultDTO, matchResult, failReason);
            return recordService.updateTerminalChannelMatch(
                    operationDO,
                    matchStatus,
                    matchResult,
                    originalRequestDO == null ? null : originalRequestDO.getRequestId(),
                    matchTime,
                    null,
                    failReason);
        }

        /**
         * 记录一次仍待匹配的查询，并保存下次匹配时间及失败原因。
         */
        @Override
        public boolean markPendingByQuery(TransactionOperationDO operationDO,
                                          TransactionChannelRequestDO originalRequestDO,
                                          PaymentChannelInvokeResultDTO invokeResultDTO,
                                          String matchResult,
                                          LocalDateTime matchTime,
                                          LocalDateTime nextMatchTime,
                                          String failReason) {
            pendingCount++;
            recordService.updateOriginalChannelRequestByQuery(operationDO,
                    originalRequestDO,
                    invokeResultDTO,
                    matchResult,
                    failReason);
            if (isTerminal(operationDO)) {
                return recordService.updateTerminalChannelMatch(
                        operationDO,
                        "PENDING",
                        matchResult,
                        originalRequestDO == null ? null : originalRequestDO.getRequestId(),
                        matchTime,
                        nextMatchTime,
                        failReason);
            }
            return recordService.updateChannelMatch(
                    operationDO,
                    "PENDING",
                    matchResult,
                    originalRequestDO == null ? null : originalRequestDO.getRequestId(),
                    matchTime,
                    nextMatchTime,
                    failReason);
        }

        @Override
        public boolean markPendingByQuery(TransactionOperationDO operationDO,
                                          TransactionChannelRequestDO originalRequestDO,
                                          PaymentChannelInvokeResultDTO invokeResultDTO,
                                          String matchStatus,
                                          String matchResult,
                                          LocalDateTime matchTime,
                                          LocalDateTime nextMatchTime,
                                          String failReason) {
            pendingCount++;
            recordService.updateOriginalChannelRequestByQuery(operationDO,
                    originalRequestDO,
                    invokeResultDTO,
                    matchResult,
                    failReason);
            if (isTerminal(operationDO)) {
                return recordService.updateTerminalChannelMatch(
                        operationDO,
                        matchStatus,
                        matchResult,
                        originalRequestDO == null ? null : originalRequestDO.getRequestId(),
                        matchTime,
                        nextMatchTime,
                        failReason);
            }
            return recordService.updateChannelMatch(
                    operationDO,
                    matchStatus,
                    matchResult,
                    originalRequestDO == null ? null : originalRequestDO.getRequestId(),
                    matchTime,
                    nextMatchTime,
                    failReason);
        }

        private boolean isTerminal(TransactionOperationDO operationDO) {
            return PaymentTransactionStatusEnum.SUCCESS.getCode().equals(operationDO.getTransactionStatus())
                    || PaymentTransactionStatusEnum.FAILED.getCode().equals(operationDO.getTransactionStatus());
        }
    }

    private class InMemoryRecordService implements TransactionRecordService {

        private final TransactionOperationDO operation;

        private final TransactionOrderDO order = new TransactionOrderDO();

        private TransactionChannelRequestDO originalRequest;

        private int completeAttemptCount;

        private int successfulTerminalCount;

        private int originalRequestUpdatedCount;

        private boolean completeShouldSucceed = true;

        private boolean terminalUpdateShouldSucceed = true;

        private String completedStatus;

        private String lastMatchResult;

        /**
         * 最近一次写入的渠道勾兑状态。
         */
        private String lastMatchStatus;

        private String lastFailReason;

        private LocalDateTime lastNextMatchTime;

        private TransactionChannelRequestDO lastUpdatedOriginalRequest;

        private InMemoryRecordService(TransactionOperationDO operation) {
            this(operation, originalRequest(operation));
        }

        private InMemoryRecordService(TransactionOperationDO operation, TransactionChannelRequestDO originalRequest) {
            this.operation = operation;
            this.originalRequest = originalRequest;
            order.setOperationId(operation.getOperationId());
            order.setRootTransactionId(operation.getTransactionId());
            order.setLatestTransactionId(operation.getTransactionId());
            order.setMerchantId(operation.getMerchantId());
            order.setMerchantOrderNo(operation.getMerchantOrderNo());
            order.setTransactionStatus(operation.getTransactionStatus());
            order.setTransactionAmount(operation.getTransactionAmount());
            order.setTransactionCurrency(operation.getTransactionCurrency());
            order.setCurrencyExponent(2);
            order.setTransactionDateTime(operation.getTransactionDateTime());
            order.setVersion(0);
        }

        /**
         * 当前用例不创建初始交易；保留空实现以隔离渠道匹配恢复路径。
         */
        @Override
        public void recordInitialTransaction(PaymentCreateCommandDTO commandDTO,
                                             PaymentRouteResultDTO routeResultDTO,
                                             PaymentChannelInvokeResultDTO channelInvokeResultDTO,
                                             PaymentCreateResultDTO resultDTO,
                                             PaymentRiskDecisionEnum riskDecisionEnum,
                                             int currencyExponent) {
        }

        /**
         * 当前用例不补写初始渠道结果；调用该方法不会改变预置交易事实。
         */
        @Override
        public void completeInitialChannelResult(PaymentCreateCommandDTO commandDTO,
                                                 PaymentRouteResultDTO routeResultDTO,
                                                 PaymentChannelInvokeResultDTO channelInvokeResultDTO,
                                                 PaymentCreateResultDTO resultDTO,
                                                 PaymentRiskDecisionEnum riskDecisionEnum,
                                                 int currencyExponent) {
        }

        /**
         * 返回预置主单，使匹配服务在固定交易快照上执行状态判断。
         */
        @Override
        public TransactionOrderDO findOrder(LocalDateTime transactionDateTime, String operationId) {
            return order;
        }

        /**
         * 返回预置源主单，忽略查询参数以保持测试夹具确定性。
         */
        @Override
        public TransactionOrderDO findSourceOrderByTransactionId(String sourceTransactionId) {
            return order;
        }

        /**
         * 返回同一预置主单，模拟已在数据库事务内取得行锁。
         */
        @Override
        public TransactionOrderDO lockOrder(LocalDateTime transactionDateTime, String operationId) {
            return order;
        }

        /**
         * 返回预置源动作单，供渠道匹配恢复逻辑读取原交易事实。
         */
        @Override
        public TransactionOperationDO findSourceOperationByTransactionId(String sourceTransactionId) {
            return operation;
        }

        /**
         * 返回唯一预置动作单，模拟商户订单维度的数据库查询结果。
         */
        @Override
        public List<TransactionOperationDO> findOperationsByMerchantOrder(String merchantId,
                                                                          String merchantOrderNo,
                                                                          String transactionId,
                                                                          LocalDateTime transactionDateTime,
                                                                          LocalDateTime rootTransactionDateTime) {
            return List.of(operation);
        }

        /**
         * 返回唯一预置初始动作单，避免测试依赖真实分表查询。
         */
        @Override
        public List<TransactionOperationDO> findInitialOperationsByMerchantOrder(String merchantId, String merchantOrderNo) {
            return List.of(operation);
        }

        /**
         * 固定返回无在途请款，隔离与当前渠道匹配用例无关的额度校验。
         */
        @Override
        public List<TransactionOperationDO> findNonTerminalCaptures(String merchantId,
                                                                    String operationId,
                                                                    String sourceTransactionId,
                                                                    LocalDateTime beginTime,
                                                                    LocalDateTime endTime) {
            return List.of();
        }

        /**
         * 通过预置记录模拟渠道标识反查命中。
         */
        @Override
        public TransactionOperationDO findOperationByChannelTransaction(
            String channelCode, String channelOrderNo, String channelTransactionId) {
            return operation;
        }

        /**
         * 返回唯一预置待匹配动作单，模拟调度任务的一批扫描结果。
         */
        @Override
        public List<TransactionOperationDO> listPendingChannelMatch(LocalDateTime transactionDateTime,
                                                                    String channelCode,
                                                                    LocalDateTime now,
                                                                    int limit) {
            return List.of(operation);
        }

        /**
         * 返回预置的原渠道请求，确保主动查询复用已落库的渠道标识。
         */
        @Override
        public TransactionChannelRequestDO findOriginalChannelRequestForQuery(TransactionOperationDO operationDO) {
            return originalRequest;
        }

        /**
         * 当前恢复用例不创建后续交易；保留空实现以限制测试观察范围。
         */
        @Override
        public void recordFollowUpTransaction(TransactionFollowUpRecordDTO recordDTO) {
        }

        /**
         * 模拟终态 CAS：终态记录或预设冲突返回失败，仅首次成功推进时记录目标状态。
         */
        @Override
        public boolean completeByChannelCallback(TransactionOperationDO operationDO,
                                                 TransactionOrderDO orderDO,
                                                 String callbackId,
                                                 String targetTransactionStatus,
                                                 String failReasonCode,
                                                 String failReasonMessage,
                                                 String channelStatus,
                                                 String channelResponseCode,
                                                 String channelResponseMessage) {
            completeAttemptCount++;
            if (PaymentTransactionStatusEnum.SUCCESS.getCode().equals(operation.getTransactionStatus())
                    || PaymentTransactionStatusEnum.FAILED.getCode().equals(operation.getTransactionStatus())) {
                return false;
            }
            if (!completeShouldSucceed) {
                operation.setTransactionStatus(PaymentTransactionStatusEnum.SUCCESS.getCode());
                return false;
            }
            completedStatus = targetTransactionStatus;
            operation.setTransactionStatus(targetTransactionStatus);
            successfulTerminalCount++;
            return true;
        }

        /**
         * 模拟渠道勾兑 CAS 更新并记录本次匹配事实。
         * <p>
         * 状态或配置变更必须通过 支付核心服务 既有权限、版本和状态流转校验。
         * </p>
         * @param operationDO 待更新的测试动作单
         * @param matchStatus 状态编码，取值必须来自对应枚举、字典或渠道协议
         * @param matchResult 渠道勾兑结果
         * @param requestId 本次渠道查询请求号
         * @param matchTime 时间值，使用系统约定时区或调用方传入的业务时区解释
         * @param nextMatchTime 时间值，使用系统约定时区或调用方传入的业务时区解释
         * @param failReason 勾兑失败原因
         * @return 写入、更新或删除后的处理结果
         */
        @Override
        public boolean updateChannelMatch(TransactionOperationDO operationDO,
                                          String matchStatus,
                                          String matchResult,
                                          String requestId,
                                          LocalDateTime matchTime,
                                          LocalDateTime nextMatchTime,
                                          String failReason) {
            if (PaymentTransactionStatusEnum.SUCCESS.getCode().equals(operation.getTransactionStatus())
                    || PaymentTransactionStatusEnum.FAILED.getCode().equals(operation.getTransactionStatus())) {
                return false;
            }
            lastMatchStatus = matchStatus;
            lastMatchResult = matchResult;
            lastFailReason = failReason;
            lastNextMatchTime = nextMatchTime;
            return true;
        }

        @Override
        public boolean updateTerminalChannelMatch(TransactionOperationDO operationDO,
                                                  String matchStatus,
                                                  String matchResult,
                                                  String requestId,
                                                  LocalDateTime matchTime,
                                                  LocalDateTime nextMatchTime,
                                                  String failReason) {
            if (!terminalUpdateShouldSucceed
                    || !(PaymentTransactionStatusEnum.SUCCESS.getCode().equals(operation.getTransactionStatus())
                    || PaymentTransactionStatusEnum.FAILED.getCode().equals(operation.getTransactionStatus()))) {
                return false;
            }
            lastMatchStatus = matchStatus;
            lastMatchResult = matchResult;
            lastFailReason = failReason;
            lastNextMatchTime = nextMatchTime;
            operation.setChannelMatchStatus(matchStatus);
            operation.setVersion(operation.getVersion() + 1);
            return true;
        }

        /**
         * 捕获原渠道请求的查询结果，同时保持已成功的平台结果不可被非成功结果覆盖。
         */
        @Override
        public boolean updateOriginalChannelRequestByQuery(TransactionOperationDO operationDO,
                                                           TransactionChannelRequestDO originalRequestDO,
                                                           PaymentChannelInvokeResultDTO invokeResultDTO,
                                                           String platformResultCode,
                                                           String failReason) {
            if (originalRequestDO == null) {
                return true;
            }
            originalRequestUpdatedCount++;
            lastUpdatedOriginalRequest = originalRequestDO;
            if (PaymentTransactionStatusEnum.SUCCESS.getCode().equals(originalRequestDO.getPlatformResultCode())
                    && !PaymentTransactionStatusEnum.SUCCESS.getCode().equals(platformResultCode)) {
                return true;
            }
            originalRequestDO.setPlatformResultCode(platformResultCode);
            originalRequestDO.setPlatformFailReason(failReason);
            if (invokeResultDTO != null && invokeResultDTO.getChannelResponse() != null) {
                originalRequestDO.setChannelTransactionId(invokeResultDTO.getChannelResponse().getChannelTransactionId());
                originalRequestDO.setChannelStatus(invokeResultDTO.getChannelResponse().getRawChannelStatus());
            }
            return true;
        }

        /**
         * 固定返回响应日志更新成功；当前用例不检查日志表持久化细节。
         */
        @Override
        public boolean updateMerchantApiResponseLog(TransactionMerchantApiResponseLogUpdateCommandDTO commandDTO) {
            return true;
        }
    }
}
