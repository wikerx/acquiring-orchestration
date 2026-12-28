package com.scott.payment.component.mq.email;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * 两端队列生产和消费使用一致的 SMTP 配置摘要。指纹和正文共同受既有邮件密文的认证保护。
 * 不保存密码或路由明文，历史无绑定记录不能通过重新读取当前账号补签。
 */
public record SmtpDeliveryBinding(String fingerprint, boolean approved) {

    private static final String VERSION = "smtp1:";

    /**
     * 按固定字段顺序编码，区分空值、空串与字段边界；凭据版本直接取随机化后的密码密文。
     */
    public static SmtpDeliveryBinding of(boolean approved, Object... fields) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (Object field : fields) {
                String value = field == null ? "-" : field.toString();
                String prefix = field == null ? "null:" : value.length() + ":";
                digest.update(prefix.getBytes(StandardCharsets.UTF_8));
                digest.update(value.getBytes(StandardCharsets.UTF_8));
            }
            return new SmtpDeliveryBinding(HexFormat.of().formatHex(digest.digest()), approved);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("email configuration fingerprint unavailable", exception);
        }
    }

    /**
     * 只封装已验证且启用的配置。外部版本前缀使旧进程无法把新格式当作普通邮件正文。
     */
    public String seal(EmailPayloadCrypto crypto, String content) {
        if (!approved || content == null) {
            throw new IllegalStateException("email delivery configuration unavailable");
        }
        return VERSION + crypto.encrypt(VERSION + fingerprint + ":" + content);
    }

    /**
     * 旧格式、未验证或配置已变更时返回空值，调用方须停止自动投递。
     * 密钥服务故障仍按现有异常路径处理，不能误报为配置变更。
     */
    public String open(EmailPayloadCrypto crypto, String envelope) {
        if (!approved || envelope == null || !envelope.startsWith(VERSION)) {
            return null;
        }
        String payload = crypto.decrypt(envelope.substring(VERSION.length()));
        String prefix = VERSION + fingerprint + ":";
        return payload.startsWith(prefix) ? payload.substring(prefix.length()) : null;
    }
}
