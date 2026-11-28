package com.arte.app.service.platform;

import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.mapper.PlatformOutboxQueries;
import com.arte.app.pojo.platform.PlatformOutboxDto;
import com.arte.core.pojo.platform.PublicEvent;
import com.arte.core.spi.platform.JdbcOutboxStore;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import com.arte.core.utils.platform.PlatformTimePrecision;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.boot.test.context.TestComponent;

import java.util.Objects;

/**
 * 事务事件发件箱服务
 * <p>
 * 尚未迁移的 JDBC 命令在原物理库事务内追加事件。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/10 16:28 ✾
 */
@TestComponent
@Service("publicOutboxStoreService")
@ConditionalOnProperty(prefix = "arte.platform.persistence", name = "enabled", havingValue = "true")
public class PublicOutboxStoreServiceImpl extends PlatformStoreSupport<PlatformOutboxQueries, PlatformOutboxDto> implements JdbcOutboxStore {

    private final PlatformJson json;

    public PublicOutboxStoreServiceImpl(
            @Qualifier("platformOutboxQueries") PlatformOutboxQueries mapper,
            @Qualifier("platformTransactionRunner") JdbcTransactionRunner tx,
            @Qualifier("platformJson") PlatformJson json) {
        super(mapper, tx);
        this.json = Objects.requireNonNull(json);
    }

    @Override
    public void append(PublicEvent event) {
        tx.requireActive();
        try {
            PlatformTimePrecision.requireMicros(event.occurredAt());
            var row = new PlatformOutboxDto();
            row.setId(event.id());
            row.setEventType(event.eventType());
            row.setEvent(json.write(event));
            row.setOccurredSec(event.occurredAt().getEpochSecond());
            row.setOccurredNano(event.occurredAt().getNano());
            if (!insertRecord(() -> baseMapper.insertEvent(row))) {
                var existing = Objects.requireNonNull(baseMapper.selectCurrent(event.id()));
                var winner = json.read(existing.getEvent(), PublicEvent.class);
                if (!winner.equals(event)) throw new IllegalStateException("Outbox event ID conflict");
            }
        } catch (RuntimeException | Error failure) {
            tx.markRollbackOnly();
            throw failure;
        }
    }
}
