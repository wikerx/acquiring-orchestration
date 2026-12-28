package com.scott.payment.data.service.impl;

import com.sun.net.httpserver.HttpServer;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;

import java.net.InetSocketAddress;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 使用本机临时接收端和单连接池验证回调传输预算，不访问业务库或真实商户。
 */
class MerchantCallbackResponseLimitTests {

    /**
     * 分块、压缩及错误响应在相同位置受限，超限后下一笔仍能使用唯一连接名额。
     */
    @Test
    @Timeout(15)
    void capsDecodedResponsesBeforeConversionAndReleasesPool() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                boolean gzip = path.equals("/gzip");
                if (gzip) {
                    exchange.getResponseHeaders().set("Content-Encoding", "gzip");
                }
                exchange.sendResponseHeaders(path.equals("/error") ? 500 : 200, 0);
                try (var output = gzip ? new GZIPOutputStream(exchange.getResponseBody()) : exchange.getResponseBody()) {
                    output.write(new byte[MerchantCallbackResponseLimit.MAX_BYTES + (path.equals("/exact") ? 0 : 1)]);
                }
            }
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        try (var client = HttpClients.custom()
                .setConnectionManager(PoolingHttpClientConnectionManagerBuilder.create().setMaxConnTotal(1).build())
                .addExecInterceptorFirst("limit", new MerchantCallbackResponseLimit()).build()) {
            var rest = new RestTemplate(new HttpComponentsClientHttpRequestFactory(client));
            for (String path : new String[]{"/over", "/error", "/gzip"}) {
                assertThatThrownBy(() -> rest.getForObject(url + path, byte[].class))
                        .isInstanceOf(MerchantCallbackResponseLimit.OversizedResponse.class);
                assertThat(rest.getForObject(url + "/exact", byte[].class)).hasSize(MerchantCallbackResponseLimit.MAX_BYTES);
            }
        } finally {
            server.stop(0);
        }
    }
}
