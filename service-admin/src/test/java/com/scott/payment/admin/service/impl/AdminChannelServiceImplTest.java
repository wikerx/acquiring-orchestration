package com.scott.payment.admin.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.scott.payment.component.db.iso.entity.IsoCountryDO;
import com.scott.payment.component.db.iso.mapper.IsoCountryMapper;
import com.scott.payment.admin.dto.channel.ChannelDTOs.CapabilityResponse;
import com.scott.payment.admin.dto.channel.ChannelDTOs.CapabilitySaveRequest;
import com.scott.payment.admin.dto.channel.ChannelDTOs.ChannelInfoSaveRequest;
import com.scott.payment.admin.dto.channel.ChannelDTOs.ChannelMidConfigResponse;
import com.scott.payment.admin.dto.channel.ChannelDTOs.ChannelMidConfigSaveRequest;
import com.scott.payment.admin.dto.channel.ChannelDTOs.LimitBatchSaveRequest;
import com.scott.payment.admin.dto.channel.ChannelDTOs.LimitResponse;
import com.scott.payment.admin.dto.channel.ChannelDTOs.LimitSaveRequest;
import com.scott.payment.admin.dto.channel.ChannelDTOs.MerchantChannelMidBindingResponse;
import com.scott.payment.admin.dto.channel.ChannelDTOs.MerchantChannelMidBindingSaveRequest;
import com.scott.payment.admin.entity.channel.ChannelEntities.ChannelCapabilityCardBrandDO;
import com.scott.payment.admin.entity.channel.ChannelEntities.ChannelCapabilityCurrencyDO;
import com.scott.payment.admin.entity.channel.ChannelEntities.ChannelInfoDO;
import com.scott.payment.admin.entity.channel.ChannelEntities.ChannelLimitRuleDO;
import com.scott.payment.admin.entity.channel.ChannelEntities.ChannelMetadataSchemaDO;
import com.scott.payment.admin.entity.channel.ChannelEntities.ChannelMidConfigDO;
import com.scott.payment.admin.entity.channel.ChannelEntities.ChannelPaymentCapabilityDO;
import com.scott.payment.admin.entity.channel.ChannelEntities.MerchantChannelMidBindingDO;
import com.scott.payment.admin.mapper.ChannelCapabilityCardBrandMapper;
import com.scott.payment.admin.mapper.ChannelCapabilityCurrencyMapper;
import com.scott.payment.admin.mapper.ChannelInfoMapper;
import com.scott.payment.admin.mapper.ChannelLimitRuleMapper;
import com.scott.payment.admin.mapper.ChannelMetadataSchemaMapper;
import com.scott.payment.admin.mapper.ChannelMidConfigMapper;
import com.scott.payment.admin.mapper.ChannelPaymentCapabilityMapper;
import com.scott.payment.admin.mapper.MerchantChannelMidBindingMapper;
import com.scott.payment.admin.mapper.SysDictDataMapper;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.core.cache.PaymentCacheNames;
import com.scott.payment.component.db.cache.service.ManagedCacheInvalidationCoordinator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.apache.ibatis.builder.MapperBuilderAssistant;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.inOrder;

/**
 * admin渠道服务实现，位于 运营后台服务，执行该业务的规则校验和数据读写，并保持现有事务与异常边界。
 */
@ExtendWith(MockitoExtension.class)
class AdminChannelServiceImplTest {

    @Mock
    private ChannelInfoMapper channelInfoMapper;
    /**
     * 渠道 MID 参数模板数据访问对象。
     */
    @Mock
    private ChannelMetadataSchemaMapper metadataSchemaMapper;
    @Mock
    private ChannelPaymentCapabilityMapper capabilityMapper;
    /**
     * 收单支付币种字段，通常使用 ISO 4217 三位字母代码，不能为空时由上层校验。
     */
    @Mock
    private ChannelCapabilityCurrencyMapper capabilityCurrencyMapper;
    @Mock
    private ChannelCapabilityCardBrandMapper capabilityCardBrandMapper;
    @Mock
    private ChannelLimitRuleMapper limitRuleMapper;
    /**
     * 渠道真实 MID 配置数据访问对象，用于验证 MID 配置新增、更新和重复校验。
     */
    @Mock
    private ChannelMidConfigMapper midConfigMapper;
    /**
     * 商户与渠道 MID 绑定关系数据访问对象，用于验证绑定新增和重复校验。
     */
    @Mock
    private MerchantChannelMidBindingMapper midBindingMapper;
    @Mock
    private SysDictDataMapper dictDataMapper;

    /**
     * 商户路由永久快照可靠失效协调器。
     */
    @Mock
    private ManagedCacheInvalidationCoordinator cacheInvalidationCoordinator;

    @Mock
    private IsoCountryMapper isoCountryMapper;

    private AdminChannelServiceImpl service;

    @BeforeEach
    void setUp() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), "admin-channel-test"),
                ChannelCapabilityCurrencyDO.class);
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), "admin-channel-country-test"),
                IsoCountryDO.class);
        service = new AdminChannelServiceImpl(
                channelInfoMapper,
                metadataSchemaMapper,
                capabilityMapper,
                capabilityCurrencyMapper,
                capabilityCardBrandMapper,
                limitRuleMapper,
                midConfigMapper,
                midBindingMapper,
                dictDataMapper,
                cacheInvalidationCoordinator,
                new AcquiringMidCapabilityProjection(capabilityMapper, capabilityCurrencyMapper, capabilityCardBrandMapper),
                isoCountryMapper
        );
    }

    /**
     * 删除渠道限额前必须先登记该渠道全部绑定商户的路由快照失效。
     */
    @Test
    void shouldPrepareMerchantRouteInvalidationBeforeDeletingLimit() {
        when(limitRuleMapper.selectOne(any())).thenReturn(existingLimit("SINGLE_MAX", "100.00"));
        when(midConfigMapper.selectList(any())).thenReturn(List.of(enabledMid()));
        MerchantChannelMidBindingDO binding = new MerchantChannelMidBindingDO();
        binding.setMerchantId("200001");
        binding.setMidConfigId(501L);
        binding.setDeleted(0L);
        when(midBindingMapper.selectList(any())).thenReturn(List.of(binding));

        service.deleteLimit(301L);

        org.mockito.InOrder mutationOrder = inOrder(cacheInvalidationCoordinator, limitRuleMapper);
        mutationOrder.verify(cacheInvalidationCoordinator)
                .prepare(PaymentCacheNames.MERCHANT_ROUTE, "200001");
        mutationOrder.verify(limitRuleMapper).updateById(any(ChannelLimitRuleDO.class));
    }

    @Test
    void shouldMapSupport3dsFieldsToDatabaseColumn() throws NoSuchFieldException {
        assertThat(ChannelInfoDO.class.getDeclaredField("support3ds")
                .getAnnotation(TableField.class)
                .value()).isEqualTo("support_3ds");
        assertThat(ChannelPaymentCapabilityDO.class.getDeclaredField("support3ds")
                .getAnnotation(TableField.class)
                .value()).isEqualTo("support_3ds");
        assertThat(ChannelPaymentCapabilityDO.class.getDeclaredField("supportIncrementalAuthorization")
                .getAnnotation(TableField.class)
                .value()).isEqualTo("support_incremental_authorization");
    }

    @Test
    void shouldRejectDuplicateChannelCode() {
        when(channelInfoMapper.selectCount(any())).thenReturn(1L);

        assertThatThrownBy(() -> service.createChannel(channelRequest()))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("渠道编码已存在");
    }

    @Test
    void shouldRejectChannelDefaultRequestUrlWithoutHttpScheme() {
        when(channelInfoMapper.selectCount(any())).thenReturn(0L);
        ChannelInfoSaveRequest request = channelRequest();
        request.setDefaultRequestUrl("ftp://api.channel.test");

        assertThatThrownBy(() -> service.createChannel(request))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("默认请求地址必须以 http:// 或 https:// 开头");
    }

    @Test
    void shouldCreateOneCapabilityPerCardBrand() {
        when(channelInfoMapper.selectOne(any())).thenReturn(enabledChannel());
        when(dictDataMapper.selectCount(any())).thenReturn(1L);
        when(capabilityMapper.selectCount(any())).thenReturn(0L);
        when(capabilityMapper.insert(any(ChannelPaymentCapabilityDO.class))).thenAnswer(invocation -> {
            ChannelPaymentCapabilityDO row = invocation.getArgument(0);
            row.setId("VISA".equals(row.getCardBrand()) ? 101L : 102L);
            return 1;
        });
        when(capabilityCurrencyMapper.selectList(any()))
                .thenReturn(List.of(), List.of(), List.of(currency("USD")));

        CapabilityResponse response = service.createCapability(bankCardCapabilityRequest(List.of("visa", "mastercard")));

        assertThat(response.getPaymentMethod()).isEqualTo("BANK_CARD");
        assertThat(response.getTransactionType()).isEqualTo("PAYMENT,AUTHORIZATION");
        assertThat(response.getTransactionTypes()).containsExactly("PAYMENT", "AUTHORIZATION");
        assertThat(response.getSupportIncrementalAuthorization()).isEqualTo(1);
        assertThat(response.getCardBrands()).containsExactly("VISA");
        assertThat(response.getCurrencyCodes()).containsExactly("USD");
        assertThat(response.getDefaultTransactionCurrency()).isEqualTo("USD");
        ArgumentCaptor<ChannelPaymentCapabilityDO> capabilityCaptor =
                ArgumentCaptor.forClass(ChannelPaymentCapabilityDO.class);
        verify(capabilityMapper, times(2)).insert(capabilityCaptor.capture());
        assertThat(capabilityCaptor.getAllValues()).extracting(ChannelPaymentCapabilityDO::getCardBrand)
                .containsExactly("VISA", "MASTERCARD");
        assertThat(capabilityCaptor.getAllValues()).extracting(ChannelPaymentCapabilityDO::getDefaultTransactionCurrency)
                .containsOnly("USD");
        verify(capabilityCardBrandMapper, times(2)).insert(any(ChannelCapabilityCardBrandDO.class));
    }

    @Test
    void shouldCreateOneCapabilityRowPerSelectedPaymentMethod() {
        when(channelInfoMapper.selectOne(any())).thenReturn(enabledChannel());
        when(dictDataMapper.selectCount(any())).thenReturn(1L);
        when(capabilityMapper.selectCount(any())).thenReturn(0L);
        int[] nextId = {100};
        when(capabilityMapper.insert(any(ChannelPaymentCapabilityDO.class))).thenAnswer(invocation -> {
            ChannelPaymentCapabilityDO row = invocation.getArgument(0);
            row.setId((long) ++nextId[0]);
            return 1;
        });
        when(capabilityCurrencyMapper.selectList(any())).thenReturn(List.of());
        when(capabilityCardBrandMapper.selectList(any())).thenReturn(List.of());

        CapabilitySaveRequest request = bankCardCapabilityRequest(List.of("VISA"));
        request.setPaymentMethods(List.of("BANK_CARD", "PAYPAL", "PAYPAL"));

        service.createCapability(request);

        ArgumentCaptor<ChannelPaymentCapabilityDO> captor = ArgumentCaptor.forClass(ChannelPaymentCapabilityDO.class);
        verify(capabilityMapper, times(2)).insert(captor.capture());
        assertThat(captor.getAllValues()).extracting(ChannelPaymentCapabilityDO::getPaymentMethod)
                .containsExactly("BANK_CARD", "PAYPAL");
        verify(capabilityCardBrandMapper, times(1)).insert(any(ChannelCapabilityCardBrandDO.class));
    }

    @Test
    void shouldCreatePayoutCapabilityWithPayoutTransactionTypes() {
        when(channelInfoMapper.selectOne(any())).thenReturn(enabledChannel());
        when(dictDataMapper.selectCount(any())).thenReturn(1L);
        when(capabilityMapper.selectCount(any())).thenReturn(0L);
        when(capabilityMapper.insert(any(ChannelPaymentCapabilityDO.class))).thenAnswer(invocation -> {
            ChannelPaymentCapabilityDO row = invocation.getArgument(0);
            row.setId(102L);
            return 1;
        });
        when(capabilityCurrencyMapper.selectList(any())).thenReturn(List.of());

        CapabilityResponse response = service.createCapability(payoutCapabilityRequest());

        assertThat(response.getTransactionType()).isEqualTo("PAYOUT,CANCEL");
        assertThat(response.getTransactionTypes()).containsExactly("PAYOUT", "CANCEL");
    }

    @Test
    void shouldRejectDefaultTransactionCurrencyOutsideAllowedCurrencies() {
        when(channelInfoMapper.selectOne(any())).thenReturn(enabledChannel());
        when(dictDataMapper.selectCount(any())).thenReturn(1L);
        CapabilitySaveRequest request = bankCardCapabilityRequest(List.of("VISA"));
        request.setCurrencyCodes(List.of("USD", "EUR"));
        request.setDefaultTransactionCurrency("JPY");

        assertThatThrownBy(() -> service.createCapability(request))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("默认交易币种必须属于允许币种");
    }

    @Test
    void shouldInvalidateMerchantRouteBeforeUpdatingDefaultTransactionCurrency() {
        ChannelPaymentCapabilityDO existing = enabledCapability();
        existing.setCardBrand("VISA");
        existing.setDefaultTransactionCurrency("EUR");
        when(capabilityMapper.selectOne(any())).thenReturn(existing);
        when(channelInfoMapper.selectOne(any())).thenReturn(enabledChannel());
        when(dictDataMapper.selectCount(any())).thenReturn(1L);
        when(capabilityMapper.selectCount(any())).thenReturn(0L);
        when(midConfigMapper.selectList(any())).thenReturn(List.of(enabledMid()));
        MerchantChannelMidBindingDO binding = new MerchantChannelMidBindingDO();
        binding.setMerchantId("200001");
        binding.setMidConfigId(501L);
        binding.setDeleted(0L);
        when(midBindingMapper.selectList(any())).thenReturn(List.of(binding));
        when(capabilityCurrencyMapper.selectList(any()))
                .thenReturn(List.of(currency("EUR")))
                .thenReturn(List.of(currency("USD")));
        CapabilitySaveRequest request = bankCardCapabilityRequest(List.of("VISA"));
        request.setAllowedCountryScope("usa");
        request.setCapabilityStatus(0);
        when(isoCountryMapper.selectCount(any())).thenReturn(1L);

        CapabilityResponse response = service.updateCapability(101L, request);

        assertThat(response.getDefaultTransactionCurrency()).isEqualTo("USD");
        assertThat(response.getAllowedCountryScope()).isEqualTo("USA");
        assertThat(response.getCapabilityStatus()).isZero();
        assertThat(response.getCardBrands()).containsExactly("VISA");
        verify(capabilityMapper, times(1)).updateById(any(ChannelPaymentCapabilityDO.class));
        verify(capabilityCardBrandMapper, never()).updateById(any(ChannelCapabilityCardBrandDO.class));
        org.mockito.InOrder mutationOrder = inOrder(cacheInvalidationCoordinator, capabilityMapper);
        mutationOrder.verify(cacheInvalidationCoordinator)
                .prepare(PaymentCacheNames.MERCHANT_ROUTE, "200001");
        mutationOrder.verify(capabilityMapper).updateById(any(ChannelPaymentCapabilityDO.class));
    }

    /**
     * 编辑支付能力后，已有 MID 应立即获得所选支付方式对应的最新交易类型。
     **/
    @Test
    void shouldSynchronizeMidTransactionTypesAfterUpdatingCapability() {
        ChannelPaymentCapabilityDO existing = enabledCapability();
        existing.setCardBrand("VISA");
        ChannelMidConfigDO mid = enabledMid();
        mid.setPaymentMethodScope("BANK_CARD");
        mid.setTransactionTypeScope("PAYMENT,REFUND");
        when(capabilityMapper.selectOne(any())).thenReturn(existing);
        when(channelInfoMapper.selectOne(any())).thenReturn(enabledChannel());
        when(dictDataMapper.selectCount(any())).thenReturn(1L);
        when(capabilityMapper.selectCount(any())).thenReturn(0L);
        when(midConfigMapper.selectList(any())).thenReturn(List.of(mid));
        when(capabilityMapper.selectList(any())).thenAnswer(invocation -> List.of(existing));
        when(capabilityCurrencyMapper.selectList(any())).thenReturn(List.of(currency("USD")));
        CapabilitySaveRequest request = bankCardCapabilityRequest(List.of("VISA"));
        request.setTransactionTypes(List.of("PAYMENT", "REFUND", "AUTHORIZATION", "CAPTURE"));

        service.updateCapability(101L, request);

        ArgumentCaptor<ChannelMidConfigDO> captor = ArgumentCaptor.forClass(ChannelMidConfigDO.class);
        verify(midConfigMapper).updateById(captor.capture());
        assertThat(captor.getValue().getId()).isEqualTo(501L);
        assertThat(captor.getValue().getTransactionTypeScope())
                .isEqualTo("PAYMENT,REFUND,AUTHORIZATION,CAPTURE");
        assertThat(captor.getValue().getPaymentMethodScope()).isNull();
    }

    /**
     * 停用某项支付能力时，只移除该支付方式贡献的交易类型；其他已选支付方式继续生效。
     **/
    @Test
    void shouldRecalculateEachMidScopeAfterDisablingCapability() {
        ChannelPaymentCapabilityDO bankCard = enabledCapability();
        ChannelPaymentCapabilityDO paypal = paypalCapability();
        paypal.setId(102L);
        paypal.setTransactionType("PAYMENT,REFUND");
        ChannelMidConfigDO multiMethodMid = enabledMid();
        multiMethodMid.setPaymentMethodScope("BANK_CARD,PAYPAL");
        multiMethodMid.setTransactionTypeScope("PAYMENT,REFUND,AUTHORIZATION");
        ChannelMidConfigDO bankCardOnlyMid = enabledMid();
        bankCardOnlyMid.setId(502L);
        bankCardOnlyMid.setPaymentMethodScope("BANK_CARD");
        bankCardOnlyMid.setTransactionTypeScope("PAYMENT,AUTHORIZATION");
        when(capabilityMapper.selectOne(any())).thenReturn(bankCard);
        when(channelInfoMapper.selectOne(any())).thenReturn(enabledChannel());
        when(midConfigMapper.selectList(any())).thenReturn(List.of(multiMethodMid, bankCardOnlyMid));
        when(capabilityMapper.selectList(any())).thenReturn(List.of(paypal));
        when(capabilityCurrencyMapper.selectList(any())).thenReturn(List.of(currency("USD")));
        when(capabilityCardBrandMapper.selectList(any())).thenReturn(List.of(cardBrand("VISA", 1)));

        service.updateCapabilityStatus(101L, 0);

        ArgumentCaptor<ChannelMidConfigDO> captor = ArgumentCaptor.forClass(ChannelMidConfigDO.class);
        verify(midConfigMapper, times(2)).updateById(captor.capture());
        assertThat(captor.getAllValues())
                .extracting(ChannelMidConfigDO::getId, ChannelMidConfigDO::getTransactionTypeScope)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(501L, "PAYMENT,REFUND"),
                        org.assertj.core.groups.Tuple.tuple(502L, "NONE")
                );
    }

    /**
     * 删除最后一项可用能力后，MID 必须落为 NONE，防止路由继续使用历史交易类型。
     **/
    @Test
    void shouldClearMidTransactionTypesAfterDeletingLastCapability() {
        ChannelPaymentCapabilityDO bankCard = enabledCapability();
        ChannelMidConfigDO mid = enabledMid();
        mid.setPaymentMethodScope("BANK_CARD");
        mid.setTransactionTypeScope("PAYMENT,AUTHORIZATION");
        when(capabilityMapper.selectOne(any())).thenReturn(bankCard);
        when(midConfigMapper.selectList(any())).thenReturn(List.of(mid));
        when(capabilityMapper.selectList(any())).thenReturn(List.of());

        service.deleteCapability(101L);

        ArgumentCaptor<ChannelMidConfigDO> captor = ArgumentCaptor.forClass(ChannelMidConfigDO.class);
        verify(midConfigMapper).updateById(captor.capture());
        assertThat(captor.getValue().getTransactionTypeScope()).isEqualTo("NONE");
    }

    @Test
    void shouldRejectBankCardCapabilityWithoutCardBrands() {
        when(channelInfoMapper.selectOne(any())).thenReturn(enabledChannel());
        when(dictDataMapper.selectCount(any())).thenReturn(1L);

        CapabilitySaveRequest request = bankCardCapabilityRequest(List.of());

        assertThatThrownBy(() -> service.createCapability(request))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("银行卡支付能力必须绑定卡品牌");
    }

    @Test
    void shouldRejectCardBrandsForNonCardPaymentMethod() {
        when(channelInfoMapper.selectOne(any())).thenReturn(enabledChannel());
        when(dictDataMapper.selectCount(any())).thenReturn(1L);

        CapabilitySaveRequest request = bankCardCapabilityRequest(List.of("VISA"));
        request.setPaymentMethod("paypal");

        assertThatThrownBy(() -> service.createCapability(request))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("非银行卡支付方式不能绑定卡品牌");
    }

    @Test
    void shouldRejectDuplicateCapabilityScope() {
        when(channelInfoMapper.selectOne(any())).thenReturn(enabledChannel());
        when(dictDataMapper.selectCount(any())).thenReturn(1L);
        when(capabilityMapper.selectCount(any())).thenReturn(1L);

        assertThatThrownBy(() -> service.createCapability(bankCardCapabilityRequest(List.of("VISA"))))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("同一渠道和业务类型下不能重复配置支付方式或卡品牌");
    }

    @Test
    void shouldUpdateCapabilitySupportIncrementalAuthorization() {
        when(capabilityMapper.selectOne(any())).thenReturn(enabledCapability());
        when(channelInfoMapper.selectOne(any())).thenReturn(enabledChannel());
        when(capabilityCurrencyMapper.selectList(any())).thenReturn(List.of(currency("USD")));
        when(capabilityCardBrandMapper.selectList(any())).thenReturn(List.of(cardBrand("VISA", 1)));

        CapabilityResponse response = service.updateCapabilitySupport(101L, null, 1);

        assertThat(response.getSupportIncrementalAuthorization()).isEqualTo(1);
        verify(capabilityMapper).updateById(any(ChannelPaymentCapabilityDO.class));
    }

    @Test
    void shouldDefaultCapability3dsDisabledWhenChannelDoesNotSupport3ds() {
        when(channelInfoMapper.selectOne(any())).thenReturn(channelWithout3ds());
        when(dictDataMapper.selectCount(any())).thenReturn(1L);
        when(capabilityMapper.selectCount(any())).thenReturn(0L);
        when(capabilityMapper.insert(any(ChannelPaymentCapabilityDO.class))).thenAnswer(invocation -> {
            ChannelPaymentCapabilityDO row = invocation.getArgument(0);
            row.setId(101L);
            return 1;
        });
        when(capabilityCurrencyMapper.selectList(any()))
                .thenReturn(List.of())
                .thenReturn(List.of(currency("USD")));
        when(capabilityCardBrandMapper.selectList(any()))
                .thenReturn(List.of())
                .thenReturn(List.of(cardBrand("VISA", 1)));

        CapabilityResponse response = service.createCapability(bankCardCapabilityRequest(List.of("visa")));

        assertThat(response.getSupport3ds()).isZero();
    }

    @Test
    void shouldRejectCapability3dsSwitchWhenChannelDoesNotSupport3ds() {
        when(capabilityMapper.selectOne(any())).thenReturn(enabledCapability());
        when(channelInfoMapper.selectOne(any())).thenReturn(channelWithout3ds());

        assertThatThrownBy(() -> service.updateCapabilitySupport(101L, 1, null))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("渠道未开启收单3DS能力");
    }

    @Test
    void shouldCreateLimitRuleWithoutTransactionType() {
        when(limitRuleMapper.selectConflictingSingleLimit(any())).thenReturn(null);
        when(channelInfoMapper.selectOne(any())).thenReturn(enabledChannel());
        when(capabilityMapper.selectList(any())).thenReturn(List.of(enabledCapability()));
        when(capabilityCardBrandMapper.selectList(any())).thenReturn(List.of(cardBrand("VISA", 1)));
        when(dictDataMapper.selectCount(any())).thenReturn(1L);
        when(limitRuleMapper.selectCount(any())).thenReturn(0L);
        when(limitRuleMapper.insert(any(ChannelLimitRuleDO.class))).thenAnswer(invocation -> {
            ChannelLimitRuleDO row = invocation.getArgument(0);
            row.setId(301L);
            return 1;
        });

        LimitSaveRequest request = limitRequest();

        LimitResponse response = service.createLimit(request);

        ArgumentCaptor<ChannelLimitRuleDO> captor = ArgumentCaptor.forClass(ChannelLimitRuleDO.class);
        verify(limitRuleMapper).insert(captor.capture());
        assertThat(response.getLimitType()).isEqualTo("SINGLE_MAX");
        assertThat(captor.getValue().getLimitType()).isEqualTo("SINGLE_MAX");
        assertThat(captor.getValue().getPaymentMethod()).isEqualTo("BANK_CARD");
        assertThat(captor.getValue().getCardBrand()).isEqualTo("VISA");
    }

    @Test
    void shouldRejectLimitWhenCardBrandIsNotEnabledByCapability() {
        when(channelInfoMapper.selectOne(any())).thenReturn(enabledChannel());
        when(capabilityMapper.selectList(any())).thenReturn(List.of(enabledCapability()));
        when(dictDataMapper.selectCount(any())).thenReturn(1L);

        assertThatThrownBy(() -> service.createLimit(limitRequest()))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("该银行卡支付能力未绑定启用的卡品牌");
    }

    @Test
    void shouldRejectLimitWhenNonCardPaymentBindsCardBrand() {
        when(channelInfoMapper.selectOne(any())).thenReturn(enabledChannel());
        when(capabilityMapper.selectList(any())).thenReturn(List.of(paypalCapability()));
        when(dictDataMapper.selectCount(any())).thenReturn(1L);

        LimitSaveRequest request = limitRequest();
        request.setPaymentMethod("PAYPAL");
        request.setCardBrand("VISA");

        assertThatThrownBy(() -> service.createLimit(request))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("非银行卡支付方式不能绑定卡品牌");
    }

    @Test
    void shouldRejectLimitAmountLessThanMinimum() {
        when(channelInfoMapper.selectOne(any())).thenReturn(enabledChannel());
        when(capabilityMapper.selectList(any())).thenReturn(List.of(enabledCapability()));
        when(capabilityCardBrandMapper.selectList(any())).thenReturn(List.of(cardBrand("VISA", 1)));
        when(dictDataMapper.selectCount(any())).thenReturn(1L);

        LimitSaveRequest request = limitRequest();
        request.setLimitAmount(new BigDecimal("0.00"));

        assertThatThrownBy(() -> service.createLimit(request))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("限额金额必须大于等于0.01");
    }

    @Test
    void shouldRejectDuplicateLimitScopeRegardlessOfStatus() {
        when(channelInfoMapper.selectOne(any())).thenReturn(enabledChannel());
        when(capabilityMapper.selectList(any())).thenReturn(List.of(enabledCapability()));
        when(capabilityCardBrandMapper.selectList(any())).thenReturn(List.of(cardBrand("VISA", 1)));
        when(dictDataMapper.selectCount(any())).thenReturn(1L);
        when(limitRuleMapper.selectCount(any())).thenReturn(1L);

        assertThatThrownBy(() -> service.createLimit(limitRequest()))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("同一渠道、业务类型、支付方式/卡品牌和限额类型不能重复");
    }

    @Test
    void shouldRejectWeeklyLimitGreaterThanSevenTimesDailyLimit() {
        when(channelInfoMapper.selectOne(any())).thenReturn(enabledChannel());
        when(capabilityMapper.selectList(any())).thenReturn(List.of(enabledCapability()));
        when(capabilityCardBrandMapper.selectList(any())).thenReturn(List.of(cardBrand("VISA", 1)));
        when(dictDataMapper.selectCount(any())).thenReturn(1L);
        when(limitRuleMapper.selectCount(any())).thenReturn(0L);
        when(limitRuleMapper.selectList(any())).thenReturn(List.of(existingLimit("DAILY", "100.00")));

        assertThatThrownBy(() -> service.createLimit(limitRequest("weekly", "701.00")))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("周限额不能超过日限额的7倍");
    }

    @Test
    void shouldRejectMonthlyLimitGreaterThanFourTimesWeeklyLimit() {
        when(channelInfoMapper.selectOne(any())).thenReturn(enabledChannel());
        when(capabilityMapper.selectList(any())).thenReturn(List.of(enabledCapability()));
        when(capabilityCardBrandMapper.selectList(any())).thenReturn(List.of(cardBrand("VISA", 1)));
        when(dictDataMapper.selectCount(any())).thenReturn(1L);
        when(limitRuleMapper.selectCount(any())).thenReturn(0L);
        when(limitRuleMapper.selectList(any())).thenReturn(List.of(existingLimit("WEEKLY", "700.00")));

        assertThatThrownBy(() -> service.createLimit(limitRequest("monthly", "2800.01")))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("月限额不能超过周限额的4倍");
    }

    @Test
    void shouldCreateLimitRulesInBatch() {
        when(limitRuleMapper.selectConflictingSingleLimit(any())).thenReturn(null);
        when(channelInfoMapper.selectOne(any())).thenReturn(enabledChannel());
        when(capabilityMapper.selectList(any())).thenReturn(List.of(enabledCapability()));
        when(capabilityCardBrandMapper.selectList(any())).thenReturn(List.of(cardBrand("VISA", 1)));
        when(dictDataMapper.selectCount(any())).thenReturn(1L);
        when(limitRuleMapper.selectCount(any())).thenReturn(0L);
        when(limitRuleMapper.insert(any(ChannelLimitRuleDO.class))).thenAnswer(invocation -> {
            ChannelLimitRuleDO row = invocation.getArgument(0);
            row.setId(row.getLimitType().equals("SINGLE_MIN") ? 301L : 302L);
            return 1;
        });

        LimitBatchSaveRequest batch = new LimitBatchSaveRequest();
        batch.setItems(List.of(
                limitRequest("single_min", "1.00"),
                limitRequest("single_max", "100.00")
        ));

        List<LimitResponse> responses = service.createLimits(batch);

        assertThat(responses).hasSize(2);
        assertThat(responses).extracting(LimitResponse::getLimitType)
                .containsExactly("SINGLE_MIN", "SINGLE_MAX");
        verify(limitRuleMapper, times(2)).insert(any(ChannelLimitRuleDO.class));
    }

    @Test
    void shouldSaveLimitDimensionByUpdatingExistingAndCreatingMissingRules() {
        when(limitRuleMapper.selectConflictingSingleLimit(any())).thenReturn(null);
        ChannelLimitRuleDO existing = existingLimit("SINGLE_MIN", "1.00");
        when(limitRuleMapper.selectOne(any()))
                .thenReturn(existing)
                .thenReturn(existing)
                .thenReturn(null);
        when(channelInfoMapper.selectOne(any())).thenReturn(enabledChannel());
        when(capabilityMapper.selectList(any())).thenReturn(List.of(enabledCapability()));
        when(capabilityCardBrandMapper.selectList(any())).thenReturn(List.of(cardBrand("VISA", 1)));
        when(dictDataMapper.selectCount(any())).thenReturn(1L);
        when(limitRuleMapper.selectCount(any())).thenReturn(0L);
        when(limitRuleMapper.insert(any(ChannelLimitRuleDO.class))).thenAnswer(invocation -> {
            ChannelLimitRuleDO row = invocation.getArgument(0);
            row.setId(302L);
            return 1;
        });

        LimitBatchSaveRequest batch = new LimitBatchSaveRequest();
        batch.setItems(List.of(
                limitRequest("single_min", "2.00"),
                limitRequest("single_max", "100.00")
        ));

        List<LimitResponse> responses = service.saveLimitDimension(batch);

        ArgumentCaptor<ChannelLimitRuleDO> updateCaptor = ArgumentCaptor.forClass(ChannelLimitRuleDO.class);
        verify(limitRuleMapper).updateById(updateCaptor.capture());
        assertThat(updateCaptor.getValue().getId()).isEqualTo(301L);
        assertThat(updateCaptor.getValue().getLimitAmount()).isEqualByComparingTo("2.00");
        verify(limitRuleMapper).insert(any(ChannelLimitRuleDO.class));
        assertThat(responses).hasSize(2);
    }

    /** 执行真实 Mapper，覆盖通用、品牌、币种、停用、相等端点及事务回滚。 */
    @Test
    void shouldMatchOnlyOverlappingActiveRangesInDatabase() throws Exception {
        var dataSource = new UnpooledDataSource("org.h2.Driver", "jdbc:h2:mem:single_limits;MODE=MySQL", "sa", "");
        var configuration = new MybatisConfiguration(new Environment("limits", new JdbcTransactionFactory(), dataSource));
        configuration.addMapper(ChannelLimitRuleMapper.class);
        var factory = new MybatisSqlSessionFactoryBuilder().build(configuration);
        try (var session = factory.openSession(false);
             var statement = session.getConnection().createStatement()) {
            statement.execute("""
                    CREATE TABLE channel_limit_rule (
                        id BIGINT PRIMARY KEY, channel_id BIGINT, business_type VARCHAR(16), limit_currency VARCHAR(3),
                        payment_method VARCHAR(32), card_brand VARCHAR(32), limit_type VARCHAR(16),
                        limit_amount DECIMAL(20, 6), rule_status INT, deleted INT)
                    """);
            statement.executeUpdate("""
                    INSERT INTO channel_limit_rule VALUES
                    (1, 1, 'ACQUIRING', 'USD', 'BANK_CARD', 'VISA', 'SINGLE_MIN', 100, 1, 0),
                    (2, 1, 'ACQUIRING', 'USD', 'ALL', 'ALL', 'SINGLE_MAX', 100, 1, 0),
                    (3, 1, 'ACQUIRING', 'USD', 'BANK_CARD', 'AMEX', 'SINGLE_MAX', 10, 1, 0),
                    (4, 1, 'ACQUIRING', 'USD', 'BANK_CARD', 'ALL', 'SINGLE_MAX', 10, 0, 0),
                    (5, 1, 'ACQUIRING', 'EUR', 'BANK_CARD', 'VISA', 'SINGLE_MAX', 10, 1, 0),
                    (6, 1, 'ACQUIRING', 'USD', 'BANK_CARD', 'VISA', 'SINGLE_MAX', 10, 1, 1)
                    """);
            session.commit(true);
            var rules = session.getMapper(ChannelLimitRuleMapper.class);
            assertThat(rules.selectConflictingSingleLimit(1L)).isNull();
            statement.executeUpdate("UPDATE channel_limit_rule SET limit_amount = 99 WHERE id = 2");
            session.clearCache();
            assertThat(rules.selectConflictingSingleLimit(1L)).isEqualTo(2L);
            assertThat(rules.selectConflictingSingleLimit(2L)).isEqualTo(1L);
            session.rollback(true);
            statement.executeUpdate("UPDATE channel_limit_rule SET rule_status = 1 WHERE id = 4");
            assertThat(rules.selectConflictingSingleLimit(1L)).isEqualTo(4L);
            session.rollback(true);
            assertThat(rules.selectConflictingSingleLimit(1L)).isNull();
        }
    }

    /** 已停用的规则重新启用时必须使用保存后的有效交集。 */
    @Test
    void shouldRejectEnablingConflictingSingleLimit() {
        var disabled = existingLimit("SINGLE_MIN", "101.00");
        disabled.setRuleStatus(0);
        when(limitRuleMapper.selectOne(any())).thenReturn(disabled);
        when(limitRuleMapper.selectConflictingSingleLimit(301L)).thenReturn(302L);

        assertThatThrownBy(() -> service.updateLimitStatus(301L, 1))
                .isInstanceOf(ServiceException.class).hasMessageContaining("单笔最低金额");
    }

    /** 整批保存后再核对上下限，避免合法的区间整体上移被暂态旧上限拦截。 */
    @Test
    void shouldCheckOnlyFinalSingleLimitRangeInBatch() {
        when(limitRuleMapper.selectConflictingSingleLimit(any())).thenReturn(null);
        var minimum = existingLimit("SINGLE_MIN", "1.00");
        var maximum = existingLimit("SINGLE_MAX", "10.00");
        maximum.setId(302L);
        when(limitRuleMapper.selectOne(any())).thenReturn(minimum, minimum, maximum, maximum);
        when(channelInfoMapper.selectOne(any())).thenReturn(enabledChannel());
        when(capabilityMapper.selectList(any())).thenReturn(List.of(enabledCapability()));
        when(capabilityCardBrandMapper.selectList(any())).thenReturn(List.of(cardBrand("VISA", 1)));
        when(dictDataMapper.selectCount(any())).thenReturn(1L);
        LimitBatchSaveRequest batch = new LimitBatchSaveRequest();
        batch.setItems(List.of(limitRequest("single_min", "20.00"), limitRequest("single_max", "20.00")));

        assertThat(service.saveLimitDimension(batch)).hasSize(2);
        var order = inOrder(limitRuleMapper);
        order.verify(limitRuleMapper, times(2)).updateById(any(ChannelLimitRuleDO.class));
        order.verify(limitRuleMapper).selectConflictingSingleLimit(301L);
        order.verify(limitRuleMapper).selectConflictingSingleLimit(302L);
    }

    @Test
    void shouldRejectInvalidLimitAmountRelationInBatch() {
        LimitBatchSaveRequest batch = new LimitBatchSaveRequest();
        batch.setItems(List.of(
                limitRequest("daily", "100.00"),
                limitRequest("weekly", "701.00")
        ));

        assertThatThrownBy(() -> service.createLimits(batch))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("周限额不能超过日限额的7倍");
    }

    /**
     * 新增渠道时如果未传超时时间，应落入统一默认秒数，避免渠道调用没有明确超时边界。
     */
    @Test
    void shouldDefaultChannelTimeoutSecondsWhenCreateChannel() {
        when(channelInfoMapper.selectCount(any())).thenReturn(0L);
        when(channelInfoMapper.insert(any(ChannelInfoDO.class))).thenAnswer(invocation -> {
            ChannelInfoDO row = invocation.getArgument(0);
            row.setId(1L);
            return 1;
        });

        service.createChannel(channelRequest());

        ArgumentCaptor<ChannelInfoDO> captor = ArgumentCaptor.forClass(ChannelInfoDO.class);
        verify(channelInfoMapper).insert(captor.capture());
        assertThat(captor.getValue().getConnectTimeoutSeconds()).isEqualTo(10);
        assertThat(captor.getValue().getReadTimeoutSeconds()).isEqualTo(30);
    }

    /**
     * 新增 MID 时应把范围字段归一化为大写，并按渠道模板保存真实 MID 元数据。
     */
    @Test
    void shouldRejectNewAndEditedMidsWithoutValidMcc() {
        when(channelInfoMapper.selectOne(any())).thenReturn(enabledChannel());
        when(midConfigMapper.selectOne(any())).thenReturn(enabledMid());
        ChannelMidConfigSaveRequest request = midRequest();
        request.setMcc(" ");
        assertThatThrownBy(() -> service.createMid(request)).isInstanceOf(ServiceException.class).hasMessageContaining("MCC");

        request.setMcc("ABC1");
        assertThatThrownBy(() -> service.updateMid(501L, request)).isInstanceOf(ServiceException.class).hasMessageContaining("MCC");
        verify(midConfigMapper, never()).insert(any(ChannelMidConfigDO.class));
        verify(midConfigMapper, never()).updateById(any(ChannelMidConfigDO.class));
    }

    @Test
    void shouldRejectChangingVisaCapabilityIntoMastercard() {
        ChannelPaymentCapabilityDO visa = enabledCapability();
        visa.setCardBrand("VISA");
        when(capabilityMapper.selectOne(any())).thenReturn(visa);
        when(channelInfoMapper.selectOne(any())).thenReturn(enabledChannel());
        when(dictDataMapper.selectCount(any())).thenReturn(1L);
        when(capabilityMapper.selectCount(any())).thenReturn(0L);

        assertThatThrownBy(() -> service.updateCapability(101L, bankCardCapabilityRequest(List.of("MASTERCARD"))))
                .isInstanceOf(ServiceException.class).hasMessageContaining("不能修改");
        verify(capabilityMapper, never()).updateById(any(ChannelPaymentCapabilityDO.class));
    }

    @Test
    void shouldCreateMidConfigWithNormalizedScopes() {
        when(channelInfoMapper.selectOne(any())).thenReturn(enabledChannel());
        when(dictDataMapper.selectCount(any())).thenReturn(1L);
        when(capabilityMapper.selectList(any())).thenReturn(List.of(enabledCapability()));
        when(capabilityCurrencyMapper.selectList(any())).thenReturn(List.of(currency(101L, "USD")));
        when(capabilityCardBrandMapper.selectList(any())).thenReturn(List.of(cardBrand("VISA", 1), cardBrand("MASTERCARD", 2)));
        when(metadataSchemaMapper.selectList(any())).thenReturn(List.of());
        when(midConfigMapper.selectCount(any())).thenReturn(0L);
        when(midConfigMapper.insert(any(ChannelMidConfigDO.class))).thenAnswer(invocation -> {
            ChannelMidConfigDO row = invocation.getArgument(0);
            row.setId(501L);
            return 1;
        });

        ChannelMidConfigResponse response = service.createMid(midRequest());

        ArgumentCaptor<ChannelMidConfigDO> captor = ArgumentCaptor.forClass(ChannelMidConfigDO.class);
        verify(midConfigMapper).insert(captor.capture());
        assertThat(captor.getValue().getChannelCode()).isEqualTo("TEST_CHANNEL");
        assertThat(captor.getValue().getChannelMid()).isEqualTo("TESTDEVMER031");
        assertThat(captor.getValue().getBusinessType()).isEqualTo("ACQUIRING");
        assertThat(captor.getValue().getPaymentMethodScope()).isEqualTo("BANK_CARD");
        assertThat(captor.getValue().getCardBrandScope()).isEqualTo("VISA,MASTERCARD");
        assertThat(captor.getValue().getTransactionTypeScope()).isEqualTo("PAYMENT,AUTHORIZATION");
        assertThat(captor.getValue().getCurrencyScope()).isEqualTo("USD");
        assertThat(captor.getValue().getDefaultTransactionCurrency()).isEqualTo("USD");
        assertThat(captor.getValue().getDefaultSettlementCurrency()).isEqualTo("USD");
        assertThat(captor.getValue().getAllowedCountryScope()).isEqualTo("ALL");
        assertThat(captor.getValue().getSettlementCycle()).isEqualTo("T+1");
        assertThat(response.getChannelMid()).isEqualTo("TESTDEVMER031");
    }

    /**
     * MID 名称允许后台不录入，落库时使用渠道 MID 兜底以满足历史非空约束。
     */
    @Test
    void shouldFallbackMidNameToChannelMidWhenBlank() {
        when(channelInfoMapper.selectOne(any())).thenReturn(enabledChannel());
        when(dictDataMapper.selectCount(any())).thenReturn(1L);
        when(capabilityMapper.selectList(any())).thenReturn(List.of(enabledCapability()));
        when(capabilityCurrencyMapper.selectList(any())).thenReturn(List.of(currency(101L, "USD")));
        when(capabilityCardBrandMapper.selectList(any())).thenReturn(List.of(cardBrand("VISA", 1), cardBrand("MASTERCARD", 2)));
        when(metadataSchemaMapper.selectList(any())).thenReturn(List.of());
        when(midConfigMapper.selectCount(any())).thenReturn(0L);
        ChannelMidConfigSaveRequest request = midRequest();
        request.setMidName(" ");

        service.createMid(request);

        ArgumentCaptor<ChannelMidConfigDO> captor = ArgumentCaptor.forClass(ChannelMidConfigDO.class);
        verify(midConfigMapper).insert(captor.capture());
        assertThat(captor.getValue().getMidName()).isEqualTo("TESTDEVMER031");
    }

    @Test
    void shouldCreateAcquiringMidWithSelectedMethodsAndIndependentChannelDefaults() {
        when(channelInfoMapper.selectOne(any())).thenReturn(enabledChannel());
        ChannelPaymentCapabilityDO applePay = paypalCapability();
        applePay.setPaymentMethod("APPLE_PAY");
        applePay.setTransactionType("PAYMENT");
        ChannelPaymentCapabilityDO googlePay = paypalCapability();
        googlePay.setId(102L);
        googlePay.setPaymentMethod("GOOGLE_PAY");
        googlePay.setDefaultTransactionCurrency("EUR");
        googlePay.setTransactionType("PAYMENT,REFUND");
        when(capabilityMapper.selectList(any())).thenReturn(List.of(applePay, googlePay));
        when(metadataSchemaMapper.selectList(any())).thenReturn(List.of());
        when(midConfigMapper.selectCount(any())).thenReturn(0L);
        ChannelMidConfigSaveRequest request = midRequest();
        request.setPaymentMethodScope("apple_pay,google_pay");
        request.setCurrencyScope(null);
        request.setAllowedCountryScope(null);
        request.setDefaultTransactionCurrency(null);

        service.createMid(request);

        ArgumentCaptor<ChannelMidConfigDO> saved = ArgumentCaptor.forClass(ChannelMidConfigDO.class);
        verify(midConfigMapper).insert(saved.capture());
        assertThat(saved.getValue().getPaymentMethodScope()).isEqualTo("APPLE_PAY,GOOGLE_PAY");
        assertThat(saved.getValue().getTransactionTypeScope()).isEqualTo("PAYMENT,REFUND");
        assertThat(saved.getValue().getCardBrandScope()).isEqualTo("NONE");
        assertThat(saved.getValue().getCurrencyScope()).isEqualTo("ALL");
        assertThat(saved.getValue().getAllowedCountryScope()).isEqualTo("ALL");
        assertThat(saved.getValue().getInheritTransactionCurrency()).isEqualTo(1);
    }

    /** Settlement currency is an independent required configuration and need not equal the MID transaction scope. */
    @Test
    void shouldKeepMidSettlementCurrencyIndependentFromTransactionCurrency() {
        when(channelInfoMapper.selectOne(any())).thenReturn(enabledChannel());
        when(dictDataMapper.selectCount(any())).thenReturn(1L);
        when(capabilityMapper.selectList(any())).thenReturn(List.of(enabledCapability()));
        when(capabilityCurrencyMapper.selectList(any())).thenReturn(List.of(currency(101L, "USD")));
        when(capabilityCardBrandMapper.selectList(any())).thenReturn(List.of(cardBrand("VISA", 1), cardBrand("MASTERCARD", 2)));
        when(metadataSchemaMapper.selectList(any())).thenReturn(List.of());
        when(midConfigMapper.selectCount(any())).thenReturn(0L);
        ChannelMidConfigSaveRequest request = midRequest();
        request.setDefaultSettlementCurrency("eur");

        service.createMid(request);

        ArgumentCaptor<ChannelMidConfigDO> captor = ArgumentCaptor.forClass(ChannelMidConfigDO.class);
        verify(midConfigMapper).insert(captor.capture());
        assertThat(captor.getValue().getDefaultTransactionCurrency()).isEqualTo("USD");
        assertThat(captor.getValue().getDefaultSettlementCurrency()).isEqualTo("EUR");
    }

    /** The future initial-transaction currency must remain inside the MID transaction currency scope. */
    @Test
    void shouldRejectMidDefaultTransactionCurrencyOutsideTransactionScope() {
        when(channelInfoMapper.selectOne(any())).thenReturn(enabledChannel());
        when(capabilityMapper.selectList(any())).thenReturn(List.of(enabledCapability()));
        when(capabilityCardBrandMapper.selectList(any())).thenReturn(List.of(cardBrand("VISA", 1), cardBrand("MASTERCARD", 2)));
        ChannelMidConfigSaveRequest request = midRequest();
        request.setDefaultTransactionCurrency("jpy");

        assertThatThrownBy(() -> service.createMid(request))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("默认交易币种必须属于允许交易币种");
    }

    /**
     * MID 元数据展示应以渠道元数据模板为准：文本类型允许明文展示，敏感类型才脱敏。
     */
    @Test
    void shouldMaskMidMetadataBySchemaTypeInsteadOfFieldName() {
        ChannelMidConfigDO mid = enabledMid();
        mid.setMetadataValueJson("{\"merchantSecret\":\"plain-secret\",\"apiPassword\":\"real-password\"}");
        when(midConfigMapper.selectOne(any())).thenReturn(mid);
        when(channelInfoMapper.selectOne(any())).thenReturn(enabledChannel());
        when(metadataSchemaMapper.selectList(any())).thenReturn(List.of(
                metadataSchema("merchantSecret", "商户秘钥", "TEXT", 0),
                metadataSchema("apiPassword", "API密码", "PASSWORD", 0)
        ));

        ChannelMidConfigResponse response = service.getMid(501L);

        assertThat(response.getMetadataValueJson()).contains("\"merchantSecret\":\"plain-secret\"");
        assertThat(response.getMetadataValueJson()).contains("\"apiPassword\":\"***\"");
    }

    /**
     * 新增商户 MID 绑定时只保存绑定关系，并从 MID 配置带出渠道冗余字段。
     */
    @Test
    void shouldCreateMerchantMidBindingFromMidConfig() {
        when(midConfigMapper.selectOne(any())).thenReturn(enabledMid());
        when(midBindingMapper.selectCount(any())).thenReturn(0L);
        when(channelInfoMapper.selectOne(any())).thenReturn(enabledChannel());
        when(midBindingMapper.insert(any(MerchantChannelMidBindingDO.class))).thenAnswer(invocation -> {
            MerchantChannelMidBindingDO row = invocation.getArgument(0);
            row.setId(601L);
            return 1;
        });

        MerchantChannelMidBindingResponse response = service.createMidBinding(midBindingRequest());

        ArgumentCaptor<MerchantChannelMidBindingDO> captor = ArgumentCaptor.forClass(MerchantChannelMidBindingDO.class);
        verify(midBindingMapper).insert(captor.capture());
        assertThat(captor.getValue().getMerchantId()).isEqualTo("200001");
        assertThat(captor.getValue().getChannelId()).isEqualTo(1L);
        assertThat(captor.getValue().getChannelCode()).isEqualTo("TEST_CHANNEL");
        assertThat(captor.getValue().getMidConfigId()).isEqualTo(501L);
        assertThat(captor.getValue().getChannelMid()).isEqualTo("TESTDEVMER031");
        assertThat(response.getMidName()).isEqualTo("MPGS TEST MID");
        assertThat(response.getBusinessType()).isEqualTo("ACQUIRING");
    }

    private CapabilitySaveRequest bankCardCapabilityRequest(List<String> cardBrands) {
        CapabilitySaveRequest request = new CapabilitySaveRequest();
        request.setChannelId(1L);
        request.setBusinessType("acquiring");
        request.setPaymentMethod("bank_card");
        request.setTransactionTypes(List.of("payment", "authorization"));
        request.setCurrencyCodes(List.of("usd"));
        request.setDefaultTransactionCurrency("usd");
        request.setCardBrands(cardBrands);
        request.setSupport3ds(1);
        request.setSupportIncrementalAuthorization(1);
        request.setCapabilityStatus(1);
        request.setSortOrder(1);
        return request;
    }

    private CapabilitySaveRequest payoutCapabilityRequest() {
        CapabilitySaveRequest request = new CapabilitySaveRequest();
        request.setChannelId(1L);
        request.setBusinessType("payout");
        request.setPaymentMethod("paypal");
        request.setTransactionTypes(List.of("payout", "cancel"));
        request.setCurrencyCodes(List.of("usd"));
        request.setDefaultTransactionCurrency("usd");
        request.setSupport3ds(0);
        request.setSupportIncrementalAuthorization(0);
        request.setCapabilityStatus(1);
        request.setSortOrder(1);
        return request;
    }

    private ChannelInfoSaveRequest channelRequest() {
        ChannelInfoSaveRequest request = new ChannelInfoSaveRequest();
        request.setChannelCode("test_channel");
        request.setChannelCnName("测试渠道");
        request.setChannelEnName("Test Channel");
        request.setChannelStatus(1);
        request.setSupportAcquiring(1);
        request.setSupportPayout(1);
        request.setSupport3ds(1);
        return request;
    }

    @Test
    void editingLegacyAllPreservesDisabledCapabilitiesAndOmittedScopes() {
        var request = legacyMidUpdate();
        var response = service.updateMid(501L, request);
        assertThat(response.getPaymentMethodScope()).isEqualTo("ALL");
        assertThat(response.getCardBrandScope()).isEqualTo("ALL");
        assertThat(response.getAllowedCountryScope()).isEqualTo("USA");
        assertThat(response.getCurrencyScope()).isEqualTo("USD,HKD");
        assertThat(response.getDefaultTransactionCurrency()).isEqualTo("USD");
        assertThat(response.getInheritTransactionCurrency()).isTrue();
    }

    @Test
    void explicitLegacyScopesArePersistedAndOverrideInheritedDefault() {
        var request = legacyMidUpdate();
        request.setCurrencyScope("hkd");
        request.setDefaultTransactionCurrency("hkd");
        request.setAllowedCountryScope("gbr");
        when(isoCountryMapper.selectCount(any())).thenReturn(1L);
        when(capabilityCurrencyMapper.selectList(any())).thenReturn(List.of(currency(101L, "HKD")));
        var response = service.updateMid(501L, request);
        assertThat(response.getAllowedCountryScope()).isEqualTo("GBR");
        assertThat(response.getCurrencyScope()).isEqualTo("HKD");
        assertThat(response.getDefaultTransactionCurrency()).isEqualTo("HKD");
        assertThat(response.getInheritTransactionCurrency()).isFalse();
        verify(midConfigMapper).updateById(any(ChannelMidConfigDO.class));
    }

    @Test
    void countryOnlyUpdatePreservesInheritedCurrency() {
        var request = legacyMidUpdate();
        request.setAllowedCountryScope("gbr");
        when(isoCountryMapper.selectCount(any())).thenReturn(1L);
        var response = service.updateMid(501L, request);
        assertThat(response.getAllowedCountryScope()).isEqualTo("GBR");
        assertThat(response.getInheritTransactionCurrency()).isTrue();
        assertThat(response.getCurrencyScope()).isEqualTo("USD,HKD");
    }

    @ParameterizedTest
    @CsvSource(value = {
            "'  ',NULL,NULL,不能为空",
            "HKD,NULL,NULL,继承",
            "'ALL,USD',NULL,NULL,格式",
            "ALL,' ',NULL,不能为空",
            "ALL,ALL,'',默认交易币种",
            "USD,NULL,HKD,默认交易币种"
    }, nullValues = "NULL")
    void blankOrConflictingMidScopesCannotBeSaved(String currencies, String countries, String defaultCurrency,
                                                  String expected) {
        var request = legacyMidUpdate();
        request.setCurrencyScope(currencies);
        request.setAllowedCountryScope(countries);
        request.setDefaultTransactionCurrency(defaultCurrency);
        assertThatThrownBy(() -> service.updateMid(501L, request))
                .isInstanceOf(ServiceException.class).hasMessageContaining(expected);
        verify(midConfigMapper, never()).updateById(any(ChannelMidConfigDO.class));
    }

    @Test
    void omittedFieldsAndExplicitNullAreDistinctAtTheApiBoundary() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        var omitted = mapper.readValue("{}", ChannelMidConfigSaveRequest.class);
        assertThat(omitted.getCurrencyScope()).isNull();
        var cleared = mapper.readValue("""
                {"currencyScope":null,"allowedCountryScope":null,"defaultTransactionCurrency":null}
                """, ChannelMidConfigSaveRequest.class);
        assertThat(cleared.getCurrencyScope()).isEmpty();
        assertThat(cleared.getAllowedCountryScope()).isEmpty();
        assertThat(cleared.getDefaultTransactionCurrency()).isEmpty();
    }

    private ChannelMidConfigSaveRequest legacyMidUpdate() {
        var existing = enabledMid();
        existing.setPaymentMethodScope("ALL");
        existing.setCardBrandScope("ALL");
        existing.setAllowedCountryScope("USA");
        existing.setCurrencyScope("USD,HKD");
        existing.setInheritTransactionCurrency(1);
        existing.setDefaultTransactionCurrency("USD");
        when(midConfigMapper.selectOne(any())).thenReturn(existing);
        when(channelInfoMapper.selectOne(any())).thenReturn(enabledChannel());
        when(capabilityMapper.selectList(any())).thenReturn(List.of(enabledCapability()));
        var request = midRequest();
        request.setPaymentMethodScope("ALL");
        request.setCardBrandScope("ALL");
        request.setCurrencyScope(null);
        request.setDefaultTransactionCurrency(null);
        request.setAllowedCountryScope(null);
        return request;
    }

    private ChannelMidConfigSaveRequest midRequest() {
        ChannelMidConfigSaveRequest request = new ChannelMidConfigSaveRequest();
        request.setChannelId(1L);
        request.setChannelMid("");
        request.setMidName("MPGS TEST MID");
        request.setMcc("5311");
        request.setBusinessType("acquiring");
        request.setPaymentMethodScope("bank_card");
        request.setCardBrandScope("visa,mastercard");
        request.setTransactionTypeScope("authorization,capture");
        request.setCurrencyScope("usd");
        request.setAllowedCountryScope("all");
        request.setDefaultTransactionCurrency("usd");
        request.setDefaultSettlementCurrency("usd");
        request.setSettlementCycle("t1");
        request.setSettlementTimeZone("Asia/Shanghai");
        request.setMetadataValueJson("{\"merchantId\":\"TESTDEVMER031\"}");
        request.setMidStatus(1);
        return request;
    }

    private MerchantChannelMidBindingSaveRequest midBindingRequest() {
        MerchantChannelMidBindingSaveRequest request = new MerchantChannelMidBindingSaveRequest();
        request.setMerchantId("200001");
        request.setMidConfigId(501L);
        request.setBindingStatus(1);
        return request;
    }

    private LimitSaveRequest limitRequest() {
        return limitRequest("single_max", "100.00");
    }

    private LimitSaveRequest limitRequest(String limitType, String amount) {
        LimitSaveRequest request = new LimitSaveRequest();
        request.setChannelId(1L);
        request.setBusinessType("acquiring");
        request.setPaymentMethod("bank_card");
        request.setCardBrand("visa");
        request.setLimitType(limitType);
        request.setLimitAmount(new BigDecimal(amount));
        request.setRuleStatus(1);
        return request;
    }

    private ChannelInfoDO enabledChannel() {
        ChannelInfoDO row = new ChannelInfoDO();
        row.setId(1L);
        row.setChannelCode("TEST_CHANNEL");
        row.setChannelCnName("测试渠道");
        row.setChannelEnName("Test Channel");
        row.setChannelStatus(1);
        row.setSupportAcquiring(1);
        row.setSupportPayout(1);
        row.setSupport3ds(1);
        row.setDeleted(0L);
        return row;
    }

    private ChannelMidConfigDO enabledMid() {
        ChannelMidConfigDO row = new ChannelMidConfigDO();
        row.setId(501L);
        row.setChannelId(1L);
        row.setChannelCode("TEST_CHANNEL");
        row.setChannelMid("TESTDEVMER031");
        row.setMidName("MPGS TEST MID");
        row.setBusinessType("ACQUIRING");
        row.setMidStatus(1);
        row.setDeleted(0L);
        return row;
    }

    private ChannelMetadataSchemaDO metadataSchema(String fieldKey, String fieldLabel, String fieldType, int sensitiveFlag) {
        ChannelMetadataSchemaDO row = new ChannelMetadataSchemaDO();
        row.setChannelId(1L);
        row.setFieldKey(fieldKey);
        row.setFieldLabel(fieldLabel);
        row.setFieldType(fieldType);
        row.setRequiredFlag(0);
        row.setSensitiveFlag(sensitiveFlag);
        row.setFieldStatus(1);
        row.setSortOrder(1);
        row.setDeleted(0L);
        return row;
    }

    private ChannelInfoDO channelWithout3ds() {
        ChannelInfoDO row = enabledChannel();
        row.setSupport3ds(0);
        return row;
    }

    private ChannelCapabilityCurrencyDO currency(String code) {
        ChannelCapabilityCurrencyDO row = new ChannelCapabilityCurrencyDO();
        row.setCurrencyCode(code);
        return row;
    }

    private ChannelCapabilityCurrencyDO currency(long capabilityId, String code) {
        ChannelCapabilityCurrencyDO row = currency(code);
        row.setCapabilityId(capabilityId);
        row.setCurrencyStatus(1);
        row.setDeleted(0L);
        return row;
    }

    private ChannelPaymentCapabilityDO enabledCapability() {
        ChannelPaymentCapabilityDO row = new ChannelPaymentCapabilityDO();
        row.setId(101L);
        row.setChannelId(1L);
        row.setChannelCode("TEST_CHANNEL");
        row.setBusinessType("ACQUIRING");
        row.setPaymentMethod("BANK_CARD");
        row.setTransactionType("PAYMENT,AUTHORIZATION");
        row.setDefaultTransactionCurrency("USD");
        row.setSupport3ds(1);
        row.setSupportIncrementalAuthorization(0);
        row.setCapabilityStatus(1);
        row.setDeleted(0L);
        return row;
    }

    private ChannelPaymentCapabilityDO paypalCapability() {
        ChannelPaymentCapabilityDO row = enabledCapability();
        row.setPaymentMethod("PAYPAL");
        return row;
    }

    private ChannelCapabilityCardBrandDO cardBrand(String brand, int sortOrder) {
        ChannelCapabilityCardBrandDO row = new ChannelCapabilityCardBrandDO();
        row.setCardBrand(brand);
        row.setSortOrder(sortOrder);
        return row;
    }

    private ChannelLimitRuleDO existingLimit(String limitType, String amount) {
        ChannelLimitRuleDO row = new ChannelLimitRuleDO();
        row.setId(301L);
        row.setChannelId(1L);
        row.setChannelCode("TEST_CHANNEL");
        row.setBusinessType("ACQUIRING");
        row.setPaymentMethod("BANK_CARD");
        row.setCardBrand("VISA");
        row.setLimitType(limitType);
        row.setLimitCurrency("USD");
        row.setLimitAmount(new BigDecimal(amount));
        row.setRuleStatus(1);
        row.setDeleted(0L);
        return row;
    }
}
