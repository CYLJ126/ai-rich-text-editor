package com.arte.ai.application.context;

import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.pojo.context.ResourceSelection;
import com.arte.ai.pojo.context.ContextRequest;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.pojo.reference.DefinitionRef;
import reactor.core.publisher.Mono;
import reactor.util.context.ContextView;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 为一次聊天资料准备提供会话归属及已核对的摘录。 */
public final class ChatMaterialPreparation {
    private final String conversationId;
    private final DefinitionRef binding;
    private final DefinitionRef capability;
    private final List<ResourceSelection> selections;
    private final long conversationVersion;
    private final ContextRequest.HistoryMode historyMode;
    private final Map<ResourceVersionRef, String> excerpts = new ConcurrentHashMap<>();
    private ExecutionContext owner;

    private ChatMaterialPreparation(String conversationId, DefinitionRef binding, DefinitionRef capability, List<ResourceSelection> selections,
                                    long conversationVersion, ContextRequest.HistoryMode historyMode) {
        this.conversationId = conversationId;
        this.binding = binding;
        this.capability = capability;
        this.selections = List.copyOf(selections);
        this.conversationVersion = conversationVersion;
        this.historyMode = historyMode;
    }

    public static <T> Mono<T> within(String conversationId, DefinitionRef binding, DefinitionRef capability,
                                     List<ResourceSelection> selections, long conversationVersion,
                                     ContextRequest.HistoryMode historyMode, Mono<T> work) {
        return Mono.defer(() -> work.contextWrite(values -> values.put(ChatMaterialPreparation.class,
                new ChatMaterialPreparation(conversationId, binding, capability, selections, conversationVersion, historyMode))));
    }

    public static ChatMaterialPreparation current(ContextView context) {
        return context.getOrDefault(ChatMaterialPreparation.class, null);
    }

    public String conversationId() {
        return conversationId;
    }

    public DefinitionRef binding() {
        return binding;
    }

    public DefinitionRef capability() {
        return capability;
    }

    public List<ResourceSelection> selections() {
        return selections;
    }

    public long conversationVersion() {
        return conversationVersion;
    }

    public boolean usesHistory() {
        return historyMode == ContextRequest.HistoryMode.DEFAULT;
    }

    public synchronized void remember(ExecutionContext context, List<ResourceVersionRef> refs, List<String> texts) {
        if (owner == null) owner = context;
        if (!owner.equals(context) || refs.size() != texts.size()) throw new IllegalArgumentException("Invalid prepared excerpts");
        for (int i = 0; i < refs.size(); i++) excerpts.put(refs.get(i), texts.get(i));
    }

    public synchronized List<String> find(ExecutionContext context, List<ResourceVersionRef> refs) {
        if (!context.equals(owner) || !refs.stream().allMatch(excerpts::containsKey)) return List.of();
        return refs.stream().map(excerpts::get).toList();
    }
}
