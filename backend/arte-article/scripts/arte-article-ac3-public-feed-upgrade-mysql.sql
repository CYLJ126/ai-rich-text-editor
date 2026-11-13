-- 已安装旧版 AC3 表的环境执行一次。历史发布使用现存的更新时间初始化。
alter table arte_article_delivery
    add column published_at datetime(6) null comment '当前公开快照发布时间（UTC）' after follow_actor,
    add key idx_article_delivery_public_feed (kind, state, published_at, id);

update arte_article_delivery
set published_at = updated_at
where kind = 'PUBLICATION'
  and published_at is null;
