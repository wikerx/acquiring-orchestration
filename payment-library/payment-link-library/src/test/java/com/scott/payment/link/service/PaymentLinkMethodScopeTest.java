package com.scott.payment.link.service;

import com.scott.payment.capability.MerchantAdmissionPolicy.Grant;
import com.scott.payment.capability.MerchantAdmissionReader;
import com.scott.payment.capability.MerchantAdmissionReader.FeeCoverage;
import com.scott.payment.capability.MerchantAdmissionReader.ItemAuthority;
import com.scott.payment.capability.MerchantAdmissionReader.MerchantAuthority;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.db.auth.model.MerchantRuntimeProfile;
import com.scott.payment.component.db.auth.service.MerchantRuntimeProfileCacheService;
import com.scott.payment.component.db.iso.service.IsoDictionaryService;
import com.scott.payment.component.db.route.model.MerchantRouteProfile;
import com.scott.payment.component.db.route.model.MerchantRouteProfile.RouteOption;
import com.scott.payment.link.config.PaymentLinkSettings;
import com.scott.payment.link.model.PaymentLinkManagementModels.Actor;
import com.scott.payment.link.model.PaymentLinkManagementModels.AllowedMethod;
import com.scott.payment.link.model.PaymentLinkManagementModels.AmountCheck;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 复核冻结范围与当前授权、候选渠道、金额预检之间的交集。 */
class PaymentLinkMethodScopeTest {

    private static final String MERCHANT = "fixture-link-merchant";
    private static final String VISA = "CARD_BRAND:VISA";
    private static final String MASTERCARD = "CARD_BRAND:MASTERCARD";
    private static final String APPLE_PAY = "METHOD:APPLE_PAY";
    private final MerchantAdmissionReader authority = mock(MerchantAdmissionReader.class);
    private final PaymentLinkDatabaseCapabilities routes = mock(PaymentLinkDatabaseCapabilities.class);
    private final PaymentLinkMethodScope methodScope = new PaymentLinkMethodScope(routes, authority);

    @Test
    void aSharedMidAndFeeDoNotWidenApprovedCardBrands() {
        configure(Set.of(VISA), List.of(new FeeCoverage("PAYMENT", "BANK_CARD", "ALL")),
                option(1, "BANK_CARD", "USD", 10));

        assertThat(methodScope.enabledKeys(methodScope.snapshot(MERCHANT), "USD")).containsExactly(VISA);
        assertThat(methodScope.resolve(MERCHANT, "USD", List.of(VISA, MASTERCARD), false))
                .singleElement().satisfies(method -> assertThat(method.getBrands()).containsExactly("VISA"));
        assertUnavailable(MASTERCARD);
    }

    @Test
    void missingFeeAndAnEqualPriorityRouteConflictBothExcludeTheApprovedMethod() {
        var first = option(1, "BANK_CARD", "USD", 10);
        configure(Set.of(VISA), List.of(), first);
        assertUnavailable(VISA);
        assertThat(methodScope.resolve(MERCHANT, "USD", List.of(VISA), false)).isEmpty();

        configure(Set.of(VISA), cardFee(), first, option(2, "BANK_CARD", "USD", 10));
        assertUnavailable(VISA);
        assertThat(methodScope.resolve(MERCHANT, "USD", List.of(VISA), false)).isEmpty();
    }

    @Test
    void legacyMerchantCanSelectConfiguredNonCardMethodWithoutWalletAdapter() {
        String paypal = "METHOD:PAYPAL";
        configure(Set.of(), List.of(new FeeCoverage("PAYMENT", "PAYPAL", "ALL")),
                option(1, "PAYPAL", "USD", 10));
        var approved = new ItemAuthority(new Grant("ACTIVE", "APPLICATION", 1L,
                LocalDateTime.now().minusDays(1), null), false);
        when(authority.read(MERCHANT)).thenReturn(new MerchantAuthority(null, Map.of(paypal, approved)));
        when(authority.enabledDirectory()).thenReturn(Set.of(paypal));

        var facts = methodScope.snapshot(MERCHANT);
        assertThat(methodScope.enabledKeys(facts, "USD")).containsExactly(paypal);
        assertThat(methodScope.enabledKeys(facts, "JPY")).isEmpty();
        assertThat(methodScope.resolve(MERCHANT, "USD", List.of(paypal), true))
                .extracting(AllowedMethod::getPaymentMethod).containsExactly("PAYPAL");
        assertThat(PaymentLinkMethodScope.readScope(PaymentLinkMethodScope.serialize(List.of(paypal), true))
                .includesImplementedMethod()).isFalse();
    }

    @Test
    void separatesCurrenciesAndUsesTheUniqueHighestPriorityCandidate() {
        var eur = option(2, "BANK_CARD", "EUR", 10);
        var usd = option(1, "BANK_CARD", "USD", 10);
        configure(Set.of(VISA), cardFee(), usd, eur);

        assertThat(methodScope.enabledKeys(methodScope.snapshot(MERCHANT), "USD")).containsExactly(VISA);
        assertThat(methodScope.enabledKeys(methodScope.snapshot(MERCHANT), "EUR")).containsExactly(VISA);
        assertThat(methodScope.enabledKeys(methodScope.snapshot(MERCHANT), "JPY")).isEmpty();

        var preferred = option(3, "BANK_CARD", "USD", 1);
        preferred.setCapabilitySupport3ds(1);
        configure(Set.of(VISA), cardFee(), usd, preferred);
        assertThat(methodScope.resolve(MERCHANT, "USD", List.of(VISA), true))
                .singleElement().satisfies(method -> {
                    assertThat(method.getThreeDsMode()).isEqualTo("AUTO");
                    assertThat(method.getChannelCode()).isNull();
                });
    }

    @Test
    void walletCanBeFrozenIndependentlyAndReopensOnlyWhileItsConfigurationIsEffective() {
        var wallet = option(4, "APPLE_PAY", "USD", 10);
        var fees = List.of(new FeeCoverage("PAYMENT", "APPLE_PAY", "ALL"));
        configure(Set.of(APPLE_PAY), fees, wallet, option(1, "BANK_CARD", "USD", 10));

        var frozen = PaymentLinkMethodScope.serialize(List.of(APPLE_PAY));
        var keys = PaymentLinkMethodScope.deserialize(frozen);
        assertThat(methodScope.resolve(MERCHANT, "USD", keys, true))
                .extracting(AllowedMethod::getPaymentMethod).containsExactly("APPLE_PAY");
        assertThat(methodScope.enabledKeys(methodScope.snapshot(MERCHANT), "USD"))
                .containsExactly(APPLE_PAY);

        wallet.setBindingExpireTime(LocalDateTime.now().minusSeconds(1));
        assertThat(methodScope.resolve(MERCHANT, "USD", keys, false)).isEmpty();
        assertUnavailable(APPLE_PAY);
    }

    @Test
    void legacyLinkRetainsEligibleCardsAndApprovedNonCardsInConfiguredCurrencies() {
        var now = LocalDateTime.now().minusDays(1);
        var approved = new ItemAuthority(new Grant("ACTIVE", "APPLICATION", 1L, now, null), false);
        var terminated = new ItemAuthority(new Grant("TERMINATED", "APPLICATION", 1L, now, null), false);
        String googlePay = "METHOD:GOOGLE_PAY";
        var wallet = option(4, "APPLE_PAY", "USD", 10);
        var googleWallet = option(5, "GOOGLE_PAY", "USD", 10);
        var payoutOnly = option(6, "GOOGLE_PAY", "USD", 10);
        payoutOnly.setTransactionTypeScope("PAYOUT,CANCEL");
        configure(Set.of(), List.of(new FeeCoverage("PAYMENT", "BANK_CARD", "ALL"),
                new FeeCoverage("PAYMENT", "APPLE_PAY", "ALL"), new FeeCoverage("PAYMENT", "GOOGLE_PAY", "ALL")),
                wallet, googleWallet, payoutOnly, option(1, "BANK_CARD", "USD", 10));
        when(authority.read(MERCHANT)).thenReturn(new MerchantAuthority(null, Map.of(
                APPLE_PAY, approved, googlePay, approved, MASTERCARD, terminated)));
        when(authority.enabledDirectory()).thenReturn(Set.of(VISA, MASTERCARD, APPLE_PAY, googlePay));

        assertThat(methodScope.enabledKeys(methodScope.snapshot(MERCHANT), "USD"))
                .containsExactly(VISA, APPLE_PAY, googlePay);
        assertThat(methodScope.enabledKeys(methodScope.snapshot(MERCHANT), "JPY")).isEmpty();
        assertThat(methodScope.resolve(MERCHANT, "USD", List.of(APPLE_PAY, MASTERCARD), false))
                .extracting(AllowedMethod::getPaymentMethod).containsExactly("APPLE_PAY");
        assertUnavailable(MASTERCARD);
    }

    @Test
    void onlyNewDevelopmentScopeCanExecuteItsFrozenWallet() {
        var oldScope = PaymentLinkMethodScope.readScope("{\"version\":1,\"itemKeys\":[\"METHOD:APPLE_PAY\"]}");
        var developmentScope = PaymentLinkMethodScope
                .readScope(PaymentLinkMethodScope.serialize(List.of(APPLE_PAY), true));
        assertThat(oldScope.itemKeys()).isEqualTo(developmentScope.itemKeys());
        assertThat(oldScope.includesImplementedMethod()).isFalse();
        assertThat(developmentScope.includesImplementedMethod()).isTrue();
    }

    @Test
    void amountCheckExcludesOnlyWhenEveryEligibleChannelRejects() {
        var first = option(1, "BANK_CARD", "USD", 1);
        var fallback = option(2, "BANK_CARD", "USD", 2);
        first.setChannelId(1L);
        fallback.setChannelId(2L);
        configure(Set.of(VISA), cardFee(), first, fallback);
        var limits = mock(ChannelSingleAmountLimits.class);
        var rules = mock(ChannelSingleAmountLimits.Rules.class);
        when(limits.load(List.of(1L, 2L), "USD")).thenReturn(rules);
        var amount = new BigDecimal("25.00");
        when(rules.rejects(1L, "BANK_CARD", "VISA", amount)).thenReturn(true);
        var input = new AmountCheck("USD", amount.toPlainString(), List.of(VISA, VISA, MASTERCARD));

        assertThat(checkAmount("prod", input, limits)).isEmpty();
        when(rules.rejects(2L, "BANK_CARD", "VISA", amount)).thenReturn(true);
        assertThat(checkAmount("prod", input, limits)).containsExactly(VISA);
        fallback.setDefaultTransactionCurrency("EUR");
        assertThat(checkAmount("prod", input, limits)).isEmpty();
    }

    @Test
    void walletCeilingRequiresTheDevelopmentProfileAndItsSpecificChannel() {
        var wallet = option(4, "APPLE_PAY", "USD", 1);
        wallet.setChannelId(4L);
        wallet.setChannelCode("SCOTT_CHANNEL_A");
        configure(Set.of(APPLE_PAY), List.of(new FeeCoverage("PAYMENT", "APPLE_PAY", "ALL")), wallet);
        var limits = mock(ChannelSingleAmountLimits.class);
        when(limits.load(List.of(4L), "USD")).thenReturn(mock(ChannelSingleAmountLimits.Rules.class));
        var boundary = new AmountCheck("USD", "10000.00", List.of(APPLE_PAY));
        var above = new AmountCheck("USD", "10000.01", List.of(APPLE_PAY));

        assertThat(checkAmount("dev", boundary, limits)).isEmpty();
        assertThat(checkAmount("dev", above, limits)).containsExactly(APPLE_PAY);
        assertThat(checkAmount("prod", above, limits)).isEmpty();
        wallet.setChannelCode("SYNTHETIC");
        assertThat(checkAmount("dev", above, limits)).isEmpty();
    }

    private List<String> checkAmount(String profile, AmountCheck input, ChannelSingleAmountLimits limits) {
        var settings = new PaymentLinkSettings();
        settings.setEnabled(true);
        settings.setStorageReady(true);
        var merchants = mock(MerchantRuntimeProfileCacheService.class);
        var merchant = new MerchantRuntimeProfile();
        merchant.setMerchantStatus(1);
        merchant.setActivationStatus("ACTIVE");
        when(merchants.findRuntimeProfile(MERCHANT)).thenReturn(merchant);
        var currencies = mock(IsoDictionaryService.class);
        when(currencies.isCurrencyFractionValid(new BigDecimal(input.amount()), input.currency())).thenReturn(true);
        var environment = new MockEnvironment();
        environment.setActiveProfiles(profile);
        var policy = new PaymentLinkManagementPolicy(settings, merchants, currencies, routes, mock(Validator.class),
                environment, methodScope);
        var actor = new Actor();
        actor.setActorId("operator");
        actor.setAppCode("MERCHANT");
        actor.setMerchantIds(Set.of(MERCHANT));
        return policy.amountUnavailableMethods(actor, MERCHANT, input, limits);
    }

    private void configure(Set<String> approved, List<FeeCoverage> fees, RouteOption... candidates) {
        LocalDateTime effectiveAt = LocalDateTime.now().minusDays(1);
        var grants = approved.stream().collect(Collectors.toMap(key -> key,
                key -> new ItemAuthority(new Grant("ACTIVE", "APPLICATION", 1L, effectiveAt, null), false)));
        when(authority.read(MERCHANT)).thenReturn(new MerchantAuthority("ENFORCED", Map.copyOf(grants)));
        when(authority.transactionFeeCoverage(MERCHANT)).thenReturn(fees);
        when(authority.enabledDirectory()).thenReturn(Set.of(VISA, MASTERCARD, APPLE_PAY));
        var profile = new MerchantRouteProfile();
        profile.setRouteOptions(List.of(candidates));
        when(routes.profile(MERCHANT)).thenReturn(profile);
    }

    private void assertUnavailable(String key) {
        assertThatThrownBy(() -> methodScope.resolve(MERCHANT, "USD", List.of(key), true))
                .isInstanceOfSatisfying(ServiceException.class,
                        error -> assertThat(error.getCode())
                                .isEqualTo(ApiResultEnum.MERCHANT_PAYMENT_CONFIG_UNAVAILABLE.getCode()));
    }

    private static List<FeeCoverage> cardFee() {
        return List.of(new FeeCoverage("PAYMENT", "BANK_CARD", "VISA"));
    }

    private static RouteOption option(long midId, String paymentMethod, String currency, int priority) {
        var candidate = new RouteOption();
        candidate.setMidConfigId(midId);
        candidate.setCapabilityId(midId);
        candidate.setCapabilitySortOrder(priority);
        candidate.setBindingStatus(1);
        candidate.setMidStatus(1);
        candidate.setChannelStatus(1);
        candidate.setSupportAcquiring(1);
        candidate.setCapabilityStatus(1);
        candidate.setBusinessType("ACQUIRING");
        candidate.setChannelCode("SYNTHETIC");
        candidate.setPaymentMethodScope(paymentMethod);
        candidate.setTransactionTypeScope("PAYMENT");
        candidate.setCurrencyScope(currency);
        candidate.setSupportedCurrencies(List.of(currency));
        candidate.setCapabilityPaymentMethod(paymentMethod);
        candidate.setCapabilityTransactionType("PAYMENT");
        candidate.setCardBrandScope("VISA,MASTERCARD");
        candidate.setCapabilitySupportedCardBrands(List.of("VISA", "MASTERCARD"));
        return candidate;
    }
}
