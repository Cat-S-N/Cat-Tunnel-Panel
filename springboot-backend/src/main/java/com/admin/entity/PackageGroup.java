package com.admin.entity;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import lombok.Data;

/** 套餐小组。 */
@Data
public class PackageGroup {

    @TableId(type = IdType.AUTO)
    private Long id;
    private String name;
    @TableField(updateStrategy = FieldStrategy.IGNORED)
    private String description;
    @TableField(updateStrategy = FieldStrategy.IGNORED)
    private Long defaultSpeedId;
    private Long defaultLineFlow;
    private Integer defaultDurationDays;
    private Integer sortOrder;
    private Integer status;
    private Long createdTime;
    private Long updatedTime;
}
