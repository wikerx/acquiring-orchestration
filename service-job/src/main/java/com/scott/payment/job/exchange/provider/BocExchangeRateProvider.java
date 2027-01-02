package com.scott.payment.job.exchange.provider;

import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.core.security.ExchangeRateEndpoint;
import com.scott.payment.job.dto.exchange.ExchangeRateFetchDTOs.RawRateItem;
import com.scott.payment.job.entity.exchange.ExchangeJobEntities.ExchangeRateSourceDO;
import com.scott.payment.job.exchange.parser.BocExchangeRateHtmlParser;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 中国银行外汇牌价适配器，抓取并解析人民币报价。
 */
@Component
public class BocExchangeRateProvider implements ExchangeRateProvider {

    /**
     * 中国银行汇率源编码，用于匹配汇率源配置。
     */
    public static final String SOURCE_CODE = "BOC";

    private final BocExchangeRateHtmlParser parser;
    private final ExchangeRateHttpClient client;

    /** 每个采集器固定使用本机构的解析器和受控传输。 */
    public BocExchangeRateProvider(BocExchangeRateHtmlParser parser, ExchangeRateHttpClient client) {
        this.client = client;
        this.parser = parser;
    }

    /**
     * 返回中国银行汇率源编码。
     *
     * @return 固定返回 BOC
     */
    @Override
    public String sourceCode() {
        return SOURCE_CODE;
    }

    /**
     * 请求中国银行外汇牌价页面并解析为统一原始报价。
     *
     * @param source 汇率源配置，必须包含 requestUrl 和超时时间
     * @return 原始报价列表
     */
    @Override
    public List<RawRateItem> fetch(ExchangeRateSourceDO source) {
        List<RawRateItem> items = parser.parse(client.fetch(ExchangeRateEndpoint.BOC, source));
        if (items.isEmpty()) {
            throw new ServiceException(ApiResultEnum.INTERNAL_SERVER_ERROR.getCode(), "中行未返回可用报价");
        }
        return items;
    }
}
