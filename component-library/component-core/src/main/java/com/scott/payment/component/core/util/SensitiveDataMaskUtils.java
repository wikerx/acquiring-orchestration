package com.scott.payment.component.core.util;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;

import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.function.UnaryOperator;


/**
 * Sensitive Data Mask Utils 通用函数集合，位于 公共组件库，封装格式化、校验、脱敏、加密、编码或标准化逻辑，调用方以静态方法获取本地计算结果。
 */
public final class SensitiveDataMaskUtils {

    /**
     * 脱敏失败时返回固定占位符，禁止回退输出原文。
     */
    private static final String MASK_FAILED_PLACEHOLDER = "***MASK_FAILED***";

    /**
     * 嵌套 JSON 字符串递归上限，避免异常深度载荷消耗线程栈。
     */
    private static final int MAX_JSON_MASK_DEPTH = 8;

    /**
     * 凭据载荷无法解析时整段遮蔽，避免截断字符串和转义字符绕过逐字段替换。
     */
    private static final Pattern CREDENTIAL_FIELD_NAME_PATTERN = Pattern.compile(
            "(?:smtpPassword|privateKeyPkcs8Base64|loginTicket|otpauthUri)\\s*(?:\"\\s*:|=)",
            Pattern.CASE_INSENSITIVE);

    /**
     * 密钥类字段统一替换为固定星号，禁止日志中出现任何明文片段。
     */
    private static final Pattern SECRET_FIELD_PATTERN = Pattern.compile(
            "(\"(?:password|mid\\.password|oldPassword|newPassword|apiPassword|mid\\.apiPassword|Authorization|accessToken|refreshToken|token|opaqueToken|tokenHash|threeDsReturnToken|threeDsReturnTokenHash|apiToken|authenticationToken|apiKey|secret|apiSecret|secretKey|privateKey|publicKey|merchantKey|merchantSecret|encryptedKey|ciphertext|nonce|iv)\"\\s*:\\s*\")([^\"\\\\]*)(\")",
            Pattern.CASE_INSENSITIVE
    );

    /**
     * 卡号字段保留前 6 后 4，用于 BIN、尾号和链路排查。
     */
    private static final Pattern CARD_FIELD_PATTERN = Pattern.compile(
            "(\"(?:cardNo|cardNumber|pan)\"\\s*:\\s*\")([0-9]{6})([0-9]{1,19})([0-9]{4})(\")",
            Pattern.CASE_INSENSITIVE
    );

    /**
     * IP 与卡 BIN 检索条件可识别具体查询对象，诊断日志中不保留任何明文片段。
     */
    private static final Pattern REFERENCE_LOOKUP_FIELD_PATTERN = Pattern.compile(
            "(\"(?:ipAddress|payerIp|ingressClientIp|cardBin)\"\\s*:\\s*\")([^\"\\\\]*)(\")",
            Pattern.CASE_INSENSITIVE
    );

    /**
     * 交易交互正文中的卡有效期字段脱敏规则。
     */
    private static final Pattern CARD_EXPIRY_FIELD_PATTERN = Pattern.compile(
            "(\"(?:expirationMonth|expirationYear|expiryMonth|expiryYear|expiryDate|cardExpiryMonth|cardExpiryYear|cardExpiryDate)\"\\s*:\\s*\")([^\"\\\\]*)(\")",
            Pattern.CASE_INSENSITIVE
    );

    /**
     * 银行账号、IBAN、Swift/BIC 保留少量定位信息，避免完整账号或银行路由信息进入日志。
     */
    private static final Pattern ACCOUNT_FIELD_PATTERN = Pattern.compile(
            "(\"(?:bankAccount|accountNumber|receiverAccountNo|iban|swiftCode|bic)\"\\s*:\\s*\")([A-Za-z0-9]{4})([A-Za-z0-9\\s-]*)([A-Za-z0-9]{4})(\")",
            Pattern.CASE_INSENSITIVE
    );

    /**
     * 手机号保留前 3 后 4。
     */
    private static final Pattern MOBILE_FIELD_PATTERN = Pattern.compile(
            "(\"(?:mobile|phone|subPhone|payerPhone|customerPhone|billingPhone|cardholderPhone)\"\\s*:\\s*\")([^\"\\\\]*)(\")",
            Pattern.CASE_INSENSITIVE
    );

    /**
     * 邮箱保留首字符和域名。
     */
    private static final Pattern EMAIL_FIELD_PATTERN = Pattern.compile(
            "(\"(?:email|subEmail|payerEmail|customerEmail|billingEmail|cardholderEmail)\"\\s*:\\s*\")([^\"\\\\@]*)(@[^\"\\\\]*)(\")",
            Pattern.CASE_INSENSITIVE
    );

    /**
     * 证件字段统一隐藏，避免身份证和护照号泄露。
     */
    private static final Pattern ID_FIELD_PATTERN = Pattern.compile(
            "(\"(?:idCard|idNumber|identityNumber|nationalId|passportNo|documentNumber)\"\\s*:\\s*\")([^\"\\\\]*)(\")",
            Pattern.CASE_INSENSITIVE
    );

    /**
     * 安全码、CAVV 等认证敏感数据统一隐藏。
     */
    private static final Pattern SECURITY_CODE_PATTERN = Pattern.compile(
            "(\"(?:securityCode|cvv|cvc|cavv|threeDSSessionData|threeDSMethodData|paReq|paRes|cres|md)\"\\s*:\\s*\")([^\"\\\\]*)(\")",
            Pattern.CASE_INSENSITIVE
    );

    /**
     * 姓名、地址、客户标识和设备指纹不保留明文片段。
     */
    private static final Pattern PERSONAL_FIELD_PATTERN = Pattern.compile(
            "(\"(?:firstName|lastName|cardholderName|nameOnCard|legalPerson|enterprise|company|companyName|subName|subCompanyName|customerId|deviceFingerprint|address|billingAddress|shippingAddress|merchantBillingAddress|street|subStreet)\"\\s*:\\s*\")([^\"\\\\]*)(\")",
            Pattern.CASE_INSENSITIVE
    );

    /**
     * 商户网站、通知和结果页 URL 可能携带路径或查询参数，普通日志中不保留原值。
     */
    private static final Pattern MERCHANT_WEBSITE_FIELD_PATTERN = Pattern.compile(
            "(\"(?:merchantWebsite|callbackUrl|redirectUrl|checkoutUrl)\"\\s*:\\s*\")([^\"\\\\]*)(\")",
            Pattern.CASE_INSENSITIVE
    );

    /**
     * URL encoded 表单中的 3DS 敏感字段统一隐藏。
     */
    private static final Pattern FORM_SECRET_FIELD_PATTERN = Pattern.compile(
            "((?:^|[&?])(?:threeDSSessionData|threeDSMethodData|PaReq|PaRes|cres|MD|threeDsReturnToken|opaqueToken|token)=)([^&\"'\\\\\\s]*)",
            Pattern.CASE_INSENSITIVE
    );

    /**
     * 私有构造方法，禁止外部实例化该脱敏支撑类型。
     */
    private SensitiveDataMaskUtils() {
    }

    /**
     * 对 JSON 文本中的敏感字段执行统一脱敏。
     *
     * @param json 原始 JSON 文本
     * @return 脱敏后的 JSON 文本
     */
    public static String maskJson(String json) {
        if (json == null || json.isEmpty()) {
            return json;
        }
        Object jsonValue = parseJsonValue(json);
        if (jsonValue != null) {
            maskJsonValue(jsonValue, 0);
            return JSON.toJSONString(jsonValue);
        }
        return maskFlatText(json);
    }

    /**
     * 对非 JSON 文本保留原正则脱敏能力，兼容 form-urlencoded 和日志片段。
     */
    private static String maskFlatText(String value) {
        if (CREDENTIAL_FIELD_NAME_PATTERN.matcher(value).find()) {
            return MASK_FAILED_PLACEHOLDER;
        }
        String masked = SECRET_FIELD_PATTERN.matcher(value).replaceAll("$1***$3");
        masked = maskCardNo(masked);
        masked = REFERENCE_LOOKUP_FIELD_PATTERN.matcher(masked).replaceAll("$1***$3");
        masked = maskAccountNumber(masked);
        masked = maskMobileField(masked);
        masked = maskEmailField(masked);
        masked = SECURITY_CODE_PATTERN.matcher(masked).replaceAll("$1***$3");
        masked = ID_FIELD_PATTERN.matcher(masked).replaceAll("$1***$3");
        masked = PERSONAL_FIELD_PATTERN.matcher(masked).replaceAll("$1***$3");
        masked = MERCHANT_WEBSITE_FIELD_PATTERN.matcher(masked).replaceAll("$1***$3");
        return FORM_SECRET_FIELD_PATTERN.matcher(masked).replaceAll("$1***");
    }

    /**
     * 递归处理对象、数组及 JSON 编码字符串中的敏感字段。
     */
    private static void maskJsonValue(Object value, int depth) {
        if (value == null || depth >= MAX_JSON_MASK_DEPTH) {
            return;
        }
        if (value instanceof JSONObject object) {
            for (Map.Entry<String, Object> entry : object.entrySet()) {
                Object fieldValue = entry.getValue();
                if (fieldValue instanceof String text) {
                    entry.setValue(maskJsonStringField(entry.getKey(), text, depth));
                } else if (isStructuredJson(fieldValue) && depth + 1 >= MAX_JSON_MASK_DEPTH) {
                    entry.setValue("***");
                } else {
                    maskJsonValue(fieldValue, depth + 1);
                }
            }
            return;
        }
        if (value instanceof JSONArray array) {
            for (int index = 0; index < array.size(); index++) {
                Object element = array.get(index);
                if (element instanceof String text) {
                    Object nested = parseJsonValue(text);
                    if (nested != null) {
                        if (depth + 1 >= MAX_JSON_MASK_DEPTH) {
                            array.set(index, "***");
                        } else {
                            maskJsonValue(nested, depth + 1);
                            array.set(index, JSON.toJSONString(nested));
                        }
                    } else if (CREDENTIAL_FIELD_NAME_PATTERN.matcher(text).find()) {
                        array.set(index, MASK_FAILED_PLACEHOLDER);
                    }
                } else if (isStructuredJson(element) && depth + 1 >= MAX_JSON_MASK_DEPTH) {
                    array.set(index, "***");
                } else {
                    maskJsonValue(element, depth + 1);
                }
            }
        }
    }

    /**
     * 根据字段语义脱敏字符串；普通字符串若承载 JSON，则递归处理后重新编码。
     */
    private static String maskJsonStringField(String fieldName, String value, int depth) {
        String key = fieldName == null ? "" : fieldName.toLowerCase(Locale.ROOT);
        if (isSecretField(key) || isReferenceField(key) || isSecurityCodeField(key)
                || isIdField(key) || isPersonalField(key) || isMerchantUrlField(key)) {
            return "***";
        }
        if ("cardno".equals(key) || "cardnumber".equals(key) || "pan".equals(key)) {
            return maskPan(value);
        }
        if (isAccountField(key)) {
            return maskAccountValue(value);
        }
        if (isMobileField(key)) {
            return maskMobile(value);
        }
        if (isEmailField(key)) {
            return maskEmail(value);
        }
        Object nested = parseJsonValue(value);
        if (nested != null) {
            if (depth + 1 >= MAX_JSON_MASK_DEPTH) {
                return "***";
            }
            maskJsonValue(nested, depth + 1);
            return JSON.toJSONString(nested);
        }
        return CREDENTIAL_FIELD_NAME_PATTERN.matcher(value).find() ? MASK_FAILED_PLACEHOLDER : value;
    }

    /**
     * 判断值是否仍需递归检查，超过深度限制时对这类值整体遮蔽。
     */
    private static boolean isStructuredJson(Object value) {
        return value instanceof JSONObject || value instanceof JSONArray;
    }

    /**
     * 尝试解析嵌套 JSON 文本，以便继续执行字段级递归脱敏。
     *
     * @param value 可能包含对象或数组的文本
     * @return 解析后的 JSON 对象或数组，非 JSON 和解析失败时返回 null
     */
    private static Object parseJsonValue(String value) {
        if (value == null) {
            return null;
        }
        String candidate = value.trim();
        if (!(candidate.startsWith("{") && candidate.endsWith("}"))
                && !(candidate.startsWith("[") && candidate.endsWith("]"))) {
            return null;
        }
        try {
            return JSON.parse(candidate);
        } catch (RuntimeException exception) {
            return null;
        }
    }

    /**
     * 判断规范化字段名是否承载认证、密钥或密文材料。
     *
     * @param key 已去除分隔符并转小写的字段名
     * @return 必须整体遮蔽时返回 true
     */
    private static boolean isSecretField(String key) {
        return switch (key) {
            case "password", "mid.password", "oldpassword", "newpassword", "apipassword",
                    "mid.apipassword", "authorization", "accesstoken", "refreshtoken", "token",
                    "opaquetoken", "tokenhash", "threedsreturntoken", "threedsreturntokenhash",
                    "apitoken", "authenticationtoken", "apikey", "secret", "apisecret", "secretkey",
                    "privatekey", "publickey", "merchantkey", "merchantsecret", "encryptedkey",
                    "smtppassword", "privatekeypkcs8base64", "loginticket", "otpauthuri",
                    "ciphertext", "nonce", "iv" -> true;
            default -> false;
        };
    }

    /**
     * 判断字段是否属于可定位网络或卡范围的引用数据。
     *
     * @param key 规范化字段名
     * @return 应使用引用值脱敏规则时返回 true
     */
    private static boolean isReferenceField(String key) {
        return "ipaddress".equals(key) || "payerip".equals(key)
                || "ingressclientip".equals(key) || "cardbin".equals(key);
    }

    /**
     * 判断字段是否承载卡安全码或 3DS 认证载荷。
     *
     * @param key 规范化字段名
     * @return 必须整体遮蔽时返回 true
     */
    private static boolean isSecurityCodeField(String key) {
        return switch (key) {
            case "securitycode", "cvv", "cvc", "cavv", "threedssessiondata",
                    "threedsmethoddata", "pareq", "pares", "cres", "md" -> true;
            default -> false;
        };
    }

    /**
     * 判断字段是否承载个人证件号码。
     *
     * @param key 规范化字段名
     * @return 应按证件号码规则脱敏时返回 true
     */
    private static boolean isIdField(String key) {
        return switch (key) {
            case "idcard", "idnumber", "identitynumber", "nationalid", "passportno", "documentnumber" -> true;
            default -> false;
        };
    }

    /**
     * 判断字段是否承载姓名、地址或设备标识等个人信息。
     *
     * @param key 规范化字段名
     * @return 应按个人信息规则脱敏时返回 true
     */
    private static boolean isPersonalField(String key) {
        return switch (key) {
            case "firstname", "lastname", "cardholdername", "nameoncard", "legalperson", "enterprise",
                    "company", "companyname", "subname", "subcompanyname", "customerid", "devicefingerprint",
                    "address", "billingaddress", "shippingaddress", "merchantbillingaddress", "street", "substreet" -> true;
            default -> false;
        };
    }

    /**
     * 判断字段是否承载商户站点、回调或跳转地址。
     *
     * @param key 规范化字段名
     * @return 应按 URL 规则脱敏时返回 true
     */
    private static boolean isMerchantUrlField(String key) {
        return "merchantwebsite".equals(key) || "callbackurl".equals(key)
                || "redirecturl".equals(key) || "checkouturl".equals(key);
    }

    /**
     * 判断字段是否承载银行账户、IBAN 或 SWIFT 信息。
     *
     * @param key 规范化字段名
     * @return 应按账户规则脱敏时返回 true
     */
    private static boolean isAccountField(String key) {
        return switch (key) {
            case "bankaccount", "accountnumber", "receiveraccountno", "iban", "swiftcode", "bic" -> true;
            default -> false;
        };
    }

    /**
     * 判断字段是否承载电话号码。
     *
     * @param key 规范化字段名
     * @return 应按手机号规则脱敏时返回 true
     */
    private static boolean isMobileField(String key) {
        return switch (key) {
            case "mobile", "phone", "subphone", "payerphone", "customerphone", "billingphone", "cardholderphone" -> true;
            default -> false;
        };
    }

    /**
     * 判断字段是否承载电子邮箱地址。
     *
     * @param key 规范化字段名
     * @return 应按邮箱规则脱敏时返回 true
     */
    private static boolean isEmailField(String key) {
        return switch (key) {
            case "email", "subemail", "payeremail", "customeremail", "billingemail", "cardholderemail" -> true;
            default -> false;
        };
    }

    /**
     * 对银行账户类字段仅保留前四位和后四位。
     *
     * @param value 原始账户标识
     * @return 脱敏后的账户标识
     */
    private static String maskAccountValue(String value) {
        if (value == null || value.length() < 8) {
            return "***";
        }
        return value.substring(0, 4) + "******" + value.substring(value.length() - 4);
    }

    /**
     * 对 JSON 文本执行安全脱敏。
     * <p>
     * 该方法用于日志落库和审计日志输出；一旦脱敏流程出现异常，返回固定占位符而不是原始报文。
     *
     * @param json 原始 JSON 文本
     * @return 脱敏文本或固定失败占位符
     */
    public static String maskJsonSafely(String json) {
        return maskJsonSafely(json, SensitiveDataMaskUtils::maskJson);
    }

    /**
     * 对管理端交易交互正文执行最小脱敏。
     * <p>
     * 该方法仅用于商户请求/响应、渠道请求/响应的审计正文展示：业务字段尽量保留明文，
     * 但完整 PAN、CVV/CVC、卡有效期、认证凭据、密钥、JWT、Token 和 3DS 认证材料必须继续隐藏。
     * 普通安全日志、回调日志和风控日志仍应使用 {@link #maskJsonSafely(String)} 的强脱敏规则。
     *
     * @param json 原始 JSON 文本
     * @return 最小脱敏后的 JSON 文本
     */
    public static String maskTransactionInteractionJsonSafely(String json) {
        return maskJsonSafely(json, SensitiveDataMaskUtils::maskTransactionInteractionJson);
    }

    /**
     * 对交易交互正文执行最小脱敏。
     *
     * @param json 原始 JSON 文本
     * @return 最小脱敏后的 JSON 文本
     */
    public static String maskTransactionInteractionJson(String json) {
        if (json == null || json.isEmpty()) {
            return json;
        }
        String masked = SECRET_FIELD_PATTERN.matcher(json).replaceAll("$1***$3");
        masked = maskCardNo(masked);
        masked = SECURITY_CODE_PATTERN.matcher(masked).replaceAll("$1***$3");
        masked = CARD_EXPIRY_FIELD_PATTERN.matcher(masked).replaceAll("$1***$3");
        return FORM_SECRET_FIELD_PATTERN.matcher(masked).replaceAll("$1***");
    }

    /**
     * 使用指定脱敏函数执行安全包装，供同包测试验证脱敏异常不会泄露原文。
     *
     * @param json 原始 JSON 文本
     * @param masker 实际脱敏函数
     * @return 脱敏文本或固定失败占位符
     */
    static String maskJsonSafely(String json, UnaryOperator<String> masker) {
        try {
            return masker.apply(json);
        } catch (RuntimeException exception) {
            return MASK_FAILED_PLACEHOLDER;
        }
    }

    /**
     * 对卡号字段执行脱敏。
     *
     * @param value 原始文本
     * @return 脱敏后的文本
     */
    public static String maskCardNo(String value) {
        if (value == null || value.isEmpty()) {
            return value;
        }
        return CARD_FIELD_PATTERN.matcher(value).replaceAll(matchResult -> Matcher.quoteReplacement(
                matchResult.group(1)
                        + matchResult.group(2)
                        + "******"
                        + matchResult.group(4)
                        + matchResult.group(5)
        ));
    }

    /**
     * 对银行账号、IBAN、Swift/BIC 字段执行脱敏。
     *
     * @param value 原始文本
     * @return 脱敏后的文本
     */
    public static String maskAccountNumber(String value) {
        if (value == null || value.isEmpty()) {
            return value;
        }
        return ACCOUNT_FIELD_PATTERN.matcher(value).replaceAll(matchResult -> Matcher.quoteReplacement(
                matchResult.group(1)
                        + matchResult.group(2)
                        + "******"
                        + matchResult.group(4)
                        + matchResult.group(5)
        ));
    }

    /**
     * 对单个手机号执行脱敏。
     *
     * @param mobile 原始手机号
     * @return 脱敏后的手机号
     */
    public static String maskMobile(String mobile) {
        if (mobile == null || mobile.length() < 7) {
            return "***";
        }
        return mobile.substring(0, 3) + "****" + mobile.substring(mobile.length() - 4);
    }

    /**
     * 对单个邮箱执行脱敏。
     *
     * @param email 原始邮箱
     * @return 脱敏后的邮箱
     */
    public static String maskEmail(String email) {
        if (email == null || email.isEmpty()) {
            return email;
        }
        int atIndex = email.indexOf('@');
        if (atIndex <= 0) {
            return "***";
        }
        return email.charAt(0) + "***" + email.substring(atIndex);
    }

    /**
     * 对单个 PAN 卡号执行脱敏。
     * <p>
     * 支付日志只允许保留前 6 位和后 4 位，用于排查 BIN、尾号和链路数据是否一致；中间数字全部使用星号替换。
     *
     * @param cardNo 原始 PAN 卡号
     * @return 脱敏后的 PAN，入参为空或长度不足时返回固定星号
     */
    public static String maskPan(String cardNo) {
        if (cardNo == null || cardNo.length() < 10) {
            return "******";
        }
        return cardNo.substring(0, 6) + "******" + cardNo.substring(cardNo.length() - 4);
    }

    /**
     * 对非 JSON 文本中的手机号字段执行正则替换脱敏。
     *
     * @param value 可能包含手机号字段的文本
     * @return 手机号已脱敏的文本
     */
    private static String maskMobileField(String value) {
        return MOBILE_FIELD_PATTERN.matcher(value).replaceAll(matchResult -> Matcher.quoteReplacement(
                matchResult.group(1) + maskMobile(matchResult.group(2)) + matchResult.group(3)
        ));
    }

    /**
     * 对非 JSON 文本中的邮箱字段执行正则替换脱敏。
     *
     * @param value 可能包含邮箱字段的文本
     * @return 邮箱已脱敏的文本
     */
    private static String maskEmailField(String value) {
        return EMAIL_FIELD_PATTERN.matcher(value).replaceAll(matchResult -> Matcher.quoteReplacement(
                matchResult.group(1) + maskEmail(matchResult.group(2) + matchResult.group(3)) + matchResult.group(4)
        ));
    }
}
