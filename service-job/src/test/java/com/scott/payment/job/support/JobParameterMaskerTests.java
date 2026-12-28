package com.scott.payment.job.support;

import com.alibaba.fastjson2.JSON;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 固定手工任务与调度任务共用的审计摘要边界。
 */
class JobParameterMaskerTests {

    /**
     * 未知字段及嵌套结构不随批量参数进入运行日志。
     */
    @Test
    void keepsOnlyBoundedBatchControls() {
        String input = """
                {"limit":50,"pageSize":123456789,"batchSize":"opaque","PrIvAtE_key":"a",
                 "signKey":"b","nested":[{"cardNo":"c","apiSecret":"d"}],"other":"e"}
                """;
        assertThat(JSON.parseObject(JobParameterMasker.mask(input)))
                .containsOnlyKeys("length", "limit").containsEntry("limit", 50);
    }

    /**
     * 合法标量、数组与无法解析的文本都不能通过异常分支回显原值。
     */
    @Test
    void excludesScalarAndMalformedInputs() {
        for (String input : new String[]{"123456", "true", "null", "\"opaque\"", "[1,2]", "{broken"}) {
            assertThat(JSON.parseObject(JobParameterMasker.mask(input)))
                    .containsOnlyKeys("length").containsEntry("length", input.length());
        }
        assertThat(JobParameterMasker.mask(null)).isNull();
        assertThat(JobParameterMasker.mask(" ")).isNull();
    }
}
