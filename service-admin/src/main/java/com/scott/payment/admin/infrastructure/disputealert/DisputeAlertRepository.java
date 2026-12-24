package com.scott.payment.admin.infrastructure.disputealert;

import com.alibaba.fastjson2.TypeReference;
import com.scott.payment.admin.dto.risk.DisputeAlertDtos.*;
import com.scott.payment.component.core.json.JsonUtils;
import com.scott.payment.component.core.model.PageRequest;
import com.scott.payment.component.core.model.PageResult;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.sql.Types;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** 预警配置及加密凭据的数据访问，所有修改由配置应用事务管理。 */
@Repository
public class DisputeAlertRepository {

    private static final String CURRENT_CREDENTIAL_JOIN = """
            LEFT JOIN dispute_alert_credential_version current_keys
              ON current_keys.account_id = a.id AND current_keys.version = a.credential_version
              AND current_keys.public_key_cipher IS NOT NULL AND current_keys.private_key_cipher IS NOT NULL
            """;
    private static final String PROVIDER_CREDENTIAL_JOIN = """
            LEFT JOIN dispute_alert_credential_version provider_keys
              ON provider_keys.account_id = a.id AND provider_keys.version = a.credential_version
            """;
    private static final String ACCOUNT_COLUMNS = """
            a.id, a.platform_id, p.code platform_code, p.name platform_name, p.enabled platform_enabled,
            a.environment, a.merchant_number, a.status, a.credential_version,
            (current_keys.version IS NOT NULL) credentials_registered, a.version, a.update_time
            """;
    private static final String ACCOUNT_FROM = """
            FROM dispute_alert_account a JOIN dispute_alert_platform p ON p.id = a.platform_id
            """ + CURRENT_CREDENTIAL_JOIN;
    private static final String SOURCE_COLUMNS = """
            ap.id account_product_id, a.id account_id, p.id platform_id, p.name platform_name, p.code platform_code,
            a.environment, a.merchant_number, a.status account_status, ap.status product_status,
            p.enabled platform_enabled, pp.enabled platform_product_enabled, pp.id platform_product_id,
            pp.product, pp.coverage, current_keys.version credential_version,
            a.provider_activation_validated
            """;
    private static final String SOURCE_FROM = """
            FROM dispute_alert_account_product ap
            JOIN dispute_alert_account a ON a.id = ap.account_id
            JOIN dispute_alert_platform p ON p.id = a.platform_id
            JOIN dispute_alert_platform_product pp ON pp.id = ap.platform_product_id
            """ + CURRENT_CREDENTIAL_JOIN;
    private static final String BINDING_FROM = SOURCE_FROM + """
            JOIN dispute_alert_mid_binding b ON b.account_product_id = ap.id
            LEFT JOIN channel_mid_config m ON m.id = b.mid_config_id
            LEFT JOIN channel_info ch ON ch.id = m.channel_id
            """;
    private static final String MID_COLUMNS = """
            m.channel_code, m.channel_mid, m.mid_name, m.business_type,
            (SELECT GROUP_CONCAT(cb.card_brand ORDER BY cb.card_brand SEPARATOR ',')
                FROM channel_payment_capability cap
                JOIN channel_capability_card_brand cb ON cb.capability_id = cap.id AND cb.brand_status = 1 AND cb.deleted = 0
                WHERE cap.channel_id = m.channel_id AND cap.business_type = 'ACQUIRING'
                    AND cap.payment_method = 'BANK_CARD' AND cap.capability_status = 1 AND cap.deleted = 0
                    AND (m.card_brand_scope = 'ALL' OR FIND_IN_SET(cb.card_brand, m.card_brand_scope) > 0)) effective_card_brands,
            IFNULL((m.mid_status = 1 AND m.deleted = 0 AND IFNULL(ch.channel_status, 0) = 1
              AND IFNULL(ch.support_acquiring, 0) = 1 AND IFNULL(ch.deleted, -1) = 0
              AND (m.payment_method_scope = 'ALL' OR FIND_IN_SET('BANK_CARD', m.payment_method_scope) > 0)
              AND (m.effective_time IS NULL OR m.effective_time <= CURRENT_TIMESTAMP(3))
              AND (m.expire_time IS NULL OR m.expire_time > CURRENT_TIMESTAMP(3))), 0) mid_available
            """;
    private static final String BINDING_COLUMNS = """
            b.id, b.mid_config_id, b.external_merchant_id, b.upstream_merchant_id, b.enrollment, b.enrollment_evidence,
            b.status, b.version, b.update_time,
            (SELECT COUNT(*) FROM dispute_alert_mid_identifier i WHERE i.binding_id = b.id) identifier_count,
            (SELECT COUNT(*) FROM dispute_alert_mid_descriptor d WHERE d.binding_id = b.id) descriptor_count,
            (EXISTS (SELECT 1 FROM dispute_alert_mid_identifier i WHERE i.binding_id = b.id AND i.enabled = 1) OR
             EXISTS (SELECT 1 FROM dispute_alert_mid_descriptor d WHERE d.binding_id = b.id AND d.enabled = 1)) has_mapping,
            """ + MID_COLUMNS + ", " + SOURCE_COLUMNS;

    private final JdbcClient jdbc;

    public DisputeAlertRepository(DataSource dataSource) {
        this.jdbc = JdbcClient.create(dataSource);
    }

    public record Platform(long id, String code, String name, PlatformType type, boolean enabled,
                           String evidence, String logoObjectKey, long version, LocalDateTime updateTime) {
    }

    public record PlatformProduct(long id, long platformId, Product product, boolean enabled, Coverage coverage) {
    }

    public record Brand(long platformProductId, String cardBrand) {
    }

    public record Account(long id, long platformId, String platformCode, String platformName, boolean platformEnabled,
                          Environment environment, String merchantNumber, Status status, Long credentialVersion,
                          boolean credentialsRegistered, long version, LocalDateTime updateTime) {
    }

    public record AccountProduct(long id, long accountId, long platformProductId, Product product, Status status,
                                 boolean platformProductEnabled, Transport transport, String host, String directory,
                                 String schedule, String sourceAuthentication, String outcomeUrl) {
        public Delivery delivery() {
            return new Delivery(transport, host, directory, schedule, sourceAuthentication, outcomeUrl);
        }
    }

    public record Credential(long accountId, long version, String publicSecretRef, String privateSecretRef,
                             String publicKeyCipher, String privateKeyCipher,
                             String publicKeyFingerprint, LocalDateTime createTime) {
        public boolean isRegistered() {
            return publicKeyCipher != null && privateKeyCipher != null;
        }

        @Override
        public String toString() {
            return "Credential[accountId=" + accountId + ", version=" + version + "]";
        }
    }

    public record ProviderConfigSummary(long accountId, String settingsJson, String registeredJson, boolean activationValidated) {
        /** 将提供方公开设置及凭据登记标记还原为展示视图，避免向外传递凭据密文。 */
        public ProviderConfigView view() {
            var settingsType = new TypeReference<Map<String, Object>>() {};
            return new ProviderConfigView(settingsJson == null ? Map.of() : JsonUtils.parseObject(settingsJson, settingsType),
                    JsonUtils.parseArray(registeredJson, String.class), activationValidated);
        }
    }

    public record CredentialMetadata(long accountId, long version, String publicKeyFingerprint, LocalDateTime createTime) {
    }

    public record Mid(long midConfigId, String channelCode, String channelMid, String midName, String businessType,
                      String effectiveCardBrands, boolean midAvailable) {
        public MidOption option() {
            return new MidOption(midConfigId, channelCode, channelMid, midName);
        }
    }

    public record Source(long accountProductId, long accountId, long platformId, String platformName, String platformCode,
                         Environment environment, String merchantNumber, Status accountStatus, Status productStatus,
                         boolean platformEnabled, boolean platformProductEnabled, long platformProductId,
                         Product product, Coverage coverage, Long credentialVersion, boolean providerActivationValidated) {
        public SourceOption option() {
            return new SourceOption(accountProductId, accountId, platformId, platformName, merchantNumber, product);
        }
    }

    public record Binding(long id, long midConfigId, long accountProductId, String externalMerchantId,
                          String upstreamMerchantId, Enrollment enrollment, String enrollmentEvidence, Status status,
                          long version, LocalDateTime updateTime, int identifierCount, int descriptorCount, boolean hasMapping) {
    }

    public record BindingContext(Binding binding, Mid mid, Source source) {
    }

    /** 按平台主键分页，使用存在性条件筛选产品，避免同一平台的多项产品造成重复计数。 */
    public PageResult<Platform> platforms(PageRequest page, String keyword, PlatformType type, Product product) {
        String from = """
                FROM dispute_alert_platform p
                WHERE (:keyword IS NULL OR LOCATE(:keyword, p.code) > 0 OR LOCATE(:keyword, p.name) > 0)
                  AND (:type IS NULL OR p.type = :type)
                  AND (:product IS NULL OR EXISTS (
                      SELECT 1 FROM dispute_alert_platform_product pp WHERE pp.platform_id = p.id AND pp.product = :product))
                """;
        return page(page, "p.*", from, "p.id", new MapSqlParameterSource()
                .addValue("keyword", keyword).addValue("type", name(type)).addValue("product", name(product)), new DataClassRowMapper<>(Platform.class));
    }

    /** 读取单个平台，写入流程可在当前事务内加行锁以串行维护关联配置。 */
    public Optional<Platform> platform(long id, boolean lock) {
        return jdbc.sql("SELECT * FROM dispute_alert_platform WHERE id = :id" + (lock ? " FOR UPDATE" : ""))
                .param("id", id).query(Platform.class).optional();
    }

    /** 保存已确定编码的平台基础信息，返回用于关联产品的主键。 */
    public long insertPlatform(String code, PlatformInput input, long actor) {
        return insert("""
                INSERT INTO dispute_alert_platform (code, name, type, enabled, evidence, create_by, update_by)
                VALUES (:code, :name, :type, :enabled, :evidence, :actor, :actor)
                """, platformParameters(input, actor).addValue("code", code));
    }

    /** 更新现有平台的可编辑属性，保留用于识别接入方的平台编码。 */
    public void updatePlatform(long id, PlatformInput input, long actor) {
        jdbc.sql("""
                UPDATE dispute_alert_platform SET name = :name, type = :type, enabled = :enabled,
                  evidence = :evidence, update_by = :actor, version = version + 1 WHERE id = :id
                """).paramSource(platformParameters(input, actor).addValue("id", id)).update();
    }

    /** 单独更新已托管的图标对象引用，移除图标时允许清空引用。 */
    public void updatePlatformLogo(long id, String key) {
        jdbc.sql("UPDATE dispute_alert_platform SET logo_object_key = :key WHERE id = :id")
                .param("key", key, Types.VARCHAR).param("id", id).update();
    }

    /** 批量读取本页平台的产品配置，空平台集合不发起查询。 */
    public List<PlatformProduct> platformProducts(List<Long> platformIds) {
        if (platformIds.isEmpty()) return List.of();
        return jdbc.sql("SELECT * FROM dispute_alert_platform_product WHERE platform_id IN (:ids) ORDER BY id")
                .param("ids", platformIds).query(PlatformProduct.class).list();
    }

    /** 按平台与产品的组合查找能力配置，用于校验账号能否接入该产品。 */
    public Optional<PlatformProduct> platformProduct(long platformId, Product product) {
        return jdbc.sql("SELECT * FROM dispute_alert_platform_product WHERE platform_id = :id AND product = :product")
                .param("id", platformId).param("product", product.name()).query(PlatformProduct.class).optional();
    }

    /** 一次加载指定平台产品关联的卡品牌，供候选来源与绑定详情共用。 */
    public List<Brand> brands(List<Long> platformProductIds) {
        if (platformProductIds.isEmpty()) return List.of();
        return jdbc.sql("""
                SELECT platform_product_id, card_brand FROM dispute_alert_platform_product_brand
                WHERE platform_product_id IN (:ids) ORDER BY card_brand
                """).param("ids", platformProductIds).query(Brand.class).list();
    }

    /** 新增或更新产品能力后重建其卡品牌关联，调用方需在同一事务内持有平台锁。 */
    public void savePlatformProduct(long platformId, PlatformProduct existing, PlatformProductInput input, List<String> brands) {
        long id;
        if (existing == null) {
            id = insert("""
                    INSERT INTO dispute_alert_platform_product (platform_id, product, enabled, coverage)
                    VALUES (:platform, :product, :enabled, :coverage)
                    """, new MapSqlParameterSource().addValue("platform", platformId).addValue("product", input.product().name())
                    .addValue("enabled", input.enabled()).addValue("coverage", input.coverage().name()));
        } else {
            id = existing.id();
            jdbc.sql("UPDATE dispute_alert_platform_product SET enabled = :enabled, coverage = :coverage WHERE id = :id")
                    .param("id", id).param("enabled", input.enabled()).param("coverage", input.coverage().name()).update();
            jdbc.sql("DELETE FROM dispute_alert_platform_product_brand WHERE platform_product_id = :id").param("id", id).update();
        }
        for (String brand : brands) {
            jdbc.sql("INSERT INTO dispute_alert_platform_product_brand (platform_product_id, card_brand) VALUES (:id, :brand)")
                    .param("id", id).param("brand", brand).update();
        }
    }

    /** 检查是否已有账号产品引用该能力，防止删除仍被使用的配置。 */
    public boolean platformProductInUse(long id) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM dispute_alert_account_product WHERE platform_product_id = :id)")
                .param("id", id).query(Boolean.class).single();
    }

    /** 调用方确认产品未被账号引用后，先删除卡品牌关联，再删除平台产品。 */
    public void removeUnassignedProduct(long id) {
        jdbc.sql("DELETE FROM dispute_alert_platform_product_brand WHERE platform_product_id = :id").param("id", id).update();
        jdbc.sql("DELETE FROM dispute_alert_platform_product WHERE id = :id").param("id", id).update();
    }

    /** 按接入账号分页，结合部署环境、平台和已配置产品过滤结果。 */
    public PageResult<Account> accounts(PageRequest page, Long platformId, Environment environment, Product product, String keyword) {
        String from = ACCOUNT_FROM + """
                WHERE (:platform IS NULL OR a.platform_id = :platform)
                  AND (:environment IS NULL OR a.environment = :environment)
                  AND (:keyword IS NULL OR LOCATE(:keyword, a.merchant_number) > 0 OR LOCATE(:keyword, p.name) > 0
                       OR LOCATE(:keyword, p.code) > 0)
                  AND (:product IS NULL OR EXISTS (
                      SELECT 1 FROM dispute_alert_account_product x
                      JOIN dispute_alert_platform_product pp ON pp.id = x.platform_product_id
                      WHERE x.account_id = a.id AND pp.product = :product))
                """;
        return page(page, ACCOUNT_COLUMNS, from, "a.id", new MapSqlParameterSource().addValue("platform", platformId)
                .addValue("environment", name(environment)).addValue("product", name(product)).addValue("keyword", keyword),
                new DataClassRowMapper<>(Account.class));
    }

    /** 联查账号与所属平台，供维护流程核对平台编码及账号版本。 */
    public Optional<Account> account(long id) {
        return jdbc.sql("SELECT " + ACCOUNT_COLUMNS + ACCOUNT_FROM + " WHERE a.id = :id")
                .param("id", id).query(Account.class).optional();
    }

    /** 通过主键锁定账号，保证凭据版本读取和切换在同一写事务内串行执行。 */
    public void lockAccount(long id) {
        jdbc.sql("SELECT id FROM dispute_alert_account WHERE id = :id FOR UPDATE").param("id", id).query(Long.class).single();
    }

    /** 保存服务端确定的部署环境及创建人，返回新账号主键。 */
    public long insertAccount(AccountCreate input, Environment environment, long actor) {
        return insert("""
                INSERT INTO dispute_alert_account (platform_id, environment, merchant_number, status, create_by, update_by)
                VALUES (:platform, :environment, :number, :status, :actor, :actor)
                """, new MapSqlParameterSource().addValue("platform", input.platformId()).addValue("environment", environment.name())
                .addValue("number", input.merchantNumber().trim()).addValue("status", input.status().name()).addValue("actor", actor));
    }

    /** 更新账号基础信息并推进版本，产品状态由独立写入维护。 */
    public void updateAccount(long id, AccountUpdate input, long actor) {
        jdbc.sql("""
                UPDATE dispute_alert_account SET merchant_number = :number, status = :status,
                  version = version + 1, update_by = :actor WHERE id = :id
                """).param("id", id).param("number", input.merchantNumber().trim()).param("status", input.status().name())
                .param("actor", actor).update();
    }

    /** 产品等关联配置变化时一并推进账号版本，使旧编辑表单失效。 */
    public void touchAccount(long id, long actor) {
        jdbc.sql("UPDATE dispute_alert_account SET version = version + 1, update_by = :actor WHERE id = :id")
                .param("id", id).param("actor", actor).update();
    }

    /** 检查账号下是否存在已登记的 MID 绑定，供上层判断能否更改标识。 */
    public boolean accountHasBinding(long id) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM dispute_alert_mid_binding b
                    JOIN dispute_alert_account_product ap ON ap.id = b.account_product_id WHERE ap.account_id = :id)
                """).param("id", id).query(Boolean.class).single();
    }

    /** 批量读取指定账号的产品及投递配置，供账号视图和单项更新复用。 */
    public List<AccountProduct> accountProducts(List<Long> accountIds) {
        if (accountIds.isEmpty()) return List.of();
        return jdbc.sql("""
                SELECT ap.*, pp.product, pp.enabled platform_product_enabled FROM dispute_alert_account_product ap
                JOIN dispute_alert_platform_product pp ON pp.id = ap.platform_product_id
                WHERE ap.account_id IN (:ids) ORDER BY ap.id
                """).param("ids", accountIds).query(AccountProduct.class).list();
    }

    /** 按账号和平台产品维护独立配置，修改当前产品时保留其他产品的状态。 */
    public void saveAccountProduct(Account account, PlatformProduct product, AccountProduct existing, Status status, Delivery delivery) {
        MapSqlParameterSource parameters = new MapSqlParameterSource().addValue("account", account.id()).addValue("platform", account.platformId())
                .addValue("product", product.id()).addValue("status", status.name()).addValue("transport", delivery.transport().name())
                .addValue("host", delivery.host()).addValue("directory", delivery.directory()).addValue("schedule", delivery.schedule())
                .addValue("authentication", delivery.sourceAuthentication()).addValue("outcome", delivery.outcomeUrl());
        if (existing == null) {
            jdbc.sql("""
                    INSERT INTO dispute_alert_account_product
                      (platform_id, account_id, platform_product_id, status, transport, host, directory, schedule, source_authentication, outcome_url)
                    VALUES (:platform, :account, :product, :status, :transport, :host, :directory, :schedule, :authentication, :outcome)
                    """).paramSource(parameters).update();
        } else {
            jdbc.sql("""
                    UPDATE dispute_alert_account_product SET status = :status, transport = :transport, host = :host,
                      directory = :directory, schedule = :schedule, source_authentication = :authentication, outcome_url = :outcome
                    WHERE id = :id
                    """).paramSource(parameters.addValue("id", existing.id())).update();
        }
    }

    /** 批量读取提供方设置和当前凭据登记标记，列表查询不加载凭据原文。 */
    public List<ProviderConfigSummary> providerConfigSummaries(List<Long> accountIds) {
        if (accountIds.isEmpty()) return List.of();
        return jdbc.sql("""
                SELECT a.id account_id, a.provider_settings_json settings_json,
                    JSON_KEYS(provider_keys.provider_credential_cipher_json) registered_json,
                    a.provider_activation_validated activation_validated
                FROM dispute_alert_account a
                """ + PROVIDER_CREDENTIAL_JOIN + "WHERE a.id IN (:ids)")
                .param("ids", accountIds).query(ProviderConfigSummary.class).list();
    }

    /** 读取已持久化的启用校验结果，供接入账号及产品启用前复核。 */
    public boolean providerActivationValidated(long accountId) {
        return jdbc.sql("SELECT provider_activation_validated FROM dispute_alert_account WHERE id = :id")
                .param("id", accountId).query(Boolean.class).single();
    }

    /** 仅为配置合并读取当前版本的字段密文，避免空白输入覆盖已登记凭据。 */
    public Map<String, String> providerCredentialCiphers(long accountId) {
        var cipherType = new TypeReference<Map<String, String>>() {};
        return jdbc.sql("""
                SELECT provider_keys.provider_credential_cipher_json
                FROM dispute_alert_account a
                """ + PROVIDER_CREDENTIAL_JOIN + """
                WHERE a.id = :id AND provider_keys.provider_credential_cipher_json IS NOT NULL
                """).param("id", accountId).query(String.class).optional()
                .map(json -> JsonUtils.parseObject(json, cipherType)).orElseGet(Map::of);
    }

    /** 为指定账号追加提供方凭据密文版本，保留创建人以便追溯变更。 */
    public void insertProviderCredential(long accountId, long version, Map<String, String> ciphers, long actor) {
        jdbc.sql("""
                INSERT INTO dispute_alert_credential_version
                    (account_id, version, provider_credential_cipher_json, create_by)
                VALUES (:account, :version, :ciphers, :actor)
                """).param("account", accountId).param("version", version)
                .param("ciphers", JsonUtils.toJsonString(ciphers)).param("actor", actor).update();
    }

    /** 将提供方设置、凭据版本引用和启用校验结果保存到同一账号。 */
    public void saveProviderConfig(long accountId, Map<String, Object> settings, Long credentialVersion, boolean activationValidated) {
        jdbc.sql("""
                UPDATE dispute_alert_account SET provider_settings_json = :settings,
                    provider_activation_validated = :validated, credential_version = :credentialVersion
                WHERE id = :id
                """).param("id", accountId).param("settings", JsonUtils.toJsonString(settings))
                .param("validated", activationValidated).param("credentialVersion", credentialVersion, Types.BIGINT).update();
    }

    /** 批量返回各账号当前生效的凭据版本、指纹及登记时间，不读取私钥正文。 */
    public List<CredentialMetadata> currentCredentials(List<Long> accountIds) {
        if (accountIds.isEmpty()) return List.of();
        return jdbc.sql("""
                SELECT current_keys.account_id, current_keys.version, current_keys.public_key_fingerprint, current_keys.create_time
                FROM dispute_alert_account a
                """ + CURRENT_CREDENTIAL_JOIN + "WHERE a.id IN (:ids) AND current_keys.version IS NOT NULL")
                .param("ids", accountIds).query(CredentialMetadata.class).list();
    }

    /** 按账号及确切版本读取公私钥密文和引用，用于保留未轮换的一侧。 */
    public Optional<Credential> credential(long accountId, Long version) {
        if (version == null) return Optional.empty();
        return jdbc.sql("""
                SELECT account_id, version, public_secret_ref, private_secret_ref, public_key_cipher, private_key_cipher,
                       public_key_fingerprint, create_time
                FROM dispute_alert_credential_version WHERE account_id = :id AND version = :version
                """)
                .param("id", accountId).param("version", version).query(Credential.class).optional();
    }

    /** 先写入不可变的凭据版本，再切换账号引用并推进版本，调用方负责事务及账号锁。 */
    public void insertCredential(Credential value, long actor) {
        jdbc.sql("""
                INSERT INTO dispute_alert_credential_version
                  (account_id, version, public_secret_ref, private_secret_ref, public_key_cipher, private_key_cipher,
                   public_key_fingerprint, create_by)
                VALUES (:account, :version, :publicRef, :privateRef, :publicCipher, :privateCipher, :fingerprint, :actor)
                """).param("account", value.accountId()).param("version", value.version())
                .param("publicRef", value.publicSecretRef()).param("privateRef", value.privateSecretRef())
                .param("publicCipher", value.publicKeyCipher()).param("privateCipher", value.privateKeyCipher())
                .param("fingerprint", value.publicKeyFingerprint()).param("actor", actor).update();
        jdbc.sql("""
                UPDATE dispute_alert_account SET credential_version = :version, version = version + 1, update_by = :actor WHERE id = :account
                """).param("account", value.accountId()).param("version", value.version()).param("actor", actor).update();
    }

    /** 只列出未删除、启用且支持收单的渠道，供 MID 筛选使用。 */
    public List<String> midChannels() {
        return jdbc.sql("""
                SELECT channel_code FROM channel_info
                WHERE channel_status = 1 AND support_acquiring = 1 AND deleted = 0
                ORDER BY channel_code
                """).query(String.class).list();
    }

    /** 在未删除的收单 MID 中按渠道和关键词查找候选，按主键倒序限制返回量。 */
    public List<Mid> mids(String channelCode, String keyword) {
        return jdbc.sql("SELECT m.id mid_config_id, " + MID_COLUMNS + """
                FROM channel_mid_config m JOIN channel_info ch ON ch.id = m.channel_id
                WHERE m.deleted = 0 AND m.business_type = 'ACQUIRING'
                  AND (:channelCode IS NULL OR m.channel_code = :channelCode)
                  AND (:keyword IS NULL OR LOCATE(:keyword, m.channel_code) > 0 OR LOCATE(:keyword, m.channel_mid) > 0
                       OR LOCATE(:keyword, m.mid_name) > 0)
                HAVING mid_available = 1 AND effective_card_brands IS NOT NULL
                ORDER BY m.id DESC LIMIT 50
                """).param("channelCode", channelCode).param("keyword", keyword).query(Mid.class).list();
    }

    /** 按配置主键读取 MID 及所属渠道信息，供绑定写入时重新核对资格。 */
    public Optional<Mid> mid(long id) {
        return jdbc.sql("SELECT m.id mid_config_id, " + MID_COLUMNS + """
                FROM channel_mid_config m LEFT JOIN channel_info ch ON ch.id = m.channel_id WHERE m.id = :id
                """).param("id", id).query(Mid.class).optional();
    }

    /** 按账号产品主键联查预警来源，供写入时复核平台、账号和产品状态。 */
    public Optional<Source> source(long accountProductId) {
        return jdbc.sql("SELECT " + SOURCE_COLUMNS + SOURCE_FROM + " WHERE ap.id = :id")
                .param("id", accountProductId).query(Source.class).optional();
    }

    /** 按环境和产品查找来源，MID 与卡品牌的匹配由应用层进一步判断。 */
    public List<Source> sources(Environment environment, Product product, String keyword) {
        return jdbc.sql("SELECT " + SOURCE_COLUMNS + SOURCE_FROM + """
                WHERE a.environment = :environment AND pp.product = :product
                  AND p.enabled = 1 AND pp.enabled = 1 AND a.status = 'ENABLED' AND ap.status = 'ENABLED'
                  AND (p.code <> 'VERXA_SHIELD' OR current_keys.version IS NOT NULL)
                  AND (:keyword IS NULL OR LOCATE(:keyword, p.name) > 0 OR LOCATE(:keyword, a.merchant_number) > 0)
                ORDER BY p.name, a.id
                """).param("environment", environment.name()).param("product", product.name()).param("keyword", keyword)
                .query(Source.class).list();
    }

    /** 按绑定记录分页，联查对应 MID 和账号产品以提供当前来源状态。 */
    public PageResult<BindingContext> bindings(PageRequest page, Long midId, Product product, Status status, String keyword) {
        String from = BINDING_FROM + """
                WHERE (:mid IS NULL OR b.mid_config_id = :mid)
                  AND (:product IS NULL OR pp.product = :product)
                  AND (:status IS NULL OR b.status = :status)
                  AND (:keyword IS NULL OR LOCATE(:keyword, m.channel_code) > 0 OR LOCATE(:keyword, m.channel_mid) > 0)
                """;
        return page(page, BINDING_COLUMNS, from, "b.id", new MapSqlParameterSource().addValue("mid", midId)
                .addValue("product", name(product)).addValue("status", name(status)).addValue("keyword", keyword),
                DisputeAlertRepository::bindingRow);
    }

    /** 读取单条绑定的上下文，识别标识和描述符由详情流程单独查询。 */
    public Optional<BindingContext> binding(long id) {
        return jdbc.sql("SELECT " + BINDING_COLUMNS + BINDING_FROM + " WHERE b.id = :id")
                .param("id", id).query(DisputeAlertRepository::bindingRow).optional();
    }

    /** 在当前事务锁定绑定主记录，避免维护映射和启停同时覆盖对方的修改。 */
    public void lockBinding(long id) {
        jdbc.sql("SELECT id FROM dispute_alert_mid_binding WHERE id = :id FOR UPDATE").param("id", id).query(Long.class).single();
    }

    /** 将上游开通信息保存为草稿，外部商户范围参与重复登记校验。 */
    public long insertBinding(BindingInput input, String externalMerchantId, long actor) {
        return insert("""
                INSERT INTO dispute_alert_mid_binding
                  (mid_config_id, account_product_id, external_merchant_id, upstream_merchant_id, enrollment, enrollment_evidence,
                   status, create_by, update_by)
                VALUES (:mid, :source, :external, :upstream, :enrollment, :evidence, 'DRAFT', :actor, :actor)
                """, bindingParameters(input, actor).addValue("external", externalMerchantId));
    }

    /** 修改开通信息并推进版本，保留原 MID、来源账号产品和外部商户范围。 */
    public void updateBinding(long id, BindingInput input, Status status, long actor) {
        jdbc.sql("""
                UPDATE dispute_alert_mid_binding SET upstream_merchant_id = :upstream, enrollment = :enrollment,
                  enrollment_evidence = :evidence, status = :status, update_by = :actor, version = version + 1 WHERE id = :id
                """).paramSource(bindingParameters(input, actor).addValue("id", id).addValue("status", status.name())).update();
    }

    /** 仅更新绑定启用状态、操作者和版本，不改写上游确认或识别映射。 */
    public void setBindingStatus(long id, Status status, long actor) {
        jdbc.sql("UPDATE dispute_alert_mid_binding SET status = :status, version = version + 1, update_by = :actor WHERE id = :id")
                .param("id", id).param("status", status.name()).param("actor", actor).update();
    }

    /** 按登记顺序返回收单识别信息及各自的启用标记。 */
    public List<IdentityInput> identifiers(long id) {
        return jdbc.sql("""
                SELECT type, acquirer, acquirer_mid, acquirer_bin, caid, enabled
                FROM dispute_alert_mid_identifier WHERE binding_id = :id ORDER BY id
                """).param("id", id).query(IdentityInput.class).list();
    }

    /** 读取绑定下的账单描述符及启用标记，供详情页还原配置。 */
    public List<DescriptorInput> descriptors(long id) {
        return jdbc.sql("SELECT descriptor AS `value`, enabled FROM dispute_alert_mid_descriptor WHERE binding_id = :id ORDER BY id")
                .param("id", id).query(DescriptorInput.class).list();
    }

    /** 列出同来源账号产品、同外部商户范围下共享有效标识的其他已启用 MID。 */
    public List<MidOption> overlappingMids(long id) {
        return jdbc.sql("""
                SELECT DISTINCT mid.id, mid.channel_code, mid.channel_mid, mid.mid_name
                FROM dispute_alert_mid_binding b
                JOIN dispute_alert_mid_binding other ON other.account_product_id = b.account_product_id
                    AND other.external_merchant_id = b.external_merchant_id
                    AND other.mid_config_id <> b.mid_config_id
                JOIN channel_mid_config mid ON mid.id = other.mid_config_id
                WHERE b.id = :id AND other.status = 'ENABLED' AND mid.deleted = 0
                    AND (EXISTS (
                        SELECT 1 FROM dispute_alert_mid_identifier original
                        JOIN dispute_alert_mid_identifier shared ON shared.binding_id = other.id
                            AND shared.enabled = 1 AND shared.type = original.type AND shared.acquirer = original.acquirer
                            AND shared.acquirer_mid = original.acquirer_mid AND shared.acquirer_bin = original.acquirer_bin
                            AND shared.caid = original.caid
                        WHERE original.binding_id = b.id AND original.enabled = 1
                    ) OR EXISTS (
                        SELECT 1 FROM dispute_alert_mid_descriptor original
                        JOIN dispute_alert_mid_descriptor shared ON shared.binding_id = other.id
                            AND shared.enabled = 1 AND shared.descriptor = original.descriptor
                        WHERE original.binding_id = b.id AND original.enabled = 1
                    ))
                ORDER BY mid.id
                """).param("id", id).query(MidOption.class).list();
    }

    /** 在绑定事务中将原识别标识和账单描述符整体替换为本次校验后的集合。 */
    public void replaceMappings(long id, List<IdentityInput> identifiers, List<DescriptorInput> descriptors) {
        jdbc.sql("DELETE FROM dispute_alert_mid_identifier WHERE binding_id = :id").param("id", id).update();
        jdbc.sql("DELETE FROM dispute_alert_mid_descriptor WHERE binding_id = :id").param("id", id).update();
        for (IdentityInput item : identifiers) {
            jdbc.sql("""
                    INSERT INTO dispute_alert_mid_identifier (binding_id, type, acquirer, acquirer_mid, acquirer_bin, caid, enabled)
                    VALUES (:id, :type, :acquirer, :mid, :bin, :caid, :enabled)
                    """).param("id", id).param("type", item.type().name()).param("acquirer", item.acquirer())
                    .param("mid", item.acquirerMid()).param("bin", item.acquirerBin()).param("caid", item.caid())
                    .param("enabled", item.enabled()).update();
        }
        for (DescriptorInput item : descriptors) {
            jdbc.sql("INSERT INTO dispute_alert_mid_descriptor (binding_id, descriptor, enabled) VALUES (:id, :value, :enabled)")
                    .param("id", id).param("value", item.value()).param("enabled", item.enabled()).update();
        }
    }

    private <T> PageResult<T> page(PageRequest request, String columns, String from, String sort,
                                   MapSqlParameterSource parameters, RowMapper<T> mapper) {
        long pageNo = request.safePageNo();
        long size = Math.min(request.safePageSize(), 100);
        long total = jdbc.sql("SELECT COUNT(*) " + from).paramSource(parameters).query(Long.class).single();
        String query = "SELECT " + columns + " " + from + " ORDER BY " + sort + " DESC LIMIT :limit OFFSET :offset";
        var statement = jdbc.sql(query).paramSource(parameters.addValue("limit", size).addValue("offset", (pageNo - 1) * size));
        List<T> rows = total == 0 ? List.of() : statement.query(mapper).list();
        return PageResult.of(total, pageNo, size, rows);
    }

    private long insert(String sql, MapSqlParameterSource parameters) {
        GeneratedKeyHolder key = new GeneratedKeyHolder();
        jdbc.sql(sql).paramSource(parameters).update(key, "id");
        return Objects.requireNonNull(key.getKey(), "missing dispute alert insert id").longValue();
    }

    private static MapSqlParameterSource platformParameters(PlatformInput input, long actor) {
        return new MapSqlParameterSource().addValue("name", input.name().trim()).addValue("type", input.type().name())
                .addValue("enabled", input.enabled()).addValue("evidence", input.evidence()).addValue("actor", actor);
    }

    private static MapSqlParameterSource bindingParameters(BindingInput input, long actor) {
        return new MapSqlParameterSource().addValue("mid", input.midConfigId()).addValue("source", input.accountProductId())
                .addValue("upstream", input.upstreamMerchantId()).addValue("enrollment", input.enrollment().name())
                .addValue("evidence", input.enrollmentEvidence()).addValue("actor", actor);
    }

    private static BindingContext bindingRow(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new BindingContext(BINDING_MAPPER.mapRow(rs, row), MID_MAPPER.mapRow(rs, row), SOURCE_MAPPER.mapRow(rs, row));
    }

    private static final DataClassRowMapper<Binding> BINDING_MAPPER = new DataClassRowMapper<>(Binding.class);
    private static final DataClassRowMapper<Mid> MID_MAPPER = new DataClassRowMapper<>(Mid.class);
    private static final DataClassRowMapper<Source> SOURCE_MAPPER = new DataClassRowMapper<>(Source.class);

    private static String name(Enum<?> value) {
        return value == null ? null : value.name();
    }
}
