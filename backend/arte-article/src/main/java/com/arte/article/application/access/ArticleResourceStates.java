package com.arte.article.application.access;

import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.pojo.access.Action;
import com.arte.core.pojo.access.ResourceDescriptor;

import com.arte.core.pojo.access.ResourceType;
import java.util.Set;

import static com.arte.core.constant.platform.PlatformActions.*;
import static com.arte.core.constant.platform.PlatformResourceTypes.*;

/**
 * 在 ACL 已经允许之后应用领域状态限制。正文、草稿、附件关系及交付政策仍须由各命令检查。
 * 未注册为 provider；接入时必须从领域存储取得受信且与事务一致的 descriptor。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 19:50 ✾
 */
public final class ArticleResourceStates {

    private static final Set<Action> RESTORE = Set.of(ARTICLE_RESTORE, ARTICLE_FOLDER_RESTORE, COLLECTION_RESTORE);
    private static final Set<String> INCOMPLETE_ATTACHMENT = Set.of("UPLOADING", "QUARANTINED", "REJECTED");

    private ArticleResourceStates() {
    }

    public static AccessReasonEnum restrict(ResourceDescriptor descriptor, Action action) {
        ResourceType type = descriptor.resource().type();
        String state = descriptor.domainState();
        if (type.equals(ARTICLE_ATTACHMENT)) {
            // 非 READY 字节不能读取或引用；未完成上传可由已授权的清理操作终止。
            return allowed(state.equals("READY") || INCOMPLETE_ATTACHMENT.contains(state)
                    && action.equals(ARTICLE_ATTACHMENT_DELETE));
        }
        if (!Set.of(ARTICLE, ARTICLE_FOLDER, COLLECTION).contains(type)) {
            return AccessReasonEnum.DOMAIN_DENIED;
        }
        if (RESTORE.contains(action)) {
            return allowed(state.equals("TRASHED"));
        }
        if (type.equals(ARTICLE) && (action.equals(ARTICLE_WITHDRAW) || action.equals(ARTICLE_LINK_REVOKE))) {
            return allowed(state.equals("ACTIVE") || state.equals("TRASHED"));
        }
        return allowed(state.equals("ACTIVE"));
    }

    private static AccessReasonEnum allowed(boolean ok) {
        return ok ? AccessReasonEnum.ALLOWED : AccessReasonEnum.DOMAIN_DENIED;
    }
}
