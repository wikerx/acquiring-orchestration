package com.scott.payment.openapi.security;

import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 商户 OpenAPI 白名单策略入口。保留原 Bean 名，准入判断只使用本次主库查询的结果。
 */
@Service
public class MerchantOpenApiAccessPolicyCacheService {

    /**
     * 独立代理负责主库路由，避免同类内部调用绕过数据源切换。
     */
    private final MerchantOpenApiAccessPolicyCacheReader policyReader;

    /**
     * @param policyReader 商户白名单主库读取器
     */
    public MerchantOpenApiAccessPolicyCacheService(MerchantOpenApiAccessPolicyCacheReader policyReader) {
        this.policyReader = policyReader;
    }

    /**
     * 失效门禁可能在一次查询期间完成加锁和释放。禁止复用或回填旧策略，避免撤销的 IP 再次生效。
     * 主库异常沿用安全拦截出口，不能降级到历史白名单。
     *
     * @param merchantId 由验签结果确定的商户号
     * @return 本次查询的策略，商户号缺失时返回空策略
     */
    public MerchantOpenApiAccessPolicy findPolicy(String merchantId) {
        if (!StringUtils.hasText(merchantId)) {
            return new MerchantOpenApiAccessPolicy();
        }
        return policyReader.findFresh(merchantId.trim());
    }
}
