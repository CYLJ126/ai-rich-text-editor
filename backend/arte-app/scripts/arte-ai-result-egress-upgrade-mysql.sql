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
