package com.arte.app.platform.identity;

import com.arte.app.pojo.rbac.UserDto;
import com.arte.core.enums.StatusEnum;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 从同一物理数据源读取账号事实和当前事务中的账号锁。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/10 13:35 ✾
 */
public class RbacAccountReader {

    private final DataSource dataSource;
    private final AccountQueries users;

    public RbacAccountReader(@Qualifier("appDataSource") DataSource dataSource, @Qualifier("identityAccountQueries") AccountQueries users) {
        this.dataSource = dataSource;
        this.users = users;
    }

    public interface AccountQueries {
        List<UserDto> selectIdentityByName(String name);

        List<UserDto> selectIdentityById(long id);

        List<UserDto> selectCurrentIdentityById(long id);
    }

    public record Account(long id, String name, StatusEnum status, LocalDateTime createdAt) {
        public boolean active() {
            return StatusEnum.isNormal(status);
        }
    }

    public Optional<Account> findByName(String name) {
        if (name == null || name.isBlank()) return Optional.empty();
        return read(new ReadKey(false, name), () -> account(users.selectIdentityByName(name)));
    }

    public Optional<Account> findById(Long id) {
        if (id == null || id <= 0) return Optional.empty();
        return read(new ReadKey(false, id), () -> account(users.selectIdentityById(id)));
    }

    /**
     * 锁定读，参与调用方绑定到同一物理 DataSource 的事务，不能降级为普通快照读。
     */
    public Optional<Account> findCurrentById(long id) {
        requireTransaction();
        return read(new ReadKey(true, id), () -> account(users.selectCurrentIdentityById(id)));
    }

    /**
     * 同一授权检查内复用原始账户事实；不同读模式及不同账户互不混用。
     */
    private record ReadKey(boolean current, Object account) {
    }

    private Optional<Account> read(ReadKey key, Supplier<Optional<Account>> load) {
        var result = RbacAuthorizationReads.read(dataSource, this, key, load);
        result.ifPresent(value -> {
            RbacAuthorizationReads.remember(dataSource, this, new ReadKey(key.current(), value.id()), result);
        });
        return result;
    }

    <T> T duringAuthorization(Supplier<T> work) {
        return RbacAuthorizationReads.during(dataSource, work);
    }

    public void requireTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(dataSource)) {
            throw new IllegalStateException("Identity requires a transaction on appDataSource");
        }
    }

    private Optional<Account> account(List<UserDto> rows) {
        if (rows.size() > 1) throw new IllegalStateException("Ambiguous RBAC account");
        return rows.stream().findFirst().map(user -> new Account(user.getId(), user.getUserName(),
                user.getStatus(), user.getCreateTime()));
    }
}
