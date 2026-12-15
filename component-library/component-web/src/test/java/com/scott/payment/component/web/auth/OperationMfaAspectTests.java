package com.scott.payment.component.web.auth;

import com.scott.payment.component.core.auth.InternalAuthAccount;
import com.scott.payment.component.core.auth.InternalAuthContextHolder;
import com.scott.payment.component.core.auth.OperationMaterial;
import com.scott.payment.component.core.auth.OperationMfaVerifier;
import com.scott.payment.component.web.auth.annotation.OperationMfa;
import com.scott.payment.component.web.operation.annotation.OperationLog;
import com.scott.payment.component.web.operation.aspect.OperationLogAspect;
import com.scott.payment.component.web.operation.dto.OperationLogRecord;
import com.scott.payment.component.web.operation.service.OperationLogPublisher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 经过真实 MVC 参数绑定和两层代理，挑战和失败均不触达控制器，审计不采集正文。 */
class OperationMfaAspectTests {

    @AfterEach
    void clear() {
        InternalAuthContextHolder.clear();
    }

    @Test
    void challengeBindsRequestAndSessionBeforeAnySideEffect() throws Exception {
        InternalAuthAccount actor = new InternalAuthAccount();
        actor.setAppCode("ADMIN");
        actor.setAppId(1L);
        actor.setAccountId(2L);
        InternalAuthContextHolder.set(actor);
        var records = new ArrayList<OperationLogRecord>();
        var beans = new StaticListableBeanFactory();
        beans.addBean("log", (OperationLogPublisher) records::add);
        beans.addBean("verifier", new BindingVerifier());
        Endpoint target = new Endpoint();
        AspectJProxyFactory factory = new AspectJProxyFactory(target);
        factory.addAspect(new OperationMfaAspect(beans.getBeanProvider(OperationMfaVerifier.class)));
        factory.addAspect(new OperationLogAspect(beans.getBeanProvider(OperationLogPublisher.class)));
        Endpoint proxy = factory.getProxy();
        var mvc = MockMvcBuilders.standaloneSetup(proxy).build();
        String path = "/test/200045";
        String challenge = mvc.perform(post(path).header("Authorization", "Bearer session-a")
                        .contentType(MediaType.APPLICATION_JSON).content("\"JWT_KEY\""))
                .andExpect(status().is(428)).andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse().getContentAsString();
        assertThat(challenge).contains("OPERATION_MFA", "REQUIRED").doesNotContain("session-a", "JWT_KEY");
        for (String mismatch : List.of("path", "session", "body")) {
            mvc.perform(post("path".equals(mismatch) ? "/test/200046" : path)
                            .header("Authorization", "session".equals(mismatch) ? "Bearer session-b" : "Bearer session-a")
                            .header("X-Operation-Ticket", "ticket").header("X-Operation-Code", "123456")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("body".equals(mismatch) ? "\"SDK_KIT\"" : "\"JWT_KEY\""))
                    .andExpect(status().is(428));
        }
        assertThat(target.calls).isZero();
        assertThat(records).isEmpty();
        mvc.perform(post(path).header("Authorization", "Bearer session-a")
                        .header("X-Operation-Ticket", "ticket").header("X-Operation-Code", "123456")
                        .contentType(MediaType.APPLICATION_JSON).content("\"JWT_KEY\""))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"));
        assertThat(target.calls).isOne();
        assertThat(records).singleElement().satisfies(log -> {
            assertThat(log.getMerchantId()).isEqualTo("200045");
            assertThat(log.getOperationName()).contains("JWT_KEY");
            assertThat(log.getRequestParam()).isNull();
            assertThat(log.getResponseResult()).isNull();
        });
    }

    private static final class BindingVerifier implements OperationMfaVerifier {
        private String issued;

        @Override
        public String issue(InternalAuthAccount actor, String action, String binding) {
            issued = binding;
            return "ticket";
        }

        @Override
        public Result consume(InternalAuthAccount actor, String action, String binding, String ticket, String code) {
            return binding.equals(issued) ? Result.VERIFIED : Result.EXPIRED;
        }
    }

    enum Material implements OperationMaterial {
        JWT_KEY, SDK_KIT;

        @Override
        public Material auditMaterialType() {
            return this;
        }
    }

    @RestController
    static class Endpoint {
        private int calls;

        @PostMapping("/test/{merchantId}")
        @OperationMfa("KEY_VIEW")
        @OperationLog(moduleName = "商户材料", operation = "查看", recordRequest = false, recordResponse = false)
        public String handle(@RequestBody Material type) {
            calls++;
            return "sensitive";
        }
    }
}
