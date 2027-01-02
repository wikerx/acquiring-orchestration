package com.scott.payment.job.exchange.service.impl;

import com.scott.payment.job.dto.exchange.ExchangeRateFetchDTOs.ExchangeRateFetchRequest;
import com.scott.payment.job.dto.exchange.ExchangeRateFetchDTOs.ExchangeRateFetchResult;
import com.scott.payment.job.dto.exchange.ExchangeRateFetchDTOs.RawRateItem;
import com.scott.payment.job.entity.exchange.ExchangeJobEntities.ExchangeBusinessRateDO;
import com.scott.payment.job.entity.exchange.ExchangeJobEntities.ExchangeRateRuleDO;
import com.scott.payment.job.entity.exchange.ExchangeJobEntities.ExchangeRateFetchLogDO;
import com.scott.payment.job.entity.exchange.ExchangeJobEntities.ExchangeRateSourceDO;
import com.scott.payment.job.entity.exchange.ExchangeJobEntities.ExchangeRawRateDO;
import com.scott.payment.job.exchange.provider.ExchangeRateProvider;
import com.scott.payment.job.exchange.provider.ExchangeRateProviderRegistry;
import com.scott.payment.job.mapper.ExchangeJobBusinessRateMapper;
import com.scott.payment.job.mapper.ExchangeJobRateRuleMapper;
import com.scott.payment.job.mapper.ExchangeJobRateSourceMapper;
import com.scott.payment.job.mapper.ExchangeJobRawRateMapper;
import com.scott.payment.job.mapper.ExchangeRateFetchLogMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 汇率汇率fetch服务实现，位于 调度任务服务，执行该业务的规则校验和数据读写，并保持现有事务与异常边界。
 */
@ExtendWith(MockitoExtension.class)
class ExchangeRateFetchServiceImplTest {

    @Mock
    private ExchangeJobRateSourceMapper sourceMapper;
    @Mock
    private ExchangeJobRawRateMapper rawRateMapper;
    @Mock
    private ExchangeJobRateRuleMapper ruleMapper;
    @Mock
    private ExchangeJobBusinessRateMapper businessRateMapper;
    @Mock
    private ExchangeRateFetchLogMapper fetchLogMapper;

    private ExchangeRateFetchServiceImpl service;
    private JdbcTemplate db;

    @BeforeEach
    void setUp() {
        ExchangeRateProviderRegistry providerRegistry = new ExchangeRateProviderRegistry(List.of(new SingleUsdProvider()));
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:batch_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        db = new JdbcTemplate(dataSource);
        db.execute("CREATE TABLE batch_probe(value_name VARCHAR(32))");
        when(fetchLogMapper.insert(any(ExchangeRateFetchLogDO.class)))
                .thenAnswer(call -> db.update("INSERT INTO batch_probe VALUES (?)",
                        call.getArgument(0, ExchangeRateFetchLogDO.class).getFetchStatus()));
        service = new ExchangeRateFetchServiceImpl(
                sourceMapper,
                rawRateMapper,
                ruleMapper,
                businessRateMapper,
                fetchLogMapper,
                providerRegistry,
                new DataSourceTransactionManager(dataSource)
        );
    }

    @Test
    void shouldGenerateBusinessRateWhenBocRawRateMatchesAllCurrencyRule() {
        when(sourceMapper.selectOne(any())).thenReturn(source());
        when(rawRateMapper.selectCount(any())).thenReturn(0L);
        when(rawRateMapper.insert(any(ExchangeRawRateDO.class))).thenReturn(1);
        when(ruleMapper.selectList(any())).thenReturn(List.of(transactionRule()));
        when(businessRateMapper.selectList(any())).thenReturn(List.of());
        when(businessRateMapper.insert(any(ExchangeBusinessRateDO.class))).thenReturn(1);

        ExchangeRateFetchResult result = service.fetch(new ExchangeRateFetchRequest(), null);

        assertThat(result.getFetchStatus()).isEqualTo("SUCCESS");
        assertThat(result.getSuccessCount()).isEqualTo(1);
        ArgumentCaptor<ExchangeBusinessRateDO> captor = ArgumentCaptor.forClass(ExchangeBusinessRateDO.class);
        verify(businessRateMapper).insert(captor.capture());
        ExchangeBusinessRateDO businessRate = captor.getValue();
        assertThat(businessRate.getRateType()).isEqualTo("TRANSACTION_RATE");
        assertThat(businessRate.getSourceCode()).isEqualTo("BOC");
        assertThat(businessRate.getBaseCurrency()).isEqualTo("USD");
        assertThat(businessRate.getQuoteCurrency()).isEqualTo("CNY");
        assertThat(businessRate.getOriginalRate()).isEqualByComparingTo("7.186500000000");
        assertThat(businessRate.getFinalRate()).isEqualByComparingTo("7.19368650");
        assertThat(businessRate.getGenerateMethod()).isEqualTo("AUTO");
        assertThat(businessRate.getRateStatus()).isEqualTo("ENABLED");
    }

    @Test
    void shouldDescribeZeroAdjustmentWhenNoneRuleHasNullAdjustValue() {
        ExchangeRateRuleDO rule = transactionRule();
        rule.setAdjustDirection("NONE");
        rule.setAdjustValue(null);
        when(sourceMapper.selectOne(any())).thenReturn(source());
        when(rawRateMapper.selectCount(any())).thenReturn(0L);
        when(rawRateMapper.insert(any(ExchangeRawRateDO.class))).thenReturn(1);
        when(ruleMapper.selectList(any())).thenReturn(List.of(rule));
        when(businessRateMapper.selectList(any())).thenReturn(List.of());
        when(businessRateMapper.insert(any(ExchangeBusinessRateDO.class))).thenReturn(1);

        ExchangeRateFetchResult result = service.fetch(new ExchangeRateFetchRequest(), null);

        assertThat(result.getFetchStatus()).isEqualTo("SUCCESS");
        ArgumentCaptor<ExchangeBusinessRateDO> captor = ArgumentCaptor.forClass(ExchangeBusinessRateDO.class);
        verify(businessRateMapper).insert(captor.capture());
        ExchangeBusinessRateDO businessRate = captor.getValue();
        assertThat(businessRate.getFinalRate()).isEqualByComparingTo("7.18650000");
        assertThat(businessRate.getAdjustDescription()).contains("NONE 0 BP");
    }

    @Test
    void shouldNotGenerateBusinessRateWhenDuplicatedRawRateAlreadyHasGeneratedRate() {
        when(sourceMapper.selectOne(any())).thenReturn(source());
        when(rawRateMapper.selectCount(any())).thenReturn(1L);
        when(rawRateMapper.selectOne(any())).thenReturn(rawRate());
        when(ruleMapper.selectList(any())).thenReturn(List.of(transactionRule()));
        when(businessRateMapper.selectCount(any())).thenReturn(1L);

        ExchangeRateFetchResult result = service.fetch(new ExchangeRateFetchRequest(), null);

        assertThat(result.getFetchStatus()).isEqualTo("SUCCESS");
        assertThat(result.getDuplicateCount()).isEqualTo(1);
        verify(rawRateMapper, never()).insert(any(ExchangeRawRateDO.class));
        verify(businessRateMapper, never()).insert(any(ExchangeBusinessRateDO.class));
    }

    @Test
    void shouldBackfillBusinessRateWhenDuplicatedRawRateHasNoGeneratedRate() {
        when(sourceMapper.selectOne(any())).thenReturn(source());
        when(rawRateMapper.selectCount(any())).thenReturn(1L);
        when(rawRateMapper.selectOne(any())).thenReturn(rawRate());
        when(ruleMapper.selectList(any())).thenReturn(List.of(transactionRule()));
        when(businessRateMapper.selectCount(any())).thenReturn(0L);
        when(businessRateMapper.selectList(any())).thenReturn(List.of());
        when(businessRateMapper.insert(any(ExchangeBusinessRateDO.class))).thenReturn(1);

        ExchangeRateFetchResult result = service.fetch(new ExchangeRateFetchRequest(), null);

        assertThat(result.getFetchStatus()).isEqualTo("SUCCESS");
        assertThat(result.getDuplicateCount()).isEqualTo(1);
        ArgumentCaptor<ExchangeBusinessRateDO> captor = ArgumentCaptor.forClass(ExchangeBusinessRateDO.class);
        verify(businessRateMapper).insert(captor.capture());
        assertThat(captor.getValue().getFinalRate()).isEqualByComparingTo("7.19368650");
    }

    @Test
    void shouldUseRuleStartTimeWhenRuleIsCreatedAfterRawRatePublishTime() {
        ExchangeRateRuleDO rule = transactionRule();
        rule.setEffectiveStartTime(LocalDateTime.of(2026, 7, 3, 10, 31));
        when(sourceMapper.selectOne(any())).thenReturn(source());
        when(rawRateMapper.selectCount(any())).thenReturn(0L);
        when(rawRateMapper.insert(any(ExchangeRawRateDO.class))).thenReturn(1);
        when(ruleMapper.selectList(any())).thenReturn(List.of(rule));
        when(businessRateMapper.selectList(any())).thenReturn(List.of());
        when(businessRateMapper.insert(any(ExchangeBusinessRateDO.class))).thenReturn(1);

        service.fetch(new ExchangeRateFetchRequest(), null);

        ArgumentCaptor<ExchangeBusinessRateDO> captor = ArgumentCaptor.forClass(ExchangeBusinessRateDO.class);
        verify(businessRateMapper).insert(captor.capture());
        assertThat(captor.getValue().getEffectiveTime()).isEqualTo("2026-07-03T10:31:00");
    }

    @Test
    void dryRunDoesNotBackfillDuplicateRawRate() {
        when(sourceMapper.selectOne(any())).thenReturn(source());
        when(rawRateMapper.selectCount(any())).thenReturn(1L);
        ExchangeRateFetchRequest request = new ExchangeRateFetchRequest();
        request.setDryRun(true);

        assertThat(service.fetch(request, null).getDuplicateCount()).isEqualTo(1);
        verify(rawRateMapper, never()).selectOne(any());
        verify(businessRateMapper, never()).insert(any(ExchangeBusinessRateDO.class));
    }

    @Test
    void rollbackRestoresOldQuoteAndKeepsFailureAudit() {
        db.update("INSERT INTO batch_probe VALUES ('old')");
        when(sourceMapper.selectOne(any())).thenReturn(source());
        when(rawRateMapper.selectCount(any())).thenReturn(0L);
        when(rawRateMapper.insert(any(ExchangeRawRateDO.class)))
                .thenAnswer(call -> db.update("INSERT INTO batch_probe VALUES ('raw')"));
        when(ruleMapper.selectList(any())).thenReturn(List.of(transactionRule()));
        when(businessRateMapper.selectList(any())).thenReturn(List.of(new ExchangeBusinessRateDO()));
        when(businessRateMapper.updateById(any(ExchangeBusinessRateDO.class)))
                .thenAnswer(call -> db.update("DELETE FROM batch_probe WHERE value_name='old'"));
        when(businessRateMapper.insert(any(ExchangeBusinessRateDO.class)))
                .thenThrow(new IllegalStateException("private upstream detail"));

        var result = service.fetch(new ExchangeRateFetchRequest(), null);

        assertThat(result.getFetchStatus()).isEqualTo("FAILED");
        assertThat(result.getSuccessCount()).isZero();
        assertThat(result.getErrorMessage()).isEqualTo("IllegalStateException");
        assertThat(db.queryForList("SELECT value_name FROM batch_probe", String.class))
                .containsExactlyInAnyOrder("old", "FAILED");
    }

    @Test
    void missingWriteCannotReportBatchSuccess() {
        when(sourceMapper.selectOne(any())).thenReturn(source());
        when(rawRateMapper.insert(any(ExchangeRawRateDO.class))).thenReturn(1);
        when(ruleMapper.selectList(any())).thenReturn(List.of(transactionRule()));
        when(businessRateMapper.insert(any(ExchangeBusinessRateDO.class))).thenReturn(0);
        var result = service.fetch(new ExchangeRateFetchRequest(), null);
        assertThat(result.getFetchStatus()).isEqualTo("FAILED");
        assertThat(result.getSuccessCount()).isZero();
    }

    @Test
    void dryRunDoesNotCreateRawOrBusinessQuotes() {
        when(sourceMapper.selectOne(any())).thenReturn(source());
        var request = new ExchangeRateFetchRequest();
        request.setDryRun(true);
        assertThat(service.fetch(request, null).getFetchStatus()).isEqualTo("SUCCESS");
        verify(rawRateMapper, never()).insert(any(ExchangeRawRateDO.class));
        verify(businessRateMapper, never()).insert(any(ExchangeBusinessRateDO.class));
        verify(businessRateMapper, never()).updateById(any(ExchangeBusinessRateDO.class));
    }

    @Test
    void staleSourceCannotPublishRates() {
        var changed = source();
        changed.setUpdateTime(LocalDateTime.now());
        when(sourceMapper.selectOne(any())).thenReturn(source(), changed);
        assertThat(service.fetch(new ExchangeRateFetchRequest(), null).getFetchStatus()).isEqualTo("FAILED");
        verify(rawRateMapper, never()).insert(any(ExchangeRawRateDO.class));
    }

    private ExchangeRateSourceDO source() {
        ExchangeRateSourceDO source = new ExchangeRateSourceDO();
        source.setId(1L);
        source.setSourceType("WEB");
        source.setSourceCode("BOC");
        source.setSourceStatus(1);
        source.setRequestUrl("https://www.boc.cn/sourcedb/whpj/");
        source.setDeleted(0L);
        return source;
    }

    private ExchangeRateRuleDO transactionRule() {
        ExchangeRateRuleDO rule = new ExchangeRateRuleDO();
        rule.setId(10L);
        rule.setRateType("TRANSACTION_RATE");
        rule.setSourceCode("BOC");
        rule.setBaseCurrency("ALL");
        rule.setQuoteCurrency("ALL");
        rule.setRateField("SPOT_BUY_RATE");
        rule.setAdjustDirection("UP");
        rule.setAdjustMethod("BP");
        rule.setAdjustValue(new BigDecimal("10"));
        rule.setDecimalScale(8);
        rule.setRoundingMode("ROUND_HALF_UP");
        rule.setPriority(100);
        rule.setRuleStatus(1);
        rule.setDeleted(0L);
        return rule;
    }

    private ExchangeRawRateDO rawRate() {
        ExchangeRawRateDO rawRate = new ExchangeRawRateDO();
        rawRate.setId(100L);
        rawRate.setSourceCode("BOC");
        rawRate.setBaseCurrency("USD");
        rawRate.setQuoteCurrency("CNY");
        rawRate.setSpotBuyRate(new BigDecimal("7.186500000000"));
        rawRate.setPublishTime(LocalDateTime.of(2026, 7, 3, 10, 30));
        rawRate.setEffectiveTime(LocalDateTime.of(2026, 7, 3, 10, 30));
        rawRate.setRateStatus("ENABLED");
        rawRate.setDeleted(0L);
        return rawRate;
    }

    /**
     * 固定返回一条中行美元报价，避免测试访问外部网络。
     */
    private static class SingleUsdProvider implements ExchangeRateProvider {

        /**
         * 返回固定数据源编码，使抓取服务选择本测试专用的中行报价提供器。
         */
        @Override
        public String sourceCode() {
            return "BOC";
        }

        /**
         * 返回一条固定美元兑人民币报价，隔离外部汇率接口并稳定精度断言。
         */
        @Override
        public List<RawRateItem> fetch(ExchangeRateSourceDO source) {
            RawRateItem item = new RawRateItem();
            item.setSourceCurrencyName("美元");
            item.setBaseCurrency("USD");
            item.setQuoteCurrency("CNY");
            item.setSpotBuyRate(new BigDecimal("7.186500000000"));
            item.setPublishTime(LocalDateTime.of(2026, 7, 3, 10, 30));
            return List.of(item);
        }
    }
}
