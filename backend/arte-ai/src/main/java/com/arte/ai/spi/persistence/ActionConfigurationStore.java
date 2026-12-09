package com.arte.ai.spi.persistence;

import com.arte.ai.api.entry.ActionConfigurations.Receipt;
import com.arte.ai.api.entry.ActionConfigurations.Revision;
import com.arte.ai.api.entry.ActionConfigurations.RevisionRef;
import com.arte.core.pojo.reference.DefinitionRef;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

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

    record ActiveConfiguration(State state, Revision revision) {
        public static final ActiveConfiguration EMPTY = new ActiveConfiguration(State.EMPTY, null);
    }

    record Command(String digest, Receipt receipt) {}

    Mono<State> state(String id);

    Mono<Map<String, ActiveConfiguration>> activeConfigurations(Map<String, DefinitionRef> definitionsById);

    Mono<State> lock(String id);

    Mono<List<History>> history(String id, String entryId, Long before, int limit);

    Mono<Long> latestRevision(String id, String presetId);

    Mono<Revision> revision(String id, String entryId, RevisionRef ref);

    Mono<Void> append(String id, long version, Revision revision);

    Mono<Void> update(String id, State state);

    Mono<Command> command(String id, String key);

    Mono<Void> record(String id, String digest, Receipt receipt);
}
