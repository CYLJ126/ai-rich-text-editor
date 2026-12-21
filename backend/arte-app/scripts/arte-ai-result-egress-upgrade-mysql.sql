-- 已有数据库升级。下载默认拒绝，须由平台管理员核实后添加，保留模型 API 名单和版本。
create table if not exists arte_ai_result_egress_policy
(
    provider_id varchar(64) character set ascii collate ascii_bin not null primary key comment '下载协议所属供应商',
    version bigint not null comment '下载策略版本，与模型 API 独立',
    payload longtext not null comment '精确 HTTPS origin JSON 数组，不含路径和签名',
    check (version >= 0)
) engine=InnoDB comment '平台模型结果下载出口策略';

insert into arte_ai_result_egress_policy (provider_id, version, payload)
select 'qwen', 0, '[]' where not exists (select 1 from arte_ai_result_egress_policy where provider_id = 'qwen');

-- 与原任务同一事务保存本地下载状态，不复制供应商任务或签名链接。
create table if not exists arte_ai_media_delivery
(
    invocation_key char(64) not null primary key comment '唯一原调用哈希',
    provider_id varchar(64) not null comment '下载协议供应商',
    delivery_state varchar(32) not null comment 'WAITING_POLICY 等待下载放行，RETRYING 重试下载，WAITING_QUERY_AUTHORIZATION 等待查询授权，WAITING_QUERY_CREDENTIAL 等待凭据，RETRYING_QUERY 重试查询',
    origin varchar(255) null comment '被拦截的规范 HTTPS 来源，不含路径及查询参数',
    policy_version bigint null comment '拦截时下载策略版本',
    index idx_delivery_wait (provider_id, delivery_state, origin),
    foreign key (invocation_key) references arte_ai_media_remote_task(invocation_key) on delete cascade
) engine=InnoDB comment '生图结果下载恢复，截止和计费证据沿用原任务';
