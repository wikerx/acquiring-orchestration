package com.scott.payment.merchant.api.auth;

import com.scott.payment.component.db.auth.dto.AuthMfaBindInfoResponse;
import com.scott.payment.component.web.auth.annotation.RequiresPermission;
import com.scott.payment.merchant.application.auth.MerchantAuthApplicationService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 锁定商户会话自查询与退出接口只要求有效登录态，不错误依赖任一业务菜单权限。
 */
class MerchantAuthControllerPermissionContractTests {

    /**
     * 会话恢复和退出必须对所有已认证商户账号开放。
     *
     * @throws NoSuchMethodException 控制器契约被意外改名时由测试直接失败
     */
    @Test
    void sessionSelfServiceEndpointsShouldNotRequireDashboardPermission() throws NoSuchMethodException {
        assertThat(MerchantAuthController.class.getMethod("me", HttpServletRequest.class)
                        .isAnnotationPresent(RequiresPermission.class))
                .isFalse();
        assertThat(MerchantAuthController.class.getMethod(
                        "logout", HttpServletRequest.class, HttpServletResponse.class)
                        .isAnnotationPresent(RequiresPermission.class))
                .isFalse();
    }

    /**
     * 商户端首次绑定只接收正文票据，绑定材料响应禁止缓存。
     */
    @Test
    void verifiesBindingTicketOnlyFromPostBody() throws Exception {
        var application = mock(MerchantAuthApplicationService.class);
        when(application.mfaBindInfo("synthetic-ticket")).thenReturn(new AuthMfaBindInfoResponse());
        var mvc = MockMvcBuilders.standaloneSetup(new MerchantAuthController(application, null, null)).build();
        String route = "/merchant/auth/mfa/bind-info";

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
