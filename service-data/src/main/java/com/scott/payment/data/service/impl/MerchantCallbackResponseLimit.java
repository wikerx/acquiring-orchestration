package com.scott.payment.data.service.impl;

import org.apache.hc.client5.http.classic.ExecChain;
import org.apache.hc.client5.http.classic.ExecChainHandler;
import org.apache.hc.core5.http.ClassicHttpRequest;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.HttpException;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.springframework.web.client.RestClientException;

import java.io.IOException;

/**
 * 在商户回调专用执行链最外层限制解压后的字节数，先于 Spring 读取正常正文或构造错误异常。
 */
public final class MerchantCallbackResponseLimit implements ExecChainHandler {

    /**
     * 单条回执最多允许 64 KiB，按解压后大小计量。
     */
    static final int MAX_BYTES = 64 * 1024;

    /**
     * 多读一字节区分恰好达限和被截断的回执。超限或读取失败时先丢弃连接，避免关闭时继续排空正文。
     */
    @Override
    public ClassicHttpResponse execute(ClassicHttpRequest request, ExecChain.Scope scope, ExecChain chain)
            throws IOException, HttpException {
        ClassicHttpResponse response = chain.proceed(request, scope);
        if (response.getEntity() == null) {
            return response;
        }
        try {
            var entity = response.getEntity();
            byte[] bytes = entity.getContent().readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) {
                throw new OversizedResponse(response.getCode());
            }
            entity.close();
            response.setEntity(new ByteArrayEntity(bytes, ContentType.parseLenient(entity.getContentType())));
            return response;
        } catch (IOException | RuntimeException failure) {
            scope.execRuntime.discardEndpoint();
            try {
                response.close();
            } catch (IOException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    /**
     * 超限只传递原始状态码，不向异常、日志或重试任务附带响应片段。
     */
    static final class OversizedResponse extends RestClientException {

        private final int status;

        /**
         * 保存分类所需的 HTTP 状态，避免将超限的永久拒绝误判为瞬时故障。
         */
        OversizedResponse(int status) {
            super("merchant callback response exceeds byte limit");
            this.status = status;
        }

        /**
         * 返回服务端已给出的状态码，供原有重试策略分类。
         */
        int status() {
            return status;
        }
    }
}
