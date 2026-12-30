package com.scott.payment.admin.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.scott.payment.admin.mapper.MerchantFundAccountMapper;
import com.scott.payment.admin.mapper.MerchantFundLedgerMapper;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 仅在独立 MySQL 容器使用合成账户，复现复核预读与最新资金事实处于不同快照的情况。 */
@Testcontainers(disabledWithoutDocker = true)
class ManualFundLockMysqlTests {

    @Container
    private static final MySQLContainer<?> DATABASE = new MySQLContainer<>(DockerImageName.parse("mysql:8.4"));

    /** 先建立可重复读快照，再由其他连接提交。账户锁内必须看到最新的在途申请和流水序号。 */
    @Test
    void accountLockSeesNewRequestsAndLatestLedgerSequence() throws Exception {
        var dataSource = new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
        var db = new JdbcTemplate(dataSource);
        createFundTables(db);
        db.update("""
                INSERT INTO merchant_fund_account
                    (id, account_no, merchant_id, settlement_currency, create_by, update_by)
                VALUES (1, 'FA1', 'M1', 'USD', 'test', 'test')
                """);
        var config = new MybatisConfiguration(new Environment("fund", new JdbcTransactionFactory(), dataSource));
        config.setMapUnderscoreToCamelCase(true);
        config.addMapper(MerchantFundAccountMapper.class);
        config.addMapper(MerchantFundLedgerMapper.class);
        var factory = new MybatisSqlSessionFactoryBuilder().build(config);
        try (SqlSession session = factory.openSession(false)) {
            var accounts = session.getMapper(MerchantFundAccountMapper.class);
            var ledger = session.getMapper(MerchantFundLedgerMapper.class);
            try (var statement = session.getConnection().createStatement();
                 var rows = statement.executeQuery("SELECT COUNT(*) FROM merchant_fund_ledger")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getLong(1)).isZero();
            }
            db.update("""
                    INSERT INTO merchant_fund_recharge
                        (recharge_no, account_id, merchant_id, currency, amount, recharge_status,
                         remark, submit_by_name, submit_time, request_id)
                    VALUES ('RC1', 1, 'M1', 'USD', 100, 'PENDING_RECHECK', 'test', 'test', NOW(3), 'REQ1')
                    """);
            db.update("""
                    INSERT INTO merchant_fund_ledger
                        (ledger_no, ledger_group_no, account_id, merchant_id, business_type, summary, business_no,
                         currency, direction, amount, balance_before, balance_after, account_sequence, operation_mode,
                         operator_name, business_time, posted_time, idempotency_key)
                    VALUES ('L1', 'RC0', 1, 'M1', 'BALANCE_RECHARGE', 'test', 'RC0',
                            'USD', 'CREDIT', 100, 0, 100, 1, 'MANUAL', 'test', NOW(3), NOW(3), 'RC0')
                    """);
            assertThat(accounts.selectByIdForUpdate(1L).getSettlementCurrency()).isEqualTo("USD");
            assertThat(accounts.hasPendingRequests(1L)).isTrue();
            assertThat(accounts.hasAccountRecords(1L, "M1")).isTrue();
            assertThat(ledger.selectMaxAccountSequence(1L)).isEqualTo(1L);
            session.rollback(true);
        }
    }

    /** 只提取仓库基线的建表语句，不执行导出文件中的其他语句。 */
    private void createFundTables(JdbcTemplate db) throws Exception {
        String schema = Files.readString(Path.of("../docs/sql/payment_acquiring_表结构.sql"));
        for (String name : List.of("merchant_fund_account", "merchant_fund_recharge", "merchant_fund_deduction",
                "merchant_fund_ledger", "merchant_reserve_item")) {
            int start = schema.indexOf("CREATE TABLE `" + name + "` (");
            assertThat(start).isNotNegative();
            int end = schema.indexOf(") ENGINE=", start);
            assertThat(end).isGreaterThan(start);
            db.execute(schema.substring(start, end) + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
        }
    }
}
