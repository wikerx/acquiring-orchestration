package com.scott.payment.channel.payment.api;

import java.math.BigDecimal;

/** dev 环境渠道挡板的钱包托管支付能力，不参与真实资金渠道下单。 */
public interface HostedWalletSimulator {
    record Order(String channelBaseUrl, String apiKey, String channelMerchantId, String number,
                 BigDecimal amount, String currency, String method, String countryCode) {
        @Override
        public String toString() {
            return "HostedWalletOrder[number=" + number + ", method=" + method + "]";
        }
    }

    enum State { READY, APPROVED, PROCESSING, SUCCESS, FAILED, CANCELLED, EXPIRED, UNKNOWN }

    record Result(State state, String transactionId, String redirectUrl, String responseCode) {
        /** 诊断输出只保留状态和应答码，省略钱包跳转信息及渠道凭据。 */
        @Override
        public String toString() {
            return "HostedWalletResult[state=" + state + ", responseCode=" + responseCode + "]";
        }
    }

    /** 判断渠道编码、请求地址和 MID 是否属于可用的模拟路由。 */
    boolean supportsRoute(String channelCode, String requestUrl, String midNo);

    /** 准备模拟钱包订单，浏览器回跳与异步通知使用各自的地址。 */
    Result prepare(Order order, String returnUrl, String notifyUrl);

    /** 查询既有订单快照，调用方据此判断是否仍需等待或提交。 */
    Result query(Order order);

    /** 仅对已获得钱包授权的订单继续提交，避免重复推动已终结的订单。 */
    Result submitApproved(Order order);
}
