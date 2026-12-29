package com.scott.payment.payment.service.impl;

import com.scott.payment.component.core.iso.IsoCountryInfo;
import com.scott.payment.component.core.iso.IsoCurrencyInfo;
import com.scott.payment.component.core.iso.IsoCurrencyPresentationInfo;
import com.scott.payment.component.core.openapi.result.OpenApiResultCode;
import com.scott.payment.component.core.json.JsonUtils;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.db.iso.service.IsoDictionaryService;
import com.scott.payment.component.mq.constant.MqTag;
import com.scott.payment.component.mq.constant.MqTopic;
import com.scott.payment.component.mq.message.ExchangeRateUsageMessage;
import com.scott.payment.component.redis.lock.DistributedLockBusyException;
import com.scott.payment.component.redis.lock.DistributedLockExecution;
import com.scott.payment.component.redis.lock.DistributedLockService;
import com.scott.payment.channel.payment.dto.request.ChannelPaymentRequest;
import com.scott.payment.channel.payment.dto.response.ChannelPaymentResponse;
import com.scott.payment.channel.payment.enums.ChannelTradeStatus;
import com.scott.payment.channel.payment.exception.ChannelResponseException;
import com.scott.payment.channel.payment.executor.PaymentChannelExecutor;
import com.scott.payment.payment.api.internal.dto.PaymentCreateCommandDTO;
import com.scott.payment.payment.api.internal.dto.PaymentCreateResultDTO;
import com.scott.payment.payment.api.internal.dto.PaymentQueryResultDTO;
import com.scott.payment.payment.api.internal.dto.TransactionMerchantApiResponseLogUpdateCommandDTO;
import com.scott.payment.payment.entity.TransactionChannelRequestDO;
import com.scott.payment.payment.entity.TransactionEventOutboxDO;
import com.scott.payment.payment.entity.TransactionIdempotencyDO;
import com.scott.payment.payment.entity.TransactionOperationDO;
import com.scott.payment.payment.domain.state.PaymentProcessStageEnum;
import com.scott.payment.payment.domain.state.PaymentFailureReasonEnum;
import com.scott.payment.payment.domain.state.PaymentPendingReasonEnum;
import com.scott.payment.payment.domain.state.PaymentRiskDecisionEnum;
import com.scott.payment.payment.domain.state.PaymentTransactionStatusEnum;
import com.scott.payment.payment.domain.state.PaymentTransactionTypeEnum;
import com.scott.payment.payment.domain.state.DefaultTransactionStateMachineService;
import com.scott.payment.payment.entity.TransactionOrderDO;
import com.scott.payment.payment.service.PaymentChannelInvokeService;
import com.scott.payment.payment.service.PaymentChannelRouteService;
import com.scott.payment.payment.service.PaymentExchangeRateService;
import com.scott.payment.payment.service.PaymentRiskInvokeService;
import com.scott.payment.payment.service.PaymentTransactionPreparationService;
import com.scott.payment.payment.service.TransactionEventOutboxService;
import com.scott.payment.payment.service.TransactionIdempotencyService;
import com.scott.payment.payment.service.TransactionRecordService;
import com.scott.payment.payment.service.capability.OpenApiAdmissionAttemptRecorder;
import com.scott.payment.payment.service.capability.PaymentAdmissionRejectedException;
import com.scott.payment.payment.service.dto.PaymentPreparedChannelRequestDTO;
import com.scott.payment.payment.service.dto.PaymentRiskDecisionDTO;
import com.scott.payment.payment.service.dto.PaymentChannelInvokeResultDTO;
import com.scott.payment.payment.service.dto.PaymentExchangeRateDTO;
import com.scott.payment.payment.service.dto.PaymentInitialPreparationResultDTO;
import com.scott.payment.payment.service.dto.PaymentRouteResultDTO;
import com.scott.payment.payment.service.dto.TransactionFollowUpRecordDTO;
import com.scott.payment.payment.service.impl.DefaultPaymentChannelInvokeService.PaymentChannelInvokeException;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 收单交易服务单元测试，验证创建授权交易时的幂等、风控短路、渠道路由和渠道响应状态映射。
 */
@Slf4j
class PaymentTransactionServiceImplTests {

    @Test
    void busyOriginalActionOnlyReplaysTheSameFingerprintAndRetainsItsOriginalPartition() {
        String actionKey = "200001:AUTH202607120001:PAYMENT";
        var channel = mock(PaymentChannelInvokeService.class);
        var risk = mock(PaymentRiskInvokeService.class);
        var recorder = mock(OpenApiAdmissionAttemptRecorder.class);
        var idempotency = new InMemoryTransactionIdempotencyService();
        var outbox = new CapturingTransactionEventOutboxService();
        var records = new CapturingTransactionRecordService();
        var preparation = new DefaultPaymentTransactionPreparationService(isoDictionaryService(), risk,
                routeService(), exchangeRateService(), idempotency, outbox, records);
        var service = new PaymentTransactionServiceImpl(isoDictionaryService(), risk, routeService(),
                channel, preparation, null, exchangeRateService(), idempotency, outbox, records,
                new DefaultTransactionStateMachineService(), new DefaultChannelTransactionStatusResolver(),
                mock(DistributedLockService.class));
        service.setOpenApiAdmissionAttemptRecorder(recorder);

        var originalTime = LocalDateTime.of(2026, 9, 30, 23, 59);
        var existing = new TransactionIdempotencyDO();
        existing.setIdempotencyKey(actionKey);
        existing.setTransactionId("existing-order");
        existing.setOperationId("existing-operation");
        existing.setTransactionStatus("PROCESSING");
        existing.setTransactionDateTime(originalTime);
        var original = baseCommand();
        preparation.recoverExistingInitialTransaction(original, "PAYMENT", existing);
        existing.setRequestFingerprint(original.getRequestFingerprint());
        when(recorder.findCommittedAction(actionKey)).thenReturn(Optional.of(existing));

        var replay = service.preparePayment(baseCommand());

        assertThat(replay.getResultDTO().getTransactionId()).isEqualTo("existing-order");
        assertThat(replay.getCommittedTransactionDateTime()).isEqualTo(originalTime);
        var different = baseCommand();
        different.setAmount(different.getAmount().add(BigDecimal.ONE));
        assertThatThrownBy(() -> service.preparePayment(different)).isInstanceOfSatisfying(
                ServiceException.class,
                failure -> assertThat(failure.getCode()).isEqualTo(ApiResultEnum.IDEMPOTENCY_REQUEST_CONFLICT.getCode()));
        verifyNoInteractions(risk, channel);
    }

    @Test
    void shouldRecoverRealOrderWinnerWhenAdmissionReceiptCommitIsUnconfirmed() {
        String actionKey = "200001:AUTH202607120001:PAYMENT";
        var channel = mock(PaymentChannelInvokeService.class);
        var recorder = mock(OpenApiAdmissionAttemptRecorder.class);
        var preparation = mock(PaymentTransactionPreparationService.class);
        PaymentTransactionServiceImpl service = new PaymentTransactionServiceImpl(isoDictionaryService(),
                riskDecision(PaymentRiskDecisionEnum.PASS), routeService(), channel, preparation, null,
                exchangeRateService(), new InMemoryTransactionIdempotencyService(),
                new CapturingTransactionEventOutboxService(), new CapturingTransactionRecordService(),
                new DefaultTransactionStateMachineService(), new DefaultChannelTransactionStatusResolver(),
                new AlwaysAvailableDistributedLockService());
        service.setOpenApiAdmissionAttemptRecorder(recorder);
        var command = baseCommand();
        command.setTrustedOpenApiAdmissionRequest(true);
        command.setRequestFingerprint("canonical");
        var realOrder = new TransactionIdempotencyDO();
        realOrder.setTransactionId("real-order");
        realOrder.setRequestFingerprint("canonical");
        realOrder.setTransactionStatus("PROCESSING");
        when(preparation.prepareInitialTransaction(command, "PAYMENT")).thenThrow(
                new PaymentAdmissionRejectedException("CARD_BRAND:VISA",
                        PaymentAdmissionRejectedException.Reason.AUTHORIZATION_UNAVAILABLE, 42L));
        when(recorder.recordKnownRejection(eq(command), eq(actionKey), any()))
                .thenThrow(new DataAccessResourceFailureException("write outcome unknown"));
        when(recorder.findCommittedAction(actionKey)).thenReturn(Optional.of(realOrder), Optional.empty());

        assertThat(service.createPayment(command).getTransactionId()).isEqualTo("real-order");
        assertThatThrownBy(() -> service.createPayment(command)).isInstanceOfSatisfying(
                ServiceException.class, failure -> assertThat(failure.getCode()).isEqualTo("F503"));
        verifyNoInteractions(channel);
    }

    /**
     * 分片时间必须在任何持久化、渠道调用和结果回写之前统一到 MySQL DATETIME(3) 精度。
     */
    @Test
    void shouldNormalizeInitialTransactionTimeToDatabasePrecisionBeforeProcessing() {
        CapturingPaymentChannelInvokeService channelInvokeService =
                new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.PROCESSING));
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                new InMemoryTransactionIdempotencyService(),
                new CapturingTransactionEventOutboxService(),
                List.of(),
                channelInvokeService);
        PaymentCreateCommandDTO commandDTO = new PaymentCreateCommandDTO();
        commandDTO.setMerchantId("200001");
        commandDTO.setMerchantOrderNo("M202608020001");
        commandDTO.setMerchantOrderId("PAY202608020001");
        commandDTO.setAmount(new BigDecimal("12.34"));
        commandDTO.setCurrency("USD");
        commandDTO.setTransactionDateTime(LocalDateTime.of(2026, 8, 2, 12, 31, 25, 233_622_000));

        service.createPayment(commandDTO);

        assertThat(commandDTO.getTransactionDateTime())
                .isEqualTo(LocalDateTime.of(2026, 8, 2, 12, 31, 25, 233_000_000));
        assertThat(channelInvokeService.commandDTO.getTransactionDateTime())
                .isEqualTo(commandDTO.getTransactionDateTime());
    }

    /**
     * 测试用原平台交易 ID，时间片段为 2026-07-12 10:30:00.000。
     */
    private static final String SOURCE_TRANSACTION_ID = "TX202607121030000000001";

    /**
     * 测试用请款动作交易 ID，用于覆盖商户以后续动作 ID 发起退款的场景。
     */
    private static final String CAPTURE_TRANSACTION_ID = "202607141615000000999";

    /**
     * 测试用内部生命周期关联 ID。
     */
    private static final String SOURCE_OPERATION_ID = "OP202607121030000000001";

    /**
     * 测试用原动作渠道交易 ID。
     */
    private static final String SOURCE_CHANNEL_TRANSACTION_ID = "CH202607121030000000001";

    /**
     * 风控通过后应进入渠道路由和渠道调用，并返回字典状态及交易生命周期标识。
     */
    @Test
    void shouldReturnDictionaryStatusAndTransactionLifecycleIds() {
        InMemoryTransactionIdempotencyService idempotencyService = new InMemoryTransactionIdempotencyService();
        CapturingTransactionEventOutboxService eventOutboxService = new CapturingTransactionEventOutboxService();
        CapturingPaymentChannelInvokeService channelInvokeService = new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.PROCESSING));
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS), idempotencyService, eventOutboxService, List.of(), channelInvokeService);
        PaymentCreateCommandDTO commandDTO = new PaymentCreateCommandDTO();
        commandDTO.setMerchantId("200001");
        commandDTO.setMerchantOrderNo("M202607120001");
        commandDTO.setMerchantOrderId("AUTH202607120001");
        commandDTO.setAmount(new BigDecimal("12.34"));
        commandDTO.setCurrency("USD");
        commandDTO.setTransactionDateTime(LocalDateTime.of(2026, 7, 12, 10, 30));

        PaymentCreateResultDTO resultDTO = service.createAuthorization(commandDTO);

        assertThat(resultDTO.getStatus()).isEqualTo(PaymentTransactionStatusEnum.PROCESSING.getCode());
        assertThat(resultDTO.getProcessStage()).isEqualTo(PaymentProcessStageEnum.CHANNEL_PROCESSING.getCode());
        assertThat(resultDTO.getTransactionType()).isEqualTo(PaymentTransactionTypeEnum.AUTHORIZATION.getCode());
        assertThat(resultDTO.getOperationId()).startsWith("OP");
        assertThat(resultDTO.getTransactionId()).startsWith("20260712103000000");
        assertThat(resultDTO.getTransactionId()).doesNotStartWith("TX");
        assertThat(resultDTO.getAmount()).isEqualTo(1234L);
        assertThat(channelInvokeService.commandDTO).isSameAs(commandDTO);
        assertThat(channelInvokeService.routeResultDTO.getChannelCode()).isEqualTo("MPGS");
        assertThat(channelInvokeService.operationId).isEqualTo(resultDTO.getOperationId());
        assertThat(channelInvokeService.transactionId).isEqualTo(resultDTO.getTransactionId());
        assertThat(channelInvokeService.channelOrderNo).isEqualTo(resultDTO.getTransactionId());
        assertThat(eventOutboxService.eventDO.getMessageKey()).isEqualTo(resultDTO.getTransactionId());
        assertThat(eventOutboxService.eventDO.getEventStatus()).isEqualTo("INIT");
        assertThat(eventOutboxService.eventDO.getEventType()).isEqualTo("TRANSACTION_CREATED");
        assertThat(idempotencyService.find("TRANSACTION_OPERATION", "200001:AUTH202607120001:AUTHORIZATION"))
                .get()
                .extracting(TransactionIdempotencyDO::getTransactionId)
                .isEqualTo(resultDTO.getTransactionId());
        assertThat(idempotencyService.find("MERCHANT_ORDER_FLOW", "200001:M202607120001"))
                .get()
                .extracting(TransactionIdempotencyDO::getTransactionId)
                .isEqualTo(resultDTO.getTransactionId());
    }

    @Test
    void shouldRestoreFixedCheckoutRouteInsteadOfRoutingAgain() {
        CapturingPaymentChannelInvokeService channelInvokeService =
                new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.PROCESSING));
        CapturingFixedRouteService routeService = new CapturingFixedRouteService();
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                new InMemoryTransactionIdempotencyService(),
                new CapturingTransactionEventOutboxService(),
                new CapturingTransactionRecordService(),
                List.of(),
                channelInvokeService,
                routeService,
                exchangeRateService());
        PaymentCreateCommandDTO commandDTO = baseCommand();
        PaymentCreateCommandDTO.ChannelIdentityDTO identity = new PaymentCreateCommandDTO.ChannelIdentityDTO();
        identity.setChannelCode("MPGS");
        identity.setChannelId(101L);
        identity.setChannelMidConfigId(1001L);
        commandDTO.setChannelIdentity(identity);

        service.createPayment(commandDTO);

        assertThat(routeService.routeCalls).isZero();
        assertThat(routeService.restoreCalls).isEqualTo(1);
        assertThat(channelInvokeService.routeResultDTO.getMidConfigId()).isEqualTo(1001L);
    }

    @Test
    void shouldRejectRequiredThreeDsPaymentWithoutServerConfirmedPass() {
        CapturingPaymentChannelInvokeService channelInvokeService =
                new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.SUCCESS));
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                new InMemoryTransactionIdempotencyService(),
                new CapturingTransactionEventOutboxService(),
                List.of(),
                channelInvokeService);
        PaymentCreateCommandDTO commandDTO = baseCommand();
        commandDTO.setThreeDsRequired(true);

        assertThatThrownBy(() -> service.createPayment(commandDTO))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("3DS authentication has not passed");
        assertThat(channelInvokeService.commandDTO).isNull();
    }

    @Test
    void shouldSubmitSameRequestPreparationWithoutRestoringChannelRequestFromDatabase() {
        CapturingTransactionRecordService transactionRecordService = new CapturingTransactionRecordService();
        CapturingPaymentChannelInvokeService channelInvokeService =
                new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.SUCCESS));
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                new InMemoryTransactionIdempotencyService(),
                new CapturingTransactionEventOutboxService(),
                transactionRecordService,
                List.of(),
                channelInvokeService);

        PaymentInitialPreparationResultDTO preparation = service.preparePayment(baseCommand());
        PaymentPreparedChannelRequestDTO preparedRequest = preparation.getPreparedChannelRequestDTO();

        PaymentCreateResultDTO resultDTO = service.submitPreparedTransaction(preparation);

        assertThat(resultDTO.getStatus()).isEqualTo(PaymentTransactionStatusEnum.SUCCESS.getCode());
        assertThat(transactionRecordService.originalChannelRequestLookups).isZero();
        assertThat(channelInvokeService.requestId).isEqualTo(preparedRequest.getRequestId());
        assertThat(channelInvokeService.channelOrderNo).isEqualTo(preparedRequest.getChannelOrderNo());
        assertThat(channelInvokeService.channelTransactionId).isEqualTo(preparedRequest.getChannelTransactionId());
        assertThat(channelInvokeService.transactionId).isEqualTo(preparation.getResultDTO().getTransactionId());
    }

    @Test
    void shouldNotSubmitPreparedFundsWhenAnotherRequestAlreadyClaimedTheChannelCall() {
        CapturingTransactionRecordService transactionRecordService = new CapturingTransactionRecordService();
        transactionRecordService.submissionClaimAllowed = false;
        CapturingPaymentChannelInvokeService channelInvokeService =
                new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.SUCCESS));
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                new InMemoryTransactionIdempotencyService(),
                new CapturingTransactionEventOutboxService(),
                transactionRecordService,
                List.of(),
                channelInvokeService);
        PaymentInitialPreparationResultDTO preparation = service.preparePayment(baseCommand());

        PaymentCreateResultDTO resultDTO = service.submitPreparedTransaction(preparation);

        assertThat(resultDTO.getStatus()).isEqualTo(PaymentTransactionStatusEnum.PROCESSING.getCode());
        assertThat(transactionRecordService.submissionClaimCount).isEqualTo(1);
        assertThat(channelInvokeService.commandDTO).isNull();
    }

    @Test
    void shouldReturnAuthoritativeTerminalResultWhenAnotherRequestAlreadyCompletedTheChannelCall() {
        CapturingTransactionRecordService transactionRecordService = new CapturingTransactionRecordService();
        transactionRecordService.submissionClaimAllowed = false;
        transactionRecordService.authoritativeTransactionStatus = PaymentTransactionStatusEnum.SUCCESS.getCode();
        CapturingPaymentChannelInvokeService channelInvokeService =
                new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.SUCCESS));
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                new InMemoryTransactionIdempotencyService(),
                new CapturingTransactionEventOutboxService(),
                transactionRecordService,
                List.of(),
                channelInvokeService);
        PaymentInitialPreparationResultDTO preparation = service.preparePayment(baseCommand());

        PaymentCreateResultDTO resultDTO = service.submitPreparedTransaction(preparation);

        assertThat(resultDTO.getStatus()).isEqualTo(PaymentTransactionStatusEnum.SUCCESS.getCode());
        assertThat(resultDTO.getProcessStage()).isEqualTo(PaymentProcessStageEnum.FINISHED.getCode());
        assertThat(transactionRecordService.primaryOperationLookups).isEqualTo(1);
        assertThat(transactionRecordService.primaryOrderLookups).isEqualTo(1);
        assertThat(transactionRecordService.primaryChannelRequestLookups).isEqualTo(1);
        assertThat(channelInvokeService.commandDTO).isNull();
    }

    @Test
    void shouldResumeThreeDsPaymentWithSamePreparedTransactionAndChannelRequest() {
        CapturingTransactionRecordService transactionRecordService = new CapturingTransactionRecordService();
        CapturingPaymentChannelInvokeService channelInvokeService =
                new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.SUCCESS));
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                new InMemoryTransactionIdempotencyService(),
                new CapturingTransactionEventOutboxService(),
                transactionRecordService,
                List.of(),
                channelInvokeService);
        PaymentInitialPreparationResultDTO preparation = service.preparePayment(baseCommand());
        PaymentPreparedChannelRequestDTO preparedRequest = preparation.getPreparedChannelRequestDTO();
        String preparedTransactionId = preparation.getResultDTO().getTransactionId();

        PaymentCreateCommandDTO resumeCommand = new PaymentCreateCommandDTO();
        resumeCommand.setTransactionId(preparedTransactionId);
        resumeCommand.setTransactionDateTime(preparation.getCommandDTO().getTransactionDateTime());
        resumeCommand.setThreeDsRequired(true);
        PaymentCreateCommandDTO.ThreeDsInfoDTO threeDsInfo = new PaymentCreateCommandDTO.ThreeDsInfoDTO();
        threeDsInfo.setAuthenticationStatus("PASSED");
        threeDsInfo.setAuthenticationTransactionId("3DS-TEST-001");
        resumeCommand.setThreeDsInfo(threeDsInfo);

        PaymentCreateResultDTO resultDTO = service.resumePreparedTransaction(resumeCommand);

        assertThat(resultDTO.getStatus()).isEqualTo(PaymentTransactionStatusEnum.SUCCESS.getCode());
        assertThat(resultDTO.getTransactionId()).isEqualTo(preparedTransactionId);
        assertThat(transactionRecordService.originalChannelRequestLookups).isEqualTo(1);
        assertThat(channelInvokeService.requestId).isEqualTo(preparedRequest.getRequestId());
        assertThat(channelInvokeService.channelOrderNo).isEqualTo(preparedRequest.getChannelOrderNo());
        assertThat(channelInvokeService.channelTransactionId).isEqualTo(preparedRequest.getChannelTransactionId());
        assertThat(channelInvokeService.transactionId).isEqualTo(preparedTransactionId);
        assertThat(channelInvokeService.commandDTO.getThreeDsInfo().getAuthenticationTransactionId())
                .isEqualTo("3DS-TEST-001");
    }

    /**
     * 渠道支持商户标签币种时不触发 EDC，交易汇率按 1.00000000 落入命令上下文。
     */
    @Test
    void shouldKeepDefaultRateWhenRequestedCurrencyIsSupportedByChannel() {
        CapturingPaymentChannelInvokeService channelInvokeService = new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.SUCCESS));
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                new InMemoryTransactionIdempotencyService(),
                new CapturingTransactionEventOutboxService(),
                new CapturingTransactionRecordService(),
                List.of(),
                channelInvokeService);

        PaymentCreateResultDTO resultDTO = service.createAuthorization(baseCommand());

        assertThat(resultDTO.getCurrency()).isEqualTo("USD");
        assertThat(channelInvokeService.commandDTO.getLabelCurrency()).isEqualTo("USD");
        assertThat(channelInvokeService.commandDTO.getTransactionCurrency()).isEqualTo("USD");
        assertThat(channelInvokeService.commandDTO.getTransactionAmount()).isEqualByComparingTo("12.34");
        assertThat(channelInvokeService.commandDTO.getTransactionRate()).isEqualByComparingTo("1.00000000");
        assertThat(channelInvokeService.commandDTO.getEdcEnabled()).isZero();
    }

    /**
     * 渠道不支持商户标签币种但存在交易汇率时，应按 EDC 把标签金额换算为渠道支持币种后再上送渠道。
     */
    @Test
    void shouldConvertLabelCurrencyToRoutedCurrencyWhenEdcRateExists() {
        CapturingPaymentChannelInvokeService channelInvokeService = new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.SUCCESS));
        CapturingTransactionEventOutboxService eventOutboxService = new CapturingTransactionEventOutboxService();
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                new InMemoryTransactionIdempotencyService(),
                eventOutboxService,
                new CapturingTransactionRecordService(),
                List.of(),
                channelInvokeService,
                commandDTO -> {
                    PaymentRouteResultDTO routeResultDTO = PaymentRouteResultDTO.routed("MPGS");
                    routeResultDTO.setChannelId(101L);
                    routeResultDTO.setMidConfigId(1001L);
                    routeResultDTO.setMidNo("TESTDEVMER031");
                    routeResultDTO.setRequestedCurrency(commandDTO.getCurrency());
                    routeResultDTO.setRoutedCurrency("USD");
                    routeResultDTO.setEdcRequired(true);
                    return routeResultDTO;
                },
                exchangeRateService());
        PaymentCreateCommandDTO commandDTO = baseCommand();
        commandDTO.setAmount(new BigDecimal("100.00"));
        commandDTO.setCurrency("CNY");

        PaymentCreateResultDTO resultDTO = service.createAuthorization(commandDTO);

        assertThat(resultDTO.getCurrency()).isEqualTo("USD");
        assertThat(resultDTO.getAmount()).isEqualTo(1400L);
        assertThat(channelInvokeService.commandDTO.getLabelCurrency()).isEqualTo("CNY");
        assertThat(channelInvokeService.commandDTO.getLabelAmount()).isEqualByComparingTo("100.00");
        assertThat(channelInvokeService.commandDTO.getTransactionCurrency()).isEqualTo("USD");
        assertThat(channelInvokeService.commandDTO.getTransactionAmount()).isEqualByComparingTo("14.00");
        assertThat(channelInvokeService.commandDTO.getTransactionRate()).isEqualByComparingTo("0.14000000");
        assertThat(channelInvokeService.commandDTO.getRateSource()).isEqualTo("TEST");
        assertThat(channelInvokeService.commandDTO.getEdcEnabled()).isOne();
        TransactionEventOutboxDO rateUsageEvent = eventOutboxService.events.stream()
                .filter(event -> MqTag.EXCHANGE_RATE_USAGE.equals(event.getTag()))
                .findFirst()
                .orElseThrow();
        assertThat(rateUsageEvent.getTopic()).isEqualTo(MqTopic.EXCHANGE_RATE_USAGE);
        assertThat(rateUsageEvent.getDeliveryMode()).isEqualTo("NORMAL");
        ExchangeRateUsageMessage rateUsageMessage = JsonUtils.parseObject(
                rateUsageEvent.getPayloadJson(), ExchangeRateUsageMessage.class);
        assertThat(rateUsageMessage.getBusinessType())
                .isEqualTo(PaymentTransactionTypeEnum.AUTHORIZATION.getCode());
        assertThat(rateUsageMessage.getBusinessNo()).isEqualTo(resultDTO.getTransactionId());
        assertThat(rateUsageMessage.getBusinessRateId()).isEqualTo(1001L);
        assertThat(rateUsageMessage.getRawRateId()).isEqualTo(901L);
        assertThat(rateUsageMessage.getRuleId()).isEqualTo(801L);
        assertThat(rateUsageMessage.getUsedRate()).isEqualByComparingTo("0.14000000");
    }

    /**
     * 渠道不支持标签币种且系统没有交易汇率时，交易应失败落库并禁止请求渠道，避免无汇率时误扣款。
     */
    @Test
    void shouldRejectTransactionWhenEdcRateMissing() {
        CapturingPaymentChannelInvokeService channelInvokeService = new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.SUCCESS));
        CapturingTransactionRecordService transactionRecordService = new CapturingTransactionRecordService();
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                new InMemoryTransactionIdempotencyService(),
                new CapturingTransactionEventOutboxService(),
                transactionRecordService,
                List.of(),
                channelInvokeService,
                commandDTO -> {
                    PaymentRouteResultDTO routeResultDTO = PaymentRouteResultDTO.routed("MPGS");
                    routeResultDTO.setChannelId(101L);
                    routeResultDTO.setMidConfigId(1001L);
                    routeResultDTO.setMidNo("TESTDEVMER031");
                    routeResultDTO.setRequestedCurrency(commandDTO.getCurrency());
                    routeResultDTO.setRoutedCurrency("EUR");
                    routeResultDTO.setEdcRequired(true);
                    return routeResultDTO;
                },
                exchangeRateService());
        PaymentCreateCommandDTO commandDTO = baseCommand();
        commandDTO.setCurrency("CNY");

        PaymentCreateResultDTO resultDTO = service.createAuthorization(commandDTO);

        assertThat(resultDTO.getStatus()).isEqualTo(PaymentTransactionStatusEnum.FAILED.getCode());
        assertThat(resultDTO.getFailReasonCode()).isEqualTo(PaymentFailureReasonEnum.EXCHANGE_RATE_NOT_FOUND.getCode());
        assertThat(resultDTO.getCurrency()).isEqualTo("CNY");
        assertThat(resultDTO.getAmount()).isEqualTo(1234L);
        assertThat(channelInvokeService.commandDTO).isNull();
        assertThat(transactionRecordService.commandDTO.getEdcEnabled()).isOne();
        assertThat(transactionRecordService.commandDTO.getLabelCurrency()).isEqualTo("CNY");
        assertThat(transactionRecordService.commandDTO.getTransactionCurrency()).isEqualTo("CNY");
        assertThat(transactionRecordService.commandDTO.getTransactionAmount()).isEqualByComparingTo("12.34");
        assertThat(transactionRecordService.commandDTO.getTransactionRate()).isEqualByComparingTo("1.00000000");
        assertThat(transactionRecordService.resultDTO.getFailReasonCode()).isEqualTo(PaymentFailureReasonEnum.EXCHANGE_RATE_NOT_FOUND.getCode());
    }

    /**
     * 首次类交易必须在本地事务内记录主单、动作单和状态历史，为后续查询、请款、退款和时间线提供基础数据。
     */
    @Test
    void shouldRecordInitialTransactionFactsWhenTransactionCreated() {
        InMemoryTransactionIdempotencyService idempotencyService = new InMemoryTransactionIdempotencyService();
        CapturingTransactionEventOutboxService eventOutboxService = new CapturingTransactionEventOutboxService();
        CapturingTransactionRecordService transactionRecordService = new CapturingTransactionRecordService();
        CapturingPaymentChannelInvokeService channelInvokeService = new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.SUCCESS));
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                idempotencyService,
                eventOutboxService,
                transactionRecordService,
                List.of(),
                channelInvokeService);

        PaymentCreateResultDTO resultDTO = service.createAuthorization(baseCommand());

        assertThat(transactionRecordService.commandDTO.getMerchantOrderNo()).isEqualTo("M202607120001");
        assertThat(transactionRecordService.resultDTO.getTransactionId()).isEqualTo(resultDTO.getTransactionId());
        assertThat(transactionRecordService.routeResultDTO.getChannelCode()).isEqualTo("MPGS");
        assertThat(transactionRecordService.channelInvokeResultDTO.getRequestStatus()).isEqualTo("INIT");
        assertThat(transactionRecordService.channelResponse).isNull();
        assertThat(transactionRecordService.riskDecisionEnum).isEqualTo(PaymentRiskDecisionEnum.PASS);
        assertThat(transactionRecordService.currencyExponent).isEqualTo(2);
    }

    /**
     * 渠道请求发送前因本地配置缺失而失败时，渠道不可能受理交易，必须直接进入失败终态。
     */
    @Test
    void shouldMarkTransactionFailedWhenChannelRequestFailsBeforeDispatch() {
        InMemoryTransactionIdempotencyService idempotencyService = new InMemoryTransactionIdempotencyService();
        CapturingTransactionEventOutboxService eventOutboxService = new CapturingTransactionEventOutboxService();
        CapturingTransactionRecordService transactionRecordService = new CapturingTransactionRecordService();
        log.info("测试发送前渠道失败状态：模拟 MPGS 配置缺失，预期交易进入 FAILED 终态");
        FailingPaymentChannelInvokeService channelInvokeService = new FailingPaymentChannelInvokeService(false);
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                idempotencyService,
                eventOutboxService,
                transactionRecordService,
                List.of(),
                channelInvokeService);

        PaymentCreateResultDTO resultDTO = service.createAuthorization(baseCommand());

        assertThat(resultDTO.getStatus()).isEqualTo(PaymentTransactionStatusEnum.FAILED.getCode());
        assertThat(resultDTO.getProcessStage()).isEqualTo(PaymentProcessStageEnum.FINISHED.getCode());
        assertThat(resultDTO.getFailReasonCode()).isEqualTo(PaymentFailureReasonEnum.CHANNEL_REQUEST_NOT_SENT.getCode());
        assertThat(resultDTO.getMerchantResponseCode()).isEqualTo(OpenApiResultCode.SYSTEM_ERROR.getCode());
        assertThat(transactionRecordService.resultDTO.getStatus()).isEqualTo(PaymentTransactionStatusEnum.FAILED.getCode());
        assertThat(transactionRecordService.channelInvokeResultDTO.getRequestStatus()).isEqualTo("INIT");
        log.info("发送前渠道失败状态验证完成：status=FAILED，processStage=FINISHED，failReasonCode=CHANNEL_REQUEST_NOT_SENT");
    }

    /**
     * 渠道请求可能已被受理但响应结果未知时，资金动作必须保持处理中等待查询或回调勾兑。
     */
    @Test
    void shouldKeepTransactionProcessingWhenChannelOutcomeIsUncertain() {
        log.info("测试渠道结果不确定状态：模拟网络异常，预期交易保持 PROCESSING 等待勾兑");
        CapturingTransactionRecordService transactionRecordService = new CapturingTransactionRecordService();
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                new InMemoryTransactionIdempotencyService(),
                new CapturingTransactionEventOutboxService(),
                transactionRecordService,
                List.of(),
                new FailingPaymentChannelInvokeService(true));

        PaymentCreateResultDTO resultDTO = service.createAuthorization(baseCommand());

        assertThat(resultDTO.getStatus()).isEqualTo(PaymentTransactionStatusEnum.PROCESSING.getCode());
        assertThat(resultDTO.getProcessStage()).isEqualTo(PaymentProcessStageEnum.CHANNEL_PROCESSING.getCode());
        assertThat(resultDTO.getFailReasonCode()).isNull();
        assertThat(resultDTO.getPendingReasonCode())
                .isEqualTo(PaymentPendingReasonEnum.CHANNEL_RESULT_UNKNOWN.getCode());
        assertThat(resultDTO.getMerchantResponseCode()).isEqualTo(OpenApiResultCode.CHANNEL_CALL_UNCONFIRMED.getCode());
        assertThat(transactionRecordService.resultDTO.getStatus()).isEqualTo(PaymentTransactionStatusEnum.PROCESSING.getCode());
        log.info("渠道结果不确定状态验证完成：status=PROCESSING，processStage=CHANNEL_PROCESSING");
    }

    /**
     * 渠道响应已明确拒绝时，异常边界必须把可验证的渠道事实传入核心状态机。
     * 该场景与超时或无法解析响应不同，可以形成 FAILED 终态并对外投影为 F1000。
     */
    @Test
    void shouldPersistConfirmedChannelResponseExceptionAsDeclinedFailure() {
        PaymentChannelExecutor executor = mock(PaymentChannelExecutor.class);
        when(executor.execute(any(ChannelPaymentRequest.class)))
                .thenThrow(new ChannelResponseException("declined", null, false));
        CapturingTransactionRecordService transactionRecordService = new CapturingTransactionRecordService();
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                new InMemoryTransactionIdempotencyService(),
                new CapturingTransactionEventOutboxService(),
                transactionRecordService,
                List.of(),
                new DefaultPaymentChannelInvokeService(executor));

        PaymentCreateResultDTO resultDTO = service.createAuthorization(baseCommand());

        assertThat(resultDTO.getStatus()).isEqualTo(PaymentTransactionStatusEnum.FAILED.getCode());
        assertThat(resultDTO.getProcessStage()).isEqualTo(PaymentProcessStageEnum.FINISHED.getCode());
        assertThat(resultDTO.getFailReasonCode()).isEqualTo(PaymentFailureReasonEnum.CHANNEL_DECLINED.getCode());
        assertThat(resultDTO.getPendingReasonCode()).isNull();
        assertThat(transactionRecordService.resultChannelInvokeResultDTO.getFailureReasonCode())
                .isEqualTo(PaymentFailureReasonEnum.CHANNEL_DECLINED.getCode());
    }

    /**
     * 子商户信息允许部分字段为空；交易响应回显时不能因为空字段触发 JDK 不允许 null 的集合构造异常。
     */
    @Test
    void shouldIgnoreNullFieldsWhenSubMerchantInfoIsPartiallyProvided() {
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                new InMemoryTransactionIdempotencyService(),
                new CapturingTransactionEventOutboxService(),
                new CapturingTransactionRecordService(),
                List.of(),
                new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.SUCCESS)));
        PaymentCreateCommandDTO commandDTO = baseCommand();
        PaymentCreateCommandDTO.SubMerchantInfoDTO subMerchantInfoDTO = new PaymentCreateCommandDTO.SubMerchantInfoDTO();
        subMerchantInfoDTO.setSubId("SUB200045");
        subMerchantInfoDTO.setSubName("Codex");
        subMerchantInfoDTO.setSubCountryCode("CHN");
        subMerchantInfoDTO.setMerchantCategory("4077");
        commandDTO.setSubMerchantInfo(subMerchantInfoDTO);

        PaymentCreateResultDTO resultDTO = service.createAuthorization(commandDTO);

        assertThat(resultDTO.getSubMerchantInfo()).isNotNull();
        assertThat(resultDTO.getSubMerchantInfo().getSubId()).isEqualTo("SUB200045");
        assertThat(resultDTO.getSubMerchantInfo().getSubCompanyName()).isNull();
    }

    /**
     * 一步支付入口应把交易类型传递为 PAYMENT，并复用首次交易受理骨架。
     */
    @Test
    void shouldCreatePaymentWithPaymentTransactionType() {
        InMemoryTransactionIdempotencyService idempotencyService = new InMemoryTransactionIdempotencyService();
        CapturingTransactionEventOutboxService eventOutboxService = new CapturingTransactionEventOutboxService();
        CapturingPaymentChannelInvokeService channelInvokeService = new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.PROCESSING));
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS), idempotencyService, eventOutboxService, List.of(), channelInvokeService);

        PaymentCreateResultDTO resultDTO = service.createPayment(baseCommand());

        assertThat(resultDTO.getTransactionType()).isEqualTo(PaymentTransactionTypeEnum.PAYMENT.getCode());
        assertThat(channelInvokeService.commandDTO.getTransactionType()).isEqualTo(PaymentTransactionTypeEnum.PAYMENT.getCode());
        assertThat(idempotencyService.records)
                .containsKeys(
                        "TRANSACTION_OPERATION:200001:AUTH202607120001:PAYMENT",
                        "MERCHANT_ORDER_FLOW:200001:M202607120001");
    }

    /**
     * 同一商户订单号已绑定不同指纹的有效支付流时，不允许再发起授权流，并返回精确的幂等冲突码。
     */
    @Test
    void shouldRejectAuthorizationWhenMerchantOrderAlreadyHasPaymentFlow() {
        InMemoryTransactionIdempotencyService idempotencyService = new InMemoryTransactionIdempotencyService();
        idempotencyService.seedMerchantOrderFlow(
                PaymentTransactionTypeEnum.PAYMENT,
                PaymentTransactionStatusEnum.SUCCESS,
                "PAYMENT-ATTEMPT-001");
        CapturingPaymentChannelInvokeService channelInvokeService = new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.SUCCESS));
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                idempotencyService,
                new CapturingTransactionEventOutboxService(),
                new CapturingTransactionRecordService(),
                List.of(),
                channelInvokeService);

        assertThatThrownBy(() -> service.createAuthorization(baseCommand()))
                .isInstanceOf(ServiceException.class)
                .extracting("code")
                .isEqualTo(ApiResultEnum.IDEMPOTENCY_REQUEST_CONFLICT.getCode());
        assertThat(channelInvokeService.commandDTO).isNull();
    }

    /**
     * 同一商户订单号已绑定不同指纹的有效授权流时，不允许再发起一步支付流，并返回精确的幂等冲突码。
     */
    @Test
    void shouldRejectPaymentWhenMerchantOrderAlreadyHasAuthorizationFlow() {
        InMemoryTransactionIdempotencyService idempotencyService = new InMemoryTransactionIdempotencyService();
        idempotencyService.seedMerchantOrderFlow(
                PaymentTransactionTypeEnum.AUTHORIZATION,
                PaymentTransactionStatusEnum.PROCESSING,
                "AUTHORIZATION-ATTEMPT-001");
        CapturingPaymentChannelInvokeService channelInvokeService = new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.SUCCESS));
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                idempotencyService,
                new CapturingTransactionEventOutboxService(),
                new CapturingTransactionRecordService(),
                List.of(),
                channelInvokeService);

        assertThatThrownBy(() -> service.createPayment(baseCommand()))
                .isInstanceOf(ServiceException.class)
                .extracting("code")
                .isEqualTo(ApiResultEnum.IDEMPOTENCY_REQUEST_CONFLICT.getCode());
        assertThat(channelInvokeService.commandDTO).isNull();
    }

    /**
     * 同一商户订单号已绑定不同指纹的授权起点时，不允许再次发起授权，并返回精确的幂等冲突码。
     */
    @Test
    void shouldRejectDuplicateAuthorizationWhenMerchantOrderAlreadyHasAuthorizationFlow() {
        InMemoryTransactionIdempotencyService idempotencyService = new InMemoryTransactionIdempotencyService();
        idempotencyService.seedMerchantOrderFlow(
                PaymentTransactionTypeEnum.AUTHORIZATION,
                PaymentTransactionStatusEnum.SUCCESS,
                "AUTHORIZATION-ATTEMPT-001");
        CapturingPaymentChannelInvokeService channelInvokeService = new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.SUCCESS));
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                idempotencyService,
                new CapturingTransactionEventOutboxService(),
                new CapturingTransactionRecordService(),
                List.of(),
                channelInvokeService);

        assertThatThrownBy(() -> service.createAuthorization(baseCommand()))
                .isInstanceOf(ServiceException.class)
                .extracting("code")
                .isEqualTo(ApiResultEnum.IDEMPOTENCY_REQUEST_CONFLICT.getCode());
        assertThat(channelInvokeService.commandDTO).isNull();
    }

    /**
     * 已失败的首次起点不占用商户订单号流程，商户修正参数后可继续用同一商户订单号重试。
     */
    @Test
    void shouldAllowRetryWhenExistingInitialFlowFailed() {
        InMemoryTransactionIdempotencyService idempotencyService = new InMemoryTransactionIdempotencyService();
        idempotencyService.seedMerchantOrderFlow(
                PaymentTransactionTypeEnum.PAYMENT,
                PaymentTransactionStatusEnum.FAILED,
                "FAILED-ATTEMPT-001");
        CapturingPaymentChannelInvokeService channelInvokeService = new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.SUCCESS));
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                idempotencyService,
                new CapturingTransactionEventOutboxService(),
                new CapturingTransactionRecordService(),
                List.of(),
                channelInvokeService);

        PaymentCreateResultDTO resultDTO = service.createAuthorization(baseCommand());

        assertThat(resultDTO.getTransactionType()).isEqualTo(PaymentTransactionTypeEnum.AUTHORIZATION.getCode());
        assertThat(channelInvokeService.commandDTO).isNotNull();
        assertThat(idempotencyService.find("MERCHANT_ORDER_FLOW", "200001:M202607120001"))
                .get()
                .extracting(TransactionIdempotencyDO::getMerchantOrderId)
                .isEqualTo("AUTH202607120001");
    }

    /**
     * 商户不需要上送卡品牌；首次类交易应按 PAN 前缀识别统一卡品牌并返回给 OpenAPI。
     */
    @Test
    void shouldResolvePaymentBrandFromCardNumberWhenMerchantDoesNotPassCardBrand() {
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                new InMemoryTransactionIdempotencyService(),
                new CapturingTransactionEventOutboxService(),
                new CapturingTransactionRecordService(),
                List.of(),
                new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.SUCCESS)));
        PaymentCreateCommandDTO commandDTO = baseCommand();
        PaymentCreateCommandDTO.CardInfoDTO cardInfoDTO = new PaymentCreateCommandDTO.CardInfoDTO();
        cardInfoDTO.setCardNo("5123450000000008");
        commandDTO.setCardInfo(cardInfoDTO);

        PaymentCreateResultDTO resultDTO = service.createPayment(commandDTO);

        assertThat(resultDTO.getPaymentBrand()).isEqualTo("MASTERCARD");
        assertThat(resultDTO.getCardBin()).isEqualTo("512345****0008");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "VISA")
    void simulatedWalletResultPreservesMethodAndOptionalConfirmedCardBrand(String channelBrand) {
        ChannelPaymentResponse response = channelResponse(ChannelTradeStatus.SUCCESS);
        var summary = new ChannelPaymentResponse.PaymentMethodSummary();
        summary.setPaymentMethod("APPLE_PAY");
        summary.setPaymentBrand(channelBrand);
        response.setPaymentMethodSummary(summary);
        var simulator = new CapturingPaymentChannelInvokeService(response);
        var records = new CapturingTransactionRecordService();
        var service = newService(riskDecision(PaymentRiskDecisionEnum.PASS),
                new InMemoryTransactionIdempotencyService(), new CapturingTransactionEventOutboxService(),
                records, List.of(), simulator);
        var wallet = baseCommand();
        wallet.setMerchantId("200046");
        wallet.setPaymentMethod("APPLE_PAY");

        var result = service.createPayment(wallet);

        assertThat(simulator.commandDTO.getPaymentMethod()).isEqualTo("APPLE_PAY");
        assertThat(result.getStatus()).isEqualTo("SUCCESS");
        assertThat(result.getPaymentMethod()).isEqualTo("APPLE_PAY");
        assertThat(result.getPaymentBrand()).isEqualTo(channelBrand);
        assertThat(result.getCardBin()).isNull();
    }

    /**
     * 预授权入口应把交易类型传递为 PRE_AUTHORIZATION，并复用首次交易受理骨架。
     */
    @Test
    void shouldCreatePreAuthorizationWithPreAuthorizationTransactionType() {
        InMemoryTransactionIdempotencyService idempotencyService = new InMemoryTransactionIdempotencyService();
        CapturingTransactionEventOutboxService eventOutboxService = new CapturingTransactionEventOutboxService();
        CapturingPaymentChannelInvokeService channelInvokeService = new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.PROCESSING));
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS), idempotencyService, eventOutboxService, List.of(), channelInvokeService);

        PaymentCreateResultDTO resultDTO = service.createPreAuthorization(baseCommand());

        assertThat(resultDTO.getTransactionType()).isEqualTo(PaymentTransactionTypeEnum.PRE_AUTHORIZATION.getCode());
        assertThat(channelInvokeService.commandDTO.getTransactionType()).isEqualTo(PaymentTransactionTypeEnum.PRE_AUTHORIZATION.getCode());
    }

    /**
     * 请款应按原交易时间和 transaction_id 定位授权主单，校验可请款金额后生成新的动作单并调用渠道。
     */
    @Test
    void shouldCreateCaptureAfterSourceTransactionLocatedAndAmountChecked() {
        InMemoryTransactionIdempotencyService idempotencyService = new InMemoryTransactionIdempotencyService();
        CapturingTransactionEventOutboxService eventOutboxService = new CapturingTransactionEventOutboxService();
        CapturingTransactionRecordService transactionRecordService = new CapturingTransactionRecordService();
        CapturingPaymentChannelInvokeService channelInvokeService = new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.SUCCESS));
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                idempotencyService,
                eventOutboxService,
                transactionRecordService,
                List.of(),
                channelInvokeService);
        PaymentCreateCommandDTO commandDTO = followUpCommand(PaymentTransactionTypeEnum.CAPTURE, new BigDecimal("5.00"));
        commandDTO.setTransactionDateTime(LocalDateTime.of(2026, 7, 14, 16, 15));

        PaymentCreateResultDTO resultDTO = service.capture(commandDTO);

        assertThat(resultDTO.getOperationId()).isEqualTo(SOURCE_OPERATION_ID);
        assertThat(resultDTO.getTransactionId()).startsWith("20260714161500000");
        assertThat(resultDTO.getTransactionId()).doesNotStartWith("TX");
        assertThat(resultDTO.getSourceTransactionId()).isEqualTo(SOURCE_TRANSACTION_ID);
        assertThat(resultDTO.getTransactionType()).isEqualTo(PaymentTransactionTypeEnum.CAPTURE.getCode());
        assertThat(resultDTO.getStatus()).isEqualTo(PaymentTransactionStatusEnum.SUCCESS.getCode());
        assertThat(resultDTO.getAmount()).isEqualTo(500L);
        assertThat(channelInvokeService.operationId).isEqualTo(SOURCE_OPERATION_ID);
        assertThat(channelInvokeService.channelOrderNo).isEqualTo(SOURCE_TRANSACTION_ID);
        assertThat(channelInvokeService.commandDTO.getMerchantOrderNo()).isEqualTo("M202607120001");
        assertThat(channelInvokeService.commandDTO.getMerchantOrderId()).isEqualTo("CAPTURE202607120001");
        assertThat(channelInvokeService.commandDTO.getTransactionDateTime()).isEqualTo(LocalDateTime.of(2026, 7, 14, 16, 15));
        assertThat(channelInvokeService.commandDTO.getTransactionInfo().getSourceTransactionId()).isEqualTo(SOURCE_TRANSACTION_ID);
        assertThat(channelInvokeService.commandDTO.getTransactionInfo().getSourceChannelTransactionId()).isEqualTo(SOURCE_CHANNEL_TRANSACTION_ID);
        assertThat(transactionRecordService.followUpRecordDTO.getResultDTO().getTransactionType()).isEqualTo(PaymentTransactionTypeEnum.CAPTURE.getCode());
    }

    /**
     * 退款即使以上一笔请款交易 ID 作为源交易，也必须使用生命周期根交易 ID 作为 MPGS orderId。
     */
    @Test
    void shouldUseRootTransactionIdAsChannelOrderNoWhenRefundSourceIsCaptureOperation() {
        CapturingTransactionRecordService transactionRecordService = new CapturingTransactionRecordService();
        transactionRecordService.sourceCapturedAmount = new BigDecimal("5.00");
        CapturingPaymentChannelInvokeService channelInvokeService = new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.SUCCESS));
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                new InMemoryTransactionIdempotencyService(),
                new CapturingTransactionEventOutboxService(),
                transactionRecordService,
                List.of(),
                channelInvokeService);
        PaymentCreateCommandDTO commandDTO = followUpCommand(PaymentTransactionTypeEnum.REFUND, new BigDecimal("1.00"));
        commandDTO.getTransactionInfo().setSourceTransactionId(CAPTURE_TRANSACTION_ID);
        commandDTO.setMerchantOrderNo("M202607120001");
        commandDTO.setTransactionDateTime(LocalDateTime.of(2026, 7, 15, 14, 30));

        PaymentCreateResultDTO resultDTO = service.refund(commandDTO);

        assertThat(resultDTO.getSourceTransactionId()).isEqualTo(CAPTURE_TRANSACTION_ID);
        assertThat(channelInvokeService.channelOrderNo).isEqualTo(SOURCE_TRANSACTION_ID);
        assertThat(channelInvokeService.commandDTO.getTransactionInfo().getSourceChannelTransactionId()).isEqualTo("CH202607141615000000999");
        assertThat(transactionRecordService.followUpRecordDTO.getSourceOrderDO().getRootTransactionId()).isEqualTo(SOURCE_TRANSACTION_ID);
    }

    /**
     * 退款允许商户不传币种和商户订单号；支付核心应按 sourceTransactionId 定位原交易并补齐渠道请求币种。
     */
    @Test
    void shouldRefundWithSourceTransactionIdOnlyForOptionalCurrencyAndMerchantOrderNo() {
        CapturingTransactionRecordService transactionRecordService = new CapturingTransactionRecordService();
        transactionRecordService.sourceTransactionType = PaymentTransactionTypeEnum.PAYMENT.getCode();
        CapturingPaymentChannelInvokeService channelInvokeService = new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.SUCCESS));
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                new InMemoryTransactionIdempotencyService(),
                new CapturingTransactionEventOutboxService(),
                transactionRecordService,
                List.of(),
                channelInvokeService);
        PaymentCreateCommandDTO commandDTO = followUpCommand(PaymentTransactionTypeEnum.REFUND, new BigDecimal("1.00"));
        commandDTO.setMerchantOrderNo(null);
        commandDTO.setCurrency(null);

        PaymentCreateResultDTO resultDTO = service.refund(commandDTO);

        assertThat(resultDTO.getMerchantOrderNo()).isEqualTo("M202607120001");
        assertThat(resultDTO.getOrderCurrency()).isEqualTo("USD");
        assertThat(channelInvokeService.commandDTO.getTransactionCurrency()).isEqualTo("USD");
        assertThat(channelInvokeService.commandDTO.getLabelCurrency()).isEqualTo("USD");
        assertThat(transactionRecordService.followUpRecordDTO.getResultDTO().getTotalRefundAmount()).isEqualByComparingTo("1.00");
    }

    /**
     * 退款传入商户订单号时必须与原交易一致，避免商户把退款动作误关联到其他业务订单。
     */
    @Test
    void shouldRejectRefundWhenMerchantOrderNoDoesNotMatchSourceTransaction() {
        CapturingPaymentChannelInvokeService channelInvokeService = new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.SUCCESS));
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                new InMemoryTransactionIdempotencyService(),
                new CapturingTransactionEventOutboxService(),
                new CapturingTransactionRecordService(),
                List.of(),
                channelInvokeService);
        PaymentCreateCommandDTO commandDTO = followUpCommand(PaymentTransactionTypeEnum.REFUND, new BigDecimal("1.00"));
        commandDTO.setMerchantOrderNo("OTHER202607120001");

        assertThatThrownBy(() -> service.refund(commandDTO))
                .isInstanceOf(ServiceException.class)
                .extracting("code")
                .isEqualTo(ApiResultEnum.PARAM_INVALID.getCode());
        assertThat(channelInvokeService.commandDTO).isNull();
    }

    /**
     * 退款传入币种时必须与原交易币种一致；不一致时应在渠道调用前拒绝。
     */
    @Test
    void shouldRejectRefundWhenCurrencyDoesNotMatchSourceTransaction() {
        CapturingPaymentChannelInvokeService channelInvokeService = new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.SUCCESS));
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                new InMemoryTransactionIdempotencyService(),
                new CapturingTransactionEventOutboxService(),
                new CapturingTransactionRecordService(),
                List.of(),
                channelInvokeService);
        PaymentCreateCommandDTO commandDTO = followUpCommand(PaymentTransactionTypeEnum.REFUND, new BigDecimal("1.00"));
        commandDTO.setCurrency("EUR");

        assertThatThrownBy(() -> service.refund(commandDTO))
                .isInstanceOf(ServiceException.class)
                .extracting("code")
                .isEqualTo(ApiResultEnum.PARAM_INVALID.getCode());
        assertThat(channelInvokeService.commandDTO).isNull();
    }

    /**
     * 支付订单退款响应的授权和请款累计展示应保持原支付金额，退款金额只累计到 totalRefundAmount。
     */
    @Test
    void shouldReturnPaymentAmountAsAuthorizedAndCapturedTotalsForPaymentRefund() {
        CapturingTransactionRecordService transactionRecordService = new CapturingTransactionRecordService();
        transactionRecordService.sourceTransactionType = PaymentTransactionTypeEnum.PAYMENT.getCode();
        transactionRecordService.sourceAuthorizedAmount = BigDecimal.ZERO;
        transactionRecordService.sourceCapturedAmount = new BigDecimal("102.00");
        transactionRecordService.sourceTransactionAmount = new BigDecimal("102.00");
        transactionRecordService.sourceAvailableRefundAmount = new BigDecimal("102.00");
        CapturingPaymentChannelInvokeService channelInvokeService = new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.SUCCESS));
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                new InMemoryTransactionIdempotencyService(),
                new CapturingTransactionEventOutboxService(),
                transactionRecordService,
                List.of(),
                channelInvokeService);
        PaymentCreateCommandDTO commandDTO = followUpCommand(PaymentTransactionTypeEnum.REFUND, new BigDecimal("22.00"));
        commandDTO.setMerchantOrderNo("M202607120001");

        PaymentCreateResultDTO resultDTO = service.refund(commandDTO);

        assertThat(resultDTO.getTotalAuthorizedAmount()).isEqualByComparingTo("102.00");
        assertThat(resultDTO.getTotalCapturedAmount()).isEqualByComparingTo("102.00");
        assertThat(resultDTO.getTotalRefundAmount()).isEqualByComparingTo("22.00");
        assertThat(resultDTO.getOrderAmount()).isEqualByComparingTo("22.00");
        assertThat(resultDTO.getOrderCurrency()).isEqualTo("USD");
    }

    /**
     * 退款金额超过主单可退金额时必须在渠道调用前被状态机拒绝。
     */
    @Test
    void shouldRejectRefundWhenAmountExceedsAvailableRefundAmount() {
        CapturingTransactionRecordService transactionRecordService = new CapturingTransactionRecordService();
        transactionRecordService.sourceTransactionType = PaymentTransactionTypeEnum.PAYMENT.getCode();
        CapturingPaymentChannelInvokeService channelInvokeService = new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.SUCCESS));
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                new InMemoryTransactionIdempotencyService(),
                new CapturingTransactionEventOutboxService(),
                transactionRecordService,
                List.of(),
                channelInvokeService);

        assertThatThrownBy(() -> service.refund(followUpCommand(PaymentTransactionTypeEnum.REFUND, new BigDecimal("9.00"))))
                .isInstanceOf(ServiceException.class)
                .extracting("code")
                .isEqualTo(ApiResultEnum.REFUND_AMOUNT_EXCEEDS_AVAILABLE.getCode());
        assertThat(channelInvokeService.commandDTO).isNull();
    }

    /**
     * 查询应按 merchantId + orderNo 查询同一商户订单下的关联交易动作列表。
     */
    @Test
    void shouldQueryTransactionsByMerchantOrderNo() {
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                new InMemoryTransactionIdempotencyService(),
                new CapturingTransactionEventOutboxService(),
                new CapturingTransactionRecordService(),
                List.of(),
                new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.PROCESSING)));

        PaymentCreateCommandDTO commandDTO = baseCommand();
        commandDTO.setAmount(null);
        commandDTO.setCurrency(null);
        PaymentCreateCommandDTO.TransactionInfoDTO transactionInfoDTO = new PaymentCreateCommandDTO.TransactionInfoDTO();
        transactionInfoDTO.setTransactionId(SOURCE_TRANSACTION_ID);
        transactionInfoDTO.setSourceTransactionDateTime(LocalDateTime.of(2026, 7, 12, 10, 30));
        transactionInfoDTO.setRootTransactionDateTime(LocalDateTime.of(2026, 7, 12, 10, 30));
        commandDTO.setTransactionInfo(transactionInfoDTO);

        PaymentQueryResultDTO resultDTO = service.query(commandDTO);

        assertThat(resultDTO.getMerchantId()).isEqualTo("200001");
        assertThat(resultDTO.getMerchantOrderNo()).isEqualTo("M202607120001");
        assertThat(resultDTO.getTransactionInfo()).hasSize(1);
        assertThat(resultDTO.getTransactionInfo().get(0).getTransactionId()).isEqualTo(SOURCE_TRANSACTION_ID);
        assertThat(resultDTO.getTransactionInfo().get(0).getCode())
                .isEqualTo(OpenApiResultCode.TRANSACTION_SUCCESS.getCode());
        assertThat(resultDTO.getTransactionInfo().get(0).getMerchantWebsite())
                .isEqualTo("https://merchant.example.com/checkout");
        assertThat(resultDTO.getTransactionInfo().get(0).getRootTransactionDateTime())
                .isEqualTo(LocalDateTime.of(2026, 7, 12, 10, 30));
    }

    /**
     * 后续动作必须使用调用链传入的动作时间和根主单时间，禁止从平台交易号解析分片。
     */
    @Test
    void shouldLocateSourceOrderWithExplicitActionAndRootShardingTimes() {
        CapturingTransactionRecordService transactionRecordService = new CapturingTransactionRecordService();
        CapturingPaymentChannelInvokeService channelInvokeService = new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.SUCCESS));
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                new InMemoryTransactionIdempotencyService(),
                new CapturingTransactionEventOutboxService(),
                transactionRecordService,
                List.of(),
                channelInvokeService);
        PaymentCreateCommandDTO commandDTO = followUpCommand(PaymentTransactionTypeEnum.CAPTURE, new BigDecimal("5.00"));
        commandDTO.setTransactionDateTime(LocalDateTime.of(2026, 7, 14, 16, 16));

        PaymentCreateResultDTO resultDTO = service.capture(commandDTO);

        assertThat(resultDTO.getOperationId()).isEqualTo(SOURCE_OPERATION_ID);
        assertThat(transactionRecordService.sourceLookupTransactionId).isEqualTo(SOURCE_TRANSACTION_ID);
        assertThat(transactionRecordService.sourceLookupDateTime)
                .isEqualTo(LocalDateTime.of(2026, 7, 12, 10, 30));
        assertThat(transactionRecordService.rootLookupDateTime)
                .isEqualTo(LocalDateTime.of(2026, 7, 12, 10, 30));
        assertThat(channelInvokeService.commandDTO).isSameAs(commandDTO);
    }

    /**
     * 缺少显式源交易分片时间时必须拒绝，不能退回交易号解析。
     */
    @Test
    void shouldRejectFollowUpWhenSourceTransactionDateTimeIsMissing() {
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                new EmptyInitialTransactionIdempotencyService(),
                new CapturingTransactionEventOutboxService(),
                new CapturingTransactionRecordService(),
                List.of(),
                new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.SUCCESS)));
        PaymentCreateCommandDTO commandDTO = followUpCommand(PaymentTransactionTypeEnum.CAPTURE, new BigDecimal("5.00"));
        commandDTO.getTransactionInfo().setSourceTransactionDateTime(null);
        commandDTO.setTransactionDateTime(LocalDateTime.of(2026, 7, 14, 16, 17));

        assertThatThrownBy(() -> service.capture(commandDTO))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("sourceTransactionDateTime");
    }

    /**
     * 风控拒绝时必须短路，不应继续执行渠道路由和扣款请求。
     */
    @Test
    void shouldReturnFailedWhenRiskRejected() {
        InMemoryTransactionIdempotencyService idempotencyService = new InMemoryTransactionIdempotencyService();
        CapturingTransactionEventOutboxService eventOutboxService = new CapturingTransactionEventOutboxService();
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.REJECT), idempotencyService, eventOutboxService, List.of());
        PaymentCreateCommandDTO commandDTO = baseCommand();

        PaymentCreateResultDTO resultDTO = service.createAuthorization(commandDTO);

        assertThat(resultDTO.getStatus()).isEqualTo(PaymentTransactionStatusEnum.FAILED.getCode());
        assertThat(resultDTO.getProcessStage()).isEqualTo(PaymentProcessStageEnum.FINISHED.getCode());
        assertThat(resultDTO.getFailReasonCode()).isEqualTo(PaymentFailureReasonEnum.RISK_REJECTED.getCode());
        assertThat(eventOutboxService.eventDO).isNotNull();
        assertThat(eventOutboxService.eventDO.getTransactionId()).isEqualTo(resultDTO.getTransactionId());
        assertThat(eventOutboxService.events)
                .extracting(TransactionEventOutboxDO::getEventType)
                .containsExactly("TRANSACTION_CREATED", "TRANSACTION_STATUS_CHANGED");
        assertThat(eventOutboxService.events)
                .extracting(TransactionEventOutboxDO::getTransactionDateTime)
                .containsOnly(commandDTO.getTransactionDateTime());
    }

    /**
     * 风控要求 3DS 时交易进入挂起状态，等待付款人完成后续动作。
     */
    @Test
    void shouldReturnPendingWhenRiskRequiresThreeDs() {
        InMemoryTransactionIdempotencyService idempotencyService = new InMemoryTransactionIdempotencyService();
        CapturingTransactionEventOutboxService eventOutboxService = new CapturingTransactionEventOutboxService();
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.REQUIRE_3DS), idempotencyService, eventOutboxService, List.of());
        PaymentCreateCommandDTO commandDTO = baseCommand();

        PaymentCreateResultDTO resultDTO = service.createAuthorization(commandDTO);

        assertThat(resultDTO.getStatus()).isEqualTo(PaymentTransactionStatusEnum.PENDING.getCode());
        assertThat(resultDTO.getProcessStage()).isEqualTo(PaymentProcessStageEnum.WAITING_3DS.getCode());
        assertThat(resultDTO.getPendingReasonCode()).isEqualTo(PaymentPendingReasonEnum.NEED_REDIRECT.getCode());
        assertThat(eventOutboxService.eventDO).isNull();
    }

    /**
     * 人工复核未开放时，遗留复核结论形成确定的风控失败终态，不能继续请求渠道。
     */
    @Test
    void shouldRejectWhenRiskRequiresUnavailableReview() {
        InMemoryTransactionIdempotencyService idempotencyService = new InMemoryTransactionIdempotencyService();
        CapturingTransactionEventOutboxService eventOutboxService = new CapturingTransactionEventOutboxService();
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.REVIEW), idempotencyService, eventOutboxService, List.of());
        PaymentCreateCommandDTO commandDTO = baseCommand();

        PaymentCreateResultDTO resultDTO = service.createAuthorization(commandDTO);

        assertThat(resultDTO.getStatus()).isEqualTo(PaymentTransactionStatusEnum.FAILED.getCode());
        assertThat(resultDTO.getProcessStage()).isEqualTo(PaymentProcessStageEnum.FINISHED.getCode());
        assertThat(resultDTO.getPendingReasonCode()).isNull();
        assertThat(resultDTO.getFailReasonCode()).isEqualTo(PaymentFailureReasonEnum.RISK_REJECTED.getCode());
        assertThat(eventOutboxService.eventDO).isNotNull();
    }

    /**
     * 风控无响应或异常空响应时按拒绝处理，避免风控不可用时误放行交易。
     */
    @Test
    void shouldFailClosedWhenRiskDecisionIsEmpty() {
        InMemoryTransactionIdempotencyService idempotencyService = new InMemoryTransactionIdempotencyService();
        CapturingTransactionEventOutboxService eventOutboxService = new CapturingTransactionEventOutboxService();
        PaymentTransactionServiceImpl service = newService(
                commandDTO -> null, idempotencyService, eventOutboxService, List.of());
        PaymentCreateCommandDTO commandDTO = baseCommand();

        PaymentCreateResultDTO resultDTO = service.createAuthorization(commandDTO);

        assertThat(resultDTO.getStatus()).isEqualTo(PaymentTransactionStatusEnum.FAILED.getCode());
        assertThat(resultDTO.getFailReasonCode()).isEqualTo(PaymentFailureReasonEnum.RISK_REJECTED.getCode());
        assertThat(eventOutboxService.eventDO).isNotNull();
        assertThat(eventOutboxService.eventDO.getTransactionId()).isEqualTo(resultDTO.getTransactionId());
    }

    /**
     * 相同商户、商户订单号和交易类型重复请求时应返回第一次创建的交易结果快照。
     */
    @Test
    void shouldReturnFirstResultWhenMerchantRepeatsSameCreateRequest() {
        InMemoryTransactionIdempotencyService idempotencyService = new InMemoryTransactionIdempotencyService();
        CapturingTransactionEventOutboxService eventOutboxService = new CapturingTransactionEventOutboxService();
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS), idempotencyService, eventOutboxService, List.of());
        PaymentCreateCommandDTO commandDTO = baseCommand();

        PaymentCreateResultDTO firstResult = service.createAuthorization(commandDTO);
        PaymentCreateResultDTO repeatedResult = service.createAuthorization(commandDTO);

        assertThat(repeatedResult.getTransactionId()).isEqualTo(firstResult.getTransactionId());
        assertThat(repeatedResult.getOperationId()).isEqualTo(firstResult.getOperationId());
        assertThat(idempotencyService.records)
                .hasSize(2)
                .containsKeys(
                        "TRANSACTION_OPERATION:200001:AUTH202607120001:AUTHORIZATION",
                        "MERCHANT_ORDER_FLOW:200001:M202607120001");
    }

    /**
     * 分布式锁获取失败且数据库还没有幂等结果时，应提示调用方稍后重试。
     */
    @Test
    void shouldReturnProcessingWhenConcurrentRequestCannotAcquireLock() {
        InMemoryTransactionIdempotencyService idempotencyService = new InMemoryTransactionIdempotencyService();
        CapturingTransactionEventOutboxService eventOutboxService = new CapturingTransactionEventOutboxService();
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS), idempotencyService, eventOutboxService, List.of(new RejectingRedisLockService()));
        PaymentCreateCommandDTO commandDTO = baseCommand();

        assertThatThrownBy(() -> service.createAuthorization(commandDTO))
                .hasMessage("The network is busy, please try again later");
    }

    /**
     * 首次交易锁应使用环境隔离的脱敏 Key，并在本地准备事务提交后、渠道调用前释放。
     */
    @Test
    void shouldUseGovernedInitialLockKeysAndReleaseLocksBeforeChannelInvocation() {
        TrackingRedisLockService lockService = new TrackingRedisLockService();
        boolean[] locksHeldAtChannelInvocation = {false};
        CapturingPaymentChannelInvokeService channelInvokeService = new CapturingPaymentChannelInvokeService(
                channelResponse(ChannelTradeStatus.SUCCESS),
                () -> locksHeldAtChannelInvocation[0] = lockService.hasActiveLocks());
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                new InMemoryTransactionIdempotencyService(),
                new CapturingTransactionEventOutboxService(),
                List.of(lockService),
                channelInvokeService);

        service.createAuthorization(baseCommand());

        assertThat(lockService.lockTtlByKey).hasSize(2);
        assertThat(lockService.lockTtlByKey.keySet())
                .anyMatch(key -> key.matches("acquiring:local:lock:payment:\\{[0-9a-f]{64}}:operation"))
                .anyMatch(key -> key.matches("acquiring:local:lock:payment:\\{[0-9a-f]{64}}:merchant-order-flow"))
                .allSatisfy(key -> assertThat(key)
                        .doesNotContain("200001", "M202607120001", "transaction:", "service-payment", ":v1:"));
        assertThat(lockService.lockTtlByKey.values()).containsOnly(30L);
        assertThat(locksHeldAtChannelInvocation[0]).isFalse();
        assertThat(lockService.hasActiveLocks()).isFalse();
    }

    /**
     * Capture 锁应复用同一精简命名规则，并只覆盖本地准备阶段。
     */
    @Test
    void shouldUseGovernedCaptureLockKeyAndReleaseLockBeforeChannelInvocation() {
        TrackingRedisLockService lockService = new TrackingRedisLockService();
        boolean[] locksHeldAtChannelInvocation = {false};
        CapturingPaymentChannelInvokeService channelInvokeService = new CapturingPaymentChannelInvokeService(
                channelResponse(ChannelTradeStatus.SUCCESS),
                () -> locksHeldAtChannelInvocation[0] = lockService.hasActiveLocks());
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                new InMemoryTransactionIdempotencyService(),
                new CapturingTransactionEventOutboxService(),
                List.of(lockService),
                channelInvokeService);

        service.capture(followUpCommand(PaymentTransactionTypeEnum.CAPTURE, new BigDecimal("5.00")));

        assertThat(lockService.lockTtlByKey).hasSize(1);
        assertThat(lockService.lockTtlByKey.keySet())
                .allMatch(key -> key.matches("acquiring:local:lock:payment:\\{[0-9a-f]{64}}:operation"))
                .allSatisfy(key -> assertThat(key)
                        .doesNotContain("200001", SOURCE_TRANSACTION_ID, "CAPTURE202607120001",
                                "transaction:", "service-payment", ":v1:"));
        assertThat(lockService.lockTtlByKey.values()).containsOnly(30L);
        assertThat(locksHeldAtChannelInvocation[0]).isFalse();
        assertThat(lockService.hasActiveLocks()).isFalse();
    }

    /**
     * 准备事务已提交后，即使 Redis 解锁异常，也应依赖租约自然过期并继续调用渠道。
     */
    @Test
    void shouldContinueChannelInvocationWhenPreparationLockReleaseFails() {
        FailingUnlockRedisLockService lockService = new FailingUnlockRedisLockService();
        CapturingPaymentChannelInvokeService channelInvokeService =
                new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.SUCCESS));
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                new InMemoryTransactionIdempotencyService(),
                new CapturingTransactionEventOutboxService(),
                List.of(lockService),
                channelInvokeService);

        PaymentCreateResultDTO resultDTO = service.createAuthorization(baseCommand());

        assertThat(resultDTO.getStatus()).isEqualTo(PaymentTransactionStatusEnum.SUCCESS.getCode());
        assertThat(channelInvokeService.commandDTO).isNotNull();
        assertThat(lockService.unlockAttempts).isEqualTo(2);
    }

    /**
     * 渠道同步返回成功时，平台创建结果应映射为成功终态。
     */
    @Test
    void shouldReturnSuccessWhenChannelApproved() {
        InMemoryTransactionIdempotencyService idempotencyService = new InMemoryTransactionIdempotencyService();
        CapturingTransactionEventOutboxService eventOutboxService = new CapturingTransactionEventOutboxService();
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS), idempotencyService, eventOutboxService, List.of(),
                new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.SUCCESS)));

        PaymentCreateResultDTO resultDTO = service.createAuthorization(baseCommand());

        assertThat(resultDTO.getStatus()).isEqualTo(PaymentTransactionStatusEnum.SUCCESS.getCode());
        assertThat(resultDTO.getProcessStage()).isEqualTo(PaymentProcessStageEnum.FINISHED.getCode());
        assertThat(resultDTO.getFailReasonCode()).isNull();
    }

    /**
     * 一步支付同步 AUTHORIZED 仅表示授权成功，必须等待 CAPTURED 回调或查询勾兑后才能标记付款成功。
     */
    @Test
    void shouldKeepPaymentPendingWhenSyncAuthorized() {
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                new InMemoryTransactionIdempotencyService(),
                new CapturingTransactionEventOutboxService(),
                List.of(),
                new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.AUTHORIZED)));

        PaymentCreateResultDTO resultDTO = service.createPayment(baseCommand());

        assertThat(resultDTO.getStatus()).isEqualTo(PaymentTransactionStatusEnum.PENDING.getCode());
        assertThat(resultDTO.getProcessStage()).isEqualTo(PaymentProcessStageEnum.WAITING_CALLBACK.getCode());
        assertThat(resultDTO.getPendingReasonCode()).isEqualTo(PaymentPendingReasonEnum.WAITING_CHANNEL_CALLBACK.getCode());
    }

    /**
     * 一步支付收到统一 CAPTURED 才代表资金动作成功，可映射为平台成功终态。
     */
    @Test
    void shouldMarkPaymentSuccessWhenCaptured() {
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                new InMemoryTransactionIdempotencyService(),
                new CapturingTransactionEventOutboxService(),
                List.of(),
                new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.CAPTURED)));

        PaymentCreateResultDTO resultDTO = service.createPayment(baseCommand());

        assertThat(resultDTO.getStatus()).isEqualTo(PaymentTransactionStatusEnum.SUCCESS.getCode());
        assertThat(resultDTO.getProcessStage()).isEqualTo(PaymentProcessStageEnum.FINISHED.getCode());
    }

    /**
     * 渠道同步返回失败时，平台结果只暴露平台失败码；渠道真实原因后续应落交互日志或交易附属信息。
     */
    @Test
    void shouldReturnFailedWhenChannelDeclined() {
        InMemoryTransactionIdempotencyService idempotencyService = new InMemoryTransactionIdempotencyService();
        CapturingTransactionEventOutboxService eventOutboxService = new CapturingTransactionEventOutboxService();
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS), idempotencyService, eventOutboxService, List.of(),
                new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.FAILED)));

        PaymentCreateResultDTO resultDTO = service.createAuthorization(baseCommand());

        assertThat(resultDTO.getStatus()).isEqualTo(PaymentTransactionStatusEnum.FAILED.getCode());
        assertThat(resultDTO.getProcessStage()).isEqualTo(PaymentProcessStageEnum.FINISHED.getCode());
        assertThat(resultDTO.getFailReasonCode()).isEqualTo(PaymentFailureReasonEnum.CHANNEL_DECLINED.getCode());
        assertThat(resultDTO.getMerchantResponseCode()).isEqualTo(OpenApiResultCode.CHANNEL_RETURNED_ERROR.getCode());
        assertThat(resultDTO.getMerchantResponseMessage())
                .isEqualTo("The transaction was declined by the issuer bank. "
                        + "Check the original order, then ask the payer to contact their bank "
                        + "or use another payment method when applicable.");
        assertThat(resultDTO.getMerchantResponseMessage()).doesNotContain("05", "Declined");
    }

    /**
     * MPGS result=ERROR 已形成确定失败时，对外仅返回受控的渠道失败说明，不透传渠道技术或参数原文。
     */
    @Test
    void shouldReturnGenericMerchantMessageWhenMpgsResultError() {
        ChannelPaymentResponse response = channelResponse(ChannelTradeStatus.FAILED);
        response.setRawChannelStatus("ERROR");
        response.setChannelResponseCode("INVALID_REQUEST");
        response.setChannelResponseMessage("Unexpected parameter 'authentication.threeDs.acsEci'");
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS),
                new InMemoryTransactionIdempotencyService(),
                new CapturingTransactionEventOutboxService(),
                List.of(),
                new CapturingPaymentChannelInvokeService(response));

        PaymentCreateResultDTO resultDTO = service.createPayment(baseCommand());

        assertThat(resultDTO.getStatus()).isEqualTo(PaymentTransactionStatusEnum.FAILED.getCode());
        assertThat(resultDTO.getMerchantResponseCode()).isEqualTo(OpenApiResultCode.CHANNEL_RETURNED_ERROR.getCode());
        assertThat(resultDTO.getMerchantResponseMessage())
                .isEqualTo("The transaction was declined by the issuer bank. "
                        + "Check the original order, then ask the payer to contact their bank "
                        + "or use another payment method when applicable.");
        assertThat(resultDTO.getMerchantResponseMessage()).doesNotContain("Unexpected parameter");
    }

    /**
     * 渠道要求跳转时，平台交易应进入 3DS 等待状态。
     */
    @Test
    void shouldReturnPendingWhenChannelNeedsRedirect() {
        InMemoryTransactionIdempotencyService idempotencyService = new InMemoryTransactionIdempotencyService();
        CapturingTransactionEventOutboxService eventOutboxService = new CapturingTransactionEventOutboxService();
        PaymentTransactionServiceImpl service = newService(
                riskDecision(PaymentRiskDecisionEnum.PASS), idempotencyService, eventOutboxService, List.of(),
                new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.NEED_REDIRECT)));

        PaymentCreateResultDTO resultDTO = service.createAuthorization(baseCommand());

        assertThat(resultDTO.getStatus()).isEqualTo(PaymentTransactionStatusEnum.PENDING.getCode());
        assertThat(resultDTO.getProcessStage()).isEqualTo(PaymentProcessStageEnum.WAITING_3DS.getCode());
        assertThat(resultDTO.getPendingReasonCode()).isEqualTo(PaymentPendingReasonEnum.NEED_REDIRECT.getCode());
    }

    private PaymentCreateCommandDTO baseCommand() {
        PaymentCreateCommandDTO commandDTO = new PaymentCreateCommandDTO();
        commandDTO.setMerchantId("200001");
        commandDTO.setMerchantOrderNo("M202607120001");
        commandDTO.setMerchantOrderId("AUTH202607120001");
        commandDTO.setAmount(new BigDecimal("12.34"));
        commandDTO.setCurrency("USD");
        return commandDTO;
    }

    private PaymentCreateCommandDTO followUpCommand(PaymentTransactionTypeEnum transactionTypeEnum, BigDecimal amount) {
        PaymentCreateCommandDTO commandDTO = new PaymentCreateCommandDTO();
        commandDTO.setMerchantId("200001");
        commandDTO.setMerchantOrderNo(transactionTypeEnum.getCode() + "202607120001");
        commandDTO.setMerchantOrderId(transactionTypeEnum.getCode() + "202607120001");
        commandDTO.setAmount(amount);
        commandDTO.setCurrency("USD");
        commandDTO.setTransactionType(transactionTypeEnum.getCode());
        commandDTO.setTransactionDateTime(LocalDateTime.of(2026, 7, 13, 11, 30));
        PaymentCreateCommandDTO.TransactionInfoDTO transactionInfoDTO = new PaymentCreateCommandDTO.TransactionInfoDTO();
        transactionInfoDTO.setSourceTransactionId(SOURCE_TRANSACTION_ID);
        transactionInfoDTO.setSourceTransactionDateTime(LocalDateTime.of(2026, 7, 12, 10, 30));
        transactionInfoDTO.setRootTransactionDateTime(LocalDateTime.of(2026, 7, 12, 10, 30));
        commandDTO.setTransactionInfo(transactionInfoDTO);
        return commandDTO;
    }

    private PaymentRiskInvokeService riskDecision(PaymentRiskDecisionEnum decisionEnum) {
        return commandDTO -> {
            PaymentRiskDecisionDTO decisionDTO = new PaymentRiskDecisionDTO();
            decisionDTO.setPassed(decisionEnum.isAllowProceed());
            decisionDTO.setDecision(decisionEnum.getCode());
            return decisionDTO;
        };
    }

    private PaymentTransactionServiceImpl newService(PaymentRiskInvokeService riskInvokeService,
                                                     InMemoryTransactionIdempotencyService idempotencyService,
                                                     CapturingTransactionEventOutboxService eventOutboxService,
                                                     List<DistributedLockService> redisLockServices) {
        return newService(riskInvokeService, idempotencyService, eventOutboxService, new CapturingTransactionRecordService(), redisLockServices,
                new CapturingPaymentChannelInvokeService(channelResponse(ChannelTradeStatus.PROCESSING)));
    }

    private PaymentTransactionServiceImpl newService(PaymentRiskInvokeService riskInvokeService,
                                                     InMemoryTransactionIdempotencyService idempotencyService,
                                                     CapturingTransactionEventOutboxService eventOutboxService,
                                                     List<DistributedLockService> redisLockServices,
                                                     PaymentChannelInvokeService channelInvokeService) {
        return newService(riskInvokeService, idempotencyService, eventOutboxService, new CapturingTransactionRecordService(), redisLockServices, channelInvokeService);
    }

    private PaymentTransactionServiceImpl newService(PaymentRiskInvokeService riskInvokeService,
                                                     InMemoryTransactionIdempotencyService idempotencyService,
                                                     CapturingTransactionEventOutboxService eventOutboxService,
                                                     CapturingTransactionRecordService transactionRecordService,
                                                     List<DistributedLockService> redisLockServices,
                                                     PaymentChannelInvokeService channelInvokeService) {
        return newService(riskInvokeService, idempotencyService, eventOutboxService, transactionRecordService,
                redisLockServices, channelInvokeService, routeService(), exchangeRateService());
    }

    private PaymentTransactionServiceImpl newService(PaymentRiskInvokeService riskInvokeService,
                                                     InMemoryTransactionIdempotencyService idempotencyService,
                                                     CapturingTransactionEventOutboxService eventOutboxService,
                                                     CapturingTransactionRecordService transactionRecordService,
                                                     List<DistributedLockService> redisLockServices,
                                                     PaymentChannelInvokeService channelInvokeService,
                                                     PaymentChannelRouteService routeService,
                                                     PaymentExchangeRateService exchangeRateService) {
        return new PaymentTransactionServiceImpl(
                isoDictionaryService(),
                riskInvokeService,
                routeService,
                channelInvokeService,
                exchangeRateService,
                idempotencyService,
                eventOutboxService,
                transactionRecordService,
                new DefaultTransactionStateMachineService(),
                redisLockServices.isEmpty()
                        ? new AlwaysAvailableDistributedLockService()
                        : redisLockServices.get(0));
    }

    private PaymentChannelRouteService routeService() {
        return new PaymentChannelRouteService() {
            @Override
            public PaymentRouteResultDTO route(PaymentCreateCommandDTO commandDTO) {
                return routeResult(commandDTO.getCurrency(), "TESTDEVMER031");
            }

            @Override
            public PaymentRouteResultDTO restore(String channelCode,
                                                 Long channelId,
                                                 Long midConfigId,
                                                 String fallbackMidNo) {
                PaymentRouteResultDTO routeResultDTO = routeResult(null, fallbackMidNo);
                routeResultDTO.setChannelCode(channelCode);
                routeResultDTO.setChannelId(channelId);
                routeResultDTO.setMidConfigId(midConfigId);
                return routeResultDTO;
            }
        };
    }

    private static class CapturingFixedRouteService implements PaymentChannelRouteService {

        private int routeCalls;
        private int restoreCalls;

        @Override
        public PaymentRouteResultDTO route(PaymentCreateCommandDTO commandDTO) {
            routeCalls++;
            throw new AssertionError("fixed checkout route must not be recalculated");
        }

        @Override
        public PaymentRouteResultDTO restore(String channelCode, Long channelId, Long midConfigId, String fallbackMidNo) {
            restoreCalls++;
            PaymentRouteResultDTO result = PaymentRouteResultDTO.routed(channelCode);
            result.setChannelId(channelId);
            result.setMidConfigId(midConfigId);
            result.setRequestedCurrency("USD");
            result.setRoutedCurrency("USD");
            return result;
        }
    }

    private PaymentRouteResultDTO routeResult(String currency, String midNo) {
        PaymentRouteResultDTO routeResultDTO = PaymentRouteResultDTO.routed("MPGS");
        routeResultDTO.setChannelId(101L);
        routeResultDTO.setMidConfigId(1001L);
        routeResultDTO.setMidNo(midNo);
        routeResultDTO.setRequestedCurrency(currency);
        routeResultDTO.setRoutedCurrency(currency);
        return routeResultDTO;
    }

    private PaymentExchangeRateService exchangeRateService() {
        return (baseCurrency, quoteCurrency, atTime) -> {
            if ("CNY".equalsIgnoreCase(baseCurrency) && "USD".equalsIgnoreCase(quoteCurrency)) {
                PaymentExchangeRateDTO dto = new PaymentExchangeRateDTO();
                dto.setRateId(1001L);
                dto.setRawRateId(901L);
                dto.setRuleId(801L);
                dto.setBaseCurrency("CNY");
                dto.setQuoteCurrency("USD");
                dto.setSourceCode("TEST");
                dto.setFinalRate(new BigDecimal("0.14000000"));
                dto.setAdjustDescription("CNY/USD transaction rate");
                dto.setEffectiveTime(LocalDateTime.of(2026, 7, 12, 10, 0));
                return Optional.of(dto);
            }
            return Optional.empty();
        };
    }

    private ChannelPaymentResponse channelResponse(ChannelTradeStatus tradeStatus) {
        ChannelPaymentResponse response = new ChannelPaymentResponse();
        response.setChannelCode("MPGS");
        response.setChannelTradeStatus(tradeStatus.getCode());
        boolean approved = ChannelTradeStatus.FAILED != tradeStatus;
        response.setChannelResponseCode(approved ? "00" : "05");
        response.setChannelResponseMessage(approved ? "Approved" : "Declined");
        response.setAuthCode(approved ? "123456" : null);
        response.setRrn(approved ? "RCPT001" : null);
        response.setAcquirerReferenceNo(approved ? "REF001" : null);
        return response;
    }

    private IsoDictionaryService isoDictionaryService() {
        return new IsoDictionaryService() {
            @Override
            public List<IsoCountryInfo> listCountries() {
                return List.of();
            }

            @Override
            public List<IsoCountryInfo> listCountriesByCodes(String alpha2, String alpha3, String numeric) {
                return List.of();
            }

            @Override
            public List<IsoCountryInfo> searchCountries(String keyword) {
                return List.of();
            }

            @Override
            public Optional<IsoCountryInfo> getCountry(String value) {
                return Optional.empty();
            }

            @Override
            public List<IsoCountryInfo> listCountriesByContinent(String continentCode) {
                return List.of();
            }

            @Override
            public List<IsoCountryInfo> listCountriesByCurrency(String currencyAlpha3Code) {
                return List.of();
            }

            @Override
            public List<IsoCurrencyInfo> listCurrencies() {
                return List.of(usdCurrencyInfo(), cnyCurrencyInfo(), eurCurrencyInfo());
            }

            @Override
            public List<IsoCurrencyInfo> listCurrenciesByCodes(String alphabeticCode, String numericCode) {
                return listCurrencies().stream()
                        .filter(currency -> alphabeticCode == null || alphabeticCode.equals(currency.alphabeticCode()))
                        .filter(currency -> numericCode == null || numericCode.equals(currency.numericCode()))
                        .toList();
            }

            @Override
            public List<IsoCurrencyPresentationInfo> listCurrencyPresentations() {
                return List.of();
            }

            @Override
            public List<IsoCurrencyInfo> searchCurrencies(String keyword) {
                return List.of(usdCurrencyInfo(), cnyCurrencyInfo(), eurCurrencyInfo());
            }

            @Override
            public Optional<IsoCurrencyInfo> getCurrency(String value) {
                if ("USD".equalsIgnoreCase(value)) {
                    return Optional.of(usdCurrencyInfo());
                }
                if ("CNY".equalsIgnoreCase(value)) {
                    return Optional.of(cnyCurrencyInfo());
                }
                if ("EUR".equalsIgnoreCase(value)) {
                    return Optional.of(eurCurrencyInfo());
                }
                return Optional.empty();
            }

            @Override
            public boolean isCurrencyFractionValid(BigDecimal amount, String currencyValue) {
                return true;
            }

            @Override
            public long toMinorUnit(BigDecimal amount, String currencyValue) {
                return amount.movePointRight(2).longValueExact();
            }

            private IsoCurrencyInfo usdCurrencyInfo() {
                return new IsoCurrencyInfo("USD", "840", "US Dollar", "美元", 2, 100L, new BigDecimal("0.01"), "$");
            }

            private IsoCurrencyInfo cnyCurrencyInfo() {
                return new IsoCurrencyInfo("CNY", "156", "Yuan Renminbi", "人民币", 2, 100L, new BigDecimal("0.01"), "¥");
            }

            private IsoCurrencyInfo eurCurrencyInfo() {
                return new IsoCurrencyInfo("EUR", "978", "Euro", "欧元", 2, 100L, new BigDecimal("0.01"), "€");
            }
        };
    }

    private static class CapturingTransactionRecordService implements TransactionRecordService {

        private PaymentCreateCommandDTO commandDTO;

        private PaymentRouteResultDTO routeResultDTO;

        private ChannelPaymentResponse channelResponse;

        private PaymentChannelInvokeResultDTO channelInvokeResultDTO;

        private ChannelPaymentResponse resultChannelResponse;

        private PaymentChannelInvokeResultDTO resultChannelInvokeResultDTO;

        private PaymentCreateResultDTO resultDTO;
        /**
         * 恢复已准备交易时读取原资金渠道请求的次数。
         */
        private int originalChannelRequestLookups;
        /**
         * 最近一次源交易查询收到的平台交易号。
         */
        private String sourceLookupTransactionId;
        /**
         * 最近一次源交易查询收到的动作真实分片时间。
         */
        private LocalDateTime sourceLookupDateTime;
        /**
         * 最近一次源交易查询收到的生命周期主单真实分片时间。
         */
        private LocalDateTime rootLookupDateTime;
        /**
         * 模拟数据库 INIT -> SENT 抢占结果。
         */
        private boolean submissionClaimAllowed = true;
        /**
         * 渠道提交抢占次数。
         */
        private int submissionClaimCount;
        /**
         * 主库已提交的权威状态；为空时保持普通测试事实。
         */
        private String authoritativeTransactionStatus;
        /**
         * 恢复路径从主库读取动作单的次数。
         */
        private int primaryOperationLookups;
        /**
         * 恢复路径从主库读取主单的次数。
         */
        private int primaryOrderLookups;
        /**
         * 恢复路径从主库读取原渠道请求的次数。
         */
        private int primaryChannelRequestLookups;

        private PaymentRiskDecisionEnum riskDecisionEnum;

        private int currencyExponent;

        private TransactionFollowUpRecordDTO followUpRecordDTO;

        private String sourceTransactionType = PaymentTransactionTypeEnum.AUTHORIZATION.getCode();

        private BigDecimal sourceTransactionAmount = new BigDecimal("12.34");

        private BigDecimal sourceAuthorizedAmount = new BigDecimal("12.34");

        private BigDecimal sourceCapturedAmount = BigDecimal.ZERO;

        private BigDecimal sourceAvailableRefundAmount = new BigDecimal("5.00");

        /**
         * 捕获渠道调用前落库的初始交易参数，供用例核对准备阶段的交易事实。
         */
        @Override
        public void recordInitialTransaction(PaymentCreateCommandDTO commandDTO,
                                             PaymentRouteResultDTO routeResultDTO,
                                             PaymentChannelInvokeResultDTO channelInvokeResultDTO,
                                             PaymentCreateResultDTO resultDTO,
                                             PaymentRiskDecisionEnum riskDecisionEnum,
                                             int currencyExponent) {
            this.commandDTO = commandDTO;
            this.routeResultDTO = routeResultDTO;
            this.channelInvokeResultDTO = channelInvokeResultDTO;
            this.channelResponse = channelInvokeResultDTO == null ? null : channelInvokeResultDTO.getChannelResponse();
            this.resultDTO = resultDTO;
            this.riskDecisionEnum = riskDecisionEnum;
            this.currencyExponent = currencyExponent;
        }

        /**
         * 模拟 INIT 渠道请求的数据库 CAS 抢占成功，允许当前调用方执行一次 PSP 请求。
         */
        @Override
        public boolean claimInitialChannelSubmission(String requestId, LocalDateTime transactionDateTime) {
            submissionClaimCount++;
            return submissionClaimAllowed && StringUtils.hasText(requestId) && transactionDateTime != null;
        }

        /**
         * 捕获渠道返回后的最终结果参数，与准备阶段快照分开供断言比较。
         */
        @Override
        public void completeInitialChannelResult(PaymentCreateCommandDTO commandDTO,
                                                 PaymentRouteResultDTO routeResultDTO,
                                                 PaymentChannelInvokeResultDTO channelInvokeResultDTO,
                                                 PaymentCreateResultDTO resultDTO,
                                                 PaymentRiskDecisionEnum riskDecisionEnum,
                                                 int currencyExponent) {
            this.commandDTO = commandDTO;
            this.routeResultDTO = routeResultDTO;
            this.resultChannelInvokeResultDTO = channelInvokeResultDTO;
            this.resultChannelResponse = channelInvokeResultDTO == null ? null : channelInvokeResultDTO.getChannelResponse();
            this.resultDTO = resultDTO;
            this.riskDecisionEnum = riskDecisionEnum;
            this.currencyExponent = currencyExponent;
        }

        /**
         * 模拟首次交易渠道结果 CAS 成功，并保留结果供后续断言。
         */
        @Override
        public boolean completeInitialChannelResultAndReport(PaymentCreateCommandDTO commandDTO,
                                                             PaymentRouteResultDTO routeResultDTO,
                                                             PaymentChannelInvokeResultDTO channelInvokeResultDTO,
                                                             PaymentCreateResultDTO resultDTO,
                                                             PaymentRiskDecisionEnum riskDecisionEnum,
                                                             int currencyExponent) {
            completeInitialChannelResult(commandDTO, routeResultDTO, channelInvokeResultDTO,
                    resultDTO, riskDecisionEnum, currencyExponent);
            return true;
        }

        /**
         * 模拟渠道提交前本地失败对 INIT 请求的 CAS 抢占成功。
         */
        @Override
        public boolean claimInitialPreChannelFailure(String requestId, LocalDateTime transactionDateTime) {
            return StringUtils.hasText(requestId) && transactionDateTime != null;
        }

        /**
         * 根据测试中已捕获的初始交易或固定源交易标识构造主单，其他条件返回未命中。
         */
        @Override
        public TransactionOrderDO findOrder(LocalDateTime transactionDateTime, String operationId) {
            if (isRecordedInitialOperation(transactionDateTime, operationId)) {
                TransactionOrderDO orderDO = new TransactionOrderDO();
                orderDO.setOperationId(resultDTO.getOperationId());
                orderDO.setRootTransactionId(resultDTO.getTransactionId());
                orderDO.setLatestTransactionId(resultDTO.getTransactionId());
                orderDO.setMerchantId(commandDTO.getMerchantId());
                orderDO.setMerchantOrderNo(commandDTO.getMerchantOrderNo());
                orderDO.setMerchantOrderId(commandDTO.getMerchantOrderId());
                orderDO.setTransactionType(resultDTO.getTransactionType());
                orderDO.setPaymentMethod(commandDTO.getPaymentMethod());
                orderDO.setTransactionStatus(PaymentTransactionStatusEnum.PROCESSING.getCode());
                orderDO.setProcessStage(PaymentProcessStageEnum.CHANNEL_REQUESTING.getCode());
                orderDO.setLabelCurrency(commandDTO.getLabelCurrency());
                orderDO.setLabelCurrencyExponent(commandDTO.getLabelCurrencyExponent());
                orderDO.setLabelAmount(commandDTO.getLabelAmount());
                orderDO.setLabelAuthorizedAmount(BigDecimal.ZERO);
                orderDO.setLabelAuthorizedCancelAmount(BigDecimal.ZERO);
                orderDO.setLabelCapturedAmount(BigDecimal.ZERO);
                orderDO.setLabelRefundedAmount(BigDecimal.ZERO);
                orderDO.setLabelChargebackAmount(BigDecimal.ZERO);
                orderDO.setLabelAvailableCaptureAmount(BigDecimal.ZERO);
                orderDO.setLabelAvailableRefundAmount(BigDecimal.ZERO);
                orderDO.setTransactionCurrency(commandDTO.getTransactionCurrency());
                orderDO.setTransactionAmount(commandDTO.getTransactionAmount());
                orderDO.setAuthorizedAmount(BigDecimal.ZERO);
                orderDO.setCapturedAmount(BigDecimal.ZERO);
                orderDO.setRefundedAmount(BigDecimal.ZERO);
                orderDO.setAvailableCaptureAmount(BigDecimal.ZERO);
                orderDO.setAvailableRefundAmount(BigDecimal.ZERO);
                orderDO.setCurrencyExponent(2);
                orderDO.setTransactionDateTime(transactionDateTime);
                orderDO.setTransactionUtcTime(transactionDateTime);
                orderDO.setTransactionTimeZone("Asia/Shanghai");
                orderDO.setInternalRiskDecision(riskDecisionEnum.getCode());
                orderDO.setChannelId(routeResultDTO.getChannelId());
                orderDO.setChannelCode(routeResultDTO.getChannelCode());
                orderDO.setChannelMidConfigId(routeResultDTO.getMidConfigId());
                orderDO.setChannelMerchantId(routeResultDTO.getMidNo());
                orderDO.setVersion(0);
                return orderDO;
            }
            if (!LocalDateTime.of(2026, 7, 12, 10, 30).equals(transactionDateTime)
                    || !SOURCE_OPERATION_ID.equals(operationId)) {
                return null;
            }
            TransactionOrderDO orderDO = new TransactionOrderDO();
            orderDO.setOperationId(SOURCE_OPERATION_ID);
            orderDO.setRootTransactionId(SOURCE_TRANSACTION_ID);
            orderDO.setLatestTransactionId(SOURCE_TRANSACTION_ID);
            orderDO.setMerchantId("200001");
            orderDO.setMerchantOrderNo("M202607120001");
            orderDO.setMerchantOrderId("AUTH202607120001");
            orderDO.setMerchantWebsite("https://merchant.example.com/checkout");
            orderDO.setTransactionType(sourceTransactionType);
            orderDO.setTransactionStatus(PaymentTransactionStatusEnum.SUCCESS.getCode());
            orderDO.setProcessStage(PaymentProcessStageEnum.FINISHED.getCode());
            orderDO.setLabelCurrency("USD");
            orderDO.setLabelCurrencyExponent(2);
            orderDO.setLabelAmount(sourceTransactionAmount);
            orderDO.setLabelAuthorizedAmount(sourceAuthorizedAmount);
            orderDO.setLabelAuthorizedCancelAmount(BigDecimal.ZERO);
            orderDO.setLabelCapturedAmount(sourceCapturedAmount);
            orderDO.setLabelRefundedAmount(BigDecimal.ZERO);
            orderDO.setLabelChargebackAmount(BigDecimal.ZERO);
            orderDO.setLabelAvailableCaptureAmount(new BigDecimal("12.34"));
            orderDO.setLabelAvailableRefundAmount(sourceAvailableRefundAmount);
            orderDO.setTransactionCurrency("USD");
            orderDO.setTransactionAmount(sourceTransactionAmount);
            orderDO.setAuthorizedAmount(sourceAuthorizedAmount);
            orderDO.setCapturedAmount(sourceCapturedAmount);
            orderDO.setRefundedAmount(BigDecimal.ZERO);
            orderDO.setAvailableCaptureAmount(new BigDecimal("12.34"));
            orderDO.setAvailableRefundAmount(sourceAvailableRefundAmount);
            orderDO.setCurrencyExponent(2);
            orderDO.setTransactionDateTime(transactionDateTime);
            orderDO.setTransactionUtcTime(LocalDateTime.of(2026, 7, 12, 2, 30));
            orderDO.setTransactionTimeZone("Asia/Shanghai");
            orderDO.setChannelId(101L);
            orderDO.setChannelCode("MPGS");
            orderDO.setChannelMidConfigId(1001L);
            orderDO.setChannelMerchantId("TESTDEVMER031");
            orderDO.setVersion(0);
            return orderDO;
        }

        @Override
        public TransactionOrderDO findOrderPrimary(LocalDateTime transactionDateTime, String operationId) {
            primaryOrderLookups++;
            TransactionOrderDO orderDO = findOrder(transactionDateTime, operationId);
            if (orderDO != null && StringUtils.hasText(authoritativeTransactionStatus)) {
                orderDO.setTransactionStatus(authoritativeTransactionStatus);
                orderDO.setProcessStage(PaymentProcessStageEnum.FINISHED.getCode());
            }
            return orderDO;
        }

        /**
         * 仅为固定源交易及其请款交易返回主单，模拟按平台交易号反查。
         */
        @Override
        public TransactionOrderDO findSourceOrderByTransactionId(String sourceTransactionId) {
            if (!SOURCE_TRANSACTION_ID.equals(sourceTransactionId) && !CAPTURE_TRANSACTION_ID.equals(sourceTransactionId)) {
                return null;
            }
            return findOrder(LocalDateTime.of(2026, 7, 12, 10, 30), SOURCE_OPERATION_ID);
        }

        /**
         * 记录后续动作显式传入的源交易和根交易分片时间，再复用固定测试主单。
         */
        @Override
        public TransactionOrderDO findSourceOrderByTransactionId(String sourceTransactionId,
                                                                 LocalDateTime sourceTransactionDateTime,
                                                                 LocalDateTime rootTransactionDateTime) {
            this.sourceLookupTransactionId = sourceTransactionId;
            this.sourceLookupDateTime = sourceTransactionDateTime;
            this.rootLookupDateTime = rootTransactionDateTime;
            return findSourceOrderByTransactionId(sourceTransactionId);
        }

        /**
         * 复用主单查询结果模拟数据库行锁读取，不额外实现并发控制。
         */
        @Override
        public TransactionOrderDO lockOrder(LocalDateTime transactionDateTime, String operationId) {
            return findOrder(transactionDateTime, operationId);
        }

        /**
         * 为已记录初始交易或固定源交易构造动作单，供后续交易校验读取渠道事实。
         */
        @Override
        public TransactionOperationDO findSourceOperationByTransactionId(String sourceTransactionId) {
            if (resultDTO != null && sourceTransactionId.equals(resultDTO.getTransactionId())) {
                TransactionOperationDO operationDO = new TransactionOperationDO();
                operationDO.setId(1L);
                operationDO.setOperationId(resultDTO.getOperationId());
                operationDO.setTransactionId(resultDTO.getTransactionId());
                operationDO.setMerchantId(commandDTO.getMerchantId());
                operationDO.setMerchantOrderNo(commandDTO.getMerchantOrderNo());
                operationDO.setMerchantOrderId(commandDTO.getMerchantOrderId());
                operationDO.setTransactionType(resultDTO.getTransactionType());
                operationDO.setTransactionStatus(PaymentTransactionStatusEnum.PROCESSING.getCode());
                operationDO.setProcessStage(PaymentProcessStageEnum.CHANNEL_REQUESTING.getCode());
                operationDO.setLabelAmount(commandDTO.getLabelAmount());
                operationDO.setLabelCurrency(commandDTO.getLabelCurrency());
                operationDO.setTransactionAmount(commandDTO.getTransactionAmount());
                operationDO.setTransactionCurrency(commandDTO.getTransactionCurrency());
                operationDO.setTransactionRate(commandDTO.getTransactionRate());
                operationDO.setDccEnabled(commandDTO.getDccEnabled());
                operationDO.setEdcEnabled(commandDTO.getEdcEnabled());
                operationDO.setChannelCode(routeResultDTO.getChannelCode());
                operationDO.setChannelId(routeResultDTO.getChannelId());
                operationDO.setChannelMidConfigId(routeResultDTO.getMidConfigId());
                operationDO.setChannelTerminalId(routeResultDTO.getMidNo());
                operationDO.setCurrencyExponent(currencyExponent);
                PaymentChannelInvokeResultDTO invokeResultDTO = resultChannelInvokeResultDTO == null
                        ? channelInvokeResultDTO : resultChannelInvokeResultDTO;
                if (invokeResultDTO != null && invokeResultDTO.getChannelRequest() != null) {
                    operationDO.setChannelOrderNo(invokeResultDTO.getChannelRequest().getChannelOrderNo());
                    operationDO.setChannelTransactionId(invokeResultDTO.getChannelRequest().getChannelTransactionId());
                }
                operationDO.setTransactionDateTime(commandDTO.getTransactionDateTime());
                operationDO.setVersion(0);
                return operationDO;
            }
            if (!SOURCE_TRANSACTION_ID.equals(sourceTransactionId) && !CAPTURE_TRANSACTION_ID.equals(sourceTransactionId)) {
                return null;
            }
            TransactionOperationDO operationDO = new TransactionOperationDO();
            operationDO.setOperationId(SOURCE_OPERATION_ID);
            operationDO.setTransactionId(sourceTransactionId);
            boolean rootSource = SOURCE_TRANSACTION_ID.equals(sourceTransactionId);
            BigDecimal amount = rootSource ? sourceTransactionAmount : sourceCapturedAmount;
            operationDO.setTransactionType(rootSource ? sourceTransactionType : PaymentTransactionTypeEnum.CAPTURE.getCode());
            operationDO.setTransactionStatus(PaymentTransactionStatusEnum.SUCCESS.getCode());
            operationDO.setLabelAmount(amount);
            operationDO.setLabelCurrency("USD");
            operationDO.setTransactionAmount(amount);
            operationDO.setTransactionCurrency("USD");
            operationDO.setChannelCode("MPGS");
            operationDO.setChannelId(101L);
            operationDO.setChannelMidConfigId(1001L);
            operationDO.setChannelTerminalId("TESTDEVMER031");
            operationDO.setChannelOrderNo(SOURCE_TRANSACTION_ID);
            operationDO.setChannelTransactionId(rootSource
                    ? SOURCE_CHANNEL_TRANSACTION_ID
                    : "CH202607141615000000999");
            operationDO.setTransactionDateTime(rootSource
                    ? LocalDateTime.of(2026, 7, 12, 10, 30)
                    : LocalDateTime.of(2026, 7, 14, 16, 15));
            return operationDO;
        }

        @Override
        public TransactionOperationDO findSourceOperationByTransactionIdPrimary(
                String sourceTransactionId,
                LocalDateTime sourceTransactionDateTime) {
            primaryOperationLookups++;
            TransactionOperationDO operationDO = findSourceOperationByTransactionId(sourceTransactionId);
            if (operationDO != null && StringUtils.hasText(authoritativeTransactionStatus)) {
                operationDO.setTransactionStatus(authoritativeTransactionStatus);
                operationDO.setProcessStage(PaymentProcessStageEnum.FINISHED.getCode());
            }
            return operationDO;
        }

        @Override
        public TransactionChannelRequestDO findOriginalChannelRequestForQuery(TransactionOperationDO operationDO) {
            originalChannelRequestLookups++;
            if (operationDO == null || resultDTO == null
                    || !resultDTO.getTransactionId().equals(operationDO.getTransactionId())
                    || channelInvokeResultDTO == null
                    || channelInvokeResultDTO.getChannelRequest() == null) {
                return null;
            }
            TransactionChannelRequestDO requestDO = new TransactionChannelRequestDO();
            requestDO.setRequestId(channelInvokeResultDTO.getRequestId());
            requestDO.setTransactionId(operationDO.getTransactionId());
            requestDO.setOperationId(operationDO.getOperationId());
            requestDO.setChannelId(routeResultDTO.getChannelId());
            requestDO.setChannelCode(routeResultDTO.getChannelCode());
            requestDO.setChannelMidConfigId(routeResultDTO.getMidConfigId());
            requestDO.setChannelOrderNo(channelInvokeResultDTO.getChannelRequest().getChannelOrderNo());
            requestDO.setChannelTransactionId(channelInvokeResultDTO.getChannelRequest().getChannelTransactionId());
            requestDO.setTransactionDateTime(operationDO.getTransactionDateTime());
            requestDO.setRequestStatus("INIT");
            return requestDO;
        }

        @Override
        public TransactionChannelRequestDO findOriginalChannelRequestForQueryPrimary(
                TransactionOperationDO operationDO) {
            primaryChannelRequestLookups++;
            return findOriginalChannelRequestForQuery(operationDO);
        }

        private boolean isRecordedInitialOperation(LocalDateTime transactionDateTime, String operationId) {
            return resultDTO != null
                    && commandDTO != null
                    && transactionDateTime != null
                    && transactionDateTime.equals(commandDTO.getTransactionDateTime())
                    && resultDTO.getOperationId().equals(operationId);
        }

        @Override
        public List<TransactionOperationDO> findOperationsByMerchantOrder(String merchantId,
                                                                          String merchantOrderNo,
                                                                          String transactionId,
                                                                          LocalDateTime transactionDateTime,
                                                                          LocalDateTime rootTransactionDateTime) {
            if (!"200001".equals(merchantId) || !"M202607120001".equals(merchantOrderNo)) {
                return List.of();
            }
            TransactionOperationDO operationDO = findSourceOperationByTransactionId(SOURCE_TRANSACTION_ID);
            operationDO.setMerchantId(merchantId);
            operationDO.setMerchantOrderNo(merchantOrderNo);
            operationDO.setMerchantOrderId("AUTH202607120001");
            operationDO.setTransactionType(sourceTransactionType);
            operationDO.setTransactionStatus(PaymentTransactionStatusEnum.SUCCESS.getCode());
            operationDO.setOperationSequence(1);
            operationDO.setOperationTime(LocalDateTime.of(2026, 7, 12, 10, 30));
            operationDO.setTransactionAmount(sourceTransactionAmount);
            operationDO.setTransactionCurrency("USD");
            operationDO.setAuthCode("123456");
            return StringUtils.hasText(transactionId) && !SOURCE_TRANSACTION_ID.equals(transactionId)
                    ? List.of()
                    : List.of(operationDO);
        }

        /**
         * 返回用例预置的初始动作集合，仅匹配固定商户订单。
         */
        @Override
        public List<TransactionOperationDO> findInitialOperationsByMerchantOrder(String merchantId, String merchantOrderNo) {
            return List.of();
        }

        /**
         * 固定返回无在途请款，使测试聚焦当前交易编排而不引入累计额度冲突。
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
         * 仅在固定渠道订单号和渠道交易号同时匹配时返回源动作单。
         */
        @Override
        public TransactionOperationDO findOperationByChannelTransaction(
            String channelCode, String channelOrderNo, String channelTransactionId) {
            if (!SOURCE_TRANSACTION_ID.equals(channelOrderNo) || !SOURCE_CHANNEL_TRANSACTION_ID.equals(channelTransactionId)) {
                return null;
            }
            return findSourceOperationByTransactionId(SOURCE_TRANSACTION_ID);
        }

        /**
         * 固定返回无待匹配交易，避免后台恢复流程干扰服务主路径测试。
         */
        @Override
        public List<TransactionOperationDO> listPendingChannelMatch(LocalDateTime transactionDateTime,
                                                                    String channelCode,
                                                                    LocalDateTime now,
                                                                    int limit) {
            return List.of();
        }

        /**
         * 捕获请款、退款或撤销准备阶段生成的后续交易记录。
         */
        @Override
        public void recordFollowUpTransaction(TransactionFollowUpRecordDTO recordDTO) {
            this.followUpRecordDTO = recordDTO;
            this.commandDTO = recordDTO.getCommandDTO();
            this.routeResultDTO = recordDTO.getRouteResultDTO();
            this.resultDTO = recordDTO.getResultDTO();
        }

        /**
         * 模拟 Capture 动作 CAS 成功。
         */
        @Override
        public boolean completeCaptureChannelResult(TransactionOperationDO operationDO,
                                                    TransactionOrderDO sourceOrderDO,
                                                    PaymentCreateCommandDTO commandDTO,
                                                    PaymentRouteResultDTO routeResultDTO,
                                                    PaymentChannelInvokeResultDTO invokeResultDTO,
                                                    PaymentCreateResultDTO resultDTO,
                                                    int currencyExponent) {
            this.resultDTO = resultDTO;
            return true;
        }

        /**
         * 模拟 Refund 动作 CAS 成功。
         */
        @Override
        public boolean completeRefundChannelResult(TransactionOperationDO operationDO,
                                                   TransactionOrderDO sourceOrderDO,
                                                   PaymentCreateCommandDTO commandDTO,
                                                   PaymentRouteResultDTO routeResultDTO,
                                                   PaymentChannelInvokeResultDTO invokeResultDTO,
                                                   PaymentCreateResultDTO resultDTO,
                                                   int currencyExponent) {
            this.resultDTO = resultDTO;
            return true;
        }

        /**
         * 模拟 Void 动作 CAS 成功。
         */
        @Override
        public boolean completeVoidChannelResult(TransactionOperationDO operationDO,
                                                 TransactionOrderDO sourceOrderDO,
                                                 PaymentCreateCommandDTO commandDTO,
                                                 PaymentRouteResultDTO routeResultDTO,
                                                 PaymentChannelInvokeResultDTO invokeResultDTO,
                                                 PaymentCreateResultDTO resultDTO,
                                                 int currencyExponent) {
            this.resultDTO = resultDTO;
            return true;
        }

        /**
         * 模拟 Incremental Authorization 动作 CAS 成功。
         */
        @Override
        public boolean completeIncrementalAuthorizationChannelResult(TransactionOperationDO operationDO,
                                                                     TransactionOrderDO sourceOrderDO,
                                                                     PaymentCreateCommandDTO commandDTO,
                                                                     PaymentRouteResultDTO routeResultDTO,
                                                                     PaymentChannelInvokeResultDTO invokeResultDTO,
                                                                     PaymentCreateResultDTO resultDTO,
                                                                     int currencyExponent) {
            this.resultDTO = resultDTO;
            return true;
        }

        /**
         * 固定模拟回调终态 CAS 成功；当前用例不验证回调竞态。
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
            return true;
        }

        /**
         * 固定模拟渠道匹配状态更新成功，隔离非当前测试范围的持久化逻辑。
         */
        @Override
        public boolean updateChannelMatch(TransactionOperationDO operationDO,
                                          String matchStatus,
                                          String matchResult,
                                          String requestId,
                                          LocalDateTime matchTime,
                                          LocalDateTime nextMatchTime,
                                          String failReason) {
            return true;
        }

        /**
         * 固定模拟商户响应日志更新成功，当前替身不保存日志内容。
         */
        @Override
        public boolean updateMerchantApiResponseLog(TransactionMerchantApiResponseLogUpdateCommandDTO commandDTO) {
            return true;
        }
    }

    private static class CapturingTransactionEventOutboxService implements TransactionEventOutboxService {

        /**
         * 按事务写入顺序捕获全部事件，验证创建事件和终态事件的先后关系。
         */
        private final List<TransactionEventOutboxDO> events = new ArrayList<>();

        private TransactionEventOutboxDO eventDO;

        /**
         * 捕获交易生命周期事件，供用例核对已提交事实对应的 Outbox 内容。
         */
        @Override
        public void save(TransactionEventOutboxDO eventDO) {
            if (this.eventDO == null) {
                this.eventDO = eventDO;
            }
            this.events.add(eventDO);
        }

        /**
         * 返回已捕获事件作为唯一到期记录，未保存事件时返回空集合。
         */
        @Override
        public List<TransactionEventOutboxDO> listDueEvents(LocalDateTime eventTime, LocalDateTime now, int limit) {
            return List.copyOf(events);
        }

        /**
         * 在内存对象上标记发送成功，模拟 Outbox 状态更新。
         */
        @Override
        public boolean markSent(TransactionEventOutboxDO eventDO, LocalDateTime sentTime) {
            eventDO.setEventStatus("SENT");
            eventDO.setSentTime(sentTime);
            return true;
        }

        /**
         * 在内存对象上记录发送失败及重试信息，模拟失败状态更新。
         */
        @Override
        public boolean markFailed(TransactionEventOutboxDO eventDO,
                                  LocalDateTime nextRetryTime,
                                  String failReason,
                                  LocalDateTime now) {
            eventDO.setEventStatus("FAILED");
            eventDO.setNextRetryTime(nextRetryTime);
            eventDO.setFailReason(failReason);
            return true;
        }
    }

    private static class CapturingPaymentChannelInvokeService implements PaymentChannelInvokeService {

        private final ChannelPaymentResponse response;

        private PaymentCreateCommandDTO commandDTO;

        private PaymentRouteResultDTO routeResultDTO;

        private String operationId;

        private String transactionId;

        /**
         * 准备阶段持久化并用于本次 PSP 调用的渠道请求 ID。
         */
        private String requestId;

        private String channelOrderNo;

        /**
         * 准备阶段持久化并用于本次 PSP 调用的渠道交易 ID。
         */
        private String channelTransactionId;

        /**
         * 渠道调用前观察钩子，用于断言本地准备阶段锁已经释放。
         */
        private final Runnable beforeInvoke;

        private CapturingPaymentChannelInvokeService(ChannelPaymentResponse response) {
            this(response, () -> {
            });
        }

        private CapturingPaymentChannelInvokeService(ChannelPaymentResponse response, Runnable beforeInvoke) {
            this.response = response;
            this.beforeInvoke = beforeInvoke;
        }

        /**
         * 为旧重载补齐确定性渠道请求标识，再统一委托到可捕获参数的重载。
         */
        @Override
        public PaymentChannelInvokeResultDTO invoke(PaymentCreateCommandDTO commandDTO,
                                                    PaymentRouteResultDTO routeResult,
                                                    String operationId,
                                                    String transactionId,
                                                    String channelOrderNo) {
            PaymentPreparedChannelRequestDTO prepared = new PaymentPreparedChannelRequestDTO();
            prepared.setRequestId("CR-" + transactionId);
            prepared.setChannelOrderNo(channelOrderNo);
            prepared.setChannelTransactionId("CH-" + transactionId);
            return invoke(commandDTO, routeResult, operationId, transactionId, prepared);
        }

        /**
         * 执行调用前观察钩子，捕获编排参数并返回用例预置的渠道响应。
         */
        @Override
        public PaymentChannelInvokeResultDTO invoke(PaymentCreateCommandDTO commandDTO,
                                                    PaymentRouteResultDTO routeResult,
                                                    String operationId,
                                                    String transactionId,
                                                    PaymentPreparedChannelRequestDTO preparedChannelRequest) {
            beforeInvoke.run();
            this.commandDTO = commandDTO;
            this.routeResultDTO = routeResult;
            this.operationId = operationId;
            this.transactionId = transactionId;
            this.requestId = preparedChannelRequest == null ? null : preparedChannelRequest.getRequestId();
            this.channelOrderNo = preparedChannelRequest == null ? null : preparedChannelRequest.getChannelOrderNo();
            this.channelTransactionId = preparedChannelRequest == null ? null : preparedChannelRequest.getChannelTransactionId();
            PaymentChannelInvokeResultDTO resultDTO = new PaymentChannelInvokeResultDTO();
            resultDTO.setRequestId(preparedChannelRequest == null ? null : preparedChannelRequest.getRequestId());
            resultDTO.setChannelRequest(new com.scott.payment.channel.payment.dto.request.ChannelPaymentRequest());
            resultDTO.getChannelRequest().setChannelCode(routeResult.getChannelCode());
            resultDTO.getChannelRequest().setOperationId(operationId);
            resultDTO.getChannelRequest().setTransactionId(transactionId);
            resultDTO.getChannelRequest().setChannelOrderNo(preparedChannelRequest == null ? null : preparedChannelRequest.getChannelOrderNo());
            resultDTO.getChannelRequest().setChannelTransactionId(preparedChannelRequest == null ? null : preparedChannelRequest.getChannelTransactionId());
            resultDTO.getChannelRequest().setAmount(commandDTO.getTransactionAmount() == null ? commandDTO.getAmount() : commandDTO.getTransactionAmount());
            resultDTO.getChannelRequest().setCurrency(commandDTO.getTransactionCurrency() == null ? commandDTO.getCurrency() : commandDTO.getTransactionCurrency());
            resultDTO.setChannelResponse(response);
            resultDTO.setRequestStatus("SUCCESS");
            return resultDTO;
        }
    }

    private static class FailingPaymentChannelInvokeService implements PaymentChannelInvokeService {

        /**
         * 模拟失败是否发生在可能已送达渠道的阶段。
         */
        private final boolean outcomeUncertain;

        private FailingPaymentChannelInvokeService(boolean outcomeUncertain) {
            this.outcomeUncertain = outcomeUncertain;
        }

        /**
         * 为旧重载生成确定性请求标识后进入统一的渠道失败模拟路径。
         */
        @Override
        public PaymentChannelInvokeResultDTO invoke(PaymentCreateCommandDTO commandDTO,
                                                    PaymentRouteResultDTO routeResult,
                                                    String operationId,
                                                    String transactionId,
                                                    String channelOrderNo) {
            PaymentPreparedChannelRequestDTO prepared = new PaymentPreparedChannelRequestDTO();
            prepared.setRequestId("CR-" + transactionId);
            prepared.setChannelOrderNo(channelOrderNo);
            prepared.setChannelTransactionId("CH-" + transactionId);
            return invoke(commandDTO, routeResult, operationId, transactionId, prepared);
        }

        /**
         * 构造失败调用快照并抛出渠道异常，用于验证本地失败结果和幂等快照。
         */
        @Override
        public PaymentChannelInvokeResultDTO invoke(PaymentCreateCommandDTO commandDTO,
                                                    PaymentRouteResultDTO routeResult,
                                                    String operationId,
                                                    String transactionId,
                                                    PaymentPreparedChannelRequestDTO preparedChannelRequest) {
            PaymentChannelInvokeResultDTO resultDTO = new PaymentChannelInvokeResultDTO();
            resultDTO.setRequestId(preparedChannelRequest == null ? null : preparedChannelRequest.getRequestId());
            resultDTO.setChannelRequest(new com.scott.payment.channel.payment.dto.request.ChannelPaymentRequest());
            resultDTO.getChannelRequest().setChannelCode(routeResult.getChannelCode());
            resultDTO.getChannelRequest().setOperationId(operationId);
            resultDTO.getChannelRequest().setTransactionId(transactionId);
            resultDTO.getChannelRequest().setChannelOrderNo(preparedChannelRequest == null ? null : preparedChannelRequest.getChannelOrderNo());
            resultDTO.getChannelRequest().setChannelTransactionId(preparedChannelRequest == null ? null : preparedChannelRequest.getChannelTransactionId());
            resultDTO.setRequestStatus("FAILED");
            resultDTO.setExceptionType("ChannelRequestException");
            String exceptionMessage = outcomeUncertain
                    ? "MPGS network request failed"
                    : "MPGS password is required";
            resultDTO.setExceptionMessage(exceptionMessage);
            resultDTO.setOutcomeUncertain(outcomeUncertain);
            throw new PaymentChannelInvokeException(resultDTO, new RuntimeException(exceptionMessage));
        }
    }

    private static class InMemoryTransactionIdempotencyService implements TransactionIdempotencyService {

        private final Map<String, TransactionIdempotencyDO> records = new LinkedHashMap<>();

        /**
         * 按商户、商户订单标识和交易类型生成稳定键，模拟数据库唯一约束使用的业务键。
         */
        @Override
        public String buildTransactionOperationKey(String merchantId, String merchantOrderId, String transactionType) {
            return String.join(":", merchantId, merchantOrderId, transactionType);
        }

        /**
         * 从内存记录表读取幂等记录，模拟数据库按作用域和键查询。
         */
        @Override
        public Optional<TransactionIdempotencyDO> find(String scope, String key) {
            return Optional.ofNullable(records.get(scope + ":" + key));
        }

        /**
         * 仅为固定源交易返回已成功的初始幂等记录，其他交易视为不存在。
         */
        @Override
        public Optional<TransactionIdempotencyDO> findInitialTransaction(String transactionId) {
            if (!SOURCE_TRANSACTION_ID.equals(transactionId)) {
                return Optional.empty();
            }
            TransactionIdempotencyDO record = new TransactionIdempotencyDO();
            record.setOperationId(SOURCE_OPERATION_ID);
            record.setTransactionId(transactionId);
            record.setTransactionType(PaymentTransactionTypeEnum.AUTHORIZATION.getCode());
            record.setTransactionStatus(PaymentTransactionStatusEnum.SUCCESS.getCode());
            record.setTransactionDateTime(LocalDateTime.of(2026, 7, 12, 10, 30));
            return Optional.of(record);
        }

        /**
         * 以 put-if-absent 语义模拟数据库唯一键竞争，重复开始时返回失败。
         */
        @Override
        public boolean tryBegin(TransactionIdempotencyDO record) {
            String storageKey = record.getIdempotencyScope() + ":" + record.getIdempotencyKey();
            if (records.containsKey(storageKey)) {
                return false;
            }
            records.put(storageKey, record);
            return true;
        }

        /**
         * 预置商户订单支付流守卫，模拟数据库中已存在的 PROCESSING、SUCCESS 或 FAILED 记录。
         */
        private void seedMerchantOrderFlow(PaymentTransactionTypeEnum transactionType,
                                           PaymentTransactionStatusEnum transactionStatus,
                                           String merchantOrderId) {
            String key = buildMerchantOrderFlowKey("200001", "M202607120001");
            TransactionIdempotencyDO record = newProcessingRecord(
                    "MERCHANT_ORDER_FLOW",
                    key,
                    "200001",
                    "M202607120001",
                    merchantOrderId,
                    transactionType.getCode(),
                    LocalDateTime.of(2026, 7, 12, 10, 30),
                    "Asia/Shanghai",
                    "seed-fingerprint",
                    LocalDateTime.of(2026, 7, 12, 10, 30));
            record.setOperationId(SOURCE_OPERATION_ID);
            record.setTransactionId(SOURCE_TRANSACTION_ID);
            record.setTransactionStatus(transactionStatus.getCode());
            records.put("MERCHANT_ORDER_FLOW:" + key, record);
        }

        /**
         * 仅允许测试内存记录从 FAILED 原子替换为新的 PROCESSING 流守卫。
         */
        @Override
        public boolean tryRestartFailedFlow(TransactionIdempotencyDO existingRecord,
                                            TransactionIdempotencyDO replacement) {
            String storageKey = "MERCHANT_ORDER_FLOW:" + existingRecord.getIdempotencyKey();
            TransactionIdempotencyDO current = records.get(storageKey);
            if (current != existingRecord
                    || !PaymentTransactionStatusEnum.FAILED.getCode().equals(current.getTransactionStatus())) {
                return false;
            }
            records.put(storageKey, replacement);
            return true;
        }

        /**
         * 将交易结果写回已占位的内存幂等记录，模拟同一数据库事务内完成快照。
         */
        @Override
        public void complete(String scope,
                             String key,
                             String operationId,
                             String transactionId,
                             String transactionStatus,
                             BigDecimal transactionAmount,
                             String transactionCurrency,
                             String resultSnapshot) {
            TransactionIdempotencyDO record = records.get(scope + ":" + key);
            record.setOperationId(operationId);
            record.setTransactionId(transactionId);
            record.setTransactionStatus(transactionStatus);
            record.setTransactionAmount(transactionAmount);
            record.setTransactionCurrency(transactionCurrency);
            record.setResultSnapshot(resultSnapshot);
        }

        /**
         * 按输入构造 PROCESSING 占位记录，不提前写入交易成功或失败结论。
         */
        @Override
        public TransactionIdempotencyDO newProcessingRecord(String scope,
                                                            String key,
                                                            String merchantId,
                                                            String merchantOrderNo,
                                                            String merchantOrderId,
                                                            String transactionType,
                                                            LocalDateTime transactionDateTime,
                                                            String timeZone,
                                                            String requestFingerprint,
                                                            LocalDateTime now) {
            TransactionIdempotencyDO record = new TransactionIdempotencyDO();
            record.setIdempotencyScope(scope);
            record.setIdempotencyKey(key);
            record.setMerchantId(merchantId);
            record.setMerchantOrderNo(merchantOrderNo);
            record.setMerchantOrderId(merchantOrderId);
            record.setTransactionType(transactionType);
            record.setTransactionStatus(PaymentTransactionStatusEnum.PROCESSING.getCode());
            record.setTransactionDateTime(transactionDateTime);
            record.setTransactionTimeZone(timeZone);
            record.setTransactionUtcTime(transactionDateTime);
            record.setRequestFingerprint(requestFingerprint);
            return record;
        }
    }

    private static class EmptyInitialTransactionIdempotencyService extends InMemoryTransactionIdempotencyService {

        /**
         * 固定返回无初始交易，用于验证无法从数据库恢复源交易时的拒绝路径。
         */
        @Override
        public Optional<TransactionIdempotencyDO> findInitialTransaction(String transactionId) {
            return Optional.empty();
        }
    }

    private static class RejectingRedisLockService extends TestDistributedLockService {

        /**
         * 固定拒绝获取锁，用于验证并发请求不能进入本地交易准备阶段。
         */
        @Override
        public boolean tryLock(String key, Duration waitTime, Duration leaseTime) {
            return false;
        }

        /**
         * 空实现；拒绝获取锁后不应存在需要释放的锁状态。
         */
        @Override
        public void unlock(String key) {
        }
    }

    private static class TrackingRedisLockService extends TestDistributedLockService {

        /**
         * 记录每个测试锁 Key 使用的租约秒数，供用例核对锁时长边界。
         */
        private final Map<String, Long> lockTtlByKey = new LinkedHashMap<>();

        /**
         * 保存当前仍持有的锁及其 token，用于断言渠道调用前准备锁已释放。
         */
        private final Map<String, Boolean> activeLocks = new LinkedHashMap<>();

        /**
         * 记录租约和锁 token，并固定模拟成功获取锁。
         */
        @Override
        public boolean tryLock(String key, Duration waitTime, Duration leaseTime) {
            lockTtlByKey.put(key, leaseTime.toSeconds());
            activeLocks.put(key, Boolean.TRUE);
            return true;
        }

        /**
         * 仅当锁 Key 与 token 同时匹配时移除活动锁，模拟所有权校验释放。
         */
        @Override
        public void unlock(String key) {
            activeLocks.remove(key);
        }

        private boolean hasActiveLocks() {
            return !activeLocks.isEmpty();
        }
    }

    private static class FailingUnlockRedisLockService extends TestDistributedLockService {

        /**
         * 解锁调用次数，用于确认首次交易的两把准备锁都执行了释放尝试。
         */
        private int unlockAttempts;

        /**
         * 模拟成功获取 Redis 锁。
         *
         * @param key 锁 Key
         * @param waitTime 最大等待时间
         * @param leaseTime 锁租约
         * @return 固定返回 true
         */
        @Override
        public boolean tryLock(String key, Duration waitTime, Duration leaseTime) {
            return true;
        }

        /**
         * 模拟 Redis 在 compare-delete 阶段不可用。
         *
         * @param key 锁 Key
         */
        @Override
        public void unlock(String key) {
            unlockAttempts++;
            throw new IllegalStateException("redis unavailable");
        }
    }

    private abstract static class TestDistributedLockService implements DistributedLockService {

        /**
         * 将测试看门狗锁统一映射为 30 秒固定租约锁，复用子类竞争行为。
         *
         * @param key 测试锁 Key
         * @param waitTime 测试等待时间
         * @return 子类固定租约锁的获取结果
         */
        @Override
        public boolean tryLockWithWatchdog(String key, Duration waitTime) {
            return tryLock(key, waitTime, Duration.ofSeconds(30));
        }

        /**
         * 获取测试固定租约锁，竞争失败时保留真实接口的异常契约。
         *
         * @param key 测试锁 Key
         * @param waitTime 测试等待时间
         * @param leaseTime 测试固定租约
         */
        @Override
        public void lock(String key, Duration waitTime, Duration leaseTime) {
            if (!tryLock(key, waitTime, leaseTime)) {
                throw new DistributedLockBusyException("test lock is busy");
            }
        }

        /**
         * 测试替身不维护线程所有权，统一视为当前线程持锁。
         *
         * @param key 测试锁 Key
         * @return 固定返回 true
         */
        @Override
        public boolean isHeldByCurrentThread(String key) {
            return true;
        }

        @Override
        public <T> DistributedLockExecution<T> execute(String key,
                                                       Duration waitTime,
                                                       Duration leaseTime,
                                                       Supplier<T> action) {
            if (!tryLock(key, waitTime, leaseTime)) {
                return DistributedLockExecution.contended();
            }
            try {
                return DistributedLockExecution.acquired(action.get());
            } finally {
                unlock(key);
            }
        }
    }

}
