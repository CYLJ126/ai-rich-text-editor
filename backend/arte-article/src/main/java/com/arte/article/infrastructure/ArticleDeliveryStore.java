package com.arte.article.infrastructure;

import com.arte.article.contract.ArticleCollaboration.Binary;
import com.arte.article.contract.ArticleCollaboration.Delivery;
import com.arte.article.contract.ArticleCollaboration.DeliveryKind;
import com.arte.article.contract.ArticleCollaboration.DeliveryMode;
import com.arte.article.contract.ArticleOrganization.Container;
import com.arte.article.contract.ArticleSearch.Kind;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.spi.ArticleDeliveryPolicy.Rule;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.access.ResourceType;
import com.arte.core.pojo.platform.Scope;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static com.arte.article.infrastructure.ArticleCollaborationStore.*;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;

/**
 * 保存文章发布、分享链接和交付快照。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 12:50 ✾
 */
public final class ArticleDeliveryStore {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final RowMapper<Row> ROW = (row, index) -> {
        Scope scope = new Scope(row.getString("tenant_id"), row.getString("workspace_id"));
        Container source = new Container(scope, new ResourceRef(scope.tenantId(),
                new ResourceType(row.getString("source_kind")), row.getString("source_id")));
        return new Row(new Delivery(row.getString("id"), source, DeliveryKind.valueOf(row.getString("kind")),
                DeliveryMode.valueOf(row.getString("mode")), row.getString("state"), row.getLong("version"),
                row.getLong("content_generation"), time(row, "expires_at"), row.getString("label"),
                time(row, "updated_at"), null, List.of(), false, row.getBoolean("allow_copy")), row.getLong("mode_epoch"), row.getLong("credential_generation"),
                row.getString("secret_digest"), row.getString("owner_id"), row.getString("follow_actor"));
    };
    private static final RowMapper<Item> ITEM = (row, index) -> new Item(row.getString("article_id"),
            row.getLong("revision_no"), row.getObject("relation_generation", Long.class), row.getBoolean("revoked"));
    private static final RowMapper<Candidate> CANDIDATE = (row, index) -> new Candidate(row.getString("delivery_id"),
            row.getLong("mode_epoch"), row.getLong("revision_no"), row.getString("state"));
    private final JdbcTemplate jdbc;
    private final ArticleSearchStore search;

    public ArticleDeliveryStore(ArticlePersistenceContext context) {
        this(context, null);
    }

    public ArticleDeliveryStore(ArticlePersistenceContext context, ArticleSearchStore search) {
        jdbc = new JdbcTemplate(context.dataSource());
        this.search = search;
    }

    /**
     * 交付配置及其受众和凭据代次。
     *
     * @param view                 当前记录对调用方可见的业务信息
     * @param epoch                交付状态变更代次
     * @param credentialGeneration 分享密钥及会话的凭据代次
     * @param secretDigest         用于校验分享密钥的摘要
     * @param owner                交付记录的创建主体
     * @param follower             启用跟随时用于复核权限的主体
     */
    public record Row(Delivery view, long epoch, long credentialGeneration, String secretDigest, String owner,
                      String follower) {
    }

    /**
     * 固定交付快照中选入的一篇文章。
     *
     * @param articleId          文章标识
     * @param revisionNo         文章正文修订号
     * @param relationGeneration 文章成员关系的代次
     * @param revoked            是否已撤回或撤销
     */
    public record Item(String articleId, long revisionNo, Long relationGeneration, boolean revoked) {
    }

    /**
     * 等待更新到最新修订的交付候选。
     *
     * @param deliveryId 发布或分享记录标识
     * @param epoch 生成候选时的交付状态代次
     * @param revisionNo 文章正文修订号
     * @param state 当前处理状态
     */
    public record Candidate(String deliveryId, long epoch, long revisionNo, String state) {
    }

    /**
     * 凭分享密钥建立的交付阅读会话。
     *
     * @param deliveryId 发布或分享记录标识
     * @param credentialGeneration 分享密钥及会话的凭据代次
     * @param expiresAt 到期时间
     */
    public record Session(String deliveryId, long credentialGeneration, Instant expiresAt) {
    }

    public Optional<Rule> policy(Scope scope, boolean tenant, boolean current) {
        return jdbc.query("SELECT rules_json FROM arte_article_delivery_policy WHERE policy_kind=? AND tenant_id=? AND workspace_id=?"
                        + lock(current), (row, index) -> JSON.readValue(row.getString(1), Rule.class),
                tenant ? "TENANT" : "WORKSPACE", scope.tenantId(), tenant ? "" : scope.workspaceId()).stream().findFirst();
    }

    public boolean setPolicy(Scope scope, boolean tenant, long expected, Rule rule, boolean exists) {
        String kind = tenant ? "TENANT" : "WORKSPACE";
        String workspace = tenant ? "" : scope.workspaceId();
        String json = JSON.writeValueAsString(rule);
        if (!exists) {
            return jdbc.update("INSERT INTO arte_article_delivery_policy(policy_kind,tenant_id,workspace_id,version,rules_json) VALUES(?,?,?,?,?)",
                    kind, scope.tenantId(), workspace, rule.version(), json) == 1;
        }
        return jdbc.update("UPDATE arte_article_delivery_policy SET version=?,rules_json=? WHERE policy_kind=? AND tenant_id=? "
                + "AND workspace_id=? AND version=?", rule.version(), json, kind, scope.tenantId(), workspace, expected) == 1;
    }

    public Optional<Row> get(String id, boolean current) {
        return jdbc.query("SELECT * FROM arte_article_delivery WHERE id=?" + lock(current), ROW, id)
                .stream().findFirst();
    }

    public List<Row> list(Container source, DeliveryKind kind, boolean current) {
        Scope scope = source.scope();
        return jdbc.query("SELECT * FROM arte_article_delivery WHERE tenant_id=? AND workspace_id=? AND source_kind=? "
                        + "AND source_id=? AND kind=? AND state='ACTIVE' ORDER BY id LIMIT 100" + lock(current),
                ROW, scope.tenantId(), scope.workspaceId(), source.resource().type().value(), source.resource().resourceId(), kind.name());
    }

    public List<Row> publications(Scope scope, String after, int limit) {
        if (scope == null) {
            return jdbc.query("SELECT * FROM arte_article_delivery WHERE kind='PUBLICATION' AND state='ACTIVE' AND id>? ORDER BY id LIMIT ?",
                    ROW, after, limit);
        }
        return jdbc.query("""
                SELECT * FROM arte_article_delivery WHERE tenant_id=? AND workspace_id=? AND kind='PUBLICATION'
                AND id>? ORDER BY id LIMIT ?
                """, ROW, scope.tenantId(), scope.workspaceId(), after, limit);
    }

    public record PublicFeedRow(Row publication, Instant publishedAt) {
    }

    public List<PublicFeedRow> recentPublications(ArticleJdbcStore.Cursor after, int limit) {
        String sql = "SELECT * FROM arte_article_delivery WHERE kind='PUBLICATION' AND state='ACTIVE' AND published_at IS NOT NULL";
        String order = " ORDER BY published_at DESC,id DESC LIMIT ?";
        RowMapper<PublicFeedRow> mapper = (row, index) -> new PublicFeedRow(ROW.mapRow(row, index), time(row, "published_at"));
        return after == null ? jdbc.query(sql + order, mapper, limit)
                : jdbc.query(sql + " AND (published_at<? OR (published_at=? AND id<?))" + order, mapper,
                timestamp(after.updatedAt()), timestamp(after.updatedAt()), after.articleId(), limit);
    }

    private void dirty(Delivery view) {
        if (search != null && view.kind() == DeliveryKind.PUBLICATION) {
            search.dirty(Kind.PUBLIC, view.source().scope(), view.id(),
                    view.version(), view.updatedAt());
        }
    }

    public void create(Row row) {
        Delivery view = row.view();
        Container source = view.source();
        jdbc.update("""
                        INSERT INTO arte_article_delivery(id,tenant_id,workspace_id,source_kind,source_id,kind,state,mode,mode_epoch,
                        version,content_generation,credential_generation,secret_digest,expires_at,label,owner_id,follow_actor,published_at,updated_at,allow_copy)
                        VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """, view.id(), source.scope().tenantId(), source.scope().workspaceId(), source.resource().type().value(),
                source.resource().resourceId(), view.kind().name(), view.state(), view.mode().name(), row.epoch(), view.version(),
                view.contentGeneration(), row.credentialGeneration(), row.secretDigest(), timestamp(view.expiresAt()),
                view.label(), row.owner(), row.follower(),
                view.kind() == DeliveryKind.PUBLICATION ? timestamp(view.updatedAt()) : null, timestamp(view.updatedAt()), view.allowCopy());
        dirty(view);
    }

    public boolean update(Row row, long expected) {
        Delivery view = row.view();
        boolean changed = jdbc.update("""
                        UPDATE arte_article_delivery SET
                        published_at=CASE WHEN kind='PUBLICATION' AND content_generation<>? THEN ? ELSE published_at END,
                        state=?,mode=?,mode_epoch=?,version=?,content_generation=?,
                        credential_generation=?,secret_digest=?,follow_actor=?,updated_at=?,allow_copy=?
                        WHERE id=? AND version=?
                        """, view.contentGeneration(), timestamp(view.updatedAt()), view.state(), view.mode().name(),
                row.epoch(), view.version(), view.contentGeneration(), row.credentialGeneration(), row.secretDigest(),
                row.follower(), timestamp(view.updatedAt()), view.allowCopy(), view.id(), expected) == 1;
        if (changed) {
            dirty(view);
        }
        return changed;
    }

    public List<Item> items(Delivery delivery) {
        return items(delivery, false);
    }

    public List<Item> items(Delivery delivery, boolean current) {
        return jdbc.query("SELECT article_id,revision_no,relation_generation,revoked FROM arte_article_delivery_item "
                        + "WHERE tenant_id=? AND workspace_id=? AND delivery_id=? AND content_generation=? ORDER BY position_no" + lock(current),
                ITEM, delivery.source().scope().tenantId(), delivery.source().scope().workspaceId(),
                delivery.id(), delivery.contentGeneration());
    }

    public void item(Delivery delivery, Item item, int position) {
        Scope scope = delivery.source().scope();
        jdbc.update("""
                        INSERT INTO arte_article_delivery_item(tenant_id,workspace_id,delivery_id,content_generation,article_id,
                        revision_no,position_no,relation_generation,revoked) VALUES(?,?,?,?,?,?,?,?,FALSE)
                        """, scope.tenantId(), scope.workspaceId(), delivery.id(), delivery.contentGeneration(), item.articleId(),
                item.revisionNo(), position, item.relationGeneration());
    }

    public boolean revokeItem(Delivery delivery, String articleId) {
        return jdbc.update("""
                UPDATE arte_article_delivery_item SET revoked=TRUE
                WHERE delivery_id=? AND content_generation=? AND article_id=? AND revoked=FALSE
                """, delivery.id(), delivery.contentGeneration(), articleId) == 1;
    }

    public void revokeArticle(Target target, Instant now) {
        jdbc.update("""
                UPDATE arte_article_delivery_item SET revoked=TRUE
                WHERE tenant_id=? AND workspace_id=? AND article_id=? AND revoked=FALSE
                """, target.scope().tenantId(), target.scope().workspaceId(), target.articleId());
        List<Row> affected = search == null ? List.of()
                : list(new Container(target.scope(), new ResourceRef(target.scope().tenantId(), ARTICLE, target.articleId())),
                DeliveryKind.PUBLICATION, true);
        jdbc.update("""
                UPDATE arte_article_delivery SET state='REVOKED',version=version+1,mode_epoch=mode_epoch+1,
                credential_generation=credential_generation+1,updated_at=?
                WHERE tenant_id=? AND workspace_id=? AND source_kind=? AND source_id=? AND state='ACTIVE'
                """, timestamp(now), target.scope().tenantId(), target.scope().workspaceId(), ARTICLE.value(), target.articleId());
        for (Row row : affected) {
            if (row.view().state().equals("ACTIVE")) {
                get(row.view().id(), true).map(Row::view).ifPresent(this::dirty);
            }
        }
    }

    public boolean activeDelivery(Target target, Instant now) {
        return !jdbc.queryForList("""
                SELECT d.id FROM arte_article_delivery d JOIN arte_article_delivery_item i
                   ON i.delivery_id=d.id AND i.content_generation=d.content_generation
                WHERE i.tenant_id=? AND i.workspace_id=? AND i.article_id=? AND i.revoked=FALSE AND d.state='ACTIVE'
                   AND (d.expires_at IS NULL OR d.expires_at>?) LIMIT 1
                """, String.class, target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), timestamp(now)).isEmpty();
    }

    public void recordPublicCopy(Target copy, Delivery delivery, Item item) {
        jdbc.update("""
                        INSERT INTO arte_article_public_copy_source(tenant_id,workspace_id,article_id,publication_id,
                            source_article_id,content_generation,source_revision)
                        VALUES(?,?,?,?,?,?,?)
                        """, copy.scope().tenantId(), copy.scope().workspaceId(), copy.articleId(), delivery.id(),
                item.articleId(), delivery.contentGeneration(), item.revisionNo());
    }

    public void asset(Delivery delivery, Item item, String attachment, Binary binary) {
        jdbc.update("""
                INSERT INTO arte_article_delivery_asset(delivery_id,content_generation,article_id,attachment_id,media_type,payload)
                VALUES(?,?,?,?,?,?)
                """, delivery.id(), delivery.contentGeneration(), item.articleId(), attachment, binary.mediaType(), binary.bytes());
    }

    public List<String> assets(Delivery delivery, Item item) {
        return jdbc.queryForList("SELECT attachment_id FROM arte_article_delivery_asset WHERE delivery_id=? "
                        + "AND content_generation=? AND article_id=? ORDER BY attachment_id", String.class,
                delivery.id(), delivery.contentGeneration(), item.articleId());
    }

    public Optional<Binary> asset(Delivery delivery, Item item, String attachment) {
        return jdbc.query("SELECT media_type,payload FROM arte_article_delivery_asset WHERE delivery_id=? "
                        + "AND content_generation=? AND article_id=? AND attachment_id=?", (row, index) ->
                        new Binary("article-image", row.getString(1), row.getBytes(2)),
                delivery.id(), delivery.contentGeneration(), item.articleId(), attachment).stream().findFirst();
    }

    public void session(String digest, Session session) {
        jdbc.update("INSERT INTO arte_article_link_session(token_digest,delivery_id,credential_generation,expires_at) VALUES(?,?,?,?)",
                digest, session.deliveryId(), session.credentialGeneration(), timestamp(session.expiresAt()));
    }

    public Optional<Session> session(String digest, String id) {
        return jdbc.query("SELECT credential_generation,expires_at FROM arte_article_link_session WHERE token_digest=? AND delivery_id=?",
                (row, index) -> new Session(id, row.getLong(1), time(row, "expires_at")), digest, id).stream().findFirst();
    }

    public void expireSessions(Instant now) {
        List<String> expired = jdbc.queryForList("SELECT token_digest FROM arte_article_link_session WHERE expires_at<=? LIMIT 200",
                String.class, timestamp(now));
        for (String token : expired) {
            jdbc.update("DELETE FROM arte_article_link_session WHERE token_digest=? AND expires_at<=?", token, timestamp(now));
        }
    }

    public void enqueue(Target target, long revision, Instant now) {
        Container source = new Container(target.scope(), new ResourceRef(target.scope().tenantId(), ARTICLE, target.articleId()));
        for (DeliveryKind kind : DeliveryKind.values()) {
            for (Row row : list(source, kind, true)) {
                if (row.view().mode() == DeliveryMode.FOLLOW) {
                    String id = row.view().id();
                    if (jdbc.update("UPDATE arte_article_delivery_candidate SET mode_epoch=?,revision_no=?,state='PENDING',updated_at=? "
                            + "WHERE delivery_id=?", row.epoch(), revision, timestamp(now), id) == 0) {
                        jdbc.update("INSERT INTO arte_article_delivery_candidate(delivery_id,mode_epoch,revision_no,state,updated_at)"
                                + " VALUES(?,?,?,'PENDING',?)", id, row.epoch(), revision, timestamp(now));
                    }
                }
            }
        }
    }

    public Optional<Candidate> candidate(String id, boolean current) {
        return jdbc.query("SELECT * FROM arte_article_delivery_candidate WHERE delivery_id=?" + lock(current), CANDIDATE, id)
                .stream().findFirst();
    }

    public List<Candidate> pending() {
        return jdbc.query("SELECT * FROM arte_article_delivery_candidate WHERE state='PENDING' ORDER BY updated_at,delivery_id LIMIT 12",
                CANDIDATE);
    }

    public void finish(Candidate candidate, String state, Instant now) {
        jdbc.update("""
                UPDATE arte_article_delivery_candidate SET state=?,updated_at=?
                WHERE delivery_id=? AND mode_epoch=? AND revision_no=? AND state='PENDING'
                """, state, timestamp(now), candidate.deliveryId(), candidate.epoch(), candidate.revisionNo());
    }
}
