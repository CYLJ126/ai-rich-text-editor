package com.arte.article.contract;

import com.arte.core.enums.MyEnum;
import lombok.Getter;

import static com.arte.article.pojo.ArticleContentLimits.MAX_ATTACHMENT_REFERENCES;

/**
 * 文章对外错误
 * <p>
 * 不可见资源使用 NOT_FOUND，错误详情不携带私有内容或内部异常。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 19:50 ✾
 */
public enum ArticleErrorCode implements MyEnum<String> {

    // 资源不存在或对当前用户不可见
    NOT_FOUND(404, "资源不存在或不可见"),
    // 当前身份缺少所需权限
    ACCESS_DENIED(403, "权限不足"),
    REMOTE_IMAGE_ATTACHMENT_DENIED(403, "无法创建文章附件，请检查当前账号在文章所在工作空间的附件创建权限"),
    REMOTE_IMAGE_EGRESS_DENIED(403, "文章外发政策禁止导入远程图片，请检查文章所在租户和工作空间的外发政策"),
    REMOTE_IMAGE_HOST_DENIED(403, "图片来源或跳转域名未获授权，请检查租户上限和空间政策中的允许远程图片主机"),
    REMOTE_IMAGE_ADDRESS_DENIED(403, "图片域名解析到了非公网地址，请检查服务器的 DNS 或代理配置"),
    // 空间交付规则需要先配置租户上限
    TENANT_DELIVERY_POLICY_REQUIRED(403, "先切换到租户上限，进行租户政策设置"),
    // 空间交付规则超出当前租户交付政策允许的范围
    DELIVERY_POLICY_EXCEEDS_TENANT(403, "空间交付政策超出租户上限，请先检查对应的租户政策或调低空间设置"),
    TENANT_PUBLICATION_FOLLOW_DENIED(403, "租户交付政策未允许公开发布跟随最新，请检查交付政策中的「租户上限」"),
    WORKSPACE_PUBLICATION_FOLLOW_DENIED(403, "文章所属空间的交付政策未允许公开发布跟随最新，请检查交付政策中的「空间政策」"),
    TENANT_AND_WORKSPACE_PUBLICATION_FOLLOW_DENIED(403, "租户和文章所属空间的交付政策均未允许公开发布跟随最新，请检查「租户上限」和「空间政策」"),
    // 正式文章版本已变化
    VERSION_CONFLICT(409, "文章版本冲突"),
    // 私有草稿版本已变化
    DRAFT_CONFLICT(409, "草稿版本冲突"),
    CANVAS_CONFLICT(409, "当前画布已修改，请比较或另存为新画布"),
    CANVAS_TARGET_MISSING(409, "原画布或插入位置已不存在，请选择新位置"),
    CANVAS_INVALID_SOURCE(422, "画布源文件的格式或内容无效"),
    CANVAS_ASSET_MISSING(422, "画布引用的素材不可用，请补齐素材后再保存"),
    CANVAS_PREVIEW_FAILED(409, "画布已保存，预览生成失败"),
    CANVAS_PUBLIC_UNAVAILABLE(409, "当前版本包含暂不支持公开显示的画布"),
    CANVAS_PACKAGE_UNAVAILABLE(409, "完整文章包暂不支持画布，请单独下载画布源文件"),
    // 原操作键已绑定其他请求内容
    IDEMPOTENCY_CONFLICT(409, "操作键冲突"),
    // 正文不符合文章结构约束
    INVALID_DOCUMENT(422, "文章正文无效"),
    ATTACHMENT_REFERENCE_LIMIT(422, "每版正文最多引用 " + MAX_ATTACHMENT_REFERENCES + " 个附件，请减少附件引用后重试"),
    ATTACHMENT_UPLOAD_MISMATCH(422, "服务器收到的内容与所选文件不一致，请重新选择文件后上传"),
    ATTACHMENT_IMAGE_INVALID(422, "图片无法解码或实际格式与文件类型不符，请重新导出为 PNG、JPEG、GIF 或静态 WebP 后上传"),
    ATTACHMENT_WEBP_ANIMATED(422, "请选择静态 WebP 或将动图转换为 GIF"),
    ATTACHMENT_IMAGE_TOO_LARGE(422, "图片超过 1600 万像素，请缩小宽高后上传"),
    ATTACHMENT_SVG_INVALID(422, "此 SVG 格式无效或包含不支持的内容，请使用不含脚本或外部资源的静态 SVG，或导出为 PNG"),
    ATTACHMENT_SVG_LIMIT(422, "SVG 必须在 1 MiB 以内，且画布尺寸和图形复杂度须在支持范围内"),
    // 原选区或正文节点已失效
    STALE_ANCHOR(409, "编辑锚点已失效"),
    // 固定来源与操作基准不一致
    SOURCE_CHANGED(409, "来源内容已变化"),
    // 当前无法读取固定来源
    SOURCE_UNAVAILABLE(403, "来源不可用"),
    // 来源策略禁止保存或传播该结果
    PROPAGATION_DENIED(403, "来源政策禁止传播"),
    // 此修订通过内容审阅后才能公开发布
    REVIEW_REQUIRED(409, "该修订须通过内容审阅后才能公开发布"),
    // 所需文章能力尚未启用或就绪
    CAPABILITY_NOT_READY(503, "文章能力尚未就绪"),
    // 检索索引尚未就绪
    INDEX_NOT_READY(503, "文章索引尚未就绪"),
    MARKDOWN_IMPORT_BLOCKED(422, "请处理阻断问题后重新校验 ZIP"),
    MARKDOWN_IMPORT_COMPATIBILITY_REQUIRED(409, "请确认按兼容方式导入"),
    MARKDOWN_IMPORT_TASK_CONFLICT(409, "导入任务状态已变化，请刷新后继续"),
    MARKDOWN_IMPORT_EXPIRED(410, "导入预览已失效，请重新校验并预览"),
    MARKDOWN_ARCHIVE_EXPANDED_LIMIT(422, "ZIP 解压后的总大小超过 512 MiB"),
    // 请求超出文章限制
    LIMIT_EXCEEDED(422, "超出文章限制"),
    // 服务当前繁忙
    OVERLOADED(429, "服务繁忙，请稍后重试"),
    // 原 AI 操作已过期，需重新确认
    AI_OPERATION_EXPIRED(409, "原操作已到期，请重新确认后发起"),
    // 完整的 AI 提案尚不可用
    AI_PROPOSAL_NOT_READY(409, "完整结果尚不可用"),
    // 原操作是否完成仍待核对
    OPERATION_PENDING(202, "操作结果待确认"),
    // 当前无法核验授权事实
    AUTHORITY_UNAVAILABLE(503, "无法确认当前授权"),
    CANVAS_AI_BASE_CHANGED(409, "画布草稿已变化，请比较候选或另存为新画布"),
    CANVAS_AI_SCOPE_EXCEEDED(422, "此修改涉及选区外内容，请扩大选区后重新生成"),
    CANVAS_AI_INVALID_OUTPUT(422, "模型结果未通过画布校验"),
    CANVAS_AI_CANDIDATE_EXPIRED(410, "候选已过期，可基于当前草稿重新生成"),
    CANVAS_AI_THREAD_BUSY(409, "当前画布对话仍有任务进行中");

    private final int httpStatus;
    @Getter
    private final String description;

    ArticleErrorCode(int httpStatus, String description) {
        this.httpStatus = httpStatus;
        this.description = description;
    }

    @Override
    public String getValue() {
        return name();
    }

    public int httpStatus() {
        return httpStatus;
    }
}
