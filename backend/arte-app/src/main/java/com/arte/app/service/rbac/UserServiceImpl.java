package com.arte.app.service.rbac;

import cn.hutool.core.text.CharSequenceUtil;
import com.arte.app.api.rbac.RbacRelationService;
import com.arte.app.api.rbac.PasswordChangeUnavailable;
import com.arte.app.api.rbac.UserService;
import com.arte.app.common.enums.RbacRelationEnum;
import com.arte.app.common.enums.TagTypeEnum;
import com.arte.app.config.bean.WebSecurityProperties;
import com.arte.app.platform.identity.AccountSecurityEvents;
import com.arte.app.pojo.rbac.JwtUserDto;
import com.arte.app.pojo.rbac.UserDto;
import com.arte.app.pojo.rbac.param.UserParam;
import com.arte.core.cache.CacheTypeEnum;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.enums.StatusEnum;
import com.arte.core.exception.BusinessException;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.PageView;
import com.arte.core.pojo.UserOnlineInfo;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import jakarta.annotation.Resource;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.ReactiveUserDetailsService;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * @author zhangsc
 * @since 2025/1/15 13:40
 */
@Service
public class UserServiceImpl implements UserService, ReactiveUserDetailsService {

    @Resource
    private WebSecurityProperties webSecurityProperties;

    @Resource
    private PasswordEncoder bCryptPasswordEncoder;

    @Resource
    private RbacRelationService rbacRelationService;

    @Resource
    private RbacCaches caches;

    private final R2dbcRbacUserStore store;

    @Resource
    private PublicTransactionRunner publicTransactionRunner;

    @Resource
    private PublicOutboxStore publicOutboxStore;

    @Resource
    private AccountSecurityEvents accountSecurity;

    public UserServiceImpl(DatabaseClient databaseClient) {
        this.store = new R2dbcRbacUserStore(databaseClient);
    }

    @Override
    public Mono<Boolean> addUser(String actor, UserDto user) {
        String initialPassword = webSecurityProperties.getDefaultPassword();
        if (CharSequenceUtil.isBlank(initialPassword)) {
            return Mono.error(new BusinessException(ResultCodeEnum.INITIAL_PASSWORD_NOT_CONFIGURED));
        }
        String name = user.getUserName();
        Function<String, Mono<Long>> insert = store.prepareInsert(actor, user);
        return Mono.fromCallable(() -> bCryptPasswordEncoder.encode(initialPassword))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(hash -> publicTransactionRunner.required(() -> insert.apply(hash)
                        .flatMap(written -> written != 1 ? Mono.just(false)
                                : requireAvailableLoginName(name, null).then(Mono.defer(() -> initializeAccountDefaults(name)))
                                        .then(caches.record(publicTransactionRunner, publicOutboxStore, CacheTypeEnum.USER))
                                        .thenReturn(true))));
    }

    @Override
    public Mono<Boolean> updateUser(Authentication actor, UserDto user, String operationId) {
        var session = verifiedAccount(actor);
        if (session == null) return Mono.error(new PlatformException(PlatformErrorCodeEnum.ACCESS_DENIED, operationId));
        String status = user.getStatus() == null ? null : user.getStatus().getValue().toString();
        return publicTransactionRunner.required(() -> lockSession(session)
                .switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.ACCESS_DENIED, operationId)))
                .then(accountSecurity.lock(user.getId()))
                .flatMap(target -> {
                    String nextName = user.getUserName();
                    if (nextName != null && !nextName.equals(target.name())) {
                        return renameAccount(actor, user, operationId, status, target, nextName);
                    }
                    if (status == null || status.equals(target.status())) {
                        return store.update(session.getUserName(), user, null).flatMap(this::userUpdated);
                    }
                    long epoch = target.afterStatus(status, operationId);
                    return accountSecurity.actor(actor).flatMap(subject -> store.update(session.getUserName(), user, epoch)
                            .flatMap(rows -> rows != 1 ? Mono.just(false) : accountSecurity
                                    .record(subject, "rbac.account.status.changed", operationId, target, epoch)
                                    .then(userUpdated(rows))));
                }).defaultIfEmpty(false));
    }

    private Mono<Boolean> renameAccount(Authentication actor, UserDto user, String operationId, String status,
            AccountSecurityEvents.Account target, String nextName) {
        if (CharSequenceUtil.isBlank(nextName) || nextName.length() > 32) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.INVALID_ARGUMENT, operationId));
        }
        long epoch = target.incrementEpoch(operationId);
        return accountSecurity.actor(actor).flatMap(subject -> store.sameLoginName(target.id(), nextName)
                .flatMap(sameName -> store.update(actor.getName(), user, epoch).flatMap(rows -> {
                    if (rows != 1) {
                        return Mono.just(false);
                    }
                    Mono<Void> moveName = sameName ? Mono.empty() : requireAvailableLoginName(nextName, operationId)
                            .then(Mono.defer(() -> store.retireLoginName(target.name(), target.id())));
                    Mono<Void> statusAudit = status == null || status.equals(target.status()) ? Mono.empty()
                            : Mono.defer(() -> accountSecurity.record(subject, "rbac.account.status.changed", operationId, target, epoch));
                    return moveName.then(Mono.defer(() -> store.transferUserBindings(target.name(), nextName)))
                            .then(Mono.defer(() -> accountSecurity.recordRename(subject, operationId, target, nextName, epoch)))
                            .then(statusAudit).then(Mono.defer(() -> userUpdated(rows)));
                })));
    }

    private Mono<Void> requireAvailableLoginName(String name, String operationId) {
        return store.availableLoginName(name).flatMap(available -> {
            if (available) {
                return Mono.empty();
            }
            return Mono.error(conflict(operationId == null ? java.util.UUID.randomUUID().toString() : operationId));
        });
    }

    private Mono<Boolean> userUpdated(long updated) {
        return updated != 1 ? Mono.just(false)
                : caches.record(publicTransactionRunner, publicOutboxStore, CacheTypeEnum.USER).thenReturn(true);
    }

    @Override
    public Mono<UserDto> getDisplayByName(String name) {
        if (CharSequenceUtil.isBlank(name)) {
            return Mono.empty();
        }
        return store.displayName(name).flatMap(key -> caches.read(CacheTypeEnum.USER, key, UserDto.class,
                store.display(key).flatMap(this::loadDisplayRelations)));
    }

    private Mono<UserDto> loadDisplayRelations(UserDto user) {
        return store.directRelations(user.getUserName()).map(relations -> {
            user.setMenuOperations(List.copyOf(relations.getOrDefault(RbacRelationEnum.USER_TO_OPERATION.getValue(), List.of())));
            user.setRoles(new ArrayList<>(relations.getOrDefault(RbacRelationEnum.USER_TO_ROLE.getValue(), List.of())));
            user.setMenus(List.copyOf(relations.getOrDefault(RbacRelationEnum.USER_TO_MENU.getValue(), List.of())));
            return user;
        });
    }

    @Override
    public Mono<PageView<UserDto>> selectUsers(UserParam param, boolean includeAssignment, Locale locale) {
        Mono<PageView<UserDto>> page = store.page(param, includeAssignment, locale);
        return publicTransactionRunner.readOnly(() -> page);
    }

    @Override
    public Mono<UserDetails> findByUsername(String username) {
        return readLoginDetails(username);
    }

    public Mono<UserDetails> readLoginDetails(String username) {
        if (CharSequenceUtil.isBlank(username)) {
            return Mono.error(() -> new UsernameNotFoundException("Account unavailable"));
        }
        return publicTransactionRunner.readOnly(() -> store.login(username)
                .filter(account -> hasSessionIdentity(account) && account.getStatus() == StatusEnum.DOING
                        && CharSequenceUtil.isNotBlank(account.getPassword()))
                .switchIfEmpty(Mono.error(() -> new UsernameNotFoundException("Account unavailable")))
                .flatMap(account -> loadSessionPermissions(account, false)).map(JwtUserDto::new));
    }

    @Override
    public Mono<Boolean> confirmLogin(Authentication verified) {
        if (verified == null || !verified.isAuthenticated() || !(verified.getPrincipal() instanceof JwtUserDto user)
                || !hasSessionIdentity(user.userOnlineInfo()) || CharSequenceUtil.isBlank(user.getPassword())) {
            return Mono.just(false);
        }
        return publicTransactionRunner.readOnly(() -> store.confirmLogin(user.userOnlineInfo())).hasElement();
    }

    @Override
    public Mono<UserOnlineInfo> refreshSessionPermissions(UserOnlineInfo session) {
        if (!hasSessionIdentity(session)) return Mono.empty();
        return publicTransactionRunner.readOnly(() -> store.currentSessionAccount(session.getId(), session.getUserName(),
                        session.getAccountCreatedAt(), session.getSecurityEpoch())
                .flatMap(ignored -> loadSessionPermissions(session.setStatus(StatusEnum.DOING), true)));
    }

    private static boolean hasSessionIdentity(UserOnlineInfo account) {
        return account.getId() != null && account.getId() > 0 && account.getAccountCreatedAt() != null
                && CharSequenceUtil.isNotBlank(account.getUserName()) && account.getSecurityEpoch() != null
                && account.getSecurityEpoch() >= 0;
    }

    private Mono<UserOnlineInfo> loadSessionPermissions(UserOnlineInfo account, boolean includeInheritedMenus) {
        return store.directRelations(account.getUserName()).flatMap(relations -> store.inheritedRelations(account.getUserName(), includeInheritedMenus).map(inherited -> {
            Set<String> permissions = new HashSet<>(relations.getOrDefault(RbacRelationEnum.USER_TO_OPERATION.getValue(), List.of()));
            permissions.addAll(inherited.getOrDefault(RbacRelationEnum.ROLE_TO_OPERATION.getValue(), List.of()));
            Set<String> menus = new LinkedHashSet<>(relations.getOrDefault(RbacRelationEnum.USER_TO_MENU.getValue(), List.of()));
            menus.addAll(inherited.getOrDefault(RbacRelationEnum.ROLE_TO_MENU.getValue(), List.of()));
            return account.setMenuOperations(permissions).setMenus(List.copyOf(menus))
                    .setRoles(List.copyOf(relations.getOrDefault(RbacRelationEnum.USER_TO_ROLE.getValue(), List.of())));
        }));
    }

    @Override
    public Mono<Void> changePassword(Authentication current, Authentication verified, String newPassword, String operationId) {
        var session = verifiedAccount(current);
        var account = verifiedAccount(verified);
        if (session == null || account == null || !session.getId().equals(account.getId())
                || !session.getAccountCreatedAt().equals(account.getAccountCreatedAt()) || CharSequenceUtil.isBlank(account.getPassword())) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.ACCESS_DENIED, operationId));
        }
        if (!session.getSecurityEpoch().equals(account.getSecurityEpoch())) return Mono.error(conflict(operationId));
        return Mono.defer(() -> {
            var commitMayHaveStarted = new AtomicBoolean();
            return Mono.fromCallable(() -> bCryptPasswordEncoder.encode(newPassword))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(newHash -> publicTransactionRunner.required(() -> lockSession(session)
                        .switchIfEmpty(Mono.error(() -> conflict(operationId)))
                        .then(accountSecurity.actor(current))
                        .flatMap(subject -> accountSecurity.lock(session.getId()).flatMap(target -> {
                            long epoch = target.incrementEpoch(operationId);
                            return store.updatePassword(account, newHash, epoch).flatMap(updated -> updated != 1
                                    ? Mono.error(conflict(operationId))
                                    : accountSecurity.record(subject, "rbac.account.password.changed", operationId, target, epoch)
                                            .then(userUpdated(updated)));
                        })).doOnSuccess(ignored -> commitMayHaveStarted.set(true))))
                    .onErrorMap(PasswordChangeUnavailable::isAvailabilityFailure,
                            error -> new PasswordChangeUnavailable(error, commitMayHaveStarted.get())).then();
        });
    }

    private Mono<Long> lockSession(UserOnlineInfo session) {
        return store.lockActiveAccount(session.getId(), session.getUserName(), session.getAccountCreatedAt(), session.getSecurityEpoch());
    }

    private static UserOnlineInfo verifiedAccount(Authentication authentication) {
        return authentication != null && authentication.isAuthenticated() && authentication.getPrincipal() instanceof JwtUserDto user
                && hasSessionIdentity(user.userOnlineInfo()) ? user.userOnlineInfo() : null;
    }

    private static PlatformException conflict(String operationId) {
        return new PlatformException(PlatformErrorCodeEnum.VERSION_CONFLICT, operationId);
    }

    private Mono<Void> initializeAccountDefaults(String name) {
        TagTypeEnum[] types = TagTypeEnum.values();
        return Flux.range(0, types.length)
                .concatMap(index -> store.insertDefaultTag(name, types[index].getDescription(), index + 1), 1)
                .then(initializeBindings(name, List.of("HomePage", "Tools", "TextFormatter"), RbacRelationEnum.USER_TO_MENU))
                .then(initializeBindings(name, List.of("tag:list", "menu:list", "website:list", "website:refresh"),
                        RbacRelationEnum.USER_TO_OPERATION));
    }

    private Mono<Void> initializeBindings(String name, List<String> targets, RbacRelationEnum type) {
        return Mono.defer(() -> rbacRelationService.replaceBindings(name, name, targets, type))
                .filter(Boolean::booleanValue)
                .switchIfEmpty(Mono.error(() -> new IllegalStateException("Could not initialize account " + type.getValue())))
                .then();
    }
}
