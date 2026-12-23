package com.scott.payment.capability.governance;

import com.scott.payment.capability.governance.MerchantPaymentRepository.DirectoryEntry;
import com.scott.payment.component.core.exception.ServiceException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 目录条目来自多个语言版本，启停、标签和可申请的规范键须分别核对。 */
class MerchantPaymentDirectoryTest {

    private static final String METHOD = "acquiring_payment_method";
    private static final DirectoryEntry CARD = new DirectoryEntry(METHOD, "BANK_CARD", "Card", "en-US", true);
    private static final DirectoryEntry VISA = new DirectoryEntry("card_brand", "visa", "Visa", "en-US", true);

    @Test
    void allTranslationsAndCardSwitchMustBeEnabled() {
        var disabled = new DirectoryEntry("card_brand", "VISA", "维萨", "zh-CN", false);
        assertThat(MerchantPaymentDirectory.enabled(List.of(CARD, VISA, disabled), Locale.US)).isEmpty();
        assertThat(MerchantPaymentDirectory.enabled(List.of(VISA), Locale.US)).isEmpty();
        var stopped = new DirectoryEntry(METHOD, "BANK_CARD", "Card", "en-US", false);
        assertThat(MerchantPaymentDirectory.enabled(List.of(stopped, VISA), Locale.US)).isEmpty();
    }

    @Test
    void preferredLanguageFallsBackToFirstLabelAndRetainsCatalogOrder() {
        var cn = new DirectoryEntry("card_brand", "VISA", "维萨", "zh-CN", true);
        var wallet = new DirectoryEntry(METHOD, "Test-Wallet.1", "Wallet", "en-US", true);
        var entries = List.of(CARD, wallet, VISA, cn);
        var available = MerchantPaymentDirectory.enabled(entries, Locale.SIMPLIFIED_CHINESE);
        assertThat(available.keySet()).containsExactly("METHOD:TEST-WALLET.1", "CARD_BRAND:VISA");
        assertThat(available).containsEntry("CARD_BRAND:VISA", "维萨").containsEntry("METHOD:TEST-WALLET.1", "Wallet");
        assertThat(MerchantPaymentDirectory.enabled(entries, Locale.JAPAN)).containsEntry("CARD_BRAND:VISA", "Visa");
        assertThat(MerchantPaymentGovernanceService.normalizeKey(" method:test-wallet.1 "))
                .isEqualTo("METHOD:TEST-WALLET.1");
    }

    @Test
    void catalogAndSubmissionAgreeOnReservedAndInvalidKeys() {
        for (String code : List.of("BANK_CARD", "ALL", "unknown", "none", "-invalid", "A".repeat(58))) {
            var entry = new DirectoryEntry(METHOD, code, code, "en-US", true);
            assertThat(MerchantPaymentDirectory.enabled(List.of(entry), Locale.US)).isEmpty();
            assertThatThrownBy(() -> MerchantPaymentGovernanceService.normalizeKey("METHOD:" + code))
                    .isInstanceOf(ServiceException.class);
        }
    }
}
