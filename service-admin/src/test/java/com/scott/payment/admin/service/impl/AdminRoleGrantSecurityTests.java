package com.scott.payment.admin.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.scott.payment.admin.dto.SysRoleGrantTreeSaveRequest;
import com.scott.payment.admin.dto.SysRoleMenuGrantRequest;
import com.scott.payment.admin.dto.SysRolePermissionGrantRequest;
import com.scott.payment.component.core.auth.InternalAuthAccount;
import com.scott.payment.component.core.auth.InternalAuthContextHolder;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.db.auth.entity.SysAppDO;
import com.scott.payment.component.db.auth.entity.SysMenuDO;
import com.scott.payment.component.db.auth.entity.SysPermissionDO;
import com.scott.payment.component.db.auth.entity.SysRoleDO;
import com.scott.payment.component.db.auth.entity.SysRoleMenuDO;
import com.scott.payment.component.db.auth.entity.SysRolePermissionDO;
import com.scott.payment.component.db.auth.mapper.SysAccountRoleMapper;
import com.scott.payment.component.db.auth.mapper.SysAppMapper;
import com.scott.payment.component.db.auth.mapper.SysMenuMapper;
import com.scott.payment.component.db.auth.mapper.SysPermissionMapper;
import com.scott.payment.component.db.auth.mapper.SysRoleMapper;
import com.scott.payment.component.db.auth.mapper.SysRoleMenuMapper;
import com.scott.payment.component.db.auth.mapper.SysRolePermissionMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AdminRoleGrantSecurityTests {

    private static final long APP_ID = 1;
    private static final long ROLE_ID = 12;
    private static final long MENU_ID = 21;
    private static final long PERMISSION_ID = 31;
    private static final String VIEW_PERMISSION = "test:records:view";
    private static final String CHANGE_PERMISSION = "test:records:change";
    private static final String SUPER_ROLE = "SUPER_ADMIN";
    private static final String RESERVED_PERMISSION = "*:*:*";

    private final SysAppMapper apps = mock(SysAppMapper.class);
    private final SysRoleMapper roles = mock(SysRoleMapper.class);
    private final SysRoleMenuMapper roleMenus = mock(SysRoleMenuMapper.class);
    private final SysRolePermissionMapper rolePermissions = mock(SysRolePermissionMapper.class);
    private final SysMenuMapper menus = mock(SysMenuMapper.class);
    private final SysPermissionMapper permissions = mock(SysPermissionMapper.class);
    private final AdminRoleServiceImpl service = new AdminRoleServiceImpl(
            apps, roles, roleMenus, rolePermissions, mock(SysAccountRoleMapper.class), menus, permissions);
    private final SysRoleDO role = new SysRoleDO();

    @BeforeEach
    void setupRoleAndOperator() {
        SysAppDO app = new SysAppDO();
        app.setId(APP_ID);
        app.setAppCode("ADMIN");
        when(apps.selectOne(any())).thenReturn(app);
        role.setAppId(APP_ID);
        role.setId(ROLE_ID);
        role.setRoleCode("ADMIN_OPERATOR");
        role.setRoleType("SYSTEM");
        when(roles.selectOne(any())).thenReturn(role);
        setOperator(List.of("ADMIN_OPERATOR"), List.of(VIEW_PERMISSION, CHANGE_PERMISSION));
    }

    @AfterEach
    void clearOperator() {
        InternalAuthContextHolder.clear();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void reservedPermissionCannotBeAddedToAnOrdinaryRole(boolean tree) {
        when(permissions.selectList(any())).thenReturn(List.of(permission(PERMISSION_ID, null, RESERVED_PERMISSION)));

        assertDenied(() -> grantResources(tree, List.of(PERMISSION_ID)), ApiResultEnum.FORBIDDEN);
        verifyNoGrantWrites();
    }

    @Test
    void evenTheCanonicalSuperAdminCannotDelegateTheReservedPermissionToAnotherRole() {
        setOperator(List.of(SUPER_ROLE), List.of(RESERVED_PERMISSION));
        when(permissions.selectList(any())).thenReturn(List.of(permission(PERMISSION_ID, null, RESERVED_PERMISSION)));

        assertDenied(() -> grantResources(false, List.of(PERMISSION_ID)), ApiResultEnum.FORBIDDEN);
        verifyNoGrantWrites();
    }

    @Test
    void grantMustRejectAnUnheldPermissionAndKeepExistingGrants() {
        when(permissions.selectList(any())).thenReturn(List.of(permission(PERMISSION_ID, MENU_ID, "test:unheld:edit")));

        assertDenied(() -> grantResources(false, List.of(PERMISSION_ID)), ApiResultEnum.FORBIDDEN);
        verifyNoGrantWrites();
    }

    @Test
    void wildcardWithoutTheCanonicalRoleCannotChangeTheSuperAdminRole() {
        role.setRoleCode(SUPER_ROLE);
        setOperator(List.of("ADMIN_OPERATOR"), List.of(RESERVED_PERMISSION));

        assertDenied(() -> grantResources(false, List.of()), ApiResultEnum.FORBIDDEN);
        assertDenied(() -> grantResources(true, List.of()), ApiResultEnum.FORBIDDEN);
        assertDenied(() -> grantMenus(List.of()), ApiResultEnum.FORBIDDEN);
        verifyNoGrantWrites();
    }

    @Test
    void existingHigherGrantProtectsTheTargetEvenWhenTheReplacementIsEmpty() {
        when(rolePermissions.selectList(any())).thenReturn(List.of(relation(PERMISSION_ID)));
        when(permissions.selectList(any())).thenReturn(List.of(permission(PERMISSION_ID, MENU_ID, "test:unheld:edit")));

        assertDenied(() -> grantResources(false, List.of()), ApiResultEnum.FORBIDDEN);
        assertDenied(() -> grantResources(true, List.of()), ApiResultEnum.FORBIDDEN);
        assertDenied(() -> grantMenus(List.of()), ApiResultEnum.FORBIDDEN);
        verifyNoGrantWrites();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void canonicalSuperAdminGrantSurvivesOmissionAndEcho(boolean echoReservedId) {
        role.setRoleCode(SUPER_ROLE);
        setOperator(List.of(SUPER_ROLE), List.of(RESERVED_PERMISSION));
        SysRolePermissionDO existing = relation(PERMISSION_ID);
        when(rolePermissions.selectList(any())).thenReturn(List.of(existing));
        when(permissions.selectList(any())).thenReturn(List.of(permission(PERMISSION_ID, null, RESERVED_PERMISSION)));

        grantResources(true, echoReservedId ? List.of(PERMISSION_ID) : List.of());

        assertThat(existing.getDeleted()).isZero();
        verifyNoGrantWrites();
    }

    @Test
    void ordinaryGrantCanSaveHeldPermissionsAndAddTheirMenus() {
        when(menus.selectList(any())).thenReturn(List.of(menu(VIEW_PERMISSION)));
        when(permissions.selectList(any())).thenReturn(List.of(permission(PERMISSION_ID, MENU_ID, CHANGE_PERMISSION)));
        ArgumentCaptor<SysRoleMenuDO> menuGrant = ArgumentCaptor.forClass(SysRoleMenuDO.class);
        ArgumentCaptor<SysRolePermissionDO> permissionGrant = ArgumentCaptor.forClass(SysRolePermissionDO.class);

        grantResources(true, List.of(PERMISSION_ID));

        verify(roleMenus).insert(menuGrant.capture());
        verify(rolePermissions).insert(permissionGrant.capture());
        assertThat(menuGrant.getValue().getMenuId()).isEqualTo(MENU_ID);
        assertThat(permissionGrant.getValue().getPermissionId()).isEqualTo(PERMISSION_ID);
        assertThat(permissionGrant.getValue().getRoleId()).isEqualTo(ROLE_ID);
    }

    @Test
    void ordinaryGrantCanClearAnAuthorizedPermissionSet() {
        SysRolePermissionDO existing = relation(PERMISSION_ID);
        when(rolePermissions.selectList(any())).thenReturn(List.of(existing));
        when(permissions.selectList(any())).thenReturn(List.of(permission(PERMISSION_ID, MENU_ID, CHANGE_PERMISSION)));

        grantResources(false, List.of());

        verify(rolePermissions).updateById(existing);
        assertThat(existing.getDeleted()).isEqualTo(existing.getId());
        verify(rolePermissions, never()).insert(any(SysRolePermissionDO.class));
    }

    @Test
    void menuOnlyGrantCanSaveAnOwnedMenuAndLocksTheTargetRole() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), SysRoleDO.class);
        when(menus.selectList(any())).thenReturn(List.of(menu(VIEW_PERMISSION)));
        ArgumentCaptor<LambdaQueryWrapper<SysRoleDO>> roleQuery = ArgumentCaptor.captor();
        ArgumentCaptor<SysRoleMenuDO> menuGrant = ArgumentCaptor.forClass(SysRoleMenuDO.class);

        grantMenus(List.of(MENU_ID));

        verify(roles).selectOne(roleQuery.capture());
        assertThat(roleQuery.getValue().getSqlSegment()).endsWith("LIMIT 1 FOR UPDATE");
        verify(roleMenus).insert(menuGrant.capture());
        assertThat(menuGrant.getValue().getMenuId()).isEqualTo(MENU_ID);
        verify(rolePermissions, never()).updateById(any(SysRolePermissionDO.class));
    }

    @Test
    void menuOnlyAndCombinedGrantMustRejectReservedMenuPermissions() {
        when(menus.selectList(any())).thenReturn(List.of(menu(RESERVED_PERMISSION)));

        assertDenied(() -> grantMenus(List.of(MENU_ID)), ApiResultEnum.FORBIDDEN);
        SysRoleGrantTreeSaveRequest request = new SysRoleGrantTreeSaveRequest();
        request.setRoleId(ROLE_ID);
        request.setMenuIds(List.of(MENU_ID));
        assertDenied(() -> service.grantRoleTree(request), ApiResultEnum.FORBIDDEN);
        verifyNoGrantWrites();
    }

    private void grantResources(boolean tree, List<Long> permissionIds) {
        if (tree) {
            SysRoleGrantTreeSaveRequest request = new SysRoleGrantTreeSaveRequest();
            request.setRoleId(ROLE_ID);
            request.setPermissionIds(permissionIds);
            service.grantRoleTree(request);
        } else {
            SysRolePermissionGrantRequest request = new SysRolePermissionGrantRequest();
            request.setRoleId(ROLE_ID);
            request.setPermissionIds(permissionIds);
            service.grantPermissions(request);
        }
    }

    private void grantMenus(List<Long> menuIds) {
        SysRoleMenuGrantRequest request = new SysRoleMenuGrantRequest();
        request.setRoleId(ROLE_ID);
        request.setMenuIds(menuIds);
        service.grantMenus(request);
    }

    private void setOperator(List<String> roleCodes, List<String> permissionCodes) {
        InternalAuthAccount operator = new InternalAuthAccount();
        operator.setAppId(APP_ID);
        operator.setAppCode("ADMIN");
        operator.setAccountId(10L);
        operator.setRoles(roleCodes);
        operator.setPermissions(permissionCodes);
        InternalAuthContextHolder.set(operator);
    }

    private SysRolePermissionDO relation(long permissionId) {
        SysRolePermissionDO row = new SysRolePermissionDO();
        row.setId(41L);
        row.setPermissionId(permissionId);
        row.setDeleted(0L);
        return row;
    }

    private SysPermissionDO permission(long id, Long menuId, String code) {
        SysPermissionDO row = new SysPermissionDO();
        row.setId(id);
        row.setMenuId(menuId);
        row.setPermissionCode(code);
        return row;
    }

    private SysMenuDO menu(String code) {
        SysMenuDO row = new SysMenuDO();
        row.setId(MENU_ID);
        row.setPermissionCode(code);
        return row;
    }

    private void assertDenied(ThrowingCallable action, ApiResultEnum expected) {
        assertThatThrownBy(action).isInstanceOfSatisfying(ServiceException.class,
                exception -> assertThat(exception.getCode()).isEqualTo(expected.getCode()));
    }

    private void verifyNoGrantWrites() {
        verify(roleMenus, never()).insert(any(SysRoleMenuDO.class));
        verify(roleMenus, never()).updateById(any(SysRoleMenuDO.class));
        verify(rolePermissions, never()).insert(any(SysRolePermissionDO.class));
        verify(rolePermissions, never()).updateById(any(SysRolePermissionDO.class));
    }
}
