package com.admin.entity;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import lombok.Data;

/** 用户套餐绑定。 */
@Data
public class UserPackageGroup {

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long userId;
    private Long groupId;
    private Integer status;
    @TableField(updateStrategy = FieldStrategy.IGNORED)
    private Long expTime;
    @TableField(updateStrategy = FieldStrategy.IGNORED)
    private Long speedId;
    @TableField(updateStrategy = FieldStrategy.IGNORED)
    private Long lineFlow;
    private String syncStatus;
    @TableField(updateStrategy = FieldStrategy.IGNORED)
    private String syncError;
    private Long syncedTime;
    private Integer retryCount;
    @TableField(updateStrategy = FieldStrategy.IGNORED)
    private Long retryAfter;
    private Long createdTime;
    private Long updatedTime;
}
