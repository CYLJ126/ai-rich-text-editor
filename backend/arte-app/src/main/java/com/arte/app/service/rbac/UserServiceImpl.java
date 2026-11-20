package com.arte.app.service.rbac;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.text.CharSequenceUtil;
import com.arte.app.api.base.TagService;
import com.arte.app.api.rbac.RbacRelationService;
import com.arte.app.api.rbac.RoleService;
import com.arte.app.api.rbac.UserService;
import com.arte.app.common.enums.RbacRelationEnum;
import com.arte.app.common.enums.TagTypeEnum;
import com.arte.app.config.bean.WebSecurityProperties;
import com.arte.app.mapper.rbac.UserMapper;
import com.arte.app.pojo.BaseDto;
import com.arte.app.pojo.base.TagDto;
import com.arte.app.pojo.rbac.*;
import com.arte.app.pojo.rbac.param.RbacRelationParam;
import com.arte.app.pojo.rbac.param.RoleParam;
import com.arte.app.pojo.rbac.param.UserParam;
import com.arte.core.cache.CacheTypeEnum;
import com.arte.core.enums.StatusEnum;
import com.arte.core.pojo.PageView;
import com.arte.core.pojo.UserContext;
import com.arte.core.pojo.UserOnlineInfo;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import io.r2dbc.spi.Row;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.NonNull;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.CompletableFuture;

/**
 * @author zhangsc
 * @since 2025/1/15 13:40
 */
@Slf4j
@Service
public class UserServiceImpl extends ServiceImpl<UserMapper, UserDto> implements UserService, UserDetailsService {

    @Resource
    private WebSecurityProperties webSecurityProperties;

    @Resource
    private PasswordEncoder bCryptPasswordEncoder;

    @Resource
    private RbacRelationService rbacRelationService;

    @Resource
    private RoleService roleService;

    @Resource
    private TagService tagService;

    @Resource
    private RbacCaches caches;

    @Resource
    private DatabaseClient databaseClient;

    @Resource
    private PublicTransactionRunner publicTransactionRunner;

    @Transactional(rollbackFor = Exception.class)
    @Override
    public Boolean addUser(UserDto user) {
        // 设置默认密码
        String encodedPassword = bCryptPasswordEncoder.encode(webSecurityProperties.getDefaultPassword());
        user.setPassword(encodedPassword);
        boolean result = this.save(user);
        if (result) {
            caches.record(CacheTypeEnum.USER);
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        asyncAddPostProcess(user);
                    }
                });
            } else {
                asyncAddPostProcess(user);
            }
        }
        return result;
    }

    @Transactional(rollbackFor = Exception.class)
    @Override
    public Boolean updateUser(UserDto user) {
        user.setPassword(null);
        boolean updated = this.updateById(user);
        if (updated) caches.record(CacheTypeEnum.USER);
        return updated;
    }

    @Override
    public UserDto getUser(UserParam userParam) {
        UserDto user = this.getOne(getQueryWrapper(userParam));
        if (user == null) return null;
        List<RbacRelationDto> menuOperations = rbacRelationService.listOperationsBySource(new RbacRelationParam()
                .setSource(user.getUserName()).setBindingType(RbacRelationEnum.USER_TO_OPERATION));
        user.setMenuOperations(menuOperations.stream().map(RbacRelationDto::getTarget).toList());
        List<RoleDto> roles = rbacRelationService.listRolesByUserName(user.getUserName());
        user.setRoles(new ArrayList<>(roles.stream().map(RoleDto::getRoleCode).toList()));
        List<MenuDto> menus = rbacRelationService.listMenusByUserName(user.getUserName());
        user.setMenus(menus.stream().map(MenuDto::getMenuCode).toList());
        return user;
    }

    @Override
    public UserDto getByName(String name) {
        if (CharSequenceUtil.isBlank(name)) return null;
        return getUser(new UserParam().setUserName(name));
    }

    @Override
    public Mono<UserDto> getDisplayByName(String name) {
        if (CharSequenceUtil.isBlank(name)) return Mono.empty();
        return databaseClient.sql("SELECT user_name FROM arte_rbac_user WHERE user_name = :name LIMIT 2")
                .bind("name", name).mapValue(String.class).all().collectList()
                .filter(names -> names.size() == 1)
                .map(List::getFirst)
                .flatMap(key -> caches.read(CacheTypeEnum.USER, key, UserDto.class, readDisplayUser(key)));
    }

    private Mono<UserDto> readDisplayUser(String name) {
        return databaseClient.sql("""
                        SELECT id, user_name, status, mobile, email, description, row_version,
                               create_by, create_time, update_by, update_time
                        FROM arte_rbac_user WHERE user_name = :name LIMIT 2
                        """)
                .bind("name", name)
                .map((row, metadata) -> displayUser(row)).one().flatMap(this::loadDisplayRelations);
    }

    private static UserDto displayUser(Row row) {
        var user = new UserDto();
        user.setId(row.get("id", Long.class));
        user.setUserName(row.get("user_name", String.class));
        user.setStatus(StatusEnum.fromValue(Integer.parseInt(row.get("status", String.class))));
        user.setMobile(row.get("mobile", String.class));
        user.setEmail(row.get("email", String.class));
        user.setDescription(row.get("description", String.class));
        user.setRowVersion(row.get("row_version", Integer.class));
        user.setCreateBy(row.get("create_by", String.class));
        user.setCreateTime(row.get("create_time", LocalDateTime.class));
        user.setUpdateBy(row.get("update_by", String.class));
        user.setUpdateTime(row.get("update_time", LocalDateTime.class));
        return user;
    }

    private Mono<UserDto> loadDisplayRelations(UserDto user) {
        return databaseClient.sql("""
                        SELECT 'user_to_operation' AS kind, target
                        FROM arte_rbac_relation
                        WHERE source = :name AND binding_type = 'user_to_operation'
                        UNION ALL
                        SELECT 'user_to_role' AS kind, r.role_code AS target
                        FROM arte_rbac_relation rr
                        JOIN arte_rbac_role r ON r.role_code = rr.target
                        WHERE rr.source = :name AND rr.binding_type = 'user_to_role' AND r.status = '1'
                        UNION ALL
                        SELECT 'user_to_menu' AS kind, m.menu_code AS target
                        FROM arte_rbac_relation rr
                        JOIN arte_rbac_menu m ON m.menu_code = rr.target
                        WHERE rr.source = :name AND rr.binding_type = 'user_to_menu' AND m.status = 1
                        ORDER BY kind, target
                        """)
                .bind("name", user.getUserName())
                .map((row, metadata) -> Map.entry(row.get("kind", String.class), row.get("target", String.class)))
                .all().collectMultimap(Map.Entry::getKey, Map.Entry::getValue)
                .map(relations -> {
                    user.setMenuOperations(List.copyOf(relations.getOrDefault(RbacRelationEnum.USER_TO_OPERATION.getValue(), List.of())));
                    user.setRoles(new ArrayList<>(relations.getOrDefault(RbacRelationEnum.USER_TO_ROLE.getValue(), List.of())));
                    user.setMenus(List.copyOf(relations.getOrDefault(RbacRelationEnum.USER_TO_MENU.getValue(), List.of())));
                    return user;
                });
    }

    @Override
    public Mono<PageView<UserDto>> selectUsers(UserParam param, boolean includeAssignment, Locale locale) {
        long current = param.getCurrent(), size = param.getSize();
        if (current < 1 || size < 1) return Mono.error(new IllegalArgumentException("invalid page bounds"));
        long offset = Math.multiplyExact(current - 1, size);
        var filters = new LinkedHashMap<String, Object>();
        addUserFilter(filters, "u.id = :id", param.getId());
        addUserFilter(filters, "u.user_name = :name", param.getUserName());
        addUserFilter(filters, "u.mobile = :mobile", param.getMobile());
        addUserFilter(filters, "u.email = :email", param.getEmail());
        addUserFilter(filters, "u.status = :status", param.getStatus() == null ? null : param.getStatus().getValue().toString());
        addUserFilter(filters, "u.create_by = :creator", param.getCreateBy());
        addUserFilter(filters, "u.create_time >= :floor", param.getCreateTimeFloor());
        addUserFilter(filters, "u.create_time <= :ceil", param.getCreateTimeCeil());
        String from = " FROM arte_rbac_user u";
        if (!filters.isEmpty()) from += " WHERE " + String.join(" AND ", filters.keySet());

        String assignment = includeAssignment ? """
                , EXISTS (SELECT 1 FROM arte_rbac_relation r WHERE r.target = :target AND r.binding_type = :relation
                            AND r.source = u.user_name AND BINARY r.source = BINARY u.user_name) AS assigned
                """ : "";
        var records = bindUserFilters(databaseClient.sql("""
                SELECT u.id, u.user_name, u.status, u.mobile, u.email, u.description, u.row_version,
                       u.create_by, u.create_time, u.update_by, u.update_time
                """ + assignment + from + " ORDER BY u.id LIMIT :size OFFSET :offset"), filters)
                .bind("size", size).bind("offset", offset);
        if (includeAssignment) {
            records = records.bind("target", param.getTarget()).bind("relation", param.getRelationType().getValue());
        }
        var page = records.map((row, metadata) -> {
            var user = displayUser(row);
            if (includeAssignment && Long.valueOf(1).equals(row.get("assigned", Long.class))) user.setAssigned(true);
            return user;
        }).all().collectList();
        var count = bindUserFilters(databaseClient.sql("SELECT COUNT(*)" + from), filters).mapValue(Long.class).one();
        return publicTransactionRunner.readOnly(() -> count.flatMap(total ->
                (total <= offset ? Mono.just(List.<UserDto>of()) : page).map(rows -> {
                    var result = new PageView<UserDto>(locale);
                    result.setCurrent(current);
                    result.setSize(size);
                    result.setTotal(total);
                    result.setRecords(rows);
                    return result;
                })));
    }

    private static void addUserFilter(Map<String, Object> filters, String predicate, Object value) {
        if (value != null && (!(value instanceof String text) || CharSequenceUtil.isNotBlank(text))) filters.put(predicate, value);
    }

    private static DatabaseClient.GenericExecuteSpec bindUserFilters(DatabaseClient.GenericExecuteSpec query, Map<String, Object> filters) {
        for (var filter : filters.entrySet()) {
            String predicate = filter.getKey();
            query = query.bind(predicate.substring(predicate.indexOf(':') + 1), filter.getValue());
        }
        return query;
    }

    /**
     * 读取当前账号和密码，沿用既有 RBAC 权限服务。
     * 登录期间暂停外层路由事务，避免已绑定的其他库连接覆盖 Mapper 的 app 路由。
     */
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public @NonNull UserDetails loadUserByUsername(@NonNull String username) throws UsernameNotFoundException {
        // 暂停外层路由事务，让 Mapper 切面在获取连接前选择 app 库。
        if (CharSequenceUtil.isBlank(username)) {
            throw new UsernameNotFoundException("Account unavailable");
        }
        var rows = baseMapper.selectLoginByName(username);
        if (rows.size() != 1) {
            throw new UsernameNotFoundException("Account unavailable");
        }
        // 状态、创建记录和密码来自同一次数据库查询，不能从权限缓存中取密码。
        UserDto userDto = rows.getFirst();
        if (userDto.getId() == null || userDto.getId() <= 0 || CharSequenceUtil.isBlank(userDto.getUserName())
                || !StatusEnum.isNormal(userDto.getStatus()) || userDto.getCreateTime() == null
                || CharSequenceUtil.isBlank(userDto.getPassword())) {
            throw new UsernameNotFoundException("Account unavailable");
        }
        var cached = getByName(userDto.getUserName());
        // 数据库记录与缓存记录一致性校验
        if (cached == null || !Objects.equals(cached.getId(), userDto.getId())) {
            throw new UsernameNotFoundException("Account identity changed");
        }
        UserOnlineInfo userOnlineInfo = new UserOnlineInfo();
        UserParam userParam = new UserParam();
        BeanUtil.copyProperties(userDto, userOnlineInfo, "status");
        BeanUtil.copyProperties(userDto, userParam);
        userOnlineInfo.setStatus(userDto.getStatus());
        userOnlineInfo.setAccountCreatedAt(userDto.getCreateTime());
        userOnlineInfo.setRoles(getRoles(userParam));
        userOnlineInfo.setMenus(getMenus(userParam));
        userOnlineInfo.setMenuOperations(getAuthorities(userParam));
        userOnlineInfo.setDepartments(getDepartments(userParam));
        userOnlineInfo.setGroups(getGroups(userParam));
        return new JwtUserDto(userOnlineInfo);
    }

    @Override
    public Collection<String> getMenus(UserParam userParam) {
        UserDto user = getByName(userParam.getUserName());
        return user == null ? Collections.emptySet() : user.getMenus();
    }

    @Override
    public Collection<String> getAuthorities(UserParam userParam) {
        UserDto user = getByName(userParam.getUserName());
        if (user == null) return Collections.emptySet();
        Set<String> menuOperations = new HashSet<>(user.getMenuOperations());
        if (CollUtil.isNotEmpty(user.getRoles())) {
            // 添加角色权限
            user.getRoles().forEach(role -> {
                RbacRelationParam rbacRelationParam = new RbacRelationParam();
                rbacRelationParam.setSource(role);
                rbacRelationParam.setBindingType(RbacRelationEnum.ROLE_TO_OPERATION);
                menuOperations.addAll(roleService.getAuthorities(new RoleParam().setRoleCode(role)));
            });
        }
        return menuOperations;
    }

    @Override
    public Collection<String> getRoles(UserParam userParam) {
        UserDto user = getByName(userParam.getUserName());
        return user == null ? Collections.emptySet() : user.getRoles();
    }

    @Override
    public Collection<String> getDepartments(UserParam user) {
        return Collections.emptyList();
    }

    @Override
    public Collection<String> getGroups(UserParam user) {
        return Collections.emptyList();
    }

    @Transactional(rollbackFor = Throwable.class)
    @Override
    public Boolean assignRolesToUser(UserParam userParam) {
        String userName = userParam.getUserName();
        if (getByName(userName) == null) return false;
        return rbacRelationService.bind(userName, userParam.getRoles(), RbacRelationEnum.USER_TO_ROLE);
    }

    @Override
    public Boolean assignOperationsToUser(UserParam param) {
        return rbacRelationService.bind(param.getUserName(), param.getMenuOperations(), RbacRelationEnum.USER_TO_OPERATION);
    }

    @Override
    public Boolean assignMenusToUser(UserParam param) {
        return rbacRelationService.bind(param.getUserName(), param.getMenus(), RbacRelationEnum.USER_TO_MENU);
    }

    @Transactional(rollbackFor = Throwable.class)
    @Override
    public Boolean assignRoleToUsers(RoleParam param) {
        if (param.getAssignOrCancel()) {
            return innerAssignRoleToUsers(param);
        } else {
            return cancelRoleToUsers(param);
        }
    }

    @Transactional(rollbackFor = Exception.class)
    @Override
    public void cancelOperationsToUser(Collection<String> userNames, Collection<String> operationCodes) {
        if (CollUtil.isEmpty(operationCodes)) {
            log.info("操作代码不能为空！");
            return;
        }
        QueryWrapper<RbacRelationDto> queryWrapper = new QueryWrapper<>();
        queryWrapper.in(CollUtil.isNotEmpty(userNames), RbacRelationPo.COL_SOURCE, userNames);
        queryWrapper.eq(RbacRelationPo.COL_BINDING_TYPE, RbacRelationEnum.USER_TO_OPERATION);
        queryWrapper.in(RbacRelationPo.COL_TARGET, operationCodes);
        List<RbacRelationDto> relations = rbacRelationService.list(queryWrapper);
        if (!relations.isEmpty() && rbacRelationService.removeBatchByIds(relations)) caches.record(CacheTypeEnum.USER);
    }

    @Transactional(rollbackFor = Exception.class)
    @Override
    public Boolean changePassword(UserParam userParam) {
        UpdateWrapper<UserDto> updateWrapper = new UpdateWrapper<>();
        updateWrapper.set(UserPo.COL_PASSWORD, bCryptPasswordEncoder.encode(userParam.getNewPassword()))
                .eq(UserPo.COL_USER_NAME, userParam.getUserName());
        return update(updateWrapper);
    }

    private boolean innerAssignRoleToUsers(RoleParam param) {
        List<String> userNames = param.getUserNames();
        List<RbacRelationDto> relations = new ArrayList<>(userNames.size());
        userNames.forEach(userName -> {
            UserDto user = getByName(userName);
            if (Objects.isNull(user)) {
                return;
            }
            Set<String> existsRoles = new HashSet<>(user.getRoles());
            if (!existsRoles.contains(param.getRoleCode())) {
                RbacRelationDto relation = new RbacRelationDto();
                relation.setTarget(param.getRoleCode()).setSource(userName).setBindingType(RbacRelationEnum.USER_TO_ROLE);
                relations.add(relation);
            }
        });
        // 将用户-角色的关系更新到数据库
        if (relations.isEmpty()) return false;
        boolean result = rbacRelationService.saveBatch(relations);
        if (result) caches.record(CacheTypeEnum.USER);
        return result;
    }

    private boolean cancelRoleToUsers(RoleParam param) {
        List<String> userNames = param.getUserNames();
        Set<String> usersToRoleToDelete = new HashSet<>(userNames.size());
        userNames.forEach(userName -> {
            UserDto user = getByName(userName);
            if (Objects.isNull(user)) {
                return;
            }
            Set<String> existsRoles = new HashSet<>(user.getRoles());
            if (existsRoles.contains(param.getRoleCode())) {
                usersToRoleToDelete.add(userName);
            }
        });
        if (usersToRoleToDelete.isEmpty()) return false;
        // 将用户-角色的关系从数据库中删除
        QueryWrapper<RbacRelationDto> queryWrapper = new QueryWrapper<>();
        queryWrapper.eq(RbacRelationPo.COL_TARGET, param.getRoleCode());
        queryWrapper.in(RbacRelationPo.COL_SOURCE, usersToRoleToDelete);
        queryWrapper.eq(RbacRelationPo.COL_BINDING_TYPE, RbacRelationEnum.USER_TO_ROLE);
        boolean result = rbacRelationService.remove(queryWrapper);
        if (result) caches.record(CacheTypeEnum.USER);
        return result;
    }

    private static QueryWrapper<UserDto> getQueryWrapper(UserParam param) {
        QueryWrapper<UserDto> wrapper = new QueryWrapper<>();
        wrapper.eq(Objects.nonNull(param.getId()), UserPo.COL_ID, param.getId());
        wrapper.eq(CharSequenceUtil.isNotBlank(param.getUserName()), UserPo.COL_USER_NAME, param.getUserName());
        wrapper.eq(CharSequenceUtil.isNotBlank(param.getMobile()), UserPo.COL_MOBILE, param.getMobile());
        wrapper.eq(CharSequenceUtil.isNotBlank(param.getEmail()), UserPo.COL_EMAIL, param.getEmail());
        wrapper.eq(Objects.nonNull(param.getStatus()), UserPo.COL_STATUS, param.getStatus());
        wrapper.eq(CharSequenceUtil.isNotBlank(param.getCreateBy()), BaseDto.COL_CREATE_BY, param.getCreateBy());
        wrapper.ge(Objects.nonNull(param.getCreateTimeFloor()), BaseDto.COL_CREATE_TIME, param.getCreateTimeFloor());
        wrapper.le(Objects.nonNull(param.getCreateTimeCeil()), BaseDto.COL_CREATE_TIME, param.getCreateTimeCeil());
        return wrapper;
    }

    /**
     * 1. 添加初始标签列表；
     * 2. 添加菜单操作权限。
     *
     * @param user 待添加用户
     */
    private void asyncAddPostProcess(UserDto user) {
        CompletableFuture.runAsync(() -> {
            try {
                UserContext.setUserOnlineInfo(new UserOnlineInfo().setId(user.getId()).setUserName(user.getUserName()));
                log.info("为新用户 {} 预设配置", user.getUserName());
                List<TagDto> tagList = new ArrayList<>();
                TagTypeEnum[] tagTypes = TagTypeEnum.values();
                for (int i = 0; i < tagTypes.length; i++) {
                    TagTypeEnum type = tagTypes[i];
                    TagDto tag = new TagDto();
                    tag.setStatus(StatusEnum.DOING).setOrderId(i + 1).setName(type.getDescription());
                    tagList.add(tag);
                }
                // 添加初始化标签
                tagService.saveBatch(tagList);
                // 添加默认菜单操作权限：首页、工具
                List<String> menus = List.of("HomePage", "Tools", "TextFormatter");
                rbacRelationService.bind(user.getUserName(), menus, RbacRelationEnum.USER_TO_MENU);
                List<String> menuOperations = List.of("tag:list", "menu:list", "website:list", "website:refresh");
                rbacRelationService.bind(user.getUserName(), menuOperations, RbacRelationEnum.USER_TO_OPERATION);
            } catch (Exception e) {
                log.error("为新用户 {} 预设配置失败", user.getUserName(), e);
            } finally {
                UserContext.clear();
            }
        });
    }
}
