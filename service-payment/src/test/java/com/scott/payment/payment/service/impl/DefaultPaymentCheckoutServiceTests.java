package com.scott.payment.payment.service.impl;

import com.alibaba.fastjson2.TypeReference;
import com.scott.payment.channel.payment.enums.ChannelThreeDsPhase;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.core.openapi.result.OpenApiResultCode;
import com.scott.payment.component.core.id.GlobalIdGenerator;
import com.scott.payment.component.core.json.JsonUtils;
import com.scott.payment.component.db.systemconfig.service.SystemConfigReadService;
import com.scott.payment.payment.api.internal.dto.CheckoutWalletSimulationCommand;
import com.scott.payment.payment.api.internal.dto.WalletSimulationReturnCommand;
import com.scott.payment.payment.api.internal.dto.PaymentCheckoutPaymentResultDTO;
import com.scott.payment.payment.api.internal.dto.PaymentCheckoutPaymentStatusCommandDTO;
import com.scott.payment.payment.api.internal.dto.PaymentCheckoutCardBinCommandDTO;
import com.scott.payment.payment.api.internal.dto.PaymentCheckoutCardBinResultDTO;
import com.scott.payment.payment.api.internal.dto.PaymentCheckoutThreeDsReturnCommandDTO;
import com.scott.payment.payment.api.internal.dto.PaymentCreateCommandDTO;
import com.scott.payment.payment.api.internal.dto.PaymentCreateResultDTO;
import com.scott.payment.payment.api.internal.dto.PaymentCheckoutPaymentSubmitCommandDTO;
import com.scott.payment.payment.api.internal.dto.PaymentCheckoutSessionCreateCommandDTO;
import com.scott.payment.payment.api.internal.dto.PaymentCheckoutSessionCreateResultDTO;
import com.scott.payment.payment.api.internal.dto.PaymentCheckoutSessionQueryCommandDTO;
import com.scott.payment.payment.api.internal.dto.PaymentCheckoutSessionQueryResultDTO;
import com.scott.payment.payment.config.PaymentCheckoutProperties;
import com.scott.payment.payment.config.MerchantNotificationProperties;
import com.scott.payment.payment.domain.state.PaymentCheckoutAttemptStatusEnum;
import com.scott.payment.payment.domain.state.PaymentCheckoutPageStateEnum;
import com.scott.payment.payment.domain.state.PaymentCheckoutProcessStageEnum;
import com.scott.payment.payment.domain.state.PaymentCheckoutSessionStatusEnum;
import com.scott.payment.payment.domain.state.PaymentProcessStageEnum;
import com.scott.payment.payment.domain.state.PaymentTransactionStatusEnum;
import com.scott.payment.payment.entity.PaymentCheckoutAttemptDO;
import com.scott.payment.payment.entity.PaymentCheckoutEventDO;
import com.scott.payment.payment.entity.PaymentCheckoutSecurityEventDO;
import com.scott.payment.payment.entity.PaymentCheckoutSessionDO;
import com.scott.payment.payment.entity.PaymentCheckoutTokenDO;
import com.scott.payment.payment.entity.TransactionIdempotencyDO;
import com.scott.payment.payment.mapper.PaymentCheckoutAttemptMapper;
import com.scott.payment.payment.mapper.PaymentCheckoutEventMapper;
import com.scott.payment.payment.mapper.PaymentCheckoutSecurityEventMapper;
import com.scott.payment.payment.mapper.PaymentCheckoutSessionMapper;
import com.scott.payment.payment.mapper.PaymentCheckoutTokenMapper;
import com.scott.payment.payment.mapper.TransactionMerchantNotificationMapper;
import com.scott.payment.payment.service.PaymentCheckoutThreeDsService;
import com.scott.payment.payment.service.PaymentTransactionService;
import com.scott.payment.payment.service.capability.PaymentPreparationOwnershipService;
import com.scott.payment.payment.service.link.PaymentLinkCheckoutGuard;
import com.scott.payment.payment.service.capability.PaymentPreparationOwnershipService.CheckoutRecovery;
import com.scott.payment.payment.service.capability.PaymentPreparationOwnershipService.CheckoutRecoveryState;
import com.scott.payment.payment.service.PaymentAuthenticationRecordService;
import com.scott.payment.payment.security.PaymentCheckoutCardEnvelopeService;
import com.scott.payment.payment.service.dto.PaymentInitialPreparationResultDTO;
import com.scott.payment.payment.service.dto.PaymentCheckoutThreeDsResultDTO;
import com.scott.payment.payment.service.dto.PaymentPreparedChannelRequestDTO;
import com.scott.payment.payment.service.dto.PaymentRouteResultDTO;
import com.scott.payment.payment.support.PaymentCheckoutTokenSupport;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionOperations;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 验证 Hosted Checkout 会话、支付尝试、安全校验及卡品牌识别等内部业务行为
 */
@Slf4j
class DefaultPaymentCheckoutServiceTests {

    /**
     * Hosted Checkout 会话持久化 Mapper 测试替身。
     */
    private PaymentCheckoutSessionMapper sessionMapper;

    /**
     * 不透明 Token 持久化 Mapper 测试替身。
     */
    private PaymentCheckoutTokenMapper tokenMapper;

    /**
     * 支付尝试持久化 Mapper 测试替身。
     */
    private PaymentCheckoutAttemptMapper attemptMapper;

    /**
     * Checkout 生命周期事件 Mapper 测试替身。
     */
    private PaymentCheckoutEventMapper eventMapper;

    /**
     * Checkout 安全审计事件 Mapper 测试替身。
     */
    private PaymentCheckoutSecurityEventMapper securityEventMapper;

    /**
     * 3DS 状态和返回 Token 处理服务测试替身。
     */
    private PaymentCheckoutThreeDsService threeDsService;

    /**
     * 支付核心交易提交服务测试替身。
     */
    private PaymentTransactionService paymentTransactionService;

    /**
     * 3DS 认证审计服务测试替身。
     */
    private PaymentAuthenticationRecordService authenticationRecordService;

    /**
     * 立即执行回调的事务模板，避免单元测试依赖真实数据库事务。
     */
    private TrackingTransactionOperations transactionOperations;

    /**
     * 商户通知任务 Mapper 测试替身。
     */
    private TransactionMerchantNotificationMapper merchantNotificationMapper;

    /**
     * 商户通知首次五秒延时调度测试替身。
     */
    private MerchantNotificationInitialDeliveryService merchantNotificationInitialDeliveryService;

    /**
     * Hosted Checkout TTL、重试次数和轮询间隔测试配置。
     */
    private PaymentCheckoutProperties properties;

    /**
     * 每个用例重新构建的被测服务。
     */
    private DefaultPaymentCheckoutService service;

    @BeforeEach
    void setUp() {
        sessionMapper = mock(PaymentCheckoutSessionMapper.class);
        tokenMapper = mock(PaymentCheckoutTokenMapper.class);
        attemptMapper = mock(PaymentCheckoutAttemptMapper.class);
        eventMapper = mock(PaymentCheckoutEventMapper.class);
        securityEventMapper = mock(PaymentCheckoutSecurityEventMapper.class);
        threeDsService = mock(PaymentCheckoutThreeDsService.class);
        paymentTransactionService = mock(PaymentTransactionService.class);
        authenticationRecordService = mock(PaymentAuthenticationRecordService.class);
        merchantNotificationMapper = mock(TransactionMerchantNotificationMapper.class);
        merchantNotificationInitialDeliveryService = mock(MerchantNotificationInitialDeliveryService.class);
        transactionOperations = new TrackingTransactionOperations();
        properties = new PaymentCheckoutProperties();
        properties.setTokenPepper("unit-test-hosted-checkout-token-pepper");
        properties.setTokenKeyVersion("test-v1");
        when(threeDsService.authenticate(any(), any(), any(), anyString(), any()))
                .thenReturn(notRequiredThreeDsResult());
        when(paymentTransactionService.preparePayment(any()))
                .thenAnswer(invocation -> preparedCoreTransaction(invocation.getArgument(0)));
        when(paymentTransactionService.prepareAuthorization(any()))
                .thenAnswer(invocation -> preparedCoreTransaction(invocation.getArgument(0)));
        when(paymentTransactionService.submitPreparedTransaction(any())).thenReturn(successPaymentResult());
        when(paymentTransactionService.resumePreparedTransaction(any())).thenReturn(successPaymentResult());
        when(attemptMapper.markCorePreparedCas(anyString(), anyString(), anyString(), any(), anyString(), any(),
                anyString(), any(), anyString(), anyString(), any(), any(), any())).thenReturn(1);
        when(sessionMapper.syncPreparedIdentityCas(anyString(), anyString(), anyString(), anyString(), anyString(),
                anyString(), any(), anyString(), any(), any())).thenReturn(1);
        service = new DefaultPaymentCheckoutService(
                sessionMapper,
                tokenMapper,
                attemptMapper,
                eventMapper,
                securityEventMapper,
                new SequenceGlobalIdGenerator(),
                properties,
                threeDsService,
                paymentTransactionService,
                merchantNotificationMapper,
                new MerchantNotificationProperties(),
                authenticationRecordService,
                transactionOperations);
        ReflectionTestUtils.setField(service, "merchantNotificationInitialDeliveryService",
                merchantNotificationInitialDeliveryService);
    }

    @Test
    void shouldCreateSessionAndStoreOnlyTokenHash() {
        PaymentCheckoutSessionCreateCommandDTO commandDTO = createCommand();
        commandDTO.setSubMerchantInfoJson("{\"subId\":\"SUB-1001\"}");
        commandDTO.setPayerInfoJson("{\"ipAddress\":\"203.0.113.10\"}");
        commandDTO.setBillingInfoJson("{\"email\":\"billing@example.com\"}");
        commandDTO.setShippingInfoJson("{\"street\":\"200 Shipping Street\"}");
        commandDTO.setRedirectUrl("https://merchant.example/result");
        ArgumentCaptor<PaymentCheckoutSessionDO> sessionCaptor = ArgumentCaptor.forClass(PaymentCheckoutSessionDO.class);
        ArgumentCaptor<PaymentCheckoutTokenDO> tokenCaptor = ArgumentCaptor.forClass(PaymentCheckoutTokenDO.class);

        PaymentCheckoutSessionCreateResultDTO resultDTO = service.createSession(commandDTO);

        verify(sessionMapper).insert(sessionCaptor.capture());
        verify(tokenMapper).insert(tokenCaptor.capture());
        PaymentCheckoutSessionDO sessionDO = sessionCaptor.getValue();
        PaymentCheckoutTokenDO tokenDO = tokenCaptor.getValue();
        assertThat(resultDTO.getCheckoutUrl()).startsWith("https://pay.example.com/checkout/");
        assertThat(resultDTO.getIdempotentHit()).isFalse();
        assertThat(sessionDO.getCheckoutStatus()).isEqualTo(PaymentCheckoutSessionStatusEnum.PENDING.getCode());
        assertThat(sessionDO.getAllowedPaymentMethodsJson()).contains("\"paymentMethod\":\"BANK_CARD\"");
        assertThat(sessionDO.getChannelCode()).isNull();
        assertThat(sessionDO.getSubMerchantInfoJson()).contains("SUB-1001");
        assertThat(sessionDO.getPayerInfoJson()).contains("203.0.113.10");
        assertThat(sessionDO.getBillingInfoJson()).contains("billing@example.com");
        assertThat(sessionDO.getShippingInfoJson()).contains("200 Shipping Street");
        assertThat(sessionDO.getRedirectUrl()).isEqualTo("https://merchant.example/result");
        assertThat(tokenDO.getTokenHash()).hasSize(64);
        assertThat(tokenDO.getTokenHashAlg()).isEqualTo(PaymentCheckoutTokenSupport.TOKEN_HASH_ALG);
        assertThat(tokenDO.getTokenKeyVersion()).isEqualTo("test-v1");
        assertThat(tokenDO.getIssueReason()).isEqualTo("SESSION_CREATE");
        assertThat(sessionDO.getExpireTime()).isAfter(LocalDateTime.now().plusHours(23));
        assertThat(tokenDO.getExpireTime()).isNull();
        assertThat(resultDTO.getCheckoutUrl()).doesNotContain(tokenDO.getTokenHash());
    }

    /**
     * 内部调用即使传入更晚时间，也不能把付款提交窗口放大到 24 小时之外。
     */
    @Test
    void shouldCapPaymentSubmissionDeadlineAtTwentyFourHours() {
        log.info("用例开始：校验内部创建命令不能把付款提交截止时间放大到 24 小时之外");
        LocalDateTime callStartedAt = LocalDateTime.now();
        PaymentCheckoutSessionCreateCommandDTO commandDTO = createCommand();
        commandDTO.setExpireTime(callStartedAt.plusDays(2));
        ArgumentCaptor<PaymentCheckoutSessionDO> sessionCaptor =
                ArgumentCaptor.forClass(PaymentCheckoutSessionDO.class);

        service.createSession(commandDTO);

        LocalDateTime callFinishedAt = LocalDateTime.now();
        verify(sessionMapper).insert(sessionCaptor.capture());
        assertThat(sessionCaptor.getValue().getExpireTime())
                .isBetween(callStartedAt.plusHours(24), callFinishedAt.plusHours(24));
        log.info("用例结果：两天后的输入截止时间已收敛到服务端创建时间后 24 小时");
    }

    @Test
    void shouldResolvePlatformPaymentCapabilitiesWhenMerchantDoesNotChoosePaymentMethod() {
        PaymentCheckoutSessionCreateCommandDTO commandDTO = createCommand();
        ArgumentCaptor<PaymentCheckoutSessionDO> sessionCaptor = ArgumentCaptor.forClass(PaymentCheckoutSessionDO.class);

        service.createSession(commandDTO);

        verify(sessionMapper).insert(sessionCaptor.capture());
        assertThat(sessionCaptor.getValue().getChannelCode()).isNull();
        assertThat(sessionCaptor.getValue().getAllowedPaymentMethodsJson()).contains("BANK_CARD");
        assertThat(sessionCaptor.getValue().getAllowedPaymentMethodsJson()).doesNotContain("MPGS");
    }

    @Test
    void shouldFreezeConfiguredNonCardMethodsAndRevalidateBeforeDisplayingWithoutEnablingSubmission() {
        var command = createCommand();
        command.setCurrency("HKD");
        command.setIncludeConfiguredNonCardOptions(true);
        var capabilities = mock(PaymentCheckoutCardCapabilityService.class);
        ReflectionTestUtils.setField(service, "cardCapabilityService", capabilities);
        var card = new PaymentCheckoutSessionCreateCommandDTO.AllowedPaymentMethodDTO();
        card.setPaymentMethod("BANK_CARD");
        card.setBrands(List.of("VISA"));
        card.setChannelCode("MOCK_CARD_CHANNEL");
        var payPal = new PaymentCheckoutSessionCreateCommandDTO.AllowedPaymentMethodDTO();
        payPal.setPaymentMethod("PAYPAL");
        var applePay = new PaymentCheckoutSessionCreateCommandDTO.AllowedPaymentMethodDTO();
        applePay.setPaymentMethod("APPLE_PAY");
        // 商户路由画像可以包含所有已开通方式；直接收银台必须先保留银行卡基础快照，
        // 再由独立的 Hosted 非卡核验结果写入钱包，避免未核验方式或重复项混入页面。
        when(capabilities.resolveAllowedMethods(command.getMerchantId(), command.getAllowedPaymentMethods()))
                .thenReturn(List.of(card, applePay, payPal));
        command.setBillingInfoJson("{\"country\":\"USA\"}");
        when(capabilities.resolveHostedNonCardCountryScopes(command.getMerchantId(), "HKD", null))
                .thenReturn(Map.of("APPLE_PAY", Map.of("ALL", false, "DEU", true),
                        "PAYPAL", Map.of("ALL", true)));
        var sessionCaptor = ArgumentCaptor.forClass(PaymentCheckoutSessionDO.class);

        service.createSession(command);

        verify(sessionMapper).insert(sessionCaptor.capture());
        var session = sessionCaptor.getValue();
        assertThat(session.getChannelCode()).isEqualTo("MOCK_CARD_CHANNEL");
        assertThat(session.getSelectedPaymentMethod()).isEqualTo("BANK_CARD");
        assertThat(card.isHostedNonCardVerified()).isFalse();
        assertThat(session.getAllowedPaymentMethodsJson()).contains("APPLE_PAY", "PAYPAL", "\"hostedNonCardVerified\":true");
        assertThat(org.apache.commons.lang3.StringUtils.countMatches(
                session.getAllowedPaymentMethodsJson(), "APPLE_PAY")).isEqualTo(1);
        assertThat(org.apache.commons.lang3.StringUtils.countMatches(
                session.getAllowedPaymentMethodsJson(), "PAYPAL")).isEqualTo(1);

        when(capabilities.resolveHostedNonCardCountryScopes(command.getMerchantId(), "HKD", Set.of("APPLE_PAY", "PAYPAL")))
                .thenReturn(Map.of("PAYPAL", Map.of("ALL", true)));
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(session));
        when(sessionMapper.selectByCheckoutSessionId(session.getCheckoutSessionId())).thenReturn(session);
        var query = new PaymentCheckoutSessionQueryCommandDTO();
        query.setTokenHash("token-hash");

        var result = service.querySession(query);

        assertThat(result.getPaymentOptions()).extracting(PaymentCheckoutSessionQueryResultDTO.PaymentMethodDTO::getPaymentMethod)
                .containsExactly("BANK_CARD", "PAYPAL");
        assertThat(result.getPaymentMethods()).singleElement()
                .satisfies(option -> assertThat(option.isServerSubmitAllowed()).isTrue());
        assertThat(result.getPaymentOptions().get(1)).satisfies(option -> {
            assertThat(option.isServerSubmitAllowed()).isFalse();
            assertThat(option.getExecutionStatus()).isEqualTo("COMPONENT_UNAVAILABLE");
        });
        assertThat(result.getMerchant().getSupportedPaymentMethods()).containsExactly("BANK_CARD", "PAYPAL");
        when(sessionMapper.selectByMerchantRequest(command.getMerchantId(), command.getMerchantRequestId())).thenReturn(session);
        assertThat(service.createSession(command).getIdempotentHit()).isTrue();
        verify(capabilities).resolveHostedNonCardCountryScopes(command.getMerchantId(), "HKD", null);
        verify(capabilities).resolveHostedNonCardCountryScopes(command.getMerchantId(), "HKD", Set.of("APPLE_PAY", "PAYPAL"));
    }

    @Test
    void shouldKeepUnverifiedWalletOutOfLegacySession() {
        var session = payableSession();
        session.setAllowedPaymentMethodsJson("""
                [{"paymentMethod":"BANK_CARD","brands":["VISA"]},{"paymentMethod":"PAYPAL"}]
                """);
        var capabilities = mock(PaymentCheckoutCardCapabilityService.class);
        ReflectionTestUtils.setField(service, "cardCapabilityService", capabilities);
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(session));
        when(sessionMapper.selectByCheckoutSessionId(session.getCheckoutSessionId())).thenReturn(session);
        var query = new PaymentCheckoutSessionQueryCommandDTO();
        query.setTokenHash("token-hash");

        assertThat(service.querySession(query).getPaymentOptions()).singleElement()
                .satisfies(option -> assertThat(option.getPaymentMethod()).isEqualTo("BANK_CARD"));
        verify(capabilities, never()).resolveHostedNonCardCountryScopes(anyString(), anyString(), any());
    }

    @Test
    void shouldReissueTokenWhenIdempotentCreateMatchesFingerprint() {
        PaymentCheckoutSessionDO existed = payableSession();
        existed.setRequestFingerprint("fp-001");
        when(sessionMapper.selectByMerchantRequest("200001", "REQ-001")).thenReturn(existed);

        PaymentCheckoutSessionCreateResultDTO resultDTO = service.createSession(createCommand());

        assertThat(resultDTO.getIdempotentHit()).isTrue();
        assertThat(resultDTO.getCheckoutSessionId()).isEqualTo(existed.getCheckoutSessionId());
        verify(sessionMapper, never()).insert(any(PaymentCheckoutSessionDO.class));
        verify(tokenMapper).insert(any(PaymentCheckoutTokenDO.class));
    }

    @Test
    void shouldReuseOriginalSessionWhenSameBusinessRequestIsReencrypted() {
        PaymentCheckoutSessionDO existed = payableSession();
        existed.setPaymentAction("PAYMENT");
        existed.setLocale("en-US");
        existed.setLabelAmount(new BigDecimal("49.970000"));
        existed.setMerchantNotifyUrl("https://merchant.example/notify");
        existed.setOrderItemsJson("""
                [{"amount":49.970,"quantity":1,"name":"Demo Order"}]
                """);
        existed.setPayerInfoJson("""
                {"ipAddress":"203.0.113.10","browserInfo":{"screenWidth":1440}}
                """);
        when(sessionMapper.selectByMerchantRequest("200001", "REQ-001")).thenReturn(existed);

        PaymentCheckoutSessionCreateCommandDTO retry = createCommand();
        retry.setPaymentAction("PAYMENT");
        retry.setRequestFingerprint("different-encrypted-request");
        retry.setExpireTime(existed.getExpireTime().plusHours(1));
        retry.setCheckoutDomain("https://new-pay.example.com");
        retry.setMerchantNotifyUrl("https://merchant.example/notify");
        retry.setOrderItemsJson("""
                [{"name":"Demo Order","quantity":1,"amount":49.97}]
                """);
        retry.setPayerInfoJson("""
                {"browserInfo":{"screenWidth":1440.0},"ipAddress":"203.0.113.10"}
                """);

        PaymentCheckoutSessionCreateResultDTO result = service.createSession(retry);

        assertThat(result.getIdempotentHit()).isTrue();
        assertThat(result.getCheckoutSessionId()).isEqualTo(existed.getCheckoutSessionId());
        assertThat(result.getExpireTime()).isEqualTo(existed.getExpireTime());
        assertThat(result.getCheckoutUrl()).startsWith("https://pay.example.com/checkout/");
        verify(sessionMapper, never()).insert(any(PaymentCheckoutSessionDO.class));
        verify(tokenMapper).insert(any(PaymentCheckoutTokenDO.class));
    }

    @Test
    void shouldRejectDifferentCallbackAndAmountForReencryptedCheckout() {
        PaymentCheckoutSessionDO existed = payableSession();
        existed.setPaymentAction("PAYMENT");
        existed.setLocale("en-US");
        existed.setMerchantNotifyUrl("https://merchant.example/notify");
        when(sessionMapper.selectByMerchantRequest("200001", "REQ-001")).thenReturn(existed);
        PaymentCheckoutSessionCreateCommandDTO retry = createCommand();
        retry.setPaymentAction("PAYMENT");
        retry.setRequestFingerprint("different-encrypted-request");
        retry.setMerchantNotifyUrl("https://merchant.example/other");

        assertThatThrownBy(() -> service.createSession(retry))
                .isInstanceOf(ServiceException.class)
                .extracting("code").isEqualTo(ApiResultEnum.IDEMPOTENCY_REQUEST_CONFLICT.getCode());
        retry.setMerchantNotifyUrl(existed.getMerchantNotifyUrl());
        retry.setAmount(existed.getLabelAmount().add(BigDecimal.ONE));
        assertThatThrownBy(() -> service.createSession(retry))
                .isInstanceOf(ServiceException.class)
                .extracting("code").isEqualTo(ApiResultEnum.IDEMPOTENCY_REQUEST_CONFLICT.getCode());
        verify(tokenMapper, never()).insert(any(PaymentCheckoutTokenDO.class));
    }

    @Test
    void shouldNotUseSnapshotMatchForAPaymentLinkSession() {
        String requestId = "PAYMENT_LINK:L001";
        PaymentCheckoutSessionDO existed = payableSession();
        existed.setMerchantRequestId(requestId);
        existed.setPaymentAction("PAYMENT");
        existed.setLocale("en-US");
        when(sessionMapper.selectByMerchantRequest("200001", requestId)).thenReturn(existed);
        PaymentCheckoutSessionCreateCommandDTO directCheckout = createCommand();
        directCheckout.setMerchantRequestId(requestId);
        directCheckout.setPaymentAction("PAYMENT");
        directCheckout.setRequestFingerprint("different-encrypted-request");

        assertThatThrownBy(() -> service.createSession(directCheckout))
                .isInstanceOf(ServiceException.class)
                .extracting("code").isEqualTo(ApiResultEnum.IDEMPOTENCY_REQUEST_CONFLICT.getCode());
        verify(tokenMapper, never()).insert(any(PaymentCheckoutTokenDO.class));
    }

    @Test
    void shouldRecoverCommittedSessionWhenConcurrentInsertLosesUniqueKey() {
        PaymentCheckoutSessionDO winner = payableSession();
        winner.setPaymentAction("PAYMENT");
        winner.setLocale("en-US");
        PaymentCheckoutSessionCreateCommandDTO retry = createCommand();
        retry.setPaymentAction("PAYMENT");
        retry.setRequestFingerprint("different-encrypted-request");
        when(sessionMapper.insert(any(PaymentCheckoutSessionDO.class)))
                .thenThrow(new DuplicateKeyException("uk_merchant_request"));
        when(sessionMapper.selectByMerchantRequestForShare("200001", "REQ-001")).thenReturn(winner);

        PaymentCheckoutSessionCreateResultDTO result = service.createSession(retry);

        assertThat(result.getIdempotentHit()).isTrue();
        assertThat(result.getCheckoutSessionId()).isEqualTo(winner.getCheckoutSessionId());
        verify(tokenMapper).insert(any(PaymentCheckoutTokenDO.class));
    }

    @Test
    void shouldRejectIdempotentCreateWhenFingerprintDiffers() {
        PaymentCheckoutSessionDO existed = payableSession();
        existed.setRequestFingerprint("fp-old");
        when(sessionMapper.selectByMerchantRequest("200001", "REQ-001")).thenReturn(existed);

        assertThatThrownBy(() -> service.createSession(createCommand()))
                .isInstanceOf(ServiceException.class)
                .extracting("code")
                .isEqualTo(ApiResultEnum.IDEMPOTENCY_REQUEST_CONFLICT.getCode());
    }

    @ParameterizedTest
    @CsvSource({"378282,AMEX", "500000,MAESTRO", "135492,UATP"})
    void shouldReportRecognizedButUnsupportedCardBin(String prefix, String brand) {
        PaymentCheckoutSessionDO sessionDO = payableSession();
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(sessionDO));
        when(sessionMapper.selectByCheckoutSessionId(sessionDO.getCheckoutSessionId())).thenReturn(sessionDO);
        PaymentCheckoutCardBinCommandDTO commandDTO = new PaymentCheckoutCardBinCommandDTO();
        commandDTO.setTokenHash("token-hash");
        commandDTO.setCheckoutSessionId(sessionDO.getCheckoutSessionId());
        commandDTO.setCardBin(prefix);

        PaymentCheckoutCardBinResultDTO resultDTO = service.resolveCardBin(commandDTO);

        assertThat(resultDTO.getCardBrand()).isEqualTo(brand);
        assertThat(resultDTO.getRecognized()).isTrue();
        assertThat(resultDTO.getSupported()).isFalse();
    }

    /**
     * 卡能力服务不可用时必须复用统一平台规则，避免兼容路径遗漏 UnionPay 等品牌。
     */
    @Test
    void shouldUseUnifiedCardBrandRuleWhenCardCapabilityServiceIsUnavailable() {
        log.info("验证卡能力服务不可用时收银台复用统一卡品牌规则");
        PaymentCheckoutSessionDO sessionDO = payableSession();
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(sessionDO));
        when(sessionMapper.selectByCheckoutSessionId(sessionDO.getCheckoutSessionId())).thenReturn(sessionDO);
        PaymentCheckoutCardBinCommandDTO commandDTO = new PaymentCheckoutCardBinCommandDTO();
        commandDTO.setTokenHash("token-hash");
        commandDTO.setCheckoutSessionId(sessionDO.getCheckoutSessionId());
        commandDTO.setCardBin("621234");

        PaymentCheckoutCardBinResultDTO resultDTO = service.resolveCardBin(commandDTO);

        assertThat(resultDTO.getCardBrand()).isEqualTo("UNIONPAY");
        assertThat(resultDTO.getRecognized()).isTrue();
        assertThat(resultDTO.getSupported()).isFalse();
        log.info("统一卡品牌规则验证完成，结果为 UnionPay 且当前 MID 不支持");
    }

    @Test
    void shouldRejectUnsupportedCardBrandBeforeCreatingAttempt() {
        PaymentCheckoutSessionDO sessionDO = payableSession();
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(sessionDO));
        when(sessionMapper.selectByCheckoutSessionId(sessionDO.getCheckoutSessionId())).thenReturn(sessionDO);
        PaymentCheckoutPaymentSubmitCommandDTO commandDTO = submitCommand();
        commandDTO.getCardInfo().setCardNo("378282246310005");

        assertThatThrownBy(() -> service.submitPayment(commandDTO))
                .isInstanceOf(ServiceException.class)
                .extracting("code")
                .isEqualTo(ApiResultEnum.MERCHANT_PAYMENT_CONFIG_UNAVAILABLE.getCode());
        verify(attemptMapper, never()).insert(any(PaymentCheckoutAttemptDO.class));
        verify(paymentTransactionService, never()).createPayment(any());
    }

    @Test
    void shouldRejectSubmissionOfDisplayOnlyWalletBeforeCreatingAttempt() {
        var session = payableSession();
        session.setAllowedPaymentMethodsJson("""
                [{"paymentMethod":"BANK_CARD","brands":["VISA"]},{"paymentMethod":"PAYPAL","hostedNonCardVerified":true}]
                """);
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(session));
        when(sessionMapper.selectByCheckoutSessionId(session.getCheckoutSessionId())).thenReturn(session);
        var command = submitCommand();
        command.setPaymentMethod("PAYPAL");

        assertThatThrownBy(() -> service.submitPayment(command)).isInstanceOfSatisfying(ServiceException.class,
                error -> assertThat(error.getCode()).isEqualTo(ApiResultEnum.TRANSACTION_TYPE_NOT_SUPPORTED.getCode()));
        verify(attemptMapper, never()).insert(any(PaymentCheckoutAttemptDO.class));
        verify(paymentTransactionService, never()).createPayment(any());
    }

    @Test
    void shouldReturnBlockedWithoutOrderDetailsWhenTokenInvalid() {
        PaymentCheckoutSessionQueryCommandDTO commandDTO = new PaymentCheckoutSessionQueryCommandDTO();
        commandDTO.setTokenHash("missing-token-hash");
        commandDTO.setClientIpHash("ip-hash");

        PaymentCheckoutSessionQueryResultDTO resultDTO = service.querySession(commandDTO);

        assertThat(resultDTO.getPageState()).isEqualTo(PaymentCheckoutPageStateEnum.BLOCKED.getCode());
        assertThat(resultDTO.getOrder()).isNull();
        assertThat(resultDTO.getMerchant()).isNull();
        verify(securityEventMapper).insert(any(PaymentCheckoutSecurityEventDO.class));
    }

    @Test
    void shouldConvergeTimedOutPreChannelThreeDsProcessingDuringStatusPolling() {
        PaymentCheckoutSessionDO processingSession = sessionWithStatus(PaymentCheckoutSessionStatusEnum.PROCESSING);
        processingSession.setLocale("zh-CN");
        PaymentCheckoutSessionDO retryableSession = sessionWithStatus(
                PaymentCheckoutSessionStatusEnum.FAILED);
        retryableSession.setProcessStage(PaymentCheckoutProcessStageEnum.RESULT_RENDERED.getCode());
        retryableSession.setVersion(2);
        PaymentCheckoutAttemptDO processingAttempt = processingAttempt(processingSession);
        processingAttempt.setThreeDsRequired(1);
        processingAttempt.setProcessStage(PaymentCheckoutProcessStageEnum.WAITING_CHANNEL.getCode());
        processingAttempt.setAuthenticationStartTime(null);
        processingAttempt.setSubmitTime(LocalDateTime.now().minusSeconds(601));
        PaymentCheckoutAttemptDO failedAttempt = attemptWithStatus(processingSession,
                PaymentCheckoutAttemptStatusEnum.FAILED,
                PaymentCheckoutProcessStageEnum.RESULT_RENDERED);
        failedAttempt.setFailureReasonCode("THREE_DS_AUTHENTICATION_FAILED");
        failedAttempt.setPayerVisibleMessage("Payment could not be completed. Please try another card or contact your bank.");
        failedAttempt.setVersion(2);
        PaymentCheckoutPaymentStatusCommandDTO commandDTO = new PaymentCheckoutPaymentStatusCommandDTO();
        commandDTO.setTokenHash("token-hash");
        commandDTO.setCheckoutSessionId(processingSession.getCheckoutSessionId());
        commandDTO.setCheckoutAttemptId(processingAttempt.getCheckoutAttemptId());

        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(processingSession));
        when(sessionMapper.selectByCheckoutSessionId(processingSession.getCheckoutSessionId()))
                .thenReturn(processingSession, processingSession, retryableSession);
        when(attemptMapper.selectByCheckoutAttemptId(processingAttempt.getCheckoutAttemptId()))
                .thenReturn(processingAttempt, failedAttempt);
        when(attemptMapper.markThreeDsTimedOutCas(anyString(), anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString(), any(), any(), any())).thenReturn(1);
        when(sessionMapper.markFailedCas(anyString(), anyString(), anyString(), any(), any())).thenReturn(1);

        PaymentCheckoutPaymentResultDTO resultDTO = service.queryPaymentStatus(commandDTO);

        assertThat(resultDTO.getPageState()).isEqualTo(PaymentCheckoutPageStateEnum.FAILED_RETRYABLE.getCode());
        assertThat(resultDTO.getFailure().getReasonCode()).isEqualTo(OpenApiResultCode.SYSTEM_ERROR.getCode());
        assertThat(resultDTO.getFailure().getMessage())
                .isEqualTo("Processing could not be completed. Check the original order or contact the merchant.");
        verify(sessionMapper).markFailedCas(eq(processingSession.getCheckoutSessionId()),
                eq(PaymentCheckoutSessionStatusEnum.FAILED.getCode()),
                eq(PaymentCheckoutProcessStageEnum.RESULT_RENDERED.getCode()), any(), any());
        verify(paymentTransactionService).failPreparedTransaction(
                any(), eq("THREE_DS_AUTHENTICATION_TIMEOUT"), anyString());
        verify(authenticationRecordService).recordTimeout(failedAttempt);
        assertThat(transactionOperations.isActive()).isFalse();
    }

    @Test
    void shouldConvergeTimedOutCoreTransactionOnlyAfterCheckoutTransactionCommits() {
        PaymentCheckoutSessionDO processingSession = sessionWithStatus(PaymentCheckoutSessionStatusEnum.PROCESSING);
        PaymentCheckoutSessionDO retryableSession = sessionWithStatus(
                PaymentCheckoutSessionStatusEnum.FAILED);
        PaymentCheckoutAttemptDO processingAttempt = processingAttempt(processingSession);
        processingAttempt.setThreeDsRequired(1);
        processingAttempt.setAuthenticationStartTime(LocalDateTime.now().minusSeconds(601));
        PaymentCheckoutAttemptDO failedAttempt = attemptWithStatus(processingSession,
                PaymentCheckoutAttemptStatusEnum.FAILED,
                PaymentCheckoutProcessStageEnum.RESULT_RENDERED);
        failedAttempt.setChannelResponseCode("THREE_DS_AUTHENTICATION_TIMEOUT");
        failedAttempt.setFailureReasonCode("THREE_DS_AUTHENTICATION_FAILED");
        PaymentCheckoutPaymentStatusCommandDTO commandDTO = paymentStatusCommand(processingSession, processingAttempt);

        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(processingSession));
        when(sessionMapper.selectByCheckoutSessionId(processingSession.getCheckoutSessionId()))
                .thenReturn(processingSession, processingSession, retryableSession);
        when(attemptMapper.selectByCheckoutAttemptId(processingAttempt.getCheckoutAttemptId()))
                .thenReturn(processingAttempt, failedAttempt);
        when(attemptMapper.markThreeDsTimedOutCas(anyString(), anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString(), any(), any(), any())).thenReturn(1);
        when(sessionMapper.markFailedCas(anyString(), anyString(), anyString(), any(), any())).thenReturn(1);
        when(paymentTransactionService.failPreparedTransaction(any(), anyString(), anyString()))
                .thenAnswer(invocation -> {
                    assertThat(transactionOperations.isActive()).isFalse();
                    return null;
                });
        org.mockito.Mockito.doAnswer(invocation -> {
            assertThat(transactionOperations.isActive()).isFalse();
            return null;
        }).when(authenticationRecordService).recordTimeout(failedAttempt);

        service.queryPaymentStatus(commandDTO);

        verify(paymentTransactionService).failPreparedTransaction(
                any(), eq("THREE_DS_AUTHENTICATION_TIMEOUT"), anyString());
        verify(authenticationRecordService).recordTimeout(failedAttempt);
    }

    @Test
    void shouldRetryCoreConvergenceForPreviouslyPersistedThreeDsTimeout() {
        PaymentCheckoutSessionDO failedSession = sessionWithStatus(
                PaymentCheckoutSessionStatusEnum.FAILED);
        PaymentCheckoutAttemptDO failedAttempt = attemptWithStatus(failedSession,
                PaymentCheckoutAttemptStatusEnum.FAILED,
                PaymentCheckoutProcessStageEnum.RESULT_RENDERED);
        failedAttempt.setChannelResponseCode("THREE_DS_AUTHENTICATION_TIMEOUT");
        failedAttempt.setFailureReasonCode("THREE_DS_AUTHENTICATION_FAILED");
        PaymentCheckoutPaymentStatusCommandDTO commandDTO = paymentStatusCommand(failedSession, failedAttempt);

        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(failedSession));
        when(sessionMapper.selectByCheckoutSessionId(failedSession.getCheckoutSessionId()))
                .thenReturn(failedSession);
        when(attemptMapper.selectByCheckoutAttemptId(failedAttempt.getCheckoutAttemptId()))
                .thenReturn(failedAttempt);

        service.queryPaymentStatus(commandDTO);

        verify(attemptMapper, never()).markThreeDsTimedOutCas(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString(), any(), any(), any());
        verify(authenticationRecordService).recordTimeout(failedAttempt);
        verify(paymentTransactionService).failPreparedTransaction(
                any(), eq("THREE_DS_AUTHENTICATION_TIMEOUT"), anyString());
    }

    @Test
    void shouldKeepRecentPreChannelThreeDsProcessingDuringStatusPolling() {
        PaymentCheckoutSessionDO processingSession = sessionWithStatus(PaymentCheckoutSessionStatusEnum.PROCESSING);
        processingSession.setLabelAmount(new BigDecimal("44.370000"));
        PaymentCheckoutAttemptDO processingAttempt = processingAttempt(processingSession);
        processingAttempt.setThreeDsRequired(1);
        processingAttempt.setProcessStage(PaymentCheckoutProcessStageEnum.WAITING_CHANNEL.getCode());
        processingAttempt.setAuthenticationStartTime(LocalDateTime.now().minusSeconds(599));
        PaymentCheckoutPaymentStatusCommandDTO commandDTO = paymentStatusCommand(processingSession, processingAttempt);

        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(processingSession));
        when(sessionMapper.selectByCheckoutSessionId(processingSession.getCheckoutSessionId()))
                .thenReturn(processingSession);
        when(attemptMapper.selectByCheckoutAttemptId(processingAttempt.getCheckoutAttemptId()))
                .thenReturn(processingAttempt);

        PaymentCheckoutPaymentResultDTO resultDTO = service.queryPaymentStatus(commandDTO);

        assertThat(resultDTO.getPageState()).isEqualTo(PaymentCheckoutPageStateEnum.PROCESSING.getCode());
        assertThat(resultDTO.getResult().getAmount()).isEqualByComparingTo("44.37");
        assertThat(resultDTO.getResult().getAmount().scale()).isEqualTo(2);
        verify(attemptMapper, never()).markThreeDsTimedOutCas(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString(), any(), any(), any());
        verify(sessionMapper, never()).markFailedCas(anyString(), anyString(), anyString(), any(), any());
    }

    @Test
    void shouldExposePendingPageStateWhenCurrentAttemptIsPending() {
        PaymentCheckoutSessionDO processingSession = sessionWithStatus(PaymentCheckoutSessionStatusEnum.PROCESSING);
        PaymentCheckoutAttemptDO pendingAttempt = processingAttempt(processingSession);
        pendingAttempt.setChannelStatus(PaymentTransactionStatusEnum.PENDING.getCode());
        PaymentCheckoutPaymentStatusCommandDTO commandDTO = paymentStatusCommand(processingSession, pendingAttempt);

        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(processingSession));
        when(sessionMapper.selectByCheckoutSessionId(processingSession.getCheckoutSessionId()))
                .thenReturn(processingSession);
        when(attemptMapper.selectByCheckoutAttemptId(pendingAttempt.getCheckoutAttemptId()))
                .thenReturn(pendingAttempt);

        PaymentCheckoutPaymentResultDTO resultDTO = service.queryPaymentStatus(commandDTO);

        assertThat(resultDTO.getPageState()).isEqualTo("PENDING");
        verify(sessionMapper, never()).markFailedCas(anyString(), anyString(), anyString(), any(), any());
    }

    @Test
    void shouldNotFailSessionWhenThreeDsTimeoutCasLosesToNewerAttemptState() {
        PaymentCheckoutSessionDO processingSession = sessionWithStatus(PaymentCheckoutSessionStatusEnum.PROCESSING);
        PaymentCheckoutAttemptDO timedOutAttempt = processingAttempt(processingSession);
        timedOutAttempt.setThreeDsRequired(1);
        timedOutAttempt.setAuthenticationStartTime(LocalDateTime.now().minusSeconds(601));
        PaymentCheckoutAttemptDO submittedAttempt = attemptWithStatus(processingSession,
                PaymentCheckoutAttemptStatusEnum.CHANNEL_SUBMITTED,
                PaymentCheckoutProcessStageEnum.WAITING_CHANNEL);
        submittedAttempt.setThreeDsRequired(1);
        submittedAttempt.setVersion(1);
        PaymentCheckoutPaymentStatusCommandDTO commandDTO = paymentStatusCommand(processingSession, timedOutAttempt);

        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(processingSession));
        when(sessionMapper.selectByCheckoutSessionId(processingSession.getCheckoutSessionId()))
                .thenReturn(processingSession, processingSession);
        when(attemptMapper.selectByCheckoutAttemptId(timedOutAttempt.getCheckoutAttemptId()))
                .thenReturn(timedOutAttempt, submittedAttempt);
        when(attemptMapper.markThreeDsTimedOutCas(anyString(), anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString(), any(), any(), any())).thenReturn(0);

        PaymentCheckoutPaymentResultDTO resultDTO = service.queryPaymentStatus(commandDTO);

        assertThat(resultDTO.getPageState()).isEqualTo(PaymentCheckoutPageStateEnum.PROCESSING.getCode());
        verify(sessionMapper, never()).markFailedCas(anyString(), anyString(), anyString(), any(), any());
        verifyNoInteractions(paymentTransactionService);
        verifyNoInteractions(authenticationRecordService);
    }

    @Test
    void shouldNeverApplyThreeDsTimeoutAfterFundsWereSubmittedToChannel() {
        PaymentCheckoutSessionDO processingSession = sessionWithStatus(PaymentCheckoutSessionStatusEnum.PROCESSING);
        PaymentCheckoutAttemptDO submittedProcessingAttempt = processingAttempt(processingSession);
        submittedProcessingAttempt.setThreeDsRequired(1);
        submittedProcessingAttempt.setAuthenticationStartTime(LocalDateTime.now().minusSeconds(601));
        submittedProcessingAttempt.setChannelSubmitTime(LocalDateTime.now().minusSeconds(590));
        PaymentCheckoutPaymentStatusCommandDTO commandDTO = paymentStatusCommand(
                processingSession, submittedProcessingAttempt);

        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(processingSession));
        when(sessionMapper.selectByCheckoutSessionId(processingSession.getCheckoutSessionId()))
                .thenReturn(processingSession);
        when(attemptMapper.selectByCheckoutAttemptId(submittedProcessingAttempt.getCheckoutAttemptId()))
                .thenReturn(submittedProcessingAttempt);

        PaymentCheckoutPaymentResultDTO resultDTO = service.queryPaymentStatus(commandDTO);

        assertThat(resultDTO.getPageState()).isEqualTo(PaymentCheckoutPageStateEnum.PROCESSING.getCode());
        verify(attemptMapper, never()).markThreeDsTimedOutCas(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString(), any(), any(), any());
        verify(sessionMapper, never()).markFailedCas(anyString(), anyString(), anyString(), any(), any());
    }

    @Test
    void shouldExposeMerchantBrandCapabilitiesWithoutExpandingSessionPaymentAuthorization() {
        var session = payableSession();
        var capabilities = mock(PaymentCheckoutCardCapabilityService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "cardCapabilityService", capabilities);
        var configured = new java.util.ArrayList<PaymentCheckoutSessionCreateCommandDTO.AllowedPaymentMethodDTO>();
        for (String method : List.of("BANK_CARD", "PAYPAL", "APPLE_PAY", "GOOGLE_PAY", "CASH_APP_PAY", "UPI", "BTC_ON_CHAIN", "PYUSD")) {
            var value = new PaymentCheckoutSessionCreateCommandDTO.AllowedPaymentMethodDTO();
            value.setPaymentMethod(method); value.setChannelCode("INTERNAL_CHANNEL");
            value.setBrands(method.equals("BANK_CARD") ? List.of("VISA", "MASTERCARD") : List.of());
            configured.add(value);
        }
        when(capabilities.resolveAllowedMethods(eq(session.getMerchantId()), eq(List.of()), eq(session.getLabelCurrency())))
                .thenReturn(configured);
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(session));
        when(sessionMapper.selectByCheckoutSessionId(session.getCheckoutSessionId())).thenReturn(session);
        var query = new PaymentCheckoutSessionQueryCommandDTO(); query.setTokenHash("token-hash");
        var result = service.querySession(query);
        assertThat(result.getMerchant().getSupportedPaymentMethods()).containsExactly(
                "BANK_CARD", "PAYPAL", "APPLE_PAY", "GOOGLE_PAY", "CASH_APP_PAY", "UPI", "BTC_ON_CHAIN", "PYUSD");
        assertThat(result.getMerchant().getSupportedCardBrands()).containsExactly("VISA", "MASTERCARD");
        assertThat(result.getPaymentMethods()).singleElement().satisfies(method -> assertThat(method.getPaymentMethod()).isEqualTo("BANK_CARD"));
        assertThat(JsonUtils.toJsonString(result.getMerchant())).doesNotContain("INTERNAL_CHANNEL", "midConfigId");
        when(capabilities.resolveAllowedMethods(eq(session.getMerchantId()), eq(List.of()), eq(session.getLabelCurrency())))
                .thenThrow(new IllegalStateException("fixture unavailable"));
        var fallback = service.querySession(query);
        assertThat(fallback.getPageState()).isEqualTo("PAYABLE");
        assertThat(fallback.getMerchant().getSupportedPaymentMethods()).isEmpty();
    }

    @Test
    void shouldShowOnlyRevalidatedLinkOptionsAndKeepWalletReadOnly() {
        var session = payableSession();
        session.setAllowedPaymentMethodsJson("""
                [{"paymentMethod":"APPLE_PAY","linkScopeVerified":true},
                {"paymentMethod":"BANK_CARD","brands":["VISA"],"linkScopeVerified":true}]
                """);
        var wallet = new PaymentCheckoutSessionCreateCommandDTO.AllowedPaymentMethodDTO();
        wallet.setPaymentMethod("APPLE_PAY");
        wallet.setLinkScopeVerified(true);
        var capabilities = mock(PaymentCheckoutCardCapabilityService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "cardCapabilityService", capabilities);
        when(capabilities.revalidateLinkScope(eq(session.getMerchantId()), eq(session.getLabelCurrency()), anyList()))
                .thenReturn(List.of(wallet));
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(session));
        when(sessionMapper.selectByCheckoutSessionId(session.getCheckoutSessionId())).thenReturn(session);
        var query = new PaymentCheckoutSessionQueryCommandDTO();
        query.setTokenHash("token-hash");

        var result = service.querySession(query);

        assertThat(result.getPageState()).isEqualTo("PAYABLE");
        assertThat(result.getPaymentMethods()).isEmpty();
        assertThat(result.getPaymentOptions()).singleElement().satisfies(option -> {
            assertThat(option.getPaymentMethod()).isEqualTo("APPLE_PAY");
            assertThat(option.isServerSubmitAllowed()).isFalse();
            assertThat(option.getExecutionStatus()).isEqualTo("COMPONENT_UNAVAILABLE");
        });
        assertThat(result.getMerchant().getSupportedPaymentMethods()).containsExactly("APPLE_PAY");
        assertThat(result.getCardEncryption()).isNull();
        verify(capabilities, never()).resolveAllowedMethods(anyString(), anyList(), anyString());
    }

    @Test
    void linkDisplaysOnlyFrozenMethodsAndBlocksUnavailablePayment() {
        var session = payableSession();
        session.setAllowedPaymentMethodsJson("""
                [{"paymentMethod":"BANK_CARD","brands":["VISA"],"linkScopeVerified":true},
                 {"paymentMethod":"PAYPAL","linkScopeVerified":true}]
                """);
        session.setBillingInfoJson("{\"email\":\"previous-payer@example.test\"}");
        var guard = mock(PaymentLinkCheckoutGuard.class);
        var capabilities = mock(PaymentCheckoutCardCapabilityService.class);
        ReflectionTestUtils.setField(service, "paymentLinkGuard", guard);
        ReflectionTestUtils.setField(service, "cardCapabilityService", capabilities);
        when(guard.isLinkedSession(session.getCheckoutSessionId())).thenReturn(true);
        when(guard.allowsNewSubmissionRead(eq(session.getCheckoutSessionId()), any())).thenReturn(true);
        when(capabilities.revalidateLinkScope(eq(session.getMerchantId()), eq(session.getLabelCurrency()), anyList()))
                .thenAnswer(invocation -> invocation.<List<PaymentCheckoutSessionCreateCommandDTO.AllowedPaymentMethodDTO>>
                        getArgument(2).stream().filter(method -> "BANK_CARD".equals(method.getPaymentMethod())).toList());
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(session));
        when(sessionMapper.selectByCheckoutSessionId(session.getCheckoutSessionId())).thenReturn(session);
        var query = new PaymentCheckoutSessionQueryCommandDTO();
        query.setTokenHash("token-hash");

        var result = service.querySession(query);

        assertThat(result.getPaymentLink()).isTrue();
        assertThat(result.getBillingInfo()).isNull();
        assertThat(result.getPaymentMethods()).singleElement().satisfies(card -> {
            assertThat(card.getBrands()).containsExactly("VISA");
            assertThat(card.isServerSubmitAllowed()).isTrue();
        });
        assertThat(result.getPaymentOptions()).hasSize(2);
        var display = result.getPaymentOptions().get(1);
        assertThat(display.getPaymentMethod()).isEqualTo("PAYPAL");
        assertThat(display.getExecutionStatus()).isEqualTo("COMPONENT_UNAVAILABLE");
        assertThat(display.isServerSubmitAllowed()).isFalse();
        assertThat(result.getMerchant().getSupportedPaymentMethods()).containsExactly("BANK_CARD", "PAYPAL");

        when(capabilities.revalidateLinkScope(eq(session.getMerchantId()), eq(session.getLabelCurrency()), anyList()))
                .thenReturn(List.of());
        var unavailable = service.querySession(query);
        assertThat(unavailable.getPageState()).isEqualTo("PAYABLE");
        assertThat(unavailable.getCheckout().getRetryAllowed()).isFalse();
        assertThat(unavailable.getPaymentOptions()).extracting(PaymentCheckoutSessionQueryResultDTO.PaymentMethodDTO::getPaymentMethod)
                .containsExactly("BANK_CARD", "PAYPAL");
        assertThat(unavailable.getPaymentOptions()).noneMatch(PaymentCheckoutSessionQueryResultDTO.PaymentMethodDTO::isServerSubmitAllowed);
    }

    @Test
    void linkWalletRequiresBillingForNewAuthorizationAndAllowsStatusWithoutIt() {
        var session = payableSession();
        session.setAllowedPaymentMethodsJson("""
                [{"paymentMethod":"APPLE_PAY","linkScopeVerified":true,"developmentLinkScope":true}]
                """);
        var guard = mock(PaymentLinkCheckoutGuard.class);
        var wallet = mock(CheckoutWalletSimulationService.class);
        var capabilities = mock(PaymentCheckoutCardCapabilityService.class);
        ReflectionTestUtils.setField(service, "paymentLinkGuard", guard);
        ReflectionTestUtils.setField(service, "walletSimulation", wallet);
        ReflectionTestUtils.setField(service, "cardCapabilityService", capabilities);
        when(guard.isLinkedSession(session.getCheckoutSessionId())).thenReturn(true);
        when(wallet.supports(session, "APPLE_PAY")).thenReturn(true);
        var option = new PaymentCheckoutSessionCreateCommandDTO.AllowedPaymentMethodDTO();
        option.setPaymentMethod("APPLE_PAY");
        when(capabilities.resolveHostedNonCardMethods(eq(session.getMerchantId()), eq(session.getLabelCurrency()),
                any(), eq(Set.of("APPLE_PAY")))).thenReturn(List.of(option));
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(session));
        when(sessionMapper.selectByCheckoutSessionId(session.getCheckoutSessionId())).thenReturn(session);

        for (String action : List.of("PREPARE", "OPEN")) {
            assertThatThrownBy(() -> service.simulateWallet(new CheckoutWalletSimulationCommand(
                    "token-hash", session.getCheckoutSessionId(), "APPLE_PAY", action, null, null)))
                    .isInstanceOfSatisfying(ServiceException.class,
                            error -> assertThat(error.getCode()).isEqualTo(ApiResultEnum.PARAM_INVALID.getCode()));
        }
        verify(wallet, never()).execute(any(), anyString(), anyString(), eq(true), any());

        service.simulateWallet(new CheckoutWalletSimulationCommand(
                "token-hash", session.getCheckoutSessionId(), "APPLE_PAY", "STATUS", null, null));
        verify(wallet).execute(session, "APPLE_PAY", "STATUS", true, null);

        session.setBillingInfoJson("{\"country\":\"USA\"}");
        var billing = new PaymentCheckoutPaymentSubmitCommandDTO.BillingCardHolderInfoDTO();
        billing.setFirstName("QA");
        billing.setLastName("Payer");
        billing.setEmail("payer@example.test");
        billing.setCountry("CAN");
        service.simulateWallet(new CheckoutWalletSimulationCommand(
                "token-hash", session.getCheckoutSessionId(), "APPLE_PAY", "PREPARE", billing, null));
        verify(capabilities).resolveHostedNonCardMethods(
                session.getMerchantId(), session.getLabelCurrency(), "CAN", Set.of("APPLE_PAY"));
    }

    @Test
    void hostedWalletRoutesWithTheCurrentPayerCountryAndRejectsUnsupportedCountry() {
        var session = payableSession();
        session.setBillingInfoJson("{\"country\":\"USA\"}");
        session.setAllowedPaymentMethodsJson("""
                [{"paymentMethod":"APPLE_PAY","hostedNonCardVerified":true}]
                """);
        var wallet = mock(CheckoutWalletSimulationService.class);
        var capabilities = mock(PaymentCheckoutCardCapabilityService.class);
        ReflectionTestUtils.setField(service, "walletSimulation", wallet);
        ReflectionTestUtils.setField(service, "cardCapabilityService", capabilities);
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(session));
        when(sessionMapper.selectByCheckoutSessionId(session.getCheckoutSessionId())).thenReturn(session);
        when(wallet.supports(session, "APPLE_PAY")).thenReturn(true);
        var option = new PaymentCheckoutSessionCreateCommandDTO.AllowedPaymentMethodDTO();
        option.setPaymentMethod("APPLE_PAY");
        when(capabilities.resolveHostedNonCardMethods(session.getMerchantId(), session.getLabelCurrency(),
                "DEU", Set.of("APPLE_PAY"))).thenReturn(List.of(option));

        assertThatThrownBy(() -> service.simulateWallet(new CheckoutWalletSimulationCommand(
                "token-hash", session.getCheckoutSessionId(), "APPLE_PAY", "PREPARE", null, "CAN")))
                .isInstanceOfSatisfying(ServiceException.class,
                        error -> assertThat(error.getCode()).isEqualTo(ApiResultEnum.MERCHANT_PAYMENT_CONFIG_UNAVAILABLE.getCode()));
        verify(wallet, never()).execute(eq(session), anyString(), anyString(), eq(false), any());

        service.simulateWallet(new CheckoutWalletSimulationCommand(
                "token-hash", session.getCheckoutSessionId(), "APPLE_PAY", "PREPARE", null, "DEU"));
        var billing = ArgumentCaptor.forClass(PaymentCreateCommandDTO.BillingCardHolderInfoDTO.class);
        verify(wallet).execute(eq(session), eq("APPLE_PAY"), eq("PREPARE"), eq(false), billing.capture());
        assertThat(billing.getValue().getCountry()).isEqualTo("DEU");
        assertThat(session.getBillingInfoJson()).contains("USA");
    }

    @Test
    void oldLinkWalletReturnUsesPlatformResultOriginAfterCheckingChannel() {
        var session = sessionWithStatus(PaymentCheckoutSessionStatusEnum.SUCCESS);
        session.setCheckoutDomain("http://localhost:5175");
        var guard = mock(PaymentLinkCheckoutGuard.class);
        var wallet = mock(CheckoutWalletSimulationService.class);
        var configs = mock(SystemConfigReadService.class);
        ReflectionTestUtils.setField(service, "paymentLinkGuard", guard);
        ReflectionTestUtils.setField(service, "walletSimulation", wallet);
        service.setSystemConfigReadService(configs);
        when(wallet.returned("return-token", "CHANNEL_TX_001")).thenReturn(session.getCheckoutSessionId());
        when(guard.isLinkedSession(session.getCheckoutSessionId())).thenReturn(true);
        when(sessionMapper.selectByCheckoutSessionIdForUpdate(session.getCheckoutSessionId())).thenReturn(session);
        when(configs.findEnabledValue("platform.checkout.frontend-base-url"))
                .thenReturn(java.util.Optional.of("http://127.0.0.1:5175/"));

        var result = service.handleWalletReturn(new WalletSimulationReturnCommand("return-token", "CHANNEL_TX_001"));

        assertThat(result.getCheckoutStatus()).isEqualTo("SUCCESS");
        assertThat(result.getCheckoutUrl()).startsWith("http://127.0.0.1:5175/checkout/");
        assertThat(session.getCheckoutDomain()).isEqualTo("http://localhost:5175");
        verify(wallet).returned("return-token", "CHANNEL_TX_001");
    }

    @Test
    void shouldRevalidateGovernedDirectCheckoutAndHideTheUnavailableCard() {
        var session = payableSession();
        session.setPaymentAction("PAYMENT");
        session.setAllowedPaymentMethodsJson("""
                [{"paymentMethod":"BANK_CARD","brands":["VISA"],"linkScopeVerified":false}]
                """);
        var capabilities = mock(PaymentCheckoutCardCapabilityService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "cardCapabilityService", capabilities);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "admissionEnforcementEnabled", true);
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(session));
        when(sessionMapper.selectByCheckoutSessionId(session.getCheckoutSessionId())).thenReturn(session);
        when(capabilities.revalidateLinkScope(eq(session.getMerchantId()), eq(session.getLabelCurrency()), anyList()))
                .thenReturn(List.of());
        var query = new PaymentCheckoutSessionQueryCommandDTO();
        query.setTokenHash("token-hash");

        var result = service.querySession(query);

        assertThat(result.getPageState()).isEqualTo("BLOCKED");
        assertThat(result.getCheckout().getRetryAllowed()).isFalse();
        assertThat(result.getPaymentOptions()).isEmpty();
        assertThat(result.getMerchant().getSupportedCardBrands()).isEmpty();
        assertThat(result.getCardEncryption()).isNull();
        verify(capabilities, never()).resolveAllowedMethods(anyString(), anyList(), anyString());
    }

    @Test
    void shouldQueryPayableSessionAndMarkTokenUsed() {
        PaymentCheckoutSessionDO sessionDO = payableSession();
        sessionDO.setLabelAmount(new BigDecimal("49.970000"));
        PaymentCheckoutTokenDO tokenDO = activeToken(sessionDO);
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(tokenDO);
        when(sessionMapper.selectByCheckoutSessionId(sessionDO.getCheckoutSessionId())).thenReturn(sessionDO);
        PaymentCheckoutSessionQueryCommandDTO commandDTO = new PaymentCheckoutSessionQueryCommandDTO();
        commandDTO.setTokenHash("token-hash");
        commandDTO.setClientIpHash("ip-hash");
        commandDTO.setUserAgentHash("ua-hash");

        PaymentCheckoutSessionQueryResultDTO resultDTO = service.querySession(commandDTO);

        assertThat(resultDTO.getPageState()).isEqualTo(PaymentCheckoutPageStateEnum.PAYABLE.getCode());
        assertThat(resultDTO.getOrder().getAmount()).isEqualByComparingTo("49.97");
        assertThat(resultDTO.getOrder().getAmount().scale()).isEqualTo(2);
        assertThat(resultDTO.getPaymentMethods()).hasSize(1);
        verify(tokenMapper).markUsed(eq("token-hash"), eq("ip-hash"), eq("ua-hash"), any());
        verify(sessionMapper).markOpened(eq(sessionDO.getCheckoutSessionId()), any());
    }

    @Test
    void shouldIssueNewCardEncryptionMetadataAfterPreviousAttemptLimitWasReached() {
        PaymentCheckoutSessionDO sessionDO = sessionWithStatus(
                PaymentCheckoutSessionStatusEnum.FAILED);
        sessionDO.setAttemptCount(3);
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(sessionDO));
        when(sessionMapper.selectByCheckoutSessionId(sessionDO.getCheckoutSessionId())).thenReturn(sessionDO);
        PaymentCheckoutCardEnvelopeService envelopeService = mock(PaymentCheckoutCardEnvelopeService.class);
        PaymentCheckoutSessionQueryResultDTO.CardEncryptionDTO encryptionDTO =
                new PaymentCheckoutSessionQueryResultDTO.CardEncryptionDTO();
        encryptionDTO.setNonce("retry-nonce");
        when(envelopeService.issue(sessionDO.getCheckoutSessionId())).thenReturn(encryptionDTO);
        ReflectionTestUtils.setField(service, "cardEnvelopeService", envelopeService);
        PaymentCheckoutSessionQueryCommandDTO commandDTO = new PaymentCheckoutSessionQueryCommandDTO();
        commandDTO.setTokenHash("token-hash");

        PaymentCheckoutSessionQueryResultDTO resultDTO = service.querySession(commandDTO);

        assertThat(resultDTO.getCardEncryption()).isSameAs(encryptionDTO);
        assertThat(JsonUtils.toJsonString(resultDTO)).doesNotContain("remainingAttemptCount");
        verify(envelopeService).issue(sessionDO.getCheckoutSessionId());
    }

    @Test
    void shouldRenderFullOrderAfterPaymentDeadlineExpires() {
        log.info("用例开始：校验超时订单仍可通过长期链接查询完整结果且不可再次支付");
        PaymentCheckoutSessionDO sessionDO = sessionWithStatus(PaymentCheckoutSessionStatusEnum.FAILED);
        sessionDO.setExpireTime(LocalDateTime.now().minusMinutes(1));
        sessionDO.setLastSubmitTime(null);
        sessionDO.setProcessStage(PaymentCheckoutProcessStageEnum.RESULT_RENDERED.getCode());
        sessionDO.setResultSnapshot("{\"pageState\":\"EXPIRED\",\"failureCode\":\"PAYMENT_TIMEOUT\"}");
        PaymentCheckoutTokenDO tokenDO = activeToken(sessionDO);
        tokenDO.setExpireTime(LocalDateTime.now().plusDays(30));
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(tokenDO);
        when(sessionMapper.selectByCheckoutSessionId(sessionDO.getCheckoutSessionId())).thenReturn(sessionDO);
        PaymentCheckoutSessionQueryCommandDTO commandDTO = new PaymentCheckoutSessionQueryCommandDTO();
        commandDTO.setTokenHash("token-hash");

        PaymentCheckoutSessionQueryResultDTO resultDTO = service.querySession(commandDTO);

        assertThat(resultDTO.getPageState()).isEqualTo(PaymentCheckoutPageStateEnum.EXPIRED.getCode());
        assertThat(resultDTO.getMerchant().getDisplayName()).isEqualTo("Scott Demo Store");
        assertThat(resultDTO.getOrder().getOrderNo()).isEqualTo("M202607270001");
        assertThat(resultDTO.getCheckout().getRetryAllowed()).isFalse();
        assertThat(resultDTO.getPaymentResult().getFailure().getRetryAllowed()).isFalse();
        assertThat(resultDTO.getCardEncryption()).isNull();
        log.info("用例结果：超时页面保留商户与订单数据，未下发重试资格及卡加密元数据");
    }

    @Test
    void shouldKeepSuccessfulOrderReadOnlyAfterPaymentDeadline() {
        var result = queryCompletedOrderAfterDeadline(PaymentCheckoutSessionStatusEnum.SUCCESS);

        assertThat(result.getPageState()).isEqualTo("SUCCEEDED");
        assertThat(result.getPaymentResult().getPageState()).isEqualTo("SUCCEEDED");
        assertThat(result.getPaymentResult().getResult().getMerchantOrderNo()).isEqualTo("M202607270001");
    }

    @Test
    void shouldKeepFailedOrderReadOnlyAfterPaymentDeadline() {
        var result = queryCompletedOrderAfterDeadline(PaymentCheckoutSessionStatusEnum.FAILED);

        assertThat(result.getPageState()).isEqualTo("FAILED_FINAL");
        assertThat(result.getPaymentResult().getPageState()).isEqualTo("FAILED_FINAL");
        assertThat(result.getPaymentResult().getFailure().getRetryAllowed()).isFalse();
    }

    /** 付款期限与链接查看权限独立。已提交的终态订单保留完整订单和原结果，不能再发起尝试。 */
    private PaymentCheckoutSessionQueryResultDTO queryCompletedOrderAfterDeadline(PaymentCheckoutSessionStatusEnum status) {
        var session = sessionWithStatus(status);
        session.setExpireTime(LocalDateTime.now().minusSeconds(1));
        var token = activeToken(session);
        token.setExpireTime(null);
        boolean success = status == PaymentCheckoutSessionStatusEnum.SUCCESS;
        var attempt = attemptWithStatus(session, success ? PaymentCheckoutAttemptStatusEnum.SUCCEEDED
                : PaymentCheckoutAttemptStatusEnum.FAILED, PaymentCheckoutProcessStageEnum.RESULT_RENDERED);
        attempt.setChannelStatus(status.getCode());
        if (!success) {
            attempt.setFailureReasonCode("CHANNEL_DECLINED");
        }
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(token);
        when(sessionMapper.selectByCheckoutSessionId(session.getCheckoutSessionId())).thenReturn(session);
        when(attemptMapper.selectByCheckoutAttemptId(session.getLastAttemptId())).thenReturn(attempt);
        var command = new PaymentCheckoutSessionQueryCommandDTO();
        command.setTokenHash("token-hash");

        var result = service.querySession(command);

        assertThat(result.getMerchant().getDisplayName()).isEqualTo(session.getMerchantDisplayName());
        assertThat(result.getOrder().getOrderNo()).isEqualTo(session.getMerchantOrderNo());
        assertThat(result.getOrder().getSubject()).isEqualTo(session.getOrderSubject());
        assertThat(result.getOrder().getAmount()).isEqualByComparingTo(session.getLabelAmount());
        assertThat(result.getOrder().getCurrency()).isEqualTo(session.getLabelCurrency());
        assertThat(result.getCheckout().getRetryAllowed()).isFalse();
        assertThat(result.getPaymentOptions()).noneMatch(PaymentCheckoutSessionQueryResultDTO.PaymentMethodDTO::isServerSubmitAllowed);
        assertThat(result.getCardEncryption()).isNull();
        return result;
    }

    @Test
    void shouldExpireDuePayableSessionsWithCas() {
        log.info("用例开始：校验任务仅对 CAS 成功的未提交订单写入超时事件和商户通知");
        LocalDateTime now = LocalDateTime.now();
        PaymentCheckoutSessionDO first = payableSession();
        first.setExpireTime(now.minusMinutes(5));
        first.setMerchantNotifyUrl("https://merchant.example/notify?key=secret");
        PaymentCheckoutSessionDO second = payableSession();
        second.setCheckoutSessionId("2607271200000000000099");
        second.setExpireTime(now.minusMinutes(1));
        when(sessionMapper.selectExpireDue(now, 100)).thenReturn(List.of(first, second));
        when(sessionMapper.markPaymentTimeoutCas(anyString(), anyString(), eq(0), eq(now))).thenReturn(1, 0);
        when(merchantNotificationMapper.insertLogical(any())).thenReturn(1);

        int expired = service.expireDue(now, 100);

        assertThat(expired).isEqualTo(1);
        ArgumentCaptor<PaymentCheckoutEventDO> eventCaptor = ArgumentCaptor.forClass(PaymentCheckoutEventDO.class);
        verify(eventMapper).insert(eventCaptor.capture());
        assertThat(eventCaptor.getValue().getCheckoutStatusAfter())
                .isEqualTo(PaymentCheckoutSessionStatusEnum.FAILED.getCode());
        ArgumentCaptor<com.scott.payment.payment.entity.TransactionMerchantNotificationDO> notificationCaptor =
                ArgumentCaptor.forClass(com.scott.payment.payment.entity.TransactionMerchantNotificationDO.class);
        verify(merchantNotificationMapper).insertLogical(notificationCaptor.capture());
        assertThat(notificationCaptor.getValue().getNextRetryTime()).isEqualTo(now.plusSeconds(5));
        assertThat(notificationCaptor.getValue().getMaxRetryCount()).isEqualTo(5);
        Map<String, Object> timeoutPayload = JsonUtils.parseObject(
                notificationCaptor.getValue().getPayloadJson(), new TypeReference<>() {
                });
        assertThat(timeoutPayload).containsOnlyKeys(
                "merchantInfo", "orderInfo", "transactionInfo", "checkoutSessionId");
        assertThat(timeoutPayload).doesNotContainKeys(
                "merchantId", "orderNo", "transactionId", "transactionStatus");
        assertThat((Map<String, Object>) timeoutPayload.get("merchantInfo"))
                .containsEntry("merchantId", first.getMerchantId());
        assertThat((Map<String, Object>) timeoutPayload.get("orderInfo"))
                .containsEntry("orderNo", first.getMerchantOrderNo());
        assertThat((Map<String, Object>) timeoutPayload.get("transactionInfo"))
                .containsEntry("transactionStatus", PaymentTransactionStatusEnum.FAILED.getCode())
                .containsEntry("processStage", PaymentProcessStageEnum.FINISHED.getCode())
                .containsEntry("transactionDateTime", first.getExpireTime().toString())
                .containsEntry("failReasonCode", "PAYMENT_TIMEOUT")
                .containsEntry("failReasonMessage", "Payment was not completed within the allowed time");
        assertThat(timeoutPayload).containsEntry("checkoutSessionId", first.getCheckoutSessionId());
        verify(merchantNotificationInitialDeliveryService).schedule(
                eq(notificationCaptor.getValue()), eq(0), eq(now));
        log.info("用例结果：两个候选中仅一个 CAS 成功，审计状态为 FAILED 且生成一条通知任务");
    }

    @Test
    void shouldSubmitNonThreeDsPaymentUsingThePolicyRouteIdentity() {
        PaymentCheckoutSessionDO sessionDO = payableSession();
        attachMerchantCheckoutSnapshots(sessionDO);
        PaymentCheckoutSessionDO payingSessionDO = sessionWithStatus(PaymentCheckoutSessionStatusEnum.PROCESSING);
        PaymentCheckoutSessionDO processingSessionDO = sessionWithStatus(PaymentCheckoutSessionStatusEnum.PROCESSING);
        PaymentCheckoutSessionDO succeededSessionDO = sessionWithStatus(PaymentCheckoutSessionStatusEnum.SUCCESS);
        attachMerchantCheckoutSnapshots(payingSessionDO);
        attachMerchantCheckoutSnapshots(processingSessionDO);
        attachMerchantCheckoutSnapshots(succeededSessionDO);
        PaymentCheckoutAttemptDO channelSubmittedAttempt = attemptWithStatus(sessionDO,
                PaymentCheckoutAttemptStatusEnum.CHANNEL_SUBMITTED,
                PaymentCheckoutProcessStageEnum.SUBMIT_CHANNEL);
        PaymentCheckoutAttemptDO succeededAttempt = attemptWithStatus(sessionDO,
                PaymentCheckoutAttemptStatusEnum.SUCCEEDED,
                PaymentCheckoutProcessStageEnum.RESULT_RENDERED);
        PaymentCreateResultDTO coreResult = successPaymentResult();
        PaymentCheckoutTokenDO tokenDO = activeToken(sessionDO);
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(tokenDO);
        when(sessionMapper.selectByCheckoutSessionId(sessionDO.getCheckoutSessionId()))
                .thenReturn(sessionDO, payingSessionDO, processingSessionDO, succeededSessionDO);
        when(attemptMapper.selectMaxAttemptNo(sessionDO.getCheckoutSessionId())).thenReturn(0);
        when(sessionMapper.markSubmittedCas(anyString(), anyString(), anyString(), anyString(), any(), any(), any(), eq(0), any()))
                .thenReturn(1);
        when(attemptMapper.markChannelSubmittedCas(anyString(), anyString(), anyString(), eq(0), any())).thenReturn(1);
        when(attemptMapper.markResultCas(anyString(), anyString(), anyString(), any(), any(), any(), any(), any(), any(), any(), eq(0), any()))
                .thenReturn(1);
        when(attemptMapper.selectByCheckoutAttemptId(anyString())).thenReturn(channelSubmittedAttempt, succeededAttempt);
        when(sessionMapper.markProcessingCas(anyString(), anyString(), eq(0), any())).thenReturn(1);
        when(sessionMapper.markSucceededCas(anyString(), anyString(), anyString(), anyString(), anyString(), any(), eq(0), any()))
                .thenReturn(1);
        when(paymentTransactionService.submitPreparedTransaction(any())).thenReturn(coreResult);
        ArgumentCaptor<PaymentCheckoutAttemptDO> attemptCaptor = ArgumentCaptor.forClass(PaymentCheckoutAttemptDO.class);
        ArgumentCaptor<PaymentCreateCommandDTO> createCommandCaptor = ArgumentCaptor.forClass(PaymentCreateCommandDTO.class);

        PaymentCheckoutPaymentResultDTO resultDTO = service.submitPayment(submitCommand());

        verify(attemptMapper).insert(attemptCaptor.capture());
        PaymentCheckoutAttemptDO attemptDO = attemptCaptor.getValue();
        assertThat(resultDTO.getPageState()).isEqualTo(PaymentCheckoutPageStateEnum.SUCCEEDED.getCode());
        assertThat(attemptDO.getCardNumberMasked()).isEqualTo("512345******0008");
        assertThat(attemptDO.getCardBin()).isEqualTo("512345");
        assertThat(attemptDO.getCardLast4()).isEqualTo("0008");
        assertThat(attemptDO.getPaymentAccountHash()).hasSize(64);
        assertThat(attemptDO.getPaymentAccountHash()).doesNotContain("512345");
        assertThat(attemptDO.getBrowserInfoJson()).contains("\"securityCode\":\"***\"");
        assertThat(attemptDO.getAttemptStatus()).isEqualTo(PaymentCheckoutAttemptStatusEnum.CARD_SUBMITTED.getCode());
        verify(threeDsService).authenticate(any(), any(), any(), anyString(), any());
        verify(paymentTransactionService).preparePayment(createCommandCaptor.capture());
        verify(paymentTransactionService).submitPreparedTransaction(any());
        assertThat(createCommandCaptor.getValue().getRequestSource()).isEqualTo("HOSTED_CHECKOUT");
        assertThat(createCommandCaptor.getValue().getSourceUrl()).isNull();
        assertThat(createCommandCaptor.getValue().getChannelIdentity().getChannelCode()).isEqualTo("MPGS");
        assertThat(createCommandCaptor.getValue().getChannelIdentity().getChannelId()).isEqualTo(101L);
        assertThat(createCommandCaptor.getValue().getChannelIdentity().getChannelMidConfigId()).isEqualTo(1001L);
        assertThat(createCommandCaptor.getValue().getBillingCardHolderInfo().getEmail())
                .isEqualTo("buyer@example.com");
        assertThat(createCommandCaptor.getValue().getPayerInfo().getEmail())
                .isEqualTo("merchant-payer@example.com");
        assertThat(createCommandCaptor.getValue().getIngressClientIp()).isEqualTo("198.51.100.11");
        assertThat(createCommandCaptor.getValue().getPayerIp()).isEqualTo("198.51.100.11");
        assertThat(createCommandCaptor.getValue().getPayerInfo().getSessionId()).isEqualTo("SESSION-001");
        assertThat(createCommandCaptor.getValue().getSubMerchantInfo().getSubId()).isEqualTo("SUB-1001");
        assertThat(createCommandCaptor.getValue().getShippingInfo().getStreet())
                .isEqualTo("200 Shipping Street");
        assertThat(createCommandCaptor.getValue().getGoodsInfo()).singleElement()
                .extracting(PaymentCreateCommandDTO.GoodsInfoDTO::getName)
                .isEqualTo("Travel Booking");
    }

    @Test
    void statusRecoversTheOriginalAttemptAfterHardInterruptionWithoutDispatchingAChannelRequest() {
        PaymentPreparationOwnershipService preparationOwnership = mock(PaymentPreparationOwnershipService.class);
        service.setPreparationOwnership(preparationOwnership);
        PaymentCheckoutSessionDO session = sessionWithStatus(PaymentCheckoutSessionStatusEnum.PROCESSING);
        session.setPaymentAction("PAYMENT");
        PaymentCheckoutAttemptDO original = attemptWithStatus(session, PaymentCheckoutAttemptStatusEnum.CARD_SUBMITTED,
                PaymentCheckoutProcessStageEnum.CARD_SUBMITTED);
        original.setAttemptRequestId("original-request");
        original.setOperationId("OP-PROVISIONAL");
        LocalDateTime originalTime = LocalDateTime.of(2026, 9, 30, 23, 59, 59, 999_000_000);
        original.setTransactionDateTime(originalTime);

        PaymentCreateResultDTO committed = processingPaymentResult();
        committed.setTransactionId("TX-AUTHORITATIVE");
        committed.setOperationId("OP-AUTHORITATIVE");
        TransactionIdempotencyDO operation = new TransactionIdempotencyDO();
        operation.setTransactionId(committed.getTransactionId());
        operation.setOperationId(committed.getOperationId());
        operation.setTransactionDateTime(originalTime);
        operation.setTransactionStatus(committed.getStatus());
        operation.setResultSnapshot(JsonUtils.toJsonString(committed));

        PaymentCheckoutAttemptDO associated = processingAttempt(session);
        associated.setTransactionId(committed.getTransactionId());
        associated.setOperationId(committed.getOperationId());
        associated.setTransactionDateTime(originalTime);
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(session));
        when(sessionMapper.selectByCheckoutSessionId(session.getCheckoutSessionId())).thenReturn(session);
        when(attemptMapper.selectByCheckoutAttemptId(original.getCheckoutAttemptId()))
                .thenReturn(original, associated, associated);
        when(preparationOwnership.recoverCheckoutPreparation(
                session.getMerchantId(), session.getMerchantOrderNo(), original.getAttemptRequestId(),
                "PAYMENT", original.getTransactionId(), original.getOperationId(), originalTime, true))
                .thenReturn(new CheckoutRecovery(CheckoutRecoveryState.ATTACHED, operation));
        when(attemptMapper.markCorePreparedCas(eq(original.getCheckoutAttemptId()), eq(committed.getOperationId()),
                eq(committed.getTransactionId()), eq(originalTime), any(), any(), any(), any(), any(), any(),
                any(), any(), any())).thenAnswer(invocation -> {
                    assertThat(transactionOperations.isActive()).isTrue();
                    return 1;
                });
        when(sessionMapper.syncPreparedIdentityCas(eq(session.getCheckoutSessionId()), eq(original.getCheckoutAttemptId()),
                eq(original.getTransactionId()), eq(original.getOperationId()), eq(committed.getTransactionId()),
                eq(committed.getOperationId()), eq(originalTime), any(), any(), any())).thenAnswer(invocation -> {
                    assertThat(transactionOperations.isActive()).isTrue();
                    return 1;
                });
        when(sessionMapper.selectPersistedTransactionId(
                session.getMerchantId(), session.getMerchantOrderNo(), committed.getTransactionId()))
                .thenReturn(committed.getTransactionId());

        var result = service.queryPaymentStatus(paymentStatusCommand(session, original));

        assertThat(result.getResult().getTransactionId()).isEqualTo(committed.getTransactionId());
        assertThat(result.getResult().getTransactionDateTime()).isEqualTo(originalTime);
        verify(attemptMapper).markCorePreparedCas(eq(original.getCheckoutAttemptId()), eq(committed.getOperationId()),
                eq(committed.getTransactionId()), eq(originalTime), any(), any(), any(), any(), any(), any(),
                any(), any(), any());
        verifyNoInteractions(threeDsService, paymentTransactionService);
    }

    @Test
    void checkoutStatusHidesTheCandidateWhenNoCommittedReceiptExists() {
        PaymentPreparationOwnershipService preparationOwnership = mock(PaymentPreparationOwnershipService.class);
        service.setPreparationOwnership(preparationOwnership);
        PaymentCheckoutSessionDO session = sessionWithStatus(PaymentCheckoutSessionStatusEnum.PROCESSING);
        PaymentCheckoutAttemptDO attempt = attemptWithStatus(session, PaymentCheckoutAttemptStatusEnum.CARD_SUBMITTED,
                PaymentCheckoutProcessStageEnum.WAITING_CORE_PREPARATION);
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(session));
        when(sessionMapper.selectByCheckoutSessionId(session.getCheckoutSessionId())).thenReturn(session);
        when(attemptMapper.selectByCheckoutAttemptId(attempt.getCheckoutAttemptId())).thenReturn(attempt);
        when(preparationOwnership.recoverCheckoutPreparation(any(), any(), any(), any(), any(), any(), any(), eq(false)))
                .thenReturn(new CheckoutRecovery(CheckoutRecoveryState.ACTIVE, null));

        var result = service.queryPaymentStatus(paymentStatusCommand(session, attempt));

        assertThat(result.getPageState()).isEqualTo(PaymentCheckoutPageStateEnum.PROCESSING.getCode());
        assertThat(result.getResult().getTransactionId()).isNull();
        assertThat(result.getResult().getTransactionDateTime()).isNull();
        verifyNoInteractions(threeDsService, paymentTransactionService);
    }

    @Test
    void checkoutOnlyOffersRetryAfterAuthorityConfirmsPreparationTerminated() {
        PaymentPreparationOwnershipService preparationOwnership = mock(PaymentPreparationOwnershipService.class);
        service.setPreparationOwnership(preparationOwnership);
        PaymentCheckoutSessionDO session = sessionWithStatus(PaymentCheckoutSessionStatusEnum.PROCESSING);
        PaymentCheckoutSessionDO failedSession = sessionWithStatus(PaymentCheckoutSessionStatusEnum.FAILED);
        PaymentCheckoutAttemptDO attempt = attemptWithStatus(session, PaymentCheckoutAttemptStatusEnum.CARD_SUBMITTED,
                PaymentCheckoutProcessStageEnum.WAITING_CORE_PREPARATION);
        PaymentCheckoutAttemptDO failedAttempt = attemptWithStatus(failedSession, PaymentCheckoutAttemptStatusEnum.FAILED,
                PaymentCheckoutProcessStageEnum.RESULT_RENDERED);
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(session));
        when(sessionMapper.selectByCheckoutSessionId(session.getCheckoutSessionId())).thenReturn(session, failedSession);
        when(attemptMapper.selectByCheckoutAttemptId(attempt.getCheckoutAttemptId())).thenReturn(attempt, failedAttempt);
        when(preparationOwnership.recoverCheckoutPreparation(any(), any(), any(), any(), any(), any(), any(), eq(false)))
                .thenReturn(new CheckoutRecovery(CheckoutRecoveryState.TERMINATED, null));
        when(attemptMapper.markResultCas(eq(attempt.getCheckoutAttemptId()), eq("FAILED"), eq("RESULT_RENDERED"),
                isNull(), isNull(), isNull(), eq("CHANNEL_REQUEST_NOT_SENT"), isNull(), anyString(),
                anyString(), eq(attempt.getVersion()), any())).thenReturn(1);
        when(sessionMapper.markFailedCas(eq(session.getCheckoutSessionId()), eq("FAILED"), eq("RESULT_RENDERED"),
                eq(session.getVersion()), any())).thenReturn(1);

        var result = service.queryPaymentStatus(paymentStatusCommand(session, attempt));

        assertThat(result.getPageState()).isEqualTo(PaymentCheckoutPageStateEnum.FAILED_RETRYABLE.getCode());
        assertThat(result.getResult().getTransactionId()).isNull();
        verifyNoInteractions(threeDsService, paymentTransactionService);
    }

    @Test
    void statusNeverTakesAStoredChannelContextFromItsForegroundOwner() {
        PaymentPreparationOwnershipService preparationOwnership = mock(PaymentPreparationOwnershipService.class);
        service.setPreparationOwnership(preparationOwnership);
        PaymentCheckoutSessionDO session = sessionWithStatus(PaymentCheckoutSessionStatusEnum.PROCESSING);
        PaymentCheckoutAttemptDO attempt = attemptWithStatus(session, PaymentCheckoutAttemptStatusEnum.CARD_SUBMITTED,
                PaymentCheckoutProcessStageEnum.CARD_SUBMITTED);
        attempt.setChannelRequestId("CR-FOREGROUND");
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(session));
        when(sessionMapper.selectByCheckoutSessionId(session.getCheckoutSessionId())).thenReturn(session);
        when(attemptMapper.selectByCheckoutAttemptId(attempt.getCheckoutAttemptId())).thenReturn(attempt);

        var result = service.queryPaymentStatus(paymentStatusCommand(session, attempt));

        assertThat(result.getPageState()).isEqualTo(PaymentCheckoutPageStateEnum.PROCESSING.getCode());
        verifyNoInteractions(preparationOwnership, threeDsService, paymentTransactionService);
    }

    @Test
    void shouldReturnNineFieldPostActionOnlyForTerminalTransactionWithRedirectUrl() {
        PaymentCheckoutSessionDO succeededSession = sessionWithStatus(PaymentCheckoutSessionStatusEnum.SUCCESS);
        succeededSession.setLocale("zh-CN");
        succeededSession.setRedirectUrl("https://merchant.example/result");
        PaymentCheckoutAttemptDO succeededAttempt = attemptWithStatus(succeededSession,
                PaymentCheckoutAttemptStatusEnum.SUCCEEDED,
                PaymentCheckoutProcessStageEnum.RESULT_RENDERED);
        LocalDateTime transactionDateTime = LocalDateTime.of(2026, 8, 14, 15, 0, 0, 123_000_000);
        succeededAttempt.setChannelStatus(PaymentTransactionStatusEnum.SUCCESS.getCode());
        succeededAttempt.setChannelResponseCode("T200");
        succeededAttempt.setChannelResponseMessage("Success");
        succeededAttempt.setTransactionDateTime(transactionDateTime);
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(succeededSession));
        when(sessionMapper.selectByCheckoutSessionId(succeededSession.getCheckoutSessionId()))
                .thenReturn(succeededSession, succeededSession);
        when(attemptMapper.selectByCheckoutAttemptId(succeededAttempt.getCheckoutAttemptId()))
                .thenReturn(succeededAttempt);

        PaymentCheckoutPaymentResultDTO resultDTO = service.queryPaymentStatus(
                paymentStatusCommand(succeededSession, succeededAttempt));

        PaymentCheckoutPaymentResultDTO.ActionDTO action = resultDTO.getActions();
        assertThat(action.getMethod()).isEqualTo("POST");
        assertThat(action.getRedirectUrl()).isEqualTo("https://merchant.example/result");
        assertThat(action.getDelaySeconds()).isEqualTo(5);
        Map<String, Object> formFields = JsonUtils.parseObject(
                JsonUtils.toJsonString(action.getFormFields()), new TypeReference<>() {
                });
        assertThat(formFields).containsOnlyKeys(
                "merchantId", "orderNo", "orderId", "transactionId", "transactionType",
                "transactionStatus", "transactionDateTime", "code", "message");
        assertThat(formFields).containsEntry("merchantId", "200001")
                .containsEntry("orderNo", "M202607270001")
                .containsEntry("orderId", "REQ-001")
                .containsEntry("transactionId", "2607271200000000000047")
                .containsEntry("transactionType", "PAYMENT")
                .containsEntry("transactionStatus", "SUCCESS")
                .containsEntry("code", OpenApiResultCode.TRANSACTION_SUCCESS.getCode())
                .containsEntry("message", "Success");
        assertThat(action.getFormFields().getTransactionDateTime()).isEqualTo(transactionDateTime);
    }

    @Test
    void shouldKeepRetryableFailureOnCheckoutEvenWhenRedirectUrlWasProvided() {
        PaymentCheckoutSessionDO failedSession = sessionWithStatus(PaymentCheckoutSessionStatusEnum.FAILED);
        failedSession.setRedirectUrl("https://merchant.example/result");
        PaymentCheckoutAttemptDO failedAttempt = attemptWithStatus(failedSession,
                PaymentCheckoutAttemptStatusEnum.FAILED,
                PaymentCheckoutProcessStageEnum.RESULT_RENDERED);
        failedAttempt.setChannelStatus(PaymentTransactionStatusEnum.FAILED.getCode());
        failedAttempt.setFailureReasonCode("CHANNEL_DECLINED");
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(failedSession));
        when(sessionMapper.selectByCheckoutSessionId(failedSession.getCheckoutSessionId()))
                .thenReturn(failedSession, failedSession);
        when(attemptMapper.selectByCheckoutAttemptId(failedAttempt.getCheckoutAttemptId()))
                .thenReturn(failedAttempt);

        PaymentCheckoutPaymentResultDTO resultDTO = service.queryPaymentStatus(
                paymentStatusCommand(failedSession, failedAttempt));

        assertThat(resultDTO.getPageState()).isEqualTo(PaymentCheckoutPageStateEnum.FAILED_RETRYABLE.getCode());
        assertThat(resultDTO.getActions()).isNull();
    }

    @Test
    void shouldStayOnResultPageWhenRedirectUrlWasNotProvided() {
        PaymentCheckoutSessionDO succeededSession = sessionWithStatus(PaymentCheckoutSessionStatusEnum.SUCCESS);
        PaymentCheckoutAttemptDO succeededAttempt = attemptWithStatus(succeededSession,
                PaymentCheckoutAttemptStatusEnum.SUCCEEDED,
                PaymentCheckoutProcessStageEnum.RESULT_RENDERED);
        succeededAttempt.setChannelStatus(PaymentTransactionStatusEnum.SUCCESS.getCode());
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(succeededSession));
        when(sessionMapper.selectByCheckoutSessionId(succeededSession.getCheckoutSessionId()))
                .thenReturn(succeededSession, succeededSession);
        when(attemptMapper.selectByCheckoutAttemptId(succeededAttempt.getCheckoutAttemptId()))
                .thenReturn(succeededAttempt);

        PaymentCheckoutPaymentResultDTO resultDTO = service.queryPaymentStatus(
                paymentStatusCommand(succeededSession, succeededAttempt));

        assertThat(resultDTO.getActions()).isNull();
    }

    @Test
    void shouldFailRetryablyWhenRouteFailsBeforeChannelSubmission() {
        PaymentCheckoutSessionDO sessionDO = payableSession();
        PaymentCheckoutSessionDO payingSessionDO = sessionWithStatus(PaymentCheckoutSessionStatusEnum.PROCESSING);
        payingSessionDO.setAttemptCount(3);
        PaymentCheckoutSessionDO retryableSessionDO = sessionWithStatus(
                PaymentCheckoutSessionStatusEnum.FAILED);
        PaymentCheckoutAttemptDO failedAttempt = attemptWithStatus(sessionDO,
                PaymentCheckoutAttemptStatusEnum.FAILED,
                PaymentCheckoutProcessStageEnum.RESULT_RENDERED);
        failedAttempt.setFailureReasonCode("ROUTE_FAILED");
        failedAttempt.setPayerVisibleMessage("Payment could not be completed. Please try another card or contact your bank.");
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(sessionDO));
        when(sessionMapper.selectByCheckoutSessionId(sessionDO.getCheckoutSessionId()))
                .thenReturn(sessionDO, payingSessionDO, payingSessionDO, retryableSessionDO);
        when(attemptMapper.selectMaxAttemptNo(sessionDO.getCheckoutSessionId())).thenReturn(0);
        when(sessionMapper.markSubmittedCas(anyString(), anyString(), anyString(), anyString(), any(), any(), any(), eq(0), any()))
                .thenReturn(1);
        when(attemptMapper.markResultCas(anyString(), anyString(), anyString(), any(), any(), any(), any(), any(), any(), any(), eq(0), any()))
                .thenReturn(1);
        when(attemptMapper.selectByCheckoutAttemptId(anyString())).thenReturn(failedAttempt);
        when(sessionMapper.markFailedCas(anyString(), anyString(), anyString(), any(), any())).thenReturn(1);
        when(threeDsService.authenticate(any(), any(), any(), anyString(), any()))
                .thenThrow(new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "no channel route candidate"));

        PaymentCheckoutPaymentResultDTO resultDTO = service.submitPayment(submitCommand());

        assertThat(resultDTO.getPageState()).isEqualTo(PaymentCheckoutPageStateEnum.FAILED_RETRYABLE.getCode());
        assertThat(resultDTO.getFailure().getReasonCode()).isEqualTo(OpenApiResultCode.SYSTEM_ERROR.getCode());
        verify(attemptMapper).markResultCas(anyString(), eq("FAILED"), eq("RESULT_RENDERED"),
                isNull(), isNull(), isNull(), eq("ROUTE_FAILED"), isNull(),
                eq("Payment could not be completed. Please try another card or contact your bank."),
                anyString(), eq(0), any());
        verify(sessionMapper).markFailedCas(anyString(), eq("FAILED"),
                eq("RESULT_RENDERED"), eq(0), any());
        verify(paymentTransactionService).preparePayment(any());
        verify(paymentTransactionService).failPreparedTransaction(any(), eq("ROUTE_FAILED"), anyString());
    }


    @Test
    void shouldPersistTheFullPaymentLinkDescriptionWithinTheOperationSchemaContract() throws Exception {
        String description = "商".repeat(500);
        PaymentCheckoutSessionDO session = payableSession();
        session.setOrderDescription(description);
        var attempt = attemptWithStatus(session, PaymentCheckoutAttemptStatusEnum.CARD_SUBMITTED,
                PaymentCheckoutProcessStageEnum.CARD_SUBMITTED);
        PaymentCreateCommandDTO.TransactionInfoDTO info = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                service, "toCoreTransactionInfo", session, attempt);
        assertThat(info.getDescription()).isEqualTo(description);
        java.nio.file.Path root = java.nio.file.Path.of("").toAbsolutePath();
        while (!java.nio.file.Files.exists(root.resolve("docs/sql/payment_acquiring_表结构.sql"))) root = root.getParent();
        String schema = java.nio.file.Files.readString(root.resolve("docs/sql/payment_acquiring_表结构.sql"));
        int begin = schema.indexOf("CREATE TABLE `transaction_operation` (");
        String operation = schema.substring(begin, schema.indexOf("ENGINE=", begin));
        var limit = java.util.regex.Pattern.compile("`description`\\s+varchar\\((\\d+)\\)", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(operation);
        assertThat(limit.find()).isTrue();
        try (var connection = java.sql.DriverManager.getConnection("jdbc:h2:mem:checkoutDescription;MODE=MySQL", "sa", "");
             var sql = connection.createStatement()) {
            sql.execute("CREATE TABLE transaction_operation(description VARCHAR(" + limit.group(1) + "))");
            try (var insert = connection.prepareStatement("INSERT INTO transaction_operation(description) VALUES(?)")) {
                insert.setString(1, info.getDescription());
                insert.executeUpdate();
            }
            try (var result = sql.executeQuery("SELECT description FROM transaction_operation")) {
                assertThat(result.next()).isTrue();
                assertThat(result.getString(1)).isEqualTo(description);
            }
        }
    }

    @Test
    void shouldConvergeCheckoutWhenCorePreparationRollsBackAndNoCoreTransactionExists() {
        PaymentCheckoutSessionDO sessionDO = payableSession();
        PaymentCheckoutSessionDO payingSessionDO = sessionWithStatus(PaymentCheckoutSessionStatusEnum.PROCESSING);
        payingSessionDO.setAttemptCount(3);
        PaymentCheckoutSessionDO retryableSessionDO = sessionWithStatus(
                PaymentCheckoutSessionStatusEnum.FAILED);
        PaymentCheckoutAttemptDO failedAttempt = attemptWithStatus(sessionDO,
                PaymentCheckoutAttemptStatusEnum.FAILED,
                PaymentCheckoutProcessStageEnum.RESULT_RENDERED);
        failedAttempt.setFailureReasonCode("ROUTE_FAILED");
        failedAttempt.setPayerVisibleMessage("Payment could not be completed. Please try another card or contact your bank.");
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(sessionDO));
        when(sessionMapper.selectByCheckoutSessionId(sessionDO.getCheckoutSessionId()))
                .thenReturn(sessionDO, payingSessionDO, payingSessionDO, retryableSessionDO);
        when(attemptMapper.selectMaxAttemptNo(sessionDO.getCheckoutSessionId())).thenReturn(0);
        when(sessionMapper.markSubmittedCas(anyString(), anyString(), anyString(), anyString(), any(), any(), any(), eq(0), any()))
                .thenReturn(1);
        when(attemptMapper.markResultCas(anyString(), anyString(), anyString(), any(), any(), any(), any(), any(), any(), any(), eq(0), any()))
                .thenReturn(1);
        when(attemptMapper.selectByCheckoutAttemptId(anyString())).thenReturn(failedAttempt);
        when(sessionMapper.markFailedCas(anyString(), anyString(), anyString(), any(), any())).thenReturn(1);
        org.mockito.Mockito.doThrow(new org.springframework.dao.DataIntegrityViolationException("synthetic persistence failure"))
                .when(paymentTransactionService).preparePayment(any());
        when(paymentTransactionService.failPreparedTransaction(any(), anyString(), anyString()))
                .thenThrow(new ServiceException(ApiResultEnum.ORDER_NOT_FOUND));

        PaymentCheckoutPaymentResultDTO resultDTO = service.submitPayment(submitCommand());

        assertThat(resultDTO.getPageState()).isEqualTo(PaymentCheckoutPageStateEnum.FAILED_RETRYABLE.getCode());
        assertThat(resultDTO.getFailure().getReasonCode()).isEqualTo(OpenApiResultCode.SYSTEM_ERROR.getCode());
        verify(attemptMapper).markResultCas(anyString(), eq("FAILED"), eq("RESULT_RENDERED"),
                isNull(), isNull(), isNull(), eq("ROUTE_FAILED"), isNull(),
                eq("Payment could not be completed. Please try another card or contact your bank."),
                anyString(), eq(0), any());
        verify(sessionMapper).markFailedCas(anyString(), eq("FAILED"),
                eq("RESULT_RENDERED"), eq(0), any());
        verify(threeDsService, never()).authenticate(any(), any(), any(), anyString(), any());
        verify(paymentTransactionService, never()).submitPreparedTransaction(any());
        verify(paymentTransactionService).preparePayment(any());
        verify(paymentTransactionService).failPreparedTransaction(any(), eq("ROUTE_FAILED"), anyString());
    }

    @Test
    void shouldKeepUncertainCleanupErrorsFromBecomingRetryableFailures() {
        PaymentCheckoutSessionDO sessionDO = payableSession();
        PaymentCheckoutSessionDO payingSessionDO = sessionWithStatus(PaymentCheckoutSessionStatusEnum.PROCESSING);
        payingSessionDO.setAttemptCount(3);
        PaymentCheckoutSessionDO retryableSessionDO = sessionWithStatus(
                PaymentCheckoutSessionStatusEnum.FAILED);
        PaymentCheckoutAttemptDO failedAttempt = attemptWithStatus(sessionDO,
                PaymentCheckoutAttemptStatusEnum.FAILED,
                PaymentCheckoutProcessStageEnum.RESULT_RENDERED);
        failedAttempt.setFailureReasonCode("ROUTE_FAILED");
        failedAttempt.setPayerVisibleMessage("Payment could not be completed. Please try another card or contact your bank.");
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(sessionDO));
        when(sessionMapper.selectByCheckoutSessionId(sessionDO.getCheckoutSessionId()))
                .thenReturn(sessionDO, payingSessionDO, payingSessionDO, retryableSessionDO);
        when(attemptMapper.selectMaxAttemptNo(sessionDO.getCheckoutSessionId())).thenReturn(0);
        when(sessionMapper.markSubmittedCas(anyString(), anyString(), anyString(), anyString(), any(), any(), any(), eq(0), any()))
                .thenReturn(1);
        when(attemptMapper.markResultCas(anyString(), anyString(), anyString(), any(), any(), any(), any(), any(), any(), any(), eq(0), any()))
                .thenReturn(1);
        when(attemptMapper.selectByCheckoutAttemptId(anyString())).thenReturn(failedAttempt);
        when(sessionMapper.markFailedCas(anyString(), anyString(), anyString(), any(), any())).thenReturn(1);
        org.mockito.Mockito.doThrow(new org.springframework.dao.DataIntegrityViolationException("synthetic persistence failure"))
                .when(paymentTransactionService).preparePayment(any());
        when(paymentTransactionService.failPreparedTransaction(any(), anyString(), anyString()))
                .thenThrow(new ServiceException(ApiResultEnum.NETWORK_BUSY));

        assertThatThrownBy(() -> service.submitPayment(submitCommand()))
                .isInstanceOfSatisfying(ServiceException.class,
                        error -> assertThat(error.getCode()).isEqualTo(ApiResultEnum.NETWORK_BUSY.getCode()));
        verify(sessionMapper, never()).markFailedCas(anyString(), anyString(), anyString(), any(), any());
        verify(paymentTransactionService, never()).submitPreparedTransaction(any());
    }

    @Test
    void shouldNotReopenPaymentWhenCoreFailsAfterChannelSubmissionWasMarked() {
        PaymentCheckoutSessionDO sessionDO = payableSession();
        PaymentCheckoutSessionDO payingSessionDO = sessionWithStatus(PaymentCheckoutSessionStatusEnum.PROCESSING);
        PaymentCheckoutAttemptDO submittedAttempt = attemptWithStatus(sessionDO,
                PaymentCheckoutAttemptStatusEnum.CHANNEL_SUBMITTED,
                PaymentCheckoutProcessStageEnum.SUBMIT_CHANNEL);
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(sessionDO));
        when(sessionMapper.selectByCheckoutSessionId(sessionDO.getCheckoutSessionId()))
                .thenReturn(sessionDO, payingSessionDO);
        when(attemptMapper.selectMaxAttemptNo(sessionDO.getCheckoutSessionId())).thenReturn(0);
        when(sessionMapper.markSubmittedCas(anyString(), anyString(), anyString(), anyString(), any(), any(), any(), eq(0), any()))
                .thenReturn(1);
        when(attemptMapper.markChannelSubmittedCas(anyString(), anyString(), anyString(), eq(0), any()))
                .thenReturn(1);
        when(attemptMapper.selectByCheckoutAttemptId(anyString())).thenReturn(submittedAttempt);
        when(paymentTransactionService.submitPreparedTransaction(any()))
                .thenThrow(new ServiceException(ApiResultEnum.INTERNAL_SERVER_ERROR.getCode(), "unknown funding result"));

        assertThatThrownBy(() -> service.submitPayment(submitCommand()))
                .isInstanceOf(ServiceException.class)
                .hasMessage("unknown funding result");

        verify(attemptMapper).markChannelSubmittedCas(anyString(), eq("CHANNEL_SUBMITTED"),
                eq("SUBMIT_CHANNEL"), eq(0), any());
        verify(attemptMapper, never()).markResultCas(anyString(), anyString(), anyString(),
                any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(sessionMapper, never()).markFailedCas(anyString(), anyString(), anyString(), any(), any());
    }

    @Test
    void shouldReturnThreeDsHtmlWithoutSubmittingFundsBeforeAuthenticationPasses() {
        PaymentCheckoutSessionDO sessionDO = payableSession();
        sessionDO.setCheckoutDomain("http://127.0.0.1:5175");
        var config = mock(com.scott.payment.component.db.systemconfig.service.SystemConfigReadService.class);
        when(config.findEnabledValue("platform.gateway.base-url"))
                .thenReturn(java.util.Optional.of("https://gateway.example.test/"));
        service.setSystemConfigReadService(config);
        PaymentCheckoutSessionDO payingSessionDO = sessionWithStatus(PaymentCheckoutSessionStatusEnum.PROCESSING);
        PaymentCheckoutSessionDO processingSessionDO = sessionWithStatus(PaymentCheckoutSessionStatusEnum.PROCESSING);
        payingSessionDO.setCheckoutDomain(sessionDO.getCheckoutDomain());
        processingSessionDO.setCheckoutDomain(sessionDO.getCheckoutDomain());
        PaymentCheckoutAttemptDO channelSubmittedAttempt = attemptWithStatus(sessionDO,
                PaymentCheckoutAttemptStatusEnum.CHANNEL_SUBMITTED,
                PaymentCheckoutProcessStageEnum.SUBMIT_CHANNEL);
        PaymentCheckoutAttemptDO processingAttempt = attemptWithStatus(sessionDO,
                PaymentCheckoutAttemptStatusEnum.PROCESSING,
                PaymentCheckoutProcessStageEnum.WAITING_CHANNEL);
        PaymentCheckoutTokenDO tokenDO = activeToken(sessionDO);
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(tokenDO);
        when(sessionMapper.selectByCheckoutSessionId(sessionDO.getCheckoutSessionId()))
                .thenReturn(sessionDO, payingSessionDO, processingSessionDO, processingSessionDO);
        when(attemptMapper.selectMaxAttemptNo(sessionDO.getCheckoutSessionId())).thenReturn(0);
        when(sessionMapper.markSubmittedCas(anyString(), anyString(), anyString(), anyString(), any(), any(), any(), eq(0), any()))
                .thenReturn(1);
        PaymentCheckoutAttemptDO initiatedAttempt = attemptWithStatus(sessionDO,
                PaymentCheckoutAttemptStatusEnum.THREE_DS_INITIATED,
                PaymentCheckoutProcessStageEnum.AUTHENTICATE_PAYER);
        initiatedAttempt.setChannelCode("MPGS");
        PaymentCheckoutAttemptDO requiredAttempt = attemptWithStatus(sessionDO,
                PaymentCheckoutAttemptStatusEnum.THREE_DS_REQUIRED,
                PaymentCheckoutProcessStageEnum.WAITING_3DS);
        requiredAttempt.setChannelCode("MPGS");
        when(attemptMapper.markAuthenticationResultCas(anyString(), anyString(), anyString(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1);
        when(attemptMapper.markThreeDsRequiredCas(anyString(), anyString(), anyString(), any(), any(), any(), any(), any()))
                .thenReturn(1);
        when(attemptMapper.selectByCheckoutAttemptId(anyString())).thenReturn(initiatedAttempt, requiredAttempt);
        when(sessionMapper.markAuthenticatingCas(anyString(), anyString(), any(), any())).thenReturn(1);
        when(threeDsService.authenticate(any(), any(), any(), anyString(), any())).thenReturn(challengeThreeDsResult());

        PaymentCheckoutPaymentResultDTO resultDTO = service.submitPayment(submitCommand());

        assertThat(resultDTO.getPageState()).isEqualTo(PaymentCheckoutPageStateEnum.THREE_DS_REQUIRED.getCode());
        assertThat(resultDTO.getThreeDsAction().getPhase()).isEqualTo(ChannelThreeDsPhase.AUTHENTICATE.name());
        assertThat(resultDTO.getThreeDsAction().getHtml()).contains("acs.example.test/challenge");
        assertThat(resultDTO.getThreeDsAction().getReturnUrl())
                .startsWith("https://gateway.example.test/checkout/api/v1/3ds/bridge?");
        verify(threeDsService).authenticate(any(), any(), any(), anyString(), any());
        verify(paymentTransactionService).preparePayment(any());
        verify(paymentTransactionService, never()).submitPreparedTransaction(any());
        verify(paymentTransactionService, never()).resumePreparedTransaction(any());
    }

    @Test
    void shouldSubmitFundsOnlyAfterServerConfirmedThreeDsPass() {
        PaymentCheckoutSessionDO sessionDO = payableSession();
        PaymentCheckoutSessionDO payingSessionDO = sessionWithStatus(PaymentCheckoutSessionStatusEnum.PROCESSING);
        PaymentCheckoutSessionDO succeededSessionDO = sessionWithStatus(PaymentCheckoutSessionStatusEnum.SUCCESS);
        PaymentCheckoutAttemptDO passedAttempt = attemptWithStatus(sessionDO,
                PaymentCheckoutAttemptStatusEnum.THREE_DS_PASSED,
                PaymentCheckoutProcessStageEnum.SUBMIT_CHANNEL);
        PaymentCheckoutAttemptDO submittedAttempt = attemptWithStatus(sessionDO,
                PaymentCheckoutAttemptStatusEnum.CHANNEL_SUBMITTED,
                PaymentCheckoutProcessStageEnum.SUBMIT_CHANNEL);
        PaymentCheckoutAttemptDO succeededAttempt = attemptWithStatus(sessionDO,
                PaymentCheckoutAttemptStatusEnum.SUCCEEDED,
                PaymentCheckoutProcessStageEnum.RESULT_RENDERED);
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(sessionDO));
        when(sessionMapper.selectByCheckoutSessionId(sessionDO.getCheckoutSessionId()))
                .thenReturn(sessionDO, payingSessionDO, payingSessionDO, succeededSessionDO);
        when(attemptMapper.selectMaxAttemptNo(sessionDO.getCheckoutSessionId())).thenReturn(0);
        when(sessionMapper.markSubmittedCas(anyString(), anyString(), anyString(), anyString(), any(), any(), any(), eq(0), any()))
                .thenReturn(1);
        when(attemptMapper.markAuthenticationResultCas(anyString(), anyString(), anyString(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1);
        when(attemptMapper.markChannelSubmittedCas(anyString(), anyString(), anyString(), any(), any())).thenReturn(1);
        when(attemptMapper.markResultCas(anyString(), anyString(), anyString(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(1);
        when(attemptMapper.selectByCheckoutAttemptId(anyString()))
                .thenReturn(passedAttempt, submittedAttempt, succeededAttempt);
        when(sessionMapper.markSucceededCas(anyString(), anyString(), anyString(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(1);
        when(threeDsService.authenticate(any(), any(), any(), anyString(), any())).thenReturn(passedThreeDsResult());
        ArgumentCaptor<PaymentCreateCommandDTO> commandCaptor = ArgumentCaptor.forClass(PaymentCreateCommandDTO.class);
        ArgumentCaptor<PaymentInitialPreparationResultDTO> preparationCaptor =
                ArgumentCaptor.forClass(PaymentInitialPreparationResultDTO.class);

        PaymentCheckoutPaymentResultDTO resultDTO = service.submitPayment(submitCommand());

        assertThat(resultDTO.getPageState()).isEqualTo(PaymentCheckoutPageStateEnum.SUCCEEDED.getCode());
        verify(paymentTransactionService).preparePayment(commandCaptor.capture());
        verify(paymentTransactionService).submitPreparedTransaction(preparationCaptor.capture());
        assertThat(commandCaptor.getValue().getThreeDsRequired()).isTrue();
        assertThat(commandCaptor.getValue().getThreeDsInfo().getAuthenticationStatus()).isEqualTo("PASSED");
        assertThat(commandCaptor.getValue().getThreeDsInfo().getAuthenticationTransactionId())
                .isEqualTo("3DS2607271200000000000047");
        assertThat(commandCaptor.getValue().getChannelIdentity().getChannelOrderNo())
                .isEqualTo("2607271200000000000047");
        assertThat(commandCaptor.getValue().getChannelIdentity().getChannelTransactionId())
                .isEqualTo("FUNDS-TX-001");
        assertThat(preparationCaptor.getValue().getCommandDTO().getChannelIdentity().getChannelOrderNo())
                .isEqualTo("2607271200000000000047");
        assertThat(preparationCaptor.getValue().getCommandDTO().getChannelIdentity().getChannelTransactionId())
                .isEqualTo("FUNDS-TX-001");
    }

    @Test
    void shouldCreateNewTransactionAfterPreviousAttemptLimitWasReached() {
        PaymentCheckoutSessionDO failedSessionDO = sessionWithStatus(PaymentCheckoutSessionStatusEnum.FAILED);
        failedSessionDO.setAttemptCount(3);
        PaymentCheckoutSessionDO payingSessionDO = sessionWithStatus(PaymentCheckoutSessionStatusEnum.PROCESSING);
        PaymentCheckoutSessionDO processingSessionDO = sessionWithStatus(PaymentCheckoutSessionStatusEnum.PROCESSING);
        PaymentCheckoutAttemptDO channelSubmittedAttempt = newRetryAttempt(failedSessionDO,
                PaymentCheckoutAttemptStatusEnum.CHANNEL_SUBMITTED,
                PaymentCheckoutProcessStageEnum.SUBMIT_CHANNEL,
                "ATTEMPT-RETRY-002");
        PaymentCheckoutAttemptDO processingAttempt = newRetryAttempt(failedSessionDO,
                PaymentCheckoutAttemptStatusEnum.PROCESSING,
                PaymentCheckoutProcessStageEnum.WAITING_CHANNEL,
                "ATTEMPT-RETRY-002");
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(failedSessionDO));
        when(sessionMapper.selectByCheckoutSessionId(failedSessionDO.getCheckoutSessionId()))
                .thenReturn(failedSessionDO, payingSessionDO, processingSessionDO, processingSessionDO);
        when(attemptMapper.selectMaxAttemptNo(failedSessionDO.getCheckoutSessionId())).thenReturn(3);
        when(sessionMapper.markSubmittedCas(anyString(), anyString(), anyString(), anyString(), any(), any(), any(), eq(0), any()))
                .thenReturn(1);
        when(attemptMapper.markChannelSubmittedCas(anyString(), anyString(), anyString(), eq(0), any())).thenReturn(1);
        when(attemptMapper.markResultCas(anyString(), anyString(), anyString(), any(), any(), any(), any(), any(), any(), any(), eq(0), any()))
                .thenReturn(1);
        when(attemptMapper.selectByCheckoutAttemptId(anyString())).thenReturn(channelSubmittedAttempt, processingAttempt);
        when(sessionMapper.markProcessingCas(anyString(), anyString(), eq(0), any())).thenReturn(1);
        when(paymentTransactionService.submitPreparedTransaction(any())).thenReturn(processingPaymentResult());
        PaymentCheckoutPaymentSubmitCommandDTO commandDTO = submitCommand();
        commandDTO.setAttemptRequestId("ATTEMPT-RETRY-002");
        ArgumentCaptor<PaymentCheckoutAttemptDO> attemptCaptor = ArgumentCaptor.forClass(PaymentCheckoutAttemptDO.class);

        PaymentCheckoutPaymentResultDTO resultDTO = service.submitPayment(commandDTO);

        verify(attemptMapper).insert(attemptCaptor.capture());
        assertThat(resultDTO.getPageState()).isEqualTo(PaymentCheckoutPageStateEnum.PROCESSING.getCode());
        assertThat(attemptCaptor.getValue().getAttemptNo()).isEqualTo(4);
        assertThat(attemptCaptor.getValue().getTransactionId())
                .isEqualTo(channelSubmittedAttempt.getTransactionId())
                .isNotEqualTo(failedSessionDO.getLatestTransactionId());
    }

    @Test
    void shouldRejectNewPaymentAttemptAfterSessionExpires() {
        PaymentCheckoutSessionDO expiredSessionDO = sessionWithStatus(PaymentCheckoutSessionStatusEnum.FAILED);
        expiredSessionDO.setExpireTime(LocalDateTime.now().minusMinutes(1));
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(expiredSessionDO));
        when(sessionMapper.selectByCheckoutSessionId(expiredSessionDO.getCheckoutSessionId()))
                .thenReturn(expiredSessionDO);

        assertThatThrownBy(() -> service.submitPayment(submitCommand()))
                .isInstanceOf(ServiceException.class)
                .hasMessage("checkout session expired");
        verify(attemptMapper, never()).insert(any(PaymentCheckoutAttemptDO.class));
        verify(sessionMapper, never()).markSubmittedCas(anyString(), anyString(), anyString(), anyString(),
                any(), any(), any(), any(), any());
    }

    /**
     * 从未点击付款的订单到达截止时间后，同样必须在创建支付尝试前被拒绝。
     */
    @Test
    void shouldRejectFirstPaymentAttemptAfterSessionExpires() {
        log.info("用例开始：校验从未点击付款的订单在截止时间后不能创建首次支付尝试");
        PaymentCheckoutSessionDO expiredSessionDO = payableSession();
        expiredSessionDO.setExpireTime(LocalDateTime.now().minusMinutes(1));
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(expiredSessionDO));
        when(sessionMapper.selectByCheckoutSessionId(expiredSessionDO.getCheckoutSessionId()))
                .thenReturn(expiredSessionDO);

        assertThatThrownBy(() -> service.submitPayment(submitCommand()))
                .isInstanceOf(ServiceException.class)
                .hasMessage("checkout session expired");
        verify(attemptMapper, never()).insert(any(PaymentCheckoutAttemptDO.class));
        verify(sessionMapper, never()).markSubmittedCas(anyString(), anyString(), anyString(), anyString(),
                any(), any(), any(), any(), any());
        log.info("用例结果：过期首次提交在写支付尝试和状态 CAS 之前已被拒绝");
    }

    @Test
    void shouldBlockInvalidThreeDsReturnToken() {
        PaymentCheckoutThreeDsReturnCommandDTO commandDTO = new PaymentCheckoutThreeDsReturnCommandDTO();
        commandDTO.setCheckoutSessionId("2607271200000000000010");
        commandDTO.setCheckoutAttemptId("2607271200000000000038");
        commandDTO.setThreeDsReturnTokenHash("invalid-hash");
        PaymentCheckoutAttemptDO attemptDO = processingAttempt(payableSession());
        attemptDO.setAttemptStatus(PaymentCheckoutAttemptStatusEnum.THREE_DS_REQUIRED.getCode());
        attemptDO.setThreeDsReturnTokenHash("expected-hash");
        when(attemptMapper.selectByCheckoutAttemptId(commandDTO.getCheckoutAttemptId())).thenReturn(attemptDO);

        PaymentCheckoutPaymentResultDTO resultDTO = service.handleThreeDsReturn(commandDTO);

        assertThat(resultDTO.getPageState()).isEqualTo(PaymentCheckoutPageStateEnum.BLOCKED.getCode());
        verify(securityEventMapper).insert(any(PaymentCheckoutSecurityEventDO.class));
    }

    @Test
    void shouldFailTimedOutThreeDsReturnWithoutCallingChannelOrPaymentCore() {
        PaymentCheckoutThreeDsReturnCommandDTO commandDTO = new PaymentCheckoutThreeDsReturnCommandDTO();
        commandDTO.setCheckoutSessionId("2607271200000000000010");
        commandDTO.setCheckoutAttemptId("2607271200000000000038");
        commandDTO.setThreeDsReturnTokenHash("return-token-hash");
        commandDTO.setCardInfo(submitCommand().getCardInfo());

        PaymentCheckoutSessionDO authenticatingSession = sessionWithStatus(PaymentCheckoutSessionStatusEnum.PROCESSING);
        PaymentCheckoutSessionDO retryableSession = sessionWithStatus(PaymentCheckoutSessionStatusEnum.FAILED);
        PaymentCheckoutAttemptDO challengeAttempt = attemptWithStatus(authenticatingSession,
                PaymentCheckoutAttemptStatusEnum.THREE_DS_REQUIRED,
                PaymentCheckoutProcessStageEnum.WAITING_3DS);
        challengeAttempt.setThreeDsStatus("CHALLENGE_REQUIRED");
        challengeAttempt.setAuthenticationStartTime(LocalDateTime.now().minusSeconds(601));
        PaymentCheckoutAttemptDO returnedAttempt = attemptWithStatus(authenticatingSession,
                PaymentCheckoutAttemptStatusEnum.THREE_DS_RETURNED,
                PaymentCheckoutProcessStageEnum.WAITING_CHANNEL);
        returnedAttempt.setThreeDsStatus("CHALLENGE_REQUIRED");
        returnedAttempt.setAuthenticationStartTime(challengeAttempt.getAuthenticationStartTime());
        returnedAttempt.setVersion(1);
        PaymentCheckoutAttemptDO authenticationFailedAttempt = attemptWithStatus(authenticatingSession,
                PaymentCheckoutAttemptStatusEnum.THREE_DS_FAILED,
                PaymentCheckoutProcessStageEnum.RESULT_RENDERED);
        authenticationFailedAttempt.setChannelRequestId(null);
        authenticationFailedAttempt.setVersion(2);
        PaymentCheckoutAttemptDO failedAttempt = attemptWithStatus(authenticatingSession,
                PaymentCheckoutAttemptStatusEnum.FAILED,
                PaymentCheckoutProcessStageEnum.RESULT_RENDERED);
        failedAttempt.setFailureReasonCode("THREE_DS_AUTHENTICATION_FAILED");
        failedAttempt.setVersion(3);

        when(attemptMapper.selectByCheckoutAttemptId(commandDTO.getCheckoutAttemptId()))
                .thenReturn(challengeAttempt, returnedAttempt, authenticationFailedAttempt, failedAttempt);
        when(sessionMapper.selectByCheckoutSessionId(authenticatingSession.getCheckoutSessionId()))
                .thenReturn(authenticatingSession, authenticatingSession, retryableSession);
        when(attemptMapper.markThreeDsReturnedCas(anyString(), anyString(), eq(0), any())).thenReturn(1);
        when(attemptMapper.markAuthenticationResultCas(anyString(), anyString(), anyString(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1);
        when(attemptMapper.markResultCas(anyString(), anyString(), anyString(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(1);
        when(sessionMapper.markFailedCas(anyString(), anyString(), anyString(), any(), any())).thenReturn(1);

        PaymentCheckoutPaymentResultDTO resultDTO = service.handleThreeDsReturn(commandDTO);

        assertThat(resultDTO.getPageState()).isEqualTo(PaymentCheckoutPageStateEnum.FAILED_RETRYABLE.getCode());
        assertThat(resultDTO.getFailure().getReasonCode()).isEqualTo(OpenApiResultCode.SYSTEM_ERROR.getCode());
        verifyNoInteractions(threeDsService);
        verify(paymentTransactionService).markThreeDsIndicator(anyString(), any(), anyString());
        ArgumentCaptor<PaymentCreateCommandDTO> failureCommandCaptor =
                ArgumentCaptor.forClass(PaymentCreateCommandDTO.class);
        verify(paymentTransactionService).failPreparedTransaction(
                failureCommandCaptor.capture(), eq("THREE_DS_AUTHENTICATION_FAILED"), anyString());
        assertThat(failureCommandCaptor.getValue().getTransactionId())
                .isEqualTo(authenticationFailedAttempt.getTransactionId());
        assertThat(failureCommandCaptor.getValue().getTransactionDateTime())
                .isEqualTo(authenticationFailedAttempt.getTransactionDateTime());
        verify(attemptMapper).markAuthenticationResultCas(anyString(), eq("THREE_DS_FAILED"), anyString(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void shouldNotMarkSuccessOnThreeDsReturn() {
        PaymentCheckoutThreeDsReturnCommandDTO commandDTO = new PaymentCheckoutThreeDsReturnCommandDTO();
        commandDTO.setCheckoutSessionId("2607271200000000000010");
        commandDTO.setCheckoutAttemptId("2607271200000000000038");
        commandDTO.setThreeDsReturnTokenHash("return-token-hash");
        PaymentCheckoutSessionDO sessionDO = sessionWithStatus(PaymentCheckoutSessionStatusEnum.PROCESSING);
        PaymentCheckoutSessionDO processingSessionDO = sessionWithStatus(PaymentCheckoutSessionStatusEnum.PROCESSING);
        PaymentCheckoutAttemptDO attemptDO = processingAttempt(sessionDO);
        attemptDO.setAttemptStatus(PaymentCheckoutAttemptStatusEnum.THREE_DS_REQUIRED.getCode());
        attemptDO.setThreeDsReturnTokenHash("return-token-hash");
        attemptDO.setThreeDsStatus("CHALLENGE_REQUIRED");
        attemptDO.setAttemptRequestId("ATTEMPT-001");
        attemptDO.setOperationId("OP-001");
        attemptDO.setChannelCode("MPGS");
        attemptDO.setChannelMidConfigId(1001L);
        PaymentCheckoutAttemptDO returnedAttempt = processingAttempt(sessionDO);
        returnedAttempt.setAttemptStatus(PaymentCheckoutAttemptStatusEnum.THREE_DS_RETURNED.getCode());
        returnedAttempt.setThreeDsStatus("CHALLENGE_REQUIRED");
        returnedAttempt.setAttemptRequestId("ATTEMPT-001");
        returnedAttempt.setOperationId("OP-001");
        returnedAttempt.setChannelCode("MPGS");
        returnedAttempt.setChannelMidConfigId(1001L);
        commandDTO.setCardInfo(submitCommand().getCardInfo());
        when(attemptMapper.selectByCheckoutAttemptId(commandDTO.getCheckoutAttemptId())).thenReturn(attemptDO, returnedAttempt);
        when(sessionMapper.selectByCheckoutSessionId(sessionDO.getCheckoutSessionId())).thenReturn(sessionDO, processingSessionDO);
        when(attemptMapper.markThreeDsReturnedCas(anyString(), anyString(), eq(0), any())).thenReturn(1);
        when(sessionMapper.markProcessingCas(anyString(), anyString(), eq(0), any())).thenReturn(1);
        when(attemptMapper.markAuthenticationResultCas(anyString(), anyString(), anyString(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1);
        PaymentCheckoutThreeDsResultDTO processingThreeDs = new PaymentCheckoutThreeDsResultDTO();
        processingThreeDs.setStatus("PROCESSING");
        processingThreeDs.setChannelCode("MPGS");
        processingThreeDs.setChannelMidConfigId(1001L);
        when(threeDsService.continueAuthentication(any(), any(), any(), anyString(), any())).thenReturn(processingThreeDs);

        PaymentCheckoutPaymentResultDTO resultDTO = service.handleThreeDsReturn(commandDTO);

        assertThat(resultDTO.getPageState()).isEqualTo(PaymentCheckoutPageStateEnum.PROCESSING.getCode());
        verify(sessionMapper, never()).markSucceededCas(anyString(), anyString(), anyString(), anyString(), anyString(), any(), any(), any());
        verify(paymentTransactionService).markThreeDsIndicator(anyString(), any(), anyString());
        verify(paymentTransactionService, never()).resumePreparedTransaction(any());
    }

    @Test
    void shouldAuthenticatePayerOnlyAfterThreeDsMethodReturn() {
        PaymentCheckoutThreeDsReturnCommandDTO commandDTO = new PaymentCheckoutThreeDsReturnCommandDTO();
        commandDTO.setCheckoutSessionId("2607271200000000000010");
        commandDTO.setCheckoutAttemptId("2607271200000000000038");
        commandDTO.setThreeDsReturnTokenHash("return-token-hash");
        commandDTO.setCardInfo(submitCommand().getCardInfo());
        commandDTO.setBillingCardHolderInfo(submitCommand().getBillingCardHolderInfo());

        PaymentCheckoutSessionDO authenticatingSession = sessionWithStatus(PaymentCheckoutSessionStatusEnum.PROCESSING);
        PaymentCheckoutAttemptDO methodAttempt = attemptWithStatus(authenticatingSession,
                PaymentCheckoutAttemptStatusEnum.THREE_DS_REQUIRED,
                PaymentCheckoutProcessStageEnum.WAITING_3DS);
        methodAttempt.setThreeDsStatus("METHOD_REQUIRED");
        methodAttempt.setAttemptRequestId("ATTEMPT-001");
        methodAttempt.setOperationId("OP-001");
        methodAttempt.setChannelCode("MPGS");
        methodAttempt.setChannelMidConfigId(1001L);
        PaymentCheckoutAttemptDO returnedAttempt = attemptWithStatus(authenticatingSession,
                PaymentCheckoutAttemptStatusEnum.THREE_DS_RETURNED,
                PaymentCheckoutProcessStageEnum.AUTHENTICATE_PAYER);
        returnedAttempt.setThreeDsStatus("METHOD_REQUIRED");
        returnedAttempt.setAttemptRequestId("ATTEMPT-001");
        returnedAttempt.setOperationId("OP-001");
        returnedAttempt.setChannelCode("MPGS");
        returnedAttempt.setChannelMidConfigId(1001L);
        PaymentCheckoutAttemptDO challengeAttempt = attemptWithStatus(authenticatingSession,
                PaymentCheckoutAttemptStatusEnum.THREE_DS_REQUIRED,
                PaymentCheckoutProcessStageEnum.WAITING_3DS);
        challengeAttempt.setThreeDsStatus("CHALLENGE_REQUIRED");

        when(attemptMapper.selectByCheckoutAttemptId(commandDTO.getCheckoutAttemptId()))
                .thenReturn(methodAttempt, returnedAttempt, challengeAttempt);
        when(sessionMapper.selectByCheckoutSessionId(authenticatingSession.getCheckoutSessionId()))
                .thenReturn(authenticatingSession, authenticatingSession);
        when(attemptMapper.markThreeDsReturnedCas(anyString(), eq("AUTHENTICATE_PAYER"), eq(0), any()))
                .thenReturn(1);
        when(attemptMapper.markAuthenticationResultCas(anyString(), anyString(), anyString(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1);
        when(attemptMapper.markThreeDsRequiredCas(anyString(), anyString(), anyString(), any(), any(), any(), any(), any()))
                .thenReturn(1);
        when(sessionMapper.markAuthenticatingCas(anyString(), anyString(), any(), any())).thenReturn(1);
        when(threeDsService.continueAuthentication(any(), any(), any(), anyString(), eq(ChannelThreeDsPhase.AUTHENTICATE)))
                .thenReturn(challengeThreeDsResult());

        PaymentCheckoutPaymentResultDTO resultDTO = service.handleThreeDsReturn(commandDTO);

        assertThat(resultDTO.getPageState()).isEqualTo(PaymentCheckoutPageStateEnum.THREE_DS_REQUIRED.getCode());
        assertThat(resultDTO.getThreeDsAction().getPhase()).isEqualTo(ChannelThreeDsPhase.AUTHENTICATE.name());
        verify(threeDsService).continueAuthentication(any(), any(), any(), anyString(), eq(ChannelThreeDsPhase.AUTHENTICATE));
        verify(paymentTransactionService, never()).resumePreparedTransaction(any());
    }

    @Test
    void shouldVerifyChallengeAndSubmitFundsOnlyAfterServerConfirmedPass() {
        PaymentCheckoutThreeDsReturnCommandDTO commandDTO = new PaymentCheckoutThreeDsReturnCommandDTO();
        commandDTO.setCheckoutSessionId("2607271200000000000010");
        commandDTO.setCheckoutAttemptId("2607271200000000000038");
        commandDTO.setThreeDsReturnTokenHash("return-token-hash");
        commandDTO.setCardInfo(submitCommand().getCardInfo());
        commandDTO.setBillingCardHolderInfo(submitCommand().getBillingCardHolderInfo());

        PaymentCheckoutSessionDO authenticatingSession = sessionWithStatus(PaymentCheckoutSessionStatusEnum.PROCESSING);
        PaymentCheckoutSessionDO payingSession = sessionWithStatus(PaymentCheckoutSessionStatusEnum.PROCESSING);
        PaymentCheckoutSessionDO succeededSession = sessionWithStatus(PaymentCheckoutSessionStatusEnum.SUCCESS);
        PaymentCheckoutAttemptDO challengeAttempt = attemptWithStatus(authenticatingSession,
                PaymentCheckoutAttemptStatusEnum.THREE_DS_REQUIRED,
                PaymentCheckoutProcessStageEnum.WAITING_3DS);
        challengeAttempt.setThreeDsStatus("CHALLENGE_REQUIRED");
        challengeAttempt.setAttemptRequestId("ATTEMPT-001");
        challengeAttempt.setOperationId("OP-001");
        challengeAttempt.setChannelCode("MPGS");
        challengeAttempt.setChannelMidConfigId(1001L);
        PaymentCheckoutAttemptDO returnedAttempt = attemptWithStatus(authenticatingSession,
                PaymentCheckoutAttemptStatusEnum.THREE_DS_RETURNED,
                PaymentCheckoutProcessStageEnum.WAITING_CHANNEL);
        returnedAttempt.setThreeDsStatus("CHALLENGE_REQUIRED");
        returnedAttempt.setAttemptRequestId("ATTEMPT-001");
        returnedAttempt.setOperationId("OP-001");
        returnedAttempt.setChannelCode("MPGS");
        returnedAttempt.setChannelMidConfigId(1001L);
        PaymentCheckoutAttemptDO passedAttempt = attemptWithStatus(authenticatingSession,
                PaymentCheckoutAttemptStatusEnum.THREE_DS_PASSED,
                PaymentCheckoutProcessStageEnum.SUBMIT_CHANNEL);
        PaymentCheckoutAttemptDO submittedAttempt = attemptWithStatus(authenticatingSession,
                PaymentCheckoutAttemptStatusEnum.CHANNEL_SUBMITTED,
                PaymentCheckoutProcessStageEnum.SUBMIT_CHANNEL);
        PaymentCheckoutAttemptDO succeededAttempt = attemptWithStatus(authenticatingSession,
                PaymentCheckoutAttemptStatusEnum.SUCCEEDED,
                PaymentCheckoutProcessStageEnum.RESULT_RENDERED);

        when(attemptMapper.selectByCheckoutAttemptId(commandDTO.getCheckoutAttemptId()))
                .thenReturn(challengeAttempt, returnedAttempt, passedAttempt, submittedAttempt, succeededAttempt);
        when(sessionMapper.selectByCheckoutSessionId(authenticatingSession.getCheckoutSessionId()))
                .thenReturn(authenticatingSession, payingSession, succeededSession);
        when(attemptMapper.markThreeDsReturnedCas(anyString(), anyString(), eq(0), any())).thenReturn(1);
        when(attemptMapper.markAuthenticationResultCas(anyString(), anyString(), anyString(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1);
        when(attemptMapper.markChannelSubmittedCas(anyString(), anyString(), anyString(), any(), any())).thenReturn(1);
        when(attemptMapper.markResultCas(anyString(), anyString(), anyString(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(1);
        when(sessionMapper.markSucceededCas(anyString(), anyString(), anyString(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(1);
        when(threeDsService.continueAuthentication(any(), any(), any(), anyString(), eq(ChannelThreeDsPhase.VERIFY)))
                .thenReturn(passedThreeDsResult());
        when(paymentTransactionService.resumePreparedTransaction(any())).thenReturn(successPaymentResult());
        ArgumentCaptor<PaymentCreateCommandDTO> createCommandCaptor = ArgumentCaptor.forClass(PaymentCreateCommandDTO.class);

        PaymentCheckoutPaymentResultDTO resultDTO = service.handleThreeDsReturn(commandDTO);

        assertThat(resultDTO.getPageState()).isEqualTo(PaymentCheckoutPageStateEnum.SUCCEEDED.getCode());
        verify(threeDsService).continueAuthentication(any(), any(), any(), anyString(), eq(ChannelThreeDsPhase.VERIFY));
        verify(paymentTransactionService).resumePreparedTransaction(createCommandCaptor.capture());
        assertThat(createCommandCaptor.getValue().getThreeDsRequired()).isTrue();
        assertThat(createCommandCaptor.getValue().getThreeDsInfo().getAuthenticationStatus()).isEqualTo("PASSED");
        assertThat(createCommandCaptor.getValue().getThreeDsInfo().getAuthenticationTransactionId())
                .isEqualTo("3DS2607271200000000000047");
        assertThat(createCommandCaptor.getValue().getChannelIdentity().getChannelCode()).isEqualTo("MPGS");
        assertThat(createCommandCaptor.getValue().getChannelIdentity().getChannelMidConfigId()).isEqualTo(1001L);
        assertThat(commandDTO.getCardInfo()).isNull();
    }

    @Test
    void shouldNotRepeatVerificationWhenThreeDsReturnWasAlreadyAccepted() {
        PaymentCheckoutThreeDsReturnCommandDTO commandDTO = new PaymentCheckoutThreeDsReturnCommandDTO();
        commandDTO.setCheckoutSessionId("2607271200000000000010");
        commandDTO.setCheckoutAttemptId("2607271200000000000038");
        commandDTO.setThreeDsReturnTokenHash("return-token-hash");
        commandDTO.setCardInfo(submitCommand().getCardInfo());
        commandDTO.setBillingCardHolderInfo(submitCommand().getBillingCardHolderInfo());

        PaymentCheckoutSessionDO authenticatingSession = sessionWithStatus(PaymentCheckoutSessionStatusEnum.PROCESSING);
        PaymentCheckoutAttemptDO returnedAttempt = attemptWithStatus(authenticatingSession,
                PaymentCheckoutAttemptStatusEnum.THREE_DS_RETURNED,
                PaymentCheckoutProcessStageEnum.WAITING_CHANNEL);
        returnedAttempt.setThreeDsStatus("CHALLENGE_REQUIRED");
        returnedAttempt.setAttemptRequestId("ATTEMPT-001");
        returnedAttempt.setOperationId("OP-001");
        returnedAttempt.setChannelCode("MPGS");
        returnedAttempt.setChannelMidConfigId(1001L);
        when(attemptMapper.selectByCheckoutAttemptId(commandDTO.getCheckoutAttemptId()))
                .thenReturn(returnedAttempt);
        when(sessionMapper.selectByCheckoutSessionId(authenticatingSession.getCheckoutSessionId()))
                .thenReturn(authenticatingSession);

        PaymentCheckoutPaymentResultDTO resultDTO = service.handleThreeDsReturn(commandDTO);

        assertThat(resultDTO.getPageState()).isEqualTo(PaymentCheckoutPageStateEnum.PROCESSING.getCode());
        verify(attemptMapper, never()).markThreeDsReturnedCas(anyString(), anyString(), any(), any());
        verifyNoInteractions(threeDsService);
        verify(paymentTransactionService, never()).resumePreparedTransaction(any());
    }

    @Test
    void shouldNotRepeatAuthenticatePayerWhenMethodReturnWasAlreadyAccepted() {
        PaymentCheckoutThreeDsReturnCommandDTO commandDTO = new PaymentCheckoutThreeDsReturnCommandDTO();
        commandDTO.setCheckoutSessionId("2607271200000000000010");
        commandDTO.setCheckoutAttemptId("2607271200000000000038");
        commandDTO.setThreeDsReturnTokenHash("return-token-hash");
        commandDTO.setCardInfo(submitCommand().getCardInfo());

        PaymentCheckoutSessionDO authenticatingSession = sessionWithStatus(PaymentCheckoutSessionStatusEnum.PROCESSING);
        PaymentCheckoutAttemptDO returnedAttempt = attemptWithStatus(authenticatingSession,
                PaymentCheckoutAttemptStatusEnum.THREE_DS_RETURNED,
                PaymentCheckoutProcessStageEnum.AUTHENTICATE_PAYER);
        returnedAttempt.setThreeDsStatus("METHOD_REQUIRED");
        returnedAttempt.setAttemptRequestId("ATTEMPT-001");
        returnedAttempt.setOperationId("OP-001");
        returnedAttempt.setChannelCode("MPGS");
        returnedAttempt.setChannelMidConfigId(1001L);
        when(attemptMapper.selectByCheckoutAttemptId(commandDTO.getCheckoutAttemptId())).thenReturn(returnedAttempt);
        when(sessionMapper.selectByCheckoutSessionId(authenticatingSession.getCheckoutSessionId()))
                .thenReturn(authenticatingSession);

        PaymentCheckoutPaymentResultDTO resultDTO = service.handleThreeDsReturn(commandDTO);

        assertThat(resultDTO.getPageState()).isEqualTo(PaymentCheckoutPageStateEnum.PROCESSING.getCode());
        verifyNoInteractions(threeDsService);
        verify(paymentTransactionService, never()).resumePreparedTransaction(any());
    }

    @Test
    void shouldResumePaymentWhenThreeDsPassWasAlreadyPersisted() {
        PaymentCheckoutThreeDsReturnCommandDTO commandDTO = new PaymentCheckoutThreeDsReturnCommandDTO();
        commandDTO.setCheckoutSessionId("2607271200000000000010");
        commandDTO.setCheckoutAttemptId("2607271200000000000038");
        commandDTO.setThreeDsReturnTokenHash("return-token-hash");
        commandDTO.setCardInfo(submitCommand().getCardInfo());
        commandDTO.setBillingCardHolderInfo(submitCommand().getBillingCardHolderInfo());

        PaymentCheckoutSessionDO authenticatingSession = sessionWithStatus(PaymentCheckoutSessionStatusEnum.PROCESSING);
        PaymentCheckoutSessionDO payingSession = sessionWithStatus(PaymentCheckoutSessionStatusEnum.PROCESSING);
        PaymentCheckoutSessionDO succeededSession = sessionWithStatus(PaymentCheckoutSessionStatusEnum.SUCCESS);
        PaymentCheckoutAttemptDO passedAttempt = attemptWithStatus(authenticatingSession,
                PaymentCheckoutAttemptStatusEnum.THREE_DS_PASSED,
                PaymentCheckoutProcessStageEnum.SUBMIT_CHANNEL);
        passedAttempt.setThreeDsStatus("AUTHENTICATION_SUCCESSFUL");
        passedAttempt.setThreeDsTransactionId("3DS2607271200000000000047");
        passedAttempt.setThreeDsVersion("3DS2");
        passedAttempt.setDsTransactionId("ds-tx-001");
        passedAttempt.setEci("05");
        passedAttempt.setAttemptRequestId("ATTEMPT-001");
        passedAttempt.setOperationId("OP-001");
        passedAttempt.setChannelCode("MPGS");
        passedAttempt.setChannelMidConfigId(1001L);
        passedAttempt.setChannelOrderNo("2607271200000000000047");
        passedAttempt.setChannelTransactionId("3DS2607271200000000000047");
        PaymentCheckoutAttemptDO submittedAttempt = attemptWithStatus(authenticatingSession,
                PaymentCheckoutAttemptStatusEnum.CHANNEL_SUBMITTED,
                PaymentCheckoutProcessStageEnum.SUBMIT_CHANNEL);
        PaymentCheckoutAttemptDO succeededAttempt = attemptWithStatus(authenticatingSession,
                PaymentCheckoutAttemptStatusEnum.SUCCEEDED,
                PaymentCheckoutProcessStageEnum.RESULT_RENDERED);

        when(attemptMapper.selectByCheckoutAttemptId(commandDTO.getCheckoutAttemptId()))
                .thenReturn(passedAttempt, submittedAttempt, succeededAttempt);
        when(sessionMapper.selectByCheckoutSessionId(authenticatingSession.getCheckoutSessionId()))
                .thenReturn(authenticatingSession, payingSession, succeededSession);
        when(attemptMapper.markChannelSubmittedCas(anyString(), anyString(), anyString(), any(), any())).thenReturn(1);
        when(attemptMapper.markResultCas(anyString(), anyString(), anyString(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(1);
        when(sessionMapper.markSucceededCas(anyString(), anyString(), anyString(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(1);
        when(paymentTransactionService.resumePreparedTransaction(any())).thenReturn(successPaymentResult());
        ArgumentCaptor<PaymentCreateCommandDTO> createCommandCaptor = ArgumentCaptor.forClass(PaymentCreateCommandDTO.class);

        PaymentCheckoutPaymentResultDTO resultDTO = service.handleThreeDsReturn(commandDTO);

        assertThat(resultDTO.getPageState()).isEqualTo(PaymentCheckoutPageStateEnum.SUCCEEDED.getCode());
        verifyNoInteractions(threeDsService);
        verify(paymentTransactionService).resumePreparedTransaction(createCommandCaptor.capture());
        assertThat(createCommandCaptor.getValue().getThreeDsInfo().getAuthenticationStatus()).isEqualTo("PASSED");
        assertThat(createCommandCaptor.getValue().getThreeDsInfo().getAuthenticationTransactionId())
                .isEqualTo("3DS2607271200000000000047");
        assertThat(createCommandCaptor.getValue().getChannelIdentity().getChannelMidConfigId()).isEqualTo(1001L);
    }

    @Test
    void shouldResumeIdempotentCorePaymentWhenChannelSubmissionWasAlreadyMarked() {
        PaymentCheckoutThreeDsReturnCommandDTO commandDTO = new PaymentCheckoutThreeDsReturnCommandDTO();
        commandDTO.setCheckoutSessionId("2607271200000000000010");
        commandDTO.setCheckoutAttemptId("2607271200000000000038");
        commandDTO.setThreeDsReturnTokenHash("return-token-hash");
        commandDTO.setCardInfo(submitCommand().getCardInfo());
        commandDTO.setBillingCardHolderInfo(submitCommand().getBillingCardHolderInfo());

        PaymentCheckoutSessionDO payingSession = sessionWithStatus(PaymentCheckoutSessionStatusEnum.PROCESSING);
        PaymentCheckoutSessionDO succeededSession = sessionWithStatus(PaymentCheckoutSessionStatusEnum.SUCCESS);
        PaymentCheckoutAttemptDO submittedAttempt = attemptWithStatus(payingSession,
                PaymentCheckoutAttemptStatusEnum.CHANNEL_SUBMITTED,
                PaymentCheckoutProcessStageEnum.SUBMIT_CHANNEL);
        submittedAttempt.setThreeDsStatus("AUTHENTICATION_SUCCESSFUL");
        submittedAttempt.setThreeDsTransactionId("3DS2607271200000000000047");
        submittedAttempt.setThreeDsVersion("3DS2");
        submittedAttempt.setDsTransactionId("ds-tx-001");
        submittedAttempt.setEci("05");
        submittedAttempt.setAttemptRequestId("ATTEMPT-001");
        submittedAttempt.setOperationId("OP-001");
        submittedAttempt.setChannelCode("MPGS");
        submittedAttempt.setChannelMidConfigId(1001L);
        submittedAttempt.setChannelOrderNo("2607271200000000000047");
        submittedAttempt.setChannelTransactionId("3DS2607271200000000000047");
        PaymentCheckoutAttemptDO succeededAttempt = attemptWithStatus(payingSession,
                PaymentCheckoutAttemptStatusEnum.SUCCEEDED,
                PaymentCheckoutProcessStageEnum.RESULT_RENDERED);

        when(attemptMapper.selectByCheckoutAttemptId(commandDTO.getCheckoutAttemptId()))
                .thenReturn(submittedAttempt, succeededAttempt);
        when(sessionMapper.selectByCheckoutSessionId(payingSession.getCheckoutSessionId()))
                .thenReturn(payingSession, payingSession, succeededSession);
        when(attemptMapper.markResultCas(anyString(), anyString(), anyString(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(1);
        when(sessionMapper.markSucceededCas(anyString(), anyString(), anyString(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(1);
        when(paymentTransactionService.resumePreparedTransaction(any())).thenReturn(successPaymentResult());

        PaymentCheckoutPaymentResultDTO resultDTO = service.handleThreeDsReturn(commandDTO);

        assertThat(resultDTO.getPageState()).isEqualTo(PaymentCheckoutPageStateEnum.SUCCEEDED.getCode());
        verifyNoInteractions(threeDsService);
        verify(attemptMapper, never()).markChannelSubmittedCas(anyString(), anyString(), anyString(), any(), any());
        verify(paymentTransactionService).resumePreparedTransaction(any());
    }

    @Test
    void shouldReturnExistingAttemptWhenSubmitRequestIsRepeated() {
        PaymentCheckoutSessionDO sessionDO = payableSession();
        PaymentCheckoutTokenDO tokenDO = activeToken(sessionDO);
        PaymentCheckoutAttemptDO attemptDO = processingAttempt(sessionDO);
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(tokenDO);
        when(sessionMapper.selectByCheckoutSessionId(sessionDO.getCheckoutSessionId())).thenReturn(sessionDO);
        when(attemptMapper.selectByAttemptRequest(sessionDO.getCheckoutSessionId(), "ATTEMPT-001")).thenReturn(attemptDO);

        PaymentCheckoutCardEnvelopeService envelopeService = mock(PaymentCheckoutCardEnvelopeService.class);
        ReflectionTestUtils.setField(service, "cardEnvelopeService", envelopeService);
        PaymentCheckoutPaymentSubmitCommandDTO commandDTO = submitCommand();
        commandDTO.setCardInfo(null);
        commandDTO.setCardDataEnvelope(new PaymentCheckoutPaymentSubmitCommandDTO.CardDataEnvelopeDTO());

        PaymentCheckoutPaymentResultDTO resultDTO = service.submitPayment(commandDTO);

        assertThat(resultDTO.getCheckoutAttemptId()).isEqualTo(attemptDO.getCheckoutAttemptId());
        verify(attemptMapper, never()).insert(any(PaymentCheckoutAttemptDO.class));
        verify(sessionMapper, never()).markSubmittedCas(anyString(), anyString(), anyString(), anyString(), any(), any(), any(), any(), any());
        verifyNoInteractions(envelopeService);
    }

    @Test
    void paymentLinkDisableGuardRunsBeforeCardDecryptionAndCorePreparation() {
        PaymentCheckoutSessionDO session = payableSession();
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(session));
        when(sessionMapper.selectByCheckoutSessionId(session.getCheckoutSessionId())).thenReturn(session);
        var guard = mock(com.scott.payment.payment.service.link.PaymentLinkCheckoutGuard.class);
        ReflectionTestUtils.setField(service, "paymentLinkGuard", guard);
        org.mockito.Mockito.doThrow(new ServiceException(ApiResultEnum.ORIGINAL_TRANSACTION_REJECTED))
                .when(guard).requireNewSubmissionAllowed(eq(session.getCheckoutSessionId()), any());
        assertThatThrownBy(() -> service.submitPayment(submitCommand())).isInstanceOf(ServiceException.class);
        verify(attemptMapper, never()).insert(any(PaymentCheckoutAttemptDO.class));
        verify(paymentTransactionService, never()).preparePayment(any());
        verify(paymentTransactionService, never()).submitPreparedTransaction(any());
    }

    @Test
    void repeatedLinkedAttemptStillReturnsItsResultWhenLinkHasBeenDisabled() {
        PaymentCheckoutSessionDO session = payableSession();
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(session));
        when(sessionMapper.selectByCheckoutSessionId(session.getCheckoutSessionId())).thenReturn(session);
        when(attemptMapper.selectByAttemptRequest(session.getCheckoutSessionId(), "ATTEMPT-001"))
                .thenReturn(processingAttempt(session));
        var guard = mock(com.scott.payment.payment.service.link.PaymentLinkCheckoutGuard.class);
        ReflectionTestUtils.setField(service, "paymentLinkGuard", guard);
        service.submitPayment(submitCommand());
        verify(guard, never()).requireNewSubmissionAllowed(anyString(), any());
        verify(attemptMapper, never()).insert(any(PaymentCheckoutAttemptDO.class));
    }

    @Test
    void paymentLinkCannotResetAnExpiredDeadlineToAnother24Hours() {
        var command = createCommand();
        command.setRequestSource("PAY_BY_LINK");
        command.setExpireTime(LocalDateTime.now().minusSeconds(1));
        assertThatThrownBy(() -> service.createSession(command)).isInstanceOf(ServiceException.class);
        verify(sessionMapper, never()).insert(any(PaymentCheckoutSessionDO.class));
        verify(tokenMapper, never()).insert(any(PaymentCheckoutTokenDO.class));
    }

    @Test
    void linkedCheckoutKeepsTheActualBrandLogoWhileHidingCardNumberAndAuthorizationCode() {
        var session = payableSession();
        session.setCheckoutStatus("SUCCESS");
        var attempt = processingAttempt(session);
        attempt.setAttemptStatus("SUCCEEDED"); attempt.setChannelStatus("SUCCESS");
        attempt.setPaymentMethod("BANK_CARD");
        attempt.setPaymentBrand("MASTERCARD"); attempt.setCardNumberMasked("512345******0008");
        attempt.setChannelResponseCode("AUTH-QA");
        session.setLastAttemptId(attempt.getCheckoutAttemptId());
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(session));
        when(sessionMapper.selectByCheckoutSessionId(session.getCheckoutSessionId())).thenReturn(session);
        when(attemptMapper.selectByCheckoutAttemptId(attempt.getCheckoutAttemptId())).thenReturn(attempt);
        when(sessionMapper.selectPersistedTransactionId(session.getMerchantId(),
                session.getMerchantOrderNo(), attempt.getTransactionId())).thenReturn(attempt.getTransactionId());
        var guard = mock(com.scott.payment.payment.service.link.PaymentLinkCheckoutGuard.class);
        when(guard.isLinkedSession(session.getCheckoutSessionId())).thenReturn(true);
        ReflectionTestUtils.setField(service, "paymentLinkGuard", guard);
        var query = new PaymentCheckoutSessionQueryCommandDTO(); query.setTokenHash("token-hash");
        var linked = service.querySession(query).getPaymentResult().getResult();
        assertThat(linked.getCardNumberMasked()).isNull();
        assertThat(linked.getPaymentMethod()).isEqualTo("BANK_CARD");
        assertThat(linked.getCardBrand()).isEqualTo("MASTERCARD");
        assertThat(linked.getTransactionId()).isEqualTo(attempt.getTransactionId());
        assertThat(linked.getAuthCode()).isNull(); assertThat(linked.getAmount()).isEqualByComparingTo(session.getLabelAmount());
        var statusQuery = new PaymentCheckoutPaymentStatusCommandDTO();
        statusQuery.setTokenHash("token-hash");
        statusQuery.setCheckoutSessionId(session.getCheckoutSessionId());
        statusQuery.setCheckoutAttemptId(attempt.getCheckoutAttemptId());
        var polled = service.queryPaymentStatus(statusQuery).getResult();
        assertThat(polled.getCardBrand()).isEqualTo("MASTERCARD");
        assertThat(polled.getCardNumberMasked()).isNull();
        assertThat(polled.getAuthCode()).isNull();
        when(guard.isLinkedSession(session.getCheckoutSessionId())).thenReturn(false);
        var ordinary = service.querySession(query).getPaymentResult().getResult();
        assertThat(ordinary.getCardNumberMasked()).isEqualTo("512345******0008");
        assertThat(ordinary.getCardBrand()).isEqualTo("MASTERCARD"); assertThat(ordinary.getAuthCode()).isEqualTo("AUTH-QA");
    }

    @Test
    void linkedResultDoesNotPresentAnAllocatedButRolledBackIdentifierAsASystemOrder() {
        var session = sessionWithStatus(PaymentCheckoutSessionStatusEnum.FAILED);
        var attempt = processingAttempt(session);
        attempt.setAttemptStatus("FAILED");
        attempt.setTransactionId("reserved-before-rollback");
        attempt.setTransactionDateTime(LocalDateTime.now().minusMinutes(1));
        session.setLastAttemptId(attempt.getCheckoutAttemptId());
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(session));
        when(sessionMapper.selectByCheckoutSessionId(session.getCheckoutSessionId())).thenReturn(session);
        when(attemptMapper.selectByCheckoutAttemptId(attempt.getCheckoutAttemptId())).thenReturn(attempt);
        var guard = mock(com.scott.payment.payment.service.link.PaymentLinkCheckoutGuard.class);
        when(guard.isLinkedSession(session.getCheckoutSessionId())).thenReturn(true);
        ReflectionTestUtils.setField(service, "paymentLinkGuard", guard);
        var query = new PaymentCheckoutSessionQueryCommandDTO();
        query.setTokenHash("token-hash");
        var response = service.querySession(query).getPaymentResult();
        assertThat(response.getCheckoutAttemptId()).isEqualTo(attempt.getCheckoutAttemptId());
        assertThat(response.getResult().getTransactionId()).isNull();
        assertThat(response.getResult().getTransactionDateTime()).isNull();
    }

    private PaymentCheckoutSessionCreateCommandDTO createCommand() {
        PaymentCheckoutSessionCreateCommandDTO commandDTO = new PaymentCheckoutSessionCreateCommandDTO();
        commandDTO.setMerchantId("200001");
        commandDTO.setMerchantOrderNo("M202607270001");
        commandDTO.setMerchantRequestId("REQ-001");
        commandDTO.setRequestFingerprint("fp-001");
        commandDTO.setAmount(new BigDecimal("49.97"));
        commandDTO.setCurrency("USD");
        commandDTO.setCurrencyExponent(2);
        commandDTO.setCheckoutDomain("https://pay.example.com");
        commandDTO.setMerchantDisplayName("Scott Demo Store");
        commandDTO.setOrderSubject("Demo Order");
        commandDTO.setRetryAllowed(1);
        commandDTO.setAllowedPaymentMethods(List.of());
        return commandDTO;
    }

    @Test
    void shouldFreezeCheckoutAttemptInItsOriginalQuarterAtMillisecondPrecision() {
        LocalDateTime lastNanosecond = LocalDateTime.of(2026, 9, 30, 23, 59, 59, 999_999_999);
        PaymentCheckoutAttemptDO attempt =
                ReflectionTestUtils.invokeMethod(service, "buildAttempt", payableSession(), submitCommand(), lastNanosecond);

        assertThat(attempt).isNotNull();
        assertThat(attempt.getTransactionDateTime())
                .isEqualTo(LocalDateTime.of(2026, 9, 30, 23, 59, 59, 999_000_000));
    }

    private PaymentCheckoutPaymentSubmitCommandDTO submitCommand() {
        PaymentCheckoutPaymentSubmitCommandDTO commandDTO = new PaymentCheckoutPaymentSubmitCommandDTO();
        commandDTO.setTokenHash("token-hash");
        commandDTO.setCheckoutSessionId("2607271200000000000010");
        commandDTO.setAttemptRequestId("ATTEMPT-001");
        commandDTO.setPaymentMethod("BANK_CARD");
        commandDTO.setRequestFingerprint("submit-fp");
        commandDTO.setPayerIp("198.51.100.11");
        commandDTO.setBrowserInfoJson("{\"securityCode\":\"123\",\"cardNo\":\"5123456789010008\"}");
        PaymentCheckoutPaymentSubmitCommandDTO.CardInfoDTO cardInfoDTO = new PaymentCheckoutPaymentSubmitCommandDTO.CardInfoDTO();
        cardInfoDTO.setCardNo("5123456789010008");
        cardInfoDTO.setSecurityCode("123");
        cardInfoDTO.setExpirationMonth("12");
        cardInfoDTO.setExpirationYear("2030");
        cardInfoDTO.setCardholderName("SCOTT BUYER");
        commandDTO.setCardInfo(cardInfoDTO);
        PaymentCheckoutPaymentSubmitCommandDTO.BillingCardHolderInfoDTO billingDTO =
                new PaymentCheckoutPaymentSubmitCommandDTO.BillingCardHolderInfoDTO();
        billingDTO.setFirstName("Scott");
        billingDTO.setLastName("Buyer");
        billingDTO.setEmail("buyer@example.com");
        billingDTO.setCountry("USA");
        commandDTO.setBillingCardHolderInfo(billingDTO);
        return commandDTO;
    }

    private void attachMerchantCheckoutSnapshots(PaymentCheckoutSessionDO sessionDO) {
        sessionDO.setPayerInfoJson("""
                {"payerId":"CUSTOMER-001","email":"merchant-payer@example.com","country":"USA",
                 "ipAddress":"203.0.113.10","sessionId":"SESSION-001","userAgent":"Merchant Browser"}
                """);
        sessionDO.setSubMerchantInfoJson("""
                {"subId":"SUB-1001","subCompanyName":"Travel Merchant"}
                """);
        sessionDO.setShippingInfoJson("""
                {"firstName":"John","lastName":"Smith","street":"200 Shipping Street","country":"USA"}
                """);
        sessionDO.setOrderItemsJson("""
                [{"name":"Travel Booking","quantity":1,"amount":49.97,"currency":"USD"}]
                """);
    }

    private PaymentCheckoutPaymentStatusCommandDTO paymentStatusCommand(PaymentCheckoutSessionDO sessionDO,
                                                                        PaymentCheckoutAttemptDO attemptDO) {
        PaymentCheckoutPaymentStatusCommandDTO commandDTO = new PaymentCheckoutPaymentStatusCommandDTO();
        commandDTO.setTokenHash("token-hash");
        commandDTO.setCheckoutSessionId(sessionDO.getCheckoutSessionId());
        commandDTO.setCheckoutAttemptId(attemptDO.getCheckoutAttemptId());
        return commandDTO;
    }

    private PaymentCheckoutSessionDO payableSession() {
        PaymentCheckoutSessionDO sessionDO = new PaymentCheckoutSessionDO();
        sessionDO.setCheckoutSessionId("2607271200000000000010");
        sessionDO.setMerchantId("200001");
        sessionDO.setMerchantOrderNo("M202607270001");
        sessionDO.setMerchantRequestId("REQ-001");
        sessionDO.setRequestFingerprint("fp-001");
        sessionDO.setCheckoutStatus(PaymentCheckoutSessionStatusEnum.PENDING.getCode());
        sessionDO.setProcessStage("WAITING_PAYER");
        sessionDO.setLabelAmount(new BigDecimal("49.97"));
        sessionDO.setLabelCurrency("USD");
        sessionDO.setCurrencyExponent(2);
        sessionDO.setOrderSubject("Demo Order");
        sessionDO.setMerchantDisplayName("Scott Demo Store");
        sessionDO.setAllowedPaymentMethodsJson("""
                [{"paymentMethod":"BANK_CARD","channelCode":"MPGS","brands":["VISA","MASTERCARD"],"threeDsMode":"AUTO"}]
                """);
        sessionDO.setRetryAllowed(1);
        sessionDO.setMaxAttemptCount(3);
        sessionDO.setAttemptCount(0);
        sessionDO.setCheckoutDomain("https://pay.example.com");
        sessionDO.setExpireTime(LocalDateTime.now().plusMinutes(30));
        sessionDO.setVersion(0);
        sessionDO.setDeleted(0);
        return sessionDO;
    }

    private PaymentCheckoutSessionDO sessionWithStatus(PaymentCheckoutSessionStatusEnum statusEnum) {
        PaymentCheckoutSessionDO sessionDO = payableSession();
        sessionDO.setCheckoutStatus(statusEnum.getCode());
        sessionDO.setProcessStage(statusEnum == PaymentCheckoutSessionStatusEnum.PENDING
                ? PaymentCheckoutProcessStageEnum.WAITING_PAYER.getCode()
                : statusEnum == PaymentCheckoutSessionStatusEnum.PROCESSING
                ? PaymentCheckoutProcessStageEnum.WAITING_CHANNEL.getCode()
                : PaymentCheckoutProcessStageEnum.RESULT_RENDERED.getCode());
        sessionDO.setAttemptCount(1);
        sessionDO.setLastAttemptId("2607271200000000000038");
        sessionDO.setLatestTransactionId("2607271200000000000047");
        if (statusEnum == PaymentCheckoutSessionStatusEnum.FAILED
                || statusEnum == PaymentCheckoutSessionStatusEnum.SUCCESS) {
            sessionDO.setLastSubmitTime(LocalDateTime.now().minusMinutes(1));
        }
        return sessionDO;
    }

    private PaymentCheckoutTokenDO activeToken(PaymentCheckoutSessionDO sessionDO) {
        PaymentCheckoutTokenDO tokenDO = new PaymentCheckoutTokenDO();
        tokenDO.setCheckoutTokenId("2607271200000000000029");
        tokenDO.setCheckoutSessionId(sessionDO.getCheckoutSessionId());
        tokenDO.setMerchantId(sessionDO.getMerchantId());
        tokenDO.setTokenHash("token-hash");
        tokenDO.setTokenStatus("ACTIVE");
        tokenDO.setExpireTime(LocalDateTime.now().plusMinutes(30));
        tokenDO.setVersion(0);
        tokenDO.setDeleted(0);
        return tokenDO;
    }

    private PaymentCheckoutAttemptDO processingAttempt(PaymentCheckoutSessionDO sessionDO) {
        PaymentCheckoutAttemptDO attemptDO = new PaymentCheckoutAttemptDO();
        attemptDO.setCheckoutAttemptId("2607271200000000000038");
        attemptDO.setCheckoutSessionId(sessionDO.getCheckoutSessionId());
        attemptDO.setMerchantId(sessionDO.getMerchantId());
        attemptDO.setMerchantOrderNo(sessionDO.getMerchantOrderNo());
        attemptDO.setPaymentMethod("BANK_CARD");
        attemptDO.setPaymentBrand("MASTERCARD");
        attemptDO.setAttemptStatus("PROCESSING");
        attemptDO.setLabelAmount(sessionDO.getLabelAmount());
        attemptDO.setLabelCurrency(sessionDO.getLabelCurrency());
        attemptDO.setTransactionId("2607271200000000000047");
        attemptDO.setTransactionDateTime(LocalDateTime.now());
        attemptDO.setVersion(0);
        return attemptDO;
    }

    private PaymentCheckoutAttemptDO attemptWithStatus(PaymentCheckoutSessionDO sessionDO,
                                                       PaymentCheckoutAttemptStatusEnum statusEnum,
                                                       PaymentCheckoutProcessStageEnum stageEnum) {
        PaymentCheckoutAttemptDO attemptDO = processingAttempt(sessionDO);
        attemptDO.setAttemptStatus(statusEnum.getCode());
        attemptDO.setProcessStage(stageEnum.getCode());
        attemptDO.setThreeDsReturnTokenHash("return-token-hash");
        attemptDO.setChannelResponseCode("AUTH123");
        return attemptDO;
    }

    private PaymentCheckoutAttemptDO newRetryAttempt(PaymentCheckoutSessionDO sessionDO,
                                                     PaymentCheckoutAttemptStatusEnum statusEnum,
                                                     PaymentCheckoutProcessStageEnum stageEnum,
                                                     String attemptRequestId) {
        PaymentCheckoutAttemptDO attemptDO = attemptWithStatus(sessionDO, statusEnum, stageEnum);
        attemptDO.setCheckoutAttemptId("2607271200000000001");
        attemptDO.setAttemptRequestId(attemptRequestId);
        attemptDO.setAttemptNo(2);
        attemptDO.setOperationId("OP2607271200000000002");
        attemptDO.setTransactionId("2607271200000000003");
        return attemptDO;
    }

    /**
     * 已打开的链接会话被停用后不再签发 nonce；在途查询保持原状态并继续收敛。
     */
    @Test
    void linkedSessionReadBlocksNewCardInputButPreservesInFlightStatus() {
        var session = payableSession();
        when(tokenMapper.selectByTokenHash("token-hash")).thenReturn(activeToken(session));
        when(sessionMapper.selectByCheckoutSessionId(session.getCheckoutSessionId())).thenReturn(session);
        var guard = mock(com.scott.payment.payment.service.link.PaymentLinkCheckoutGuard.class);
        ReflectionTestUtils.setField(service, "paymentLinkGuard", guard);
        var query = new PaymentCheckoutSessionQueryCommandDTO(); query.setTokenHash("token-hash");
        var blocked = service.querySession(query);
        assertThat(blocked.getPageState()).isEqualTo("BLOCKED");
        assertThat(blocked.getCheckout().getRetryAllowed()).isFalse(); assertThat(blocked.getCardEncryption()).isNull();
        session.setCheckoutStatus("PROCESSING");
        assertThat(service.querySession(query).getPageState()).isEqualTo("PROCESSING");
        verify(guard).allowsNewSubmissionRead(eq(session.getCheckoutSessionId()), any());
    }

    private PaymentCheckoutThreeDsResultDTO passedThreeDsResult() {
        PaymentCheckoutThreeDsResultDTO resultDTO = new PaymentCheckoutThreeDsResultDTO();
        resultDTO.setStatus("PASSED");
        resultDTO.setAuthenticationTransactionId("3DS2607271200000000000047");
        resultDTO.setChannelOrderNo("2607271200000000000047");
        resultDTO.setChannelTransactionId("3DS2607271200000000000047");
        resultDTO.setThreeDsStatus("AUTHENTICATION_SUCCESSFUL");
        resultDTO.setThreeDsVersion("3DS2");
        resultDTO.setDsTransactionId("ds-tx-001");
        resultDTO.setEci("05");
        resultDTO.setCavv("masked-token");
        resultDTO.setChannelCode("MPGS");
        resultDTO.setChannelId(101L);
        resultDTO.setChannelMidConfigId(1001L);
        return resultDTO;
    }

    private PaymentCheckoutThreeDsResultDTO notRequiredThreeDsResult() {
        PaymentCheckoutThreeDsResultDTO resultDTO = new PaymentCheckoutThreeDsResultDTO();
        resultDTO.setStatus("NOT_REQUIRED");
        resultDTO.setChannelCode("MPGS");
        resultDTO.setChannelId(101L);
        resultDTO.setChannelMidConfigId(1001L);
        resultDTO.setThreeDsPolicyAction("NONE");
        return resultDTO;
    }

    private PaymentCheckoutThreeDsResultDTO challengeThreeDsResult() {
        PaymentCheckoutThreeDsResultDTO resultDTO = passedThreeDsResult();
        resultDTO.setPhase(ChannelThreeDsPhase.AUTHENTICATE.name());
        resultDTO.setStatus("CHALLENGE_REQUIRED");
        resultDTO.setRedirectHtml("<html><body><form action=\"https://acs.example.test/challenge\"></form></body></html>");
        return resultDTO;
    }

    /**
     * 构造已经提交本地事务、尚未请求 PSP 的核心交易准备结果。
     */
    private PaymentInitialPreparationResultDTO preparedCoreTransaction(PaymentCreateCommandDTO commandDTO) {
        commandDTO.setTransactionAmount(commandDTO.getAmount());
        commandDTO.setTransactionCurrency(commandDTO.getCurrency());
        PaymentCreateResultDTO resultDTO = processingPaymentResult();
        resultDTO.setProcessStage("CHANNEL_REQUESTING");
        resultDTO.setTransactionDateTime(commandDTO.getTransactionDateTime());
        PaymentRouteResultDTO routeResultDTO = PaymentRouteResultDTO.routed("MPGS");
        routeResultDTO.setChannelId(101L);
        routeResultDTO.setMidConfigId(1001L);
        routeResultDTO.setRequestedCurrency(commandDTO.getCurrency());
        routeResultDTO.setRoutedCurrency(commandDTO.getCurrency());
        routeResultDTO.setThreeDsSupported(true);
        PaymentPreparedChannelRequestDTO preparedRequestDTO = new PaymentPreparedChannelRequestDTO();
        preparedRequestDTO.setRequestId("CR-" + resultDTO.getTransactionId());
        preparedRequestDTO.setChannelOrderNo(resultDTO.getTransactionId());
        preparedRequestDTO.setChannelTransactionId("FUNDS-TX-001");
        PaymentInitialPreparationResultDTO preparation = new PaymentInitialPreparationResultDTO();
        preparation.setCallChannel(true);
        preparation.setCommandDTO(commandDTO);
        preparation.setRouteResultDTO(routeResultDTO);
        preparation.setPreparedChannelRequestDTO(preparedRequestDTO);
        preparation.setResultDTO(resultDTO);
        preparation.setIdempotencyKey("CHECKOUT:" + commandDTO.getMerchantOrderId());
        preparation.setCurrencyExponent(2);
        return preparation;
    }

    private PaymentCreateResultDTO successPaymentResult() {
        PaymentCreateResultDTO resultDTO = new PaymentCreateResultDTO();
        resultDTO.setStatus(PaymentTransactionStatusEnum.SUCCESS.getCode());
        resultDTO.setMerchantResponseCode("T200");
        resultDTO.setMerchantResponseMessage("Approved");
        resultDTO.setTransactionId("2607271200000000000047");
        resultDTO.setOperationId("OP2607271200000000000048");
        return resultDTO;
    }

    private PaymentCreateResultDTO processingPaymentResult() {
        PaymentCreateResultDTO resultDTO = new PaymentCreateResultDTO();
        resultDTO.setStatus(PaymentTransactionStatusEnum.PROCESSING.getCode());
        resultDTO.setMerchantResponseCode("T200");
        resultDTO.setMerchantResponseMessage("Processing");
        resultDTO.setTransactionId("2607271200000000000047");
        resultDTO.setOperationId("OP2607271200000000000048");
        return resultDTO;
    }

    private static class SequenceGlobalIdGenerator implements GlobalIdGenerator {

        /**
         * 仅用于测试的单调递增序列，不具备分布式唯一性。
         */
        private final AtomicLong sequence = new AtomicLong(2607271200000000000L);

        /**
         * 返回下一个确定性测试编号。
         */
        @Override
        public String nextId() {
            return Long.toString(sequence.incrementAndGet());
        }
    }

    private static class TrackingTransactionOperations implements TransactionOperations {

        /**
         * 当前线程是否正在执行 checkout 本地事务回调。
         */
        private boolean active;

        @Override
        public <T> T execute(TransactionCallback<T> action) {
            active = true;
            try {
                return action.doInTransaction(null);
            } finally {
                active = false;
            }
        }

        /**
         * 返回测试事务回调是否仍在执行。
         */
        private boolean isActive() {
            return active;
        }
    }
}
