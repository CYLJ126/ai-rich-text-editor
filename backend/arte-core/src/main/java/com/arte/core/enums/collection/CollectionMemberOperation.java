package com.arte.core.enums.collection;

/**
 * 集合成员命令的操作。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 19:50 ✾
 */
public enum CollectionMemberOperation {

    /**
     * 依请求顺序追加尚未加入的成员。
     */
    ADD,
    /**
     * 移除指定成员的集合关系。
     */
    REMOVE,
    /**
     * 在所选成员原来占用的位置上按请求顺序排列，其他成员保留位置。
     */
    REORDER
}
