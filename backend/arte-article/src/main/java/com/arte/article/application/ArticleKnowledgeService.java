package com.arte.article.application;

import com.arte.ai.serialization.CanonicalJson;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleEditPlan;
import com.arte.article.contract.ArticleEditPlan.Preview;
import com.arte.article.contract.ArticleFailure;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.utils.ContentDigests;

import java.util.List;

import static com.arte.article.contract.ArticleErrorCode.STALE_ANCHOR;

/**
 * 定义文章资料查询结果和固定正文的编辑预检。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 16:59 ✾
 */
public final class ArticleKnowledgeService {

    private ArticleKnowledgeService() {
    }

    /**
     * 文章资料查询命中的固定修订或段落。
     *
     * @param title     文章标题或目标副本标题
     * @param reference 本次引用的固定文章资料
     * @param excerpt   命中位置附近的正文片段
     */
    public record SearchHit(String title, ResourceVersionRef reference, String excerpt) {
    }

    /**
     * 本次资料查询的命中列表和扫描状态。
     *
     * @param items       本页或本次操作包含的条目
     * @param nextCursor  存在下一页时使用的游标
     * @param scanLimited 是否因候选扫描上限而未读取完整结果
     */
    public record SearchResults(List<SearchHit> items, String nextCursor, boolean scanLimited) {
    }

    /** 在已核验的固定正文上生成原编辑计划的预览摘要。 */
    public static Preview previewPlan(ArticleDocumentCodec codec, ArticleEditPlan plan, String base) {
        if (!ContentDigests.sha256(base).equals(plan.baseDigest())) {
            throw new ArticleFailure(STALE_ANCHOR);
        }
        String intent = CanonicalJson.digest(plan);
        ArticleDocumentCodec.Document validated = codec.validate(ArticleTreeEditor.apply(base, plan, intent));
        return new Preview(ContentDigests.key(intent, validated.digest()), validated.digest(),
                plan.operations().stream().map(ArticleEditPlan.Edit::nodeId).distinct().toList(),
                new DocumentInput(plan.schemaVersion(), validated.json()));
    }
}
