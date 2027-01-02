package com.scott.payment.job.exchange.provider;

import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.core.security.ExchangeRateEndpoint;
import com.scott.payment.component.core.security.OutboundHttpUrlPolicy;
import com.scott.payment.job.entity.exchange.ExchangeJobEntities.ExchangeRateSourceDO;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.util.Timeout;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;

/** 汇率采集在建连时校验整组地址，保留原始域名用于 TLS 校验，禁止跳转和自动重试。 */
@Component
class ExchangeRateHttpClient {

    private static final int MAX_BYTES = 4 * 1024 * 1024;

    /** 仅允许发往当前解析器绑定的机构，响应正文不得进入错误信息。 */
    String fetch(ExchangeRateEndpoint endpoint, ExchangeRateSourceDO source) {
        if (source == null || !endpoint.matches(source.getSourceCode(), source.getSourceType(), source.getRequestUrl())) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "汇率采集来源与批准的地址不一致");
        }
        Integer seconds = source.getTimeoutSeconds();
        Timeout timeout = Timeout.ofSeconds(seconds == null || seconds <= 0 ? 10 : seconds);
        HttpGet request = request(source.getRequestUrl());
        request.setHeader("Accept", endpoint == ExchangeRateEndpoint.NBP ? "application/json" : "text/html");
        try (var client = openClient(timeout)) {
            return client.execute(request, response -> {
                if (response.getCode() != 200 || response.getEntity() == null) {
                    throw new ServiceException(ApiResultEnum.INTERNAL_SERVER_ERROR.getCode(),
                            "汇率来源响应异常，status: " + response.getCode());
                }
                try (var body = response.getEntity().getContent()) {
                    byte[] bytes = body.readNBytes(MAX_BYTES + 1);
                    if (bytes.length > MAX_BYTES) {
                        throw new IOException("汇率响应超出大小限制");
                    }
                    return new String(bytes, StandardCharsets.UTF_8);
                }
            });
        } catch (IOException | IllegalArgumentException exception) {
            throw new ServiceException(ApiResultEnum.INTERNAL_SERVER_ERROR.getCode(),
                    "汇率来源请求失败，原因 " + exception.getClass().getSimpleName());
        }
    }

    /** 仅使用完成来源匹配的固定地址构造请求。 */
    HttpGet request(String url) {
        return new HttpGet(url);
    }

    /** 每批请求独立持有连接，响应结束后关闭连接池。 */
    CloseableHttpClient openClient(Timeout timeout) {
        var connections = PoolingHttpClientConnectionManagerBuilder.create()
                .setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(timeout).setSocketTimeout(timeout).build())
                .setDnsResolver(new PublicAddressResolver()).build();
        return HttpClients.custom().setConnectionManager(connections)
                .disableRedirectHandling().disableAutomaticRetries().disableCookieManagement().build();
    }

    /** 使用校验后的同一组公网地址建立连接，避免二次解析。 */
    private static final class PublicAddressResolver implements DnsResolver {
        private final OutboundHttpUrlPolicy policy =
                new OutboundHttpUrlPolicy(OutboundHttpUrlPolicy.Mode.PUBLIC_HTTPS_ONLY);

        /** 拒绝含非公网地址的整组解析结果。 */
        @Override
        public InetAddress[] resolve(String host) throws UnknownHostException {
            return policy.resolveAllowedAddresses(host);
        }

        /** TLS 主机校验沿用已批准的机构域名。 */
        @Override
        public String resolveCanonicalHostname(String host) {
            return host;
        }
    }
}
