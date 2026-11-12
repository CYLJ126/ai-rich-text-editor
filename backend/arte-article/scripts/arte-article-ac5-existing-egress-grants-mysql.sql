-- AC5 可选授权升级。暂停业务写入，并在同一数据库会话明确设置 @ac5_tenant_id、@ac5_workspace_id。
-- 仅补指定空间内创建者的初始外发 grant。已有或撤销过的同主体外发 grant 均跳过。
START TRANSACTION;

create
temporary table tmp_article_ac5_egress
    comment '已有文章外发授权迁移的中间结果'
as
WITH candidates AS (
    SELECT access.resource_key, access.tenant_id, access.workspace_id, access.acl_version,
           doc.created_by, seed.payload,
           JSON_UNQUOTE(JSON_EXTRACT(seed.payload,'$.sourceOperationId')) AS operation_id,
           JSON_UNQUOTE(JSON_EXTRACT(seed.payload,'$.target.membershipGeneration')) AS membership_generation,
           CONCAT('ac5-egress-',access.resource_key) AS grant_id
    FROM arte_article_document doc
    JOIN arte_platform_resource_access access ON access.tenant_id=doc.tenant_id AND access.workspace_id=doc.workspace_id
        AND access.resource_type='article' AND access.resource_id=doc.id
    JOIN arte_platform_resource_grant seed ON seed.resource_key=access.resource_key
        AND JSON_UNQUOTE(JSON_EXTRACT(seed.payload,'$.action'))='article:publish'
        AND JSON_EXTRACT(seed.payload,'$.source')=0
        AND JSON_EXTRACT(seed.payload,'$.state')=0
        AND JSON_UNQUOTE(JSON_EXTRACT(seed.payload,'$.target.kind'))='SUBJECT'
        AND JSON_UNQUOTE(JSON_EXTRACT(seed.payload,'$.target.subjectId'))=doc.created_by
        AND JSON_UNQUOTE(JSON_EXTRACT(seed.payload,'$.target.scope.tenantId'))=doc.tenant_id
        AND JSON_UNQUOTE(JSON_EXTRACT(seed.payload,'$.target.scope.workspaceId'))=doc.workspace_id
    WHERE doc.state='ACTIVE'
        AND doc.tenant_id=@ac5_tenant_id
        AND doc.workspace_id=@ac5_workspace_id
        AND NOT EXISTS (
            SELECT 1 FROM arte_platform_resource_grant previous
            WHERE previous.resource_key=access.resource_key
              AND JSON_UNQUOTE(JSON_EXTRACT(previous.payload,'$.action'))='article:egress'
              AND JSON_UNQUOTE(JSON_EXTRACT(previous.payload,'$.target.kind'))='SUBJECT'
              AND JSON_UNQUOTE(JSON_EXTRACT(previous.payload,'$.target.subjectId'))=doc.created_by
        )
)
SELECT grant_id,     -- 将补写的初始外发授权 ID
       resource_key, -- 平台资源的唯一摘要键
       tenant_id,    -- 文章所属租户 ID
       workspace_id, -- 文章所属工作空间 ID
       acl_version,  -- 补写前的平台资源授权版本号
       -- 按平台编码规则计算的授权来源身份摘要。
       SHA2(CONCAT(
                    UNHEX('00000009'),
                    UNHEX('00000040'), resource_key,
                    UNHEX('0000000e'), 'article:egress',
                    UNHEX('00000008'), 'CREATION',
                    UNHEX(LPAD(HEX(OCTET_LENGTH(operation_id)), 8, '0')), operation_id,
                    UNHEX('00000007'), 'SUBJECT',
                    UNHEX(LPAD(HEX(OCTET_LENGTH(created_by)), 8, '0')), created_by,
                    UNHEX(LPAD(HEX(OCTET_LENGTH(tenant_id)), 8, '0')), tenant_id,
                    UNHEX(LPAD(HEX(OCTET_LENGTH(workspace_id)), 8, '0')), workspace_id,
                    UNHEX(LPAD(HEX(OCTET_LENGTH(membership_generation)), 8, '0')), membership_generation
            ), 256)                                                                    AS source_digest,
       -- 保留原创建者及成员代次，生成外发授权的载荷。
       JSON_SET(payload, '$.id', grant_id, '$.action', 'article:egress', '$.version', 0,
                '$.createdAt', DATE_FORMAT(UTC_TIMESTAMP(6), '%Y-%m-%dT%H:%i:%s.%fZ')) AS grant_payload
FROM candidates;

INSERT INTO arte_platform_resource_grant(id, resource_key, source_identity_digest, payload, version)
SELECT grant_id, resource_key, source_digest, grant_payload, 0
FROM tmp_article_ac5_egress;

UPDATE arte_platform_resource_access access
    JOIN tmp_article_ac5_egress upgrade
ON upgrade.resource_key=access.resource_key
    SET access.payload=JSON_SET(access.payload, '$.aclVersion', upgrade.acl_version+1), access.acl_version=upgrade.acl_version+1;

INSERT INTO arte_platform_audit(id, actor_subject_id, tenant_id, workspace_id, action, operation_id, reason,
                                occurred_sec, occurred_nano)
SELECT UUID(),
       'article-ac5-migration',
       tenant_id,
       workspace_id,
       'article:egress:initial-grant-upgrade',
       grant_id,
       resource_key,
       UNIX_TIMESTAMP(),
       0
FROM tmp_article_ac5_egress;

DROP
TEMPORARY TABLE tmp_article_ac5_egress;
COMMIT;
