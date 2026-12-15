package com.scott.payment.component.db.auth.support;

import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.sql.DriverManager;

/** 仅使用测试容器内的合成凭据，验证真实数据库的只读预检和行锁批处理。 */
@Testcontainers(disabledWithoutDocker = true)
class MerchantKeyMigrationMysqlTests {

    @Container
    private static final MySQLContainer<?> DATABASE = new MySQLContainer<>(DockerImageName.parse("mysql:8.4"));

    @Test
    void verifiesBatchMigrationOnMysql() throws Exception {
        try (var connection = DriverManager.getConnection(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword())) {
            MerchantKeyMigrationTests.verifyMigration(connection);
        }
    }
}
