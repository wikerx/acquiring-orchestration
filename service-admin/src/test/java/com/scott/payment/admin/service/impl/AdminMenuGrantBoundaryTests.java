package com.scott.payment.admin.service.impl;

import com.scott.payment.admin.converter.MenuConverter;
import com.scott.payment.admin.dto.SysMenuCreateRequest;
import com.scott.payment.admin.dto.SysMenuStatusRequest;
import com.scott.payment.admin.dto.SysMenuUpdateRequest;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.db.auth.entity.SysAppDO;
import com.scott.payment.component.db.auth.entity.SysMenuDO;
import com.scott.payment.component.db.auth.mapper.SysAppMapper;
import com.scott.payment.component.db.auth.mapper.SysMenuMapper;
import com.scott.payment.component.db.auth.mapper.SysPermissionMapper;
import com.scott.payment.component.db.auth.mapper.SysRoleMenuMapper;
import com.scott.payment.component.db.auth.mapper.SysRolePermissionMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AdminMenuGrantBoundaryTests {

    private final SysAppMapper apps = mock(SysAppMapper.class);
    private final SysMenuMapper menus = mock(SysMenuMapper.class);
    private final AdminMenuServiceImpl service = new AdminMenuServiceImpl(apps, menus, mock(SysPermissionMapper.class),
            mock(SysRoleMenuMapper.class), mock(SysRolePermissionMapper.class), mock(MenuConverter.class));
    private final SysMenuDO existing = new SysMenuDO();

    @BeforeEach
    void setup() {
        SysAppDO app = new SysAppDO();
        app.setId(1L);
        when(apps.selectOne(any())).thenReturn(app);
        existing.setId(12L);
        when(menus.selectOne(any())).thenReturn(existing);
    }

    @Test
    void adminMenuCannotDefineTheReservedPermission() {
        SysMenuCreateRequest create = new SysMenuCreateRequest();
        create.setMenuCode("test_records");
        create.setMenuName("Records");
        create.setMenuType("MENU");
        create.setPermissionCode(" *:*:* ");
        SysMenuUpdateRequest update = updateRequest("*:*:*");

        assertThatThrownBy(() -> service.createMenu(create)).isInstanceOfSatisfying(ServiceException.class,
                exception -> assertThat(exception.getCode()).isEqualTo(ApiResultEnum.FORBIDDEN.getCode()));
        assertThatThrownBy(() -> service.updateMenu(update)).isInstanceOfSatisfying(ServiceException.class,
                exception -> assertThat(exception.getCode()).isEqualTo(ApiResultEnum.FORBIDDEN.getCode()));
        verify(menus, never()).insert(any(SysMenuDO.class));
        verify(menus, never()).updateById(any(SysMenuDO.class));
    }

    @Test
    void existingReservedMenuCanBeDisabledAndCorrectedWithoutAllowingReenable() {
        existing.setPermissionCode("*:*:*");
        SysMenuStatusRequest request = new SysMenuStatusRequest();
        request.setMenuId(existing.getId());
        request.setStatus(1);

        assertThatThrownBy(() -> service.updateStatus(request)).isInstanceOfSatisfying(ServiceException.class,
                exception -> assertThat(exception.getCode()).isEqualTo(ApiResultEnum.FORBIDDEN.getCode()));
        assertThatThrownBy(() -> service.updateMenu(updateRequest(" ")))
                .isInstanceOfSatisfying(ServiceException.class,
                        exception -> assertThat(exception.getCode()).isEqualTo(ApiResultEnum.FORBIDDEN.getCode()));
        verify(menus, never()).updateById(any(SysMenuDO.class));

        request.setStatus(0);
        service.updateStatus(request);
        verify(menus).updateById(existing);
        assertThat(existing.getStatus()).isZero();

        service.updateMenu(updateRequest(" test:records:view "));
        assertThat(existing.getPermissionCode()).isEqualTo("test:records:view");
    }

    private SysMenuUpdateRequest updateRequest(String permissionCode) {
        SysMenuUpdateRequest request = new SysMenuUpdateRequest();
        request.setMenuId(existing.getId());
        request.setMenuName("Records");
        request.setMenuType("MENU");
        request.setPermissionCode(permissionCode);
        return request;
    }
}
