package com.scott.payment.component.db.auth.support;

import com.scott.payment.component.core.exception.ServiceException;
import org.junit.jupiter.api.Test;

import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MerchantKeyMigrationTests {

    @Test
    void checkApplyRepeatAndVerifyAllThreePurposesWithMerchantHeldPrivateKey() throws Exception {
        try (var connection = DriverManager.getConnection("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL")) {
            verifyMigration(connection);
        }
    }

    /** 用相同数据在内存库和隔离 MySQL 验证跨批、重入、强校验及自持材料。 */
    static void verifyMigration(Connection connection) throws Exception {
        byte[] master = new SecureRandom().generateSeed(32);
        var compatible = new MerchantKeyCipher(master, true);
        var strict = new MerchantKeyCipher(master, false);
        var pair = KeyPairGenerator.getInstance("RSA").generateKeyPair();
        String pub = Base64.getEncoder().encodeToString(pair.getPublic().getEncoded());
        String priv = Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded());
        try (var ddl = connection.createStatement()) {
            connection.setAutoCommit(false);
            ddl.execute("CREATE TABLE base_merchant_jwt_key (id bigint PRIMARY KEY, merchant_id varchar(32), "
                    + "key_version varchar(32), merchant_key varchar(256), gmt_modified timestamp)");
            for (int id = 1; id <= 105; id++) {
                ddl.execute("INSERT INTO base_merchant_jwt_key VALUES (" + id + ", 'm', 'v" + id + "', 'fixture', CURRENT_TIMESTAMP)");
            }
            for (String table : List.of("base_platform_payload_key", "base_merchant_response_key")) {
                ddl.execute("CREATE TABLE " + table + " (id bigint PRIMARY KEY, merchant_id varchar(32), "
                        + "public_key_x509_base64 text, private_key_pkcs8_base64 text, gmt_modified timestamp)");
                try (var insert = connection.prepareStatement("INSERT INTO " + table
                        + " VALUES (?, 'm', ?, ?, CURRENT_TIMESTAMP)")) {
                    insert.setLong(1, 1);
                    insert.setString(2, pub);
                    insert.setString(3, priv);
                    insert.executeUpdate();
                    if (table.contains("response")) {
                        insert.setLong(1, 2);
                        insert.setString(3, null);
                        insert.executeUpdate();
                    }
                }
            }
            connection.commit();
            // 第三张表配对失败时，直接执行 apply 也不能提交前两张表的任何一批。
            var other = KeyPairGenerator.getInstance("RSA").generateKeyPair();
            try (var replace = connection.prepareStatement(
                    "UPDATE base_merchant_response_key SET public_key_x509_base64 = ? WHERE id = 1")) {
                replace.setString(1, Base64.getEncoder().encodeToString(other.getPublic().getEncoded()));
                assertThat(replace.executeUpdate()).isEqualTo(1);
                connection.commit();
                assertThatThrownBy(() -> MerchantKeyMigration.run(connection, compatible, true))
                        .isInstanceOf(ServiceException.class);
                try (var records = ddl.executeQuery(
                        "SELECT COUNT(*) FROM base_merchant_jwt_key WHERE merchant_key = 'fixture'")) {
                    assertThat(records.next()).isTrue();
                    assertThat(records.getInt(1)).isEqualTo(105);
                }
                try (var records = ddl.executeQuery(
                        "SELECT private_key_pkcs8_base64 FROM base_platform_payload_key WHERE id = 1")) {
                    assertThat(records.next()).isTrue();
                    assertThat(priv.equals(records.getString(1))).isTrue();
                }
                replace.setString(1, pub);
                assertThat(replace.executeUpdate()).isEqualTo(1);
                connection.commit();
            }
            connection.setReadOnly(true);
            assertThat(MerchantKeyMigration.run(connection, compatible, false)).isEqualTo(107);
            assertThatThrownBy(() -> MerchantKeyMigration.run(connection, strict, false))
                    .isInstanceOf(IllegalStateException.class);
            connection.setReadOnly(false);
            assertThat(MerchantKeyMigration.run(connection, compatible, true)).isEqualTo(107);
            assertThat(MerchantKeyMigration.run(connection, compatible, true)).isZero();
            assertThat(MerchantKeyMigration.run(connection, strict, false)).isZero();
            try (var records = ddl.executeQuery("SELECT merchant_key FROM base_merchant_jwt_key WHERE id = 105")) {
                assertThat(records.next()).isTrue();
                assertThat(strict.open(MerchantKeyCipher.Purpose.JWT, "m", "v105", records.getString(1))).isEqualTo("fixture");
            }
        }
    }
}
