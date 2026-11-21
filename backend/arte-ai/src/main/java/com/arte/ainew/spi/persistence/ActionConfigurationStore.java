package com.arte.ainew.spi.persistence;

import com.arte.ainew.api.entry.ActionConfigurations.Receipt;
import com.arte.ainew.api.entry.ActionConfigurations.Revision;
import com.arte.ainew.api.entry.ActionConfigurations.RevisionRef;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * 个人动作配置、不可变修订和幂等回执。同一配置的写入在调用方持锁事务内执行。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 19:39 ✾
 */
public interface ActionConfigurationStore {
    record State(long version, RevisionRef active, String definitionVersion, boolean enabled) {
        public static final State EMPTY = new State(0, null, null, true);
    }

    record History(long position, Revision revision) {}

    record Command(String digest, Receipt receipt) {}

    Mono<State> state(String id);

    Mono<State> lock(String id);

    Mono<List<History>> history(String id, String entryId, Long before, int limit);

    Mono<Long> latestRevision(String id, String presetId);

    Mono<Revision> revision(String id, String entryId, RevisionRef ref);

    Mono<Void> append(String id, long version, Revision revision);

    Mono<Void> update(String id, State state);

    Mono<Command> command(String id, String key);

    Mono<Void> record(String id, String digest, Receipt receipt);
}
