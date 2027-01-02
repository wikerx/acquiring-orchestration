package com.scott.payment.job.exchange.provider;

import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.core.security.ExchangeRateEndpoint;
import com.scott.payment.job.dto.exchange.ExchangeRateFetchDTOs.RawRateItem;
import com.scott.payment.job.entity.exchange.ExchangeJobEntities.ExchangeRateSourceDO;
import com.scott.payment.job.exchange.parser.NbpExchangeRateJsonParser;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * NBP 汇率源适配器，调用波兰国家银行 Table C API 并输出统一的外币兑 PLN 原始买卖报价。
 */
@Component
public class NbpExchangeRateProvider implements ExchangeRateProvider {

    /**
     * NBP 汇率源稳定编码，用于 Provider 注册和规则来源匹配。
     */
    public static final String SOURCE_CODE = "NBP";
    private final NbpExchangeRateJsonParser parser;
    private final ExchangeRateHttpClient client;

    /** 每个采集器固定使用本机构的解析器和受控传输。 */
    public NbpExchangeRateProvider(NbpExchangeRateJsonParser parser, ExchangeRateHttpClient client) {
        this.client = client;
        this.parser = parser;
    }

    /**
     * 返回 NBP 汇率源编码。
     *
     * @return 固定返回 NBP
     */
    @Override
    public String sourceCode() {
        return SOURCE_CODE;
    }

    /**
     * 请求 NBP Table C API 并转换为统一原始报价。
     *
     * @param source 汇率源配置，必须包含 requestUrl
     * @return 外币兑 PLN 的即期买入价和即期卖出价
     */
    @Override
    public List<RawRateItem> fetch(ExchangeRateSourceDO source) {
        List<RawRateItem> items = parser.parse(client.fetch(ExchangeRateEndpoint.NBP, source));
        if (items.isEmpty()) {
            throw new ServiceException(ApiResultEnum.INTERNAL_SERVER_ERROR.getCode(), "NBP exchange rate API returned no valid Table C rates");
        }
        return items;
    }
}
