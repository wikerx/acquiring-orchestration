package com.scott.payment.job.support;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

import java.util.List;

/**
 * 为作业审计及扫描日志生成有限摘要。执行、重试仍使用上下文中原始的业务参数。
 */
public final class JobParameterMasker {

    private static final List<String> BATCH_FIELDS = List.of("limit", "batchSize", "pageSize");

    /**
     * 审计投影无状态，禁止实例化。
     */
    private JobParameterMasker() {
    }

    /**
     * 只投影已知的批量控制整数，未知字段名、嵌套对象、数组和自由文本均不进入日志。
     * 非对象或不可解析的输入只记录长度，保证审计列仍是合法 JSON。
     *
     * @param paramsJson 调度或手工提交的参数
     * @return 安全的 JSON 摘要，无参数时返回空值
     */
    public static String mask(String paramsJson) {
        if (paramsJson == null || paramsJson.isBlank()) {
            return null;
        }
        JSONObject summary = new JSONObject();
        summary.put("length", paramsJson.length());
        try {
            Object parsed = JSON.parse(paramsJson);
            if (parsed instanceof JSONObject object) {
                for (String field : BATCH_FIELDS) {
                    if (object.get(field) instanceof Integer size && size > 0 && size <= 100_000) {
                        summary.put(field, size);
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // 解析异常消息可能包含原参数片段，仅保留已计算的长度。
        }
        return summary.toJSONString();
    }
}
