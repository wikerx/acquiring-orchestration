package com.scott.payment.component.db.auth.support;

import com.scott.payment.component.db.auth.support.MerchantKeyCipher.Purpose;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Base64;

/**
 * 单独执行的存量迁移工具。无 Spring 自动启动入口，默认只读，拒绝输出密钥和数据库错误正文。
 * 逐批核验，写入前锁定记录，保留原业务时间戳。中断后按相同主密钥重复执行。
 */
public final class MerchantKeyMigration {

    /** 独立迁移进程仅依赖 JDK 日志，避免引入服务端日志配置和运行时依赖。 */
    private static final System.Logger LOGGER = System.getLogger(MerchantKeyMigration.class.getName());

    private static final int BATCH_SIZE = 100;

    private MerchantKeyMigration() {
    }

    /** 只允许预检、迁移和严格复核三种模式，凭据由进程环境注入。 */
    public static void main(String[] args) {
        if (args.length != 1 || !java.util.Set.of("check", "apply", "verify").contains(args[0])) {
            throw new IllegalArgumentException("必须指定 check、apply 或 verify");
        }
        byte[] master = Base64.getDecoder().decode(required("VEXRA_MIGRATION_KEY"));
        try (Connection connection = DriverManager.getConnection(required("VEXRA_MIGRATION_JDBC_URL"),
                required("VEXRA_MIGRATION_USER"), required("VEXRA_MIGRATION_PASSWORD"))) {
            boolean apply = "apply".equals(args[0]);
            connection.setReadOnly(!apply);
            connection.setAutoCommit(false);
            MerchantKeyCipher cipher = new MerchantKeyCipher(master, !"verify".equals(args[0]));
            long count = run(connection, cipher, apply);
            LOGGER.log(System.Logger.Level.INFO,
                    "商户密钥材料处理完成, event: MERCHANT_KEY_MIGRATION_COMPLETED, mode: {0}, materialCount: {1}",
                    args[0], Long.toString(count));
        } catch (Exception ignored) {
            throw new IllegalStateException("密钥迁移或校验失败。请核对目标、主密钥、列容量及存量密钥配对");
        } finally {
            Arrays.fill(master, (byte) 0);
        }
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("缺少环境变量 " + name);
        }
        return value;
    }

    /** 独立连接按主键升序读取，包含已停用及逻辑删除的历史材料。 */
    static long run(Connection connection, MerchantKeyCipher cipher, boolean apply) throws SQLException {
        if (connection.getAutoCommit()) {
            throw new IllegalArgumentException("迁移需要独立的手工提交连接");
        }
        try {
            if (apply) {
                // 分批提交无法回滚已完成的表。先遍历全部材料，避免存量配对异常导致部分迁移。
                // 写入时仍重新加锁和校验，维护窗口内须暂停密钥变更。
                scanAll(connection, cipher, false);
            }
            return scanAll(connection, cipher, apply);
        } catch (SQLException | RuntimeException failure) {
            connection.rollback();
            throw failure;
        }
    }

    private static long scanAll(Connection connection, MerchantKeyCipher cipher, boolean apply) throws SQLException {
        long changes = 0;
        for (Purpose purpose : Purpose.values()) {
            changes += migrate(connection, cipher, apply, purpose);
        }
        return changes;
    }

    /** 按密钥用途选择固定表和字段，分批核验材料，仅在写入模式下更新需要迁移的记录。 */
    private static long migrate(Connection connection, MerchantKeyCipher cipher, boolean apply, Purpose purpose)
            throws SQLException {
        String table = switch (purpose) {
            case JWT -> "base_merchant_jwt_key";
            case MERCHANT_RESPONSE -> "base_merchant_response_key";
            case PLATFORM_REQUEST -> "base_platform_payload_key";
        };
        String secret = purpose == Purpose.JWT ? "merchant_key" : "private_key_pkcs8_base64";
        String revision = purpose == Purpose.JWT ? "key_version" : "public_key_x509_base64";
        String sql = "SELECT id, merchant_id, " + revision + ", " + secret + " FROM " + table
                + " WHERE id > ? ORDER BY id LIMIT " + BATCH_SIZE + (apply ? " FOR UPDATE" : "");
        String update = "UPDATE " + table + " SET " + secret + " = ?, gmt_modified = gmt_modified WHERE id = ?";
        long last = Long.MIN_VALUE;
        long count = 0;
        try (var page = connection.prepareStatement(sql)) {
            int rows;
            do {
                page.setLong(1, last);
                rows = 0;
                try (var result = page.executeQuery()) {
                    while (result.next()) {
                        rows++;
                        last = result.getLong(1);
                        String merchant = result.getString(2);
                        String version = result.getString(3);
                        String stored = result.getString(4);
                        String plain = cipher.open(purpose, merchant, version, stored);
                        if (purpose != Purpose.JWT) {
                            MerchantResponseKeyPair.validate(version, plain);
                        }
                        if (plain == null && purpose != Purpose.MERCHANT_RESPONSE) {
                            throw new IllegalStateException("必需的密钥材料为空");
                        }
                        if (plain == null || !plain.equals(stored)) {
                            continue;
                        }
                        String encrypted = cipher.seal(purpose, merchant, version, plain);
                        if (!plain.equals(cipher.open(purpose, merchant, version, encrypted))) {
                            throw new IllegalStateException("迁移前后材料不一致");
                        }
                        if (apply) {
                            try (var write = connection.prepareStatement(update)) {
                                write.setString(1, encrypted);
                                write.setLong(2, last);
                                if (write.executeUpdate() != 1) {
                                    throw new IllegalStateException("密钥记录变更未生效");
                                }
                            }
                        }
                        count++;
                    }
                }
                connection.commit();
            } while (rows == BATCH_SIZE);
        }
        return count;
    }
}
