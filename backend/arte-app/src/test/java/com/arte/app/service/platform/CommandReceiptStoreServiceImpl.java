package com.arte.app.service.platform;

import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.mapper.PlatformCommandQueries;
import com.arte.app.platform.persistence.entity.PlatformCommandFixtureRow;
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.StoredCommandReceipt;
import com.arte.core.spi.platform.CommandReceiptStore;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import com.arte.core.utils.platform.PlatformTimePrecision;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.boot.test.context.TestComponent;

import java.util.Objects;
import java.util.Optional;

/**
 * 完整命令身份幂等回执服务
 * <p>
 * 业务侧通过 core SPI 调用，数据库写入参与原物理库事务。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/10 16:28 ✾
 */
@TestComponent
@Service("commandReceiptStoreService")
@ConditionalOnProperty(prefix = "arte.platform.persistence", name = "enabled", havingValue = "true")
public class CommandReceiptStoreServiceImpl extends PlatformStoreSupport<PlatformCommandQueries, PlatformCommandFixtureRow> implements CommandReceiptStore {

    private final PlatformJson json;

    public CommandReceiptStoreServiceImpl(
            @Qualifier("platformCommandQueries") PlatformCommandQueries mapper,
            @Qualifier("platformTransactionRunner") JdbcTransactionRunner tx,
            @Qualifier("platformJson") PlatformJson json) {
        super(mapper, tx);
        this.json = Objects.requireNonNull(json);
    }

    @Override
    public Optional<StoredCommandReceipt> find(CommandIdentity identity) {
        return find(identity, false);
    }

    @Override
    public Optional<StoredCommandReceipt> findCurrent(CommandIdentity identity) {
        tx.requireActive();
        return find(identity, true);
    }

    private Optional<StoredCommandReceipt> find(CommandIdentity identity, boolean current) {
        Optional<StoredCommandReceipt> found = one(() -> baseMapper.selectIdentity(PlatformJson.commandIdentityDigest(identity), current), json::readCommandReceipt);
        found.ifPresent(value -> {
            if (!value.identity().equals(identity))
                throw new IllegalStateException("Command identity digest collision");
        });
        return found;
    }

    @Override
    public Optional<StoredCommandReceipt> findByOperationId(String id) {
        return one(() -> baseMapper.selectById(id), json::readCommandReceipt);
    }

    @Override
    public boolean insertIfAbsent(StoredCommandReceipt value) {
        // 新回执必须已在领域生成边界规范化；读取和重放历史回执保留原始精度。
        PlatformTimePrecision.requireMicros(value.receipt().acceptedAt());
        if (value.receipt().completedAt() != null) {
            PlatformTimePrecision.requireMicros(value.receipt().completedAt());
        }
        boolean inserted = insertRecord(() -> baseMapper.insert(PlatformCommandFixtureRow.from(json.commandReceiptRow(value))));
        if (!inserted) {
            findCurrent(value.identity());
            Optional<StoredCommandReceipt> byId = findByOperationId(value.receipt().operationId());
            if (byId.isPresent() && !byId.get().identity().equals(value.identity())) {
                throw new IllegalStateException("Operation ID conflict");
            }
        }
        return inserted;
    }

    @Override
    public boolean replace(StoredCommandReceipt value, long expected) {
        next(value.version(), expected);
        json.validate(value);
        Optional<StoredCommandReceipt> current = findCurrent(value.identity());
        if (current.isEmpty() || current.get().version() != expected) {
            return false;
        }
        StoredCommandReceipt old = current.get();
        if (!old.receipt().acceptedAt().equals(value.receipt().acceptedAt())
                || !old.receipt().operationId().equals(value.receipt().operationId())
                || !old.requestDigest().equals(value.requestDigest()) || !old.resultSchema().equals(value.resultSchema())) {
            throw new IllegalArgumentException("Immutable command identity changed");
        }
        return updateRecord(() -> baseMapper.replaceCas(json.commandReceiptRow(value), expected));
    }
}
