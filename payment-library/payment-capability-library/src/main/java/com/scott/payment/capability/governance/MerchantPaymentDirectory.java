package com.scott.payment.capability.governance;

import com.scott.payment.capability.governance.MerchantPaymentRepository.DirectoryEntry;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static com.scott.payment.capability.governance.MerchantPaymentRules.invalid;

/** 按平台目录格式规范化申请键，并合并多语言目录。目录读取和锁定由调用方负责。 */
final class MerchantPaymentDirectory {

    private static final Set<String> RESERVED = Set.of("BANK_CARD", "ALL", "NONE", "UNKNOWN");

    private MerchantPaymentDirectory() {
    }

    /** 请求可携带首尾空白和小写字母，保留点号与连字符的历史兼容语义。 */
    static String normalizeKey(String value) {
        if (value == null) {
            throw invalid("支付方式无效");
        }
        String key = value.trim().toUpperCase(Locale.ROOT);
        if (!validKey(key)) {
            throw invalid("支付方式无效");
        }
        return key;
    }

    private static boolean validKey(String key) {
        return key.length() <= 64 && key.matches("(CARD_BRAND|METHOD):[A-Z0-9_][A-Z0-9_.-]*")
                && !RESERVED.contains(key.substring(key.indexOf(':') + 1));
    }

    /** 任一语言停用时隐藏整项，卡品牌还要求银行卡总开关启用。按目录原顺序选取语言回退标签。 */
    static Map<String, String> enabled(List<DirectoryEntry> entries, Locale locale) {
        Map<String, List<DirectoryEntry>> grouped = new LinkedHashMap<>();
        for (DirectoryEntry row : entries) {
            String value = row.value().toUpperCase(Locale.ROOT);
            String key = ("card_brand".equals(row.type()) ? "CARD_BRAND:" : "METHOD:") + value;
            grouped.computeIfAbsent(key, ignored -> new ArrayList<>()).add(row);
        }
        boolean cardEnabled = allEnabled(grouped.get("METHOD:BANK_CARD"));
        String language = locale.toLanguageTag();
        Map<String, String> options = new LinkedHashMap<>();
        grouped.forEach((key, rows) -> {
            if (!allEnabled(rows) || key.startsWith("CARD_BRAND:") && !cardEnabled) {
                return;
            }
            if (!validKey(key)) {
                return;
            }
            String label = rows.stream().filter(row -> language.equalsIgnoreCase(row.locale())).findFirst()
                    .orElse(rows.get(0)).label();
            options.put(key, label);
        });
        return options;
    }

    private static boolean allEnabled(List<DirectoryEntry> rows) {
        return rows != null && !rows.isEmpty() && rows.stream().allMatch(DirectoryEntry::enabled);
    }

    /** 复核和重新提交须以当前锁定目录为准，不能继续使用提交时已停用的方式。 */
    static void requireEnabled(Map<String, String> directory, String key) {
        if (!directory.containsKey(key)) {
            throw invalid("该支付方式当前未启用");
        }
    }
}
