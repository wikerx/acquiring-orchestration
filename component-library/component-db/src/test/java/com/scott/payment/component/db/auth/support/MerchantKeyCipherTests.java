package com.scott.payment.component.db.auth.support;

import com.scott.payment.component.db.auth.support.MerchantKeyCipher.Purpose;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MerchantKeyCipherTests {

    private final byte[] key = new SecureRandom().generateSeed(32);
    private final MerchantKeyCipher cipher = new MerchantKeyCipher(key, false);

    @Test
    void randomizesAndBindsEachPurposeMerchantAndRevision() {
        for (Purpose purpose : Purpose.values()) {
            String value = cipher.seal(purpose, "M1", "version", "fixture");
            assertThat(value).doesNotContain("fixture").isNotEqualTo(cipher.seal(purpose, "M1", "version", "fixture"));
            assertThat(cipher.open(purpose, "M1", "version", value)).isEqualTo("fixture");
            assertThatThrownBy(() -> cipher.open(purpose, "M2", "version", value)).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> cipher.open(purpose, "M1", "other", value)).isInstanceOf(IllegalStateException.class);
            Purpose other = purpose == Purpose.JWT ? Purpose.MERCHANT_RESPONSE : Purpose.JWT;
            assertThatThrownBy(() -> cipher.open(other, "M1", "version", value)).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void legacyWindowDoesNotAcceptCorruptOrUnknownEnvelopes() {
        var window = new MerchantKeyCipher(key, true);
        assertThat(window.open(Purpose.JWT, "M1", "v", "legacy")).isEqualTo("legacy");
        assertThatThrownBy(() -> cipher.open(Purpose.JWT, "M1", "v", "legacy")).isInstanceOf(IllegalStateException.class);
        for (String bad : new String[]{"vexra:2:abc", "vexra:1:broken", "vexra:1:!!!"}) {
            assertThatThrownBy(() -> window.open(Purpose.JWT, "M1", "v", bad)).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void everyProfileRequiresAnExplicitLegacyReadWindow() throws Exception {
        var factory = new MerchantKeyConfiguration();
        for (String profile : new String[]{"dev", "test", "uat", "prod"}) {
            var env = new MockEnvironment().withProperty("payment.merchant-keys.master-key",
                    Base64.getEncoder().encodeToString(key));
            env.setActiveProfiles(profile);
            var strict = factory.merchantKeyCipher(env);
            assertThatThrownBy(() -> strict.open(Purpose.JWT, "M", "v", "legacy"))
                    .as("默认拒绝旧格式，环境 %s", profile)
                    .isInstanceOf(IllegalStateException.class);

            env.setProperty("payment.merchant-keys.allow-legacy-read", "true");
            var window = factory.merchantKeyCipher(env);
            assertThat(window.open(Purpose.JWT, "M", "v", "legacy")).isEqualTo("legacy");
            String sealed = window.seal(Purpose.JWT, "M", "v", "fixture");
            assertThat(strict.open(Purpose.JWT, "M", "v", sealed)).isEqualTo("fixture");
        }
    }

    @Test
    void masterMustDifferFromCurrentAndPreviousMfaKeys() {
        String encoded = Base64.getEncoder().encodeToString(key);
        for (String property : new String[]{"payment.mfa.secret", "payment.mfa.previous-secrets"}) {
            var env = new MockEnvironment().withProperty("payment.merchant-keys.master-key", encoded)
                    .withProperty(property, encoded);
            assertThatThrownBy(() -> new MerchantKeyConfiguration().merchantKeyCipher(env))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void developmentKeyIsStableAndOtherProfilesRequireExplicitKey(@TempDir Path directory) throws Exception {
        assertThat(MerchantKeyConfiguration.localKey(directory)).isEqualTo(MerchantKeyConfiguration.localKey(directory));
        var factory = new MerchantKeyConfiguration();
        for (String profile : new String[]{"test", "uat", "prod", "dev,prod"}) {
            var env = new MockEnvironment();
            env.setActiveProfiles(profile.split(","));
            assertThatThrownBy(() -> factory.merchantKeyCipher(env)).isInstanceOf(IllegalStateException.class);
            env.setProperty("payment.merchant-keys.master-key", Base64.getEncoder().encodeToString(key));
            String value = cipher.seal(Purpose.JWT, "M", "v", "fixture");
            assertThat(factory.merchantKeyCipher(env).open(Purpose.JWT, "M", "v", value)).isEqualTo("fixture");
        }
    }
}
