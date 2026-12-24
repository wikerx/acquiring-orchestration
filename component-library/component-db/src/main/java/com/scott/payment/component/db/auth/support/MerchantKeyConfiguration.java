package com.scott.payment.component.db.auth.support;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.env.Environment;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Set;

/** 仅由处理密钥正文的服务装配。开发机共用本机私有文件，其他环境必须独立注入主密钥。 */
@Configuration(proxyBeanMethods = false)
public class MerchantKeyConfiguration {

    /** 仅在独立开发环境允许本地密钥来源，旧格式读取仍须显式开启迁移兼容配置。 */
    @Bean
    @Lazy
    public MerchantKeyCipher merchantKeyCipher(Environment environment) throws IOException {
        boolean development = Arrays.equals(environment.getActiveProfiles(), new String[]{"dev"});
        String value = environment.getProperty("payment.merchant-keys.master-key");
        if (value == null && development) {
            value = localKey(Path.of(System.getProperty("user.home"), ".vexra"));
        }
        if (value == null || value.isBlank()
                || value.trim().equals(environment.getProperty("payment.mfa.secret", "").trim())
                || Arrays.stream(environment.getProperty("payment.mfa.previous-secrets", String[].class, new String[0]))
                        .map(String::trim).anyMatch(value.trim()::equals)) {
            throw new IllegalStateException("请独立配置 payment.merchant-keys.master-key");
        }
        byte[] key = Base64.getDecoder().decode(value.trim());
        try {
            // dev 只改变主密钥的来源。任何环境读取旧格式都需要显式开启迁移窗口。
            return new MerchantKeyCipher(key, environment.getProperty(
                    "payment.merchant-keys.allow-legacy-read", Boolean.class, false));
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    /** 先写仅本人可读的临时文件，再原子创建硬链接，多个服务并发启动不会覆盖彼此的密钥。 */
    static String localKey(Path directory) throws IOException {
        Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(
                PosixFilePermissions.fromString("rwx------")));
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("开发密钥目录无效");
        }
        Path file = directory.resolve("merchant-keys-v1");
        Set<java.nio.file.attribute.PosixFilePermission> permissions = PosixFilePermissions.fromString("rw-------");
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
            Path staging = Files.createTempFile(directory, ".key-", ".tmp",
                    PosixFilePermissions.asFileAttribute(permissions));
            byte[] bytes = new byte[32];
            try {
                new SecureRandom().nextBytes(bytes);
                Files.writeString(staging, Base64.getEncoder().encodeToString(bytes));
                Files.createLink(file, staging);
            } catch (java.nio.file.FileAlreadyExistsException concurrentStart) {
                // 另一实例已完成首次创建，下方统一校验并读取。
            } finally {
                Arrays.fill(bytes, (byte) 0);
                Files.deleteIfExists(staging);
            }
        }
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                || !permissions.equals(Files.getPosixFilePermissions(file))) {
            throw new IOException("开发密钥必须为权限 0600 的普通文件");
        }
        return Files.readString(file);
    }
}
