package com.admin.common.dto;


import lombok.Data;

@Data
public class FlowDto {
    // 转发id_类型
    private String n;

    // 上传流量
    private Long u;

    // 下载流量
    private Long d;

    // 新版节点:服务实例、样本序号、采样区间开始时间(epoch ms)。重试原样发送。
    private String stream;
    private Long seq;
    private Long startedAt;
}
