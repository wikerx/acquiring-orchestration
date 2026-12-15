package com.scott.payment.openapi;

import com.scott.payment.component.security.openapi.OpenApiKeyExportService;
import com.scott.payment.component.security.openapi.OpenApiKeyExportService.OpenApiKeyExportContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 仅验证临时接入配置解析，无数据库访问或联网交易。 */
class MerchantKitCompatibilityTests {

    @Test
    void consumesOnlyTheExpectedMerchantKit(@TempDir Path dir) throws Exception {
        var service = new OpenApiKeyExportService(() -> "https://gateway.invalid");
        var context = new OpenApiKeyExportContext("demo", "fixture-jwt", "HS256", 1800L, "fixture-public", "fixture-private");
        Path file = Files.writeString(dir.resolve("merchant-config-text.properties"), service.merchantConfigText(context));
        var material = MerchantOpenApiMpgsLiveFlowTests.readMerchantConfig(file, "demo");
        assertThat(material.merchantKey()).isEqualTo("fixture-jwt");
        assertThat(material.platformPublicKeyX509Base64()).isEqualTo("fixture-public");
        assertThat(material.merchantResponsePrivateKeyPkcs8Base64()).isEqualTo("fixture-private");
        assertThat(material.toString()).doesNotContain("fixture");
        assertThatThrownBy(() -> MerchantOpenApiMpgsLiveFlowTests.readMerchantConfig(file, "other"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MerchantOpenApiMpgsLiveFlowTests.MerchantLiveSecurityMaterial(
                "vexra:1:encrypted", "fixture-public", "fixture-private"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
