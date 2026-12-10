package com.admin.entity;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import lombok.Data;

/** 套餐线路。 */
@Data
public class PackageGroupItem {

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long groupId;
    private String itemType;
    private Long nodeId;
    private Long landingId;
    private Long tunnelId;
    private String protocolMode;
    @TableField(updateStrategy = FieldStrategy.IGNORED)
    private String protocolsJson;
    private Long createdTime;
}
