package com.scott.payment.component.security.openapi;

import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.db.auth.entity.BaseMerchantInfoDO;
import com.scott.payment.component.db.auth.entity.BaseMerchantJwtKeyDO;
import com.scott.payment.component.db.auth.entity.BaseMerchantResponseKeyDO;
import com.scott.payment.component.db.auth.entity.BasePlatformPayloadKeyDO;
import com.scott.payment.component.db.auth.mapper.BaseMerchantInfoMapper;
import com.scott.payment.component.db.auth.mapper.BaseMerchantJwtKeyMapper;
import com.scott.payment.component.db.auth.mapper.BaseMerchantResponseKeyMapper;
import com.scott.payment.component.db.auth.mapper.BasePlatformPayloadKeyMapper;
import com.scott.payment.component.db.auth.support.MerchantKeyCipher.Purpose;
import com.scott.payment.component.db.auth.support.MerchantKeyCipher;
import com.scott.payment.component.security.key.OpenApiKeyMaterialFactory.OpenApiMerchantOnboardingMaterial;
import com.scott.payment.component.security.key.OpenApiKeyMaterialFactory.RsaKeyMaterial;
import com.scott.payment.component.security.key.OpenApiKeyMaterialFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Open API Merchant Key Material Service Test 自动化测试类，位于 公共组件库，验证当前模块的正常路径、异常边界和回归场景。
 */
class OpenApiMerchantKeyMaterialServiceTest {

    private static final String MERCHANT_ID = "200046";
    private static final String MERCHANT_NAME = "Scott Test Merchant 200046";

    /**
     * 商户 OpenAPI敏感或密钥相关字段，日志和接口展示必须脱敏，必要时仅保存密文。
     */
    private BaseMerchantResponseKeyMapper responseKeyMapper;
    /**
     * JWT 密钥持久化依赖，用于验证启停不轮换材料。
     */
    private BaseMerchantJwtKeyMapper jwtKeyMapper;
    /**
     * 平台请求体密钥持久化依赖。
     */
    private BasePlatformPayloadKeyMapper platformPayloadKeyMapper;
    private OpenApiMerchantKeyMaterialService materialService;
    private OpenApiMerchantOnboardingMaterial material;
    private final MerchantKeyCipher cipher = new MerchantKeyCipher(new java.security.SecureRandom().generateSeed(32), true);

    @BeforeEach
    void setUp() {
        OpenApiKeyMaterialFactory keyMaterialFactory = new OpenApiKeyMaterialFactory();
        material = keyMaterialFactory.generateDemoOnboardingMaterial(MERCHANT_ID);

        BaseMerchantInfoMapper merchantInfoMapper = mock(BaseMerchantInfoMapper.class);
        jwtKeyMapper = mock(BaseMerchantJwtKeyMapper.class);
        platformPayloadKeyMapper = mock(BasePlatformPayloadKeyMapper.class);
        responseKeyMapper = mock(BaseMerchantResponseKeyMapper.class);

        when(merchantInfoMapper.selectOne(any())).thenReturn(merchant());
        when(jwtKeyMapper.selectOne(any())).thenReturn(jwtKey());
        when(platformPayloadKeyMapper.selectOne(any())).thenReturn(platformKey());
        when(responseKeyMapper.selectOne(any())).thenReturn(responseKey(true));

        OpenApiMerchantKeyExportProperties exportProperties = new OpenApiMerchantKeyExportProperties();
        exportProperties.setOpenApiBaseUrl("http://127.0.0.1:8004");
        exportProperties.setSdkVersion("1.0.0-SNAPSHOT");
        exportProperties.setCryptoMode("RSA-OAEP-256+A256GCM");

        OpenApiKeyExportService exportService = new OpenApiKeyExportService(exportProperties);
        materialService = new OpenApiMerchantKeyMaterialService(
                cipher,
                merchantInfoMapper,
                jwtKeyMapper,
                platformPayloadKeyMapper,
                responseKeyMapper,
                keyMaterialFactory,
                exportService,
                exportProperties
        );
    }

    /**
     * 停用当前 JWT 只切换状态，不删除、轮换或替换密钥材料。
     */
    @Test
    void shouldDisableJwtKeyWithoutRotatingMaterial() {
        String originalSecret = jwtKey().getMerchantKey();

        materialService.setEnabled(MERCHANT_ID, OpenApiKeyType.JWT_KEY, false);

        ArgumentCaptor<BaseMerchantJwtKeyDO> captor = ArgumentCaptor.forClass(BaseMerchantJwtKeyDO.class);
        verify(jwtKeyMapper).updateById(captor.capture());
        assertThat(captor.getValue().getEnabled()).isZero();
        assertThat(captor.getValue().getMerchantKey()).isEqualTo(originalSecret);
        assertThat(captor.getValue().getDeleted()).isZero();
    }

    /**
     * 重新启用 JWT 时复用原密钥并恢复新的生效窗口。
     */
    @Test
    void shouldEnableExistingJwtKeyWithoutReplacingSecret() {
        BaseMerchantJwtKeyDO disabled = jwtKey();
        disabled.setEnabled(0);
        disabled.setExpireTime(LocalDateTime.now().minusMinutes(1));
        String originalSecret = disabled.getMerchantKey();
        when(jwtKeyMapper.selectOne(any())).thenReturn(disabled);

        materialService.setEnabled(MERCHANT_ID, OpenApiKeyType.JWT_KEY, true);

        ArgumentCaptor<BaseMerchantJwtKeyDO> captor = ArgumentCaptor.forClass(BaseMerchantJwtKeyDO.class);
        verify(jwtKeyMapper).updateById(captor.capture());
        assertThat(captor.getValue().getEnabled()).isOne();
        assertThat(captor.getValue().getMerchantKey()).isEqualTo(originalSecret);
        assertThat(captor.getValue().getEffectiveTime()).isNotNull();
        assertThat(captor.getValue().getExpireTime()).isNull();
    }

    /**
     * 停用平台请求体密钥时保留原 RSA 公私钥材料。
     */
    @Test
    void shouldDisablePlatformPayloadKeyWithoutReplacingMaterial() {
        BasePlatformPayloadKeyDO original = platformKey();
        when(platformPayloadKeyMapper.selectOne(any())).thenReturn(original);

        materialService.setEnabled(MERCHANT_ID, OpenApiKeyType.PLATFORM_PAYLOAD_KEY, false);

        ArgumentCaptor<BasePlatformPayloadKeyDO> captor = ArgumentCaptor.forClass(BasePlatformPayloadKeyDO.class);
        verify(platformPayloadKeyMapper).updateById(captor.capture());
        assertThat(captor.getValue().getEnabled()).isZero();
        assertThat(captor.getValue().getPublicKeyX509Base64()).isEqualTo(original.getPublicKeyX509Base64());
        assertThat(captor.getValue().getPrivateKeyPkcs8Base64()).isEqualTo(original.getPrivateKeyPkcs8Base64());
    }

    /**
     * 停用商户响应密钥时保留原 RSA 公私钥材料。
     */
    @Test
    void shouldDisableMerchantResponseKeyWithoutReplacingMaterial() {
        BaseMerchantResponseKeyDO original = responseKey(true);
        when(responseKeyMapper.selectOne(any())).thenReturn(original);

        materialService.setEnabled(MERCHANT_ID, OpenApiKeyType.MERCHANT_RESPONSE_PRIVATE_KEY, false);

        ArgumentCaptor<BaseMerchantResponseKeyDO> captor = ArgumentCaptor.forClass(BaseMerchantResponseKeyDO.class);
        verify(responseKeyMapper).updateById(captor.capture());
        assertThat(captor.getValue().getEnabled()).isZero();
        assertThat(captor.getValue().getPublicKeyX509Base64()).isEqualTo(original.getPublicKeyX509Base64());
        assertThat(captor.getValue().getPrivateKeyPkcs8Base64()).isEqualTo(original.getPrivateKeyPkcs8Base64());
    }

    /**
     * 按类型交付商户材料，平台请求解密私钥一律禁止导出。
     */
    @Test
    void shouldCopyEachSingleKeyMaterialFromItsOwnSource() {
        assertThat(copy(OpenApiKeyType.PLATFORM_PUBLIC_KEY))
                .isEqualTo(material.platformPayloadKey().publicKeyX509Base64());
        assertThatThrownBy(() -> copy(OpenApiKeyType.PLATFORM_PRIVATE_KEY))
                .isInstanceOf(ServiceException.class);
        assertThatThrownBy(() -> materialService.download(MERCHANT_ID, OpenApiKeyType.PLATFORM_PRIVATE_KEY,
                OpenApiKeyExportFormat.PEM)).isInstanceOf(ServiceException.class);
        assertThat(copy(OpenApiKeyType.MERCHANT_RESPONSE_PUBLIC_KEY))
                .isEqualTo(material.merchantResponseKey().publicKeyX509Base64());
        assertThat(copy(OpenApiKeyType.MERCHANT_RESPONSE_PRIVATE_KEY))
                .isEqualTo(material.merchantResponseKey().privateKeyPkcs8Base64());
    }

    /**
     * 响应公钥是平台响应加密使用的公开材料，历史数据缺少响应私钥时也必须允许单独查看公钥。
     */
    @Test
    void shouldCopyMerchantResponsePublicKeyWithoutRequiringPrivateKey() {
        when(responseKeyMapper.selectOne(any())).thenReturn(responseKey(false));

        assertThat(copy(OpenApiKeyType.MERCHANT_RESPONSE_PUBLIC_KEY))
                .isEqualTo(material.merchantResponseKey().publicKeyX509Base64());
    }

    /**
     * JWT 单独下载只依赖商户号和 JWT 密钥，不能因为历史响应私钥缺失而失败。
     */
    @Test
    void shouldDownloadJwtKeyWithoutRequiringResponsePrivateKey() {
        when(responseKeyMapper.selectOne(any())).thenReturn(responseKey(false));

        OpenApiKeyDownloadFile file = materialService.download(MERCHANT_ID, OpenApiKeyType.JWT_KEY, OpenApiKeyExportFormat.TXT);
        String content = new String(file.getContent());

        assertThat(file.getFileName()).isEqualTo(MERCHANT_ID + "-merchant-jwt-key.txt");
        assertThat(content).contains("merchant.jwt.secret=" + material.merchantCredential().merchantKey());
    }

    /**
     * Admin 侧导出地址来自系统参数解析器时，查询展示和接入配置必须使用解析后的 gateway 地址。
     */
    @Test
    void shouldUseResolvedOpenApiBaseUrlForMaterialViewAndExportConfig() {
        String gatewayBaseUrl = "https://gateway.local.test";
        OpenApiMerchantKeyExportProperties exportProperties = new OpenApiMerchantKeyExportProperties();
        exportProperties.setOpenApiBaseUrl("https://ignored.example.com");
        exportProperties.setSdkVersion("1.0.0-SNAPSHOT");
        exportProperties.setCryptoMode("RSA-OAEP-256+A256GCM");
        OpenApiKeyExportService exportService = new OpenApiKeyExportService(() -> gatewayBaseUrl);
        OpenApiMerchantKeyMaterialService service = new OpenApiMerchantKeyMaterialService(
                cipher,
                mockMerchantInfoMapper(),
                mockJwtKeyMapper(),
                mockPlatformPayloadKeyMapper(),
                responseKeyMapper,
                new OpenApiKeyMaterialFactory(),
                exportService,
                exportProperties,
                () -> gatewayBaseUrl
        );

        OpenApiMerchantKeyMaterialVO vo = service.queryMaterial(MERCHANT_ID);
        String config = service.copy(MERCHANT_ID, configTextRequest()).getContent();

        assertThat(vo.getOpenApiBaseUrl()).isEqualTo(gatewayBaseUrl);
        assertThat(config).contains("merchant.openapi.base-url=" + gatewayBaseUrl + "/api/rest/");
        assertThat(config).doesNotContain("https://ignored.example.com");
    }

    /**
     * 系统参数已经带 OpenAPI 前缀时，导出配置只能保留一份前缀并统一末尾斜杠。
     */
    @Test
    void shouldNotDuplicateExistingOpenApiBasePath() {
        OpenApiKeyExportService exportService = new OpenApiKeyExportService(
                () -> "https://gateway.local.test/api/rest///");
        OpenApiKeyExportService.OpenApiKeyExportContext context =
                new OpenApiKeyExportService.OpenApiKeyExportContext(
                        MERCHANT_ID, "test-jwt-secret", "HS256", 1800L,
                        "test-platform-public-key", "test-response-private-key");

        String config = exportService.merchantConfig(context);

        assertThat(config).contains("merchant.openapi.base-url=https://gateway.local.test/api/rest/\n");
        assertThat(config).doesNotContain("/api/rest/api/rest/");
    }

    /**
     * 路径版配置随完整接入包外置加载时，密钥路径必须相对配置文件目录解析，不能依赖应用 classpath。
     */
    @Test
    void shouldExportKeyPathsRelativeToExternalConfigDirectory() {
        OpenApiKeyExportService exportService = new OpenApiKeyExportService(
                () -> "https://gateway.local.test");
        OpenApiKeyExportService.OpenApiKeyExportContext context =
                new OpenApiKeyExportService.OpenApiKeyExportContext(
                        MERCHANT_ID, "test-jwt-secret", "HS256", 1800L,
                        "test-platform-public-key", "test-response-private-key");

        String config = exportService.merchantConfig(context);

        assertThat(config)
                .contains("merchant.platform.public-key-file=keys/platform-public-key.pem\n")
                .contains("merchant.response.private-key-file=keys/merchant-response-private-key.pem\n")
                .doesNotContain("classpath:keys/");
    }

    /**
     * 完整接入配置必须包含商户响应私钥；历史私钥缺失时不能生成不完整包。
     */
    @Test
    void shouldRejectFullIntegrationMaterialWhenResponsePrivateKeyIsMissing() {
        when(responseKeyMapper.selectOne(any())).thenReturn(responseKey(false));

        assertThatThrownBy(() -> materialService.download(MERCHANT_ID, OpenApiKeyType.SDK_KIT, OpenApiKeyExportFormat.ZIP))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("商户响应私钥未配置");
        assertThatThrownBy(() -> copy(OpenApiKeyType.MERCHANT_CONFIG))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("商户响应私钥未配置");
    }

    @Test
    void encryptedRowsProduceExactlyTheThreeExpectedCredentialsInKit() throws Exception {
        BaseMerchantJwtKeyDO jwt = jwtKey();
        jwt.setKeyVersion("jwt-v1");
        jwt.setMerchantKey(cipher.seal(Purpose.JWT, MERCHANT_ID, jwt.getKeyVersion(), jwt.getMerchantKey()));
        BaseMerchantResponseKeyDO response = responseKey(true);
        response.setPrivateKeyPkcs8Base64(cipher.seal(Purpose.MERCHANT_RESPONSE, MERCHANT_ID,
                response.getPublicKeyX509Base64(), response.getPrivateKeyPkcs8Base64()));
        when(jwtKeyMapper.selectOne(any())).thenReturn(jwt);
        when(responseKeyMapper.selectOne(any())).thenReturn(response);
        byte[] content = materialService.download(MERCHANT_ID, OpenApiKeyType.SDK_KIT, OpenApiKeyExportFormat.ZIP)
                .getContent();
        Map<String, String> files = new HashMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(content))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                files.put(entry.getName(), new String(zip.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        assertThat(files.keySet()).containsExactlyInAnyOrder("merchant-config.properties",
                "merchant-config-text.properties", "keys/platform-public-key.pem",
                "keys/merchant-response-private-key.pem", "README-KEYS.txt");
        assertThat(files.get("merchant-config.properties")).contains(material.merchantCredential().merchantKey());
        assertThat(files.get("keys/platform-public-key.pem"))
                .isEqualTo(OpenApiPemUtils.toPublicKeyPem(material.platformPayloadKey().publicKeyX509Base64()));
        assertThat(files.get("keys/merchant-response-private-key.pem"))
                .isEqualTo(OpenApiPemUtils.toPrivateKeyPem(material.merchantResponseKey().privateKeyPkcs8Base64()));
        assertThat(String.join("", files.values()).replace("\n", ""))
                .doesNotContain(material.platformPayloadKey().privateKeyPkcs8Base64(), "vexra:1:");
    }

    private String copy(OpenApiKeyType keyType) {
        OpenApiKeyExportRequest request = new OpenApiKeyExportRequest();
        request.setKeyType(keyType);
        request.setExportFormat(OpenApiKeyExportFormat.TEXT);
        return materialService.copy(MERCHANT_ID, request).getContent();
    }

    private BaseMerchantInfoDO merchant() {
        BaseMerchantInfoDO row = new BaseMerchantInfoDO();
        row.setMerchantId(MERCHANT_ID);
        row.setMerchantName(MERCHANT_NAME);
        row.setDeleted(0);
        return row;
    }

    private BaseMerchantJwtKeyDO jwtKey() {
        BaseMerchantJwtKeyDO row = new BaseMerchantJwtKeyDO();
        row.setMerchantId(MERCHANT_ID);
        row.setMerchantKey(material.merchantCredential().merchantKey());
        row.setAlgorithm(material.merchantCredential().jwtAlgorithm());
        row.setExpiresSeconds(material.merchantCredential().jwtExpiresSeconds());
        row.setEnabled(1);
        row.setDeleted(0);
        return row;
    }

    private BasePlatformPayloadKeyDO platformKey() {
        RsaKeyMaterial platformKey = material.platformPayloadKey();
        BasePlatformPayloadKeyDO row = new BasePlatformPayloadKeyDO();
        row.setMerchantId(MERCHANT_ID);
        row.setPublicKeyX509Base64(platformKey.publicKeyX509Base64());
        row.setPrivateKeyPkcs8Base64(platformKey.privateKeyPkcs8Base64());
        row.setAlgorithm("RSA-OAEP-256+A256GCM");
        row.setKeySize(platformKey.keySize());
        row.setEnabled(1);
        row.setDeleted(0);
        return row;
    }

    private BaseMerchantResponseKeyDO responseKey(boolean includePrivateKey) {
        RsaKeyMaterial responseKey = material.merchantResponseKey();
        BaseMerchantResponseKeyDO row = new BaseMerchantResponseKeyDO();
        row.setMerchantId(MERCHANT_ID);
        row.setPublicKeyX509Base64(responseKey.publicKeyX509Base64());
        row.setPrivateKeyPkcs8Base64(includePrivateKey ? responseKey.privateKeyPkcs8Base64() : null);
        row.setAlgorithm("RSA-OAEP-256+A256GCM");
        row.setKeySize(responseKey.keySize());
        row.setEnabled(1);
        row.setDeleted(0);
        return row;
    }

    private OpenApiKeyExportRequest configTextRequest() {
        OpenApiKeyExportRequest request = new OpenApiKeyExportRequest();
        request.setKeyType(OpenApiKeyType.MERCHANT_CONFIG_TEXT);
        request.setExportFormat(OpenApiKeyExportFormat.TEXT);
        return request;
    }

    private BaseMerchantInfoMapper mockMerchantInfoMapper() {
        BaseMerchantInfoMapper mapper = mock(BaseMerchantInfoMapper.class);
        when(mapper.selectOne(any())).thenReturn(merchant());
        return mapper;
    }

    private BaseMerchantJwtKeyMapper mockJwtKeyMapper() {
        BaseMerchantJwtKeyMapper mapper = mock(BaseMerchantJwtKeyMapper.class);
        when(mapper.selectOne(any())).thenReturn(jwtKey());
        return mapper;
    }

    private BasePlatformPayloadKeyMapper mockPlatformPayloadKeyMapper() {
        BasePlatformPayloadKeyMapper mapper = mock(BasePlatformPayloadKeyMapper.class);
        when(mapper.selectOne(any())).thenReturn(platformKey());
        return mapper;
    }
}
