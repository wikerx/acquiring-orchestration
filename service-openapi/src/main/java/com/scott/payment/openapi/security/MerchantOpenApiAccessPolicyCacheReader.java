package com.scott.payment.openapi.security;

import com.baomidou.dynamic.datasource.annotation.DS;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.scott.payment.component.db.auth.entity.MerchantIpWhitelistDO;
import com.scott.payment.component.db.auth.mapper.MerchantIpWhitelistMapper;
import com.scott.payment.component.db.constant.DataSourceName;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 商户 OpenAPI 白名单读取器。通过独立的 Spring 代理固定路由到主库。
 */
@Service
public class MerchantOpenApiAccessPolicyCacheReader {

    /**
     * 数据库逻辑未删除标识。
     */
    private static final long NOT_DELETED = 0L;

    /**
     * 数据库启用状态值。
     */
    private static final int ENABLED = 1;

    /**
     * 商户 IP 白名单数据访问组件。
     */
    private final MerchantIpWhitelistMapper whitelistMapper;

    /**
     * 创建商户 OpenAPI 访问策略读取器。
     *
     * @param whitelistMapper 商户 IP 白名单 Mapper
     */
    public MerchantOpenApiAccessPolicyCacheReader(MerchantIpWhitelistMapper whitelistMapper) {
        this.whitelistMapper = whitelistMapper;
    }

    /**
     * 仅读取该商户已审批、已启用且未删除的 IP。无有效记录时返回空策略，由准入服务拒绝。
     *
     * @param merchantId 已规范化的商户号
     * @return 当前生效的白名单策略
     */
    @DS(DataSourceName.MASTER)
    public MerchantOpenApiAccessPolicy findFresh(String merchantId) {
        MerchantOpenApiAccessPolicy policy = new MerchantOpenApiAccessPolicy();
        whitelistMapper.selectList(
                        Wrappers.<MerchantIpWhitelistDO>lambdaQuery()
                                .select(MerchantIpWhitelistDO::getIpValue)
                                .eq(MerchantIpWhitelistDO::getDeleted, NOT_DELETED)
                                .eq(MerchantIpWhitelistDO::getApprovalStatus, ENABLED)
                                .eq(MerchantIpWhitelistDO::getStatus, ENABLED)
                                .eq(MerchantIpWhitelistDO::getMerchantId, merchantId)
                )
                .stream()
                .map(MerchantIpWhitelistDO::getIpValue)
                .filter(StringUtils::hasText)
                .map(String::trim)
                .forEach(policy.getAllowedIps()::add);
        return policy;
    }
}
