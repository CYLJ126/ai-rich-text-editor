package com.arte.app.pojo.base;

import lombok.Getter;
import lombok.Setter;
import lombok.ToString;
import lombok.experimental.Accessors;

import java.io.Serial;
import java.io.Serializable;

/**
 * <p>
 * 总结内容表
 * </p>
 *
 * @author zhangsc
 * @since 2025-02-08
 */
@Getter
@Setter
@ToString
@Accessors(chain = true)
public class SummaryPo implements Serializable {

    @Serial
    private static final long serialVersionUID = 7160495497684366041L;
    /**
     * 主键
     */
    private Integer id;

    /**
     * 对应类型
     */
    private String type;

    /**
     * 目标 ID
     */
    private Integer targetId;

    /**
     * 内容
     */
    private String content;

}
