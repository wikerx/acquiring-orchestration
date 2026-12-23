package com.scott.payment.capability.governance;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.scott.payment.capability.governance.MerchantPaymentGovernanceService.Scope;
import com.scott.payment.capability.governance.MerchantPaymentModels.Apply;
import com.scott.payment.capability.governance.MerchantPaymentModels.BaselineApprove;
import com.scott.payment.capability.governance.MerchantPaymentModels.BaselineSubmit;
import com.scott.payment.capability.governance.MerchantPaymentModels.Change;
import com.scott.payment.capability.governance.MerchantPaymentModels.Decision;
import com.scott.payment.capability.governance.MerchantPaymentModels.Evidence;
import com.scott.payment.capability.governance.MerchantPaymentRepository.Actor;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/** 仅使用专用 MySQL 连接级临时表，验证宿主事务、授权版本、命令重试和复核隔离。 */
@EnabledIfEnvironmentVariable(named = "REQ001_DIRECTORY_TEST_JDBC_URL", matches = "jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/req001_[A-Za-z0-9_]+(?:\\?.*)?")
class MerchantPaymentGovernanceMySqlTest {

    private static final String MERCHANT = "fixture-governance";
    private static final String VISA = "CARD_BRAND:VISA";
    private static final Scope APPLICANT = actor("MERCHANT", 11);
    private static final Scope REVIEWER = actor("ADMIN", 22);

    @Configuration
    @EnableTransactionManagement
    static class Transactions {
    }

    private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
    private final List<MerchantPaymentGovernanceEvent> events = new ArrayList<>();
    private Connection connection;
    private JdbcTemplate jdbc;
    private MerchantPaymentGovernanceService service;
    private boolean failPublication;

    @BeforeEach
    void setUp() throws Exception {
        connection = DriverManager.getConnection(System.getenv("REQ001_DIRECTORY_TEST_JDBC_URL"),
                System.getenv("REQ001_DIRECTORY_TEST_MYSQL_USER"),
                System.getenv("REQ001_DIRECTORY_TEST_MYSQL_PASSWORD"));
        var source = new SingleConnectionDataSource(connection, true);
        jdbc = new JdbcTemplate(source);
        assertThat(jdbc.queryForObject("SELECT DATABASE()", String.class)).startsWith("req001_");
        createTemporaryTables();
        var repository = new MerchantPaymentRepository(new NamedParameterJdbcTemplate(source));
        var ids = new AtomicLong(1000);
        context.register(Transactions.class);
        context.registerBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(source));
        context.registerBean(MerchantPaymentGovernanceService.class, () -> new MerchantPaymentGovernanceService(
                repository, () -> Long.toString(ids.incrementAndGet()), new ObjectMapper().findAndRegisterModules(),
                event -> {
                    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
                    if (failPublication) {
                        throw new IllegalStateException("synthetic publication failure");
                    }
                    events.add((MerchantPaymentGovernanceEvent) event);
                }, mock(MerchantPaymentMethodReadiness.class)));
        context.refresh();
        service = context.getBean(MerchantPaymentGovernanceService.class);
    }

    @AfterEach
    void close() throws Exception {
        try {
            context.close();
        } finally {
            if (connection != null) {
                connection.close();
            }
        }
    }

    @Test
    void approvalAndGrantChangesReplayOnceAndKeepReviewersSeparate() {
        var request = new Apply("submit", List.of("card_brand:visa", VISA), null);
        var batch = service.apply(APPLICANT, MERCHANT, request);
        assertThat(service.apply(APPLICANT, MERCHANT, request)).isEqualTo(batch);
        assertThat(batch.itemCount()).isOne();
        var item = service.application(REVIEWER, batch.applicationNo()).items().get(0);
        long itemId = Long.parseLong(item.id());
        var decision = new Decision("approve", item.version(), "APPROVE", null);
        var sameUser = new Scope(APPLICANT.merchants(), new Actor("ADMIN", 999, 11, "other-account"));
        assertThatThrownBy(() -> service.decide(sameUser, itemId, decision))
                .isInstanceOfSatisfying(ServiceException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ApiResultEnum.FORBIDDEN.getCode()));
        var approval = service.decide(REVIEWER, itemId, decision);
        assertThat(service.decide(REVIEWER, itemId, decision)).isEqualTo(approval);
        assertThat(approval.authorizationVersion()).isEqualTo("1");
        var change = new Change("suspend", "1", "test", null, null);
        var suspended = service.changeGrant(REVIEWER, MERCHANT, VISA, "SUSPEND", change);
        assertThat(service.changeGrant(REVIEWER, MERCHANT, VISA, "SUSPEND", change)).isEqualTo(suspended);
        assertThatThrownBy(() -> service.changeGrant(REVIEWER, MERCHANT, VISA, "TERMINATE", change))
                .isInstanceOfSatisfying(ServiceException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ApiResultEnum.IDEMPOTENCY_REQUEST_CONFLICT.getCode()));
        assertThat(service.feeAuthorizations(REVIEWER, MERCHANT).methods()).singleElement()
                .satisfies(method -> assertThat(method.authorizationStatus()).isEqualTo("SUSPENDED"));
        assertThat(events).extracting(MerchantPaymentGovernanceEvent::action)
                .containsExactly("SUBMIT", "APPROVE", "SUSPEND");
        assertThat(events).extracting(MerchantPaymentGovernanceEvent::authorizationRevision)
                .containsExactly(0L, 1L, 2L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM merchant_review_record", Integer.class)).isEqualTo(4);
    }

    @Test
    void failedEventRollsBackApprovalReceiptGrantAndRevisionBeforeRetry() {
        var batch = service.apply(APPLICANT, MERCHANT, new Apply("submit", List.of(VISA), null));
        long item = Long.parseLong(service.application(REVIEWER, batch.applicationNo()).items().get(0).id());
        var decision = new Decision("approve", "1", "APPROVE", null);
        failPublication = true;
        assertThatThrownBy(() -> service.decide(REVIEWER, item, decision))
                .isInstanceOf(IllegalStateException.class).hasMessage("synthetic publication failure");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM merchant_payment_authorization", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM merchant_review_record", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT payment_authorization_revision FROM base_merchant_info", Long.class))
                .isZero();
        assertThat(service.application(REVIEWER, batch.applicationNo()).items().get(0).status())
                .isEqualTo("PENDING_REVIEW");
        failPublication = false;
        assertThat(service.decide(REVIEWER, item, decision).status()).isEqualTo("APPROVED");
        assertThat(events).hasSize(2);
    }

    @Test
    void historyRequiresAnotherReviewerAndFreezesOnlyConfirmedMethods() {
        var maker = actor("ADMIN", 33);
        var cutoff = LocalDateTime.of(2025, 1, 2, 0, 0);
        var input = new BaselineSubmit("apply-history", cutoff, List.of(
                new Evidence(VISA, "SUCCESSFUL_PAYMENT", "sample-a", cutoff),
                new Evidence("METHOD:PAYPAL", "HISTORICAL_CONFIG", "sample-b", cutoff)), "test");
        var batch = service.submitBaseline(maker, MERCHANT, input);
        assertThat(service.submitBaseline(maker, MERCHANT, input)).isEqualTo(batch);
        var decision = new BaselineApprove("confirm", List.of(VISA), "test");
        assertThatThrownBy(() -> service.approveBaseline(maker, MERCHANT, batch.batchRef(), decision))
                .isInstanceOfSatisfying(ServiceException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ApiResultEnum.FORBIDDEN.getCode()));
        var approved = service.approveBaseline(REVIEWER, MERCHANT, batch.batchRef(), decision);
        assertThat(service.approveBaseline(REVIEWER, MERCHANT, batch.batchRef(), decision)).isEqualTo(approved);
        assertThat(approved.unresolvedCount()).isOne();
        assertThat(service.baseline(REVIEWER, MERCHANT, batch.batchRef()).approvedItemKeys()).containsExactly(VISA);
        assertThat(events).extracting(MerchantPaymentGovernanceEvent::itemKey).containsExactly(VISA);
    }

    @Test
    void resubmissionAdvancesTheRoundAndWithdrawalRetainsItsHistory() {
        var batch = service.apply(APPLICANT, MERCHANT, new Apply("submit", List.of(VISA), null));
        long id = Long.parseLong(service.application(REVIEWER, batch.applicationNo()).items().get(0).id());
        service.decide(REVIEWER, id, new Decision("return", "1", "RETURN", "missing"));
        var update = new Change("again", "2", "added", null, null);
        var updated = service.changeApplication(APPLICANT, id, update, true);
        assertThat(service.changeApplication(APPLICANT, id, update, true)).isEqualTo(updated);
        service.changeApplication(APPLICANT, id, new Change("withdraw", "3", null, null, null), false);
        var row = service.application(REVIEWER, batch.applicationNo()).items().get(0);
        assertThat(row.status()).isEqualTo("WITHDRAWN");
        assertThat(row.roundNo()).isEqualTo(2);
        assertThat(row.history()).extracting(MerchantPaymentModels.HistoryRow::action)
                .containsExactly("WITHDRAW", "RESUBMIT", "RETURN", "SUBMIT");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM merchant_payment_authorization", Integer.class)).isZero();
    }

    private static Scope actor(String app, long user) {
        return new Scope(MerchantPaymentScope.limited(Set.of(MERCHANT)), new Actor(app, user * 10, user, app));
    }

    /** 仅截取受测表的列和约束，原建表脚本中的删除及其他语句不执行。 */
    private void createTemporaryTables() throws Exception {
        String schema = Files.readString(schemaPath());
        for (String table : List.of("merchant_payment_authorization", "merchant_payment_application_item",
                "merchant_review_record")) {
            String prefix = "CREATE TABLE `" + table + "` (";
            int start = schema.indexOf(prefix);
            int end = schema.indexOf("\n) ENGINE=", start);
            assertThat(start).isNotNegative();
            assertThat(end).isGreaterThan(start);
            jdbc.execute("CREATE TEMPORARY TABLE `" + table + "` (" + schema.substring(start + prefix.length(), end)
                    + "\n) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
        }
        jdbc.execute("""
                CREATE TEMPORARY TABLE base_merchant_info (
                    merchant_id VARCHAR(32) PRIMARY KEY, payment_authorization_revision BIGINT,
                    deleted INT, payment_admission_mode VARCHAR(32), payment_baseline_batch_ref VARCHAR(40),
                    payment_admission_cutover_time DATETIME(3), gmt_create DATETIME(3)
                ) ENGINE=InnoDB
                """);
        jdbc.update("INSERT INTO base_merchant_info VALUES (?, 0, 0, NULL, NULL, NULL, '2025-01-01')", MERCHANT);
        jdbc.execute("CREATE TEMPORARY TABLE sys_dict_type (id INT, dict_type VARCHAR(40), status INT, deleted INT)");
        jdbc.execute("""
                CREATE TEMPORARY TABLE sys_dict_data (
                    id INT, dict_type VARCHAR(40), dict_value VARCHAR(32), dict_label VARCHAR(32),
                    locale VARCHAR(8), dict_sort INT, status INT, deleted INT
                )
                """);
        jdbc.update("INSERT INTO sys_dict_type VALUES (1, 'card_brand', 1, 0), (2, 'acquiring_payment_method', 1, 0)");
        jdbc.update("""
                INSERT INTO sys_dict_data VALUES
                    (1, 'card_brand', 'VISA', 'Visa', 'en-US', 1, 1, 0),
                    (2, 'acquiring_payment_method', 'BANK_CARD', 'Card', 'en-US', 2, 1, 0)
                """);
    }

    private static Path schemaPath() {
        for (Path dir = Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
            Path schema = dir.resolve("docs/sql/payment_acquiring_表结构.sql");
            if (Files.isRegularFile(schema)) {
                return schema;
            }
        }
        throw new IllegalStateException("未找到支付方式治理测试所需的工程建表脚本");
    }
}
