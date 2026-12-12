package com.scott.payment.admin.service.impl;

import com.baomidou.dynamic.datasource.annotation.DS;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.scott.payment.admin.dto.SysMenuDTO;
import com.scott.payment.admin.dto.SysRoleCreateRequest;
import com.scott.payment.admin.dto.SysRoleDTO;
import com.scott.payment.admin.dto.SysRoleGrantTreeAuthDTO;
import com.scott.payment.admin.dto.SysRoleGrantTreeSaveRequest;
import com.scott.payment.admin.dto.SysRoleMenuAuthDTO;
import com.scott.payment.admin.dto.SysRoleMenuGrantRequest;
import com.scott.payment.admin.dto.SysRolePermissionAuthDTO;
import com.scott.payment.admin.dto.SysPermissionDTO;
import com.scott.payment.admin.dto.SysRolePermissionGrantRequest;
import com.scott.payment.admin.dto.SysRoleQueryRequest;
import com.scott.payment.admin.dto.SysRoleStatusRequest;
import com.scott.payment.admin.dto.SysRoleUpdateRequest;
import com.scott.payment.admin.service.AdminRoleService;
import com.scott.payment.component.core.auth.InternalAuthAccount;
import com.scott.payment.component.core.auth.InternalAuthContextHolder;
import com.scott.payment.component.core.enums.ApiResultEnum;
import com.scott.payment.component.core.exception.ServiceException;
import com.scott.payment.component.core.model.PageResult;
import com.scott.payment.component.db.auth.constant.AuthConstants;
import com.scott.payment.component.db.auth.support.GeneratedAuthCode;
import com.scott.payment.component.db.auth.entity.SysAccountRoleDO;
import com.scott.payment.component.db.auth.entity.SysAppDO;
import com.scott.payment.component.db.auth.entity.SysMenuDO;
import com.scott.payment.component.db.auth.entity.SysRoleDO;
import com.scott.payment.component.db.auth.entity.SysPermissionDO;
import com.scott.payment.component.db.auth.entity.SysRoleMenuDO;
import com.scott.payment.component.db.auth.entity.SysRolePermissionDO;
import com.scott.payment.component.db.auth.mapper.SysAccountRoleMapper;
import com.scott.payment.component.db.auth.mapper.SysPermissionMapper;
import com.scott.payment.component.db.auth.mapper.SysAppMapper;
import com.scott.payment.component.db.auth.mapper.SysMenuMapper;
import com.scott.payment.component.db.auth.mapper.SysRoleMapper;
import com.scott.payment.component.db.auth.mapper.SysRoleMenuMapper;
import com.scott.payment.component.db.auth.mapper.SysRolePermissionMapper;
import com.scott.payment.component.db.constant.DataSourceName;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 管理后台角色领域服务实现
 *
 * <p>负责后台角色维护、状态切换、菜单授权和权限授权等核心领域规则，
 * 不承担控制器协议适配和页面交互逻辑。</p>
 */
@Service
public class AdminRoleServiceImpl implements AdminRoleService {

    private static final long NOT_DELETED = 0L;
    private static final String ROLE_TYPE_CUSTOM = "CUSTOM";
    private static final String ROLE_TYPE_SYSTEM = "SYSTEM";
    private static final String SUPER_ADMIN_ROLE = "SUPER_ADMIN";
    private static final String SUPER_PERMISSION = "*:*:*";
    private static final String DATA_SCOPE_ALL = "ALL";
    private static final String DATA_SCOPE_SELF = "SELF";
    private static final String DATA_SCOPE_CUSTOM = "CUSTOM";

    private final SysAppMapper sysAppMapper;
    private final SysRoleMapper sysRoleMapper;
    private final SysRoleMenuMapper sysRoleMenuMapper;
    private final SysRolePermissionMapper sysRolePermissionMapper;
    private final SysAccountRoleMapper sysAccountRoleMapper;
    private final SysMenuMapper sysMenuMapper;
    private final SysPermissionMapper sysPermissionMapper;

    /**
     * 创建后台角色服务实现。
     *
     * @param sysAppMapper             应用 Mapper
     * @param sysRoleMapper            角色 Mapper
     * @param sysRoleMenuMapper        角色菜单 Mapper
     * @param sysRolePermissionMapper  角色权限 Mapper
     * @param sysAccountRoleMapper     账号角色 Mapper
     * @param sysMenuMapper            菜单 Mapper
     * @param sysPermissionMapper      权限 Mapper
     */
    public AdminRoleServiceImpl(SysAppMapper sysAppMapper,
                                SysRoleMapper sysRoleMapper,
                                SysRoleMenuMapper sysRoleMenuMapper,
                                SysRolePermissionMapper sysRolePermissionMapper,
                                SysAccountRoleMapper sysAccountRoleMapper,
                                SysMenuMapper sysMenuMapper,
                                SysPermissionMapper sysPermissionMapper) {
        this.sysAppMapper = sysAppMapper;
        this.sysRoleMapper = sysRoleMapper;
        this.sysRoleMenuMapper = sysRoleMenuMapper;
        this.sysRolePermissionMapper = sysRolePermissionMapper;
        this.sysAccountRoleMapper = sysAccountRoleMapper;
        this.sysMenuMapper = sysMenuMapper;
        this.sysPermissionMapper = sysPermissionMapper;
    }

    /**
     * 分页查询后台角色，并聚合菜单与权限数量用于列表展示。
     *
     * @param request 查询条件
     * @return 角色分页结果
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public PageResult<SysRoleDTO> pageRoles(SysRoleQueryRequest request) {
        SysRoleQueryRequest query = request == null ? new SysRoleQueryRequest() : request;
        SysAppDO app = getAdminApp();
        Page<SysRoleDO> page = sysRoleMapper.selectPage(
                new Page<>(query.safePageNo(), query.safePageSize()),
                Wrappers.<SysRoleDO>lambdaQuery()
                        .eq(SysRoleDO::getAppId, app.getId())
                        .eq(SysRoleDO::getDeleted, NOT_DELETED)
                        .likeRight(StringUtils.hasText(query.getRoleCode()), SysRoleDO::getRoleCode, query.getRoleCode())
                        .like(StringUtils.hasText(query.getRoleName()), SysRoleDO::getRoleName, query.getRoleName())
                        .eq(query.getStatus() != null, SysRoleDO::getStatus, query.getStatus())
                        .orderByAsc(SysRoleDO::getSortNo)
                        .orderByAsc(SysRoleDO::getId)
        );
        Map<Long, Long> menuCountMap = countRoleMenus(page);
        Map<Long, Long> permissionCountMap = countRolePermissions(page);
        return PageResult.of(
                page.getTotal(),
                page.getCurrent(),
                page.getSize(),
                page.getRecords().stream()
                        .map(role -> toDTO(role, menuCountMap, permissionCountMap))
                        .toList()
        );
    }

    /**
     * 新增后台角色。
     *
     * @param request 新增请求
     * @return 角色详情
     */
    @Override
    @DS(DataSourceName.MASTER)
    @Transactional(rollbackFor = Exception.class)
    public SysRoleDTO createRole(SysRoleCreateRequest request) {
        SysAppDO app = getAdminApp();
        LocalDateTime now = LocalDateTime.now();
        SysRoleDO role = new SysRoleDO();
        role.setAppId(app.getId());
        role.setRoleName(normalize(request.getRoleName()));
        role.setRoleType(ROLE_TYPE_CUSTOM);
        role.setDataScope(resolveDataScope(request.getDataScope()));
        role.setDescription(normalize(request.getDescription()));
        role.setStatus(AuthConstants.ENABLED);
        role.setSortNo(request.getSortNo() == null ? 100 : request.getSortNo());
        role.setCreatedAt(now);
        role.setUpdatedAt(now);
        role.setDeleted(NOT_DELETED);
        GeneratedAuthCode.insert("ADMIN_ROLE_", code -> {
            role.setId(null);
            role.setRoleCode(code);
            sysRoleMapper.insert(role);
        });
        return toDTO(role, Collections.emptyMap(), Collections.emptyMap());
    }

    /**
     * 更新后台角色。
     *
     * @param request 更新请求
     * @return 角色详情
     */
    @Override
    @DS(DataSourceName.MASTER)
    @Transactional(rollbackFor = Exception.class)
    public SysRoleDTO updateRole(SysRoleUpdateRequest request) {
        SysAppDO app = getAdminApp();
        SysRoleDO role = getRole(app.getId(), request.getRoleId());
        LocalDateTime now = LocalDateTime.now();
        if (request.getRoleName() != null) {
            role.setRoleName(normalize(request.getRoleName()));
        }
        if (request.getDataScope() != null) {
            role.setDataScope(resolveDataScope(request.getDataScope()));
        }
        if (request.getDescription() != null) {
            role.setDescription(normalize(request.getDescription()));
        }
        if (request.getStatus() != null) {
            role.setStatus(validStatus(request.getStatus()));
        }
        if (request.getSortNo() != null) {
            role.setSortNo(request.getSortNo());
        }
        role.setUpdatedAt(now);
        sysRoleMapper.updateById(role);
        return toDTO(role, countRoleMenus(role.getId()), countRolePermissions(role.getId()));
    }

    /**
     * 更新后台角色状态。
     *
     * @param request 状态请求
     */
    @Override
    @DS(DataSourceName.MASTER)
    @Transactional(rollbackFor = Exception.class)
    public void updateStatus(SysRoleStatusRequest request) {
        SysAppDO app = getAdminApp();
        SysRoleDO role = getRole(app.getId(), request.getRoleId());
        role.setStatus(validStatus(request.getStatus()));
        role.setUpdatedAt(LocalDateTime.now());
        sysRoleMapper.updateById(role);
    }

    /**
     * 删除后台角色，并同步逻辑删除菜单授权与权限授权关系。
     *
     * @param roleId 角色主键
     */
    @Override
    @DS(DataSourceName.MASTER)
    @Transactional(rollbackFor = Exception.class)
    public void deleteRole(Long roleId) {
        SysAppDO app = getAdminApp();
        SysRoleDO role = getRole(app.getId(), roleId);
        if (ROLE_TYPE_SYSTEM.equals(role.getRoleType())) {
            throw new ServiceException(ApiResultEnum.BAD_REQUEST.getCode(), "system role can not be deleted");
        }
        Long accountCount = sysAccountRoleMapper.selectCount(
                Wrappers.<SysAccountRoleDO>lambdaQuery()
                        .eq(SysAccountRoleDO::getAppId, app.getId())
                        .eq(SysAccountRoleDO::getRoleId, role.getId())
                        .eq(SysAccountRoleDO::getDeleted, NOT_DELETED)
        );
        if (accountCount != null && accountCount > 0) {
            throw new ServiceException(ApiResultEnum.BAD_REQUEST.getCode(), "role is assigned to accounts");
        }
        LocalDateTime now = LocalDateTime.now();
        role.setStatus(AuthConstants.DISABLED);
        role.setDeleted(role.getId());
        role.setUpdatedAt(now);
        sysRoleMapper.updateById(role);
        softDeleteRoleMenus(app.getId(), role.getId());
        softDeleteRolePermissions(app.getId(), role.getId());
    }

    /**
     * 查询角色菜单授权树。
     *
     * @param roleId 角色主键
     * @return 菜单授权信息
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public SysRoleMenuAuthDTO roleMenus(Long roleId) {
        SysAppDO app = getAdminApp();
        SysRoleDO role = getRole(app.getId(), roleId);
        SysRoleMenuAuthDTO dto = new SysRoleMenuAuthDTO();
        dto.setRoleId(role.getId());
        dto.setRoleCode(role.getRoleCode());
        dto.setRoleName(role.getRoleName());
        dto.setMenus(buildMenuTree(loadGrantableMenus(app.getId())));
        dto.setCheckedMenuIds(sysRoleMenuMapper.selectList(
                Wrappers.<SysRoleMenuDO>lambdaQuery()
                        .eq(SysRoleMenuDO::getAppId, app.getId())
                        .eq(SysRoleMenuDO::getRoleId, role.getId())
                        .eq(SysRoleMenuDO::getDeleted, NOT_DELETED)
        ).stream().map(SysRoleMenuDO::getMenuId).toList());
        return dto;
    }

    /**
     * 保存角色菜单授权。
     *
     * @param request 菜单授权请求
     */
    @Override
    @DS(DataSourceName.MASTER)
    @Transactional(rollbackFor = Exception.class)
    public void grantMenus(SysRoleMenuGrantRequest request) {
        SysAppDO app = getAdminApp();
        SysRoleDO role = getRole(app.getId(), request.getRoleId(), true);
        RoleGrantAuthority authority = requireGrantAuthority(role);
        Set<Long> menuIds = normalizeIds(request.getMenuIds());
        validateMenuIds(app.getId(), menuIds, authority);
        softDeleteRoleMenus(app.getId(), role.getId());
        LocalDateTime now = LocalDateTime.now();
        menuIds.forEach(menuId -> {
            SysRoleMenuDO relation = new SysRoleMenuDO();
            relation.setAppId(app.getId());
            relation.setRoleId(role.getId());
            relation.setMenuId(menuId);
            relation.setCreatedAt(now);
            relation.setDeleted(NOT_DELETED);
            sysRoleMenuMapper.insert(relation);
        });
    }

    /**
     * 查询角色权限授权。
     *
     * @param roleId 角色主键
     * @return 权限授权信息
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public SysRolePermissionAuthDTO rolePermissions(Long roleId) {
        SysAppDO app = getAdminApp();
        SysRolePermissionAuthDTO dto = new SysRolePermissionAuthDTO();
        List<SysPermissionDO> allPermissions = loadGrantablePermissions(app.getId());
        List<SysPermissionDTO> permissionDTOs = allPermissions.stream()
                .map(this::toPermissionDTO)
                .toList();
        if (roleId == null || roleId <= 0) {
            dto.setRoleId(0L);
            dto.setPermissions(permissionDTOs);
            dto.setCheckedPermissionIds(List.of());
            return dto;
        }
        SysRoleDO role = getRole(app.getId(), roleId);
        dto.setRoleId(role.getId());
        dto.setRoleCode(role.getRoleCode());
        dto.setRoleName(role.getRoleName());
        dto.setPermissions(permissionDTOs);
        List<Long> checkedIds = sysRolePermissionMapper.selectList(
                Wrappers.<SysRolePermissionDO>lambdaQuery()
                        .eq(SysRolePermissionDO::getAppId, app.getId())
                        .eq(SysRolePermissionDO::getRoleId, role.getId())
                        .eq(SysRolePermissionDO::getDeleted, NOT_DELETED)
        ).stream().map(SysRolePermissionDO::getPermissionId).toList();
        dto.setCheckedPermissionIds(checkedIds);
        return dto;
    }

    /**
     * 保存角色权限授权。
     *
     * @param request 权限授权请求
     */
    @Override
    @DS(DataSourceName.MASTER)
    @Transactional(rollbackFor = Exception.class)
    public void grantPermissions(SysRolePermissionGrantRequest request) {
        SysAppDO app = getAdminApp();
        SysRoleDO role = getRole(app.getId(), request.getRoleId(), true);
        RoleGrantAuthority authority = requireGrantAuthority(role);
        Set<Long> permissionIds = normalizeIds(request.getPermissionIds());
        replaceRolePermissions(role, permissionIds, authority);
    }

    /**
     * 构建角色当前授权树。
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public SysRoleGrantTreeAuthDTO roleGrantTree(Long roleId) {
        SysAppDO app = getAdminApp();
        SysRoleDO role = getRole(app.getId(), roleId);
        SysRoleGrantTreeAuthDTO dto = grantTreeTemplate(app.getId());
        dto.setRoleId(role.getId());
        dto.setRoleCode(role.getRoleCode());
        dto.setRoleName(role.getRoleName());
        dto.setCheckedMenuIds(sysRoleMenuMapper.selectList(
                Wrappers.<SysRoleMenuDO>lambdaQuery()
                        .eq(SysRoleMenuDO::getAppId, app.getId())
                        .eq(SysRoleMenuDO::getRoleId, role.getId())
                        .eq(SysRoleMenuDO::getDeleted, NOT_DELETED)
        ).stream().map(SysRoleMenuDO::getMenuId).toList());
        dto.setCheckedPermissionIds(sysRolePermissionMapper.selectList(
                Wrappers.<SysRolePermissionDO>lambdaQuery()
                        .eq(SysRolePermissionDO::getAppId, app.getId())
                        .eq(SysRolePermissionDO::getRoleId, role.getId())
                        .eq(SysRolePermissionDO::getDeleted, NOT_DELETED)
        ).stream().map(SysRolePermissionDO::getPermissionId).toList());
        return dto;
    }

    /**
     * 构建角色可授权树模板。
     */
    @Override
    @DS(DataSourceName.SLAVE)
    public SysRoleGrantTreeAuthDTO roleGrantTreeTemplate() {
        return grantTreeTemplate(getAdminApp().getId());
    }

    /**
     * 构建角色已授权菜单与权限树。
     */
    @Override
    @DS(DataSourceName.MASTER)
    @Transactional(rollbackFor = Exception.class)
    public void grantRoleTree(SysRoleGrantTreeSaveRequest request) {
        SysAppDO app = getAdminApp();
        SysRoleDO role = getRole(app.getId(), request.getRoleId(), true);
        RoleGrantAuthority authority = requireGrantAuthority(role);
        Set<Long> menuIds = normalizeIds(request.getMenuIds());
        Set<Long> permissionIds = normalizeIds(request.getPermissionIds());
        Set<Long> effectiveMenuIds = expandMenuIdsForPermissions(app.getId(), menuIds, permissionIds);
        validateMenuIds(app.getId(), effectiveMenuIds, authority);

        replaceRolePermissions(role, permissionIds, authority);
        softDeleteRoleMenus(app.getId(), role.getId());
        LocalDateTime now = LocalDateTime.now();
        effectiveMenuIds.forEach(menuId -> {
            SysRoleMenuDO relation = new SysRoleMenuDO();
            relation.setAppId(app.getId());
            relation.setRoleId(role.getId());
            relation.setMenuId(menuId);
            relation.setCreatedAt(now);
            relation.setDeleted(NOT_DELETED);
            sysRoleMenuMapper.insert(relation);
        });
    }

    /**
     * 查询 admin 应用实体，保证角色数据作用域固定在管理后台。
     *
     * @return admin 应用实体
     */
    private SysAppDO getAdminApp() {
        SysAppDO app = sysAppMapper.selectOne(
                Wrappers.<SysAppDO>lambdaQuery()
                        .eq(SysAppDO::getAppCode, AuthConstants.APP_ADMIN)
                        .eq(SysAppDO::getDeleted, NOT_DELETED)
                        .last("LIMIT 1")
        );
        if (app == null) {
            throw new ServiceException(ApiResultEnum.NOT_FOUND.getCode(), "ADMIN app not found");
        }
        return app;
    }

    /**
     * 校验角色编码唯一性，避免同一应用下出现重复角色标识。
     *
     * @param appId    应用主键
     * @param roleCode 角色编码
     */
    private void assertRoleCodeNotExists(Long appId, String roleCode) {
        Long count = sysRoleMapper.selectCount(
                Wrappers.<SysRoleDO>lambdaQuery()
                        .eq(SysRoleDO::getAppId, appId)
                        .eq(SysRoleDO::getRoleCode, normalize(roleCode))
                        .eq(SysRoleDO::getDeleted, NOT_DELETED)
        );
        if (count != null && count > 0) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "role code already exists");
        }
    }

    /**
     * 查询指定角色，并限制为当前 admin 应用下的有效角色。
     *
     * @param appId  应用主键
     * @param roleId 角色主键
     * @return 角色实体
     */
    private SysRoleDO getRole(Long appId, Long roleId) {
        return getRole(appId, roleId, false);
    }

    private SysRoleDO getRole(Long appId, Long roleId, boolean forUpdate) {
        SysRoleDO role = sysRoleMapper.selectOne(
                Wrappers.<SysRoleDO>lambdaQuery()
                        .eq(SysRoleDO::getAppId, appId)
                        .eq(SysRoleDO::getId, roleId)
                        .eq(SysRoleDO::getDeleted, NOT_DELETED)
                        .last(forUpdate ? "LIMIT 1 FOR UPDATE" : "LIMIT 1")
        );
        if (role == null) {
            throw new ServiceException(ApiResultEnum.NOT_FOUND.getCode(), "role not found");
        }
        return role;
    }

    /**
     * 统计角色菜单授权数量。
     */
    private Map<Long, Long> countRoleMenus(Long roleId) {
        return Map.of(roleId, sysRoleMenuMapper.selectCount(
                Wrappers.<SysRoleMenuDO>lambdaQuery()
                        .eq(SysRoleMenuDO::getRoleId, roleId)
                        .eq(SysRoleMenuDO::getDeleted, NOT_DELETED)
        ));
    }

    /**
     * 统计角色权限授权数量。
     */
    private Map<Long, Long> countRolePermissions(Long roleId) {
        Long count = sysRolePermissionMapper.selectCount(
                Wrappers.<SysRolePermissionDO>lambdaQuery()
                        .eq(SysRolePermissionDO::getRoleId, roleId)
                        .eq(SysRolePermissionDO::getDeleted, NOT_DELETED));
        return Map.of(roleId, count == null ? 0L : count);
    }

    /**
     * 解析有效状态。
     */
    private Integer validStatus(Integer status) {
        if (status == AuthConstants.ENABLED || status == AuthConstants.DISABLED) {
            return status;
        }
        throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "status is invalid");
    }

    /**
     * 解析数据范围。
     */
    private String resolveDataScope(String dataScope) {
        if (!StringUtils.hasText(dataScope)) {
            return DATA_SCOPE_SELF;
        }
        String normalized = dataScope.trim().toUpperCase();
        if (DATA_SCOPE_ALL.equals(normalized) || DATA_SCOPE_SELF.equals(normalized) || DATA_SCOPE_CUSTOM.equals(normalized)) {
            return normalized;
        }
        throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "data scope is invalid");
    }

    /**
     * 软删除角色菜单授权关系。
     */
    private void softDeleteRoleMenus(Long appId, Long roleId) {
        loadRoleMenuRelations(appId, roleId).forEach(relation -> {
            relation.setDeleted(relation.getId());
            sysRoleMenuMapper.updateById(relation);
        });
    }

    private List<SysRoleMenuDO> loadRoleMenuRelations(Long appId, Long roleId) {
        return sysRoleMenuMapper.selectList(
                Wrappers.<SysRoleMenuDO>lambdaQuery()
                        .eq(SysRoleMenuDO::getAppId, appId)
                        .eq(SysRoleMenuDO::getRoleId, roleId)
                        .eq(SysRoleMenuDO::getDeleted, NOT_DELETED)
                        .last("FOR UPDATE")
        );
    }

    /**
     * 软删除角色权限授权关系。
     */
    private void softDeleteRolePermissions(Long appId, Long roleId) {
        loadRolePermissionRelations(appId, roleId).forEach(this::softDeleteRolePermission);
    }

    private List<SysRolePermissionDO> loadRolePermissionRelations(Long appId, Long roleId) {
        return sysRolePermissionMapper.selectList(
                Wrappers.<SysRolePermissionDO>lambdaQuery()
                        .eq(SysRolePermissionDO::getAppId, appId)
                        .eq(SysRolePermissionDO::getRoleId, roleId)
                        .eq(SysRolePermissionDO::getDeleted, NOT_DELETED)
                        .last("FOR UPDATE")
        );
    }

    private void softDeleteRolePermission(SysRolePermissionDO relation) {
        relation.setDeleted(relation.getId());
        sysRolePermissionMapper.updateById(relation);
    }

    /**
     * 规范化输入值。
     */
    private String normalize(String value) {
        if (!StringUtils.hasText(value)) {
            return null;
        }
        return value.trim();
    }

    /**
     * 统计角色菜单授权数量。
     */
    private Map<Long, Long> countRoleMenus(Page<SysRoleDO> page) {
        if (page.getRecords().isEmpty()) {
            return Collections.emptyMap();
        }
        return sysRoleMenuMapper.selectList(
                Wrappers.<SysRoleMenuDO>lambdaQuery()
                        .in(SysRoleMenuDO::getRoleId, page.getRecords().stream().map(SysRoleDO::getId).toList())
                        .eq(SysRoleMenuDO::getDeleted, NOT_DELETED)
        ).stream().collect(Collectors.groupingBy(SysRoleMenuDO::getRoleId, Collectors.counting()));
    }

    /**
     * 统计角色权限授权数量。
     */
    private Map<Long, Long> countRolePermissions(Page<SysRoleDO> page) {
        if (page.getRecords().isEmpty()) {
            return Collections.emptyMap();
        }
        return sysRolePermissionMapper.selectList(
                Wrappers.<SysRolePermissionDO>lambdaQuery()
                        .in(SysRolePermissionDO::getRoleId, page.getRecords().stream().map(SysRoleDO::getId).toList())
                        .eq(SysRolePermissionDO::getDeleted, NOT_DELETED)
        ).stream().collect(Collectors.groupingBy(SysRolePermissionDO::getRoleId, Collectors.counting()));
    }

    /**
     * 将角色实体转换为管理端角色响应。
     */
    private SysRoleDTO toDTO(SysRoleDO role, Map<Long, Long> menuCountMap, Map<Long, Long> permissionCountMap) {
        SysRoleDTO dto = new SysRoleDTO();
        dto.setRoleId(role.getId());
        dto.setRoleCode(role.getRoleCode());
        dto.setRoleName(role.getRoleName());
        dto.setRoleType(role.getRoleType());
        dto.setDataScope(role.getDataScope());
        dto.setDescription(role.getDescription());
        dto.setStatus(role.getStatus());
        dto.setSortNo(role.getSortNo());
        dto.setMenuCount(menuCountMap.getOrDefault(role.getId(), 0L));
        dto.setPermissionCount(permissionCountMap.getOrDefault(role.getId(), 0L));
        dto.setCreatedAt(role.getCreatedAt());
        dto.setUpdatedAt(role.getUpdatedAt());
        return dto;
    }

    /**
     * 加载指定应用下可分配给角色的启用菜单。
     */
    private List<SysMenuDO> loadGrantableMenus(Long appId) {
        return sysMenuMapper.selectList(
                Wrappers.<SysMenuDO>lambdaQuery()
                        .eq(SysMenuDO::getAppId, appId)
                        .eq(SysMenuDO::getDeleted, NOT_DELETED)
                        .eq(SysMenuDO::getStatus, AuthConstants.ENABLED)
                        .orderByAsc(SysMenuDO::getSortNo)
                        .orderByAsc(SysMenuDO::getId)
        );
    }

    /**
     * 加载指定应用下可分配给角色的启用权限。
     */
    private List<SysPermissionDO> loadGrantablePermissions(Long appId) {
        return sysPermissionMapper.selectList(
                Wrappers.<SysPermissionDO>lambdaQuery()
                        .eq(SysPermissionDO::getAppId, appId)
                        .eq(SysPermissionDO::getDeleted, NOT_DELETED)
                        .eq(SysPermissionDO::getStatus, AuthConstants.ENABLED)
                        .gt(SysPermissionDO::getMenuId, 0L)
                        .ne(SysPermissionDO::getPermissionCode, SUPER_PERMISSION)
                        .orderByAsc(SysPermissionDO::getId)
        );
    }

    /**
     * 构建可授权菜单与权限树模板。
     */
    private SysRoleGrantTreeAuthDTO grantTreeTemplate(Long appId) {
        SysRoleGrantTreeAuthDTO dto = new SysRoleGrantTreeAuthDTO();
        dto.setMenus(buildMenuTree(loadGrantableMenus(appId)));
        dto.setPermissions(loadGrantablePermissions(appId).stream().map(this::toPermissionDTO).toList());
        return dto;
    }

    /**
     * 构建菜单层级树。
     */
    private List<SysMenuDTO> buildMenuTree(List<SysMenuDO> menus) {
        Map<Long, SysMenuDTO> menuMap = new LinkedHashMap<>();
        menus.forEach(menu -> menuMap.put(menu.getId(), toMenuDTO(menu)));
        List<SysMenuDTO> roots = new ArrayList<>();
        menuMap.values().forEach(menu -> {
            SysMenuDTO parent = menuMap.get(menu.getParentId());
            if (parent == null || menu.getParentId() == null || menu.getParentId() == 0L) {
                roots.add(menu);
                return;
            }
            parent.getChildren().add(menu);
        });
        return roots;
    }

    /**
     * 转换为菜单授权数据对象。
     */
    private SysMenuDTO toMenuDTO(SysMenuDO menu) {
        SysMenuDTO dto = new SysMenuDTO();
        dto.setMenuId(menu.getId());
        dto.setParentId(menu.getParentId());
        dto.setMenuCode(menu.getMenuCode());
        dto.setMenuName(menu.getMenuName());
        dto.setMenuType(menu.getMenuType());
        dto.setRoutePath(menu.getRoutePath());
        dto.setComponentPath(menu.getComponentPath());
        dto.setPermissionCode(menu.getPermissionCode());
        dto.setIcon(menu.getIcon());
        dto.setRedirect(menu.getRedirect());
        dto.setVisible(menu.getVisible());
        dto.setKeepAlive(menu.getKeepAlive());
        dto.setExternalLink(menu.getExternalLink());
        dto.setSortNo(menu.getSortNo());
        dto.setStatus(menu.getStatus());
        return dto;
    }

    /**
     * 规范化主键集合，去除空值和重复项。
     */
    private Set<Long> normalizeIds(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return Collections.emptySet();
        }
        return ids.stream().filter(id -> id != null && id > 0).collect(Collectors.toSet());
    }

    /**
     * 从可信会话确认授权者。普通授权者只能变更现有授权均在其权限范围内的角色。
     */
    private RoleGrantAuthority requireGrantAuthority(SysRoleDO role) {
        InternalAuthAccount operator = InternalAuthContextHolder.get();
        if (operator == null || operator.getAccountId() == null
                || !AuthConstants.APP_ADMIN.equalsIgnoreCase(operator.getAppCode())
                || !Objects.equals(role.getAppId(), operator.getAppId())) {
            throw new ServiceException(ApiResultEnum.UNAUTHORIZED);
        }
        Set<String> permissions = operator.getPermissions() == null ? Set.of() : operator.getPermissions().stream()
                .filter(StringUtils::hasText)
                .collect(Collectors.toSet());
        boolean superAdmin = permissions.contains(SUPER_PERMISSION)
                && operator.getRoles() != null && operator.getRoles().contains(SUPER_ADMIN_ROLE);
        RoleGrantAuthority authority = new RoleGrantAuthority(superAdmin, permissions);
        if (superAdmin) {
            return authority;
        }
        if (SUPER_ADMIN_ROLE.equals(role.getRoleCode())) {
            throw new ServiceException(ApiResultEnum.FORBIDDEN);
        }
        Set<Long> existingMenuIds = loadRoleMenuRelations(role.getAppId(), role.getId()).stream()
                .map(SysRoleMenuDO::getMenuId)
                .collect(Collectors.toSet());
        Set<Long> existingPermissionIds = loadRolePermissionRelations(role.getAppId(), role.getId()).stream()
                .map(SysRolePermissionDO::getPermissionId)
                .collect(Collectors.toSet());
        loadActiveMenus(role.getAppId(), existingMenuIds)
                .forEach(menu -> authority.requireDelegable(menu.getPermissionCode()));
        loadActivePermissions(role.getAppId(), existingPermissionIds)
                .forEach(permission -> authority.requireDelegable(permission.getPermissionCode()));
        return authority;
    }

    private void validateMenuIds(Long appId, Set<Long> menuIds, RoleGrantAuthority authority) {
        List<SysMenuDO> menus = loadActiveMenus(appId, menuIds);
        if (menus.size() != menuIds.size()) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "menu ids are invalid");
        }
        menus.forEach(menu -> authority.requireDelegable(menu.getPermissionCode()));
    }

    private List<SysMenuDO> loadActiveMenus(Long appId, Set<Long> menuIds) {
        if (menuIds.isEmpty()) {
            return List.of();
        }
        return sysMenuMapper.selectList(
                Wrappers.<SysMenuDO>lambdaQuery()
                        .eq(SysMenuDO::getAppId, appId)
                        .eq(SysMenuDO::getDeleted, NOT_DELETED)
                        .eq(SysMenuDO::getStatus, AuthConstants.ENABLED)
                        .in(SysMenuDO::getId, menuIds)
        );
    }

    /**
     * 验证完整的权限集合后替换授权，保留超管角色已有的内置通配绑定。
     */
    private void replaceRolePermissions(SysRoleDO role, Set<Long> permissionIds, RoleGrantAuthority authority) {
        Long appId = role.getAppId();
        List<SysRolePermissionDO> existing = loadRolePermissionRelations(appId, role.getId());
        Set<Long> existingIds = existing.stream().map(SysRolePermissionDO::getPermissionId).collect(Collectors.toSet());
        Set<Long> reservedIds = SUPER_ADMIN_ROLE.equals(role.getRoleCode())
                ? loadActivePermissions(appId, existingIds).stream()
                    .filter(permission -> SUPER_PERMISSION.equals(permission.getPermissionCode()))
                    .map(SysPermissionDO::getId)
                    .collect(Collectors.toSet())
                : Set.of();
        List<SysPermissionDO> requested = loadActivePermissions(appId, permissionIds);
        if (requested.size() != permissionIds.size()) {
            throw new ServiceException(ApiResultEnum.PARAM_INVALID.getCode(), "permission ids are invalid");
        }
        for (SysPermissionDO permission : requested) {
            if (reservedIds.contains(permission.getId())) {
                continue;
            }
            authority.requireDelegable(permission.getPermissionCode());
            if ((permission.getMenuId() == null || permission.getMenuId() <= 0)
                    && !existingIds.contains(permission.getId())) {
                throw new ServiceException(ApiResultEnum.FORBIDDEN);
            }
        }
        existing.stream().filter(relation -> !reservedIds.contains(relation.getPermissionId()))
                .forEach(this::softDeleteRolePermission);
        LocalDateTime now = LocalDateTime.now();
        for (Long permissionId : permissionIds) {
            if (reservedIds.contains(permissionId)) {
                continue;
            }
            SysRolePermissionDO relation = new SysRolePermissionDO();
            relation.setAppId(appId);
            relation.setRoleId(role.getId());
            relation.setPermissionId(permissionId);
            relation.setCreatedAt(now);
            relation.setDeleted(NOT_DELETED);
            sysRolePermissionMapper.insert(relation);
        }
    }

    private List<SysPermissionDO> loadActivePermissions(Long appId, Set<Long> permissionIds) {
        if (permissionIds.isEmpty()) {
            return List.of();
        }
        return sysPermissionMapper.selectList(
                Wrappers.<SysPermissionDO>lambdaQuery()
                        .eq(SysPermissionDO::getAppId, appId)
                        .eq(SysPermissionDO::getDeleted, NOT_DELETED)
                        .eq(SysPermissionDO::getStatus, AuthConstants.ENABLED)
                        .in(SysPermissionDO::getId, permissionIds)
        );
    }

    private record RoleGrantAuthority(boolean superAdmin, Set<String> permissions) {
        private void requireDelegable(String code) {
            if (SUPER_PERMISSION.equals(code) || (!superAdmin && StringUtils.hasText(code) && !permissions.contains(code))) {
                throw new ServiceException(ApiResultEnum.FORBIDDEN);
            }
        }
    }

    /**
     * 补充权限所属菜单及其祖先菜单主键。
     */
    private Set<Long> expandMenuIdsForPermissions(Long appId, Set<Long> menuIds, Set<Long> permissionIds) {
        Set<Long> expanded = new java.util.LinkedHashSet<>(menuIds);
        if (permissionIds.isEmpty()) {
            return expanded;
        }
        Map<Long, SysMenuDO> menuMap = loadGrantableMenus(appId).stream()
                .collect(Collectors.toMap(SysMenuDO::getId, menu -> menu));
        loadGrantablePermissions(appId).stream()
                .filter(permission -> permissionIds.contains(permission.getId()))
                .map(SysPermissionDO::getMenuId)
                .filter(id -> id != null && id > 0)
                .forEach(menuId -> addMenuAndAncestors(menuId, menuMap, expanded));
        return expanded;
    }

    /**
     * 将菜单及其全部祖先节点加入授权目标集合。
     */
    private void addMenuAndAncestors(Long menuId, Map<Long, SysMenuDO> menuMap, Set<Long> target) {
        Long currentId = menuId;
        Set<Long> visited = new java.util.HashSet<>();
        while (currentId != null && currentId > 0 && visited.add(currentId)) {
            target.add(currentId);
            SysMenuDO menu = menuMap.get(currentId);
            currentId = menu == null ? null : menu.getParentId();
        }
    }

    /**
     * 转换为权限授权数据对象。
     */
    private SysPermissionDTO toPermissionDTO(SysPermissionDO permission) {
        SysPermissionDTO dto = new SysPermissionDTO();
        dto.setPermissionId(permission.getId());
        dto.setMenuId(permission.getMenuId());
        dto.setPermissionCode(permission.getPermissionCode());
        dto.setPermissionName(permission.getPermissionName());
        dto.setPermissionType(permission.getPermissionType());
        dto.setResourceMethod(permission.getResourceMethod());
        dto.setResourcePath(permission.getResourcePath());
        dto.setStatus(permission.getStatus());
        return dto;
    }

}
