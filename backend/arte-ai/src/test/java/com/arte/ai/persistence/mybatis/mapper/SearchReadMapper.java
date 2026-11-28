package com.arte.ai.persistence.mybatis.mapper;

import org.apache.ibatis.annotations.Param;

import java.util.List;

public interface SearchReadMapper {

    record ConversationRow(String idKey, String snapshot, String title, Boolean active) {
    }

    List<ConversationRow> conversations(@Param("owner") String owner, @Param("keys") List<String> keys);

    List<String> turns(@Param("conversations") List<String> conversations, @Param("keys") List<String> keys);

    List<String> invocations(@Param("owner") String owner, @Param("keys") List<String> keys);

    String target(@Param("conversation") String conversation, @Param("key") String key);

    List<String> range(@Param("conversation") String conversation, @Param("after") long after, @Param("backward") boolean backward, @Param("size") int size);

    long exists(@Param("conversation") String conversation, @Param("after") long after, @Param("backward") boolean backward);

    record Run(String runKey, String ownerKey, String stateDigest, String stateSnapshot, long version) {
    }

    record Chat(String runKey, String conversationId, String turnId, String finalInvocationId) {
    }

    record ResultBatchRow(String idKey, String ownerKey, String invocationKey, String attemptKey,
                                 String resultType,
                                 int schemaVersion, int partial, String payloadDigest, String workspaceSnapshot) {
        public PayloadRow payload() {
            return new PayloadRow(ownerKey, invocationKey, attemptKey, resultType,
                    schemaVersion, partial, payloadDigest, workspaceSnapshot);
        }
    }

    record PayloadRow(String ownerKey, String invocationKey, String attemptKey, String resultType,
                             int schemaVersion, int partial, String payloadDigest, String workspaceSnapshot) { }

    PayloadRow result(@Param("idKey") String idKey);

    List<ResultBatchRow> results(@Param("ownerKey") String owner, @Param("keys") List<String> keys);

    Run findRun(@Param("run") String run);

    List<Run> findRuns(@Param("runs") List<String> runs);

    Chat chat(@Param("run") String run);

    List<Chat> chats(@Param("runs") List<String> runs);
}
