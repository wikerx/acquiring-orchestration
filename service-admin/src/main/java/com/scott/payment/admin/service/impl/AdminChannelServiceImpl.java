package com.scott.payment.admin.service.impl;

import com.scott.payment.capability.governance.MerchantPaymentCapabilityEventPublisher;
import org.springframework.beans.factory.annotation.Autowired;

import com.alibaba.fastjson2.TypeReference;
import com.baomidou.dynamic.datasource.annotation.DS;
import com.scott.payment.component.db.constant.DataSourceName;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.scott.payment.component.db.iso.entity.IsoCountryDO;
import com.scott.payment.component.db.iso.mapper.IsoCountryMapper;
import com.scott.payment.admin.dto.channel.ChannelDTOs.CapabilityQuery;
import com.scott.payment.admin.dto.channel.ChannelDTOs.CapabilityResponse;
import com.scott.payment.admin.dto.channel.ChannelDTOs.CapabilitySaveRequest;
import com.scott.payment.admin.dto.channel.ChannelDTOs.ChannelInfoQuery;
import com.scott.payment.admin.dto.channel.ChannelDTOs.ChannelInfoResponse;
import com.scott.payment.admin.dto.channel.ChannelDTOs.ChannelInfoSaveRequest;
import com.scott.payment.admin.dto.channel.ChannelDTOs.ChannelMetadataSchemaItem;
import com.scott.payment.admin.dto.channel.ChannelDTOs.ChannelOption;
import com.scott.payment.admin.dto.channel.ChannelDTOs.ChannelMidConfigQuery;
import com.scott.payment.admin.dto.channel.ChannelDTOs.ChannelMidConfigResponse;
import com.scott.payment.admin.dto.channel.ChannelDTOs.ChannelMidConfigSaveRequest;
import com.scott.payment.admin.dto.channel.ChannelDTOs.MidPaymentCapability;
import com.scott.payment.admin.dto.channel.ChannelDTOs.LimitQuery;
import com.scott.payment.admin.dto.channel.ChannelDTOs.LimitBatchSaveRequest;
import com.scott.payment.admin.dto.channel.ChannelDTOs.LimitResponse;
import com.scott.payment.admin.dto.channel.ChannelDTOs.LimitSaveRequest;
import com.scott.payment.admin.dto.channel.ChannelDTOs.MerchantChannelMidBindingQuery;
import com.scott.payment.admin.dto.channel.ChannelDTOs.MerchantChannelMidBindingResponse;
import com.scott.payment.admin.dto.channel.ChannelDTOs.MerchantChannelMidBindingSaveRequest;
import com.scott.payment.admin.entity.SysDictDataDO;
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
import com.scott.payment.admin.service.AdminChannelService;
import com.scott.payment.component.core.json.JsonUtils;
import com.scott.payment.component.core.auth.InternalAuthAccount;
import com.scott.payment.component.core.auth.InternalAuthContextHolder;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.core.model.PageResult;
import com.scott.payment.component.core.cache.PaymentCacheNames;
import com.scott.payment.component.core.security.OutboundHttpUrlPolicy;
import com.scott.payment.component.db.cache.service.ManagedCacheInvalidationCoordinator;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;


/**
 * 管理端渠道服务实现，用于运营后台，执行该业务的规则校验和数据读写，并保持现有事务与异常边界。
 */
@Service
public class AdminChannelServiceImpl implements AdminChannelService {

    /**
     * 渠道 MID 动态元数据的类型令牌，保留 Schema 驱动字段并避免原始类型转换。
     */
    private static final TypeReference<Map<String, Object>> STRING_OBJECT_MAP_TYPE = new TypeReference<>() {
    };

    /**
     * 软删除未删除标识。
     */
    private static final long NOT_DELETED = 0L;
    /**
     * 通用启用状态。
     */
    private static final int ENABLED = 1;
    /**
     * 通用停用状态。
     */
    private static final int DISABLED = 0;
    /**
     * 收单业务类型。
     */
    private static final String BUSINESS_ACQUIRING = "ACQUIRING";
    /**
     * 代付业务类型。
     */
    private static final String BUSINESS_PAYOUT = "PAYOUT";
    /**
     * 代付能力使用独立字典维护业务动作，避免与收单交易类型混用。
     */
    private static final String PAYOUT_TRANSACTION_TYPE_DICT = "payout_transaction_type";
    /**
     * 兼容旧版代付能力记录 NONE 时采用的完整动作集合。
     */
    private static final List<String> DEFAULT_PAYOUT_TRANSACTION_TYPES = List.of("PAYOUT", "CANCEL");
    /**
     * 银行卡支付方式编码。
     */
    private static final String PAYMENT_BANK_CARD = "BANK_CARD";
    /**
     * 无卡品牌维度占位值。
     */
    private static final String NONE = "NONE";
    /**
     * 全部卡品牌维度占位值。
     */
    private static final String ALL = "ALL";
    /**
     * 脱敏元数据的占位值，编辑敏感字段留空或保持占位时不覆盖原始配置。
     */
    private static final String MASKED_METADATA_VALUE = "***";
    /**
     * 当前限额配置默认币种。
     */
    private static final String USD = "USD";
    /**
     * 日限额类型。
     */
    private static final String LIMIT_DAILY = "DAILY";
    /**
     * 周限额类型。
     */
    private static final String LIMIT_WEEKLY = "WEEKLY";
    /**
     * 月限额类型。
     */
    private static final String LIMIT_MONTHLY = "MONTHLY";
    /**
     * 限额配置允许的最小金额。
     */
    private static final BigDecimal MIN_LIMIT_AMOUNT = new BigDecimal("0.01");
    /**
     * 周限额默认按日限额 7 倍生成。
     */
    private static final BigDecimal WEEKLY_LIMIT_MULTIPLIER = new BigDecimal("7");
    /**
     * 月限额默认按周限额 4 倍生成。
     */
    private static final BigDecimal MONTHLY_LIMIT_MULTIPLIER = new BigDecimal("4");
    /**
     * 多交易类型保存时使用的分隔符。
     */
    private static final String TRANSACTION_TYPE_SEPARATOR = ",";
    /**
     * 渠道编码格式，限制为大写字母、数字和下划线。
     */
    private static final Pattern CHANNEL_CODE_PATTERN = Pattern.compile("^[A-Z0-9_]{2,64}$");
    /**
     * MID 参数模板字段名格式。
     */
    private static final Pattern METADATA_FIELD_KEY_PATTERN = Pattern.compile("^[A-Za-z][A-Za-z0-9_]{1,63}$");
    /**
     * 允许开启增量授权的交易类型。
     */
    private static final Set<String> INCREMENTAL_TRANSACTION_TYPES = Set.of("AUTHORIZATION", "PRE_AUTHORIZATION");
    /**
     * 后台支持配置的 MID 参数字段类型。
     */
    private static final Set<String> METADATA_FIELD_TYPES = Set.of(
            "TEXT", "PASSWORD", "URL", "NUMBER", "JSON", "TEXTAREA", "PRIVATE_KEY", "PUBLIC_KEY", "CERTIFICATE", "SELECT"
    );

    /**
     * 渠道基础信息数据访问对象。
     */
    private final ChannelInfoMapper channelInfoMapper;
    private final AcquiringMidCapabilityProjection midCapabilities;
    private final IsoCountryMapper isoCountryMapper;
    /**
     * 渠道 MID 参数模板数据访问对象。
     */
    private final ChannelMetadataSchemaMapper metadataSchemaMapper;
    /**
     * 渠道支付能力数据访问对象。
     */
    private final ChannelPaymentCapabilityMapper capabilityMapper;
    /**
     * 渠道能力支持币种数据访问对象。
     */
    private final ChannelCapabilityCurrencyMapper capabilityCurrencyMapper;
    /**
     * 渠道能力支持卡品牌数据访问对象。
     */
    private final ChannelCapabilityCardBrandMapper capabilityCardBrandMapper;
    /**
     * 渠道限额规则数据访问对象。
     */
    private final ChannelLimitRuleMapper limitRuleMapper;
    /**
     * 渠道真实 MID 配置数据访问对象。
     */
    private final ChannelMidConfigMapper midConfigMapper;
    /**
     * 商户与渠道 MID 绑定关系数据访问对象。
     */
    private final MerchantChannelMidBindingMapper midBindingMapper;
    /**
     * 系统字典数据访问对象，用于校验交易类型、支付方式、卡品牌等管理端配置值。
     */
    private final SysDictDataMapper dictDataMapper;

    /**
     * 商户路由永久快照的事务型可靠失效协调器。
     */
    private final ManagedCacheInvalidationCoordinator cacheInvalidationCoordinator;
    private MerchantPaymentCapabilityEventPublisher paymentCapabilityEvents;

    @Autowired
    void setPaymentCapabilityEvents(MerchantPaymentCapabilityEventPublisher paymentCapabilityEvents) {
        this.paymentCapabilityEvents = paymentCapabilityEvents;
    }

    /**
     * 创建管理端渠道配置服务。
     */
    public AdminChannelServiceImpl(ChannelInfoMapper channelInfoMapper,
                                   ChannelMetadataSchemaMapper metadataSchemaMapper,
                                   ChannelPaymentCapabilityMapper capabilityMapper,
                                   ChannelCapabilityCurrencyMapper capabilityCurrencyMapper,
                                   ChannelCapabilityCardBrandMapper capabilityCardBrandMapper,
                                   ChannelLimitRuleMapper limitRuleMapper,
                                   ChannelMidConfigMapper midConfigMapper,
                                   MerchantChannelMidBindingMapper midBindingMapper,
                                   SysDictDataMapper dictDataMapper,
                                   ManagedCacheInvalidationCoordinator cacheInvalidationCoordinator,
                                   AcquiringMidCapabilityProjection midCapabilities,
                                   IsoCountryMapper isoCountryMapper) {
        this.channelInfoMapper = channelInfoMapper;
        this.metadataSchemaMapper = metadataSchemaMapper;
        this.capabilityMapper = capabilityMapper;
        this.capabilityCurrencyMapper = capabilityCurrencyMapper;
        this.capabilityCardBrandMapper = capabilityCardBrandMapper;
        this.midCapabilities = midCapabilities;
        this.isoCountryMapper = isoCountryMapper;
        this.limitRuleMapper = limitRuleMapper;
        this.midConfigMapper = midConfigMapper;
        this.midBindingMapper = midBindingMapper;
        this.dictDataMapper = dictDataMapper;
        this.cacheInvalidationCoordinator = cacheInvalidationCoordinator;
    }

    /**
     * 分页查询渠道基础信息。
     *
     * @param request 渠道状态、业务支持能力和关键字等筛选条件；为空时使用默认分页
     * @return 渠道基础信息分页结果
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public PageResult<ChannelInfoResponse> pageChannels(ChannelInfoQuery request) {
        ChannelInfoQuery query = request == null ? new ChannelInfoQuery() : request;
        Page<ChannelInfoDO> page = channelInfoMapper.selectPage(
                new Page<>(query.safePageNo(), query.safePageSize()),
                Wrappers.<ChannelInfoDO>lambdaQuery()
                        .eq(ChannelInfoDO::getDeleted, NOT_DELETED)
                        .eq(query.getChannelStatus() != null, ChannelInfoDO::getChannelStatus, query.getChannelStatus())
                        .eq(query.getSupportAcquiring() != null, ChannelInfoDO::getSupportAcquiring, query.getSupportAcquiring())
                        .eq(query.getSupportPayout() != null, ChannelInfoDO::getSupportPayout, query.getSupportPayout())
                        .eq(query.getSupport3ds() != null, ChannelInfoDO::getSupport3ds, query.getSupport3ds())
                        .and(StringUtils.hasText(query.getKeyword()), wrapper -> wrapper
                                .like(ChannelInfoDO::getChannelCode, trim(query.getKeyword()))
                                .or().like(ChannelInfoDO::getChannelCnName, trim(query.getKeyword()))
                                .or().like(ChannelInfoDO::getChannelEnName, trim(query.getKeyword())))
                        .orderByAsc(ChannelInfoDO::getSortOrder)
                        .orderByAsc(ChannelInfoDO::getId)
        );
        return PageResult.of(page.getTotal(), page.getCurrent(), page.getSize(),
                page.getRecords().stream().map(this::toChannelResponse).toList());
    }

    /**
     * 查询渠道下拉选项。
     *
     * @return 渠道编码、名称、状态和业务支持能力摘要
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public List<ChannelOption> listChannelOptions() {
        return channelInfoMapper.selectList(Wrappers.<ChannelInfoDO>lambdaQuery()
                        .eq(ChannelInfoDO::getDeleted, NOT_DELETED)
                        .orderByAsc(ChannelInfoDO::getSortOrder)
                        .orderByAsc(ChannelInfoDO::getChannelCode))
                .stream()
                .map(channel -> {
                    ChannelOption option = new ChannelOption();
                    option.setId(channel.getId());
                    option.setChannelCode(channel.getChannelCode());
                    option.setChannelName(channelName(channel));
                    option.setChannelStatus(channel.getChannelStatus());
                    option.setSupportAcquiring(channel.getSupportAcquiring());
                    option.setSupportPayout(channel.getSupportPayout());
                    option.setSupport3ds(channel.getSupport3ds());
                    return option;
                })
                .toList();
    }

    /**
     * 查询渠道基础信息详情。
     *
     * @param id 渠道主键
     * @return 渠道基础信息、支付方式摘要和 MID 参数模板
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public ChannelInfoResponse getChannel(Long id) {
        return toChannelResponse(findChannel(id));
    }

    /**
     * 新增渠道基础信息。
     *
     * @param request 渠道编码、名称、业务支持能力、默认请求地址和 MID 参数模板
     * @return 新增后的渠道基础信息
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public ChannelInfoResponse createChannel(ChannelInfoSaveRequest request) {
        validateChannelRequest(request, null);
        ChannelInfoDO entity = new ChannelInfoDO();
        fillChannel(entity, request, LocalDateTime.now());
        entity.setCreateTime(entity.getUpdateTime());
        entity.setDeleted(NOT_DELETED);
        channelInfoMapper.insert(entity);
        replaceMetadataSchemas(entity, request.getMetadataSchemas());
        return toChannelResponse(entity);
    }

    /**
     * 更新渠道基础信息，并同步替换 MID 参数模板。
     *
     * @param id 渠道主键
     * @param request 渠道基础信息和 MID 参数模板
     * @return 更新后的渠道基础信息
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public ChannelInfoResponse updateChannel(Long id, ChannelInfoSaveRequest request) {
        ChannelInfoDO entity = findChannel(id);
        validateChannelRequest(request, id);
        prepareRouteInvalidationByChannel(entity.getId());
        fillChannel(entity, request, LocalDateTime.now());
        channelInfoMapper.updateById(entity);
        replaceMetadataSchemas(entity, request.getMetadataSchemas());
        return toChannelResponse(entity);
    }

    /**
     * 更新渠道启停状态。
     *
     * @param id 渠道主键
     * @param status 目标状态：0停用，1启用
     * @return 更新后的渠道基础信息
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public ChannelInfoResponse updateChannelStatus(Long id, Integer status) {
        ChannelInfoDO entity = findChannel(id);
        validateStatus(status);
        prepareRouteInvalidationByChannel(entity.getId());
        entity.setChannelStatus(status);
        entity.setUpdateTime(LocalDateTime.now());
        channelInfoMapper.updateById(entity);
        return toChannelResponse(entity);
    }

    /**
     * 软删除渠道基础信息。
     * <p>
     * 渠道存在启用中的支付能力或限额规则时禁止删除，避免后台配置出现悬挂引用。
     *
     * @param id 渠道主键
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void deleteChannel(Long id) {
        ChannelInfoDO entity = findChannel(id);
        if (hasActiveCapability(id) || hasActiveLimit(id)) {
            throw badRequest("渠道存在启用中的能力或限额，不能删除");
        }
        prepareRouteInvalidationByChannel(entity.getId());
        entity.setDeleted(entity.getId());
        entity.setUpdateTime(LocalDateTime.now());
        channelInfoMapper.updateById(entity);
    }

    /**
     * 分页查询渠道支付能力。
     *
     * @param request 渠道、业务类型、支付方式、交易类型和状态等筛选条件
     * @return 支付能力分页结果
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public PageResult<CapabilityResponse> pageCapabilities(CapabilityQuery request) {
        CapabilityQuery query = request == null ? new CapabilityQuery() : request;
        Page<ChannelPaymentCapabilityDO> page = capabilityMapper.selectPage(
                new Page<>(query.safePageNo(), query.safePageSize()),
                buildCapabilityQuery(query)
        );
        Map<Long, ChannelInfoDO> channelMap = channelMap(page.getRecords().stream().map(ChannelPaymentCapabilityDO::getChannelId).toList());
        return PageResult.of(page.getTotal(), page.getCurrent(), page.getSize(),
                page.getRecords().stream().map(row -> toCapabilityResponse(row, channelMap.get(row.getChannelId()))).toList());
    }

    /**
     * 查询渠道支付能力详情。
     *
     * @param id 支付能力主键
     * @return 支付能力详情，包含支持币种和卡品牌
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public CapabilityResponse getCapability(Long id) {
        ChannelPaymentCapabilityDO entity = findCapability(id);
        return toCapabilityResponse(entity, findChannel(entity.getChannelId()));
    }

    /**
     * 新增渠道支付能力。
     *
     * @param request 业务类型、支付方式、交易类型、币种、卡品牌和能力开关配置
     * @return 新增后的支付能力详情
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public CapabilityResponse createCapability(CapabilitySaveRequest request) {
        ChannelInfoDO channel = validateCapabilityRequest(request, null);
        prepareRouteInvalidationByChannel(channel.getId());
        LocalDateTime now = LocalDateTime.now();
        ChannelPaymentCapabilityDO firstEntity = null;
        for (String paymentMethod : request.getPaymentMethods()) {
            request.setPaymentMethod(paymentMethod);
            for (String brand : capabilityBrands(request.getBusinessType(), paymentMethod, request.getCardBrands())) {
                ChannelPaymentCapabilityDO entity = new ChannelPaymentCapabilityDO();
                entity.setCardBrand(brand);
                fillCapability(entity, request, channel, now);
                entity.setCreateTime(now);
                entity.setDeleted(NOT_DELETED);
                capabilityMapper.insert(entity);
                replaceCapabilityCurrencies(entity, request.getCurrencyCodes());
                replaceCapabilityCardBrands(entity, capabilityBrandRelations(entity, request.getCardBrands()));
                if (firstEntity == null) {
                    firstEntity = entity;
                }
            }
        }
        synchronizeMidTransactionTypeScopes(channel.getId(), request.getBusinessType());
        return toCapabilityResponse(firstEntity, channel);
    }

    /**
     * 更新渠道支付能力，并同步替换支持币种和卡品牌范围。
     *
     * @param id 支付能力主键
     * @param request 支付能力配置
     * @return 更新后的支付能力详情
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public CapabilityResponse updateCapability(Long id, CapabilitySaveRequest request) {
        ChannelPaymentCapabilityDO entity = findCapability(id);
        Long previousChannelId = entity.getChannelId();
        String previousBusinessType = entity.getBusinessType();
        ChannelInfoDO channel = validateCapabilityRequest(request, id);
        if (BUSINESS_ACQUIRING.equals(entity.getBusinessType()) || BUSINESS_ACQUIRING.equals(request.getBusinessType())) {
            List<String> brands = capabilityBrands(request.getBusinessType(), request.getPaymentMethod(), request.getCardBrands());
            if (!Objects.equals(entity.getChannelId(), channel.getId())
                    || !Objects.equals(entity.getBusinessType(), request.getBusinessType())
                    || !Objects.equals(entity.getPaymentMethod(), request.getPaymentMethod())
                    || !brands.equals(List.of(capabilityBrandKey(entity)))) {
                throw badRequest("收单支付能力的渠道、业务类型和支付方式不能修改");
            }
        }
        prepareRouteInvalidationByChannel(entity.getChannelId());
        if (!Objects.equals(entity.getChannelId(), channel.getId())) {
            prepareRouteInvalidationByChannel(channel.getId());
        }
        fillCapability(entity, request, channel, LocalDateTime.now());
        capabilityMapper.updateById(entity);
        replaceCapabilityCurrencies(entity, request.getCurrencyCodes());
        if (!hasIndependentCardBrand(entity)) {
            replaceCapabilityCardBrands(entity, capabilityBrandRelations(entity, request.getCardBrands()));
        }
        synchronizeMidTransactionTypeScopes(previousChannelId, previousBusinessType);
        if (!Objects.equals(previousChannelId, entity.getChannelId())
                || !Objects.equals(previousBusinessType, entity.getBusinessType())) {
            synchronizeMidTransactionTypeScopes(entity.getChannelId(), entity.getBusinessType());
        }
        return toCapabilityResponse(entity, channel);
    }

    /**
     * 更新支付能力启停状态。
     *
     * @param id 支付能力主键
     * @param status 目标状态：0停用，1启用
     * @return 更新后的支付能力详情
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public CapabilityResponse updateCapabilityStatus(Long id, Integer status) {
        ChannelPaymentCapabilityDO entity = findCapability(id);
        validateStatus(status);
        if (status == ENABLED) {
            ChannelInfoDO channel = findChannel(entity.getChannelId());
            validateChannelSupportsBusiness(channel, entity.getBusinessType());
        }
        prepareRouteInvalidationByChannel(entity.getChannelId());
        entity.setCapabilityStatus(status);
        entity.setUpdateTime(LocalDateTime.now());
        capabilityMapper.updateById(entity);
        synchronizeMidTransactionTypeScopes(entity.getChannelId(), entity.getBusinessType());
        return toCapabilityResponse(entity, findChannel(entity.getChannelId()));
    }

    /**
     * 更新支付能力的 3DS 和增量授权开关。
     *
     * @param id 支付能力主键
     * @param support3ds 3DS 支持状态；为空表示不变
     * @param supportIncrementalAuthorization 增量授权支持状态；为空表示不变
     * @return 更新后的支付能力详情
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public CapabilityResponse updateCapabilitySupport(Long id, Integer support3ds, Integer supportIncrementalAuthorization) {
        ChannelPaymentCapabilityDO entity = findCapability(id);
        if (support3ds != null) {
            validateStatus(support3ds);
            ChannelInfoDO channel = findChannel(entity.getChannelId());
            if (support3ds == ENABLED && !channelSupports3ds(channel, entity.getBusinessType())) {
                throw badRequest("渠道未开启收单3DS能力，不能开启支付能力3DS");
            }
            entity.setSupport3ds(support3ds);
        }
        if (supportIncrementalAuthorization != null) {
            validateStatus(supportIncrementalAuthorization);
            if (supportIncrementalAuthorization == ENABLED
                    && splitTransactionTypes(entity.getBusinessType(), entity.getTransactionType()).stream().noneMatch(INCREMENTAL_TRANSACTION_TYPES::contains)) {
                throw badRequest("增量授权只允许配置在授权或预授权交易类型下");
            }
            entity.setSupportIncrementalAuthorization(supportIncrementalAuthorization);
        }
        prepareRouteInvalidationByChannel(entity.getChannelId());
        entity.setUpdateTime(LocalDateTime.now());
        capabilityMapper.updateById(entity);
        return toCapabilityResponse(entity, findChannel(entity.getChannelId()));
    }

    /**
     * 软删除渠道支付能力，并同步软删除能力下的币种和卡品牌配置。
     *
     * @param id 支付能力主键
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void deleteCapability(Long id) {
        ChannelPaymentCapabilityDO entity = findCapability(id);
        prepareRouteInvalidationByChannel(entity.getChannelId());
        entity.setDeleted(entity.getId());
        entity.setUpdateTime(LocalDateTime.now());
        capabilityMapper.updateById(entity);
        softDeleteCapabilityChildren(id);
        synchronizeMidTransactionTypeScopes(entity.getChannelId(), entity.getBusinessType());
    }

    /**
     * 分页查询渠道限额规则。
     *
     * @param request 渠道、业务类型、支付方式、卡品牌、限额类型和状态等筛选条件
     * @return 限额规则分页结果
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public PageResult<LimitResponse> pageLimits(LimitQuery request) {
        LimitQuery query = request == null ? new LimitQuery() : request;
        Page<ChannelLimitRuleDO> page = limitRuleMapper.selectPage(
                new Page<>(query.safePageNo(), query.safePageSize()),
                buildLimitQuery(query)
        );
        Map<Long, ChannelInfoDO> channelMap = channelMap(page.getRecords().stream().map(ChannelLimitRuleDO::getChannelId).toList());
        return PageResult.of(page.getTotal(), page.getCurrent(), page.getSize(),
                page.getRecords().stream().map(row -> toLimitResponse(row, channelMap.get(row.getChannelId()))).toList());
    }

    /**
     * 查询渠道限额规则详情。
     *
     * @param id 限额规则主键
     * @return 限额规则详情
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public LimitResponse getLimit(Long id) {
        ChannelLimitRuleDO entity = findLimit(id);
        return toLimitResponse(entity, findChannel(entity.getChannelId()));
    }

    /**
     * 新增单条渠道限额规则。
     *
     * @param request 限额维度、限额类型、金额和状态
     * @return 新增后的限额规则详情
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public LimitResponse createLimit(LimitSaveRequest request) {
        LimitResponse saved = insertLimit(request);
        validateSingleRange(saved.getId(), saved.getLimitType(), saved.getRuleStatus());
        return saved;
    }

    /** 单条和批量共用写入逻辑，交集校验统一在外层写事务提交前完成。 */
    private LimitResponse insertLimit(LimitSaveRequest request) {
        ChannelInfoDO channel = validateLimitRequest(request, null);
        prepareRouteInvalidationByChannel(channel.getId());
        ChannelLimitRuleDO entity = new ChannelLimitRuleDO();
        fillLimit(entity, request, channel, LocalDateTime.now());
        entity.setCreateTime(entity.getUpdateTime());
        entity.setDeleted(NOT_DELETED);
        limitRuleMapper.insert(entity);
        return toLimitResponse(entity, channel);
    }

    /**
     * 批量新增渠道限额规则。
     *
     * @param request 限额规则批量保存请求
     * @return 新增后的限额规则列表
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public List<LimitResponse> createLimits(LimitBatchSaveRequest request) {
        List<LimitSaveRequest> items = validateLimitBatchItems(request);
        validateLimitBatchAmountRelations(items);
        List<LimitResponse> responses = new ArrayList<>();
        for (LimitSaveRequest item : items) {
            responses.add(insertLimit(item));
        }
        responses.forEach(row -> validateSingleRange(row.getId(), row.getLimitType(), row.getRuleStatus()));
        return responses;
    }

    /**
     * 保存同一限额维度下的多周期规则。
     *
     * @param request 同一渠道、业务类型、支付方式和卡品牌下的限额规则集合
     * @return 新增或更新后的限额规则列表
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public List<LimitResponse> saveLimitDimension(LimitBatchSaveRequest request) {
        List<LimitSaveRequest> items = validateLimitBatchItems(request);
        validateSameLimitDimension(items);
        validateLimitBatchAmountRelations(items);
        List<LimitResponse> responses = new ArrayList<>();
        for (LimitSaveRequest item : items) {
            ChannelLimitRuleDO existing = findLimitByScope(item);
            if (existing == null) {
                responses.add(insertLimit(item));
            } else {
                responses.add(replaceLimit(existing.getId(), item));
            }
        }
        responses.forEach(row -> validateSingleRange(row.getId(), row.getLimitType(), row.getRuleStatus()));
        return responses;
    }

    /**
     * 更新单条渠道限额规则。
     *
     * @param id 限额规则主键
     * @param request 限额维度、限额类型、金额和状态
     * @return 更新后的限额规则详情
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public LimitResponse updateLimit(Long id, LimitSaveRequest request) {
        LimitResponse saved = replaceLimit(id, request);
        validateSingleRange(saved.getId(), saved.getLimitType(), saved.getRuleStatus());
        return saved;
    }

    /** 替换一条规则，保留原有权限、维度校验及路由失效逻辑。 */
    private LimitResponse replaceLimit(Long id, LimitSaveRequest request) {
        ChannelLimitRuleDO entity = findLimit(id);
        ChannelInfoDO channel = validateLimitRequest(request, id);
        prepareRouteInvalidationByChannel(entity.getChannelId());
        if (!Objects.equals(entity.getChannelId(), channel.getId())) {
            prepareRouteInvalidationByChannel(channel.getId());
        }
        fillLimit(entity, request, channel, LocalDateTime.now());
        limitRuleMapper.updateById(entity);
        return toLimitResponse(entity, channel);
    }

    /**
     * 更新限额规则启停状态。
     *
     * @param id 限额规则主键
     * @param status 目标状态：0停用，1启用
     * @return 更新后的限额规则详情
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public LimitResponse updateLimitStatus(Long id, Integer status) {
        ChannelLimitRuleDO entity = findLimit(id);
        validateStatus(status);
        prepareRouteInvalidationByChannel(entity.getChannelId());
        entity.setRuleStatus(status);
        entity.setUpdateBy(currentOperatorName());
        entity.setUpdateTime(LocalDateTime.now());
        limitRuleMapper.updateById(entity);
        validateSingleRange(id, entity.getLimitType(), status);
        return toLimitResponse(entity, findChannel(entity.getChannelId()));
    }

    /**
     * 软删除渠道限额规则。
     *
     * @param id 限额规则主键
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void deleteLimit(Long id) {
        ChannelLimitRuleDO entity = findLimit(id);
        prepareRouteInvalidationByChannel(entity.getChannelId());
        entity.setDeleted(entity.getId());
        entity.setUpdateBy(currentOperatorName());
        entity.setUpdateTime(LocalDateTime.now());
        limitRuleMapper.updateById(entity);
    }

    /**
     * 分页查询渠道 MID 配置。
     *
     * @param request 查询条件
     * @return 渠道 MID 分页结果
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public PageResult<ChannelMidConfigResponse> pageMids(ChannelMidConfigQuery request) {
        ChannelMidConfigQuery query = request == null ? new ChannelMidConfigQuery() : request;
        Page<ChannelMidConfigDO> page = midConfigMapper.selectPage(
                new Page<>(query.safePageNo(), query.safePageSize()),
                buildMidQuery(query)
        );
        Map<Long, ChannelInfoDO> channelMap = channelMap(page.getRecords().stream().map(ChannelMidConfigDO::getChannelId).toList());
        var capabilitySnapshot = midCapabilities.load(page.getRecords().stream()
                .filter(row -> BUSINESS_ACQUIRING.equals(row.getBusinessType()))
                .map(ChannelMidConfigDO::getChannelId).distinct().toList());
        return PageResult.of(page.getTotal(), page.getCurrent(), page.getSize(),
                page.getRecords().stream().map(row -> {
                    var response = toMidResponse(row, channelMap.get(row.getChannelId()));
                    if (BUSINESS_ACQUIRING.equals(row.getBusinessType())) {
                        var methodCapabilities = capabilitySnapshot.describe(row, normalizeCode(query.getPaymentMethod())).stream()
                                .filter(method -> AcquiringMidCapabilityProjection.Snapshot.includesBrand(method, normalizeCode(query.getCardBrand())))
                                .toList();
                        if (StringUtils.hasText(query.getPaymentMethod())) {
                            response.setPaymentCapabilities(methodCapabilities);
                        }
                        response.setEffectiveCurrencyCodes(methodCapabilities.stream().filter(MidPaymentCapability::enabled)
                                .flatMap(method -> method.currencyCodes().stream()).distinct().toList());
                        response.setEffectiveDefaultTransactionCurrencies(methodCapabilities.stream().filter(MidPaymentCapability::enabled)
                                .map(MidPaymentCapability::defaultTransactionCurrency).filter(Objects::nonNull).distinct().toList());
                    }
                    return response;
                }).toList());
    }

    /**
     * 查询渠道 MID 配置详情。
     *
     * @param id MID 配置主键
     * @return MID 配置详情
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public ChannelMidConfigResponse getMid(Long id) {
        ChannelMidConfigDO entity = findMid(id);
        ChannelMidConfigResponse response = toMidResponse(entity, findChannel(entity.getChannelId()));
        if (BUSINESS_ACQUIRING.equals(entity.getBusinessType())) {
            response.setPaymentCapabilities(midCapabilities.load(List.of(entity.getChannelId())).describe(entity, ""));
        }
        return response;
    }

    /**
     * 新增渠道 MID 配置。
     *
     * @param request MID 配置参数
     * @return 新增后的 MID 配置
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public ChannelMidConfigResponse createMid(ChannelMidConfigSaveRequest request) {
        boolean inheritCurrency = BUSINESS_ACQUIRING.equals(normalizeCode(request.getBusinessType()))
                && !StringUtils.hasText(request.getDefaultTransactionCurrency());
        ChannelInfoDO channel = validateMidRequest(request, null);
        ChannelMidConfigDO entity = new ChannelMidConfigDO();
        fillMid(entity, request, channel, LocalDateTime.now());
        entity.setInheritTransactionCurrency(inheritCurrency ? ENABLED : DISABLED);
        entity.setCreateTime(entity.getUpdateTime());
        entity.setDeleted(NOT_DELETED);
        midConfigMapper.insert(entity);
        return toMidResponse(entity, channel);
    }

    /**
     * 更新渠道 MID 配置。
     *
     * @param id MID 配置主键
     * @param request MID 配置参数
     * @return 更新后的 MID 配置
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public ChannelMidConfigResponse updateMid(Long id, ChannelMidConfigSaveRequest request) {
        ChannelMidConfigDO entity = findMid(id);
        mergeMetadataValuesForUpdate(entity, request);
        if ((BUSINESS_ACQUIRING.equals(entity.getBusinessType())
                || BUSINESS_ACQUIRING.equals(normalizeCode(request.getBusinessType())))
                && (!Objects.equals(entity.getChannelId(), request.getChannelId())
                || !Objects.equals(entity.getBusinessType(), normalizeCode(request.getBusinessType())))) {
            throw badRequest("渠道和业务类型在创建 MID 后不可修改");
        }
        boolean explicitDefault = BUSINESS_ACQUIRING.equals(entity.getBusinessType())
                && request.getDefaultTransactionCurrency() != null;
        ChannelInfoDO channel = validateMidRequest(request, entity);
        if (explicitDefault) {
            // 路由按该标记选择能力或 MID 默认币种，显式保存后应使用 MID 值。
            entity.setInheritTransactionCurrency(DISABLED);
        }
        prepareRouteInvalidationByMid(entity.getId());
        fillMid(entity, request, channel, LocalDateTime.now());
        midConfigMapper.updateById(entity);
        refreshBindingChannelMid(entity);
        return toMidResponse(entity, channel);
    }

    /**
     * 更新渠道 MID 启停状态。
     *
     * @param id MID 配置主键
     * @param status 目标状态
     * @return 更新后的 MID 配置
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public ChannelMidConfigResponse updateMidStatus(Long id, Integer status) {
        validateStatus(status);
        ChannelMidConfigDO entity = findMid(id);
        if (status == ENABLED) {
            validateChannelSupportsBusiness(findChannel(entity.getChannelId()), entity.getBusinessType());
        }
        prepareRouteInvalidationByMid(entity.getId());
        entity.setMidStatus(status);
        entity.setUpdateBy(currentOperatorName());
        entity.setUpdateTime(LocalDateTime.now());
        midConfigMapper.updateById(entity);
        return toMidResponse(entity, findChannel(entity.getChannelId()));
    }

    /**
     * 软删除渠道 MID 配置。
     *
     * @param id MID 配置主键
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void deleteMid(Long id) {
        ChannelMidConfigDO entity = findMid(id);
        if (hasActiveMidBinding(id)) {
            throw badRequest("MID存在启用中的商户绑定，不能删除");
        }
        prepareRouteInvalidationByMid(entity.getId());
        entity.setDeleted(entity.getId());
        entity.setUpdateBy(currentOperatorName());
        entity.setUpdateTime(LocalDateTime.now());
        midConfigMapper.updateById(entity);
    }

    /**
     * 分页查询商户渠道 MID 绑定关系。
     *
     * @param request 查询条件
     * @return 绑定关系分页结果
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public PageResult<MerchantChannelMidBindingResponse> pageMidBindings(MerchantChannelMidBindingQuery request) {
        MerchantChannelMidBindingQuery query = request == null ? new MerchantChannelMidBindingQuery() : request;
        Page<MerchantChannelMidBindingDO> page = midBindingMapper.selectPage(
                new Page<>(query.safePageNo(), query.safePageSize()),
                buildMidBindingQuery(query)
        );
        Map<Long, ChannelInfoDO> channelMap = channelMap(page.getRecords().stream().map(MerchantChannelMidBindingDO::getChannelId).toList());
        Map<Long, ChannelMidConfigDO> midMap = midMap(page.getRecords().stream().map(MerchantChannelMidBindingDO::getMidConfigId).toList());
        return PageResult.of(page.getTotal(), page.getCurrent(), page.getSize(),
                page.getRecords().stream().map(row -> toMidBindingResponse(row, channelMap.get(row.getChannelId()), midMap.get(row.getMidConfigId()))).toList());
    }

    /**
     * 查询商户渠道 MID 绑定详情。
     *
     * @param id 绑定主键
     * @return 绑定详情
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public MerchantChannelMidBindingResponse getMidBinding(Long id) {
        MerchantChannelMidBindingDO entity = findMidBinding(id);
        return toMidBindingResponse(entity, findChannel(entity.getChannelId()), findMid(entity.getMidConfigId()));
    }

    /**
     * 新增商户渠道 MID 绑定。
     *
     * @param request 绑定参数
     * @return 新增后的绑定关系
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public MerchantChannelMidBindingResponse createMidBinding(MerchantChannelMidBindingSaveRequest request) {
        ChannelMidConfigDO mid = validateMidBindingRequest(request, null);
        prepareRouteInvalidation(request.getMerchantId());
        MerchantChannelMidBindingDO entity = new MerchantChannelMidBindingDO();
        fillMidBinding(entity, request, mid, LocalDateTime.now());
        entity.setCreateTime(entity.getUpdateTime());
        entity.setDeleted(NOT_DELETED);
        midBindingMapper.insert(entity);
        publishBindingChange(entity.getMerchantId(), entity);
        return toMidBindingResponse(entity, findChannel(entity.getChannelId()), mid);
    }

    /**
     * 更新商户渠道 MID 绑定。
     *
     * @param id 绑定主键
     * @param request 绑定参数
     * @return 更新后的绑定关系
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public MerchantChannelMidBindingResponse updateMidBinding(Long id, MerchantChannelMidBindingSaveRequest request) {
        MerchantChannelMidBindingDO entity = findMidBinding(id);
        String previousMerchant = entity.getMerchantId();
        ChannelMidConfigDO mid = validateMidBindingRequest(request, id);
        prepareRouteInvalidation(entity.getMerchantId());
        prepareRouteInvalidation(request.getMerchantId());
        fillMidBinding(entity, request, mid, LocalDateTime.now());
        midBindingMapper.updateById(entity);
        publishBindingChange(entity.getMerchantId(), entity);
        if (!Objects.equals(previousMerchant, entity.getMerchantId())) {
            publishBindingChange(previousMerchant, entity);
        }
        return toMidBindingResponse(entity, findChannel(entity.getChannelId()), mid);
    }

    /**
     * 更新商户渠道 MID 绑定状态。
     *
     * @param id 绑定主键
     * @param status 目标状态
     * @return 更新后的绑定关系
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public MerchantChannelMidBindingResponse updateMidBindingStatus(Long id, Integer status) {
        validateStatus(status);
        MerchantChannelMidBindingDO entity = findMidBinding(id);
        if (status == ENABLED) {
            ChannelMidConfigDO mid = findMid(entity.getMidConfigId());
            if (defaultZero(mid.getMidStatus()) != ENABLED) {
                throw badRequest("MID停用时不能启用绑定");
            }
        }
        prepareRouteInvalidation(entity.getMerchantId());
        entity.setBindingStatus(status);
        entity.setUpdateBy(currentOperatorName());
        entity.setUpdateTime(LocalDateTime.now());
        midBindingMapper.updateById(entity);
        publishBindingChange(entity.getMerchantId(), entity);
        return toMidBindingResponse(entity, findChannel(entity.getChannelId()), findMid(entity.getMidConfigId()));
    }

    /**
     * 软删除商户渠道 MID 绑定。
     *
     * @param id 绑定主键
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void deleteMidBinding(Long id) {
        MerchantChannelMidBindingDO entity = findMidBinding(id);
        prepareRouteInvalidation(entity.getMerchantId());
        entity.setDeleted(entity.getId());
        entity.setUpdateBy(currentOperatorName());
        entity.setUpdateTime(LocalDateTime.now());
        midBindingMapper.updateById(entity);
        publishBindingChange(entity.getMerchantId(), entity);
    }

    private void publishBindingChange(String merchantId, MerchantChannelMidBindingDO entity) {
        if (paymentCapabilityEvents != null && entity.getId() != null) {
            paymentCapabilityEvents.publishConfiguration(merchantId, null,
                    "binding:" + entity.getId() + ":" + entity.getUpdateTime(), entity.getUpdateTime());
        }
    }

    /**
     * 校验渠道请求。
     */
    private void validateChannelRequest(ChannelInfoSaveRequest request, Long id) {
        String code = normalizeCode(request.getChannelCode());
        if (!CHANNEL_CODE_PATTERN.matcher(code).matches()) {
            throw badRequest("渠道编码只能包含大写字母、数字、下划线，长度2-64");
        }
        validateStatus(request.getChannelStatus());
        validateStatus(request.getSupportAcquiring());
        validateStatus(request.getSupportPayout());
        validateStatus(request.getSupport3ds());
        if (defaultZero(request.getSupportAcquiring()) != ENABLED) {
            request.setSupport3ds(DISABLED);
        }
        Long count = channelInfoMapper.selectCount(Wrappers.<ChannelInfoDO>lambdaQuery()
                .eq(ChannelInfoDO::getDeleted, NOT_DELETED)
                .eq(ChannelInfoDO::getChannelCode, code)
                .ne(id != null, ChannelInfoDO::getId, id));
        if (count > 0) {
            throw badRequest("渠道编码已存在");
        }
        if (StringUtils.hasText(request.getDefaultRequestUrl())
                && !OutboundHttpUrlPolicy.isStructurallyValid(trim(request.getDefaultRequestUrl()))) {
            throw badRequest("默认请求地址必须以 http:// 或 https:// 开头，并且是合法 URL");
        }
        validateTimeoutSeconds(request.getConnectTimeoutSeconds(), "连接超时时间");
        validateTimeoutSeconds(request.getReadTimeoutSeconds(), "读取超时时间");
        validateMetadataSchemas(request.getMetadataSchemas());
    }

    /**
     * 校验并规范化渠道 MID 配置请求。
     */
    private ChannelInfoDO validateMidRequest(ChannelMidConfigSaveRequest request, ChannelMidConfigDO existing) {
        ChannelInfoDO channel = findChannel(request.getChannelId());
        String businessType = normalizeCode(request.getBusinessType());
        validateBusinessType(businessType);
        validateChannelSupportsBusiness(channel, businessType);
        validateStatus(request.getMidStatus());
        request.setBusinessType(businessType);
        request.setChannelMid(resolveChannelMid(request));
        String mcc = trim(request.getMcc());
        if (mcc == null || !mcc.matches("[0-9]{4}")) {
            throw badRequest("MCC 必须填写 4 位数字");
        }
        request.setMcc(mcc);
        request.setPaymentMethodScope(normalizeScope(request.getPaymentMethodScope(), "支付方式"));
        if (BUSINESS_ACQUIRING.equals(businessType)) {
            validateAcquiringMidScopes(request, existing);
        } else {
            request.setTransactionTypeScope(resolveMidTransactionTypeScope(channel.getId(), businessType, request.getPaymentMethodScope()));
            request.setCardBrandScope(resolveMidCardBrandScope(channel.getId(), businessType, request.getPaymentMethodScope(), request.getCardBrandScope()));
            validateLegacyMidCurrency(request);
            request.setAllowedCountryScope(normalizeScope(request.getAllowedCountryScope(), "允许交易国家范围"));
        }
        request.setDefaultSettlementCurrency(normalizeCode(request.getDefaultSettlementCurrency()));
        assertDictValue("iso_currency", request.getDefaultSettlementCurrency(), true);
        request.setSettlementCycle(normalizeSettlementCycle(request.getSettlementCycle()));
        if (request.getEffectiveTime() != null && request.getExpireTime() != null
                && !request.getExpireTime().isAfter(request.getEffectiveTime())) {
            throw badRequest("MID失效时间必须晚于生效时间");
        }
        validateMetadataValues(channel.getId(), request.getMetadataValueJson());
        Long count = midConfigMapper.selectCount(Wrappers.<ChannelMidConfigDO>lambdaQuery()
                .eq(ChannelMidConfigDO::getDeleted, NOT_DELETED)
                .eq(ChannelMidConfigDO::getChannelId, channel.getId())
                .eq(ChannelMidConfigDO::getChannelMid, trim(request.getChannelMid()))
                .ne(existing != null, ChannelMidConfigDO::getId, existing == null ? null : existing.getId()));
        if (count > 0) {
            throw badRequest("同一渠道下 MID 不能重复");
        }
        return channel;
    }

    /** 收单 MID 保存选定方式，存量范围继续参与计算。 */
    private void validateAcquiringMidScopes(ChannelMidConfigSaveRequest request, ChannelMidConfigDO existing) {
        List<ChannelPaymentCapabilityDO> enabled = listEnabledCapabilities(request.getChannelId(), BUSINESS_ACQUIRING);
        Set<String> enabledMethods = enabled.stream().map(ChannelPaymentCapabilityDO::getPaymentMethod)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        List<String> selected = ALL.equals(request.getPaymentMethodScope())
                ? List.copyOf(enabledMethods) : splitScope(request.getPaymentMethodScope());
        if (selected.isEmpty()) {
            throw badRequest("至少选择一个渠道支付方式");
        }
        for (String method : selected) {
            if (!enabledMethods.contains(method)
                    && (existing == null || !allowsMidValue(existing.getPaymentMethodScope(), method))) {
                throw badRequest("该渠道支付方式不存在启用中的支付能力：" + method);
            }
        }
        // 旧 MID 的 ALL 是长期范围，临时停用某项能力不能改变恢复启用后的准入。
        boolean keepAllMethods = existing != null && ALL.equals(existing.getPaymentMethodScope())
                && ALL.equals(request.getPaymentMethodScope());
        if (!keepAllMethods) {
            request.setPaymentMethodScope(String.join(TRANSACTION_TYPE_SEPARATOR, selected));
        }
        request.setCardBrandScope(resolveAcquiringMidBrands(request, existing, enabled));
        List<ChannelPaymentCapabilityDO> selectedEnabled = selectMidCapabilities(
                enabled, request.getPaymentMethodScope(), request.getCardBrandScope());
        request.setTransactionTypeScope(deriveTransactionTypeScope(BUSINESS_ACQUIRING, selectedEnabled));

        if (existing != null) {
            mergeAcquiringMidScopes(request, existing, selectedEnabled);
            return;
        }
        if (StringUtils.hasText(request.getAllowedCountryScope())
                && !ALL.equals(normalizeCode(request.getAllowedCountryScope()))) {
            throw badRequest("新收单 MID 的交易国家由渠道支付能力确定");
        }
        request.setAllowedCountryScope(ALL);
        if (StringUtils.hasText(request.getDefaultTransactionCurrency())) {
            // 兼容旧的管理端调用，显式提供的币种范围和默认值仍按旧约束校验。
            validateLegacyMidCurrency(request);
            return;
        }
        request.setCurrencyScope(ALL);
        if (selectedEnabled.isEmpty()) {
            throw badRequest("至少选择一个启用中的渠道支付方式");
        }
        request.setDefaultTransactionCurrency(selectedEnabled.get(0).getDefaultTransactionCurrency());
    }

    /** 现管理端省略三项旧字段。仅校验显式变更及其关联约束，不重新推断历史国家和币种。 */
    private void mergeAcquiringMidScopes(ChannelMidConfigSaveRequest request, ChannelMidConfigDO existing,
                                         List<ChannelPaymentCapabilityDO> selected) {
        if (request.getAllowedCountryScope() == null) {
            request.setAllowedCountryScope(existing.getAllowedCountryScope());
        } else {
            String countries = normalizeMidScope(request.getAllowedCountryScope(), "允许交易国家");
            if (!ALL.equals(countries)) {
                List<String> codes = splitScope(countries);
                if (isoCountryMapper.selectCount(Wrappers.<IsoCountryDO>lambdaQuery()
                        .in(IsoCountryDO::getAlpha3Code, codes)
                        .eq(IsoCountryDO::getDeleted, 0)
                        .eq(IsoCountryDO::getStatus, ENABLED)) != codes.size()) {
                    throw badRequest("允许交易国家必须为启用的三位国家码");
                }
            }
            request.setAllowedCountryScope(countries);
        }
        boolean changeScope = request.getCurrencyScope() != null;
        boolean changeDefault = request.getDefaultTransactionCurrency() != null;
        String scope = changeScope ? normalizeMidScope(request.getCurrencyScope(), "交易币种范围")
                : existing.getCurrencyScope();
        request.setCurrencyScope(scope);
        if (!changeDefault) {
            request.setDefaultTransactionCurrency(existing.getDefaultTransactionCurrency());
        } else if (!StringUtils.hasText(request.getDefaultTransactionCurrency())) {
            throw badRequest("默认交易币种不能为空");
        }
        if (!changeScope && !changeDefault) {
            return;
        }
        if (!changeDefault && Integer.valueOf(ENABLED).equals(existing.getInheritTransactionCurrency())) {
            List<String> allowed = splitScope(scope);
            if (!ALL.equals(scope) && (selected.isEmpty() || selected.stream()
                    .anyMatch(item -> !allowed.contains(item.getDefaultTransactionCurrency())))) {
                throw badRequest("交易币种范围必须包含渠道能力继承的默认币种");
            }
            return;
        }
        validateLegacyMidCurrency(request);
    }

    /** 显式空项、混用 ALL 和无效三位编码不能被归一化成放宽后的范围。 */
    private String normalizeMidScope(String value, String fieldName) {
        String scope = normalizeScope(value, fieldName);
        if (scope.length() > 512 || !value.matches("(?i)\\s*[a-z]{3}(?:\\s*,\\s*[a-z]{3})*\\s*")
                || (!ALL.equals(scope) && splitScope(scope).contains(ALL))) {
            throw badRequest(fieldName + "格式不正确");
        }
        return scope;
    }

    private String resolveAcquiringMidBrands(ChannelMidConfigSaveRequest request, ChannelMidConfigDO existing,
                                             List<ChannelPaymentCapabilityDO> capabilities) {
        if (!allowsMidValue(request.getPaymentMethodScope(), PAYMENT_BANK_CARD)) {
            return NONE;
        }
        String scope = normalizeScope(request.getCardBrandScope(), "卡品牌范围");
        if (existing != null && scope.equals(existing.getCardBrandScope())
                && (ALL.equals(scope) || (NONE.equals(scope) && ALL.equals(request.getPaymentMethodScope())))) {
            return scope;
        }
        List<String> enabled = enabledCardBrands(capabilities);
        List<String> selected = ALL.equals(scope) ? enabled : splitScope(scope);
        if (selected.isEmpty() || selected.contains(NONE)) {
            throw badRequest("银行卡支付方式必须选择至少一个卡品牌");
        }
        for (String brand : selected) {
            if (!enabled.contains(brand) && (existing == null
                    || !allowsMidValue(existing.getPaymentMethodScope(), PAYMENT_BANK_CARD)
                    || !allowsMidValue(existing.getCardBrandScope(), brand))) {
                throw badRequest("该银行卡支付能力未绑定启用的卡品牌：" + brand);
            }
        }
        return String.join(TRANSACTION_TYPE_SEPARATOR, selected);
    }

    private void validateLegacyMidCurrency(ChannelMidConfigSaveRequest request) {
        request.setCurrencyScope(normalizeScope(request.getCurrencyScope(), "交易币种范围"));
        validateCurrencyScope(request.getCurrencyScope());
        request.setDefaultTransactionCurrency(normalizeCode(request.getDefaultTransactionCurrency()));
        assertDictValue("iso_currency", request.getDefaultTransactionCurrency(), true);
        validateDefaultTransactionCurrency(request.getChannelId(), request.getBusinessType(),
                request.getPaymentMethodScope(), request.getCardBrandScope(),
                request.getCurrencyScope(), request.getDefaultTransactionCurrency());
    }

    private boolean allowsMidValue(String scope, String value) {
        return ALL.equals(scope) || splitScope(scope).contains(value);
    }

    /**
     * 校验商户渠道 MID 绑定请求。
     */
    private ChannelMidConfigDO validateMidBindingRequest(MerchantChannelMidBindingSaveRequest request, Long id) {
        validateStatus(request.getBindingStatus());
        if (request.getEffectiveTime() != null && request.getExpireTime() != null
                && !request.getExpireTime().isAfter(request.getEffectiveTime())) {
            throw badRequest("绑定失效时间必须晚于生效时间");
        }
        ChannelMidConfigDO mid = findMid(request.getMidConfigId());
        if (defaultZero(request.getBindingStatus()) == ENABLED && defaultZero(mid.getMidStatus()) != ENABLED) {
            throw badRequest("MID停用时不能启用绑定");
        }
        Long count = midBindingMapper.selectCount(Wrappers.<MerchantChannelMidBindingDO>lambdaQuery()
                .eq(MerchantChannelMidBindingDO::getDeleted, NOT_DELETED)
                .eq(MerchantChannelMidBindingDO::getMerchantId, trim(request.getMerchantId()))
                .eq(MerchantChannelMidBindingDO::getMidConfigId, request.getMidConfigId())
                .ne(id != null, MerchantChannelMidBindingDO::getId, id));
        if (count > 0) {
            throw badRequest("同一商户和 MID 不能重复绑定");
        }
        return mid;
    }

    /**
     * 校验渠道元数据字段定义的唯一性、类型和约束。
     */
    private void validateMetadataSchemas(List<ChannelMetadataSchemaItem> schemas) {
        if (schemas == null || schemas.isEmpty()) {
            return;
        }
        Set<String> fieldKeys = new LinkedHashSet<>();
        for (ChannelMetadataSchemaItem schema : schemas) {
            String fieldKey = trim(schema.getFieldKey());
            if (!METADATA_FIELD_KEY_PATTERN.matcher(fieldKey).matches()) {
                throw badRequest("渠道元数据 key 必须以字母开头，仅支持字母、数字、下划线，长度2-64");
            }
            if (!fieldKeys.add(fieldKey)) {
                throw badRequest("渠道元数据 key 不能重复：" + fieldKey);
            }
            if (!StringUtils.hasText(schema.getFieldLabel())) {
                throw badRequest("渠道元数据名称不能为空：" + fieldKey);
            }
            String fieldType = normalizeCode(schema.getFieldType());
            if (!METADATA_FIELD_TYPES.contains(fieldType)) {
                throw badRequest("渠道元数据类型不支持：" + fieldType);
            }
            validateStatus(defaultOne(schema.getRequiredFlag()));
            validateStatus(defaultZero(schema.getSensitiveFlag()));
            validateStatus(defaultOne(schema.getFieldStatus()));
            if (defaultZero(schema.getSensitiveFlag()) == ENABLED && StringUtils.hasText(schema.getDefaultValue())) {
                throw badRequest("敏感元数据字段不能配置默认值：" + fieldKey);
            }
            if (StringUtils.hasText(schema.getValidationRegex())) {
                try {
                    Pattern.compile(schema.getValidationRegex());
                } catch (Exception exception) {
                    throw badRequest("渠道元数据正则表达式不合法：" + fieldKey);
                }
            }
        }
    }

    /**
     * 校验并规范化渠道支付能力请求。
     */
    private ChannelInfoDO validateCapabilityRequest(CapabilitySaveRequest request, Long id) {
        ChannelInfoDO channel = findChannel(request.getChannelId());
        String businessType = normalizeCode(request.getBusinessType());
        List<String> paymentMethods = normalizePaymentMethods(request);
        List<String> transactionTypes = normalizeTransactionTypes(businessType, request.getTransactionTypes(), request.getTransactionType());
        String transactionType = joinTransactionTypes(transactionTypes);
        validateBusinessType(businessType);
        validateChannelSupportsBusiness(channel, businessType);
        paymentMethods.forEach(paymentMethod -> validatePaymentMethod(businessType, paymentMethod));
        transactionTypes.forEach(transactionTypeValue -> assertDictValue(transactionTypeDict(businessType), transactionTypeValue, true));
        if (id != null && paymentMethods.size() > 1) {
            throw badRequest("编辑支付能力时只能选择一个支付方式");
        }
        if (!channelSupports3ds(channel, businessType)) {
            request.setSupport3ds(DISABLED);
        } else if (defaultZero(request.getSupport3ds()) == ENABLED) {
            validateStatus(request.getSupport3ds());
        }
        if (BUSINESS_ACQUIRING.equals(businessType) && transactionTypes.isEmpty()) {
            throw badRequest("收单能力必须配置交易类型");
        }
        if (request.getCapabilityStatus() != null) {
            validateStatus(request.getCapabilityStatus());
        }
        validateStatus(defaultZero(request.getSupport3ds()));
        validateStatus(defaultZero(request.getSupportIncrementalAuthorization()));
        if (defaultZero(request.getSupportIncrementalAuthorization()) == ENABLED
                && transactionTypes.stream().noneMatch(INCREMENTAL_TRANSACTION_TYPES::contains)) {
            throw badRequest("增量授权只允许配置在授权或预授权交易类型下");
        }
        List<String> currencies = normalizeCodes(request.getCurrencyCodes());
        if (currencies.isEmpty()) {
            throw badRequest("允许交易币种不能为空");
        }
        currencies.forEach(currency -> assertDictValue("iso_currency", currency, false));
        String defaultTransactionCurrency = normalizeCode(request.getDefaultTransactionCurrency());
        if (!StringUtils.hasText(defaultTransactionCurrency)) {
            throw badRequest("默认交易币种不能为空");
        }
        if (!currencies.contains(defaultTransactionCurrency)) {
            throw badRequest("默认交易币种必须属于允许币种");
        }
        List<String> cardBrands = normalizeCodes(request.getCardBrands());
        if (paymentMethods.contains(PAYMENT_BANK_CARD)) {
            if (cardBrands.isEmpty()) {
                throw badRequest("银行卡支付能力必须绑定卡品牌");
            }
            cardBrands.forEach(brand -> assertDictValue("card_brand", brand, true));
        } else if (!cardBrands.isEmpty()) {
            throw badRequest("非银行卡支付方式不能绑定卡品牌");
        }
        for (String paymentMethod : paymentMethods) {
            for (String brand : capabilityBrands(businessType, paymentMethod, cardBrands)) {
                Long count = capabilityMapper.selectCount(Wrappers.<ChannelPaymentCapabilityDO>lambdaQuery()
                        .eq(ChannelPaymentCapabilityDO::getDeleted, NOT_DELETED)
                        .eq(ChannelPaymentCapabilityDO::getChannelId, request.getChannelId())
                        .eq(ChannelPaymentCapabilityDO::getBusinessType, businessType)
                        .eq(ChannelPaymentCapabilityDO::getPaymentMethod, paymentMethod)
                        .eq(ChannelPaymentCapabilityDO::getCardBrand, brand)
                        .ne(id != null, ChannelPaymentCapabilityDO::getId, id));
                if (count > 0) {
                    throw badRequest("同一渠道和业务类型下不能重复配置支付方式或卡品牌");
                }
            }
        }
        request.setBusinessType(businessType);
        request.setPaymentMethods(paymentMethods);
        request.setPaymentMethod(paymentMethods.get(0));
        request.setTransactionType(transactionType);
        request.setTransactionTypes(transactionTypes);
        request.setCurrencyCodes(currencies);
        request.setDefaultTransactionCurrency(defaultTransactionCurrency);
        if (StringUtils.hasText(request.getAllowedCountryScope()) && BUSINESS_ACQUIRING.equals(businessType)) {
            String scope = normalizeScope(request.getAllowedCountryScope(), "允许交易国家");
            if (!ALL.equals(scope)) {
                if (!paymentMethods.equals(List.of(PAYMENT_BANK_CARD))) {
                    throw badRequest("当前仅支持为收单卡品牌配置允许交易国家");
                }
                List<String> codes = splitScope(scope);
                if (scope.length() > 512 || codes.contains(ALL) || codes.contains(NONE)
                        || isoCountryMapper.selectCount(Wrappers.<IsoCountryDO>lambdaQuery()
                                .in(IsoCountryDO::getAlpha3Code, codes)
                                .eq(IsoCountryDO::getDeleted, 0)
                                .eq(IsoCountryDO::getStatus, ENABLED)) != codes.size()) {
                    throw badRequest("允许交易国家必须使用启用的三字母国家代码");
                }
            }
            request.setAllowedCountryScope(scope);
        }
        request.setCardBrands(cardBrands);
        return channel;
    }

    private List<String> capabilityBrands(String businessType, String paymentMethod, List<String> cardBrands) {
        return BUSINESS_ACQUIRING.equals(businessType) && PAYMENT_BANK_CARD.equals(paymentMethod)
                ? cardBrands : List.of(NONE);
    }

    private static String capabilityBrandKey(ChannelPaymentCapabilityDO capability) {
        return StringUtils.hasText(capability.getCardBrand()) ? capability.getCardBrand() : NONE;
    }

    private static boolean hasIndependentCardBrand(ChannelPaymentCapabilityDO capability) {
        return !NONE.equals(capabilityBrandKey(capability));
    }

    private List<String> capabilityBrandRelations(ChannelPaymentCapabilityDO capability, List<String> requested) {
        if (hasIndependentCardBrand(capability)) {
            return List.of(capability.getCardBrand());
        }
        return PAYMENT_BANK_CARD.equals(capability.getPaymentMethod()) ? requested : List.of();
    }

    /**
     * 兼容旧版单值请求，同时为新增能力生成稳定去重后的支付方式列表。
     */
    private List<String> normalizePaymentMethods(CapabilitySaveRequest request) {
        List<String> values = request.getPaymentMethods();
        if (values == null || values.isEmpty()) {
            values = StringUtils.hasText(request.getPaymentMethod())
                    ? List.of(request.getPaymentMethod())
                    : List.of();
        }
        List<String> paymentMethods = normalizeCodes(values);
        if (paymentMethods.isEmpty()) {
            throw badRequest("支付方式不能为空");
        }
        return paymentMethods;
    }

    /**
     * 校验并规范化渠道限额规则请求。
     */
    private ChannelInfoDO validateLimitRequest(LimitSaveRequest request, Long id) {
        ChannelInfoDO channel = findChannel(request.getChannelId());
        String businessType = normalizeCode(request.getBusinessType());
        validateBusinessType(businessType);
        String paymentMethod = defaultScope(request.getPaymentMethod());
        String cardBrand = defaultScope(request.getCardBrand());
        String limitType = normalizeCode(request.getLimitType());
        validateChannelSupportsLimitBusiness(channel, businessType, request.getRuleStatus());
        validateLimitPaymentScope(request.getChannelId(), businessType, paymentMethod, cardBrand);
        assertDictValue("channel_limit_type", limitType, true);
        if (request.getLimitAmount() == null || request.getLimitAmount().compareTo(MIN_LIMIT_AMOUNT) < 0) {
            throw badRequest("限额金额必须大于等于0.01");
        }
        validateStatus(request.getRuleStatus());
        Long count = limitRuleMapper.selectCount(Wrappers.<ChannelLimitRuleDO>lambdaQuery()
                .eq(ChannelLimitRuleDO::getDeleted, NOT_DELETED)
                .eq(ChannelLimitRuleDO::getChannelId, request.getChannelId())
                .eq(ChannelLimitRuleDO::getBusinessType, businessType)
                .eq(ChannelLimitRuleDO::getPaymentMethod, paymentMethod)
                .eq(ChannelLimitRuleDO::getCardBrand, cardBrand)
                .eq(ChannelLimitRuleDO::getLimitType, limitType)
                .ne(id != null, ChannelLimitRuleDO::getId, id));
        if (count > 0) {
            throw badRequest("同一渠道、业务类型、支付方式/卡品牌和限额类型不能重复");
        }
        request.setBusinessType(businessType);
        request.setPaymentMethod(paymentMethod);
        request.setCardBrand(cardBrand);
        request.setLimitType(limitType);
        validateLimitAmountRelations(request, id);
        return channel;
    }

    /**
     * 校验渠道批量限额明细完整性。
     */
    private List<LimitSaveRequest> validateLimitBatchItems(LimitBatchSaveRequest request) {
        List<LimitSaveRequest> items = request == null ? List.of() : request.getItems();
        if (items == null || items.isEmpty()) {
            throw badRequest("限额规则不能为空");
        }
        return items;
    }

    /**
     * 校验批量限额属于同一渠道能力维度。
     */
    private void validateSameLimitDimension(List<LimitSaveRequest> items) {
        LimitSaveRequest first = items.get(0);
        String businessType = normalizeCode(first.getBusinessType());
        String paymentMethod = defaultScope(first.getPaymentMethod());
        String cardBrand = defaultScope(first.getCardBrand());
        for (LimitSaveRequest item : items) {
            if (!Objects.equals(first.getChannelId(), item.getChannelId())
                    || !businessType.equals(normalizeCode(item.getBusinessType()))
                    || !paymentMethod.equals(defaultScope(item.getPaymentMethod()))
                    || !cardBrand.equals(defaultScope(item.getCardBrand()))) {
                throw badRequest("维度编辑只能提交同一渠道、业务类型、支付方式和卡品牌下的限额");
            }
        }
    }

    /** 单笔上下限按最终启用范围取交集，任一冲突抛出业务异常使本次写事务整体回滚。 */
    private void validateSingleRange(Long id, String type, Integer status) {
        if (!Integer.valueOf(ENABLED).equals(status) || !("SINGLE_MIN".equals(type) || "SINGLE_MAX".equals(type))) {
            return;
        }
        if (id == null) {
            throw new ServiceException(ApiResultEnum.INTERNAL_SERVER_ERROR);
        }
        if (limitRuleMapper.selectConflictingSingleLimit(id) != null) {
            throw badRequest("单笔最低金额不能高于同一渠道、业务和币种下适用的单笔最高金额，请检查通用、支付方式和卡品牌规则");
        }
    }

    /**
     * 校验渠道批量限额的金额上下限关系。
     */
    private void validateLimitBatchAmountRelations(List<LimitSaveRequest> items) {
        Map<LimitScope, Map<String, BigDecimal>> limitAmountsByScope = new LinkedHashMap<>();
        for (LimitSaveRequest item : items) {
            LimitScope scope = limitScope(item);
            Map<String, BigDecimal> amounts = limitAmountsByScope.computeIfAbsent(
                    scope,
                    currentScope -> existingLimitAmounts(currentScope, null)
            );
            if (StringUtils.hasText(item.getLimitType()) && item.getLimitAmount() != null) {
                amounts.put(normalizeCode(item.getLimitType()), item.getLimitAmount());
            }
        }
        limitAmountsByScope.values().forEach(this::validateLimitAmountRelations);
    }

    /**
     * 合并同维度已有规则并校验限额金额关系。
     */
    private void validateLimitAmountRelations(LimitSaveRequest request, Long id) {
        Map<String, BigDecimal> amounts = existingLimitAmounts(limitScope(request), id);
        amounts.put(request.getLimitType(), request.getLimitAmount());
        validateLimitAmountRelations(amounts);
    }

    /**
     * 校验日、周、月限额之间的金额关系。
     */
    private void validateLimitAmountRelations(Map<String, BigDecimal> amounts) {
        BigDecimal daily = amounts.get(LIMIT_DAILY);
        BigDecimal weekly = amounts.get(LIMIT_WEEKLY);
        BigDecimal monthly = amounts.get(LIMIT_MONTHLY);
        if (daily != null && weekly != null && weekly.compareTo(daily.multiply(WEEKLY_LIMIT_MULTIPLIER)) > 0) {
            throw badRequest("周限额不能超过日限额的7倍");
        }
        if (weekly != null && monthly != null && monthly.compareTo(weekly.multiply(MONTHLY_LIMIT_MULTIPLIER)) > 0) {
            throw badRequest("月限额不能超过周限额的4倍");
        }
    }

    /**
     * 查询渠道同维度已配置的限额金额。
     */
    private Map<String, BigDecimal> existingLimitAmounts(LimitScope scope, Long excludeId) {
        if (scope.channelId() == null || !StringUtils.hasText(scope.businessType())) {
            return new LinkedHashMap<>();
        }
        List<ChannelLimitRuleDO> rows = limitRuleMapper.selectList(Wrappers.<ChannelLimitRuleDO>lambdaQuery()
                .eq(ChannelLimitRuleDO::getDeleted, NOT_DELETED)
                .eq(ChannelLimitRuleDO::getChannelId, scope.channelId())
                .eq(ChannelLimitRuleDO::getBusinessType, scope.businessType())
                .eq(ChannelLimitRuleDO::getPaymentMethod, scope.paymentMethod())
                .eq(ChannelLimitRuleDO::getCardBrand, scope.cardBrand())
                .ne(excludeId != null, ChannelLimitRuleDO::getId, excludeId));
        Map<String, BigDecimal> amounts = new LinkedHashMap<>();
        if (rows == null) {
            return amounts;
        }
        for (ChannelLimitRuleDO row : rows) {
            if (StringUtils.hasText(row.getLimitType()) && row.getLimitAmount() != null) {
                amounts.put(row.getLimitType(), row.getLimitAmount());
            }
        }
        return amounts;
    }

    /**
     * 将分页或批量数量约束在安全范围内。
     */
    private LimitScope limitScope(LimitSaveRequest request) {
        return new LimitScope(
                request.getChannelId(),
                normalizeCode(request.getBusinessType()),
                defaultScope(request.getPaymentMethod()),
                defaultScope(request.getCardBrand())
        );
    }

    /**
     * 按渠道、业务类型、支付方式和币种范围查找重复限额规则。
     */
    private ChannelLimitRuleDO findLimitByScope(LimitSaveRequest request) {
        return limitRuleMapper.selectOne(Wrappers.<ChannelLimitRuleDO>lambdaQuery()
                .eq(ChannelLimitRuleDO::getDeleted, NOT_DELETED)
                .eq(ChannelLimitRuleDO::getChannelId, request.getChannelId())
                .eq(ChannelLimitRuleDO::getBusinessType, normalizeCode(request.getBusinessType()))
                .eq(ChannelLimitRuleDO::getPaymentMethod, defaultScope(request.getPaymentMethod()))
                .eq(ChannelLimitRuleDO::getCardBrand, defaultScope(request.getCardBrand()))
                .eq(ChannelLimitRuleDO::getLimitType, normalizeCode(request.getLimitType())));
    }

    /**
     * 校验渠道能力支持当前限额业务类型。
     */
    private void validateChannelSupportsLimitBusiness(ChannelInfoDO channel, String businessType, Integer ruleStatus) {
        if (BUSINESS_ACQUIRING.equals(businessType) && defaultZero(channel.getSupportAcquiring()) != ENABLED) {
            throw badRequest("渠道未开启收单能力");
        }
        if (BUSINESS_PAYOUT.equals(businessType) && defaultZero(channel.getSupportPayout()) != ENABLED) {
            throw badRequest("渠道未开启代付能力");
        }
        if (defaultZero(ruleStatus) == ENABLED && defaultZero(channel.getChannelStatus()) != ENABLED) {
            throw badRequest("渠道停用时不能启用限额规则");
        }
    }

    /**
     * 校验限额规则引用的支付方式和卡品牌范围。
     */
    private void validateLimitPaymentScope(Long channelId, String businessType, String paymentMethod, String cardBrand) {
        if (ALL.equals(paymentMethod)) {
            if (!ALL.equals(cardBrand)) {
                throw badRequest("渠道级限额不能绑定卡品牌");
            }
            if (!hasEnabledCapability(channelId, businessType, null)) {
                throw badRequest("该渠道业务类型下不存在启用中的支付能力");
            }
            return;
        }

        validatePaymentMethod(businessType, paymentMethod);
        List<ChannelPaymentCapabilityDO> capabilities = listEnabledCapabilities(channelId, businessType).stream()
                .filter(capability -> paymentMethod.equals(capability.getPaymentMethod())).toList();
        if (capabilities.isEmpty()) {
            throw badRequest("该渠道支付方式不存在启用中的支付能力");
        }
        if (!PAYMENT_BANK_CARD.equals(paymentMethod)) {
            if (!ALL.equals(cardBrand)) {
                throw badRequest("非银行卡支付方式不能绑定卡品牌");
            }
        } else if (!ALL.equals(cardBrand)) {
            assertDictValue("card_brand", cardBrand, true);
            if (!enabledCardBrands(capabilities).contains(cardBrand)) {
                throw badRequest("该银行卡支付能力未绑定启用的卡品牌：" + cardBrand);
            }
        }
    }

    /**
     * 填充渠道。
     */
    private void fillChannel(ChannelInfoDO entity, ChannelInfoSaveRequest request, LocalDateTime now) {
        entity.setChannelCode(normalizeCode(request.getChannelCode()));
        entity.setChannelCnName(trim(request.getChannelCnName()));
        entity.setChannelEnName(trim(request.getChannelEnName()));
        entity.setChannelStatus(request.getChannelStatus());
        entity.setSupportAcquiring(request.getSupportAcquiring());
        entity.setSupportPayout(request.getSupportPayout());
        entity.setSupport3ds(request.getSupport3ds());
        entity.setDefaultRequestUrl(trimToNull(request.getDefaultRequestUrl()));
        entity.setDefaultInteractionMode(trimToNull(request.getDefaultInteractionMode()));
        entity.setConnectTimeoutSeconds(defaultTimeout(request.getConnectTimeoutSeconds(), 10));
        entity.setReadTimeoutSeconds(defaultTimeout(request.getReadTimeoutSeconds(), 30));
        entity.setSortOrder(request.getSortOrder() == null ? 0 : request.getSortOrder());
        entity.setRemark(trimToNull(request.getRemark()));
        entity.setUpdateTime(now);
    }

    /**
     * 使用已校验请求填充渠道 MID 配置实体。
     */
    private void fillMid(ChannelMidConfigDO entity, ChannelMidConfigSaveRequest request, ChannelInfoDO channel, LocalDateTime now) {
        String operatorName = currentOperatorName();
        entity.setChannelId(channel.getId());
        entity.setChannelCode(channel.getChannelCode());
        entity.setChannelMid(trim(request.getChannelMid()));
        entity.setMidName(StringUtils.hasText(request.getMidName()) ? trim(request.getMidName()) : trim(request.getChannelMid()));
        entity.setTerminalId(trimToNull(request.getTerminalId()));
        entity.setBusinessType(request.getBusinessType());
        entity.setPaymentMethodScope(request.getPaymentMethodScope());
        entity.setCardBrandScope(request.getCardBrandScope());
        entity.setTransactionTypeScope(request.getTransactionTypeScope());
        entity.setCurrencyScope(request.getCurrencyScope());
        entity.setAllowedCountryScope(request.getAllowedCountryScope());
        entity.setDefaultTransactionCurrency(request.getDefaultTransactionCurrency());
        entity.setDefaultSettlementCurrency(request.getDefaultSettlementCurrency());
        entity.setSettlementCycle(request.getSettlementCycle());
        entity.setSettlementCutoffTime(request.getSettlementCutoffTime());
        entity.setSettlementTimeZone(trim(request.getSettlementTimeZone()));
        entity.setMcc(trimToNull(request.getMcc()));
        entity.setStatementDescriptor(trimToNull(request.getStatementDescriptor()));
        entity.setMetadataValueJson(trimToNull(request.getMetadataValueJson()));
        entity.setMidStatus(request.getMidStatus());
        entity.setEffectiveTime(request.getEffectiveTime());
        entity.setExpireTime(request.getExpireTime());
        entity.setRemark(trimToNull(request.getRemark()));
        if (!StringUtils.hasText(entity.getCreateBy())) {
            entity.setCreateBy(operatorName);
        }
        entity.setUpdateBy(operatorName);
        entity.setUpdateTime(now);
    }

    /**
     * 填充并校验商户渠道 MID 绑定实体。
     */
    private void fillMidBinding(MerchantChannelMidBindingDO entity, MerchantChannelMidBindingSaveRequest request,
                                ChannelMidConfigDO mid, LocalDateTime now) {
        String operatorName = currentOperatorName();
        entity.setMerchantId(trim(request.getMerchantId()));
        entity.setChannelId(mid.getChannelId());
        entity.setChannelCode(mid.getChannelCode());
        entity.setMidConfigId(mid.getId());
        entity.setChannelMid(mid.getChannelMid());
        entity.setBindingStatus(request.getBindingStatus());
        entity.setEffectiveTime(request.getEffectiveTime());
        entity.setExpireTime(request.getExpireTime());
        entity.setRemark(trimToNull(request.getRemark()));
        if (!StringUtils.hasText(entity.getCreateBy())) {
            entity.setCreateBy(operatorName);
        }
        entity.setUpdateBy(operatorName);
        entity.setUpdateTime(now);
    }

    /**
     * 使用已校验请求填充渠道支付能力实体。
     */
    private void fillCapability(ChannelPaymentCapabilityDO entity, CapabilitySaveRequest request,
                                ChannelInfoDO channel, LocalDateTime now) {
        entity.setChannelId(channel.getId());
        entity.setChannelCode(channel.getChannelCode());
        entity.setBusinessType(request.getBusinessType());
        entity.setPaymentMethod(request.getPaymentMethod());
        entity.setTransactionType(request.getTransactionType());
        entity.setDefaultTransactionCurrency(request.getDefaultTransactionCurrency());
        if (BUSINESS_ACQUIRING.equals(request.getBusinessType())) {
            if (StringUtils.hasText(request.getAllowedCountryScope())) {
                entity.setAllowedCountryScope(request.getAllowedCountryScope());
            } else if (!StringUtils.hasText(entity.getAllowedCountryScope())) {
                entity.setAllowedCountryScope(ALL);
            }
        }
        entity.setSupport3ds(defaultZero(request.getSupport3ds()));
        entity.setSupportIncrementalAuthorization(defaultZero(request.getSupportIncrementalAuthorization()));
        entity.setCapabilityStatus(request.getCapabilityStatus());
        entity.setSortOrder(request.getSortOrder() == null ? 0 : request.getSortOrder());
        entity.setRemark(trimToNull(request.getRemark()));
        entity.setUpdateTime(now);
    }

    /**
     * 使用已校验请求填充渠道限额规则实体。
     */
    private void fillLimit(ChannelLimitRuleDO entity, LimitSaveRequest request, ChannelInfoDO channel, LocalDateTime now) {
        String operatorName = currentOperatorName();
        entity.setChannelId(channel.getId());
        entity.setChannelCode(channel.getChannelCode());
        entity.setBusinessType(request.getBusinessType());
        entity.setPaymentMethod(request.getPaymentMethod());
        entity.setCardBrand(request.getCardBrand());
        entity.setLimitType(request.getLimitType());
        entity.setLimitCurrency(USD);
        entity.setLimitAmount(request.getLimitAmount());
        entity.setRuleStatus(request.getRuleStatus());
        entity.setRemark(trimToNull(request.getRemark()));
        if (!StringUtils.hasText(entity.getCreateBy())) {
            entity.setCreateBy(operatorName);
        }
        entity.setUpdateBy(operatorName);
        entity.setUpdateTime(now);
    }

    /**
     * 转换为渠道响应。
     */
    private ChannelInfoResponse toChannelResponse(ChannelInfoDO entity) {
        ChannelInfoResponse response = new ChannelInfoResponse();
        response.setId(entity.getId());
        response.setChannelCode(entity.getChannelCode());
        response.setChannelCnName(entity.getChannelCnName());
        response.setLogoVersion(com.scott.payment.component.core.model.ManagedImageReference.version(entity.getLogoObjectKey()));
        response.setChannelEnName(entity.getChannelEnName());
        response.setChannelStatus(entity.getChannelStatus());
        response.setSupportAcquiring(entity.getSupportAcquiring());
        response.setSupportPayout(entity.getSupportPayout());
        response.setSupport3ds(entity.getSupport3ds());
        response.setDefaultRequestUrl(entity.getDefaultRequestUrl());
        response.setDefaultInteractionMode(entity.getDefaultInteractionMode());
        response.setConnectTimeoutSeconds(entity.getConnectTimeoutSeconds());
        response.setReadTimeoutSeconds(entity.getReadTimeoutSeconds());
        response.setSortOrder(entity.getSortOrder());
        response.setRemark(entity.getRemark());
        response.setCreateTime(entity.getCreateTime());
        response.setUpdateTime(entity.getUpdateTime());
        Map<String, List<String>> methods = capabilityMethods(entity.getId());
        response.setAcquiringPaymentMethods(methods.getOrDefault(BUSINESS_ACQUIRING, List.of()));
        response.setPayoutPaymentMethods(methods.getOrDefault(BUSINESS_PAYOUT, List.of()));
        response.setMetadataSchemas(listMetadataSchemas(entity.getId()));
        return response;
    }

    /**
     * 将渠道 MID 配置实体转换为管理端响应。
     */
    private ChannelMidConfigResponse toMidResponse(ChannelMidConfigDO entity, ChannelInfoDO channel) {
        ChannelMidConfigResponse response = new ChannelMidConfigResponse();
        response.setId(entity.getId());
        response.setChannelId(entity.getChannelId());
        response.setChannelCode(entity.getChannelCode());
        response.setChannelName(channelName(channel));
        response.setChannelMid(entity.getChannelMid());
        response.setMidName(entity.getMidName());
        response.setTerminalId(entity.getTerminalId());
        response.setBusinessType(entity.getBusinessType());
        response.setPaymentMethodScope(entity.getPaymentMethodScope());
        response.setCardBrandScope(entity.getCardBrandScope());
        response.setTransactionTypeScope(entity.getTransactionTypeScope());
        response.setCurrencyScope(entity.getCurrencyScope());
        response.setAllowedCountryScope(entity.getAllowedCountryScope());
        response.setInheritTransactionCurrency(Integer.valueOf(ENABLED).equals(entity.getInheritTransactionCurrency()));
        response.setDefaultTransactionCurrency(entity.getDefaultTransactionCurrency());
        response.setDefaultSettlementCurrency(entity.getDefaultSettlementCurrency());
        response.setSettlementCycle(entity.getSettlementCycle());
        response.setSettlementCutoffTime(entity.getSettlementCutoffTime());
        response.setSettlementTimeZone(entity.getSettlementTimeZone());
        response.setMcc(entity.getMcc());
        response.setStatementDescriptor(entity.getStatementDescriptor());
        response.setMetadataValueJson(maskMetadataJson(entity.getChannelId(), entity.getMetadataValueJson()));
        response.setMidStatus(entity.getMidStatus());
        response.setEffectiveTime(entity.getEffectiveTime());
        response.setExpireTime(entity.getExpireTime());
        response.setRemark(entity.getRemark());
        response.setCreateTime(entity.getCreateTime());
        response.setUpdateTime(entity.getUpdateTime());
        return response;
    }

    /**
     * 转换为商户渠道 MID 绑定响应。
     */
    private MerchantChannelMidBindingResponse toMidBindingResponse(MerchantChannelMidBindingDO entity,
                                                                   ChannelInfoDO channel,
                                                                   ChannelMidConfigDO mid) {
        MerchantChannelMidBindingResponse response = new MerchantChannelMidBindingResponse();
        response.setId(entity.getId());
        response.setMerchantId(entity.getMerchantId());
        response.setChannelId(entity.getChannelId());
        response.setChannelCode(entity.getChannelCode());
        response.setChannelName(channelName(channel));
        response.setMidConfigId(entity.getMidConfigId());
        response.setChannelMid(entity.getChannelMid());
        response.setMidName(mid == null ? null : mid.getMidName());
        response.setBusinessType(mid == null ? null : mid.getBusinessType());
        response.setBindingStatus(entity.getBindingStatus());
        response.setEffectiveTime(entity.getEffectiveTime());
        response.setExpireTime(entity.getExpireTime());
        response.setRemark(entity.getRemark());
        response.setCreateTime(entity.getCreateTime());
        response.setUpdateTime(entity.getUpdateTime());
        return response;
    }

    /**
     * 将渠道支付能力及卡品牌关联转换为管理端响应。
     */
    private CapabilityResponse toCapabilityResponse(ChannelPaymentCapabilityDO entity, ChannelInfoDO channel) {
        CapabilityResponse response = new CapabilityResponse();
        response.setId(entity.getId());
        response.setChannelId(entity.getChannelId());
        response.setChannelCode(entity.getChannelCode());
        response.setChannelName(channelName(channel));
        response.setBusinessType(entity.getBusinessType());
        response.setPaymentMethod(entity.getPaymentMethod());
        response.setTransactionType(entity.getTransactionType());
        response.setTransactionTypes(splitTransactionTypes(entity.getBusinessType(), entity.getTransactionType()));
        response.setCurrencyCodes(listCapabilityCurrencies(entity.getId(), entity.getDefaultTransactionCurrency()));
        response.setDefaultTransactionCurrency(entity.getDefaultTransactionCurrency());
        if (BUSINESS_ACQUIRING.equals(entity.getBusinessType())) {
            response.setAllowedCountryScope(StringUtils.hasText(entity.getAllowedCountryScope())
                    ? entity.getAllowedCountryScope() : ALL);
        }
        response.setCardBrands(hasIndependentCardBrand(entity) ? List.of(entity.getCardBrand())
                : listCapabilityCardBrands(entity.getId()));
        response.setSupport3ds(entity.getSupport3ds());
        response.setSupportIncrementalAuthorization(entity.getSupportIncrementalAuthorization());
        response.setCapabilityStatus(entity.getCapabilityStatus());
        response.setSortOrder(entity.getSortOrder());
        response.setRemark(entity.getRemark());
        response.setCreateTime(entity.getCreateTime());
        response.setUpdateTime(entity.getUpdateTime());
        return response;
    }

    /**
     * 将渠道限额规则实体转换为管理端响应。
     */
    private LimitResponse toLimitResponse(ChannelLimitRuleDO entity, ChannelInfoDO channel) {
        LimitResponse response = new LimitResponse();
        response.setId(entity.getId());
        response.setChannelId(entity.getChannelId());
        response.setChannelCode(entity.getChannelCode());
        response.setChannelName(channelName(channel));
        response.setBusinessType(entity.getBusinessType());
        response.setPaymentMethod(entity.getPaymentMethod());
        response.setCardBrand(entity.getCardBrand());
        response.setLimitType(entity.getLimitType());
        response.setLimitCurrency(entity.getLimitCurrency());
        response.setLimitAmount(entity.getLimitAmount());
        response.setRuleStatus(entity.getRuleStatus());
        response.setRemark(entity.getRemark());
        response.setCreateBy(entity.getCreateBy());
        response.setUpdateBy(entity.getUpdateBy());
        response.setCreateTime(entity.getCreateTime());
        response.setUpdateTime(entity.getUpdateTime());
        return response;
    }

    /**
     * 构建渠道支付能力的筛选和排序条件。
     */
    private LambdaQueryWrapper<ChannelPaymentCapabilityDO> buildCapabilityQuery(CapabilityQuery query) {
        LambdaQueryWrapper<ChannelPaymentCapabilityDO> wrapper = Wrappers.<ChannelPaymentCapabilityDO>lambdaQuery()
                .eq(ChannelPaymentCapabilityDO::getDeleted, NOT_DELETED)
                .eq(query.getChannelId() != null, ChannelPaymentCapabilityDO::getChannelId, query.getChannelId())
                .eq(StringUtils.hasText(query.getBusinessType()), ChannelPaymentCapabilityDO::getBusinessType, normalizeCode(query.getBusinessType()))
                .eq(StringUtils.hasText(query.getPaymentMethod()), ChannelPaymentCapabilityDO::getPaymentMethod, normalizeCode(query.getPaymentMethod()))
                .eq(query.getCapabilityStatus() != null, ChannelPaymentCapabilityDO::getCapabilityStatus, query.getCapabilityStatus())
                .orderByAsc(ChannelPaymentCapabilityDO::getSortOrder)
                .orderByAsc(ChannelPaymentCapabilityDO::getId);
        if (StringUtils.hasText(query.getTransactionType())) {
            String transactionType = normalizeCode(query.getTransactionType());
            wrapper.and(condition -> condition
                    .eq(ChannelPaymentCapabilityDO::getTransactionType, transactionType)
                    .or().likeRight(ChannelPaymentCapabilityDO::getTransactionType, transactionType + TRANSACTION_TYPE_SEPARATOR)
                    .or().like(ChannelPaymentCapabilityDO::getTransactionType, TRANSACTION_TYPE_SEPARATOR + transactionType + TRANSACTION_TYPE_SEPARATOR)
                    .or().likeLeft(ChannelPaymentCapabilityDO::getTransactionType, TRANSACTION_TYPE_SEPARATOR + transactionType));
        }
        List<Long> capabilityIds = capabilityIdsByCurrencyOrBrand(query);
        if (capabilityIds != null) {
            wrapper.in(capabilityIds.isEmpty(), ChannelPaymentCapabilityDO::getId, -1L)
                    .in(!capabilityIds.isEmpty(), ChannelPaymentCapabilityDO::getId, capabilityIds);
        }
        return wrapper;
    }

    /**
     * 构建渠道限额规则的筛选和排序条件。
     */
    private LambdaQueryWrapper<ChannelLimitRuleDO> buildLimitQuery(LimitQuery query) {
        return Wrappers.<ChannelLimitRuleDO>lambdaQuery()
                .eq(ChannelLimitRuleDO::getDeleted, NOT_DELETED)
                .eq(query.getChannelId() != null, ChannelLimitRuleDO::getChannelId, query.getChannelId())
                .eq(StringUtils.hasText(query.getBusinessType()), ChannelLimitRuleDO::getBusinessType, normalizeCode(query.getBusinessType()))
                .eq(StringUtils.hasText(query.getPaymentMethod()), ChannelLimitRuleDO::getPaymentMethod, normalizeCode(query.getPaymentMethod()))
                .eq(StringUtils.hasText(query.getCardBrand()), ChannelLimitRuleDO::getCardBrand, normalizeCode(query.getCardBrand()))
                .eq(StringUtils.hasText(query.getLimitType()), ChannelLimitRuleDO::getLimitType, normalizeCode(query.getLimitType()))
                .eq(query.getRuleStatus() != null, ChannelLimitRuleDO::getRuleStatus, query.getRuleStatus())
                .orderByDesc(ChannelLimitRuleDO::getUpdateTime);
    }

    /**
     * 构建渠道 MID 配置的筛选和排序条件。
     */
    private LambdaQueryWrapper<ChannelMidConfigDO> buildMidQuery(ChannelMidConfigQuery query) {
        return Wrappers.<ChannelMidConfigDO>lambdaQuery()
                .eq(ChannelMidConfigDO::getDeleted, NOT_DELETED)
                .and(StringUtils.hasText(query.getKeyword()), wrapper -> wrapper
                        .like(ChannelMidConfigDO::getChannelMid, trim(query.getKeyword()))
                        .or().like(ChannelMidConfigDO::getMidName, trim(query.getKeyword())))
                .eq(query.getChannelId() != null, ChannelMidConfigDO::getChannelId, query.getChannelId())
                .eq(StringUtils.hasText(query.getChannelCode()), ChannelMidConfigDO::getChannelCode, normalizeCode(query.getChannelCode()))
                .like(StringUtils.hasText(query.getChannelMid()), ChannelMidConfigDO::getChannelMid, trim(query.getChannelMid()))
                .eq(StringUtils.hasText(query.getBusinessType()), ChannelMidConfigDO::getBusinessType, normalizeCode(query.getBusinessType()))
                .and(StringUtils.hasText(query.getPaymentMethod()), wrapper -> wrapper
                        .eq(ChannelMidConfigDO::getPaymentMethodScope, "ALL")
                        .or().apply("FIND_IN_SET({0}, payment_method_scope) > 0", normalizeCode(query.getPaymentMethod())))
                .and(StringUtils.hasText(query.getCardBrand()), wrapper -> wrapper
                        .eq(ChannelMidConfigDO::getCardBrandScope, "ALL")
                        .or().apply("FIND_IN_SET({0}, card_brand_scope) > 0", normalizeCode(query.getCardBrand())))
                .eq(query.getMidStatus() != null, ChannelMidConfigDO::getMidStatus, query.getMidStatus())
                .orderByDesc(ChannelMidConfigDO::getUpdateTime);
    }

    /**
     * 构建商户渠道 MID 绑定查询条件。
     */
    private LambdaQueryWrapper<MerchantChannelMidBindingDO> buildMidBindingQuery(MerchantChannelMidBindingQuery query) {
        LambdaQueryWrapper<MerchantChannelMidBindingDO> wrapper = Wrappers.<MerchantChannelMidBindingDO>lambdaQuery()
                .eq(MerchantChannelMidBindingDO::getDeleted, NOT_DELETED)
                .eq(StringUtils.hasText(query.getMerchantId()), MerchantChannelMidBindingDO::getMerchantId, trim(query.getMerchantId()))
                .eq(query.getChannelId() != null, MerchantChannelMidBindingDO::getChannelId, query.getChannelId())
                .eq(StringUtils.hasText(query.getChannelCode()), MerchantChannelMidBindingDO::getChannelCode, normalizeCode(query.getChannelCode()))
                .eq(query.getMidConfigId() != null, MerchantChannelMidBindingDO::getMidConfigId, query.getMidConfigId())
                .eq(query.getBindingStatus() != null, MerchantChannelMidBindingDO::getBindingStatus, query.getBindingStatus());
        if (StringUtils.hasText(query.getBusinessType())) {
            List<Long> midConfigIds = midConfigMapper.selectList(Wrappers.<ChannelMidConfigDO>lambdaQuery()
                            .select(ChannelMidConfigDO::getId)
                            .eq(ChannelMidConfigDO::getDeleted, NOT_DELETED)
                            .eq(ChannelMidConfigDO::getBusinessType, normalizeCode(query.getBusinessType())))
                    .stream()
                    .map(ChannelMidConfigDO::getId)
                    .toList();
            if (midConfigIds.isEmpty()) {
                wrapper.eq(MerchantChannelMidBindingDO::getMidConfigId, -1L);
            } else {
                wrapper.in(MerchantChannelMidBindingDO::getMidConfigId, midConfigIds);
            }
        }
        return wrapper.orderByDesc(MerchantChannelMidBindingDO::getUpdateTime);
    }

    /**
     * 按币种或支付品牌筛选渠道能力主键。
     */
    private List<Long> capabilityIdsByCurrencyOrBrand(CapabilityQuery query) {
        boolean filterCurrency = StringUtils.hasText(query.getCurrencyCode());
        boolean filterBrand = StringUtils.hasText(query.getCardBrand());
        if (!filterCurrency && !filterBrand) {
            return null;
        }
        Set<Long> ids = null;
        if (filterCurrency) {
            ids = capabilityCurrencyMapper.selectList(Wrappers.<ChannelCapabilityCurrencyDO>lambdaQuery()
                            .eq(ChannelCapabilityCurrencyDO::getDeleted, NOT_DELETED)
                            .eq(ChannelCapabilityCurrencyDO::getCurrencyCode, normalizeCode(query.getCurrencyCode())))
                    .stream().map(ChannelCapabilityCurrencyDO::getCapabilityId).collect(Collectors.toCollection(LinkedHashSet::new));
        }
        if (filterBrand) {
            Set<Long> brandIds = capabilityCardBrandMapper.selectList(Wrappers.<ChannelCapabilityCardBrandDO>lambdaQuery()
                            .eq(ChannelCapabilityCardBrandDO::getDeleted, NOT_DELETED)
                            .eq(ChannelCapabilityCardBrandDO::getCardBrand, normalizeCode(query.getCardBrand())))
                    .stream().map(ChannelCapabilityCardBrandDO::getCapabilityId).collect(Collectors.toCollection(LinkedHashSet::new));
            if (ids == null) {
                ids = brandIds;
            } else {
                ids.retainAll(brandIds);
            }
        }
        return new ArrayList<>(ids == null ? Set.of() : ids);
    }

    /**
     * 替换渠道能力支持的币种集合。
     */
    private void replaceCapabilityCurrencies(ChannelPaymentCapabilityDO capability, List<String> currencies) {
        capabilityCurrencyMapper.selectList(Wrappers.<ChannelCapabilityCurrencyDO>lambdaQuery()
                        .eq(ChannelCapabilityCurrencyDO::getDeleted, NOT_DELETED)
                        .eq(ChannelCapabilityCurrencyDO::getCapabilityId, capability.getId()))
                .forEach(row -> {
                    row.setDeleted(row.getId());
                    row.setUpdateTime(LocalDateTime.now());
                    capabilityCurrencyMapper.updateById(row);
                });
        for (String currency : normalizeCodes(currencies)) {
            ChannelCapabilityCurrencyDO row = new ChannelCapabilityCurrencyDO();
            row.setCapabilityId(capability.getId());
            row.setChannelId(capability.getChannelId());
            row.setChannelCode(capability.getChannelCode());
            row.setCurrencyCode(currency);
            row.setCurrencyStatus(ENABLED);
            row.setCreateTime(LocalDateTime.now());
            row.setUpdateTime(row.getCreateTime());
            row.setDeleted(NOT_DELETED);
            capabilityCurrencyMapper.insert(row);
        }
    }

    /**
     * 替换渠道能力支持的卡品牌集合。
     */
    private void replaceCapabilityCardBrands(ChannelPaymentCapabilityDO capability, List<String> cardBrands) {
        capabilityCardBrandMapper.selectList(Wrappers.<ChannelCapabilityCardBrandDO>lambdaQuery()
                        .eq(ChannelCapabilityCardBrandDO::getDeleted, NOT_DELETED)
                        .eq(ChannelCapabilityCardBrandDO::getCapabilityId, capability.getId()))
                .forEach(row -> {
                    row.setDeleted(row.getId());
                    row.setUpdateTime(LocalDateTime.now());
                    capabilityCardBrandMapper.updateById(row);
                });
        int sort = 1;
        for (String brand : normalizeCodes(cardBrands)) {
            ChannelCapabilityCardBrandDO row = new ChannelCapabilityCardBrandDO();
            row.setCapabilityId(capability.getId());
            row.setChannelId(capability.getChannelId());
            row.setChannelCode(capability.getChannelCode());
            row.setCardBrand(brand);
            row.setBrandStatus(ENABLED);
            row.setSortOrder(sort++);
            row.setCreateTime(LocalDateTime.now());
            row.setUpdateTime(row.getCreateTime());
            row.setDeleted(NOT_DELETED);
            capabilityCardBrandMapper.insert(row);
        }
    }

    /**
     * 软删除渠道能力关联的币种和品牌配置。
     */
    private void softDeleteCapabilityChildren(Long capabilityId) {
        capabilityCurrencyMapper.selectList(Wrappers.<ChannelCapabilityCurrencyDO>lambdaQuery()
                        .eq(ChannelCapabilityCurrencyDO::getDeleted, NOT_DELETED)
                        .eq(ChannelCapabilityCurrencyDO::getCapabilityId, capabilityId))
                .forEach(row -> {
                    row.setDeleted(row.getId());
                    row.setUpdateTime(LocalDateTime.now());
                    capabilityCurrencyMapper.updateById(row);
                });
        capabilityCardBrandMapper.selectList(Wrappers.<ChannelCapabilityCardBrandDO>lambdaQuery()
                        .eq(ChannelCapabilityCardBrandDO::getDeleted, NOT_DELETED)
                        .eq(ChannelCapabilityCardBrandDO::getCapabilityId, capabilityId))
                .forEach(row -> {
                    row.setDeleted(row.getId());
                    row.setUpdateTime(LocalDateTime.now());
                    capabilityCardBrandMapper.updateById(row);
                });
    }

    /**
     * 替换渠道元数据字段定义集合。
     */
    private void replaceMetadataSchemas(ChannelInfoDO channel, List<ChannelMetadataSchemaItem> schemas) {
        LocalDateTime now = LocalDateTime.now();
        String operatorName = currentOperatorName();
        metadataSchemaMapper.selectList(Wrappers.<ChannelMetadataSchemaDO>lambdaQuery()
                        .eq(ChannelMetadataSchemaDO::getDeleted, NOT_DELETED)
                        .eq(ChannelMetadataSchemaDO::getChannelId, channel.getId()))
                .forEach(row -> {
                    row.setDeleted(row.getId());
                    row.setUpdateBy(operatorName);
                    row.setUpdateTime(now);
                    metadataSchemaMapper.updateById(row);
                });
        if (schemas == null || schemas.isEmpty()) {
            return;
        }
        int index = 1;
        for (ChannelMetadataSchemaItem schema : schemas) {
            ChannelMetadataSchemaDO row = new ChannelMetadataSchemaDO();
            row.setChannelId(channel.getId());
            row.setChannelCode(channel.getChannelCode());
            row.setFieldKey(trim(schema.getFieldKey()));
            row.setFieldLabel(trim(schema.getFieldLabel()));
            row.setFieldType(normalizeCode(schema.getFieldType()));
            row.setRequiredFlag(defaultOne(schema.getRequiredFlag()));
            row.setSensitiveFlag(defaultZero(schema.getSensitiveFlag()));
            row.setValidationRegex(trimToNull(schema.getValidationRegex()));
            row.setPlaceholder(trimToNull(schema.getPlaceholder()));
            row.setDefaultValue(defaultZero(schema.getSensitiveFlag()) == ENABLED ? null : trimToNull(schema.getDefaultValue()));
            row.setSortOrder(schema.getSortOrder() == null ? index : schema.getSortOrder());
            row.setFieldStatus(defaultOne(schema.getFieldStatus()));
            row.setCreateBy(operatorName);
            row.setCreateTime(now);
            row.setUpdateBy(operatorName);
            row.setUpdateTime(now);
            row.setDeleted(NOT_DELETED);
            metadataSchemaMapper.insert(row);
            index++;
        }
    }

    /**
     * 查询渠道启用中的元数据字段定义。
     */
    private List<ChannelMetadataSchemaItem> listMetadataSchemas(Long channelId) {
        return metadataSchemaMapper.selectList(Wrappers.<ChannelMetadataSchemaDO>lambdaQuery()
                        .eq(ChannelMetadataSchemaDO::getDeleted, NOT_DELETED)
                        .eq(ChannelMetadataSchemaDO::getChannelId, channelId)
                        .orderByAsc(ChannelMetadataSchemaDO::getSortOrder)
                        .orderByAsc(ChannelMetadataSchemaDO::getId))
                .stream()
                .map(this::toMetadataSchemaItem)
                .toList();
    }

    /**
     * 将渠道元数据字段实体转换为配置响应。
     */
    private ChannelMetadataSchemaItem toMetadataSchemaItem(ChannelMetadataSchemaDO row) {
        ChannelMetadataSchemaItem item = new ChannelMetadataSchemaItem();
        item.setId(row.getId());
        item.setFieldKey(row.getFieldKey());
        item.setFieldLabel(row.getFieldLabel());
        item.setFieldType(row.getFieldType());
        item.setRequiredFlag(row.getRequiredFlag());
        item.setSensitiveFlag(row.getSensitiveFlag());
        item.setValidationRegex(row.getValidationRegex());
        item.setPlaceholder(row.getPlaceholder());
        item.setDefaultValue(row.getDefaultValue());
        item.setSortOrder(row.getSortOrder());
        item.setFieldStatus(row.getFieldStatus());
        return item;
    }

    /**
     * 查询渠道能力支持的币种集合。
     */
    private List<String> listCapabilityCurrencies(Long capabilityId, String defaultTransactionCurrency) {
        List<String> currencies = new ArrayList<>(capabilityCurrencyMapper.selectList(Wrappers.<ChannelCapabilityCurrencyDO>lambdaQuery()
                        .eq(ChannelCapabilityCurrencyDO::getDeleted, NOT_DELETED)
                        .eq(ChannelCapabilityCurrencyDO::getCapabilityId, capabilityId)
                        .orderByAsc(ChannelCapabilityCurrencyDO::getCurrencyCode))
                .stream().map(ChannelCapabilityCurrencyDO::getCurrencyCode).toList());
        String normalizedDefault = normalizeCode(defaultTransactionCurrency);
        if (currencies.remove(normalizedDefault)) {
            currencies.add(0, normalizedDefault);
        }
        return currencies;
    }

    /**
     * 查询指定渠道能力关联的卡品牌编码。
     */
    private List<String> enabledCardBrands(List<ChannelPaymentCapabilityDO> capabilities) {
        return capabilities.stream().filter(row -> PAYMENT_BANK_CARD.equals(row.getPaymentMethod()))
                .flatMap(row -> hasIndependentCardBrand(row) ? java.util.stream.Stream.of(row.getCardBrand())
                        : listCapabilityCardBrands(row.getId()).stream())
                .distinct().toList();
    }

    private List<String> listCapabilityCardBrands(Long capabilityId) {
        return capabilityCardBrandMapper.selectList(Wrappers.<ChannelCapabilityCardBrandDO>lambdaQuery()
                        .eq(ChannelCapabilityCardBrandDO::getDeleted, NOT_DELETED)
                        .eq(ChannelCapabilityCardBrandDO::getCapabilityId, capabilityId)
                        .eq(ChannelCapabilityCardBrandDO::getBrandStatus, ENABLED)
                        .orderByAsc(ChannelCapabilityCardBrandDO::getSortOrder))
                .stream().map(ChannelCapabilityCardBrandDO::getCardBrand).toList();
    }

    /**
     * 解析渠道能力支持的支付方式集合。
     */
    private Map<String, List<String>> capabilityMethods(Long channelId) {
        return capabilityMapper.selectList(Wrappers.<ChannelPaymentCapabilityDO>lambdaQuery()
                        .eq(ChannelPaymentCapabilityDO::getDeleted, NOT_DELETED)
                        .eq(ChannelPaymentCapabilityDO::getChannelId, channelId)
                        .eq(ChannelPaymentCapabilityDO::getCapabilityStatus, ENABLED))
                .stream()
                .collect(Collectors.groupingBy(
                        ChannelPaymentCapabilityDO::getBusinessType,
                        LinkedHashMap::new,
                        Collectors.mapping(ChannelPaymentCapabilityDO::getPaymentMethod,
                                Collectors.collectingAndThen(Collectors.toCollection(LinkedHashSet::new), ArrayList::new))
                ));
    }

    /**
     * 构建渠道编码与名称索引。
     */
    private Map<Long, ChannelInfoDO> channelMap(List<Long> channelIds) {
        if (channelIds == null || channelIds.isEmpty()) {
            return Map.of();
        }
        return channelInfoMapper.selectByIds(channelIds).stream()
                .collect(Collectors.toMap(ChannelInfoDO::getId, row -> row, (left, right) -> left));
    }

    /**
     * 构建渠道 MID 主键索引。
     */
    private Map<Long, ChannelMidConfigDO> midMap(List<Long> midIds) {
        if (midIds == null || midIds.isEmpty()) {
            return Map.of();
        }
        return midConfigMapper.selectByIds(midIds).stream()
                .collect(Collectors.toMap(ChannelMidConfigDO::getId, row -> row, (left, right) -> left));
    }

    /**
     * 查询渠道。
     */
    private ChannelInfoDO findChannel(Long id) {
        ChannelInfoDO entity = channelInfoMapper.selectOne(Wrappers.<ChannelInfoDO>lambdaQuery()
                .eq(ChannelInfoDO::getDeleted, NOT_DELETED)
                .eq(ChannelInfoDO::getId, id));
        if (entity == null) {
            throw new ServiceException(ApiResultEnum.NOT_FOUND.getCode(), "渠道不存在");
        }
        return entity;
    }

    /**
     * 查询未删除的渠道支付能力，不存在时返回业务错误。
     */
    private ChannelPaymentCapabilityDO findCapability(Long id) {
        ChannelPaymentCapabilityDO entity = capabilityMapper.selectOne(Wrappers.<ChannelPaymentCapabilityDO>lambdaQuery()
                .eq(ChannelPaymentCapabilityDO::getDeleted, NOT_DELETED)
                .eq(ChannelPaymentCapabilityDO::getId, id));
        if (entity == null) {
            throw new ServiceException(ApiResultEnum.NOT_FOUND.getCode(), "渠道支付能力不存在");
        }
        return entity;
    }

    /**
     * 查询未删除的渠道限额规则，不存在时返回业务错误。
     */
    private ChannelLimitRuleDO findLimit(Long id) {
        ChannelLimitRuleDO entity = limitRuleMapper.selectOne(Wrappers.<ChannelLimitRuleDO>lambdaQuery()
                .eq(ChannelLimitRuleDO::getDeleted, NOT_DELETED)
                .eq(ChannelLimitRuleDO::getId, id));
        if (entity == null) {
            throw new ServiceException(ApiResultEnum.NOT_FOUND.getCode(), "渠道限额不存在");
        }
        return entity;
    }

    /**
     * 查询未删除的渠道 MID 配置，不存在时返回业务错误。
     */
    private ChannelMidConfigDO findMid(Long id) {
        ChannelMidConfigDO entity = midConfigMapper.selectOne(Wrappers.<ChannelMidConfigDO>lambdaQuery()
                .eq(ChannelMidConfigDO::getDeleted, NOT_DELETED)
                .eq(ChannelMidConfigDO::getId, id));
        if (entity == null) {
            throw new ServiceException(ApiResultEnum.NOT_FOUND.getCode(), "渠道MID配置不存在");
        }
        return entity;
    }

    /**
     * 查询指定商户渠道 MID 绑定记录。
     */
    private MerchantChannelMidBindingDO findMidBinding(Long id) {
        MerchantChannelMidBindingDO entity = midBindingMapper.selectOne(Wrappers.<MerchantChannelMidBindingDO>lambdaQuery()
                .eq(MerchantChannelMidBindingDO::getDeleted, NOT_DELETED)
                .eq(MerchantChannelMidBindingDO::getId, id));
        if (entity == null) {
            throw new ServiceException(ApiResultEnum.NOT_FOUND.getCode(), "商户渠道MID绑定不存在");
        }
        return entity;
    }

    /**
     * 判断渠道能力当前是否生效。
     */
    private boolean hasActiveCapability(Long channelId) {
        return capabilityMapper.selectCount(Wrappers.<ChannelPaymentCapabilityDO>lambdaQuery()
                .eq(ChannelPaymentCapabilityDO::getDeleted, NOT_DELETED)
                .eq(ChannelPaymentCapabilityDO::getChannelId, channelId)
                .eq(ChannelPaymentCapabilityDO::getCapabilityStatus, ENABLED)) > 0;
    }

    /**
     * 判断渠道能力当前是否启用。
     */
    private boolean hasEnabledCapability(Long channelId, String businessType, String paymentMethod) {
        return capabilityMapper.selectCount(Wrappers.<ChannelPaymentCapabilityDO>lambdaQuery()
                .eq(ChannelPaymentCapabilityDO::getDeleted, NOT_DELETED)
                .eq(ChannelPaymentCapabilityDO::getChannelId, channelId)
                .eq(ChannelPaymentCapabilityDO::getBusinessType, businessType)
                .eq(StringUtils.hasText(paymentMethod), ChannelPaymentCapabilityDO::getPaymentMethod, paymentMethod)
                .eq(ChannelPaymentCapabilityDO::getCapabilityStatus, ENABLED)) > 0;
    }

    /**
     * 查询并校验已启用的渠道能力。
     */
    private ChannelPaymentCapabilityDO findEnabledCapability(Long channelId, String businessType, String paymentMethod) {
        return capabilityMapper.selectOne(Wrappers.<ChannelPaymentCapabilityDO>lambdaQuery()
                .eq(ChannelPaymentCapabilityDO::getDeleted, NOT_DELETED)
                .eq(ChannelPaymentCapabilityDO::getChannelId, channelId)
                .eq(ChannelPaymentCapabilityDO::getBusinessType, businessType)
                .eq(ChannelPaymentCapabilityDO::getPaymentMethod, paymentMethod)
                .eq(ChannelPaymentCapabilityDO::getCapabilityStatus, ENABLED));
    }

    /**
     * 判断渠道限额当前是否生效。
     */
    private boolean hasActiveLimit(Long channelId) {
        return limitRuleMapper.selectCount(Wrappers.<ChannelLimitRuleDO>lambdaQuery()
                .eq(ChannelLimitRuleDO::getDeleted, NOT_DELETED)
                .eq(ChannelLimitRuleDO::getChannelId, channelId)
                .eq(ChannelLimitRuleDO::getRuleStatus, ENABLED)) > 0;
    }

    /**
     * 判断商户渠道 MID 绑定当前是否生效。
     */
    private boolean hasActiveMidBinding(Long midConfigId) {
        return midBindingMapper.selectCount(Wrappers.<MerchantChannelMidBindingDO>lambdaQuery()
                .eq(MerchantChannelMidBindingDO::getDeleted, NOT_DELETED)
                .eq(MerchantChannelMidBindingDO::getMidConfigId, midConfigId)
                .eq(MerchantChannelMidBindingDO::getBindingStatus, ENABLED)) > 0;
    }

    /**
     * 刷新商户绑定关系中的渠道 MID 快照。
     */
    private void refreshBindingChannelMid(ChannelMidConfigDO mid) {
        List<MerchantChannelMidBindingDO> bindings = midBindingMapper.selectList(Wrappers.<MerchantChannelMidBindingDO>lambdaQuery()
                .eq(MerchantChannelMidBindingDO::getDeleted, NOT_DELETED)
                .eq(MerchantChannelMidBindingDO::getMidConfigId, mid.getId()));
        LocalDateTime now = LocalDateTime.now();
        for (MerchantChannelMidBindingDO binding : bindings) {
            binding.setChannelId(mid.getChannelId());
            binding.setChannelCode(mid.getChannelCode());
            binding.setChannelMid(mid.getChannelMid());
            binding.setUpdateBy(currentOperatorName());
            binding.setUpdateTime(now);
            midBindingMapper.updateById(binding);
        }
    }

    /**
     * 校验渠道已启用指定业务类型。
     */
    private void validateChannelSupportsBusiness(ChannelInfoDO channel, String businessType) {
        if (BUSINESS_ACQUIRING.equals(businessType) && defaultZero(channel.getSupportAcquiring()) != ENABLED) {
            throw badRequest("渠道未开启收单能力");
        }
        if (BUSINESS_PAYOUT.equals(businessType) && defaultZero(channel.getSupportPayout()) != ENABLED) {
            throw badRequest("渠道未开启代付能力");
        }
        if (defaultZero(channel.getChannelStatus()) != ENABLED) {
            throw badRequest("渠道停用时不能启用能力或规则");
        }
    }

    /**
     * 判断渠道能力是否支持 3DS。
     */
    private boolean channelSupports3ds(ChannelInfoDO channel, String businessType) {
        return BUSINESS_ACQUIRING.equals(businessType)
                && defaultZero(channel.getSupportAcquiring()) == ENABLED
                && defaultZero(channel.getSupport3ds()) == ENABLED;
    }

    /**
     * 校验支付方式。
     */
    private void validatePaymentMethod(String businessType, String paymentMethod) {
        if (BUSINESS_ACQUIRING.equals(businessType)) {
            assertDictValue("acquiring_payment_method", paymentMethod, true);
        } else {
            assertDictValue("payout_payment_method", paymentMethod, true);
        }
    }

    /**
     * 查询渠道已启用的能力集合。
     */
    private List<ChannelPaymentCapabilityDO> listEnabledCapabilities(Long channelId, String businessType) {
        return listMidChannelCapabilities(channelId, businessType, true);
    }

    private List<ChannelPaymentCapabilityDO> listMidChannelCapabilities(Long channelId, String businessType, boolean enabledOnly) {
        return capabilityMapper.selectList(Wrappers.<ChannelPaymentCapabilityDO>lambdaQuery()
                .eq(ChannelPaymentCapabilityDO::getDeleted, NOT_DELETED)
                .eq(ChannelPaymentCapabilityDO::getChannelId, channelId)
                .eq(ChannelPaymentCapabilityDO::getBusinessType, businessType)
                .eq(enabledOnly, ChannelPaymentCapabilityDO::getCapabilityStatus, ENABLED)
                .orderByAsc(ChannelPaymentCapabilityDO::getSortOrder)
                .orderByAsc(ChannelPaymentCapabilityDO::getId));
    }

    /**
     * 按渠道当前启用的支付能力，重新计算已有 MID 的交易类型派生范围。
     *
     * <p>MID 的支付方式范围仍由运营人员独立维护；这里只同步这些支付方式对应的交易类型并集，
     * 不扩大 MID 的支付方式、卡品牌、币种或国家范围。能力全部停用时写入 {@code NONE}，
     * 使路由明确拒绝该 MID，而不是继续使用历史能力。</p>
     *
     * @param channelId 渠道主键
     * @param businessType 业务类型
     **/
    private void synchronizeMidTransactionTypeScopes(Long channelId, String businessType) {
        List<ChannelMidConfigDO> mids = midConfigMapper.selectList(Wrappers.<ChannelMidConfigDO>lambdaQuery()
                .eq(ChannelMidConfigDO::getDeleted, NOT_DELETED)
                .eq(ChannelMidConfigDO::getChannelId, channelId)
                .eq(ChannelMidConfigDO::getBusinessType, businessType));
        if (mids.isEmpty()) {
            return;
        }
        List<ChannelPaymentCapabilityDO> capabilities = listEnabledCapabilities(channelId, businessType);
        LocalDateTime now = LocalDateTime.now();
        String operatorName = currentOperatorName();
        for (ChannelMidConfigDO mid : mids) {
            List<ChannelPaymentCapabilityDO> selectedCapabilities = selectMidCapabilities(
                    capabilities, mid.getPaymentMethodScope(), mid.getCardBrandScope());
            String transactionTypeScope = deriveTransactionTypeScope(businessType, selectedCapabilities);
            if (Objects.equals(transactionTypeScope, mid.getTransactionTypeScope())) {
                continue;
            }
            ChannelMidConfigDO update = new ChannelMidConfigDO();
            update.setId(mid.getId());
            update.setTransactionTypeScope(transactionTypeScope);
            update.setUpdateBy(operatorName);
            update.setUpdateTime(now);
            midConfigMapper.updateById(update);
        }
    }

    /**
     * 查询渠道 MID 继承的能力集合。
     */
    private List<ChannelPaymentCapabilityDO> selectMidCapabilities(
            List<ChannelPaymentCapabilityDO> capabilities, String paymentMethodScope, String cardBrandScope) {
        return capabilities.stream()
                .filter(capability -> allowsMidValue(paymentMethodScope, normalizeCode(capability.getPaymentMethod())))
                .filter(capability -> !hasIndependentCardBrand(capability)
                        || !StringUtils.hasText(cardBrandScope) || allowsMidValue(cardBrandScope, capability.getCardBrand()))
                .toList();
    }

    /**
     * 根据支付能力推导允许的交易类型范围。
     */
    private String deriveTransactionTypeScope(
            String businessType, List<ChannelPaymentCapabilityDO> capabilities) {
        List<String> transactionTypes = capabilities.stream()
                .flatMap(capability -> splitTransactionTypes(businessType, capability.getTransactionType()).stream())
                .distinct()
                .toList();
        return transactionTypes.isEmpty() ? NONE : joinTransactionTypes(transactionTypes);
    }

    /**
     * 解析渠道 MID 支持的交易类型集合。
     */
    private String resolveMidTransactionTypeScope(Long channelId, String businessType, String paymentMethodScope) {
        List<ChannelPaymentCapabilityDO> capabilities = filterMidCapabilities(channelId, businessType, paymentMethodScope);
        String transactionTypeScope = deriveTransactionTypeScope(businessType, capabilities);
        if (NONE.equals(transactionTypeScope)) {
            throw badRequest("所选支付方式未配置启用的交易类型能力");
        }
        return transactionTypeScope;
    }

    /**
     * 解析渠道 MID 支持的卡品牌集合。
     */
    private String resolveMidCardBrandScope(Long channelId, String businessType, String paymentMethodScope, String cardBrandScope) {
        boolean includesBankCard = ALL.equals(paymentMethodScope)
                || splitScope(paymentMethodScope).contains(PAYMENT_BANK_CARD);
        if (!includesBankCard) {
            return NONE;
        }
        ChannelPaymentCapabilityDO bankCardCapability = findEnabledCapability(channelId, businessType, PAYMENT_BANK_CARD);
        if (bankCardCapability == null) {
            throw badRequest("银行卡支付方式不存在启用中的支付能力");
        }
        String normalizedScope = normalizeScope(cardBrandScope, "卡品牌范围");
        if (ALL.equals(normalizedScope)) {
            return ALL;
        }
        for (String cardBrand : splitScope(normalizedScope)) {
            assertDictValue("card_brand", cardBrand, true);
            Long count = capabilityCardBrandMapper.selectCount(Wrappers.<ChannelCapabilityCardBrandDO>lambdaQuery()
                    .eq(ChannelCapabilityCardBrandDO::getDeleted, NOT_DELETED)
                    .eq(ChannelCapabilityCardBrandDO::getCapabilityId, bankCardCapability.getId())
                    .eq(ChannelCapabilityCardBrandDO::getCardBrand, cardBrand)
                    .eq(ChannelCapabilityCardBrandDO::getBrandStatus, ENABLED));
            if (count <= 0) {
                throw badRequest("该银行卡支付能力未绑定启用的卡品牌：" + cardBrand);
            }
        }
        return normalizedScope;
    }

    /**
     * 按 MID 已启用范围筛选渠道能力。
     */
    private List<ChannelPaymentCapabilityDO> filterMidCapabilities(Long channelId, String businessType, String paymentMethodScope) {
        List<ChannelPaymentCapabilityDO> capabilities = listEnabledCapabilities(channelId, businessType);
        if (capabilities.isEmpty()) {
            throw badRequest("该渠道业务类型下不存在启用中的支付能力");
        }
        if (ALL.equals(paymentMethodScope)) {
            return capabilities;
        }
        List<String> methods = splitScope(paymentMethodScope);
        for (String method : methods) {
            validatePaymentMethod(businessType, method);
            if (capabilities.stream().noneMatch(capability -> method.equals(capability.getPaymentMethod()))) {
                throw badRequest("该渠道支付方式不存在启用中的支付能力：" + method);
            }
        }
        return selectMidCapabilities(capabilities, paymentMethodScope, ALL);
    }

    /**
     * 读取并校验数据字典值。
     */
    private void assertDictValue(String dictType, String value, boolean required) {
        if (!StringUtils.hasText(value)) {
            if (required) {
                throw badRequest(dictType + "不能为空");
            }
            return;
        }
        if ("iso_currency".equals(dictType)) {
            return;
        }
        Long count = dictDataMapper.selectCount(Wrappers.<SysDictDataDO>lambdaQuery()
                .eq(SysDictDataDO::getDeleted, NOT_DELETED)
                .eq(SysDictDataDO::getStatus, ENABLED)
                .eq(SysDictDataDO::getDictType, dictType)
                .eq(SysDictDataDO::getDictValue, normalizeCode(value)));
        if (count <= 0) {
            throw badRequest("字典值不存在或未启用：" + dictType + "/" + value);
        }
    }

    /**
     * 校验业务类型。
     */
    private void validateBusinessType(String businessType) {
        if (!BUSINESS_ACQUIRING.equals(businessType) && !BUSINESS_PAYOUT.equals(businessType)) {
            throw badRequest("业务类型必须为 ACQUIRING 或 PAYOUT");
        }
    }

    /**
     * 校验状态。
     */
    private void validateStatus(Integer status) {
        if (status == null || (status != ENABLED && status != DISABLED)) {
            throw badRequest("状态必须为0停用或1启用");
        }
    }

    /**
     * 校验渠道超时秒数处于安全范围。
     */
    private void validateTimeoutSeconds(Integer seconds, String fieldName) {
        if (seconds != null && (seconds <= 0 || seconds > 300)) {
            throw badRequest(fieldName + "必须在1到300秒之间");
        }
    }

    /**
     * 返回配置的超时秒数，未配置时使用给定默认值。
     */
    private int defaultTimeout(Integer seconds, int defaultValue) {
        return seconds == null ? defaultValue : seconds;
    }

    /**
     * 规范化范围。
     */
    private String normalizeScope(String value, String fieldName) {
        if (!StringUtils.hasText(value)) {
            throw badRequest(fieldName + "不能为空");
        }
        if (ALL.equalsIgnoreCase(trim(value))) {
            return ALL;
        }
        return String.join(TRANSACTION_TYPE_SEPARATOR, normalizeCodes(List.of(value.split(TRANSACTION_TYPE_SEPARATOR))));
    }

    /**
     * 校验币种范围。
     */
    private void validateCurrencyScope(String scope) {
        if (ALL.equals(scope)) {
            return;
        }
        for (String value : splitScope(scope)) {
            assertDictValue("iso_currency", value, true);
        }
    }

    /**
     * 默认交易币种必须同时落在 MID 交易币种范围和每个所选支付能力的启用币种中。
     */
    private void validateDefaultTransactionCurrency(Long channelId,
                                                    String businessType,
                                                    String paymentMethodScope,
                                                    String cardBrandScope,
                                                    String currencyScope,
                                                    String defaultTransactionCurrency) {
        if (!ALL.equals(currencyScope) && !splitScope(currencyScope).contains(defaultTransactionCurrency)) {
            throw badRequest("默认交易币种必须属于允许交易币种");
        }
        List<ChannelPaymentCapabilityDO> capabilities = filterMidCapabilities(channelId, businessType, paymentMethodScope);
        Set<Long> capabilityIds = selectMidCapabilities(capabilities, paymentMethodScope, cardBrandScope).stream()
                .map(ChannelPaymentCapabilityDO::getId)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (capabilityIds.isEmpty()) {
            throw badRequest("所选支付方式不存在启用中的支付能力");
        }
        Set<Long> supportedCapabilityIds = capabilityCurrencyMapper.selectList(
                        Wrappers.<ChannelCapabilityCurrencyDO>lambdaQuery()
                                .select(ChannelCapabilityCurrencyDO::getCapabilityId)
                                .in(ChannelCapabilityCurrencyDO::getCapabilityId, capabilityIds)
                                .eq(ChannelCapabilityCurrencyDO::getCurrencyCode, defaultTransactionCurrency)
                                .eq(ChannelCapabilityCurrencyDO::getCurrencyStatus, ENABLED)
                                .eq(ChannelCapabilityCurrencyDO::getDeleted, NOT_DELETED))
                .stream()
                .map(ChannelCapabilityCurrencyDO::getCapabilityId)
                .collect(Collectors.toSet());
        if (!supportedCapabilityIds.containsAll(capabilityIds)) {
            throw badRequest("默认交易币种必须被所选支付方式的渠道能力共同支持");
        }
    }

    /**
     * 规范化并校验渠道 MID 的结算周期。
     */
    private String normalizeSettlementCycle(String value) {
        if (!StringUtils.hasText(value)) {
            throw badRequest("结算周期不能为空");
        }
        String normalized = normalizeCode(value).replace(" ", "");
        if (normalized.matches("^T\\+?\\d{1,3}$")) {
            return "T+" + normalized.substring(normalized.indexOf('T') + 1).replace("+", "");
        }
        throw badRequest("结算周期必须为 T+N 格式");
    }

    /**
     * 将数据范围文本拆分为受控编码集合。
     */
    private List<String> splitScope(String scope) {
        if (!StringUtils.hasText(scope) || ALL.equals(scope)) {
            return List.of();
        }
        return normalizeCodes(List.of(scope.split(TRANSACTION_TYPE_SEPARATOR)));
    }

    /**
     * 按渠道元数据 Schema 校验 MID 元数据的必填项和正则格式。
     *
     * @param channelId 渠道主键
     * @param metadataValueJson MID 元数据 JSON，可能包含渠道密钥等敏感值
     * @throws com.scott.payment.component.core.exception.ServiceException 必填值缺失或格式不合法时抛出
     */
    private void validateMetadataValues(Long channelId, String metadataValueJson) {
        Map<String, Object> values = StringUtils.hasText(metadataValueJson)
                ? JsonUtils.parseObject(metadataValueJson, STRING_OBJECT_MAP_TYPE)
                : Map.of();
        if (values == null) {
            values = Map.of();
        }
        for (ChannelMetadataSchemaItem schema : listMetadataSchemas(channelId)) {
            if (schema.getFieldStatus() != ENABLED) {
                continue;
            }
            Object value = values.get(schema.getFieldKey());
            if (schema.getRequiredFlag() == ENABLED && (value == null || !StringUtils.hasText(String.valueOf(value)))) {
                throw badRequest("MID元数据必填：" + schema.getFieldLabel());
            }
            if (StringUtils.hasText(schema.getValidationRegex()) && value != null && StringUtils.hasText(String.valueOf(value))
                    && !Pattern.compile(schema.getValidationRegex()).matcher(String.valueOf(value)).matches()) {
                throw badRequest("MID元数据格式不合法：" + schema.getFieldLabel());
            }
        }
    }

    /**
     * 从常见渠道商户号元数据字段解析 MID，未提供时回退到显式 channelMid。
     *
     * @param request MID 保存请求
     * @return 去除首尾空白后的渠道 MID
     */
    private String resolveChannelMid(ChannelMidConfigSaveRequest request) {
        String value = firstTextMetadataValue(request.getMetadataValueJson(),
                "merchantId", "merchant_id", "channelMid", "channel_mid", "mid", "midNo", "mid_no", "merchantNo", "merchant_no");
        if (StringUtils.hasText(value)) {
            return trim(value);
        }
        if (StringUtils.hasText(request.getChannelMid())) {
            return trim(request.getChannelMid());
        }
        throw badRequest("MID元数据中缺少渠道MID或商户号");
    }

    /**
     * 按候选字段顺序返回首个有效的文本元数据值。
     */
    private String firstTextMetadataValue(String metadataValueJson, String... keys) {
        Map<String, Object> values = parseMetadataMap(metadataValueJson);
        for (String key : keys) {
            Object value = values.get(key);
            if (value != null && StringUtils.hasText(String.valueOf(value))) {
                return String.valueOf(value);
            }
        }
        return "";
    }

    /**
     * 合并 MID 更新中的敏感元数据，掩码或空值表示保留既有秘密值。
     *
     * <p>仅 Schema 标记为敏感的字段允许保留旧值，普通字段仍以本次请求为准，
     * 避免管理端编辑脱敏响应时意外覆盖渠道密钥。</p>
     *
     * @param entity 已持久化的 MID 配置
     * @param request 本次更新请求
     */
    @SuppressWarnings("unchecked")
    private void mergeMetadataValuesForUpdate(ChannelMidConfigDO entity, ChannelMidConfigSaveRequest request) {
        Map<String, Object> incoming = parseMetadataMap(request.getMetadataValueJson());
        if (incoming.isEmpty() || !StringUtils.hasText(entity.getMetadataValueJson())) {
            return;
        }
        Map<String, Object> existing = parseMetadataMap(entity.getMetadataValueJson());
        if (existing.isEmpty()) {
            return;
        }
        Map<String, Object> merged = new LinkedHashMap<>(incoming);
        for (ChannelMetadataSchemaItem schema : listMetadataSchemas(entity.getChannelId())) {
            if (!shouldMaskMetadata(schema) || !existing.containsKey(schema.getFieldKey())) {
                continue;
            }
            Object submittedValue = incoming.get(schema.getFieldKey());
            if (submittedValue == null || !StringUtils.hasText(String.valueOf(submittedValue))
                    || MASKED_METADATA_VALUE.equals(String.valueOf(submittedValue).trim())) {
                merged.put(schema.getFieldKey(), existing.get(schema.getFieldKey()));
            }
        }
        request.setMetadataValueJson(JsonUtils.toJsonString(merged));
    }

    /**
     * 将 MID 元数据 JSON 解析为键值映射。
     *
     * @param metadataValueJson 元数据 JSON
     * @return 元数据映射；输入为空或 JSON 结果为空时返回空映射
     */
    private Map<String, Object> parseMetadataMap(String metadataValueJson) {
        if (!StringUtils.hasText(metadataValueJson)) {
            return Map.of();
        }
        Map<String, Object> values = JsonUtils.parseObject(metadataValueJson, STRING_OBJECT_MAP_TYPE);
        return values == null ? Map.of() : values;
    }

    /**
     * 按渠道 Schema 将敏感 MID 元数据替换为固定掩码后再返回管理端。
     *
     * @param channelId 渠道主键
     * @param metadataValueJson 持久化元数据 JSON，可能包含渠道秘密值
     * @return 敏感字段已替换为掩码的 JSON
     */
    private String maskMetadataJson(Long channelId, String metadataValueJson) {
        if (!StringUtils.hasText(metadataValueJson)) {
            return metadataValueJson;
        }
        Map<String, Object> values = parseMetadataMap(metadataValueJson);
        if (values.isEmpty()) {
            return metadataValueJson;
        }
        Map<String, Object> masked = new LinkedHashMap<>(values);
        for (ChannelMetadataSchemaItem schema : listMetadataSchemas(channelId)) {
            if (!masked.containsKey(schema.getFieldKey()) || !shouldMaskMetadata(schema)) {
                continue;
            }
            masked.put(schema.getFieldKey(), MASKED_METADATA_VALUE);
        }
        return JsonUtils.toJsonString(masked);
    }

    /**
     * 判断元数据字段返回管理端前是否需要脱敏。
     */
    private boolean shouldMaskMetadata(ChannelMetadataSchemaItem schema) {
        return defaultZero(schema.getSensitiveFlag()) == ENABLED || isSensitiveMetadataType(schema.getFieldType());
    }

    /**
     * 判断字段类型是否天然包含敏感信息。
     */
    private boolean isSensitiveMetadataType(String fieldType) {
        return Set.of("PASSWORD", "PRIVATE_KEY").contains(normalizeCode(fieldType));
    }

    /**
     * 规范化交易类型。
     */
    private String normalizeTransactionType(String businessType, String transactionType) {
        if (BUSINESS_PAYOUT.equals(businessType)) {
            return normalizeTransactionTypes(businessType, null, transactionType).stream()
                    .collect(Collectors.joining(TRANSACTION_TYPE_SEPARATOR));
        }
        return normalizeCode(transactionType);
    }

    /**
     * 合并新旧请求字段并规范化交易类型集合。
     */
    private List<String> normalizeTransactionTypes(String businessType, List<String> transactionTypes, String transactionType) {
        List<String> values = new ArrayList<>();
        if (transactionTypes != null) {
            values.addAll(transactionTypes);
        }
        if (values.isEmpty() && StringUtils.hasText(transactionType)) {
            values.addAll(splitTransactionTypes(businessType, transactionType));
        }
        List<String> normalized = normalizeCodes(values);
        if (!BUSINESS_PAYOUT.equals(businessType)) {
            return normalized;
        }
        if (normalized.isEmpty() || normalized.contains(NONE)) {
            return DEFAULT_PAYOUT_TRANSACTION_TYPES;
        }
        return normalized;
    }

    /**
     * 连接交易类型集合用于查询展示。
     */
    private String joinTransactionTypes(List<String> transactionTypes) {
        return String.join(TRANSACTION_TYPE_SEPARATOR, transactionTypes);
    }

    /**
     * 将交易类型文本拆分为编码集合。
     */
    private List<String> splitTransactionTypes(String businessType, String transactionType) {
        if (!StringUtils.hasText(transactionType)) {
            return BUSINESS_PAYOUT.equals(businessType) ? DEFAULT_PAYOUT_TRANSACTION_TYPES : List.of();
        }
        List<String> normalized = normalizeCodes(List.of(transactionType.split(TRANSACTION_TYPE_SEPARATOR)));
        if (BUSINESS_PAYOUT.equals(businessType) && (normalized.isEmpty() || normalized.contains(NONE))) {
            return DEFAULT_PAYOUT_TRANSACTION_TYPES;
        }
        return normalized;
    }

    /**
     * 读取交易类型数据字典索引。
     */
    private String transactionTypeDict(String businessType) {
        return BUSINESS_PAYOUT.equals(businessType) ? PAYOUT_TRANSACTION_TYPE_DICT : "transaction_type";
    }

    /**
     * 返回默认范围。
     */
    private String defaultScope(String value) {
        return StringUtils.hasText(value) ? normalizeCode(value) : ALL;
    }

    /**
     * 规范化渠道或平台编码。
     */
    private String normalizeCode(String value) {
        return trim(value).toUpperCase();
    }

    /**
     * 规范化编码集合，去除空值和重复项。
     */
    private List<String> normalizeCodes(List<String> values) {
        if (values == null) {
            return new ArrayList<>();
        }
        return values.stream()
                .filter(StringUtils::hasText)
                .filter(Objects::nonNull)
                .map(this::normalizeCode)
                .distinct()
                .toList();
    }

    /**
     * 将可为空的开关值转换为默认关闭。
     */
    private int defaultZero(Integer value) {
        return value == null ? 0 : value;
    }

    /**
     * 将可为空的开关值转换为默认启用。
     */
    private int defaultOne(Integer value) {
        return value == null ? 1 : value;
    }

    /**
     * 去除文本首尾空白并保留空值语义。
     */
    private String trim(String value) {
        return value == null ? "" : value.trim();
    }

    /**
     * 去除文本首尾空白并把空串转换为 null。
     */
    private String trimToNull(String value) {
        return StringUtils.hasText(value) ? value.trim() : null;
    }

    /**
     * 查询渠道编码对应的展示名称。
     */
    private String channelName(ChannelInfoDO channel) {
        if (channel == null) {
            return "";
        }
        return StringUtils.hasText(channel.getChannelCnName()) ? channel.getChannelCnName() : channel.getChannelEnName();
    }

    /**
     * 在渠道配置写入前登记指定商户的路由永久快照失效意图。
     *
     * @param merchantId 受渠道配置变更影响的商户号
     */
    private void prepareRouteInvalidation(String merchantId) {
        if (!StringUtils.hasText(merchantId)) {
            return;
        }
        cacheInvalidationCoordinator.prepare(PaymentCacheNames.MERCHANT_ROUTE, merchantId.trim());
    }

    /**
     * 查找绑定到指定 MID 的商户并逐一登记路由快照失效。
     *
     * @param midConfigId 发生变更的 MID 配置主键
     */
    private void prepareRouteInvalidationByMid(Long midConfigId) {
        if (midConfigId == null) {
            return;
        }
        midBindingMapper.selectList(Wrappers.<MerchantChannelMidBindingDO>lambdaQuery()
                        .eq(MerchantChannelMidBindingDO::getMidConfigId, midConfigId)
                        .eq(MerchantChannelMidBindingDO::getDeleted, NOT_DELETED))
                .stream()
                .map(MerchantChannelMidBindingDO::getMerchantId)
                .filter(StringUtils::hasText)
                .distinct()
                .forEach(this::prepareRouteInvalidation);
    }

    /**
     * 查找指定渠道下全部 MID 绑定商户并逐一登记路由快照失效。
     *
     * <p>渠道启停、请求地址、能力和币种范围都会改变交易选路结果，必须在相应数据库写入前执行。</p>
     *
     * @param channelId 发生变更的渠道主键
     */
    private void prepareRouteInvalidationByChannel(Long channelId) {
        if (channelId == null) {
            return;
        }
        Set<Long> midIds = midConfigMapper.selectList(Wrappers.<ChannelMidConfigDO>lambdaQuery()
                        .eq(ChannelMidConfigDO::getChannelId, channelId)
                        .eq(ChannelMidConfigDO::getDeleted, NOT_DELETED))
                .stream()
                .map(ChannelMidConfigDO::getId)
                .filter(Objects::nonNull)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (midIds.isEmpty()) {
            return;
        }
        midBindingMapper.selectList(Wrappers.<MerchantChannelMidBindingDO>lambdaQuery()
                        .in(MerchantChannelMidBindingDO::getMidConfigId, midIds)
                        .eq(MerchantChannelMidBindingDO::getDeleted, NOT_DELETED))
                .stream()
                .map(MerchantChannelMidBindingDO::getMerchantId)
                .filter(StringUtils::hasText)
                .distinct()
                .forEach(this::prepareRouteInvalidation);
    }

    /**
     * 从可信认证上下文解析当前操作人名称。
     */
    private String currentOperatorName() {
        InternalAuthAccount account = InternalAuthContextHolder.get();
        if (account == null) {
            return "system";
        }
        if (StringUtils.hasText(account.getRealName())) {
            return account.getRealName();
        }
        if (StringUtils.hasText(account.getLoginAccount())) {
            return account.getLoginAccount();
        }
        return "system";
    }

    /**
     * 封装渠道限额的最小值和最大值。
     */
    private record LimitScope(Long channelId, String businessType, String paymentMethod, String cardBrand) {
    }

    /**
     * 构建参数校验失败异常。
     */
    private ServiceException badRequest(String message) {
        return new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), message);
    }
}
