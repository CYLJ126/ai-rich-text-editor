package com.arte.app.service.rbac;

import cn.hutool.core.text.CharSequenceUtil;
import com.arte.app.api.rbac.RbacRelationService;
import com.arte.app.api.rbac.UserService;
import com.arte.app.common.enums.RbacRelationEnum;
import com.arte.app.common.enums.TagTypeEnum;
import com.arte.app.config.bean.WebSecurityProperties;
import com.arte.app.mapper.rbac.UserMapper;
import com.arte.app.pojo.BaseDto;
import com.arte.app.pojo.rbac.*;
import com.arte.app.pojo.rbac.param.RbacRelationParam;
import com.arte.app.pojo.rbac.param.UserParam;
import com.arte.core.cache.CacheTypeEnum;
import com.arte.core.enums.StatusEnum;
import com.arte.core.pojo.PageView;
import com.arte.core.pojo.UserOnlineInfo;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import io.r2dbc.spi.Row;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.NonNull;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.reactive.TransactionSynchronization;
import org.springframework.transaction.reactive.TransactionSynchronizationManager;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.LocalDateTime;
import java.util.*;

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
    private RbacCaches caches;

    @Resource
    private DatabaseClient databaseClient;

    @Resource
    private PublicTransactionRunner publicTransactionRunner;

    @Resource
    private PublicOutboxStore publicOutboxStore;

    @Override
    public Mono<Boolean> addUser(String actor, UserDto user) {
        String name = user.getUserName();
        var statement = databaseClient.sql("""
                        INSERT INTO arte_rbac_user (id, user_name, status, mobile, email, password, description,
                            row_version, create_by, update_by)
                        VALUES (:id, :name, :status, :mobile, :email, :password, :description, :version, :actor, :actor)
                        """).bind("name", name).bind("status", user.getStatus().getValue().toString())
                .bind("mobile", user.getMobile()).bind("email", user.getEmail()).bind("actor", actor)
                .bind("version", Objects.requireNonNullElse(user.getRowVersion(), 0));
        statement = user.getId() == null ? statement.bindNull("id", Long.class) : statement.bind("id", user.getId());
        var insert = user.getDescription() == null ? statement.bindNull("description", String.class)
                : statement.bind("description", user.getDescription());
        return Mono.fromCallable(() -> bCryptPasswordEncoder.encode(webSecurityProperties.getDefaultPassword()))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(hash -> publicTransactionRunner.required(() -> insert.bind("password", hash).fetch().rowsUpdated()
                        .flatMap(written -> written != 1 ? Mono.just(false) : databaseClient.sql("""
                                        SELECT id FROM arte_rbac_user WHERE user_name = :name
                                        """).bind("name", name).mapValue(Long.class).one()
                                .switchIfEmpty(Mono.error(() -> new IllegalStateException("Inserted user is missing")))
                                .flatMap(id -> caches.record(publicTransactionRunner, publicOutboxStore, CacheTypeEnum.USER)
                                        .then(initializeAfterCommit(id, name)).thenReturn(true)))));
    }

    @Override
    public Mono<Boolean> updateUser(String actor, UserDto user) {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("user_name", user.getUserName());
        fields.put("status", user.getStatus() == null ? null : user.getStatus().getValue().toString());
        fields.put("mobile", user.getMobile());
        fields.put("email", user.getEmail());
        fields.put("description", user.getDescription());
        fields.put("row_version", user.getRowVersion());
        fields.values().removeIf(Objects::isNull);
        var sql = new StringBuilder("UPDATE arte_rbac_user SET update_by = :actor, update_time = CURRENT_TIMESTAMP");
        fields.keySet().forEach(column -> sql.append(", ").append(column).append(" = :").append(column));
        var statement = databaseClient.sql(sql.append(" WHERE id = :id").toString()).bindValues(fields)
                .bind("actor", actor).bind("id", user.getId());
        return publicTransactionRunner.required(() -> statement.fetch().rowsUpdated().flatMap(updated -> updated != 1 ? Mono.just(false)
                : caches.record(publicTransactionRunner, publicOutboxStore, CacheTypeEnum.USER).thenReturn(true)));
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
        return readUserRelations(user.getUserName()).map(relations -> {
            user.setMenuOperations(List.copyOf(relations.getOrDefault(RbacRelationEnum.USER_TO_OPERATION.getValue(), List.of())));
            user.setRoles(new ArrayList<>(relations.getOrDefault(RbacRelationEnum.USER_TO_ROLE.getValue(), List.of())));
            user.setMenus(List.copyOf(relations.getOrDefault(RbacRelationEnum.USER_TO_MENU.getValue(), List.of())));
            return user;
        });
    }

    private Mono<Map<String, Collection<String>>> readUserRelations(String name) {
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
                .bind("name", name)
                .map((row, metadata) -> Map.entry(row.get("kind", String.class), row.get("target", String.class)))
                .all().collectMultimap(Map.Entry::getKey, Map.Entry::getValue);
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

    @Override
    public @NonNull UserDetails loadUserByUsername(@NonNull String username) throws UsernameNotFoundException {
        // Servlet AuthenticationManager 的同步接口在 R6 切换。
        return Objects.requireNonNull(readLoginDetails(username).block());
    }

    public Mono<UserDetails> readLoginDetails(String username) {
        if (CharSequenceUtil.isBlank(username)) {
            return Mono.error(() -> new UsernameNotFoundException("Account unavailable"));
        }
        return publicTransactionRunner.readOnly(() -> databaseClient.sql("""
                        SELECT id, user_name, create_time, password, mobile, email, status
                        FROM arte_rbac_user WHERE user_name = :name LIMIT 2
                        """).bind("name", username)
                .map((row, metadata) -> new UserOnlineInfo().setId(row.get("id", Long.class))
                        .setUserName(row.get("user_name", String.class)).setAccountCreatedAt(row.get("create_time", LocalDateTime.class))
                        .setPassword(row.get("password", String.class)).setMobile(row.get("mobile", String.class))
                        .setEmail(row.get("email", String.class))
                        .setDepartments(List.of()).setGroups(List.of())
                        .setStatus("1".equals(row.get("status", String.class)) ? StatusEnum.DOING : null))
                .all().collectList().filter(matches -> matches.size() == 1).map(List::getFirst)
                .filter(account -> account.getId() != null && account.getId() > 0 && account.getAccountCreatedAt() != null
                        && account.getStatus() == StatusEnum.DOING && CharSequenceUtil.isNotBlank(account.getUserName())
                        && CharSequenceUtil.isNotBlank(account.getPassword()))
                .switchIfEmpty(Mono.error(() -> new UsernameNotFoundException("Account unavailable")))
                .flatMap(account -> loadSessionPermissions(account, false)).map(JwtUserDto::new));
    }

    @Override
    public Mono<UserOnlineInfo> refreshSessionPermissions(UserOnlineInfo session) {
        Long id = session.getId();
        String name = session.getUserName();
        LocalDateTime createdAt = session.getAccountCreatedAt();
        if (id == null || id <= 0 || CharSequenceUtil.isBlank(name) || createdAt == null) return Mono.empty();
        return publicTransactionRunner.readOnly(() -> databaseClient.sql("""
                        SELECT id FROM arte_rbac_user
                        WHERE id = :id AND BINARY user_name = BINARY :name AND create_time = :createdAt AND status = :active
                        """).bind("id", id).bind("name", name).bind("createdAt", createdAt)
                .bind("active", StatusEnum.DOING.getValue().toString()).mapValue(Long.class).one()
                .flatMap(ignored -> loadSessionPermissions(session.setStatus(StatusEnum.DOING), true)));
    }

    private Mono<UserOnlineInfo> loadSessionPermissions(UserOnlineInfo account, boolean includeInheritedMenus) {
        return readUserRelations(account.getUserName()).flatMap(relations -> databaseClient.sql("""
                        SELECT DISTINCT grants.binding_type, grants.target
                        FROM arte_rbac_relation membership
                        JOIN arte_rbac_role active_role ON active_role.role_code = membership.target AND active_role.status = '1'
                        JOIN arte_rbac_relation grants
                          ON grants.source = active_role.role_code
                          AND (grants.binding_type = 'role_to_operation'
                              OR (:includeMenus = 1 AND grants.binding_type = 'role_to_menu'))
                        WHERE membership.source = :name AND membership.binding_type = 'user_to_role'
                        """).bind("name", account.getUserName()).bind("includeMenus", includeInheritedMenus ? 1 : 0)
                .map((row, metadata) -> Map.entry(row.get("binding_type", String.class), row.get("target", String.class)))
                .all().collectMultimap(Map.Entry::getKey, Map.Entry::getValue).map(inherited -> {
            var permissions = new HashSet<>(relations.getOrDefault(RbacRelationEnum.USER_TO_OPERATION.getValue(), List.of()));
            permissions.addAll(inherited.getOrDefault(RbacRelationEnum.ROLE_TO_OPERATION.getValue(), List.of()));
            var menus = new LinkedHashSet<>(relations.getOrDefault(RbacRelationEnum.USER_TO_MENU.getValue(), List.of()));
            menus.addAll(inherited.getOrDefault(RbacRelationEnum.ROLE_TO_MENU.getValue(), List.of()));
            return account.setMenuOperations(permissions).setMenus(List.copyOf(menus))
                    .setRoles(List.copyOf(relations.getOrDefault(RbacRelationEnum.USER_TO_ROLE.getValue(), List.of())));
        }));
    }

    @Override
    public Mono<Boolean> changePassword(Authentication verified, String newPassword) {
        if (verified == null || !verified.isAuthenticated() || !(verified.getPrincipal() instanceof JwtUserDto principal)) {
            return Mono.just(false);
        }
        var account = principal.userOnlineInfo();
        Long id = account.getId();
        String name = account.getUserName();
        LocalDateTime createdAt = account.getAccountCreatedAt();
        String oldHash = principal.getPassword();
        if (id == null || id <= 0 || CharSequenceUtil.isBlank(name) || createdAt == null || CharSequenceUtil.isBlank(oldHash)) {
            return Mono.just(false);
        }
        return Mono.fromCallable(() -> bCryptPasswordEncoder.encode(newPassword))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(newHash -> publicTransactionRunner.required(() -> databaseClient.sql("""
                                UPDATE arte_rbac_user
                                SET password = :newHash, update_by = :name, update_time = CURRENT_TIMESTAMP
                                WHERE id = :id AND BINARY user_name = BINARY :name AND create_time = :createdAt
                                  AND status = :active AND BINARY password = BINARY :oldHash
                                """)
                        .bind("newHash", newHash).bind("id", id).bind("name", name).bind("createdAt", createdAt)
                        .bind("active", StatusEnum.DOING.getValue().toString()).bind("oldHash", oldHash)
                        .fetch().rowsUpdated().flatMap(updated -> updated != 1 ? Mono.just(false)
                                : caches.record(publicTransactionRunner, publicOutboxStore, CacheTypeEnum.USER).thenReturn(true))));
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

    private Mono<Void> initializeAfterCommit(Long id, String name) {
        return TransactionSynchronizationManager.forCurrentTransaction().doOnNext(manager ->
                manager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public Mono<Void> afterCommit() {
                        // 使用独立订阅，避免复用已提交的事务上下文。
                        return Mono.fromRunnable(() -> Mono.defer(() -> initializeAccountDefaults(id, name)).subscribe(null,
                                failure -> log.error("用户默认配置未写入, userId={}, errorType={}",
                                        id, failure.getClass().getSimpleName())));
                    }
                })).then();
    }

    private Mono<Void> initializeAccountDefaults(Long id, String name) {
        TagTypeEnum[] types = TagTypeEnum.values();
        return publicTransactionRunner.required(() -> databaseClient.sql("""
                        SELECT id FROM arte_rbac_user WHERE id = :id AND BINARY user_name = BINARY :name FOR UPDATE
                        """).bind("id", id).bind("name", name).mapValue(Long.class).one()
                .flatMap(ignored -> Flux.range(0, types.length).concatMap(index -> databaseClient.sql("""
                                INSERT INTO arte_base_tag (name, status, order_id, create_by, update_by)
                                VALUES (:label, :status, :position, :name, :name)
                                """).bind("label", types[index].getDescription())
                        .bind("status", StatusEnum.DOING.getValue().toString())
                        .bind("position", index + 1).bind("name", name).then(), 1)
                        .then(Mono.defer(() -> rbacRelationService.replaceBindings(name, name,
                                List.of("HomePage", "Tools", "TextFormatter"), RbacRelationEnum.USER_TO_MENU)))
                        .then(Mono.defer(() -> rbacRelationService.replaceBindings(name, name,
                                List.of("tag:list", "menu:list", "website:list", "website:refresh"),
                                RbacRelationEnum.USER_TO_OPERATION)))
                        .then()));
    }
}
