package com.arte.app.platform.identity;

import com.arte.ai.common.execution.ExecutionPrincipal;
import com.arte.app.pojo.rbac.JwtUserDto;
import com.arte.core.enums.StatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.enums.platform.PrincipalStatusEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.PrincipalIdentity;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.spi.platform.PublicTransactionRunner;
import io.r2dbc.spi.Row;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Function;

/**
 * 使用当前事务的账户锁和稳定主体关联复核既有登录会话。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 15:06 ✾
 */
@Component
public final class R2dbcRbacIdentityService {
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final Clock clock;

    private static final String ACCOUNT_SELECT = "SELECT id, user_name, status, create_time FROM arte_rbac_user WHERE id = :id";
    private static final String BINDING_SELECT = """
            SELECT subject_id, provider, external_user_id, external_created_at, created_at, retired_at, version
            FROM arte_platform_principal_identity WHERE provider = :provider
            """;
    private static final String ACTOR_SELECT = """
            SELECT a.id, a.user_name, a.status, a.create_time,
                   i.subject_id, i.provider, i.external_user_id, i.external_created_at, i.created_at, i.retired_at, i.version
            FROM arte_platform_principal_identity i
            JOIN arte_rbac_user a ON a.id = CAST(i.external_user_id AS SIGNED)
            """;

    public R2dbcRbacIdentityService(DatabaseClient database, PublicTransactionRunner transactions) {
        this.database = database;
        this.transactions = transactions;
        this.clock = Clock.systemUTC();
    }

    public Mono<CurrentActor> requireCurrentActor(Authentication authentication) {
        return withSnapshot(authentication, snapshot -> transactions.requireWritable().then(authenticatedAccount(snapshot, true))
                .flatMap(account -> resolveLocked(account, null)));
    }

    /** 在当前事务快照内复核登录账户和稳定主体。尚未建立绑定时返回空。 */
    public Mono<CurrentActor> findCurrentActorInSnapshot(Authentication authentication) {
        return withSnapshot(authentication, snapshot -> transactions.requireActive()
                .then(authenticatedAccount(snapshot, false))
                .flatMap(account -> accountBinding(account.id(), false).map(binding -> {
                    RbacIdentityRules.validateBinding(binding, account);
                    return actor(binding.identity(), account);
                })));
    }

    /** 在已授权的邀请查询后精确匹配启用账户，并取得或建立其稳定主体。 */
    public Mono<Principal> findInvitationPrincipal(String name) {
        return resolveAuthenticatedName(name).map(current -> current.actor().principal());
    }

    public Mono<CurrentActor> resolveAuthenticatedName(String name) {
        return transactions.requireWritable().then(account(name, true))
                .flatMap(account -> resolveLocked(account, null))
                .filter(current -> current.actor().principal().status() == PrincipalStatusEnum.ACTIVE);
    }

    public Mono<CurrentActor> findAuthenticatedActorInSnapshot(String name) {
        return transactions.requireActive().then(database.sql("""
                        SELECT a.id, a.user_name, a.status, a.create_time,
                               i.subject_id, i.provider, i.external_user_id, i.external_created_at, i.created_at, i.retired_at, i.version
                        FROM arte_rbac_user a JOIN arte_platform_principal_identity i
                          ON i.provider = :provider
                         AND i.external_user_id = CAST(a.id AS CHAR CHARACTER SET ascii) COLLATE ascii_bin
                        WHERE a.user_name = :name
                        """).bind("provider", RbacIdentityRules.PROVIDER).bind("name", name)
                .map((row, metadata) -> {
                    var account = account(row);
                    if (!account.active() || !account.name().equals(name)) return Optional.<CurrentActor>empty();
                    var binding = accountBinding(row);
                    RbacIdentityRules.validateBinding(binding, account);
                    return Optional.of(actor(binding.identity(), account));
                }).one()).flatMap(Mono::justOrEmpty)
                .filter(current -> current.actor().principal().status() == PrincipalStatusEnum.ACTIVE);
    }

    private Mono<RbacIdentityRules.Account> account(String name, boolean lock) {
        return database.sql("""
                        SELECT id, user_name, status, create_time FROM arte_rbac_user WHERE user_name = :name
                        """ + (lock ? " FOR UPDATE" : "")).bind("name", name).map((row, metadata) -> account(row)).one()
                .filter(account -> account.active() && account.name().equals(name));
    }

    public Mono<PairedActor> requireCurrentActor(Authentication authentication, String relatedSubject) {
        return requireCurrentActor(authentication, ignored -> Mono.just(relatedSubject));
    }

    public Mono<PairedActor> requireCurrentActor(Authentication authentication, Function<String, Mono<String>> relatedLookup) {
        return withSnapshot(authentication, snapshot -> observedSubject(snapshot)
                .flatMap(subject -> relatedLookup.apply(subject).flatMap(relatedSubject -> {
                    // 先根据稳定主体顺序规划，取得账户锁后复核绑定，避免并发门控交叉等待。
                    var actor = authenticatedAccount(snapshot, true).flatMap(account -> resolveLocked(account, subject));
                    if (subject.equals(relatedSubject)) {
                        return actor.map(current -> new PairedActor(current, relatedSubject, Optional.of(current.actor().principal())));
                    }
                    var related = lockRelated(relatedSubject).singleOptional();
                    return subject.compareTo(relatedSubject) < 0
                            ? actor.flatMap(current -> related.map(principal -> new PairedActor(current, relatedSubject, principal)))
                            : related.flatMap(principal -> actor.map(current -> new PairedActor(current, relatedSubject, principal)));
                })));
    }

    public Mono<ActorAndSubjects> requireCurrentActorAndLockSubjects(Authentication authentication, Collection<String> related) {
        List<String> ordered = related.stream().distinct().sorted().toList();
        return withSnapshot(authentication, snapshot -> observedSubject(snapshot).flatMap(subject ->
                lockRelatedSubjects(ordered.stream().filter(value -> value.compareTo(subject) < 0).toList()).flatMap(before ->
                        authenticatedAccount(snapshot, true).flatMap(account -> resolveLocked(account, subject)).flatMap(actor ->
                                lockRelatedSubjects(ordered.stream().filter(value -> value.compareTo(subject) > 0).toList()).map(after -> {
                                    var principals = new HashMap<>(before);
                                    principals.put(subject, actor.actor().principal());
                                    principals.putAll(after);
                                    return new ActorAndSubjects(actor, Map.copyOf(principals));
                                })))));
    }

    private Mono<String> observedSubject(Authentication snapshot) {
        return transactions.requireWritable().then(authenticatedAccount(snapshot, false))
                .flatMap(account -> accountBinding(account.id(), false).map(binding -> binding.identity().subjectId())
                        .switchIfEmpty(Mono.fromSupplier(() -> UUID.randomUUID().toString())));
    }

    private Mono<Map<String, Principal>> lockRelatedSubjects(List<String> subjects) {
        return Flux.fromIterable(subjects).concatMap(this::lockRelated, 1).collectMap(Principal::subjectId);
    }

    /** 后台任务按稳定主体顺序锁定已绑定的账户。 */
    public Mono<Map<String, Principal>> lockCurrentSubjects(Collection<String> subjects) {
        return transactions.requireWritable()
                .then(Mono.defer(() -> lockRelatedSubjects(subjects.stream().distinct().sorted().toList())));
    }

    private <T> Mono<T> withSnapshot(Authentication authentication, Function<Authentication, Mono<T>> work) {
        final Authentication snapshot;
        try {
            snapshot = RbacIdentityRules.capture(authentication);
        } catch (PlatformException rejected) {
            return Mono.error(rejected);
        }
        return work.apply(snapshot);
    }

    private Mono<RbacIdentityRules.Account> authenticatedAccount(Authentication snapshot, boolean lock) {
        var online = ((JwtUserDto) snapshot.getPrincipal()).userOnlineInfo();
        return account(online.getId(), lock)
                .filter(account -> account.active() && account.name().equals(snapshot.getName())
                        && account.createdAt().equals(online.getAccountCreatedAt()))
                .switchIfEmpty(Mono.error(() -> RbacIdentityRules.failure(PlatformErrorCodeEnum.UNAUTHENTICATED)));
    }

    private Mono<RbacIdentityRules.Account> account(long id, boolean lock) {
        return database.sql(ACCOUNT_SELECT + (lock ? " FOR UPDATE" : "")).bind("id", id)
                .map((row, metadata) -> account(row)).one();
    }

    private static RbacIdentityRules.Account account(Row row) {
        return new RbacIdentityRules.Account(row.get("id", Long.class), row.get("user_name", String.class),
                StatusEnum.DOING.getValue().toString().equals(row.get("status", String.class)) ? StatusEnum.DOING : null,
                row.get("create_time", LocalDateTime.class));
    }

    private Mono<RbacIdentityRules.AccountBinding> accountBinding(long id, boolean lock) {
        return database.sql(BINDING_SELECT + " AND external_user_id = :accountId" + (lock ? " FOR UPDATE" : ""))
                .bind("provider", RbacIdentityRules.PROVIDER)
                .bind("accountId", Long.toString(id))
                .map((row, metadata) -> accountBinding(row))
                .one();
    }

    private static RbacIdentityRules.AccountBinding accountBinding(Row row) {
        return new RbacIdentityRules.AccountBinding(
                new PrincipalIdentity(row.get("subject_id", String.class), row.get("provider", String.class),
                        row.get("external_user_id", String.class), row.get("created_at", Instant.class),
                        row.get("retired_at", Instant.class), row.get("version", Long.class)),
                row.get("external_created_at", LocalDateTime.class));
    }

    private Mono<CurrentActor> resolveLocked(RbacIdentityRules.Account account, String expectedSubject) {
        return accountBinding(account.id(), true).map(binding -> {
                    RbacIdentityRules.validateBinding(binding, account);
                    if (expectedSubject != null && !expectedSubject.equals(binding.identity().subjectId())) {
                        throw RbacIdentityRules.failure(PlatformErrorCodeEnum.IDENTITY_CONFLICT);
                    }
                    return actor(binding.identity(), account);
                })
                .switchIfEmpty(Mono.defer(() -> bindLocked(account, expectedSubject)));
    }

    private Mono<Principal> lockRelated(String subject) {
        return boundAccount(subject, null, true, (binding, account) -> RbacIdentityRules.principal(binding.identity(), account));
    }

    public Mono<Principal> requireCurrentExecutionPrincipal(ExecutionPrincipal expected) {
        return transactions.requireWritable().then(Mono.defer(() -> expected.kind() == ExecutionPrincipal.Kind.USER
                        ? boundAccount(expected.subjectId(), expected.subjectName(), true, (binding, account) ->
                        RbacIdentityRules.principal(binding.identity(), account)) : Mono.empty()))
                .filter(principal -> expected.sameIdentityAs(principal) && principal.status() == PrincipalStatusEnum.ACTIVE)
                .switchIfEmpty(Mono.error(() -> new AccessDeniedException("Execution principal is no longer active")));
    }

    /** 以稳定主体锁定已绑定的启用账户，返回锁内读取的名称供当前审批资格校验。 */
    public Mono<CurrentActor> requireCurrentExecutionActor(String subject) {
        return transactions.requireWritable().then(boundAccount(subject, null, true, (binding, account) -> actor(binding.identity(), account)))
                .switchIfEmpty(Mono.error(() -> new AccessDeniedException("Execution actor is no longer active")));
    }

    /** 读取已由当前写事务锁定的执行账号的安全代次。 */
    public Mono<Long> currentSecurityEpoch(CurrentActor current) {
        return transactions.requireWritable().then(database.sql("""
                        SELECT a.security_epoch FROM arte_platform_principal_identity i
                        JOIN arte_rbac_user a ON a.id = CAST(i.external_user_id AS SIGNED)
                        WHERE i.provider=:provider AND i.subject_id=:subject AND a.user_name=:name
                        FOR UPDATE OF a
                        """).bind("provider", RbacIdentityRules.PROVIDER)
                .bind("subject", current.actor().principal().subjectId()).bind("name", current.accountName())
                .mapValue(Long.class).one()
                .switchIfEmpty(Mono.error(() -> new AccessDeniedException("Execution actor is no longer active"))));
    }

    public Mono<String> displayName(String subject) {
        return transactions.requireActive().then(boundAccount(subject, null, false, (binding, account) ->
                        RbacIdentityRules.principal(binding.identity(), account).status() == PrincipalStatusEnum.ACTIVE
                                ? Optional.of(account.name()) : Optional.<String>empty()))
                .flatMap(Mono::justOrEmpty);
    }

    /** 在调用方快照内取得启用主体的当前账户，不创建绑定。 */
    public Mono<CurrentActor> findExecutionActorInSnapshot(String subject) {
        return transactions.requireActive()
                .then(boundAccount(subject, null, false, (binding, account) -> actor(binding.identity(), account)))
                .filter(current -> current.actor().principal().status() == PrincipalStatusEnum.ACTIVE);
    }

    /** 在调用方的快照复核执行主体的类型、稳定标识与启用状态。 */
    public Mono<Principal> requireExecutionPrincipalInSnapshot(ExecutionPrincipal expected) {
        return findExecutionActorInSnapshot(expected.subjectId()).map(current -> current.actor().principal())
                .filter(expected::sameIdentityAs).switchIfEmpty(Mono.error(() -> new AccessDeniedException("Execution principal is no longer active")));
    }

    private <T> Mono<T> boundAccount(String subject, String accountName, boolean lock,
                                     java.util.function.BiFunction<RbacIdentityRules.AccountBinding, RbacIdentityRules.Account, T> map) {
        if (!lock) {
            return database.sql(ACTOR_SELECT + " WHERE i.subject_id = :subject AND i.provider = :provider")
                    .bind("subject", subject).bind("provider", RbacIdentityRules.PROVIDER)
                    .map((row, metadata) -> {
                        var account = account(row);
                        var binding = accountBinding(row);
                        RbacIdentityRules.validateBinding(binding, account);
                        if (!subject.equals(binding.identity().subjectId())) throw RbacIdentityRules.failure(PlatformErrorCodeEnum.IDENTITY_CONFLICT);
                        return map.apply(binding, account);
                    }).one();
        }
        // 通过稳定主体定位账户，只按主键锁账户，之后仍按原有顺序锁定并核对稳定绑定。
        return database.sql("""
                        SELECT a.id, a.user_name, a.status, a.create_time
                        FROM arte_platform_principal_identity i
                        JOIN arte_rbac_user a FORCE INDEX (PRIMARY) ON a.id = CAST(i.external_user_id AS SIGNED)
                        WHERE i.subject_id = :subject AND i.provider = :provider
                        FOR UPDATE OF a
                        """).bind("subject", subject).bind("provider", RbacIdentityRules.PROVIDER)
                .map((row, metadata) -> account(row)).one()
                .filter(account -> accountName == null || accountName.equals(account.name()))
                .flatMap(account -> accountBinding(account.id(), true).map(binding -> {
                    RbacIdentityRules.validateBinding(binding, account);
                    if (!subject.equals(binding.identity().subjectId())) {
                        throw RbacIdentityRules.failure(PlatformErrorCodeEnum.IDENTITY_CONFLICT);
                    }
                    return map.apply(binding, account);
                }));
    }

    private Mono<CurrentActor> bindLocked(RbacIdentityRules.Account account, String expectedSubject) {
        String subject = expectedSubject == null ? UUID.randomUUID().toString() : expectedSubject;
        var identity = new PrincipalIdentity(subject, RbacIdentityRules.PROVIDER,
                Long.toString(account.id()), clock.instant(), null, 0);
        return database.sql("""
                        INSERT INTO arte_platform_principal_identity
                            (subject_id, provider, external_user_id, external_created_at, created_at, retired_at, version)
                        VALUES (:subject, :provider, :accountId, :birth, :created, NULL, 0)
                        """)
                .bind("subject", identity.subjectId()).bind("provider", identity.provider())
                .bind("accountId", identity.externalUserId()).bind("birth", account.createdAt())
                .bind("created", identity.createdAt()).fetch().rowsUpdated()
                .filter(changed -> changed == 1)
                .switchIfEmpty(Mono.error(() -> RbacIdentityRules.failure(PlatformErrorCodeEnum.IDENTITY_CONFLICT)))
                .onErrorMap(DuplicateKeyException.class,
                        failure -> RbacIdentityRules.failure(PlatformErrorCodeEnum.IDENTITY_CONFLICT))
                .map(changed -> actor(identity, account));
    }

    private CurrentActor actor(PrincipalIdentity identity, RbacIdentityRules.Account account) {
        var principal = RbacIdentityRules.principal(identity, account);
        if (principal.status() != PrincipalStatusEnum.ACTIVE) {
            throw RbacIdentityRules.failure(PlatformErrorCodeEnum.UNAUTHENTICATED);
        }
        return new CurrentActor(new TrustedActor(principal, clock.instant()), account.name());
    }

    /**
     * 已在本事务复核的主体和当前 RBAC 账号名。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 15:06 ✾
     */
    public record CurrentActor(TrustedActor actor, String accountName) {
    }

    /**
     * 按稳定主体顺序锁定当前操作者及关联账户。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 17:01 ✾
     */
    public record PairedActor(CurrentActor current, String relatedSubject, Optional<Principal> related) {
    }

    /**
     * 已按稳定标识顺序锁定的当前操作者和关联主体。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 13:40 ✾
     */
    public record ActorAndSubjects(CurrentActor actor, Map<String, Principal> principals) {
    }
}
