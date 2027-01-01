package com.scott.payment.component.db.sharding;

import com.scott.payment.component.db.settlement.PendingBalanceQuery;
import com.scott.payment.component.db.settlement.UnsettledReserveQuery;
import com.zaxxer.hikari.HikariDataSource;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.apache.shardingsphere.driver.api.ShardingSphereDataSourceFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 使用隔离 MySQL 8.4 容器验证季度分片、自增回填、事务、锁、Binding 和读写分离。
 */
@Testcontainers(disabledWithoutDocker = true)
class ShardingSphereMysql84CompatibilityPocTest {

    /**
     * 容器内 MySQL 监听端口。
     */
    private static final int MYSQL_PORT = 3306;
    /**
     * 模拟写库的隔离 schema。
     */
    private static final String PRIMARY_DATABASE = "sharding_poc_primary";
    /**
     * 模拟只读副本的隔离 schema。
     */
    private static final String REPLICA_DATABASE = "sharding_poc_replica";

    /**
     * 按测试类生命周期复用的 MySQL 8.4 容器。
     */
    @Container
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>(DockerImageName.parse("mysql:8.4"));

    /**
     * 写库连接池。
     */
    private HikariDataSource primary;
    /**
     * 只读副本连接池。
     */
    private HikariDataSource replica;
    /**
     * 被测 ShardingSphere 分片与读写分离复合数据源。
     */
    private DataSource shardingDataSource;
    /**
     * 通过逻辑表执行 SQL 的测试入口。
     */
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void setUp() throws Exception {
        createDatabases();
        primary = mysqlDataSource(PRIMARY_DATABASE);
        replica = mysqlDataSource(REPLICA_DATABASE);
        createPhysicalTables(primary);
        createPhysicalTables(replica);

        TransactionShardingProperties properties = new TransactionShardingProperties();
        properties.setPrimaryDataSource("master");
        properties.setReplicaDataSources(List.of("slave"));
        properties.setPhysicalNodes(List.of("202603", "202604", "202701"));
        properties.setLogicTables(List.of(
                "transaction_order", "transaction_operation", "transaction_merchant_notification",
                "transaction_reserve_clearing_state", "transaction_reserve_clearing_detail"));
        TransactionShardingDataSourceConfiguration configuration = new TransactionShardingDataSourceConfiguration();
        shardingDataSource = ShardingSphereDataSourceFactory.createDataSource(
                Map.of("master", primary, "slave", replica),
                configuration.buildRules(properties, properties.getReplicaDataSources()),
                configuration.buildSystemProperties(properties));
        jdbcTemplate = new JdbcTemplate(shardingDataSource);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (shardingDataSource instanceof AutoCloseable closeable) {
            closeable.close();
        }
    }

    /** 同币种跨季度必须合并净额，单季度币种、跨季负数及商户隔离均由真实分片查询验证。 */
    @Test
    void shouldMergePendingBalancesAcrossQuarters() {
        JdbcTemplate read = direct(replica);
        read.update("""
                INSERT INTO transaction_operation_202603
                    (operation_id, transaction_date_time, status, version, merchant_id, transaction_type,
                     transaction_status, settlement_status, label_currency, label_amount, deleted)
                VALUES
                    ('P1','2026-09-30 23:59:59.999','OK',0,'M','PAYMENT','SUCCESS','NOT_SETTLED','USD',100.25,0),
                    ('P2','2026-07-01','OK',0,'M','CAPTURE','SUCCESS','NOT_SETTLED','EUR',1.000001,0)
                """);
        read.update("""
                INSERT INTO transaction_operation_202604
                    (operation_id, transaction_date_time, status, version, merchant_id, transaction_type,
                     transaction_status, settlement_status, label_currency, label_amount, deleted)
                VALUES
                    ('P3','2026-10-01','OK',0,'M','PAYMENT','SUCCESS','NOT_SETTLED','USD',24.75,0),
                    ('R1','2026-10-02','OK',0,'M','REFUND','SUCCESS','NOT_SETTLED','USD',5,0),
                    ('C1','2026-10-02','OK',0,'M','CHARGEBACK','SUCCESS','NOT_SETTLED','EUR',2,0),
                    ('P4','2026-10-03','OK',0,'M','PRE_AUTH_COMPLETION','SUCCESS','NOT_SETTLED','HKD',3,0),
                    ('P5','2026-10-03','OK',0,'X','PAYMENT','SUCCESS','NOT_SETTLED','USD',99,0),
                    ('P6','2026-12-01','OK',0,'M','PAYMENT','SUCCESS','NOT_SETTLED','USD',88,0)
                """);
        var parameters = new MapSqlParameterSource()
                .addValue("merchantId", "M")
                .addValue("beginTime", LocalDateTime.of(2026, 7, 1, 0, 0))
                .addValue("endTime", LocalDateTime.of(2026, 12, 1, 0, 0))
                .addValue("transactionStatus", "SUCCESS")
                .addValue("settlementStatus", "NOT_SETTLED")
                .addValue("fundTransactionTypes", List.of(
                        "PAYMENT", "CAPTURE", "PRE_AUTH_COMPLETION", "REFUND", "CHARGEBACK"))
                .addValue("debitTransactionTypes", List.of("REFUND", "CHARGEBACK"));

        var rows = PendingBalanceQuery.read(new NamedParameterJdbcTemplate(jdbcTemplate), parameters, Balance.class);

        assertEquals(List.of("EUR", "HKD", "USD"), rows.stream().map(Balance::getCurrency).toList());
        assertEquals(new BigDecimal("120.000000"), rows.get(2).getAmount());
        assertEquals(new BigDecimal("-0.999999"), rows.get(0).getAmount());
        assertEquals(new BigDecimal("3.000000"), rows.get(1).getAmount());
    }

    /** 使用真实分片归并器验证年末闭开区间、状态笔数和原币金额，避免仅在单表数据库上验证。 */
    @Test
    void shouldMergeStatusCountsAndAmountsAcrossYears() {
        JdbcTemplate read = direct(replica);
        read.update("""
                INSERT INTO transaction_operation_202604
                    (operation_id, transaction_date_time, status, version, merchant_id, transaction_type,
                     transaction_status, label_currency, label_amount, deleted)
                VALUES ('A','2026-12-31 23:59:59.999','OK',0,'M','REFUND','SUCCESS','USD',10.000001,0)
                """);
        read.update("""
                INSERT INTO transaction_operation_202701
                    (operation_id, transaction_date_time, status, version, merchant_id, transaction_type,
                     transaction_status, label_currency, label_amount, deleted)
                VALUES
                    ('B','2027-01-01','OK',0,'M','REFUND','SUCCESS','USD',20,0),
                    ('C','2027-01-01','OK',0,'M','REFUND','FAILED','USD',7,0),
                    ('D','2027-01-02','OK',0,'M','REFUND','FAILED','USD',50,0),
                    ('E','2027-01-01','OK',0,'X','REFUND','FAILED','USD',60,0)
                """);
        String sql = """
                SELECT r.label_currency, COUNT(1) AS total_count,
                       SUM(CASE WHEN r.transaction_status = 'SUCCESS' THEN 1 ELSE 0 END) AS success_count,
                       SUM(CASE WHEN r.transaction_status = 'FAILED' THEN 1 ELSE 0 END) AS failed_count,
                       SUM(r.label_amount) AS total_amount
                FROM (
                    SELECT DISTINCT id, transaction_date_time, transaction_status, label_currency, label_amount
                    FROM transaction_operation
                    WHERE merchant_id = ? AND transaction_date_time >= ? AND transaction_date_time < ?
                      AND transaction_type = 'REFUND' AND deleted = 0
                ) r
                GROUP BY r.label_currency
                """;
        LocalDateTime midnight = LocalDateTime.of(2027, 1, 1, 0, 0);
        LocalDateTime lastMillis = midnight.minusNanos(1_000_000);
        var yearEnd = jdbcTemplate.queryForMap(sql, "M", lastMillis, midnight);
        assertEquals(1L, ((Number) yearEnd.get("total_count")).longValue());
        assertEquals(new BigDecimal("10.000001"), yearEnd.get("total_amount"));
        var both = jdbcTemplate.queryForMap(sql, "M", lastMillis, midnight.plusDays(1));
        assertEquals(3L, ((Number) both.get("total_count")).longValue());
        assertEquals(2L, ((Number) both.get("success_count")).longValue());
        assertEquals(1L, ((Number) both.get("failed_count")).longValue());
        assertEquals(new BigDecimal("37.000001"), both.get("total_amount"));
    }

    /** 同一笔保证金跨季度重开，原释放入账不能排除本轮明细或其他留存。只在副本提供数据。 */
    @Test
    void shouldAggregateReserveAcrossQuartersWithoutMatchingAnOlderPosting() {
        JdbcTemplate read = direct(replica);
        read.update("""
                INSERT INTO transaction_reserve_clearing_state_202603 VALUES
                    ('M', '2026-08-01', 'USD', 'OPEN', 3), ('X', '2026-08-01', 'USD', 'OPEN', 100),
                    ('M', '2026-08-01', 'JPY', 'OPEN', 500)
                """);
        read.update("""
                INSERT INTO transaction_reserve_clearing_detail_202604 VALUES
                    ('M','2026-10-01','JPY','RS-JPY',1,'J1','2026-08-02','RELEASE','ACTIVE',200),
                    ('M','2026-10-01','USD','RS',1,'R1','2026-08-01','RELEASE','ACTIVE',10),
                    ('M','2026-10-02','USD','RS',3,'R3','2026-08-01','RELEASE','ACTIVE',4),
                    ('M','2026-10-03','USD','RS',4,'R4','2026-08-01','RELEASE','SUPERSEDED',5),
                    ('M','2026-10-04','USD','RS',5,'R5','2026-06-01','RELEASE','ACTIVE',20)
                """);
        read.update("INSERT INTO settlement_batch VALUES ('M','B','POSTED')");
        read.update("""
                INSERT INTO settlement_candidate VALUES
                    ('M','RESERVE_RELEASE','RS',1,'R1','2026-10-01','POSTED','B'),
                    ('M','RESERVE_RELEASE','RS',1,'R1','2026-10-01','POSTED','B'),
                    ('M','RESERVE_RELEASE','RS',3,'OLD','2026-10-02','POSTED','B')
                """);
        var rows = UnsettledReserveQuery.read(new NamedParameterJdbcTemplate(jdbcTemplate), "M",
                LocalDateTime.of(2026, 7, 1, 0, 0), LocalDateTime.of(2026, 12, 1, 0, 0), Balance.class);
        assertEquals(2, rows.size());
        assertEquals("JPY", rows.get(0).getCurrency());
        assertEquals(0, new BigDecimal("700").compareTo(rows.get(0).getAmount()));
        assertEquals("USD", rows.get(1).getCurrency());
        assertEquals(0, new BigDecimal("7").compareTo(rows.get(1).getAmount()));
    }

    /** 模拟两端的币种汇总接收对象。 */
    @lombok.Data
    public static class Balance {
        /** 交易标签币种或保证金原币种。 */
        private String currency;
        /** 当前币种的汇总金额。 */
        private BigDecimal amount;
    }

    @Test
    void shouldBackfillMysqlAutoIncrementAndRouteReadsAndBindingJoin() {
        LocalDateTime shardingTime = LocalDateTime.of(2026, 8, 2, 1, 2, 3, 123_000_000);
        PocOrder order = new PocOrder("mysql-op", shardingTime, "PROCESSING");
        try (SqlSession session = sqlSessionFactory().openSession(true)) {
            assertEquals(1, session.getMapper(PocMapper.class).insertOrder(order));
        }
        assertNotNull(order.getId());
        assertTrue(order.getId() > 0L);
        assertEquals(1, direct(primary).queryForObject(
                "SELECT COUNT(*) FROM transaction_order_202603 WHERE operation_id = 'mysql-op'", Integer.class));
        assertEquals(0, direct(replica).queryForObject(
                "SELECT COUNT(*) FROM transaction_order_202603 WHERE operation_id = 'mysql-op'", Integer.class));

        direct(replica).update("""
                INSERT INTO transaction_order_202603(operation_id, transaction_date_time, status, version)
                VALUES (?, ?, 'PROCESSING', 0)
                """, "replica-op", shardingTime);
        Integer replicaCount = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM transaction_order
                WHERE transaction_date_time >= ? AND transaction_date_time < ?
                """, Integer.class, LocalDateTime.of(2026, 7, 1, 0, 0), LocalDateTime.of(2026, 10, 1, 0, 0));
        assertEquals(1, replicaCount);

        jdbcTemplate.update("""
                INSERT INTO transaction_operation(operation_id, transaction_date_time, status, version)
                VALUES (?, ?, 'PROCESSING', 0)
                """, "mysql-op", shardingTime);
        TransactionTemplate transaction = transactionTemplate();
        Integer joined = transaction.execute(status -> jdbcTemplate.queryForObject("""
                SELECT COUNT(*)
                FROM transaction_order o
                JOIN transaction_operation p
                  ON p.operation_id = o.operation_id
                 AND p.transaction_date_time = o.transaction_date_time
                WHERE o.transaction_date_time = ?
                """, Integer.class, shardingTime));
        assertEquals(1, joined);
        assertEquals("Asia/Shanghai", direct(primary).queryForObject("SELECT @@session.time_zone", String.class));
    }

    @Test
    void shouldRollbackAndKeepForUpdateAndCasOnPrimary() {
        LocalDateTime shardingTime = LocalDateTime.of(2026, 11, 2, 3, 0);
        TransactionTemplate transaction = transactionTemplate();
        transaction.executeWithoutResult(status -> {
            jdbcTemplate.update("""
                    INSERT INTO transaction_order(operation_id, transaction_date_time, status, version)
                    VALUES (?, ?, 'PROCESSING', 0)
                    """, "rollback-op", shardingTime);
            jdbcTemplate.update("""
                    INSERT INTO payment_transaction_auxiliary(request_id, status)
                    VALUES (?, 'PROCESSING')
                    """, "rollback-op");
            status.setRollbackOnly();
        });
        assertEquals(0, direct(primary).queryForObject(
                "SELECT COUNT(*) FROM transaction_order_202604 WHERE operation_id = 'rollback-op'", Integer.class));
        assertEquals(0, direct(primary).queryForObject(
                "SELECT COUNT(*) FROM payment_transaction_auxiliary WHERE request_id = 'rollback-op'", Integer.class));

        jdbcTemplate.update("""
                INSERT INTO transaction_merchant_notification
                    (notify_id, transaction_date_time, notify_status, version)
                VALUES (?, ?, 'INIT', 0)
                """, "mysql-notify", shardingTime);
        Integer affected = transaction.execute(status -> {
            Long id = jdbcTemplate.queryForObject("""
                    SELECT id FROM transaction_merchant_notification
                    WHERE notify_id = ? AND transaction_date_time = ?
                    FOR UPDATE
                    """, Long.class, "mysql-notify", shardingTime);
            assertNotNull(id);
            return jdbcTemplate.update("""
                    UPDATE transaction_merchant_notification
                    SET notify_status = 'PROCESSING', version = version + 1
                    WHERE id = ? AND transaction_date_time = ? AND notify_status = 'INIT' AND version = 0
                    """, id, shardingTime);
        });
        assertEquals(1, affected);
        assertEquals("PROCESSING", direct(primary).queryForObject("""
                SELECT notify_status FROM transaction_merchant_notification_202604 WHERE notify_id = 'mysql-notify'
                """, String.class));
        assertEquals(0, direct(replica).queryForObject("""
                SELECT COUNT(*) FROM transaction_merchant_notification_202604 WHERE notify_id = 'mysql-notify'
                """, Integer.class));
    }

    private void createDatabases() {
        try (HikariDataSource server = mysqlDataSource("mysql")) {
            JdbcTemplate template = direct(server);
            template.execute("CREATE DATABASE IF NOT EXISTS " + PRIMARY_DATABASE);
            template.execute("CREATE DATABASE IF NOT EXISTS " + REPLICA_DATABASE);
        }
    }

    private HikariDataSource mysqlDataSource(String databaseName) {
        HikariDataSource result = new HikariDataSource();
        result.setJdbcUrl("jdbc:mysql://" + MYSQL.getHost() + ":" + MYSQL.getMappedPort(MYSQL_PORT) + "/" + databaseName
                + "?connectionTimeZone=Asia%2FShanghai&forceConnectionTimeZoneToSession=true&useSSL=false&allowPublicKeyRetrieval=true");
        result.setUsername("root");
        result.setPassword(MYSQL.getPassword());
        result.setMaximumPoolSize(2);
        result.setMinimumIdle(0);
        return result;
    }

    private void createPhysicalTables(DataSource dataSource) {
        JdbcTemplate template = direct(dataSource);
        template.execute("DROP TABLE IF EXISTS payment_transaction_auxiliary");
        template.execute("CREATE TABLE payment_transaction_auxiliary ("
                + "id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, request_id VARCHAR(64) NOT NULL, status VARCHAR(32) NOT NULL)");
        template.execute("DROP TABLE IF EXISTS settlement_batch, settlement_candidate");
        template.execute("""
                CREATE TABLE settlement_batch (
                    merchant_id VARCHAR(64), settlement_batch_no VARCHAR(64), batch_status VARCHAR(24))
                """);
        template.execute("""
                CREATE TABLE settlement_candidate (
                    merchant_id VARCHAR(64), source_type VARCHAR(24), source_business_id VARCHAR(64),
                    source_revision INT, source_transaction_id VARCHAR(64), source_transaction_date_time DATETIME(3),
                    candidate_status VARCHAR(24), settlement_batch_no VARCHAR(64))
                """);
        for (String suffix : List.of("202603", "202604", "202701")) {
            template.execute("DROP TABLE IF EXISTS transaction_reserve_clearing_state_" + suffix);
            template.execute("DROP TABLE IF EXISTS transaction_reserve_clearing_detail_" + suffix);
            template.execute("""
                    CREATE TABLE transaction_reserve_clearing_state_%s (
                        merchant_id VARCHAR(64), transaction_date_time DATETIME(3), reserve_currency CHAR(3),
                        reserve_status VARCHAR(24), remaining_amount DECIMAL(24,8))
                    """.formatted(suffix));
            template.execute("""
                    CREATE TABLE transaction_reserve_clearing_detail_%s (
                        merchant_id VARCHAR(64), transaction_date_time DATETIME(3), reserve_currency CHAR(3),
                        finance_state_id VARCHAR(64), clearing_revision INT, transaction_id VARCHAR(64),
                        original_transaction_date_time DATETIME(3), reserve_action_type VARCHAR(16),
                        record_status VARCHAR(16), released_amount DECIMAL(24,8))
                    """.formatted(suffix));
            template.execute("DROP TABLE IF EXISTS transaction_order_" + suffix);
            template.execute("DROP TABLE IF EXISTS transaction_operation_" + suffix);
            template.execute("DROP TABLE IF EXISTS transaction_merchant_notification_" + suffix);
            template.execute("CREATE TABLE transaction_order_" + suffix + " ("
                    + "id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, operation_id VARCHAR(64) NOT NULL, "
                    + "transaction_date_time DATETIME(3) NOT NULL, status VARCHAR(32) NOT NULL, version INT NOT NULL)");
            template.execute("""
                    CREATE TABLE transaction_operation_%s (
                        id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, operation_id VARCHAR(64) NOT NULL,
                        transaction_date_time DATETIME(3) NOT NULL, status VARCHAR(32) NOT NULL, version INT NOT NULL,
                        merchant_id VARCHAR(64), transaction_type VARCHAR(32), transaction_status VARCHAR(32),
                        settlement_status VARCHAR(32), label_currency CHAR(3), label_amount DECIMAL(20,6), deleted INT)
                    """.formatted(suffix));
            template.execute("CREATE TABLE transaction_merchant_notification_" + suffix + " ("
                    + "id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, notify_id VARCHAR(64) NOT NULL, "
                    + "transaction_date_time DATETIME(3) NOT NULL, notify_status VARCHAR(32) NOT NULL, version INT NOT NULL)");
        }
    }

    private TransactionTemplate transactionTemplate() {
        return new TransactionTemplate(new DataSourceTransactionManager(shardingDataSource));
    }

    private SqlSessionFactory sqlSessionFactory() {
        org.apache.ibatis.session.Configuration configuration = new org.apache.ibatis.session.Configuration();
        configuration.setEnvironment(new Environment("mysql-poc", new JdbcTransactionFactory(), shardingDataSource));
        configuration.addMapper(PocMapper.class);
        return new SqlSessionFactoryBuilder().build(configuration);
    }

    private JdbcTemplate direct(DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }

    interface PocMapper {
        /**
         * 插入逻辑主单并验证 MySQL 自增主键回填。
         */
        @Insert("""
                INSERT INTO transaction_order(operation_id, transaction_date_time, status, version)
                VALUES (#{row.operationId}, #{row.transactionDateTime}, #{row.status}, 0)
                """)
        @Options(useGeneratedKeys = true, keyProperty = "row.id")
        int insertOrder(@Param("row") PocOrder row);
    }

    static final class PocOrder {
        /**
         * MySQL AUTO_INCREMENT 回填值。
         */
        private Long id;
        /**
         * Binding 表关联使用的动作单号。
         */
        private final String operationId;
        /**
         * 决定季度物理表的分片时间。
         */
        private final LocalDateTime transactionDateTime;
        /**
         * 用于事务和主从语义断言的状态。
         */
        private final String status;

        private PocOrder(String operationId, LocalDateTime transactionDateTime, String status) {
            this.operationId = operationId;
            this.transactionDateTime = transactionDateTime;
            this.status = status;
        }

        /**
         * @return 自增主键
         */
        public Long getId() {
            return id;
        }

        /**
         * @param id MyBatis 回填的自增主键
         */
        public void setId(Long id) {
            this.id = id;
        }

        /**
         * @return 动作单号
         */
        public String getOperationId() {
            return operationId;
        }

        /**
         * @return 分片时间
         */
        public LocalDateTime getTransactionDateTime() {
            return transactionDateTime;
        }

        /**
         * @return 交易状态
         */
        public String getStatus() {
            return status;
        }
    }
}
