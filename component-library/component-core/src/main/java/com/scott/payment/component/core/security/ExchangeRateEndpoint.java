package com.scott.payment.component.core.security;

/** 汇率采集的固定 HTTPS 目标。调整采集协议时必须同步评审来源、解析器与目标路径。 */
public enum ExchangeRateEndpoint {

    /** 中国银行外汇牌价页面。 */
    BOC("WEB", "https://www.boc.cn/sourcedb/whpj/"),
    /** 波兰国家银行买卖价表，仅支持 C 表 JSON。 */
    NBP("API", "https://api.nbp.pl/api/exchangerates/tables/C?format=json");

    private final String type;
    private final String url;

    ExchangeRateEndpoint(String type, String url) {
        this.type = type;
        this.url = url;
    }

    /** 整串匹配使端口、用户信息、查询参数和路径均不能由配置另行指定。 */
    public boolean matches(String sourceCode, String sourceType, String requestUrl) {
        return name().equals(sourceCode) && type.equals(sourceType) && url.equals(requestUrl);
    }

    /** 线下来源不接入网络采集，也不能使用已登记机构的编码。 */
    public static boolean permits(String sourceCode, String sourceType, String requestUrl) {
        for (ExchangeRateEndpoint endpoint : values()) {
            if (endpoint.name().equals(sourceCode)) {
                return endpoint.matches(sourceCode, sourceType, requestUrl);
            }
        }
        return "MANUAL".equals(sourceType) || "IMPORT".equals(sourceType);
    }
}
