package com.scott.payment.admin.sql;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

/** 约束历史迁移不再替渠道指定类别。真实 DDL 和失败回滚另在隔离 MySQL 验收。 */
class ChannelMidCategoryMigrationTest {

    @Test
    void missingCategoryStopsBeforeCapabilityAlterationWithoutDefaultBackfill() throws IOException {
        Path file = Path.of("docs/sql/20261127_02_acquiring_card_brand_capabilities.sql");
        String sql = Files.readString(Files.exists(file) ? file : Path.of("..").resolve(file))
                .toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        assertThat(sql).containsSubsequence("mcc is null", "mcc not regexp", "signal sqlstate '45000'",
                "alter table channel_payment_capability", "start transaction", "modify column mcc");
        assertThat(sql).doesNotContain("update channel_mid_config", "5311");
    }
}
