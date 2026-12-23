package com.scott.payment.openapi.security;

import com.baomidou.dynamic.datasource.annotation.DS;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.scott.payment.component.core.cache.PaymentCacheNames;
import com.scott.payment.component.db.auth.entity.MerchantIpWhitelistDO;
import com.scott.payment.component.db.auth.mapper.MerchantIpWhitelistMapper;
import com.scott.payment.component.db.constant.DataSourceName;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 开启 Spring Cache 并模拟升级前的常驻键，验证白名单准入不再依赖或污染该键。
 */
class MerchantOpenApiAccessPolicyCacheServiceTests {

    @Test
    void lateReadMustNotRestoreRevokedIpAfterEviction() throws Exception {
        MerchantIpWhitelistMapper mapper = mock(MerchantIpWhitelistMapper.class);
        var rows = new AtomicReference<>(List.of(whitelist("203.0.113.10")));
        var snapshotRead = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        when(mapper.selectList(any())).thenAnswer(invocation -> {
            var snapshot = rows.get();
            snapshotRead.countDown();
            assertThat(resume.await(5, TimeUnit.SECONDS)).isTrue();
            return snapshot;
        });

        var manager = new ConcurrentMapCacheManager(PaymentCacheNames.MERCHANT_OPENAPI_ACCESS);
        try (var context = context(mapper, manager);
             var otherNode = context(mapper, manager)) {
            var service = context.getBean(MerchantOpenApiAccessPolicyCacheService.class);
            var cache = policyCache(manager);
            var earlier = new FutureTask<>(() -> service.findPolicy("200045"));
            new Thread(earlier, "whitelist-read").start();
            try {
                assertThat(snapshotRead.await(5, TimeUnit.SECONDS)).isTrue();
                // 模拟停用提交和失效投递都发生在旧查询取得快照之后、返回之前。
                rows.set(List.of());
                cache.evict("200045");
            } finally {
                resume.countDown();
            }
            assertThat(earlier.get(5, TimeUnit.SECONDS).getAllowedIps()).containsExactly("203.0.113.10");
            assertThat(otherNode.getBean(MerchantOpenApiAccessPolicyCacheService.class)
                    .findPolicy("200045").getAllowedIps()).isEmpty();
            assertThat(service.findPolicy("200045").getAllowedIps()).isEmpty();
            assertThat(cache.get("200045")).isNull();
        }
    }

    @Test
    void staleKeyCannotAuthorizeAfterDisableOrBlockReactivation() {
        var mapper = mock(MerchantIpWhitelistMapper.class);
        var manager = new ConcurrentMapCacheManager(PaymentCacheNames.MERCHANT_OPENAPI_ACCESS);
        var cache = policyCache(manager);
        var stale = new MerchantOpenApiAccessPolicy();
        stale.getAllowedIps().add("203.0.113.10");
        cache.put("200045", stale);
        when(mapper.selectList(any())).thenReturn(List.of())
                .thenReturn(List.of(whitelist(" 203.0.113.11 ")))
                .thenReturn(List.of(whitelist("203.0.113.10")));

        try (var context = context(mapper, manager)) {
            var access = context.getBean(MerchantIpWhitelistAccessService.class);
            var request = new MockHttpServletRequest();
            request.setRemoteAddr("203.0.113.10");
            assertThatThrownBy(() -> access.checkAccess("200045", request))
                    .isInstanceOfSatisfying(MerchantIpWhitelistAccessDeniedException.class,
                            ex -> assertThat(ex.getReason()).isEqualTo(MerchantIpWhitelistDenyReason.WHITELIST_EMPTY));
            // 重复投递失效事件后，即使 Redis 恢复出旧值，也只信任主库当前的白名单。
            cache.evict("200045");
            cache.evict("200045");
            cache.put("200045", stale);
            assertThatThrownBy(() -> access.checkAccess("200045", request))
                    .isInstanceOfSatisfying(MerchantIpWhitelistAccessDeniedException.class,
                            ex -> assertThat(ex.getReason()).isEqualTo(MerchantIpWhitelistDenyReason.IP_NOT_ALLOWED));
            assertThat(access.checkAccess(" 200045 ", request)).isEqualTo("203.0.113.10");
            verify(mapper, times(3)).selectList(any());
        }
    }

    @Test
    void masterFailureMustNotFallBackToPreviouslyAllowedIp() {
        var mapper = mock(MerchantIpWhitelistMapper.class);
        var manager = new ConcurrentMapCacheManager(PaymentCacheNames.MERCHANT_OPENAPI_ACCESS);
        var stale = new MerchantOpenApiAccessPolicy();
        stale.getAllowedIps().add("203.0.113.10");
        policyCache(manager).put("200045", stale);
        when(mapper.selectList(any())).thenThrow(new IllegalStateException("database unavailable"));
        try (var context = context(mapper, manager)) {
            var service = context.getBean(MerchantOpenApiAccessPolicyCacheService.class);
            assertThatThrownBy(() -> service.findPolicy("200045"))
                    .isInstanceOf(IllegalStateException.class).hasMessage("database unavailable");
            verify(mapper).selectList(any());
        }
    }

    @Test
    void missingMerchantDeniesWithoutAnyLookupAndValidMerchantDoesNotNeedRedis() {
        var mapper = mock(MerchantIpWhitelistMapper.class);
        var reader = new MerchantOpenApiAccessPolicyCacheReader(mapper);
        var service = new MerchantOpenApiAccessPolicyCacheService(reader);
        assertThat(service.findPolicy(null).getAllowedIps()).isEmpty();
        assertThat(service.findPolicy("  ").getAllowedIps()).isEmpty();
        verifyNoInteractions(mapper);
        when(mapper.selectList(any())).thenReturn(List.of(whitelist(" 203.0.113.11 "), whitelist(" ")));
        assertThat(service.findPolicy("200045").getAllowedIps()).containsExactly("203.0.113.11");
    }

    @Test
    void policyReaderUsesMaster() throws NoSuchMethodException {
        DS dataSource = MerchantOpenApiAccessPolicyCacheReader.class
                .getMethod("findFresh", String.class).getAnnotation(DS.class);
        assertThat(dataSource).isNotNull();
        assertThat(dataSource.value()).isEqualTo(DataSourceName.MASTER);
    }

    private AnnotationConfigApplicationContext context(MerchantIpWhitelistMapper mapper, CacheManager manager) {
        var context = new AnnotationConfigApplicationContext();
        context.register(CachingConfiguration.class);
        context.registerBean(CacheManager.class, () -> manager);
        context.registerBean(MerchantIpWhitelistMapper.class, () -> mapper);
        context.registerBean(MerchantOpenApiAccessPolicyCacheReader.class);
        context.registerBean(MerchantOpenApiAccessPolicyCacheService.class);
        context.registerBean(MerchantIpWhitelistAccessService.class);
        context.refresh();
        return context;
    }

    @BeforeAll
    static void initializeTableMetadata() {
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        assistant.setCurrentNamespace(MerchantOpenApiAccessPolicyCacheServiceTests.class.getName());
        TableInfoHelper.initTableInfo(assistant, MerchantIpWhitelistDO.class);
    }

    private MerchantIpWhitelistDO whitelist(String ip) {
        MerchantIpWhitelistDO whitelist = new MerchantIpWhitelistDO();
        whitelist.setMerchantId("200045");
        whitelist.setIpValue(ip);
        whitelist.setStatus(1);
        return whitelist;
    }

    private Cache policyCache(CacheManager manager) {
        Cache cache = manager.getCache(PaymentCacheNames.MERCHANT_OPENAPI_ACCESS);
        assertThat(cache).isNotNull();
        return cache;
    }

    @EnableCaching
    static class CachingConfiguration {
    }
}
