package com.scott.payment.admin.api.auth;

import com.scott.payment.admin.application.auth.AdminAuthApplicationService;
import com.scott.payment.component.db.auth.dto.AuthMfaBindInfoResponse;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 管理后台 MFA 绑定接口只接收正文票据，返回的绑定信息不得被缓存。
 */
class AdminAuthControllerMfaContractTest {
    /**
     * 验证新请求可进入应用层，旧的 URL 票据请求在入口拒绝。
     */
    @Test
    void readsTicketOnlyFromPostBodyAndDisablesCaching() throws Exception {
        var application = mock(AdminAuthApplicationService.class);
        when(application.mfaBindInfo("synthetic-ticket")).thenReturn(new AuthMfaBindInfoResponse());
        var mvc = MockMvcBuilders.standaloneSetup(new AdminAuthController(application, null, null)).build();
        String route = "/admin/auth/mfa/bind-info";

        mvc.perform(post(route).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"synthetic-ticket\"}"))
                .andExpect(status().isOk()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));
        mvc.perform(get(route).param("loginTicket", "synthetic-ticket")).andExpect(status().isMethodNotAllowed());
        mvc.perform(post(route).param("loginTicket", "synthetic-ticket").contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest());

        verify(application).mfaBindInfo("synthetic-ticket");
        verifyNoMoreInteractions(application);
    }
}
