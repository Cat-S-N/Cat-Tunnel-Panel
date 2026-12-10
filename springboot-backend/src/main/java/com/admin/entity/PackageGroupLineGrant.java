package com.admin.entity;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import lombok.Data;

/** 套餐与手工线路来源。 */
@Data
public class PackageGroupLineGrant {

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long userId;
    private Long nodeId;
    private Long landingId;
    private String sourceType;
    private Long userPackageId;
    private String protocolsJson;
    @TableField(updateStrategy = FieldStrategy.IGNORED)
    private String releaseMode;
    @TableField(updateStrategy = FieldStrategy.IGNORED)
    private Long releasedTime;
    @TableField(updateStrategy = FieldStrategy.IGNORED)
    private Long retryAfter;
    private Long createdTime;
}
