package com.scott.payment.merchant.service.impl;

import com.baomidou.dynamic.datasource.annotation.DS;
import com.scott.payment.component.db.constant.DataSourceName;
import com.scott.payment.component.core.openapi.result.OpenApiResultCode;
import com.scott.payment.component.db.sharding.TransactionLogicalReadExecutor;
import com.scott.payment.component.db.sharding.TransactionShardingProperties;
import com.scott.payment.merchant.dto.transaction.MerchantTransactionDTOs.TransactionOperationResponse;
import com.scott.payment.merchant.dto.transaction.MerchantTransactionDTOs.TransactionOperationSummaryResponse;
import com.scott.payment.merchant.dto.transaction.MerchantTransactionDTOs.TransactionOrderResponse;
import com.scott.payment.merchant.dto.transaction.MerchantTransactionDTOs.TransactionPageQuery;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.context.i18n.LocaleContextHolder;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证商户交易查询、导出分页和展示富化始终绑定可信商户身份
 */
class JdbcMerchantTransactionQueryServiceTests {

    @Test
    void knownRefundRejectionShouldNotBeDescribedAsIssuerDecline() {
        Locale previousLocale = LocaleContextHolder.getLocale();
        try {
            LocaleContextHolder.setLocale(Locale.ENGLISH);
            String fallback = "Existing merchant projection";
            assertThat(JdbcMerchantTransactionQueryService.resolveConsoleRefundMessage(
                    "REFUND", "FAILED", "ORDER_NOT_REFUNDABLE", fallback))
                    .contains("channel does not support a refund", "platform support")
                    .doesNotContain("issuer", "ORDER_NOT_REFUNDABLE");
            for (String status : List.of("SUCCESS", "PROCESSING", "PENDING")) {
                assertThat(JdbcMerchantTransactionQueryService.resolveConsoleRefundMessage(
                        "REFUND", status, "ORDER_NOT_REFUNDABLE", fallback)).isEqualTo(fallback);
            }
            assertThat(JdbcMerchantTransactionQueryService.resolveConsoleRefundMessage(
                    "CAPTURE", "FAILED", "ORDER_NOT_REFUNDABLE", fallback)).isEqualTo(fallback);
            assertThat(JdbcMerchantTransactionQueryService.resolveConsoleRefundMessage(
                    "REFUND", "FAILED", "UNKNOWN_CONFLICT", fallback)).isEqualTo(fallback);
            assertThat(JdbcMerchantTransactionQueryService.resolveConsoleRefundMessage(
                    "REFUND", "FAILED", "INSUFFICIENT_FUNDS", fallback))
                    .contains("refund due to insufficient funds").doesNotContain("issuer");
            assertThat(JdbcMerchantTransactionQueryService.resolveConsoleRefundMessage(
                    "REFUND", "FAILED", "REFUND_NOT_FOUND", fallback))
                    .contains("could not find this refund").doesNotContain("issuer");
            LocaleContextHolder.setLocale(Locale.SIMPLIFIED_CHINESE);
            assertThat(JdbcMerchantTransactionQueryService.resolveConsoleRefundMessage(
                    "REFUND", "FAILED", "ORDER_NOT_REFUNDABLE", fallback))
                    .isEqualTo("当前渠道不支持这笔交易的退款，请联系平台协助处理。");
            assertThat(JdbcMerchantTransactionQueryService.resolveConsoleRefundMessage(
                    "REFUND", "FAILED", "INSUFFICIENT_FUNDS", fallback))
                    .contains("资金不足", "本次退款");
            assertThat(JdbcMerchantTransactionQueryService.resolveConsoleRefundMessage(
                    "REFUND", "FAILED", "REFUND_NOT_FOUND", fallback))
                    .isEqualTo("渠道未查到这笔退款，本次退款已失败。");
        } finally {
            LocaleContextHolder.setLocale(previousLocale);
        }
    }

    /**
     * F 类描述故障来源而非交易终态，商户筛选不得据此将 PROCESSING/PENDING 误判为 FAILED。
     */
    @Test
    void merchantResponseCodeFilterShouldNotInferStatusFromFailureOriginCode() {
        JdbcMerchantTransactionQueryService service = new JdbcMerchantTransactionQueryService(
                mock(NamedParameterJdbcTemplate.class));

        assertThat((String) ReflectionTestUtils.invokeMethod(
                service, "resolveStatusByMerchantResponseCode", "F1000")).isNull();
        assertThat((String) ReflectionTestUtils.invokeMethod(
                service, "resolveStatusByMerchantResponseCode", "F2000")).isNull();
        assertThat((String) ReflectionTestUtils.invokeMethod(
                service, "resolveStatusByMerchantResponseCode", "F3000")).isNull();
        assertThat((String) ReflectionTestUtils.invokeMethod(
                service, "resolveStatusByMerchantResponseCode", "T0003")).isEqualTo("FAILED");
    }

    /**
     * 商户端支付方式汇总必须使用标签金额，并按标签币种解析 ISO 4217 辅币位。
     */
    @Test
    @SuppressWarnings("unchecked")
    void operationSummaryShouldAggregateLabelAmountsWithLabelCurrencyExponent() throws Exception {
        NamedParameterJdbcTemplate jdbcTemplate = mock(NamedParameterJdbcTemplate.class);
        ResultSet jpyAmount = operationSummaryResultSet("SUCCESS", null, null, "JPY", 2L, "1200");
        ResultSet kwdAmount = operationSummaryResultSet("FAILED", null, null, "KWD", 1L, "12.345");
        ResultSet jpyPayment = operationSummaryResultSet(null, "BANK_CARD", "VISA", "JPY", 2L, "1200");
        ResultSet kwdPayment = operationSummaryResultSet(null, "BANK_CARD", "VISA", "KWD", 1L, "12.345");
        when(jdbcTemplate.query(anyString(), any(MapSqlParameterSource.class), any(RowMapper.class)))
                .thenAnswer(invocation -> {
                    String sql = invocation.getArgument(0, String.class);
                    RowMapper<Object> mapper = invocation.getArgument(2);
                    if (sql.contains("AS payment_method")) {
                        return List.of(mapper.mapRow(jpyPayment, 0), mapper.mapRow(kwdPayment, 1));
                    }
                    return List.of(mapper.mapRow(jpyAmount, 0), mapper.mapRow(kwdAmount, 1));
                });
        JdbcMerchantTransactionQueryService service = new JdbcMerchantTransactionQueryService(jdbcTemplate);
        TransactionPageQuery query = new TransactionPageQuery();
        query.setMerchantId("merchant-a");
        query.setBeginTime(LocalDateTime.of(2026, 10, 17, 0, 0));
        query.setEndTime(LocalDateTime.of(2026, 10, 18, 0, 0));

        TransactionOperationSummaryResponse response = ReflectionTestUtils.invokeMethod(service, "operationSummary", query);

        assertThat(response).isNotNull();
        assertThat(response.getTotalCount()).isEqualTo(3L);
        assertThat(response.getAmountSummaries()).extracting("currency", "currencyExponent", "amount")
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("JPY", 0, new BigDecimal("1200")),
                        org.assertj.core.groups.Tuple.tuple("KWD", 3, new BigDecimal("12.345")));
        assertThat(response.getPaymentMethodSummaries()).singleElement().satisfies(payment -> {
            assertThat(payment.getCount()).isEqualTo(3L);
            assertThat(payment.getPaymentMethod()).isEqualTo("BANK_CARD");
            assertThat(payment.getPaymentBrand()).isEqualTo("VISA");
            assertThat(payment.getAmountSummaries()).extracting("currency", "currencyExponent", "amount")
                    .containsExactly(
                            org.assertj.core.groups.Tuple.tuple("JPY", 0, new BigDecimal("1200")),
                            org.assertj.core.groups.Tuple.tuple("KWD", 3, new BigDecimal("12.345")));
        });
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(jdbcTemplate, atLeast(2)).query(
                sqlCaptor.capture(), any(MapSqlParameterSource.class), any(RowMapper.class));
        assertThat(sqlCaptor.getAllValues()).allSatisfy(sql -> assertThat(sql)
                .contains("o.label_currency", "SUM(COALESCE(o.label_amount, 0)) AS amount")
                .doesNotContain("COALESCE(SUM(", "o.transaction_currency", "o.transaction_amount", "o.currency_exponent"));
    }

    private ResultSet operationSummaryResultSet(String transactionStatus,
                                                String paymentMethod,
                                                String paymentBrand,
                                                String currency,
                                                long count,
                                                String amount) throws Exception {
        ResultSet resultSet = mock(ResultSet.class);
        when(resultSet.getString("transaction_status")).thenReturn(transactionStatus);
        when(resultSet.getString("payment_method")).thenReturn(paymentMethod);
        when(resultSet.getString("payment_brand")).thenReturn(paymentBrand);
        when(resultSet.getString("currency")).thenReturn(currency);
        when(resultSet.getLong("count")).thenReturn(count);
        when(resultSet.getBigDecimal("amount")).thenReturn(new BigDecimal(amount));
        return resultSet;
    }

    /**
     * 商户 3DS 富化必须批量回退，并在两类查询中绑定当前商户。
     */
    @Test
    @SuppressWarnings("unchecked")
    void threeDsEnrichmentShouldKeepMerchantBoundaryAndCheckoutFallback() {
        NamedParameterJdbcTemplate jdbcTemplate = mock(NamedParameterJdbcTemplate.class);
        when(jdbcTemplate.queryForList(anyString(), any(MapSqlParameterSource.class), eq(String.class)))
                .thenAnswer(invocation -> invocation.getArgument(0, String.class)
                        .contains("transaction_payment_method_info")
                        ? List.of("operation-snapshot")
                        : List.of("operation-checkout"));
        JdbcMerchantTransactionQueryService service = new JdbcMerchantTransactionQueryService(jdbcTemplate);

        Set<String> operationIds = (Set<String>) ReflectionTestUtils.invokeMethod(
                service,
                "findThreeDsOperationIds",
                List.of("operation-snapshot", "operation-checkout"),
                "merchant-a");

        assertThat(operationIds).containsExactlyInAnyOrder("operation-snapshot", "operation-checkout");
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<MapSqlParameterSource> paramsCaptor = ArgumentCaptor.forClass(MapSqlParameterSource.class);
        verify(jdbcTemplate, atLeast(2)).queryForList(
                sqlCaptor.capture(), paramsCaptor.capture(), eq(String.class));
        for (int index = 0; index < sqlCaptor.getAllValues().size(); index++) {
            assertThat(paramsCaptor.getAllValues().get(index).getValue("merchantId")).isEqualTo("merchant-a");
        }
        assertThat(sqlCaptor.getAllValues()).anySatisfy(sql -> assertThat(sql)
                .contains("EXISTS", "o.merchant_id = :merchantId", "three_ds_indicator"));
        assertThat(sqlCaptor.getAllValues()).anySatisfy(sql -> assertThat(sql)
                .contains("payment_checkout_attempt", "merchant_id = :merchantId", "three_ds_required = 1"));
    }

    @Test
    void pageOrdersShouldClampRequestedRangeToRegisteredNodesAndCurrentTime() {
        NamedParameterJdbcTemplate jdbcTemplate = mock(NamedParameterJdbcTemplate.class);
        TransactionShardingProperties properties = new TransactionShardingProperties();
        properties.setPhysicalNodes(List.of("202603", "202604"));
        JdbcMerchantTransactionQueryService service = new JdbcMerchantTransactionQueryService(
                jdbcTemplate, new TransactionLogicalReadExecutor(), properties);
        when(jdbcTemplate.queryForObject(anyString(), any(MapSqlParameterSource.class), eq(Long.class)))
                .thenReturn(0L);
        TransactionPageQuery query = new TransactionPageQuery();
        query.setMerchantId("merchant-a");
        query.setBeginTime(LocalDateTime.of(2026, 4, 1, 0, 0));
        query.setEndTime(LocalDateTime.of(2099, 12, 31, 23, 59, 59));

        ZoneId storageZone = ZoneId.of("Asia/Shanghai");
        LocalDateTime beforeQuery = LocalDateTime.now(storageZone);
        service.pageOrders(query);
        LocalDateTime afterQuery = LocalDateTime.now(storageZone);

        assertThat(query.getBeginTime()).isEqualTo(LocalDateTime.of(2026, 7, 1, 0, 0));
        assertThat(query.getEndTime()).isBetween(beforeQuery, afterQuery);
    }

    @Test
    void pageOrdersShouldReturnEmptyWithoutSqlWhenRangeEndsBeforeFirstRegisteredNode() {
        NamedParameterJdbcTemplate jdbcTemplate = mock(NamedParameterJdbcTemplate.class);
        TransactionShardingProperties properties = new TransactionShardingProperties();
        properties.setPhysicalNodes(List.of("202603", "202604"));
        JdbcMerchantTransactionQueryService service = new JdbcMerchantTransactionQueryService(
                jdbcTemplate, new TransactionLogicalReadExecutor(), properties);
        TransactionPageQuery query = new TransactionPageQuery();
        query.setMerchantId("merchant-a");
        query.setBeginTime(LocalDateTime.of(2026, 4, 1, 0, 0));
        query.setEndTime(LocalDateTime.of(2026, 6, 30, 23, 59, 59));

        assertThat(service.pageOrders(query).getRecords()).isEmpty();

        verify(jdbcTemplate, never()).queryForObject(anyString(), any(MapSqlParameterSource.class), eq(Long.class));
    }

    @Test
    void pageOrdersShouldUseLogicalTableAndMandatoryMerchantPredicate() throws NoSuchMethodException {
        NamedParameterJdbcTemplate jdbcTemplate = mock(NamedParameterJdbcTemplate.class);
        JdbcMerchantTransactionQueryService service = new JdbcMerchantTransactionQueryService(jdbcTemplate);
        when(jdbcTemplate.queryForObject(anyString(), any(MapSqlParameterSource.class), eq(Long.class)))
                .thenReturn(0L);
        TransactionPageQuery query = new TransactionPageQuery();
        query.setMerchantId("merchant-a");
        query.setBeginTime(LocalDateTime.of(2026, 4, 1, 0, 0));
        query.setEndTime(LocalDateTime.of(2026, 7, 31, 23, 59));

        service.pageOrders(query);

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<MapSqlParameterSource> paramsCaptor = ArgumentCaptor.forClass(MapSqlParameterSource.class);
        verify(jdbcTemplate).queryForObject(sqlCaptor.capture(), paramsCaptor.capture(), eq(Long.class));
        assertThat(sqlCaptor.getValue()).contains("FROM transaction_order");
        assertThat(sqlCaptor.getValue()).doesNotContain("transaction_order_2026");
        assertThat(sqlCaptor.getValue()).contains("merchant_id = :merchantId");
        assertThat(sqlCaptor.getValue()).contains("transaction_date_time >= :beginTime");
        assertThat(paramsCaptor.getValue().getValue("merchantId")).isEqualTo("merchant-a");
        assertThat(JdbcMerchantTransactionQueryService.class.getAnnotation(DS.class)).isNull();
        assertThat(TransactionLogicalReadExecutor.class
                .getMethod("read", java.util.function.Supplier.class)
                .getAnnotation(DS.class).value()).isEqualTo(DataSourceName.TRANSACTION);
    }

    @Test
    void pageOrdersShouldApplyConfiguredResultRowBudget() {
        NamedParameterJdbcTemplate jdbcTemplate = mock(NamedParameterJdbcTemplate.class);
        TransactionShardingProperties properties = new TransactionShardingProperties();
        properties.getQueryBudget().setMaxResultRows(9);
        JdbcMerchantTransactionQueryService service = new JdbcMerchantTransactionQueryService(
                jdbcTemplate,
                new TransactionLogicalReadExecutor(),
                properties);
        when(jdbcTemplate.queryForObject(anyString(), any(MapSqlParameterSource.class), eq(Long.class)))
                .thenReturn(0L);
        TransactionPageQuery query = new TransactionPageQuery();
        query.setMerchantId("merchant-a");
        query.setPageSize(500);

        service.pageOrders(query);

        assertThat(query.getPageSize()).isEqualTo(9);
    }

    @Test
    @SuppressWarnings("unchecked")
    void detailShouldBindMerchantAndExactShardingTimeInFirstQuery() {
        NamedParameterJdbcTemplate jdbcTemplate = mock(NamedParameterJdbcTemplate.class);
        LocalDateTime transactionTime = LocalDateTime.of(2026, 7, 21, 19, 53, 50, 233_000_000);
        LocalDateTime rootTransactionTime = LocalDateTime.of(2026, 4, 10, 9, 15, 30);
        when(jdbcTemplate.query(anyString(), any(MapSqlParameterSource.class), any(RowMapper.class)))
                .thenReturn(Collections.emptyList());
        JdbcMerchantTransactionQueryService service = new JdbcMerchantTransactionQueryService(jdbcTemplate);

        assertThatThrownBy(() -> service.detail(
                "merchant-a", "transaction-a", transactionTime, rootTransactionTime))
                .isInstanceOf(RuntimeException.class);

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<MapSqlParameterSource> paramsCaptor = ArgumentCaptor.forClass(MapSqlParameterSource.class);
        verify(jdbcTemplate).query(sqlCaptor.capture(), paramsCaptor.capture(), any(RowMapper.class));
        assertThat(sqlCaptor.getValue()).contains("FROM transaction_operation");
        assertThat(sqlCaptor.getValue()).contains("merchant_id = :merchantId");
        assertThat(sqlCaptor.getValue()).contains("transaction_date_time = :transactionDateTime");
        assertThat(sqlCaptor.getValue()).doesNotContain("transactionDateTimeEnd");
        assertThat(paramsCaptor.getValue().getValue("merchantId")).isEqualTo("merchant-a");
        assertThat(paramsCaptor.getValue().getValue("transactionDateTime")).isEqualTo(transactionTime);
        assertThat(paramsCaptor.getValue().hasValue("transactionDateTimeEnd")).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void summaryShouldUseMerchantPredicateWithoutRequestingPageOrCount() {
        NamedParameterJdbcTemplate jdbcTemplate = mock(NamedParameterJdbcTemplate.class);
        JdbcMerchantTransactionQueryService service = new JdbcMerchantTransactionQueryService(jdbcTemplate);
        TransactionPageQuery query = new TransactionPageQuery();
        query.setMerchantId("merchant-a");
        query.setBeginTime(LocalDateTime.of(2026, 7, 1, 0, 0));
        query.setEndTime(LocalDateTime.of(2026, 7, 31, 23, 59));
        query.setPageNo(3);

        assertThat(service.summarizeOperations(query).getTotalCount()).isZero();

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<MapSqlParameterSource> params = ArgumentCaptor.forClass(MapSqlParameterSource.class);
        verify(jdbcTemplate, org.mockito.Mockito.times(2)).query(
                sql.capture(), params.capture(), any(RowMapper.class));
        assertThat(sql.getAllValues()).allSatisfy(statement ->
                assertThat(statement).contains("o.merchant_id = :merchantId", "GROUP BY").doesNotContain("LIMIT"));
        assertThat(params.getAllValues()).allSatisfy(values ->
                assertThat(values.getValue("merchantId")).isEqualTo("merchant-a"));
        verify(jdbcTemplate, never()).queryForObject(anyString(), any(MapSqlParameterSource.class), eq(Long.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void operationPageShouldLoadLifecycleOrdersOnceWithMerchantAndRegisteredNodeRange() {
        NamedParameterJdbcTemplate jdbcTemplate = mock(NamedParameterJdbcTemplate.class);
        LocalDateTime actionTime = LocalDateTime.of(2026, 7, 21, 19, 53, 50);
        LocalDateTime rootTime = LocalDateTime.of(2026, 4, 10, 9, 15, 30);
        TransactionOperationResponse firstOperation = operation("operation-a", "transaction-a", actionTime);
        TransactionOperationResponse secondOperation = operation("operation-b", "transaction-b", actionTime.plusSeconds(1));
        firstOperation.setAccessType("DIRECT_API");
        secondOperation.setAccessType("DIRECT_API");
        TransactionOrderResponse firstOrder = order("operation-a", rootTime);
        TransactionOrderResponse secondOrder = order("operation-b", rootTime.plusSeconds(1));
        when(jdbcTemplate.queryForObject(anyString(), any(MapSqlParameterSource.class), eq(Long.class)))
                .thenReturn(2L);
        when(jdbcTemplate.query(anyString(), any(MapSqlParameterSource.class), any(RowMapper.class)))
                .thenAnswer(invocation -> {
                    String sql = invocation.getArgument(0, String.class);
                    if (sql.contains("FROM transaction_operation o") && sql.contains("LIMIT :offset, :limit")) {
                        assertThat(sql).doesNotContain("SELECT o.*");
                        assertThat(sql).contains(
                                "transaction_rate", "settlement_currency", "settlement_amount",
                                "settlement_rate", "settlement_date", "settlement_batch_no",
                                "settlement_status");
                        return List.of(firstOperation, secondOperation);
                    }
                    if (sql.contains("FROM transaction_order")) {
                        return List.of(firstOrder, secondOrder);
                    }
                    return Collections.emptyList();
                });
        when(jdbcTemplate.queryForList(anyString(), any(MapSqlParameterSource.class), eq(String.class)))
                .thenAnswer(invocation -> invocation.getArgument(0, String.class).contains("payment_checkout_attempt")
                        ? List.of("transaction-a")
                        : Collections.emptyList());
        JdbcMerchantTransactionQueryService service = new JdbcMerchantTransactionQueryService(jdbcTemplate);
        TransactionPageQuery query = new TransactionPageQuery();
        query.setMerchantId("merchant-a");
        query.setBeginTime(LocalDateTime.of(2026, 7, 1, 0, 0));
        query.setEndTime(LocalDateTime.of(2026, 7, 31, 23, 59));

        var response = service.pageOperations(query);

        assertThat(response.getRecords())
                .extracting(TransactionOperationResponse::getRootTransactionDateTime)
                .containsExactly(rootTime, rootTime.plusSeconds(1));
        assertThat(response.getRecords())
                .extracting(TransactionOperationResponse::getAccessType)
                .containsExactly("HOSTED_CHECKOUT", "DIRECT_API");
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<MapSqlParameterSource> paramsCaptor = ArgumentCaptor.forClass(MapSqlParameterSource.class);
        verify(jdbcTemplate, atLeast(2)).query(
                sqlCaptor.capture(), paramsCaptor.capture(), any(RowMapper.class));
        assertThat(sqlCaptor.getAllValues()).noneMatch(sql -> sql.contains("GROUP BY"));
        List<Integer> lifecycleIndexes = new java.util.ArrayList<>();
        for (int index = 0; index < sqlCaptor.getAllValues().size(); index++) {
            String sql = sqlCaptor.getAllValues().get(index);
            if (sql.contains("FROM transaction_order")) {
                lifecycleIndexes.add(index);
                assertThat(sql).doesNotContain("SELECT *");
                assertThat(sql).contains(
                        "transaction_date_time", "settlement_currency", "settlement_amount",
                        "settlement_rate", "settlement_date", "settlement_batch_no",
                        "settlement_transaction_id", "settlement_transaction_date_time",
                        "settlement_status");
                assertThat(sql).contains("merchant_id = :merchantId");
                assertThat(sql).contains("operation_id IN (:operationIds)");
                assertThat(sql).contains("transaction_date_time >= :registeredNodeBegin");
                assertThat(sql).contains("transaction_date_time < :registeredNodeEnd");
                assertThat(paramsCaptor.getAllValues().get(index).getValue("merchantId"))
                        .isEqualTo("merchant-a");
            }
        }
        assertThat(lifecycleIndexes).hasSize(1);
    }

    /**
     * 新收银台交易已落库来源时，应直接映射为 Hosted Checkout。
     */
    @Test
    @SuppressWarnings("unchecked")
    void operationMapperShouldUsePersistedHostedCheckoutSource() throws Exception {
        NamedParameterJdbcTemplate jdbcTemplate = mock(NamedParameterJdbcTemplate.class);
        JdbcMerchantTransactionQueryService service = new JdbcMerchantTransactionQueryService(jdbcTemplate);
        ResultSet resultSet = mock(ResultSet.class);
        when(resultSet.getString("request_source")).thenReturn("HOSTED_CHECKOUT");
        RowMapper<TransactionOperationResponse> mapper =
                (RowMapper<TransactionOperationResponse>) ReflectionTestUtils.invokeMethod(service, "operationMapper");

        TransactionOperationResponse row = mapper.mapRow(resultSet, 0);

        assertThat(row.getAccessType()).isEqualTo("HOSTED_CHECKOUT");
    }

    /**
     * 商户查询只返回商户安全文案，不得暴露管理端可见的渠道码、渠道名或参考号。
     */
    @Test
    @SuppressWarnings("unchecked")
    void operationMapperShouldExposeOnlyMerchantAudienceMessage() throws Exception {
        NamedParameterJdbcTemplate jdbcTemplate = mock(NamedParameterJdbcTemplate.class);
        JdbcMerchantTransactionQueryService service = new JdbcMerchantTransactionQueryService(jdbcTemplate);
        ResultSet resultSet = mock(ResultSet.class);
        when(resultSet.getString("transaction_status")).thenReturn("FAILED");
        when(resultSet.getString("process_stage")).thenReturn("FINISHED");
        when(resultSet.getString("fail_reason_code")).thenReturn("CHANNEL_DECLINED");
        when(resultSet.getString("channel_code")).thenReturn("MPGS");
        when(resultSet.getString("channel_order_no")).thenReturn("REF-1");
        RowMapper<TransactionOperationResponse> mapper =
                (RowMapper<TransactionOperationResponse>) ReflectionTestUtils.invokeMethod(
                        service, "operationMapper");

        TransactionOperationResponse row = mapper.mapRow(resultSet, 0);

        assertThat(row.getMerchantResponseCode())
                .isEqualTo(OpenApiResultCode.CHANNEL_RETURNED_ERROR.getCode());
        assertThat(row.getMerchantResponseMessage())
                .isEqualTo("The transaction was declined by the issuer bank. Check the original order, "
                        + "then ask the payer to contact their bank or use another payment method when applicable.")
                .doesNotContain("MPGS", "05", "REF-1");
    }

    @Test
    @SuppressWarnings("unchecked")
    void operationMapperShouldExplainUnsupportedRefundWithoutChangingResultCode() throws Exception {
        Locale previousLocale = LocaleContextHolder.getLocale();
        try {
            LocaleContextHolder.setLocale(Locale.SIMPLIFIED_CHINESE);
            JdbcMerchantTransactionQueryService service = new JdbcMerchantTransactionQueryService(
                    mock(NamedParameterJdbcTemplate.class));
            ResultSet resultSet = mock(ResultSet.class);
            when(resultSet.getString("transaction_type")).thenReturn("REFUND");
            when(resultSet.getString("transaction_status")).thenReturn("FAILED");
            when(resultSet.getString("process_stage")).thenReturn("FINISHED");
            when(resultSet.getString("fail_reason_code")).thenReturn("CHANNEL_DECLINED");
            when(resultSet.getString("channel_response_code")).thenReturn("ORDER_NOT_REFUNDABLE");
            RowMapper<TransactionOperationResponse> mapper =
                    (RowMapper<TransactionOperationResponse>) ReflectionTestUtils.invokeMethod(service, "operationMapper");
            TransactionOperationResponse row = mapper.mapRow(resultSet, 0);
            assertThat(row.getMerchantResponseCode()).isEqualTo(OpenApiResultCode.CHANNEL_RETURNED_ERROR.getCode());
            assertThat(row.getMerchantResponseMessage()).isEqualTo("当前渠道不支持这笔交易的退款，请联系平台协助处理。")
                    .doesNotContain("ORDER_NOT_REFUNDABLE", "issuer");
        } finally {
            LocaleContextHolder.setLocale(previousLocale);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void orderEnrichmentShouldScopeEveryAuxiliaryQueryByMerchantAndShardingTime() {
        NamedParameterJdbcTemplate jdbcTemplate = mock(NamedParameterJdbcTemplate.class);
        LocalDateTime transactionTime = LocalDateTime.of(2026, 7, 21, 19, 53, 50, 123_000_000);
        com.scott.payment.merchant.dto.transaction.MerchantTransactionDTOs.TransactionOrderResponse row =
                new com.scott.payment.merchant.dto.transaction.MerchantTransactionDTOs.TransactionOrderResponse();
        row.setMerchantId("merchant-a");
        row.setTransactionDateTime(transactionTime);
        row.setOperationId("operation-a");
        row.setLatestTransactionId("transaction-a");
        row.setRootTransactionId("transaction-root-a");
        when(jdbcTemplate.queryForObject(anyString(), any(MapSqlParameterSource.class), eq(Long.class)))
                .thenReturn(1L);
        when(jdbcTemplate.query(anyString(), any(MapSqlParameterSource.class), any(RowMapper.class)))
                .thenAnswer(invocation -> invocation.<String>getArgument(0).contains("FROM transaction_order")
                        ? List.of(row)
                        : Collections.emptyList());
        JdbcMerchantTransactionQueryService service = new JdbcMerchantTransactionQueryService(jdbcTemplate);
        TransactionPageQuery query = new TransactionPageQuery();
        query.setMerchantId("merchant-a");
        query.setBeginTime(LocalDateTime.of(2026, 7, 1, 0, 0));
        query.setEndTime(LocalDateTime.of(2026, 7, 31, 23, 59));

        service.pageOrders(query);

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<MapSqlParameterSource> paramsCaptor = ArgumentCaptor.forClass(MapSqlParameterSource.class);
        verify(jdbcTemplate, atLeast(4)).query(
                sqlCaptor.capture(), paramsCaptor.capture(), any(RowMapper.class));
        List<String> sqlStatements = sqlCaptor.getAllValues();
        List<MapSqlParameterSource> parameterSets = paramsCaptor.getAllValues();
        for (int index = 0; index < sqlStatements.size(); index++) {
            String sql = sqlStatements.get(index);
            if (sql.contains("FROM transaction_payment_method_info p")) {
                assertThat(sql).contains("EXISTS", "o.merchant_id = :merchantId");
                assertThat(parameterSets.get(index).getValue("merchantId")).isEqualTo("merchant-a");
                assertThat(parameterSets.get(index).getValue("transactionDateTime")).isEqualTo(transactionTime);
            }
            if (sql.contains("FROM transaction_operation o") && sql.contains("LEFT JOIN")) {
                assertThat(sql).contains("o.merchant_id = :merchantId");
                assertThat(parameterSets.get(index).getValue("merchantId")).isEqualTo("merchant-a");
                assertThat(parameterSets.get(index).getValue("transactionDateTime")).isEqualTo(transactionTime);
            }
        }
        assertThat(sqlStatements.stream().filter(sql -> sql.contains("FROM transaction_payment_method_info p")))
                .hasSize(2);
        assertThat(sqlStatements.stream().filter(sql -> sql.contains("FROM transaction_operation o") && sql.contains("LEFT JOIN")))
                .hasSize(1);
    }

    @Test
    void shouldKeepRequestedAmountForRejectedAuthorization() {
        BigDecimal amount = JdbcMerchantTransactionQueryService.resolveCurrentAmount(
                "AUTHORIZATION",
                new BigDecimal("28.50"),
                BigDecimal.ZERO
        );

        assertThat(amount).isEqualByComparingTo("28.50");
    }

    /**
     * 商户失败详情必须使用英文安全兜底，不能暴露平台持久化的内部风控原因。
     */
    @Test
    void shouldNotExposePersistedRiskMessageToMerchant() {
        String message = JdbcMerchantTransactionQueryService.resolveMerchantResponseMessage(
                "FAILED",
                "Risk blocked"
        );

        assertThat(message).isEqualTo("The transaction did not complete. Check the details or contact support.");
    }

    /**
     * 渠道执行 token 只用于平台诊断，商户查询必须替换为英文安全兜底。
     */
    @Test
    void shouldReplaceInternalChannelFailureTokenWithCanonicalDeclineMessage() {
        String message = JdbcMerchantTransactionQueryService.resolveMerchantResponseMessage(
                "FAILED",
                "CHANNEL_REQUEST_FAILED"
        );

        assertThat(message).isEqualTo("The transaction did not complete. Check the details or contact support.");
    }

    private TransactionOperationResponse operation(String operationId,
                                                   String transactionId,
                                                   LocalDateTime transactionDateTime) {
        TransactionOperationResponse operation = new TransactionOperationResponse();
        operation.setMerchantId("merchant-a");
        operation.setOperationId(operationId);
        operation.setTransactionId(transactionId);
        operation.setTransactionDateTime(transactionDateTime);
        return operation;
    }

    private TransactionOrderResponse order(String operationId, LocalDateTime transactionDateTime) {
        TransactionOrderResponse order = new TransactionOrderResponse();
        order.setMerchantId("merchant-a");
        order.setOperationId(operationId);
        order.setTransactionDateTime(transactionDateTime);
        return order;
    }

}
