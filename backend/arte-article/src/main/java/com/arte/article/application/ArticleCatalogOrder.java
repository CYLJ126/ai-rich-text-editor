package com.arte.article.application;

import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleOrganization.DropSide;
import com.arte.article.infrastructure.ArticleOrganizationStore.CatalogRank;

import java.util.ArrayList;
import java.util.List;

import static com.arte.article.contract.ArticleContracts.MAX_SAFE_VERSION;
import static com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT;

/**
 * 文章目录排序
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/16 19:30 ✾
 */
public final class ArticleCatalogOrder {

    private static final long STEP = 1024;

    private ArticleCatalogOrder() {
    }

    public record Placement(long rank, List<CatalogRank> relabel) {
    }

    public static Placement place(List<CatalogRank> ordered, String source, DropSide side, String anchor) {
        List<CatalogRank> siblings = ordered.stream().filter(item -> !item.id().equals(source)).toList();
        int index = siblings.size();
        if (side != DropSide.INSIDE) {
            index = 0;
            while (index < siblings.size() && !siblings.get(index).id().equals(anchor)) {
                index++;
            }
            if (index == siblings.size()) {
                throw new ArticleFailure(VERSION_CONFLICT);
            }
            if (side == DropSide.AFTER) {
                index++;
            }
        }
        if (index < ordered.size() && ordered.get(index).id().equals(source)) {
            return new Placement(ordered.get(index).rank(), List.of());
        }
        long lower = index == 0 ? -1 : siblings.get(index - 1).rank();
        long upper = index == siblings.size() ? MAX_SAFE_VERSION + 1 : siblings.get(index).rank();
        if (upper - lower > 1) {
            return new Placement(lower + Math.min(STEP, (upper - lower) / 2), List.of());
        }
        // 手工排序允许并列值。间隙耗尽时在同一事务内重新分配序号，保留其余条目的顺序。
        List<CatalogRank> relabel = new ArrayList<>();
        for (int i = 0; i < siblings.size(); i++) {
            CatalogRank sibling = siblings.get(i);
            long rank = (i + (i < index ? 1L : 2L)) * STEP;
            if (sibling.rank() != rank) {
                relabel.add(new CatalogRank(sibling.id(), rank));
            }
        }
        long rank = (index + 1L) * STEP;
        boolean unchangedRank = ordered.stream().anyMatch(item -> item.id().equals(source) && item.rank() == rank);
        return new Placement(unchangedRank ? rank + 1 : rank, relabel);
    }
}
