package com.scott.payment.admin.application.transaction;

import com.scott.payment.admin.client.payment.PaymentInternalClient;
import com.scott.payment.admin.client.payment.dto.PaymentTransactionActionClientRequestDTO;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.ChannelCallbackQuery;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.TransactionActionRequest;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.TransactionActionResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.ChannelMatchRequeryRequest;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.ChannelMatchRequeryResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.TransactionDetailResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.TransactionOperationResponse;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.TransactionPageQuery;
import com.scott.payment.admin.dto.transaction.AdminTransactionDTOs.MerchantNotificationQuery;
import com.scott.payment.admin.service.AdminTransactionQueryService;
import com.scott.payment.admin.service.AdminMerchantDataScope;
import com.scott.payment.admin.service.AdminMerchantDataScopeResolver;
import com.scott.payment.component.core.auth.InternalAuthAccount;
import com.scott.payment.component.core.auth.InternalAuthContextHolder;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ApiException;
import com.scott.payment.component.excel.service.ExcelExportService;
import com.scott.payment.component.excel.model.ExcelPagedExportRequest;
import com.scott.payment.component.excel.support.ExcelI18nMessageResolver;
import com.scott.payment.component.excel.support.ExcelLocaleResolver;
import com.scott.payment.component.db.sharding.TransactionShardingProperties;
import com.scott.payment.component.redis.concurrency.RedisConcurrencyLimiter;
import com.scott.payment.component.core.model.PageResult;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 管理后台交易应用服务单元测试，验证退款、撤销等后台动作只编排内部请求，不直接修改交易事实表。
 */
class AdminTransactionApplicationServiceTests {

    private static final LocalDateTime TRANSACTION_DATE_TIME =
            LocalDateTime.of(2026, 7, 14, 12, 30, 45);
    private static final LocalDateTime ROOT_TRANSACTION_DATE_TIME =
            LocalDateTime.of(2026, 4, 10, 9, 15, 30);

    private final InternalAuthAccount operator = new InternalAuthAccount();

    @BeforeEach
    void setOperator() {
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
    void channelCallbackListUsesTheCurrentOperatorsMerchantScope() {
        AdminTransactionQueryService queryService = mock(AdminTransactionQueryService.class);
        AdminMerchantDataScope scope = AdminMerchantDataScope.limited(Set.of("M1001"));
        var service = buildActionService(mock(PaymentInternalClient.class), queryService, scope);
        var query = new ChannelCallbackQuery();

        service.pageChannelCallbacks(query);

        verify(queryService).pageChannelCallbacks(query, scope);
    }

    @Test
    void actionsShouldRejectThePersistedMerchantOutsideOperatorScopeWithoutCallingPayment() {
        AdminTransactionQueryService query = mock(AdminTransactionQueryService.class);
        PaymentInternalClient payment = mock(PaymentInternalClient.class);
        AdminTransactionApplicationService service =
                buildActionService(payment, query, AdminMerchantDataScope.limited(Set.of("M10002")));
        when(query.detail("TX-ACTION", TRANSACTION_DATE_TIME, ROOT_TRANSACTION_DATE_TIME))
                .thenReturn(detail("TX-ACTION", "AUTHORIZATION"));
        TransactionActionRequest request = actionRequest();

        assertOrderNotFound(() -> service.capture("TX-ACTION", request));
        assertOrderNotFound(() -> service.preAuthCompletion("TX-ACTION", request));
        assertOrderNotFound(() -> service.refund("TX-ACTION", request));
        assertOrderNotFound(() -> service.voidPayment("TX-ACTION", request));
        verifyNoInteractions(payment);
    }

    @Test
    void actionsShouldRejectEmptyScopeBeforeLoadingTransaction() {
        AdminTransactionQueryService query = mock(AdminTransactionQueryService.class);
        PaymentInternalClient payment = mock(PaymentInternalClient.class);
        AdminTransactionApplicationService service =
                buildActionService(payment, query, AdminMerchantDataScope.limited(Set.of()));

        assertOrderNotFound(() -> service.refund("TX-ACTION", actionRequest()));
        verifyNoInteractions(query, payment);
    }

    @Test
    void allMerchantScopeShouldForwardTheAuthorizedSourceIdentity() {
        AdminTransactionQueryService query = mock(AdminTransactionQueryService.class);
        PaymentInternalClient payment = mock(PaymentInternalClient.class);
        AdminTransactionApplicationService service = buildActionService(payment, query, AdminMerchantDataScope.all());
        when(query.detail("TX-ACTION", TRANSACTION_DATE_TIME, ROOT_TRANSACTION_DATE_TIME))
                .thenReturn(detail("TX-ACTION", "PAYMENT"));

        TransactionActionRequest request = actionRequest();
        request.setReasonCode("OTHER");
        request.setRefundDescription("Return one item");
        service.refund("TX-ACTION", request);

        ArgumentCaptor<PaymentTransactionActionClientRequestDTO> captor =
                ArgumentCaptor.forClass(PaymentTransactionActionClientRequestDTO.class);
        verify(payment).refund(captor.capture());
        assertThat(captor.getValue().getMerchantId()).isEqualTo("M10001");
        assertThat(captor.getValue().getApplicantId()).isEqualTo("100");
        assertThat(captor.getValue().getTransactionInfo().getSourceTransactionId()).isEqualTo("TX-ACTION");
    }

    private void assertOrderNotFound(org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOfSatisfying(ApiException.class,
                exception -> assertThat(exception.getCode()).isEqualTo(ApiResultEnum.ORDER_NOT_FOUND.getCode()));
    }

    /**
     * 弹窗额度必须扣除处理中退款，失败和已成功动作不得重复扣减。
     */
    @Test
    void refundContextShouldExcludePendingRefundsAndUseLabelCurrency() {
        AdminTransactionQueryService query = mock(AdminTransactionQueryService.class);
        PaymentInternalClient payment = mock(PaymentInternalClient.class);
        AdminTransactionApplicationService service = buildService(payment, query);
        TransactionDetailResponse detail = detail("TX-REFUND", "PAYMENT");
        TransactionOperationResponse source = detail.getOperations().get(0);
        source.setTransactionAmount(new BigDecimal("100.00"));
        source.setLabelAmount(new BigDecimal("124.68"));
        source.setLabelCurrency("HKD");
        source.setTransactionCurrency("USD");
        source.setRefundedAmount(new BigDecimal("10.00"));
        source.setAvailableRefundAmount(new BigDecimal("90.00"));
        source.setLabelRefundedAmount(new BigDecimal("12.47"));
        source.setLabelAvailableRefundAmount(new BigDecimal("112.21"));
        TransactionOperationResponse pending = refundOperation("PENDING", "20.00");
        pending.setLabelAmount(new BigDecimal("24.94"));
        TransactionOperationResponse processing = refundOperation("PROCESSING", "5.00");
        processing.setLabelAmount(new BigDecimal("6.23"));
        detail.setOperations(List.of(source, pending, processing,
                refundOperation("SUCCESS", "10.00"), refundOperation("FAILED", "50.00")));
        when(query.detail("TX-REFUND", TRANSACTION_DATE_TIME, ROOT_TRANSACTION_DATE_TIME,
                AdminMerchantDataScope.limited(Set.of("M10001")))).thenReturn(detail);
        var context = service.refundContext("TX-REFUND", actionRequest());
        assertThat(context.currency()).isEqualTo("HKD");
        assertThat(context.currencyExponent()).isEqualTo(2);
        assertThat(context.refundedAmount()).isEqualByComparingTo("12.47");
        assertThat(context.pendingRefundAmount()).isEqualByComparingTo("31.17");
        assertThat(context.availableRefundAmount()).isEqualByComparingTo("81.04");
        verifyNoInteractions(payment);
    }

    /**
     * 可退金额为零时不制造最小额度；日元与三位辅币按 ISO 精度显示。
     */
    @Test
    void refundContextShouldHandleZeroBalanceAndCurrencyPrecision() {
        AdminTransactionQueryService query = mock(AdminTransactionQueryService.class);
        PaymentInternalClient payment = mock(PaymentInternalClient.class);
        AdminTransactionApplicationService service = buildService(payment, query);
        TransactionDetailResponse detail = detail("TX-REFUND", "PAYMENT");
        TransactionOperationResponse source = detail.getOperations().get(0);
        source.setTransactionAmount(new BigDecimal("100"));
        source.setAvailableRefundAmount(new BigDecimal("10"));
        source.setLabelAmount(new BigDecimal("123.456"));
        source.setLabelCurrency("KWD");
        source.setTransactionCurrency("USD");
        source.setLabelAvailableRefundAmount(new BigDecimal("12.345"));
        when(query.detail("TX-REFUND", TRANSACTION_DATE_TIME, ROOT_TRANSACTION_DATE_TIME,
                AdminMerchantDataScope.limited(Set.of("M10001")))).thenReturn(detail);
        assertThat(service.refundContext("TX-REFUND", actionRequest()).availableRefundAmount()).isEqualByComparingTo("12.345");
        source.setLabelCurrency("JPY");
        source.setLabelAvailableRefundAmount(new BigDecimal("12.345"));
        assertThat(service.refundContext("TX-REFUND", actionRequest()).currencyExponent()).isZero();
        assertThat(service.refundContext("TX-REFUND", actionRequest()).availableRefundAmount()).isEqualByComparingTo("12");
        TransactionOperationResponse pending = refundOperation("PENDING", "11");
        pending.setLabelAmount(new BigDecimal("13"));
        detail.setOperations(List.of(source, pending));
        assertThat(service.refundContext("TX-REFUND", actionRequest()).availableRefundAmount()).isZero();
    }

    /**
     * 两端入口都必须拦截 OTHER 的空白说明，且不得调用支付核心。
     */
    @Test
    void refundShouldRejectOtherWithoutDetailsBeforeCallingPayment() {
        AdminTransactionQueryService query = mock(AdminTransactionQueryService.class);
        PaymentInternalClient payment = mock(PaymentInternalClient.class);
        AdminTransactionApplicationService service = buildService(payment, query);
        when(query.detail("TX-REFUND", TRANSACTION_DATE_TIME, ROOT_TRANSACTION_DATE_TIME)).thenReturn(detail("TX-REFUND", "PAYMENT"));
        TransactionActionRequest request = actionRequest();
        request.setAmount(new BigDecimal("1.00"));
        request.setReasonCode("OTHER");
        request.setRefundDescription(" \t\n");
        request.setReason("Other - cannot bypass required details");
        assertThatThrownBy(() -> service.refund("TX-REFUND", request)).isInstanceOf(ApiException.class);
        verifyNoInteractions(payment);
    }

    /**
     * 带编码的部分退款原因和说明必须传入现有支付核心审计字段。
     */
    @Test
    void refundShouldForwardStructuredReasonAndPreserveRequestId() {
        AdminTransactionQueryService query = mock(AdminTransactionQueryService.class);
        PaymentInternalClient payment = mock(PaymentInternalClient.class);
        AdminTransactionApplicationService service = buildService(payment, query);
        when(query.detail("TX-REFUND", TRANSACTION_DATE_TIME, ROOT_TRANSACTION_DATE_TIME)).thenReturn(detail("TX-REFUND", "PAYMENT"));
        TransactionActionRequest request = actionRequest();
        request.setAmount(new BigDecimal("1.00"));
        request.setMerchantOrderId("refund-request-001");
        request.setReasonCode("OTHER");
        request.setRefundDescription("  Return one item  ");
        service.refund("TX-REFUND", request);
        service.refund("TX-REFUND", request);
        ArgumentCaptor<PaymentTransactionActionClientRequestDTO> captor = ArgumentCaptor.forClass(PaymentTransactionActionClientRequestDTO.class);
        org.mockito.Mockito.verify(payment, org.mockito.Mockito.times(2)).refund(captor.capture());
        assertThat(captor.getValue().getRequestReason()).endsWith(" - Return one item");
        assertThat(captor.getValue().getTransactionInfo().getDescription()).isEqualTo(captor.getValue().getRequestReason());
        assertThat(captor.getValue().getMerchantOrderId()).isEqualTo("refund-request-001");
        assertThat(captor.getAllValues()).allSatisfy(command ->
                assertThat(command.getMerchantOrderId()).isEqualTo("refund-request-001"));
    }

    private TransactionOperationResponse refundOperation(String status, String amount) {
        TransactionOperationResponse operation = new TransactionOperationResponse();
        operation.setTransactionType("REFUND");
        operation.setTransactionStatus(status);
        operation.setTransactionAmount(new BigDecimal(amount));
        return operation;
    }

    @Test
    void channelMatchRequeryShouldPassThroughRealShardTime() {
        PaymentInternalClient paymentInternalClient = mock(PaymentInternalClient.class);
        AdminTransactionApplicationService service = buildService(paymentInternalClient);
        ChannelMatchRequeryRequest request = new ChannelMatchRequeryRequest();
        request.setTransactionDateTime(TRANSACTION_DATE_TIME);
        ChannelMatchRequeryResponse expected = new ChannelMatchRequeryResponse();
        expected.setScannedCount(1);
        expected.setMatchedCount(1);
        when(paymentInternalClient.requeryChannelMatch("TX202607140001", request)).thenReturn(expected);

        ChannelMatchRequeryResponse actual = service.requeryChannelMatch("TX202607140001", request);

        assertThat(actual).isSameAs(expected);
        verify(paymentInternalClient).requeryChannelMatch("TX202607140001", request);
    }

    @Test
    void channelMatchRequeryShouldRejectMissingShardTime() {
        PaymentInternalClient paymentInternalClient = mock(PaymentInternalClient.class);
        AdminTransactionApplicationService service = buildService(paymentInternalClient);

        assertThatThrownBy(() -> service.requeryChannelMatch(
                "TX202607140001", new ChannelMatchRequeryRequest()))
                .isInstanceOf(ApiException.class);
        verifyNoInteractions(paymentInternalClient);
    }

    /**
     * 授权完成后的资金捕获必须保持 CAPTURE 平台动作语义。
     */
    @Test
    void captureShouldCallCaptureCommandForAuthorization() {
        PaymentInternalClient paymentInternalClient = mock(PaymentInternalClient.class);
        AdminTransactionQueryService transactionQueryService = mock(AdminTransactionQueryService.class);
        AdminTransactionApplicationService service = buildService(paymentInternalClient, transactionQueryService);
        when(transactionQueryService.detail(
                "TX-AUTH-001", TRANSACTION_DATE_TIME, ROOT_TRANSACTION_DATE_TIME))
                .thenReturn(detail("TX-AUTH-001", "AUTHORIZATION"));
        TransactionActionResponse expected = actionResponse("TX-CAPTURE-001", "CAPTURE");
        ArgumentCaptor<PaymentTransactionActionClientRequestDTO> captor =
                ArgumentCaptor.forClass(PaymentTransactionActionClientRequestDTO.class);
        when(paymentInternalClient.capture(captor.capture())).thenReturn(expected);

        TransactionActionResponse actual = service.capture("TX-AUTH-001", actionRequest());

        assertThat(actual).isSameAs(expected);
        assertThat(captor.getValue().getAmount()).isEqualByComparingTo("1.00");
        assertThat(captor.getValue().getMerchantOrderId()).startsWith("ADMCP");
        assertThat(captor.getValue().getTransactionInfo().getSourceTransactionId())
                .isEqualTo("TX-AUTH-001");
    }

    /**
     * 预授权完成必须调用独立命令，使动作单落 PRE_AUTH_COMPLETION 而不是 CAPTURE。
     */
    @Test
    void preAuthCompletionShouldCallDedicatedCommand() {
        PaymentInternalClient paymentInternalClient = mock(PaymentInternalClient.class);
        AdminTransactionQueryService transactionQueryService = mock(AdminTransactionQueryService.class);
        AdminTransactionApplicationService service = buildService(paymentInternalClient, transactionQueryService);
        when(transactionQueryService.detail(
                "TX-PREAUTH-001", TRANSACTION_DATE_TIME, ROOT_TRANSACTION_DATE_TIME))
                .thenReturn(detail("TX-PREAUTH-001", "PRE_AUTHORIZATION"));
        TransactionActionResponse expected = actionResponse("TX-PAC-001", "PRE_AUTH_COMPLETION");
        ArgumentCaptor<PaymentTransactionActionClientRequestDTO> captor =
                ArgumentCaptor.forClass(PaymentTransactionActionClientRequestDTO.class);
        when(paymentInternalClient.preAuthCompletion(captor.capture())).thenReturn(expected);

        TransactionActionResponse actual = service.preAuthCompletion("TX-PREAUTH-001", actionRequest());

        assertThat(actual).isSameAs(expected);
        assertThat(captor.getValue().getAmount()).isEqualByComparingTo("1.00");
        assertThat(captor.getValue().getMerchantOrderId()).startsWith("ADMPA");
        assertThat(captor.getValue().getTransactionInfo().getSourceTransactionId())
                .isEqualTo("TX-PREAUTH-001");
    }

    /**
     * 退款动作应回填原交易上下文，并生成后台幂等请求号后调用支付核心。
     */
    @Test
    void refundShouldBuildPaymentCoreCommand() {
        PaymentInternalClient paymentInternalClient = mock(PaymentInternalClient.class);
        AdminTransactionQueryService transactionQueryService = mock(AdminTransactionQueryService.class);
        AdminTransactionApplicationService service = buildService(paymentInternalClient, transactionQueryService);
        TransactionDetailResponse detail = detail("TX202607140001", "PAYMENT");
        TransactionOperationResponse source = detail.getOperations().get(0);
        source.setLabelCurrency("AUD");
        source.setLabelAmount(new BigDecimal("59.36"));
        source.setTransactionCurrency("USD");
        source.setTransactionAmount(new BigDecimal("42.28"));
        source.setAvailableRefundAmount(new BigDecimal("42.28"));
        when(transactionQueryService.detail(
                "TX202607140001", TRANSACTION_DATE_TIME, ROOT_TRANSACTION_DATE_TIME))
                .thenReturn(detail);
        TransactionActionResponse expected = actionResponse("TX202607140002", "REFUND");
        ArgumentCaptor<PaymentTransactionActionClientRequestDTO> captor =
                ArgumentCaptor.forClass(PaymentTransactionActionClientRequestDTO.class);
        when(paymentInternalClient.refund(captor.capture())).thenReturn(expected);

        TransactionActionRequest request = new TransactionActionRequest();
        request.setAmount(new BigDecimal("10.00"));
        request.setCurrency("AUD");
        request.setReason("manual refund");
        request.setTransactionDateTime(TRANSACTION_DATE_TIME);
        request.setRootTransactionDateTime(ROOT_TRANSACTION_DATE_TIME);
        TransactionActionResponse actual = service.refund("TX202607140001", request);

        assertThat(actual).isSameAs(expected);
        PaymentTransactionActionClientRequestDTO command = captor.getValue();
        assertThat(command.getMerchantId()).isEqualTo("M10001");
        assertThat(command.getMerchantOrderNo()).isEqualTo("MO202607140001");
        assertThat(command.getMerchantOrderId()).startsWith("ADMRF");
        assertThat(command.getAmount()).isEqualByComparingTo("10.00");
        assertThat(command.getCurrency()).isEqualTo("AUD");
        assertThat(command.getLabelAmount()).isEqualByComparingTo("10.00");
        assertThat(command.getLabelCurrency()).isEqualTo("AUD");
        assertThat(command.getTransactionInfo().getSourceTransactionId()).isEqualTo("TX202607140001");
        assertThat(command.getTransactionInfo().getSourceTransactionDateTime())
                .isEqualTo(TRANSACTION_DATE_TIME);
        assertThat(command.getTransactionInfo().getRootTransactionDateTime())
                .isEqualTo(ROOT_TRANSACTION_DATE_TIME);
        assertThat(command.getTransactionInfo().getDescription()).isEqualTo("manual refund");
    }

    /**
     * 撤销动作应复用原交易上下文，并把状态机判断交给支付核心。
     */
    @Test
    void voidShouldBuildPaymentCoreCommand() {
        PaymentInternalClient paymentInternalClient = mock(PaymentInternalClient.class);
        AdminTransactionQueryService transactionQueryService = mock(AdminTransactionQueryService.class);
        AdminTransactionApplicationService service = buildService(paymentInternalClient, transactionQueryService);
        when(transactionQueryService.detail(
                "TX202607140010", TRANSACTION_DATE_TIME, ROOT_TRANSACTION_DATE_TIME))
                .thenReturn(detail("TX202607140010", "AUTHORIZATION"));
        TransactionActionResponse expected = actionResponse("TX202607140011", "VOID");
        ArgumentCaptor<PaymentTransactionActionClientRequestDTO> captor =
                ArgumentCaptor.forClass(PaymentTransactionActionClientRequestDTO.class);
        when(paymentInternalClient.voidPayment(captor.capture())).thenReturn(expected);

        TransactionActionRequest request = new TransactionActionRequest();
        request.setReasonCode("MERCHANT_CONFIRMED");
        request.setTransactionDateTime(TRANSACTION_DATE_TIME);
        request.setRootTransactionDateTime(ROOT_TRANSACTION_DATE_TIME);
        TransactionActionResponse actual = service.voidPayment("TX202607140010", request);

        assertThat(actual).isSameAs(expected);
        PaymentTransactionActionClientRequestDTO command = captor.getValue();
        assertThat(command.getMerchantOrderId()).startsWith("ADMVD");
        assertThat(command.getAmount()).isEqualByComparingTo("3.00");
        assertThat(command.getLabelAmount()).isEqualByComparingTo("3.00");
        assertThat(command.getCurrency()).isEqualTo("USD");
        assertThat(command.getTransactionInfo().getSourceTransactionId()).isEqualTo("TX202607140010");
        assertThat(command.getTransactionInfo().getSourceTransactionDateTime())
                .isEqualTo(TRANSACTION_DATE_TIME);
        assertThat(command.getTransactionInfo().getRootTransactionDateTime())
                .isEqualTo(ROOT_TRANSACTION_DATE_TIME);
    }

    /**
     * 退款金额缺失或小于等于零时应在后台入口提前拒绝，避免无意义请求进入支付核心。
     */
    @Test
    void refundShouldRejectInvalidAmount() {
        PaymentInternalClient paymentInternalClient = mock(PaymentInternalClient.class);
        AdminTransactionQueryService transactionQueryService = mock(AdminTransactionQueryService.class);
        AdminTransactionApplicationService service = buildService(paymentInternalClient, transactionQueryService);
        when(transactionQueryService.detail(
                "TX202607140001", TRANSACTION_DATE_TIME, ROOT_TRANSACTION_DATE_TIME))
                .thenReturn(detail("TX202607140001", "PAYMENT"));
        TransactionActionRequest request = new TransactionActionRequest();
        request.setAmount(BigDecimal.ZERO);
        request.setTransactionDateTime(TRANSACTION_DATE_TIME);
        request.setRootTransactionDateTime(ROOT_TRANSACTION_DATE_TIME);

        assertThatThrownBy(() -> service.refund("TX202607140001", request))
                .isInstanceOf(ApiException.class);
    }

    /**
     * 授权成功交易不支持直接退款，需先请款成功后再按请款交易退款。
     */
    @Test
    void refundShouldRejectAuthorizationOperation() {
        PaymentInternalClient paymentInternalClient = mock(PaymentInternalClient.class);
        AdminTransactionQueryService transactionQueryService = mock(AdminTransactionQueryService.class);
        AdminTransactionApplicationService service = buildService(paymentInternalClient, transactionQueryService);
        when(transactionQueryService.detail(
                "TX202607140020", TRANSACTION_DATE_TIME, ROOT_TRANSACTION_DATE_TIME))
                .thenReturn(detail("TX202607140020", "AUTHORIZATION"));
        TransactionActionRequest request = new TransactionActionRequest();
        request.setAmount(new BigDecimal("1.00"));
        request.setTransactionDateTime(TRANSACTION_DATE_TIME);
        request.setRootTransactionDateTime(ROOT_TRANSACTION_DATE_TIME);

        assertThatThrownBy(() -> service.refund("TX202607140020", request))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void exportShouldRejectWhenAccountConcurrencyBudgetIsFull() {
        AdminTransactionQueryService queryService = mock(AdminTransactionQueryService.class);
        RedisConcurrencyLimiter limiter = mock(RedisConcurrencyLimiter.class);
        TransactionShardingProperties properties = new TransactionShardingProperties();
        AdminTransactionApplicationService service = buildService(queryService, properties, limiter);
        when(limiter.execute(anyString(), anyString(), anyString(), anyInt(), any(), any()))
                .thenReturn(false);

        assertThatThrownBy(() -> service.exportOrders(
                new TransactionPageQuery(), "operator", mock(HttpServletResponse.class)))
                .isInstanceOf(ApiException.class);

        verifyNoInteractions(queryService);
    }

    @Test
    void exportShouldIgnoreQueryResultLimitAndUsePagedWriter() {
        AdminTransactionQueryService queryService = mock(AdminTransactionQueryService.class);
        RedisConcurrencyLimiter limiter = mock(RedisConcurrencyLimiter.class);
        ExcelExportService excelExportService = mock(ExcelExportService.class);
        ExcelLocaleResolver localeResolver = mock(ExcelLocaleResolver.class);
        TransactionShardingProperties properties = new TransactionShardingProperties();
        properties.getQueryBudget().setMaxResultRows(1);
        when(limiter.execute(anyString(), anyString(), anyString(), anyInt(), any(), any()))
                .thenAnswer(invocation -> {
                    invocation.getArgument(5, Runnable.class).run();
                    return true;
                });
        AdminMerchantDataScope scope = AdminMerchantDataScope.limited(Set.of("M10001"));
        AdminMerchantDataScopeResolver resolver = mock(AdminMerchantDataScopeResolver.class);
        when(resolver.resolve(operator)).thenReturn(scope);
        when(queryService.pageOrders(any(TransactionPageQuery.class), eq(scope)))
                .thenReturn(PageResult.of(2L, 1L, 1L, List.of()));
        when(queryService.pageOperations(any(TransactionPageQuery.class), eq(scope)))
                .thenReturn(PageResult.of(2L, 1L, 1L, List.of()));
        when(queryService.pageMerchantNotifications(any(MerchantNotificationQuery.class), eq(scope)))
                .thenReturn(PageResult.of(2L, 1L, 1L, List.of()));
        when(localeResolver.resolveCurrentLocale()).thenReturn(Locale.ENGLISH);
        AdminTransactionApplicationService service = new AdminTransactionApplicationService(
                mock(PaymentInternalClient.class), queryService, excelExportService,
                mock(ExcelI18nMessageResolver.class), localeResolver, properties, limiter, resolver);
        HttpServletResponse response = mock(HttpServletResponse.class);

        service.exportOrders(new TransactionPageQuery(), "operator", response);
        service.exportOperations(new TransactionPageQuery(), "operator", response);
        service.exportMerchantNotifications(new MerchantNotificationQuery(), "operator", response);

        @SuppressWarnings("rawtypes")
        ArgumentCaptor<ExcelPagedExportRequest> requestCaptor =
                ArgumentCaptor.forClass(ExcelPagedExportRequest.class);
        verify(excelExportService, times(3)).exportPaged(requestCaptor.capture(), eq(response));
        for (ExcelPagedExportRequest<?> request : requestCaptor.getAllValues()) {
            assertThat(request.getPageSize()).isEqualTo(500);
            assertThat(request.getPageLoader().apply(1)).isEmpty();
            assertThat(request.getPageLoader().apply(2)).isEmpty();
        }
        verify(resolver, times(3)).resolve(operator);
        verify(queryService, times(2)).pageOrders(any(TransactionPageQuery.class), eq(scope));
        verify(queryService, times(2)).pageOperations(any(TransactionPageQuery.class), eq(scope));
        verify(queryService, times(2)).pageMerchantNotifications(any(MerchantNotificationQuery.class), eq(scope));
    }

    private AdminTransactionApplicationService buildService(PaymentInternalClient paymentInternalClient) {
        return buildService(paymentInternalClient, mock(AdminTransactionQueryService.class));
    }

    private AdminTransactionApplicationService buildService(PaymentInternalClient paymentInternalClient,
                                                            AdminTransactionQueryService transactionQueryService) {
        return buildService(transactionQueryService, new TransactionShardingProperties(),
                mock(RedisConcurrencyLimiter.class), paymentInternalClient);
    }

    private AdminTransactionApplicationService buildService(AdminTransactionQueryService transactionQueryService,
                                                            TransactionShardingProperties properties,
                                                            RedisConcurrencyLimiter limiter) {
        return buildService(transactionQueryService, properties, limiter, mock(PaymentInternalClient.class));
    }

    private AdminTransactionApplicationService buildService(AdminTransactionQueryService transactionQueryService,
                                                            TransactionShardingProperties properties,
                                                            RedisConcurrencyLimiter limiter,
                                                            PaymentInternalClient paymentInternalClient) {
        return buildService(transactionQueryService, properties, limiter, paymentInternalClient,
                AdminMerchantDataScope.limited(Set.of("M10001")));
    }

    private AdminTransactionApplicationService buildActionService(PaymentInternalClient paymentInternalClient,
                                                                  AdminTransactionQueryService transactionQueryService,
                                                                  AdminMerchantDataScope scope) {
        return buildService(transactionQueryService, new TransactionShardingProperties(),
                mock(RedisConcurrencyLimiter.class), paymentInternalClient, scope);
    }

    private AdminTransactionApplicationService buildService(AdminTransactionQueryService transactionQueryService,
                                                            TransactionShardingProperties properties,
                                                            RedisConcurrencyLimiter limiter,
                                                            PaymentInternalClient paymentInternalClient,
                                                            AdminMerchantDataScope scope) {
        AdminMerchantDataScopeResolver resolver = mock(AdminMerchantDataScopeResolver.class);
        when(resolver.resolve(operator)).thenReturn(scope);
        when(transactionQueryService.detailForAction(anyString(), any(LocalDateTime.class),
                any(LocalDateTime.class), eq(scope))).thenAnswer(invocation ->
                transactionQueryService.detail(invocation.getArgument(0), invocation.getArgument(1),
                        invocation.getArgument(2)));
        return new AdminTransactionApplicationService(
                paymentInternalClient, transactionQueryService,
                mock(ExcelExportService.class),
                mock(ExcelI18nMessageResolver.class),
                mock(ExcelLocaleResolver.class),
                properties,
                limiter,
                resolver
        );
    }

    private TransactionDetailResponse detail(String transactionId, String transactionType) {
        TransactionOperationResponse operation = operation(transactionId, transactionType, null);
        TransactionDetailResponse detailResponse = new TransactionDetailResponse();
        detailResponse.setOperations(List.of(operation));
        return detailResponse;
    }

    private TransactionOperationResponse operation(String transactionId, String transactionType, LocalDateTime operationTime) {
        TransactionOperationResponse operation = new TransactionOperationResponse();
        operation.setTransactionId(transactionId);
        operation.setMerchantId("M10001");
        operation.setMerchantOrderNo("MO202607140001");
        operation.setMerchantOrderId("MERCHANT_REQ_001");
        operation.setTransactionType(transactionType);
        operation.setTransactionStatus("SUCCESS");
        operation.setTransactionCurrency("USD");
        operation.setTransactionAmount(new BigDecimal("3.00"));
        operation.setTransactionDateTime(TRANSACTION_DATE_TIME);
        operation.setRootTransactionDateTime(ROOT_TRANSACTION_DATE_TIME);
        operation.setOperationTime(operationTime);
        return operation;
    }

    private TransactionActionResponse actionResponse(String transactionId, String transactionType) {
        TransactionActionResponse response = new TransactionActionResponse();
        response.setTransactionId(transactionId);
        response.setTransactionType(transactionType);
        response.setStatus("SUCCESS");
        return response;
    }

    private TransactionActionRequest actionRequest() {
        TransactionActionRequest request = new TransactionActionRequest();
        request.setAmount(new BigDecimal("1.00"));
        request.setReasonCode("MERCHANT_CONFIRMED");
        request.setTransactionDateTime(TRANSACTION_DATE_TIME);
        request.setRootTransactionDateTime(ROOT_TRANSACTION_DATE_TIME);
        return request;
    }
}
