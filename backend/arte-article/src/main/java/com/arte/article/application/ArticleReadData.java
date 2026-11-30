package com.arte.article.application;

import com.arte.article.contract.ArticleWriting.Revision;

import java.time.Instant;

/**
 * 正文修订和列表检索的共用读取数据。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/30 17:22 ✾
 */
public final class ArticleReadData {

    private ArticleReadData() {
    }

    /**
     * 固定修订及其内容摘要。
     *
     * @param view      当前记录对调用方可见的业务信息
     * @param digest    内容或原操作的校验摘要
     * @param plainText 从正文提取的纯文本
     */
    public record RevisionData(Revision view, String digest, String plainText) {
        public int characterCount() {
            return ArticleDocumentCodec.characterCount(plainText);
        }
    }

    /**
     * 文章列表排序的续读位置。
     *
     * @param updatedAt 最近更新时间
     * @param articleId 文章标识
     */
    public record Cursor(Instant updatedAt, String articleId) {
    }

    /**
     * 参与关键词检索的一份固定修订。
     *
     * @param articleId  文章标识
     * @param revisionNo 文章正文修订号
     * @param title      文章标题或目标副本标题
     * @param bodyOffset 正文片段在检索文本中的起始偏移
     * @param excerpt    命中位置附近的正文片段
     */
    public record KeywordRevision(String articleId, long revisionNo, String title, int bodyOffset, String excerpt) {
    }
}
