package com.admin.service.impl;

import com.admin.common.dto.ForwardDto;
import com.admin.common.dto.GostDto;
import com.admin.common.dto.InboundDto;
import com.admin.common.dto.InboundUserDto;
import com.admin.common.dto.TunnelDto;
import com.admin.common.lang.R;
import com.admin.common.utils.ClashUtil;
import com.admin.common.utils.SingboxUtil;
import com.admin.common.utils.SubNames;
import com.admin.common.utils.VmessTlsIngress;
import com.admin.entity.Forward;
import com.admin.entity.Inbound;
import com.admin.entity.InboundLine;
import com.admin.entity.InboundUser;
import com.admin.entity.Node;
import com.admin.entity.Tunnel;
import com.admin.entity.User;
import com.admin.mapper.ForwardMapper;
import com.admin.mapper.InboundMapper;
import com.admin.mapper.InboundUserMapper;
import com.admin.mapper.NodeMapper;
import com.admin.mapper.TunnelMapper;
import com.admin.mapper.UserMapper;
import com.admin.service.ForwardService;
import com.admin.service.InboundService;
import com.admin.service.packagegroup.PackageGroupStore;
import com.admin.service.packagegroup.PackageGroupStore.LineKey;
import com.admin.service.SpeedLimitService;
import com.admin.service.TunnelService;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.Map;
import java.util.UUID;

/**
 * 协议入站服务实现(合体面板:协议 + 限速)。
 * 架构:客户端 → gost(公网口:限速/流量/到期) → 127.0.0.1:sing-box入站(协议) → 外网。
 *
 * @author QAQ
 * @since 2026-07-19
 */
@Service
public class InboundServiceImpl extends ServiceImpl<InboundMapper, Inbound> implements InboundService {

    @javax.annotation.Resource
    private PackageGroupStore packageGroupStore;

    private static final int TUNNEL_TYPE_PORT_FORWARD = 1;
    private static final int SINGBOX_LISTEN_BASE = 40000;

    @Autowired
    private InboundUserMapper inboundUserMapper;
    @Autowired
    private NodeMapper nodeMapper;
    @Autowired
    private TunnelMapper tunnelMapper;
    @Autowired
    private TunnelService tunnelService;
    @Autowired
    private ForwardService forwardService;
    @Autowired
    private ForwardMapper forwardMapper;
    @Autowired
    private SpeedLimitService speedLimitService;
    @Autowired
    private UserMapper userMapper;
    @Autowired
    private com.admin.mapper.LandingMapper landingMapper;
    @Autowired
    private com.admin.mapper.InboundLineMapper inboundLineMapper;
    @Autowired
    private com.admin.service.LandingService landingService;
    /** 车友节点名(只进该车友订阅);表没建成时 load 返回空,订阅照旧 */
    @Autowired
    private com.admin.common.task.UserNodeNameStore nodeNameStore;
    @Autowired(required = false)
    private com.admin.common.task.AccountPauseStore accountPauseStore;

    /** 记录因离线/超时导致 sing-box 配置下发未达成的节点 ID，待重连或巡检时自动补推 */
    private static final java.util.Set<Long> DIRTY_SINGBOX_NODES = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** 批量清空节点协议时抑制逐条推送，统一在批次末尾重推一次，防止触发 systemd 启动限流 */
    private static final ThreadLocal<Boolean> DEFER_SINGBOX_PUSH = new ThreadLocal<>();

    @javax.annotation.PostConstruct
    public void registerReconnectCompensation() {
        com.admin.common.utils.WebSocketServer.registerNodeConnectedHook(this::reconcileDirtyNodeOnReconnect);
    }

    void reconcileDirtyNodeOnReconnect(Long nodeId) {
        if (nodeId != null && DIRTY_SINGBOX_NODES.contains(nodeId)
                && com.admin.common.utils.WebSocketServer.isNodeOnline(nodeId)) {
            R res = pushNodeSingbox(nodeId);
            if (res.getCode() == 0) {
                log.debug("节点 " + nodeId + " 重连后已自动补推离线期间变更的 sing-box 配置");
            }
        }
    }

    @Override
    public int reconcileDirtySingboxNodes() {
        int count = 0;
        for (Long nid : new java.util.ArrayList<>(DIRTY_SINGBOX_NODES)) {
            if (nid != null && com.admin.common.utils.WebSocketServer.isNodeOnline(nid)) {
                if (pushNodeSingbox(nid).getCode() == 0) {
                    count++;
                }
            }
        }
        return count;
    }

    public static boolean isSingboxDirty(Long nodeId) {
        return nodeId != null && DIRTY_SINGBOX_NODES.contains(nodeId);
    }

    public static void clearDirtySingboxNodesForTest() {
        DIRTY_SINGBOX_NODES.clear();
    }

    /**
     * 把某台机器的 sing-box 配置重推一遍。
     * 【为什么要暴露出来】改了落地的出口串之后,数据库是新的、机器上跑的还是旧配置,
     * 用户会以为「改了没生效」。但重推不能放在 LandingServiceImpl 里做 ——
     * 本类已经注入了 LandingService,反向注入会形成循环依赖(Spring Boot 2.6+ 默认禁止),
     * 所以由 Controller 层编排:先改落地,再调这个方法逐台重推。
     */
    @Override
    public R pushNodeConfig(Long nodeId) {
        if (nodeId == null) {
            return R.err("缺少节点 id");
        }
        return pushNodeSingbox(nodeId);
    }

    @Override
    public R createInbound(InboundDto dto) {
        R built = buildAndSaveInbound(dto);
        if (built.getCode() != 0) {
            return built;
        }
        Inbound created = (Inbound) built.getData();
        R push = pushNodeSingbox(created.getNodeId());
        if (push.getCode() != 0) {
            this.removeById(created.getId());
            return push;
        }
        return R.ok(created);
    }

    /**
     * 组装并入库一个入站,但【不推 sing-box 配置】。
     * 一键添加时批量建、最后统一推一次,避免每建一个就重启 sing-box、反复重启触发 systemd 启动限流。
     */
    private R buildAndSaveInbound(InboundDto dto) {
        Node node = nodeMapper.selectById(dto.getNodeId());
        if (node == null) {
            return R.err("节点不存在");
        }
        String protocol = (dto.getProtocol() == null || dto.getProtocol().isEmpty())
                ? "shadowsocks" : dto.getProtocol().toLowerCase();

        java.util.Set<Integer> nodeUsedPorts = collectNodeUsedPorts(node.getId());
        Integer targetListenPort;
        if (dto.getListenPort() != null) {
            if (dto.getListenPort() < 1 || dto.getListenPort() > 65535) {
                return R.err("监听端口必须在 1-65535 范围内");
            }
            if (nodeUsedPorts.contains(dto.getListenPort())) {
                return R.err("监听端口 " + dto.getListenPort() + " 已被当前节点其他协议或转发占用");
            }
            targetListenPort = dto.getListenPort();
        } else {
            targetListenPort = allocateListenPort(node.getId(), nodeUsedPorts);
            if (targetListenPort == null) {
                return R.err("当前节点无可用监听端口(40000-65535 已耗尽)");
            }
        }

        // 通用字段(sing-box 一律 listen 127.0.0.1,公网口交给 gost 限速)
        Inbound in = new Inbound();
        in.setNodeId(node.getId());
        in.setProtocol(protocol);
        in.setListenPort(targetListenPort);
        in.setTag("in-" + node.getId() + "-" + in.getListenPort());
        in.setRemark(dto.getRemark());
        in.setLandingId(dto.getLandingId()); // 空=直连,有=中转(经该落地出网)
        in.setStatus(1);
        in.setCreatedTime(System.currentTimeMillis());
        in.setUpdatedTime(System.currentTimeMillis());

        // 按协议装配私有字段
        if ("shadowsocks".equals(protocol)) {
            // SS-2022:无 TLS、不依赖客户端指纹,绕开 reality 的后量子坑;单密码,用户靠 gost 口区分
            in.setSecurity("none");
            JSONObject cfg = new JSONObject();
            cfg.put("method", "2022-blake3-aes-256-gcm");
            cfg.put("password", genSsKey());
            in.setConfigJson(cfg.toJSONString());
        } else if ("vmess".equals(protocol)) {
            // VMess(TCP,无 TLS,无域名):无需密钥,用户 assign 时发 uuid
            in.setSecurity("none");
            // 传输层存进 configJson —— 那是现成的自由 JSON 列(shadowsocks 也用它),
            // 加字段不用改表。只认 ws,其它值一律当默认 TCP。
            if ("ws".equalsIgnoreCase(dto.getTransport())) {
                JSONObject tcfg = new JSONObject();
                tcfg.put("net", "ws");
                // 路径留空就随机生成:固定成 / 的 ws 节点是被主动探测扫出来的头号特征
                String path = sanitizeWsPath(dto.getWsPath());
                if (path == null || path.isEmpty()) {
                    path = "/" + UUID.randomUUID().toString().substring(0, 8);
                } else if (!path.startsWith("/")) {
                    path = "/" + path;
                }
                tcfg.put("path", path);
                String wsHost = sanitizeWsHost(dto.getWsHost());
                if (wsHost != null && !wsHost.isEmpty()) {
                    tcfg.put("host", wsHost);
                }
                in.setConfigJson(tcfg.toJSONString());
            }
        } else if ("socks".equals(protocol) || "http".equals(protocol)) {
            // SOCKS5 / HTTP 入站(无 TLS,强制账号密码认证;用户分配时按 uuid 派生 username + password)
            in.setSecurity("none");
        } else if ("https".equals(protocol) || "hysteria2".equals(protocol) || "tuic".equals(protocol) || "anytls".equals(protocol)) {
            // 自签 TLS(Hy2/TUIC 走 QUIC/UDP,AnyTLS/HTTPS 走 TCP;客户端 insecure);证书由节点端自动生成
            in.setSecurity("tls");
            String tlsSni = sanitizeSni(dto.getSni());
            in.setSni(tlsSni != null ? tlsSni : "www.bing.com");
        } else if ("vless".equals(protocol) || "trojan".equals(protocol)) {
            // VLESS / Trojan 均走 Reality(无域名):节点用 sing-box 生成 Reality 密钥对
            if (dto.getSni() == null || dto.getSni().isEmpty()) {
                return R.err("Reality 协议需要 SNI");
            }
            // 脏值(比如下拉的显示文字)会原样进 sing-box 的 server_name,握手必挂,这里最后卡一道
            String realSni = realitySni(dto.getSni());
            GostDto kp = SingboxUtil.GenerateRealityKeypair(node.getId(), null);
            // send_msg 返回的 GostDto 不设 code,判成功看 msg=="OK"(与 ForwardServiceImpl 一致)
            if (kp == null || !"OK".equals(kp.getMsg()) || kp.getData() == null) {
                return R.err("生成 Reality 密钥失败:" + (kp != null && kp.getMsg() != null ? kp.getMsg() : "节点无响应/超时"));
            }
            JSONObject kpData = JSON.parseObject(JSON.toJSONString(kp.getData()));
            String privateKey = kpData.getString("privateKey");
            String publicKey = kpData.getString("publicKey");
            if (privateKey == null || publicKey == null) {
                return R.err("Reality 密钥解析失败");
            }
            in.setSecurity("reality");
            in.setSni(realSni);
            String destSni = sanitizeSni(dto.getDest());
            in.setDest(destSni != null ? destSni : realSni);
            in.setPublicKey(publicKey);
            in.setPrivateKey(privateKey);
            in.setShortId(randomShortId());
        } else {
            return R.err("暂不支持的协议:" + protocol);
        }

        if (!this.save(in)) {
            return R.err("入站保存失败");
        }
        return R.ok(in);
    }

    /** 借壳域名默认值:apple 实测最稳,别换成 www.microsoft.com(上了后量子,Reality 握不上手) */
    private static final String DEFAULT_REALITY_SNI = "www.apple.com";

    /** 只允许域名字符的白名单,把「www.apple.com(默认,最稳)」这种带说明的整串挡在外面 */
    private static final java.util.regex.Pattern SNI_PATTERN = java.util.regex.Pattern
            .compile("^[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?(\\.[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?)+$");

    /**
     * 规范化 Reality 借壳域名。
     *
     * 前端下拉曾经把选项的显示文字(带中文说明)当值传上来,直接写进了 sing-box 的
     * server_name,结果 VLESS/Trojan 全部握不上手而其它协议正常 —— 这种脏值不能
     * 再有第二次,所以在落库前用域名白名单卡一道,不合格就退回默认值。
     */
    private String realitySni(String sni) {
        String s = sanitizeSni(sni);
        return s == null ? DEFAULT_REALITY_SNI : s;
    }

    /** 清洗 SNI:合法域名原样返回,脏值(带说明文字、空白等)一律返回 null 交给调用方兜默认 */
    private String sanitizeSni(String sni) {
        if (sni == null) {
            return null;
        }
        String s = sni.trim();
        return (!s.isEmpty() && SNI_PATTERN.matcher(s).matches()) ? s : null;
    }

    @Override
    public R oneClickCreate(Long nodeId, String sni) {
        Node node = nodeMapper.selectById(nodeId);
        if (node == null) {
            return R.err("节点不存在");
        }
        // 支持的协议一键全建。SS 用不了,已去掉。
        String realitySni = realitySni(sni);
        String[] protocols = {"vless", "trojan", "vmess", "hysteria2", "tuic", "anytls"};
        List<Object> created = new java.util.ArrayList<>();
        for (String p : protocols) {
            InboundDto dto = new InboundDto();
            dto.setNodeId(nodeId);
            dto.setProtocol(p);
            if ("vless".equals(p) || "trojan".equals(p)) {
                dto.setSni(realitySni);
            }
            R r = buildAndSaveInbound(dto); // 只入库,不推送(否则每个都重启 sing-box,7 次触发 systemd 限流)
            if (r.getCode() != 0) {
                return R.err("一键添加中断(" + p + "):" + r.getMsg() + "(已成功 " + created.size() + " 个)");
            }
            created.add(r.getData());
        }
        // 全部入库后,统一推一次配置(只重启一次 sing-box)
        R push = pushNodeSingbox(nodeId);
        if (push.getCode() != 0) {
            return R.err("一键添加已入库,但下发 sing-box 配置失败:" + push.getMsg());
        }
        return R.ok(created);
    }

    @Override
    public R oneClickRelay(Long nodeId, String link, String name, String sni) {
        Node node = nodeMapper.selectById(nodeId);
        if (node == null) {
            return R.err("前置机不存在");
        }
        // 内联建落地(粘贴的分享链接现场解析入库,不走"落地库"选择)
        com.admin.common.dto.LandingDto ldto = new com.admin.common.dto.LandingDto();
        ldto.setName((name == null || name.trim().isEmpty()) ? ("落地-" + node.getName()) : name.trim());
        ldto.setLink(link);
        R lr = landingService.createLanding(ldto);
        if (lr.getCode() != 0) {
            return R.err("落地解析失败:" + lr.getMsg());
        }
        Long landingId = ((com.admin.entity.Landing) lr.getData()).getId();
        // 和一键搭协议一样建全套,只是每个入站带上 landing_id → 流量经该落地出网
        String realitySni = realitySni(sni);
        String[] protocols = {"vless", "trojan", "vmess", "hysteria2", "tuic", "anytls"};
        List<Object> created = new java.util.ArrayList<>();
        for (String p : protocols) {
            InboundDto dto = new InboundDto();
            dto.setNodeId(nodeId);
            dto.setProtocol(p);
            dto.setLandingId(landingId);
            if ("vless".equals(p) || "trojan".equals(p)) {
                dto.setSni(realitySni);
            }
            R r = buildAndSaveInbound(dto);
            if (r.getCode() != 0) {
                return R.err("一键搭中转中断(" + p + "):" + r.getMsg() + "(已成功 " + created.size() + " 个)");
            }
            created.add(r.getData());
        }
        R push = pushNodeSingbox(nodeId);
        if (push.getCode() != 0) {
            return R.err("中转已入库,但下发 sing-box 配置失败:" + push.getMsg());
        }
        return R.ok(created);
    }

    @Override
    public R deleteInboundsByNode(Long nodeId, Boolean relay, Long landingId) {
        synchronized (packageGroupStore == null ? this : packageGroupStore) {
            return deleteInboundsAndGrants(nodeId, relay, landingId);
        }
    }

    private R deleteInboundsAndGrants(Long nodeId, Boolean relay, Long landingId) {
        // 只清该机的目标组:relay=true 清某落地的中转协议;否则清直连协议。避免从直连卡把中转也删了。
        QueryWrapper<Inbound> qw = new QueryWrapper<Inbound>().eq("node_id", nodeId);
        if (Boolean.TRUE.equals(relay)) {
            if (landingId != null) {
                qw.eq("landing_id", landingId);
            } else {
                qw.isNotNull("landing_id");
            }
        } else {
            qw.isNull("landing_id");
        }
        List<Inbound> inbounds = this.list(qw);
        if (inbounds == null || inbounds.isEmpty()) {
            if (packageGroupStore != null) packageGroupStore.deleteInbounds(nodeId, Boolean.TRUE.equals(relay), landingId);
            return R.ok();
        }
        List<String> failed = new java.util.ArrayList<>();
        boolean needFinalPush = inbounds.size() > 1;
        if (needFinalPush) {
            DEFER_SINGBOX_PUSH.set(Boolean.TRUE);
        }
        try {
            for (Inbound in : inbounds) {
                R r = deleteInbound(in.getId());
                if (r.getCode() != 0) {
                    failed.add("协议[" + in.getId() + "]" + r.getMsg());
                }
            }
        } finally {
            if (needFinalPush) {
                DEFER_SINGBOX_PUSH.remove();
            }
        }
        if (needFinalPush) {
            pushNodeSingbox(nodeId);
        }
        if (!failed.isEmpty()) {
            return R.err(String.join("\n", failed));
        }
        if (packageGroupStore != null) packageGroupStore.deleteInbounds(nodeId, Boolean.TRUE.equals(relay), landingId);
        return R.ok();
    }

    /**
     * 删协议/线路下的一条转发。返回 null = 删掉了(或库里早就没有这条转发,和以前一样直接清分配记录);
     * 否则是失败原因 —— 调用方据此保留 inbound_user。
     *
     * 节点离线 / 超时 / 连不上(没拿到 gost 的明确答复)时和老版本一样照删:库里的转发记录也一起删掉,
     * 节点重新连上、上报配置时 CheckGostConfigAsync 会把库里已经没有的服务/链/远端清掉。
     * (老版本这里转发记录会留在库里,节点上的服务因此永远不会被清。)
     * 只有节点在线、gost 回了 not found 以外的明确错误才拒绝;not found 由 deleteForward 当成功处理。
     */
    private String deleteForwardOrReason(Long forwardId) {
        return deleteForwardOrReason(forwardId, false);
    }

    private String deleteForwardOrReason(Long forwardId, boolean packageSync) {
        if (forwardMapper.selectById(forwardId) == null) {
            return null;
        }
        try {
            R r = packageSync ? forwardService.deleteForwardAsSystem(forwardId)
                    : forwardService.deleteForward(forwardId);
            if (r != null && r.getCode() == 0) {
                return null;
            }
            String msg = r == null ? null : r.getMsg();
            if (isNodeUnreachable(msg)) {
                forwardMapper.deleteById(forwardId);
                log.warn("删除转发[" + forwardId + "]时节点没答复(" + msg + "),照删库里记录,节点上的服务等它重连上报配置时清理");
                return null;
            }
            return msg == null ? "无响应" : msg;
        } catch (Exception e) {
            return e.getMessage();
        }
    }

    /**
     * 没拿到 gost 的答复:节点不在线 / 连接断了 / 等待超时 / 发送失败(WebSocketServer.send_msg 的原文),
     * 或者转发指向的隧道、节点记录已经没了(根本没法下发)。这些都不是 gost 回的错误。
     */
    static boolean isNodeUnreachable(String msg) {
        if (msg == null) {
            return true;
        }
        switch (msg) {
            case "节点不在线":
            case "节点连接已断开":
            case "等待响应超时":
            case "节点无响应":
            case "隧道不存在":
            case "入口节点不存在":
            case "出口节点不存在":
                return true;
            default:
                return msg.startsWith("发送消息失败");
        }
    }

    /** SS-2022 密钥:32 字节随机 → 标准 base64(带 padding),sing-box 的 password 要这个格式 */
    private String genSsKey() {
        byte[] b = new byte[32];
        new java.security.SecureRandom().nextBytes(b);
        return java.util.Base64.getEncoder().encodeToString(b);
    }

    @Override
    public R getInbounds() {
        List<Inbound> list = this.list();
        if (list != null) {
            for (Inbound in : list) {
                if (in != null) {
                    in.setPrivateKey(null);
                }
            }
        }
        return R.ok(list);
    }

    @Override
    public R deleteInbound(Long id) {
        synchronized (packageGroupStore == null ? this : packageGroupStore) {
            return deleteInboundAndGrants(id);
        }
    }

    private R deleteInboundAndGrants(Long id) {
        Inbound in = this.getById(id);
        if (in == null) {
            // 【已经没了 = 删成功】调用方要的结果是"这条不在了",而它已经不在了。
            // 报成失败没有任何好处:客户端会红字提示,用户以为出了问题、再点一次,
            // 于是再报一次。搭建半路失败留下过期列表时,这会连着弹一串红条。
            return R.ok("入站不存在,视为已删除");
        }
        List<InboundUser> users = inboundUserMapper.selectList(
                new QueryWrapper<InboundUser>().eq("inbound_id", id));
        List<String> failed = new java.util.ArrayList<>();
        java.util.Set<Long> removedUsers = new java.util.LinkedHashSet<>(); // 分配记录真删掉了的车友
        for (InboundUser u : users) {
            if (u.getGostForwardId() != null) {
                String reason = deleteForwardOrReason(u.getGostForwardId());
                if (reason != null) {
                    // 节点在线、gost 明确报错没删掉 → 保留分配记录(节点离线/超时照删,见 deleteForwardOrReason)
                    failed.add("转发[" + u.getGostForwardId() + "]" + reason);
                    continue;
                }
            }
            inboundUserMapper.deleteById(u.getId());
            if (packageGroupStore != null) {
                packageGroupStore.removeManualProtocol(u.getUserId(), LineKey.of(in.getNodeId(), in.getLandingId()), id);
            }
            removedUsers.add(u.getUserId());
        }
        if (!failed.isEmpty()) {
            for (Long uid : removedUsers) {
                nodeNameStore.deleteUserInbound(uid, id);
                clearLineAliasIfEmpty(uid, in.getNodeId(), in.getLandingId());
            }
            if (failed.size() < users.size()) {
                pushNodeSingbox(in.getNodeId()); // 已删掉的那几个用户要从 sing-box 里拿掉
            }
            return R.err("有 " + failed.size() + " 条转发没删掉,协议先保留,请稍后重试:" + String.join(";", failed));
        }
        this.removeById(id);
        if (packageGroupStore != null) {
            Long landingId = in.getLandingId();
            QueryWrapper<Inbound> remaining = new QueryWrapper<Inbound>().eq("node_id", in.getNodeId());
            if (landingId == null) remaining.isNull("landing_id");
            else remaining.eq("landing_id", landingId);
            if (baseMapper.selectCount(remaining) == 0) {
                packageGroupStore.deleteInbounds(in.getNodeId(), landingId != null, landingId);
            }
        }
        nodeNameStore.deleteInbound(id); // 吞异常,不影响删除
        // 和取消分配同一个口径:这是车友在这条线路上最后一个协议 → 线路别名也清掉
        // (清空某机器的协议走 deleteInboundsByNode → 逐条进这里,一样覆盖)
        for (Long uid : removedUsers) {
            clearLineAliasIfEmpty(uid, in.getNodeId(), in.getLandingId());
        }
        pushNodeSingbox(in.getNodeId());
        return R.ok();
    }

    @Override
    public R assignUser(InboundUserDto dto) {
        synchronized (packageGroupStore == null ? this : packageGroupStore) {
            return assignManualProtocol(dto);
        }
    }

    private R assignManualProtocol(InboundUserDto dto) {
        Inbound in = this.getById(dto.getInboundId());
        if (in == null) {
            return R.err("入站不存在");
        }
        User user = userMapper.selectById(dto.getUserId());
        if (user == null) {
            return R.err("用户不存在");
        }
        Node node = nodeMapper.selectById(in.getNodeId());
        if (node == null) {
            return R.err("节点不存在");
        }

        // 0. 查重:已给这个用户分过这个协议 → 直接返回现有链接 + 订阅,不重复建(避免重复占端口/转发)
        InboundUser existed = inboundUserMapper.selectOne(new QueryWrapper<InboundUser>()
                .eq("inbound_id", in.getId()).eq("user_id", user.getId()).last("limit 1"));
        // 【自愈】同 assignAllToUser:记录还在但转发没了 → 清掉孤儿,当没分配过重新走一遍。
        // 不然这里会直接 return 一个空链接,而且每次都返回空,用户无从下手。
        if (existed != null && (existed.getGostForwardId() == null
                || forwardMapper.selectById(existed.getGostForwardId()) == null)) {
            inboundUserMapper.deleteById(existed.getId());
            existed = null;
        }
        if (existed != null) {
            recordManualGrant(user.getId(), in);
            // 若前次分配时因节点瞬断未能把 UUID 推入 sing-box，重试分配时若节点在线则自动补推
            if (com.admin.common.utils.WebSocketServer.isNodeOnline(node.getId())) {
                R syncRes = pushNodeSingbox(node.getId());
                if (syncRes.getCode() != 0 && !isNodeUnreachable(syncRes.getMsg())) {
                    return syncRes;
                }
            }
            Forward f = existed.getGostForwardId() != null ? forwardMapper.selectById(existed.getGostForwardId()) : null;
            JSONObject result = new JSONObject();
            result.put("inboundUserId", existed.getId());
            result.put("link", f != null ? buildClientLink(in, existed, node, f) : "");
            result.put("subToken", getOrCreateLineSubToken(user.getId(), node.getId(), in.getLandingId()));
            return R.ok(result);
        }

        // 1. 确保该节点有一条端口转发隧道(入口机=该节点)
        Tunnel tunnel = ensurePortForwardTunnel(node.getId());
        if (tunnel == null) {
            return R.err("创建入站转发隧道失败");
        }

        // 2. 生成凭证(uuid 给 vless/vmess,password 给 trojan)
        String uuid = UUID.randomUUID().toString();
        String password = UUID.randomUUID().toString().replace("-", "");

        // 2.5 若选了限速规则,下发【车友专属】限速器(mode=0 服务级 `$`,TCP+UDP 都限、车友间独立)
        Integer userLimiter = null;
        if (dto.getSpeedId() != null) {
            userLimiter = perUserLimiterName(user.getId());
            R lr = speedLimitService.pushUserLimiter(dto.getSpeedId(), userLimiter.longValue(), node.getId());
            if (lr.getCode() != 0) {
                return R.err("下发限速器失败:" + lr.getMsg());
            }
        }

        // 3. 建该用户的 gost 前置转发(远程=127.0.0.1:入站口,绑限速/到期,归属车友)
        ForwardDto fdto = new ForwardDto();
        fdto.setName("inbound-" + in.getId() + "-user-" + user.getId());
        fdto.setTunnelId(tunnel.getId().intValue());
        fdto.setRemoteAddr("127.0.0.1:" + in.getListenPort());
        fdto.setStrategy("fifo");
        fdto.setSpeedId(userLimiter); // 转发引用车友专属限速器
        fdto.setExpTime(dto.getExpTime());
        R fr = createForwardAutoPort(fdto, user, node.getId()); // 端口被占自动上移
        if (fr.getCode() != 0 || fr.getData() == null) {
            return R.err("建转发失败:" + fr.getMsg());
        }
        Forward forward = (Forward) fr.getData();

        // 4. 流量配额写到用户(可空=不改)
        if (dto.getFlow() != null) {
            user.setFlow(dto.getFlow());
            userMapper.updateById(user);
        }

        // 5. 存 inbound_user(带该【线路】的订阅 token:车友×机器×落地组一条)
        String subToken = getOrCreateLineSubToken(user.getId(), node.getId(), in.getLandingId());

        InboundUser iu = new InboundUser();
        iu.setInboundId(in.getId());
        iu.setUserId(user.getId());
        iu.setUuid(uuid);
        iu.setPassword(password);
        iu.setSubToken(subToken);
        iu.setGostForwardId(forward.getId());
        iu.setStatus(1);
        iu.setCreatedTime(System.currentTimeMillis());
        inboundUserMapper.insert(iu);

        recordManualGrant(user.getId(), in);

        // 6. 重推 sing-box 配置(users 里加上这个 uuid)
        R push = pushNodeSingbox(node.getId());
        if (push.getCode() != 0) {
            return push;
        }

        // 7. 出客户端链接(地址=该转发的公网口,被限速)+ 该用户的订阅 token
        String link = buildClientLink(in, iu, node, forward);

        JSONObject result = new JSONObject();
        result.put("inboundUserId", iu.getId());
        result.put("uuid", uuid);
        result.put("port", forward.getInPort());
        result.put("link", link);
        result.put("subToken", subToken);
        return R.ok(result);
    }

    @Override
    public R assignAllToUser(InboundUserDto dto) {
        synchronized (packageGroupStore == null ? this : packageGroupStore) {
            return assignManualLine(dto);
        }
    }

    private void recordManualGrant(Long userId, Inbound in) {
        if (packageGroupStore != null) {
            packageGroupStore.recordManual(userId, LineKey.of(in.getNodeId(), in.getLandingId()), List.of(in.getId()),
                    lineInboundUsers(userId, in.getNodeId(), in.getLandingId()).stream().map(InboundUser::getInboundId).toList());
        }
    }

    private R assignManualLine(InboundUserDto dto) {
        User user = userMapper.selectById(dto.getUserId());
        if (user == null) {
            return R.err("用户不存在");
        }
        // 分配的是「直连组」还是「某落地的中转组」——同一台机器的直连、每个落地各算一条独立线路/订阅
        boolean relay = Boolean.TRUE.equals(dto.getRelay());
        Long groupLanding = relay ? dto.getLandingId() : null;
        if (relay && groupLanding == null) {
            return R.err("中转分配缺落地");
        }
        QueryWrapper<Inbound> qw = new QueryWrapper<>();
        if (dto.getNodeId() != null) {
            qw.eq("node_id", dto.getNodeId());
        }
        if (relay) {
            qw.eq("landing_id", groupLanding);   // 中转组:该落地的协议
        } else {
            qw.isNull("landing_id");             // 直连组:本机出网的协议
        }
        List<Inbound> inbounds = this.list(qw);
        // 协议级分配:只保留选中的入站(同属这条线路);空=整条线路全部协议。
        // 线路额度/到期照常在下面按 dto.flow/expTime 写 InboundLine,和整条分配完全一致。
        if (dto.getInboundIds() != null && !dto.getInboundIds().isEmpty()) {
            java.util.Set<Long> pick = new java.util.HashSet<>(dto.getInboundIds());
            inbounds = inbounds.stream().filter(x -> pick.contains(x.getId())).collect(java.util.stream.Collectors.toList());
        }
        if (inbounds.isEmpty()) {
            return R.err(relay ? "这条中转还没有协议" : "这台机器还没有直连协议,先去「一键添加」");
        }
        // 订阅按【线路】= 车友 × 机器 × 落地组:一组共享一条订阅 token;车友可有很多条线路
        java.util.Map<Long, String> lineTokens = new java.util.HashMap<>();
        // 线路记录(流量配额/到期都记在它上面)必须在循环【之前】建好/更新:
        // 重新分配(续费、改配额)时协议往往已经全都分过了,循环会整个跳过,
        // 那样新填的配额和到期就永远写不进去 —— 用户那边看着"改了没反应"。
        if (dto.getNodeId() != null) {
            lineTokens.put(dto.getNodeId(),
                    getOrCreateLine(user.getId(), dto.getNodeId(), groupLanding, dto.getFlow(), dto.getExpTime()).getSubToken());
        }
        // 车友专属限速器(每车友唯一;每节点只推一次,该机所有协议共享;TCP+UDP 都靠服务级 `$` 限住、车友间独立)
        Integer userLimiter = (dto.getSpeedId() != null) ? perUserLimiterName(user.getId()) : null;
        java.util.Set<Long> affectedNodes = new java.util.HashSet<>();
        java.util.Set<Long> limiterPushedNodes = new java.util.HashSet<>();
        // 本次分配里已确认「机器上被别的程序占了」的端口,按节点分开记。
        // 一台机 6 个协议逐个分配,不共享的话每个协议都要把同一批被占端口重新踩一遍,
        // 而每踩一次就是一个最多 10 秒的节点往返 —— 分配卡死主要卡在这。
        java.util.Map<Long, java.util.Set<Integer>> busyPortsByNode = new java.util.HashMap<>();
        long nowMs = System.currentTimeMillis();
        boolean userAccountBlocked = com.admin.common.utils.AccountLimits.accountBlocked(user, nowMs);
        int assigned = 0, skipped = 0, updated = 0;
        String firstError = null;
        for (Inbound in : inbounds) {
            if (in.getStatus() != null && in.getStatus() == 0) {
                continue;
            }
            InboundUser existed = inboundUserMapper.selectOne(new QueryWrapper<InboundUser>()
                    .eq("inbound_id", in.getId()).eq("user_id", user.getId()).last("limit 1"));
            // 【自愈】分配记录还在,但它指向的转发已经不在了(转发所在的隧道被整条删掉时就会这样)。
            // 这种状态下链接是空的、订阅里一条都没有,而下面那段"续费"只会去 update 一条
            // 不存在的记录 —— 点多少次「一键全协议」都修不回来。先把孤儿记录清掉,
            // 让它走下面的正常分配路径重建(会重新建转发、重新出链接)。
            if (existed != null && (existed.getGostForwardId() == null
                    || forwardMapper.selectById(existed.getGostForwardId()) == null)) {
                inboundUserMapper.deleteById(existed.getId());
                existed = null;
            }
            if (existed != null) {
                recordManualGrant(user.getId(), in);
                skipped++;
                if (in.getNodeId() != null && DIRTY_SINGBOX_NODES.contains(in.getNodeId())
                        && com.admin.common.utils.WebSocketServer.isNodeOnline(in.getNodeId())) {
                    affectedNodes.add(in.getNodeId());
                }
                // 已分过这个协议 → 不能只是跳过。重新分配 = 续费 / 改配置,
                // 得把新的限速和到期落到【已有的转发】上并重推 gost,否则改了等于没改。
                if (existed.getGostForwardId() != null && (userLimiter != null || dto.getExpTime() != null)) {
                    Node n = nodeMapper.selectById(in.getNodeId());
                    if (n != null) {
                        if (userLimiter != null && !limiterPushedNodes.contains(n.getId())) {
                            R lr = speedLimitService.pushUserLimiter(dto.getSpeedId(), userLimiter.longValue(), n.getId());
                            if (lr.getCode() == 0) {
                                limiterPushedNodes.add(n.getId());
                            } else if (firstError == null) {
                                firstError = "下发限速器失败:" + lr.getMsg();
                            }
                        }
                        Forward f = forwardMapper.selectById(existed.getGostForwardId());
                        if (f != null) {
                            boolean wasPaused = f.getStatus() != null && f.getStatus() == 0;
                            if (userLimiter != null) {
                                f.setSpeedId(userLimiter);
                            }
                            if (dto.getExpTime() != null) {
                                f.setExpTime(dto.getExpTime());
                            }
                            if (!userAccountBlocked) {
                                f.setStatus(1); // 账号未被总闸拦截时,续费后恢复
                            }
                            f.setUpdatedTime(System.currentTimeMillis());
                            forwardMapper.updateById(f);
                            try {
                                forwardService.updateForwardA(f); // 重推 gost,让新限速立刻生效
                                if (userAccountBlocked && wasPaused) {
                                    // updateForwardA 会在 gost 侧拉起服务;若账号总闸仍挡着,需保持暂停并登记待恢复
                                    forwardService.pauseForward(f.getId());
                                    if (accountPauseStore != null) {
                                        accountPauseStore.record(f, accountBlockReason(user, nowMs));
                                    }
                                }
                            } catch (Exception e) {
                                if (firstError == null) firstError = "更新转发失败:" + e.getMessage();
                            }
                            updated++;
                        }
                    }
                }
                continue;
            }
            Node node = nodeMapper.selectById(in.getNodeId());
            if (node == null) {
                skipped++;
                continue;
            }
            // 该节点上这个车友的限速器只推一次,后面这台机器的所有协议共享它(避免每协议重推破坏共享)
            if (userLimiter != null && !limiterPushedNodes.contains(node.getId())) {
                R lr = speedLimitService.pushUserLimiter(dto.getSpeedId(), userLimiter.longValue(), node.getId());
                if (lr.getCode() != 0) {
                    if (firstError == null) firstError = "下发限速器失败:" + lr.getMsg();
                    skipped++;
                    continue;
                }
                limiterPushedNodes.add(node.getId());
            }
            // 这条线路(机器×落地组)的记录:承载订阅 token + 该线路的流量配额/到期;该组所有协议共享
            String subToken = lineTokens.computeIfAbsent(node.getId(),
                    nid -> getOrCreateLine(user.getId(), nid, groupLanding, dto.getFlow(), dto.getExpTime()).getSubToken());
            R r = assignOneNoPush(in, node, user, userLimiter, dto.getExpTime(), subToken,
                    busyPortsByNode.computeIfAbsent(node.getId(), k -> new java.util.HashSet<>()));
            if (r.getCode() != 0) {
                if (firstError == null) firstError = r.getMsg();
                skipped++;
                continue;
            }
            recordManualGrant(user.getId(), in);
            affectedNodes.add(node.getId());
            assigned++;
        }
        // 每个受影响的节点只推一次配置(避免反复重启)，并捕获推送失败原因以免静默漏下发
        for (Long nid : affectedNodes) {
            R pushRes = pushNodeSingbox(nid);
            if (pushRes.getCode() != 0 && firstError == null) {
                firstError = pushRes.getMsg();
            }
        }
        // 结果里带回这条线路的订阅 token(机器卡分配 = 单机单落地组)
        String resultToken = (dto.getNodeId() != null)
                ? lineTokens.computeIfAbsent(dto.getNodeId(),
                        nid -> getOrCreateLine(user.getId(), nid, groupLanding, dto.getFlow(), dto.getExpTime()).getSubToken())
                : (lineTokens.isEmpty() ? null : lineTokens.values().iterator().next());
        if (assigned == 0) {
            if (firstError == null && skipped > 0) {
                // 协议早就分过了 → 这次是续费/改配置(配额和到期已写到线路,限速已重推到已有转发)
                JSONObject r2 = new JSONObject();
                r2.put("subToken", resultToken);
                r2.put("assigned", 0);
                r2.put("skipped", skipped);
                r2.put("updated", updated);
                return R.ok(r2);
            }
            return R.err(firstError != null ? ("分配失败:" + firstError) : "没有可分配的协议(可能都已分配过)");
        }
        JSONObject result = new JSONObject();
        result.put("subToken", resultToken);
        result.put("assigned", assigned);
        result.put("skipped", skipped);
        result.put("updated", updated);
        result.put("firstError", firstError);
        return R.ok(result);
    }

    /** 给某用户在某入站上建凭证+转发,但不推 sing-box(批量分配时最后统一推)。limiterName=车友专属限速器名(调用方已推好) */
    private R assignOneNoPush(Inbound in, Node node, User user, Integer limiterName, Long expTime, String subToken) {
        return assignOneNoPush(in, node, user, limiterName, expTime, subToken, new java.util.HashSet<>());
    }

    private R assignOneNoPush(Inbound in, Node node, User user, Integer limiterName, Long expTime, String subToken,
                              java.util.Set<Integer> knownBusyPorts) {
        return assignOneNoPush(in, node, user, limiterName, expTime, subToken, knownBusyPorts, null);
    }

    private R assignOneNoPush(Inbound in, Node node, User user, Integer limiterName, Long expTime,
                              String subToken, java.util.Set<Integer> knownBusyPorts, InboundUser existing) {
        Tunnel tunnel = ensurePortForwardTunnel(node.getId());
        if (tunnel == null) {
            return R.err("创建入站转发隧道失败");
        }
        String uuid = UUID.randomUUID().toString();
        String password = UUID.randomUUID().toString().replace("-", "");
        ForwardDto fdto = new ForwardDto();
        fdto.setName("inbound-" + in.getId() + "-user-" + user.getId());
        fdto.setTunnelId(tunnel.getId().intValue());
        fdto.setRemoteAddr("127.0.0.1:" + in.getListenPort());
        fdto.setStrategy("fifo");
        fdto.setSpeedId(limiterName); // 转发引用车友专属限速器
        fdto.setExpTime(expTime);
        R fr = createForwardAutoPort(fdto, user, node.getId(), knownBusyPorts); // 端口被占自动上移
        if (fr.getCode() != 0 || fr.getData() == null) {
            return R.err("建转发失败:" + fr.getMsg());
        }
        Forward forward = (Forward) fr.getData();
        InboundUser iu = existing == null ? new InboundUser() : existing;
        iu.setGostForwardId(forward.getId());
        if (existing == null) {
            iu.setInboundId(in.getId());
            iu.setUserId(user.getId());
            iu.setUuid(uuid);
            iu.setPassword(password);
            iu.setSubToken(subToken);
            iu.setStatus(1);
            iu.setCreatedTime(System.currentTimeMillis());
            inboundUserMapper.insert(iu);
        } else {
            inboundUserMapper.updateById(iu);
        }
        return R.ok(iu);
    }

    /**
     * 「全部线路」聚合订阅:把该车友所有【未停用线路】的节点拼成一条订阅。
     *
     * 两个刻意的取舍:
     * 1. 节点名带线路前缀([机器名] / [机器名→落地名]),否则十几个节点混在一起
     *    根本分不清哪个是哪条线路的出口。
     * 2. 停用的线路直接不出现在订阅里,而不是留着让人连不上 —— 车友更新订阅
     *    发现少了一组,配合前缀能立刻知道是哪条到期/跑满了。
     *
     * 不返回 subscription-userinfo 流量头:多条线路各有各的配额,只能报一组数字,
     * 报哪条都是误导。用量按线路看面板的「我的订阅」,那里是准的。
     */
    private String buildAggregateSubscription(User u) {
        if (com.admin.common.utils.AccountLimits.accountBlocked(u, System.currentTimeMillis())) {
            return "";
        }
        List<InboundUser> ius = inboundUserMapper.selectList(
                new QueryWrapper<InboundUser>().eq("user_id", u.getId()));
        List<String> links = new java.util.ArrayList<>();
        java.util.Map<Long, Inbound> inboundMap = preloadInboundsForUsers(ius);
        java.util.Map<Long, Forward> forwardMap = preloadForwardsForUsers(ius);
        java.util.Map<Long, Node> nodeCache = preloadNodesForInbounds(inboundMap.values());
        java.util.Map<Long, String> landingNames = preloadLandingNamesForInbounds(inboundMap.values());
        java.util.Map<String, InboundLine> userLinesMap = preloadUserLines(u.getId());
        java.util.Map<Integer, java.util.Optional<Tunnel>> tunnelCache = new HashMap<>();
        SubNames.UserNames names = nodeNameStore.load(u.getId());

        for (InboundUser iu : ius) {
            if (iu.getStatus() != null && iu.getStatus() == 0) {
                continue;
            }
            Inbound in = inboundMap.get(iu.getInboundId());
            if (in == null || iu.getGostForwardId() == null) {
                continue;
            }
            Long lid = in.getLandingId();
            String lineKey = in.getNodeId() + "|" + (lid == null ? 0L : lid);
            InboundLine line = userLinesMap.get(lineKey);
            if (line != null && line.getStatus() != null && line.getStatus() == 0) {
                continue;
            }
            Node node = nodeCache.get(in.getNodeId());
            if (node == null) {
                continue;
            }
            Forward forward = forwardMap.get(iu.getGostForwardId());
            if (forward == null) {
                continue;
            }
            String ln = lid == null ? null : landingNameCached(lid, landingNames);
            SubNames.Name nm = SubNames.resolve(in.getProtocol(), in.getRemark(), node.getName(), ln,
                    lid != null, true, names.line(in.getNodeId(), lid), names.inbound(in.getId()));

            addSubLinks(links, in, iu, node, forward, nm, subTunnel(node, forward, tunnelCache));
        }
        // 【转发】分给该车友的转发也进这条聚合订阅。
        // 为什么只在聚合订阅里出现:转发不属于任何一条"线路"(线路 = 机器 × 落地组),
        // 塞进某条线路订阅要么找不到归属、要么在多条里重复。
        // 链接是分配时客户端算好推上来的(见 ForwardServiceImpl.setForwardClientLink 的注释),
        // 这里原样吐出;没推过链接的(车主自己的转发、或目标是裸 host:port 拼不出链接的)自然跳过。
        // 暂停的转发不出现,和线路停用同样的道理 —— 留着只会让人连不上还不知道为什么。
        // 【为什么要 try 起来】client_link 是 SchemaMigration 补的列,而那个迁移
        // 失败时只记日志、不抛(设计如此:不能因为迁移失败让面板起不来)。
        // 万一这列没建成,这里的 isNotNull 会抛 Unknown column ——
        // 整条聚合订阅跟着崩,协议节点一并没了。为了几条转发让车友全断,不划算。
        try {
            for (Forward fwd : forwardMapper.selectList(new QueryWrapper<Forward>()
                    .eq("user_id", u.getId().intValue()).isNotNull("client_link"))) {
                if (fwd.getStatus() != null && fwd.getStatus() != 1) {
                    continue;
                }
                String cl = fwd.getClientLink();
                if (cl != null && !cl.trim().isEmpty()) {
                    // 车友给这条转发起了名就在这里套上(客户端每次展开都会重推 client_link,
                    // 存进库的话会被冲掉);没起名原样输出,逐字节不变
                    String fname = names.forward(fwd.getId());
                    links.add(fname == null ? cl.trim() : SubNames.applyForwardName(cl.trim(), fname));
                }
            }
        } catch (Exception e) {
            log.warn("聚合订阅取转发链接失败(client_link 列可能没建成),本次只输出协议节点: " + e.getMessage());
        }
        String joined = String.join("\n", links);
        return java.util.Base64.getEncoder()
                .encodeToString(joined.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /**
     * Clash / Mihomo 订阅(YAML)。
     *
     * 和 buildSubscription 走同一套数据,只是输出格式不同 —— Mihomo 系客户端
     * (Clash Verge Rev、ClashMeta)不认 base64 链接列表,贴进去是空的。
     * token 既可能是聚合订阅的,也可能是单条线路的,两种都支持。
     */
    private static String emptyClashYaml() {
        StringBuilder empty = new StringBuilder();
        empty.append("proxies: []").append(System.lineSeparator());
        empty.append("proxy-groups: []").append(System.lineSeparator());
        empty.append("rules:").append(System.lineSeparator());
        empty.append("  - MATCH,DIRECT").append(System.lineSeparator());
        return empty.toString();
    }

    private boolean isUserBlockedIfPresent(Long userId, java.util.Map<Long, Boolean> cache, long now) {
        if (userId == null) {
            return false;
        }
        return cache.computeIfAbsent(userId, uid -> {
            User owner = userMapper.selectById(uid);
            return owner != null && com.admin.common.utils.AccountLimits.accountBlocked(owner, now);
        });
    }

    @Override
    public String buildClashSubscription(String token) {
        return buildClashSubscription(token, false);
    }

    @Override
    public String buildFlClashPreset(String token) {
        if (token == null || token.isEmpty()) {
            return "";
        }
        User aggregateUser = userMapper.selectOne(
                new QueryWrapper<User>().eq("all_sub_token", token).last("limit 1"));
        // 此预设仅面向「全部线路」入口；单线路 token 应继续使用原有 Clash 规则。
        if (aggregateUser == null || com.admin.common.utils.AccountLimits.accountBlocked(
                aggregateUser, System.currentTimeMillis())) {
            return emptyClashYaml();
        }
        return buildClashSubscription(token, true);
    }

    private String buildClashSubscription(String token, boolean googleChatGptPreset) {
        if (token == null || token.isEmpty()) {
            return "";
        }
        long now = System.currentTimeMillis();
        List<InboundUser> ius;
        User aggUser = userMapper.selectOne(
                new QueryWrapper<User>().eq("all_sub_token", token).last("limit 1"));
        if (aggUser != null) {
            if (com.admin.common.utils.AccountLimits.accountBlocked(aggUser, now)) {
                return emptyClashYaml();
            }
            ius = inboundUserMapper.selectList(new QueryWrapper<InboundUser>().eq("user_id", aggUser.getId()));
        } else {
            ius = inboundUserMapper.selectList(new QueryWrapper<InboundUser>().eq("sub_token", token));
        }

        List<java.util.Map<String, Object>> proxies = new java.util.ArrayList<>();
        java.util.Set<String> usedNames = ClashUtil.newNameSet();
        List<Runnable> pendingV6 = new java.util.ArrayList<>();
        java.util.Map<String, Boolean> lineStopped = new HashMap<>();
        java.util.Map<Long, Boolean> userBlocked = new HashMap<>();
        java.util.Map<Long, Inbound> inboundMap = preloadInboundsForUsers(ius);
        java.util.Map<Long, Forward> forwardMap = preloadForwardsForUsers(ius);
        java.util.Map<Long, Node> nodeCache = preloadNodesForInbounds(inboundMap.values());
        java.util.Map<Long, String> landingNames = aggUser != null
                ? preloadLandingNamesForInbounds(inboundMap.values()) : new HashMap<>();
        java.util.Map<String, InboundLine> aggLinesMap = aggUser != null ? preloadUserLines(aggUser.getId()) : null;
        java.util.Map<Long, SubNames.UserNames> namesByUser = new HashMap<>();
        java.util.Map<Integer, java.util.Optional<Tunnel>> tunnelCache = new HashMap<>();

        for (InboundUser iu : ius) {
            if (iu.getStatus() != null && iu.getStatus() == 0) {
                continue;
            }
            if (aggUser == null && isUserBlockedIfPresent(iu.getUserId(), userBlocked, now)) {
                continue;
            }
            Inbound in = inboundMap.get(iu.getInboundId());
            if (in == null || iu.getGostForwardId() == null) {
                continue;
            }
            Long lid = in.getLandingId();
            String lineKey = in.getNodeId() + "|" + (lid == null ? 0L : lid);
            Boolean stopped = lineStopped.get(lineKey);
            if (stopped == null) {
                InboundLine line = aggLinesMap != null ? aggLinesMap.get(lineKey) : getLine(iu.getUserId(), in.getNodeId(), lid);
                stopped = (line != null && line.getStatus() != null && line.getStatus() == 0);
                lineStopped.put(lineKey, stopped);
            }
            if (stopped) {
                continue;
            }
            Node node = nodeCache.get(in.getNodeId());
            if (node == null) {
                continue;
            }
            Forward forward = forwardMap.get(iu.getGostForwardId());
            if (forward == null) {
                continue;
            }

            // 名字规则和链接订阅是同一个函数(SubNames.resolve):聚合订阅带线路前缀,单条不带;
            // 两种订阅里同一个节点应该叫同一个名字,不然车友对不上。
            SubNames.UserNames names = namesByUser.computeIfAbsent(iu.getUserId(), nodeNameStore::load);
            String ln = (aggUser != null && lid != null) ? landingNameCached(lid, landingNames) : null;
            String remark = SubNames.resolve(in.getProtocol(), in.getRemark(), node.getName(), ln,
                    lid != null, aggUser != null, names.line(in.getNodeId(), lid), names.inbound(in.getId())).text;

            addClashProxies(proxies, usedNames, in, iu, node, forward, remark,
                    subTunnel(node, forward, tunnelCache), pendingV6);
        }
        pendingV6.forEach(Runnable::run);
        if (proxies.isEmpty()) {
            // 空 proxies 的配置 Mihomo 会直接报错。给一条 DIRECT 占位,
            // 至少订阅能导进去,车友看到的是「没有节点」而不是「订阅损坏」。
            return emptyClashYaml();
        }
        return googleChatGptPreset
                ? ClashUtil.buildGoogleChatGptConfig(proxies)
                : ClashUtil.buildConfig(proxies);
    }

    /** Clash 一条入站:正常那条;双栈都出时紧跟一条 server=裸 IPv6、名字带「 v6」的(分组由 buildConfig 按 proxies 全量生成) */
    static void addClashProxies(List<java.util.Map<String, Object>> proxies, java.util.Set<String> usedNames,
                                Inbound in, InboundUser iu, Node node, Forward forward, String remark, Tunnel tunnel) {
        List<Runnable> pendingV6 = new java.util.ArrayList<>();
        addClashProxies(proxies, usedNames, in, iu, node, forward, remark, tunnel, pendingV6);
        pendingV6.forEach(Runnable::run);
    }

    /**
     * 先只出 v4 那条(名字照旧);v6 那条放进 pendingV6,等整份订阅的 v4 名字全部占好以后再跑,
     * 名字 = v4 实际用的名字 + 「 v6」再去重 —— 开双栈永远不会改动任何一条 v4 节点的名字
     * (比如车友另有一个就叫「X v6」的节点)。v6 那条插在自己 v4 那条后面。
     */
    /** 是否为不加入订阅、单独卡片展示的独立代理协议（SOCKS5 / HTTP / HTTPS） */
    static boolean isStandaloneProxy(String protocol) {
        if (protocol == null) return false;
        String p = protocol.toLowerCase();
        return "socks".equals(p) || "http".equals(p) || "https".equals(p);
    }

    static void addClashProxies(List<java.util.Map<String, Object>> proxies, java.util.Set<String> usedNames,
                                Inbound in, InboundUser iu, Node node, Forward forward, String remark,
                                Tunnel tunnel, List<Runnable> pendingV6) {
        if (in != null && isStandaloneProxy(in.getProtocol())) {
            // SOCKS5 / HTTP / HTTPS 不加入订阅链接，改由前端单独展示
            return;
        }
        String v6Only = listensV6(in, tunnel) && v6OnlySub(node) ? dualV6Host(node) : null;
        if (v6Only != null) {
            // 「只出 v6」:这里先占位(不占任何名字),等整份订阅的 v4 名字全部占好以后,
            // 再按「原名 + v6」取名填进占位 —— 和双栈一样,永远不会改动别的 v4 节点的名字。
            // clashProxy 返回 null 只取决于协议(和地址无关),先用原名试一次,出不了就和以前一样整条跳过
            if (clashProxy(remark, in, iu, v6Only, forward) == null) {
                return;
            }
            java.util.Map<String, Object> slot = new java.util.HashMap<>();
            proxies.add(slot);
            pendingV6.add(() -> {
                java.util.Map<String, Object> p6 = clashProxy(
                        ClashUtil.uniqueName(remark + " v6", usedNames), in, iu, v6Only, forward);
                for (int i = 0; i < proxies.size(); i++) {
                    if (proxies.get(i) == slot) {
                        // 预检过同一协议 / 地址,p6 不会是 null;万一以后 toProxy 改了,拿掉占位,别留空条目
                        if (p6 == null) {
                            proxies.remove(i);
                        } else {
                            proxies.set(i, p6);
                        }
                        break;
                    }
                }
            });
            return;
        }
        java.util.Map<String, Object> proxy = clashProxy(ClashUtil.uniqueName(remark, usedNames), in, iu, linkHost(node), forward);
        if (proxy == null) {
            return;
        }
        proxies.add(proxy);
        String v6 = listensV6(in, tunnel) ? dualV6Host(node) : null;
        if (v6 != null) {
            pendingV6.add(() -> {
                java.util.Map<String, Object> p6 = clashProxy(
                        ClashUtil.uniqueName(proxy.get("name") + " v6", usedNames), in, iu, v6, forward);
                if (p6 == null) {
                    return;
                }
                int at = proxies.size();
                for (int i = 0; i < proxies.size(); i++) {
                    if (proxies.get(i) == proxy) {
                        at = i + 1;
                        break;
                    }
                }
                proxies.add(at, p6);
            });
        }
    }

    static String shadowsocksConnectHost(JSONObject cfg, String original) {
        String address = cfg.getString("connectIpv4");
        if (original != null && original.contains(":")) {
            return original;
        }
        if (address == null || !address.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) {
            return original;
        }
        for (String part : address.split("\\.")) {
            if (Integer.parseInt(part) <= 255 && (part.length() <= 1 || !part.startsWith("0"))) continue;
            return original;
        }
        return address;
    }

    private static java.util.Map<String, Object> clashProxy(String name, Inbound in, InboundUser iu,
                                                            String ip, Forward forward) {
        String ssMethod = null;
        String proxyPassword = iu.getPassword();
        if ("shadowsocks".equals(in.getProtocol())) {
            JSONObject cfg = JSON.parseObject(in.getConfigJson() == null ? "{}" : in.getConfigJson());
            ssMethod = cfg.getString("method");
            proxyPassword = cfg.getString("password");
            ip = shadowsocksConnectHost(cfg, ip);
        }
        // vmess 可能带 ws:和链接订阅读同一份 configJson,两边必须一致
        String wsPath = null, wsHost = null;
        if ("vmess".equalsIgnoreCase(in.getProtocol()) && in.getConfigJson() != null
                && !in.getConfigJson().isEmpty()) {
            JSONObject vc = JSON.parseObject(in.getConfigJson());
            if ("ws".equalsIgnoreCase(vc.getString("net"))) {
                wsPath = vc.getString("path");
                wsHost = vc.getString("host");
            }
        }
        java.util.Map<String, Object> proxy = ClashUtil.toProxy(
                in.getProtocol(),
                name,
                ip, forward.getInPort(),
                iu.getUuid(), proxyPassword, in.getSni(),
                in.getPublicKey(), in.getShortId(), ssMethod,
                wsPath, wsHost);
        if ("vmess".equalsIgnoreCase(in.getProtocol()) && wsPath != null) {
            VmessTlsIngress.apply(proxy, JSON.parseObject(in.getConfigJson()), forward.getInPort());
        }
        return proxy;
    }

    /** 取(必要时生成)该车友的「全部线路」聚合订阅 token */
    private String ensureAllSubToken(User u) {
        if (u.getAllSubToken() != null && !u.getAllSubToken().isEmpty()) {
            return u.getAllSubToken();
        }
        String t = UUID.randomUUID().toString().replace("-", "");
        u.setAllSubToken(t);
        userMapper.updateById(u);
        return t;
    }

    /** 按协议为某个入站用户拼客户端链接(assignUser 与订阅共用) */
    private String buildClientLink(Inbound in, InboundUser iu, Node node, Forward forward) {
        // 分配接口回给管理员的那条链接:不带车友名字,和以前一样
        return buildClientLink(in, iu, node, forward, SubNames.resolve(in.getProtocol(), in.getRemark(),
                null, null, in.getLandingId() != null, false, null, null));
    }

    /** 落地名(聚合订阅前缀 / 节点名弹窗用);落地记录没了显示「落地#id」,和以前一致 */
    private String landingNameCached(Long lid, java.util.Map<Long, String> cache) {
        String ln = cache.get(lid);
        if (ln == null) {
            com.admin.entity.Landing l = landingMapper.selectById(lid);
            ln = (l != null && l.getName() != null) ? l.getName() : ("落地#" + lid);
            cache.put(lid, ln);
        }
        return ln;
    }

    /**
     * nm:SubNames.resolve 算好的名字(三处订阅共用一个函数)。
     * 【改过名就完全听用户的】前缀本来是帮忙区分用的,但用户一旦主动改过名(全局 remark),
     * 再往前面塞"面板机→澳大利亚 "就是帮倒忙 —— 这条规则也在 resolve 里。
     * 用到车友自己设置的名字时,# 后面改用 %20 编码空格(老名字逐字节不变,见 SubNames.encodeFragment)。
     */
    private String buildClientLink(Inbound in, InboundUser iu, Node node, Forward forward, SubNames.Name nm) {
        return clientLink(in, iu, linkHost(node), forward, nm.text, nm.userSet);
    }

    /**
     * 订阅里一条入站的链接:先正常那条;节点开了「订阅出 IPv6」且「双栈都出」时紧跟一条 v6 的。
     * 节点选了「只出 v6」(ipv6_sub=2)且这条确实能走 v6 时只出 v6 那条(名字照样带「 v6」,车主一看就知道);
     * v6 用不了(没在听 [::] / v6 地址被清掉)就退回只出 v4 那条,订阅不会空
     */
    static void addSubLinks(List<String> links, Inbound in, InboundUser iu, Node node, Forward forward, SubNames.Name nm,
                            Tunnel tunnel) {
        if (in != null && isStandaloneProxy(in.getProtocol())) {
            // SOCKS5 / HTTP / HTTPS 不加入订阅链接，改由前端单独展示
            return;
        }
        String v6 = listensV6(in, tunnel) ? dualV6Host(node) : null;
        if (v6 != null && v6OnlySub(node)) {
            String l6 = clientLink(in, iu, v6, forward, nm.text + " v6", nm.userSet);
            if (l6 != null && !l6.isEmpty()) {
                links.add(l6);
                return;
            }
        }
        String link = clientLink(in, iu, linkHost(node), forward, nm.text, nm.userSet);
        if (link != null && !link.isEmpty()) {
            links.add(link);
        }
        if (v6OnlySub(node)) {
            return; // 只出 v6 但 v6 那条出不了:上面已退回 v4,不再补 v6
        }
        if (v6 != null) {
            String l6 = clientLink(in, iu, v6, forward, nm.text + " v6", nm.userSet);
            if (l6 != null && !l6.isEmpty()) {
                links.add(l6);
            }
        }
    }

    /**
     * 双栈额外那条用的 IPv6 地址(不带方括号;链接里的方括号由 SingboxUtil 各 build*Link 经 uriHost 加,
     * vmess 的 add 字段和 Clash 的 server 字段要的就是裸地址)。条件不满足返回 null,订阅逐字节不变。
     */
    /** 节点选了「订阅只出 v6」(ipv6_sub=2;1 = v4 + v6 都出,0 = 只出 v4) */
    static boolean v6OnlySub(Node node) {
        return node != null && node.getIpv6Sub() != null && node.getIpv6Sub() == 2;
    }

    static String dualV6Host(Node node) {
        if (node == null || node.getIpv6Sub() == null || (node.getIpv6Sub() != 1 && node.getIpv6Sub() != 2)
                || node.getIpv6Dual() == null || node.getIpv6Dual() != 1 || node.getServerIpv6() == null) {
            return null;
        }
        String h = node.getServerIpv6().trim();
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1).trim();
        }
        return h.isEmpty() ? null : h;
    }

    /**
     * 这条协议的转发实际在不在听 IPv6:看转发所在隧道的监听地址是不是 [::](GostUtil.listenAddr 只认这个写法)。
     * 节点开关只切自动隧道;老版本可能把协议转发落进车主手建的隧道,开启后也可能在隧道页被改回 0.0.0.0,
     * 这些转发出 v6 那条只会连不上。按协议实际用到的传输看:hysteria2 / tuic 只走 UDP 看 udp_listen_addr;
     * shadowsocks 的 TCP 和 UDP 都直连这个端口(sing-box 入站不限 network,Clash 里 udp: true),两个都得是 [::];
     * vless / vmess / trojan / anytls 的 UDP 走在 TCP 连接里,只看 tcp_listen_addr。
     */
    static boolean listensV6(Inbound in, Tunnel tunnel) {
        if (tunnel == null) {
            return false;
        }
        String p = in == null ? null : in.getProtocol();
        if ("hysteria2".equalsIgnoreCase(p) || "tuic".equalsIgnoreCase(p)) {
            return isDualStackListen(tunnel.getUdpListenAddr());
        }
        if ("shadowsocks".equalsIgnoreCase(p) || "socks".equalsIgnoreCase(p)) {
            return isDualStackListen(tunnel.getTcpListenAddr()) && isDualStackListen(tunnel.getUdpListenAddr());
        }
        return isDualStackListen(tunnel.getTcpListenAddr());
    }

    private static boolean isDualStackListen(String addr) {
        return addr != null && DUAL_STACK_LISTEN.equals(addr.trim());
    }

    /** 订阅生成时按需取转发所在隧道(只在节点开了「订阅出 v6」时才查;同一隧道只查一次,查不到也缓存) */
    private Tunnel subTunnel(Node node, Forward forward, java.util.Map<Integer, java.util.Optional<Tunnel>> cache) {
        if (dualV6Host(node) == null || forward == null || forward.getTunnelId() == null) {
            return null;
        }
        return cache.computeIfAbsent(forward.getTunnelId(),
                tid -> java.util.Optional.ofNullable(tunnelMapper.selectById(tid))).orElse(null);
    }

    /** 转发机配了域名就用域名 —— 车友在客户端里看到的是 hk.example.com 而不是车主的 IP */
    static String linkHost(Node node) {
        return (node.getDomain() != null && !node.getDomain().trim().isEmpty())
                ? node.getDomain().trim()
                : (node.getServerIp() == null ? null : node.getServerIp().trim()); // 老数据里可能存了带空格的 IP
    }

    static String clientLink(Inbound in, InboundUser iu, String host, Forward forward, String text, boolean userSet) {
        String link = buildClientLinkRaw(in, iu, host, forward, text);
        if (userSet && link != null && !"vmess".equals(in.getProtocol())) {
            link = SubNames.withFragment(link, text);
        }
        return link;
    }

    private static String buildClientLinkRaw(Inbound in, InboundUser iu, String ip, Forward forward, String remark) {
        String uuid = iu.getUuid();
        String password = iu.getPassword();
        Integer port = forward.getInPort();
        switch (in.getProtocol() == null ? "" : in.getProtocol()) {
            case "shadowsocks": {
                JSONObject cfg = JSON.parseObject(in.getConfigJson() == null ? "{}" : in.getConfigJson());
                return SingboxUtil.buildShadowsocksLink(shadowsocksConnectHost(cfg, ip), port, cfg.getString("method"), cfg.getString("password"), remark);
            }
            case "vmess":
            {
                // vmess 可能带 ws:把 configJson 里存的 net/path/host 一起给出去,
                // 否则客户端拿到的链接是 tcp 的,连不上(服务端在 ws 上等)
                JSONObject vcfg = in.getConfigJson() == null || in.getConfigJson().isEmpty()
                        ? new JSONObject() : JSON.parseObject(in.getConfigJson());
                String link = SingboxUtil.buildVmessLink(uuid, ip, port, remark,
                        vcfg.getString("net"), vcfg.getString("path"), vcfg.getString("host"));
                return VmessTlsIngress.applyLink(link, vcfg, port);
            }
            case "trojan":
                return SingboxUtil.buildTrojanRealityLink(password, ip, port, in.getSni(), in.getPublicKey(), in.getShortId(), remark);
            case "hysteria2":
                return SingboxUtil.buildHysteria2Link(password, ip, port, in.getSni(), remark);
            case "tuic":
                return SingboxUtil.buildTuicLink(uuid, password, ip, port, in.getSni(), remark);
            case "anytls":
                return SingboxUtil.buildAnyTlsLink(password, ip, port, in.getSni(), remark);
            case "socks":
                return SingboxUtil.buildSocksLink(uuid, password, ip, port, remark);
            case "http":
            case "https":
                return SingboxUtil.buildHttpLink(in.getProtocol(), uuid, password, ip, port, remark);
            default: // vless
                return SingboxUtil.buildVlessRealityLink(uuid, ip, port, in.getSni(), in.getPublicKey(), in.getShortId(), remark);
        }
    }

    @Override
    public boolean quantumultXAllowed(String token) {
        String clean = token == null ? null : token.trim();
        if (clean == null || !clean.matches("[A-Za-z0-9_-]{16,128}")) {
            return false;
        }
        User owner = userMapper.selectOne(
                new QueryWrapper<User>().eq("all_sub_token", clean).last("limit 1"));
        if (owner == null) {
            InboundLine line = inboundLineMapper.selectOne(
                    new QueryWrapper<InboundLine>().eq("sub_token", clean).last("limit 1"));
            if (line != null && line.getUserId() != null) {
                owner = userMapper.selectById(line.getUserId());
            }
        }
        if (owner == null) {
            InboundUser iu = inboundUserMapper.selectOne(
                    new QueryWrapper<InboundUser>().eq("sub_token", clean).last("limit 1"));
            if (iu != null && iu.getUserId() != null) {
                owner = userMapper.selectById(iu.getUserId());
            }
        }
        return owner != null
                && Integer.valueOf(1).equals(owner.getQuantumultXEnabled())
                && !com.admin.common.utils.AccountLimits.accountBlocked(owner, System.currentTimeMillis());
    }

    @Override
    public String buildSubscription(String token) {
        if (token == null || token.isEmpty()) {
            return "";
        }
        // 「全部线路」聚合订阅:一条链接给出该车友所有未停用线路的节点
        User aggUser = userMapper.selectOne(
                new QueryWrapper<User>().eq("all_sub_token", token).last("limit 1"));
        if (aggUser != null) {
            return buildAggregateSubscription(aggUser);
        }
        long now = System.currentTimeMillis();
        List<InboundUser> ius = inboundUserMapper.selectList(
                new QueryWrapper<InboundUser>().eq("sub_token", token));
        List<String> links = new java.util.ArrayList<>();
        // 批量预加载入站、转发与节点，避免单条订阅内按协议重复查库
        java.util.Map<String, Boolean> lineStopped = new HashMap<>();
        java.util.Map<Long, Boolean> userBlocked = new HashMap<>();
        java.util.Map<Long, Inbound> inboundMap = preloadInboundsForUsers(ius);
        java.util.Map<Long, Forward> forwardMap = preloadForwardsForUsers(ius);
        java.util.Map<Long, Node> nodeCache = preloadNodesForInbounds(inboundMap.values());
        java.util.Map<Long, SubNames.UserNames> namesByUser = new HashMap<>();
        java.util.Map<Integer, java.util.Optional<Tunnel>> tunnelCache = new HashMap<>();
        for (InboundUser iu : ius) {
            if (iu.getStatus() != null && iu.getStatus() == 0) {
                continue;
            }
            if (isUserBlockedIfPresent(iu.getUserId(), userBlocked, now)) {
                continue;
            }
            Inbound in = inboundMap.get(iu.getInboundId());
            if (in == null || iu.getGostForwardId() == null) {
                continue;
            }
            Long lid = in.getLandingId();
            String lineKey = in.getNodeId() + "|" + (lid == null ? 0L : lid);
            Boolean stopped = lineStopped.get(lineKey);
            if (stopped == null) {
                InboundLine line = getLine(iu.getUserId(), in.getNodeId(), lid);
                stopped = (line != null && line.getStatus() != null && line.getStatus() == 0);
                lineStopped.put(lineKey, stopped);
            }
            if (stopped) {
                continue;
            }
            Node node = nodeCache.get(in.getNodeId());
            Forward forward = forwardMap.get(iu.getGostForwardId());
            if (node == null || forward == null) {
                continue;
            }
            // 单条线路订阅不带「机器→落地」前缀;车友名字(线路别名 / 协议名)照样生效(三月拍板 1)
            SubNames.UserNames names = namesByUser.computeIfAbsent(iu.getUserId(), nodeNameStore::load);
            addSubLinks(links, in, iu, node, forward, SubNames.resolve(in.getProtocol(), in.getRemark(),
                    node.getName(), null, lid != null, false, names.line(in.getNodeId(), lid), names.inbound(in.getId())),
                    subTunnel(node, forward, tunnelCache));
        }
        String joined = String.join("\n", links);
        return java.util.Base64.getEncoder().encodeToString(joined.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Override
    public String getUserSubToken(Long userId) {
        if (userId == null) {
            return "";
        }
        // 兼容旧接口:订阅现在按线路(车友×机器),这里返回该车友任意一条现成 token;推荐用 getUserLines
        InboundUser iu = inboundUserMapper.selectOne(new QueryWrapper<InboundUser>()
                .eq("user_id", userId).isNotNull("sub_token").last("limit 1"));
        return (iu != null && iu.getSubToken() != null) ? iu.getSubToken() : "";
    }

    @Override
    public R getUserLines(Long userId) {
        return getUserLines(userId, false);
    }

    /**
     * self=true:车友自己看(/my-lines)。设了线路别名的线路,机器名换成别名、落地名清空 ——
     * 车友看到的和他订阅里一致,也看不到车主的机器名(三月拍板 3)。
     * self=false:管理员看,保留真名,另带 alias 字段。
     */
    @Override
    public R getUserLines(Long userId, boolean self) {
        com.alibaba.fastjson.JSONArray lines = new com.alibaba.fastjson.JSONArray();
        com.alibaba.fastjson.JSONArray diagnostics = new com.alibaba.fastjson.JSONArray();
        com.alibaba.fastjson.JSONArray socksNodes = new com.alibaba.fastjson.JSONArray();
        if (userId == null) {
            JSONObject empty = new JSONObject();
            empty.put("lines", lines);
            empty.put("socksNodes", socksNodes);
            return R.ok(empty);
        }
        PackageGroupStore.SourceView packageSources = packageGroupStore == null ? null
                : packageGroupStore.sources(List.of(userId), System.currentTimeMillis());
        List<InboundUser> ius = inboundUserMapper.selectList(new QueryWrapper<InboundUser>().eq("user_id", userId));
        // 按【线路】= 机器 × 落地组 分组:同一台机器的直连、每个落地各算一条订阅
        java.util.Map<String, java.util.List<InboundUser>> byLine = new java.util.LinkedHashMap<>();
        java.util.Map<Long, Inbound> inboundCache = preloadInboundsForUsers(ius);
        java.util.Map<Long, Forward> forwardCache = preloadForwardsForUsers(ius);
        java.util.Map<Long, Node> nodeMap = preloadNodesForInbounds(inboundCache.values());
        java.util.Map<Long, com.admin.entity.Landing> landingMap = preloadLandingsForInbounds(inboundCache.values());
        java.util.Map<String, InboundLine> userLinesMap = preloadUserLines(userId);
        java.util.Map<String, java.util.List<InboundUser>> assignedByLine = new java.util.LinkedHashMap<>();
        for (InboundUser assigned : ius) {
            Inbound in = inboundCache.get(assigned.getInboundId());
            if (in == null) continue;
            String key = SubNames.lineKey(in.getNodeId(), in.getLandingId());
            assignedByLine.computeIfAbsent(key, ignored -> new java.util.ArrayList<>()).add(assigned);
        }
        for (String key : userLinesMap.keySet()) assignedByLine.computeIfAbsent(key, ignored -> new java.util.ArrayList<>());
        java.util.Set<Long> diagnosticNodeScope = null;
        if (!self && !com.admin.common.utils.NodePermissionHelper.isSuperAdmin()) {
            diagnosticNodeScope = com.admin.common.utils.NodePermissionHelper.getCurrentManagedNodeIds(userMapper);
        }
        java.util.Map<String, long[]> lineKey = new java.util.HashMap<>(); // key -> [nodeId, landingId(0=直连)]
        for (InboundUser iu : ius) {
            if (iu.getStatus() != null && iu.getStatus() == 0) {
                continue;
            }
            Inbound in = inboundCache.get(iu.getInboundId());
            if (in == null) {
                continue;
            }
            long lid = in.getLandingId() != null ? in.getLandingId() : 0L;
            String key = in.getNodeId() + "|" + lid;
            byLine.computeIfAbsent(key, k -> new java.util.ArrayList<>()).add(iu);
            lineKey.putIfAbsent(key, new long[]{in.getNodeId(), lid});
        }
        SubNames.UserNames names = assignedByLine.isEmpty() ? SubNames.UserNames.EMPTY : nodeNameStore.load(userId);
        for (java.util.Map.Entry<String, java.util.List<InboundUser>> e : byLine.entrySet()) {
            long[] k = lineKey.get(e.getKey());
            Long nodeId = k[0];
            Long landingId = (k[1] == 0L) ? null : k[1];
            Node node = nodeMap.get(nodeId);
            String token = null;
            int count = 0;
            long lineFlow = 0L; // 这条线路已用流量 = 该线路各协议对应转发的上下行之和
            com.alibaba.fastjson.JSONArray lineProtocols = new com.alibaba.fastjson.JSONArray();
            String landingName = null;
            if (landingId != null) {
                com.admin.entity.Landing l = landingMap.get(landingId);
                if (l != null) {
                    landingName = l.getName();
                }
            }
            String alias = names.line(nodeId, landingId);
            InboundLine lineRec = userLinesMap.get(e.getKey());
            Integer lineStatus = lineRec != null ? lineRec.getStatus() : 1;
            for (InboundUser iu : e.getValue()) {
                count++;
                if (token == null && iu.getSubToken() != null && !iu.getSubToken().isEmpty()) {
                    token = iu.getSubToken();
                }
                Forward f = null;
                if (iu.getGostForwardId() != null) {
                    f = forwardCache.get(iu.getGostForwardId());
                    if (f != null) {
                        lineFlow += (f.getInFlow() == null ? 0L : f.getInFlow())
                                + (f.getOutFlow() == null ? 0L : f.getOutFlow());
                    }
                }
                Inbound in = inboundCache.get(iu.getInboundId());
                if (in != null) {
                    JSONObject pObj = new JSONObject();
                    pObj.put("id", iu.getId());
                    pObj.put("inboundId", in.getId());
                    pObj.put("protocol", in.getProtocol());
                    pObj.put("remark", in.getRemark());
                    lineProtocols.add(pObj);
                }
                if (in != null && isStandaloneProxy(in.getProtocol()) && node != null && f != null) {
                    String host = linkHost(node);
                    Integer port = f.getInPort();
                    String username = SingboxUtil.socksUsername(iu.getUuid());
                    String password = iu.getPassword();
                    if (host != null && !host.isEmpty() && port != null && !username.isEmpty()
                            && password != null && !password.isEmpty()) {
                        String displayNodeName = (self && alias != null)
                                ? alias : (node.getName() != null ? node.getName() : ("机器#" + nodeId));
                        String displayLanding = (self && alias != null) ? null : landingName;
                        String remark = SubNames.resolve(in.getProtocol(), in.getRemark(), displayNodeName,
                                displayLanding, landingId != null, true, alias, names.inbound(in.getId())).text;
                        String protoLower = in.getProtocol().toLowerCase();
                        String proxyLink = "socks".equals(protoLower)
                                ? SingboxUtil.buildSocksLink(iu.getUuid(), password, host, port, remark)
                                : SingboxUtil.buildHttpLink(protoLower, iu.getUuid(), password, host, port, remark);
                        JSONObject sn = new JSONObject();
                        sn.put("inboundUserId", iu.getId());
                        sn.put("inboundId", in.getId());
                        sn.put("protocol", protoLower);
                        sn.put("nodeId", nodeId);
                        sn.put("nodeName", displayNodeName);
                        sn.put("landingId", landingId);
                        sn.put("type", landingId != null ? "relay" : "direct");
                        sn.put("landingName", displayLanding);
                        sn.put("remark", in.getRemark());
                        sn.put("host", host);
                        sn.put("port", port);
                        sn.put("username", username);
                        sn.put("password", password);
                        sn.put("colonFormat", SingboxUtil.uriHost(host) + ":" + port + ":" + username + ":" + password);
                        sn.put("link", proxyLink);
                        sn.put("lineStatus", lineStatus);
                        socksNodes.add(sn);
                    }
                }
            }
            if (count == 0) {
                continue;
            }
            JSONObject line = new JSONObject();
            line.put("nodeId", nodeId);
            line.put("nodeName", node != null ? node.getName() : ("机器#" + nodeId));
            // landingId 要发给前端:线路的身份是「机器 × 落地」,只有名字的话
            // 两个同名落地就分不开,前端也没法指定要停哪一条。
            line.put("landingId", landingId);
            line.put("type", landingId != null ? "relay" : "direct");
            line.put("landingName", landingName);
            if (alias != null) {
                if (self) {
                    line.put("nodeName", alias);
                    line.put("landingName", null);
                } else {
                    line.put("alias", alias);
                }
            }
            line.put("flow", lineFlow); // 该线路已用流量(字节)
            // 该线路自己的配额/到期(线路表);quotaGb=0/null 表示不单独限,只受账号总量约束
            line.put("quotaGb", lineRec != null ? lineRec.getFlow() : null);
            line.put("lineExpTime", lineRec != null ? lineRec.getExpTime() : null);
            line.put("lineStatus", lineStatus);
            line.put("protocolCount", count);
            line.put("protocols", lineProtocols);
            line.put("subToken", token);
            if (packageSources != null) packageSources.line(userId, nodeId, landingId).addTo(line, true);
            lines.add(line);
        }
        // 返回结构从「数组」变成「对象」是为了带上聚合订阅 token。
        // 前端做了两种格式的兼容,老前端配新后端也不会白屏。
        JSONObject result = new JSONObject();
        result.put("lines", lines);
        result.put("socksNodes", socksNodes);
        if (packageSources != null) result.put("packageGroups", packageSources.groups().getOrDefault(userId, List.of()));
        // 【为什么不再要求 lines 非空】原来只有存在协议线路时才发聚合 token。
        // 现在转发也进聚合订阅了 —— 一个只分到转发、没分协议的车友照样需要这条 URL,
        // 拿不到就只能一条条发链接,等于白做。
        User u = userMapper.selectById(userId);
        if (u != null) {
            result.put("allSubToken", ensureAllSubToken(u));
            result.put("quantumultXEnabled", Integer.valueOf(1).equals(u.getQuantumultXEnabled()));
            // 仅订阅线路查询附带诊断元数据；不进入实际订阅响应，也不包含凭据。
            long now = System.currentTimeMillis();
            boolean admin = com.admin.common.utils.AccountLimits.isAdmin(u);
            boolean accountExpired = com.admin.common.utils.AccountLimits.expired(u.getExpTime(), now);
            boolean accountDisabled = com.admin.common.utils.AccountLimits.disabled(u.getStatus());
            boolean accountQuotaExceeded = com.admin.common.utils.AccountLimits.accountFlowExceeded(u);
            JSONObject status = new JSONObject();
            status.put("accountBlocked", com.admin.common.utils.AccountLimits.accountBlocked(u, now));
            status.put("accountReason", accountExpired ? "expired" : accountDisabled ? "disabled" : accountQuotaExceeded ? "quota" : null);
            status.put("admin", admin);
            status.put("now", now);
            result.put("subscriptionStatus", status);
            for (java.util.Map.Entry<String, java.util.List<InboundUser>> entry : assignedByLine.entrySet()) {
                String key = entry.getKey();
                long nodeId = Long.parseLong(key.substring(0, key.indexOf('|')));
                if (diagnosticNodeScope != null && !diagnosticNodeScope.contains(nodeId)) continue;
                long landingValue = Long.parseLong(key.substring(key.indexOf('|') + 1));
                Long landingId = landingValue == 0L ? null : landingValue;
                InboundLine rec = userLinesMap.get(key);
                long usedBytes = 0L;
                int assignedCount = 0;
                int aggregateProtocolCount = 0;
                boolean hasActiveAssignment = false;
                for (InboundUser iu : entry.getValue()) {
                    Forward f = iu.getGostForwardId() == null ? null : forwardCache.get(iu.getGostForwardId());
                    if (f != null) usedBytes += (f.getInFlow() == null ? 0L : f.getInFlow()) + (f.getOutFlow() == null ? 0L : f.getOutFlow());
                    if (iu.getStatus() != null && iu.getStatus() == 0) continue;
                    hasActiveAssignment = true;
                    assignedCount++;
                    Inbound assignedInbound = inboundCache.get(iu.getInboundId());
                    if (assignedInbound != null && !isStandaloneProxy(assignedInbound.getProtocol())) aggregateProtocolCount++;
                }
                boolean lineExpired = rec != null && com.admin.common.utils.AccountLimits.expired(rec.getExpTime(), now);
                boolean lineQuotaExceeded = rec != null && com.admin.common.utils.AccountLimits.lineDepleted(rec.getFlow(), usedBytes);
                boolean lineStopped = rec != null && rec.getStatus() != null && rec.getStatus() != 1;
                String reason = com.admin.common.utils.SubscriptionLineDiagnosis.reason(accountExpired, accountDisabled,
                        accountQuotaExceeded, lineExpired, lineQuotaExceeded, lineStopped,
                        hasActiveAssignment, aggregateProtocolCount);
                JSONObject diagnostic = new JSONObject();
                diagnostic.put("nodeId", nodeId);
                diagnostic.put("landingId", landingId);
                String diagnosticAlias = names.line(nodeId, landingId);
                diagnostic.put("nodeName", self ? (diagnosticAlias == null ? "线路" : diagnosticAlias)
                        : (nodeMap.get(nodeId) == null ? "机器#" + nodeId : nodeMap.get(nodeId).getName()));
                diagnostic.put("type", landingId == null ? "direct" : "relay");
                diagnostic.put("landingName", self ? null : (landingId == null || landingMap.get(landingId) == null ? null : landingMap.get(landingId).getName()));
                diagnostic.put("lineStatus", rec == null ? 1 : rec.getStatus());
                diagnostic.put("includedByAggregate", reason == null && assignedCount > 0);
                diagnostic.put("excludeReason", reason);
                diagnostic.put("assignedProtocolCount", assignedCount);
                diagnostic.put("aggregateProtocolCount", aggregateProtocolCount);
                diagnostic.put("recoveryHint", reason == null ? null : reason.startsWith("account_")
                        ? "请联系管理员检查账号状态、到期时间或总流量。"
                        : reason.equals("line_expired") || reason.equals("line_quota")
                        ? "请联系管理员续期或调整该线路额度；符合条件后按现有流程恢复。"
                        : reason.equals("no_active_assignment") ? "请联系管理员重新启用线路协议分配。"
                        : reason.equals("no_output_protocol") ? "线路已分配的协议不支持通用聚合订阅；SOCKS/HTTP/HTTPS 通过独立卡片提供。"
                        : "请联系管理员检查并恢复该线路。原因是手动停用或记录状态未明时，请由管理员确认。" );
                if (packageSources != null) {
                    var sources = packageSources.line(userId, nodeId, landingId);
                    sources.addTo(diagnostic, true);
                    if (sources.packageBlockedReason() != null && !reasonIsAccount(reason)) {
                        diagnostic.put("recoveryHint", "package_expired".equals(sources.packageBlockedReason())
                                ? "套餐已到期，请联系管理员续费。" : "套餐线路已暂停，请联系管理员检查绑定状态。");
                    }
                }
                diagnostics.add(diagnostic);
            }
            result.put("lineDiagnostics", diagnostics);
        }
        return R.ok(result);
    }

    private static boolean reasonIsAccount(String reason) {
        return reason != null && reason.startsWith("account_");
    }

    /** 只读:取这条线路的记录(没有返回 null) */
    private InboundLine getLine(Long userId, Long nodeId, Long landingId) {
        com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<InboundLine> lw =
                new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<InboundLine>()
                        .eq("user_id", userId).eq("node_id", nodeId);
        if (landingId != null) {
            lw.eq("landing_id", landingId);
        } else {
            lw.isNull("landing_id");
        }
        return inboundLineMapper.selectOne(lw.last("limit 1"));
    }

    /**
     * 取/建这条线路(车友 × 机器 × 落地组)的记录。线路承载:订阅 token、流量配额、到期。
     * quotaGb / expTime 传 null 表示不改动(只取现有线路);传值则写入。
     */
    private InboundLine getOrCreateLine(Long userId, Long nodeId, Long landingId, Long quotaGb, Long expTime) {
        com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<InboundLine> lw =
                new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<InboundLine>()
                        .eq("user_id", userId).eq("node_id", nodeId);
        if (landingId != null) {
            lw.eq("landing_id", landingId);
        } else {
            lw.isNull("landing_id");
        }
        InboundLine line = inboundLineMapper.selectOne(lw.last("limit 1"));
        if (line == null) {
            line = new InboundLine();
            line.setUserId(userId);
            line.setNodeId(nodeId);
            line.setLandingId(landingId);
            line.setSubToken(getOrCreateLineSubToken(userId, nodeId, landingId));
            line.setFlow(quotaGb);
            line.setExpTime(expTime);
            line.setStatus(1);
            line.setCreatedTime(System.currentTimeMillis());
            line.setUpdatedTime(System.currentTimeMillis());
            inboundLineMapper.insert(line);
            return line;
        }
        boolean changed = false;
        if (quotaGb != null) {
            line.setFlow(quotaGb);
            changed = true;
        }
        if (expTime != null) {
            line.setExpTime(expTime);
            changed = true;
        }
        if (line.getSubToken() == null || line.getSubToken().isEmpty()) {
            line.setSubToken(getOrCreateLineSubToken(userId, nodeId, landingId));
            changed = true;
        }
        if (changed) {
            line.setStatus(1); // 重新分配/续费 → 恢复正常
            line.setUpdatedTime(System.currentTimeMillis());
            inboundLineMapper.updateById(line);
        }
        return line;
    }

    /**
     * 取某车友在某条线路(机器 × 落地组)的订阅 token;没有就生成,回填给他在该组的所有 inbound_user。
     * landingId=null → 直连组(该机 landing_id IS NULL);非空 → 该落地的中转组。同机直连/各落地各一条 token。
     */
    private String getOrCreateLineSubToken(Long userId, Long nodeId, Long landingId) {
        QueryWrapper<Inbound> qw = new QueryWrapper<Inbound>().eq("node_id", nodeId);
        if (landingId != null) {
            qw.eq("landing_id", landingId);
        } else {
            qw.isNull("landing_id");
        }
        List<Long> inboundIds = new java.util.ArrayList<>();
        for (Inbound in : this.list(qw)) {
            inboundIds.add(in.getId());
        }
        if (inboundIds.isEmpty()) {
            return UUID.randomUUID().toString().replace("-", "");
        }
        List<InboundUser> ius = inboundUserMapper.selectList(new QueryWrapper<InboundUser>()
                .eq("user_id", userId).in("inbound_id", inboundIds));
        String token = null;
        for (InboundUser iu : ius) {
            if (iu.getSubToken() != null && !iu.getSubToken().isEmpty()) {
                token = iu.getSubToken();
                break;
            }
        }
        if (token == null) {
            token = UUID.randomUUID().toString().replace("-", "");
        }
        for (InboundUser iu : ius) {
            if (!token.equals(iu.getSubToken())) {
                iu.setSubToken(token);
                inboundUserMapper.updateById(iu);
            }
        }
        return token;
    }

    @Override
    public R unassignUser(Long inboundUserId) {
        synchronized (packageGroupStore == null ? this : packageGroupStore) {
            return unassignProtocol(inboundUserId);
        }
    }

    private R unassignProtocol(Long inboundUserId) {
        InboundUser iu = inboundUserMapper.selectById(inboundUserId);
        if (iu == null) {
            return R.err("记录不存在");
        }
        Inbound in = this.getById(iu.getInboundId());
        if (in != null && packageGroupStore != null) {
            List<String> packages = packageGroupStore.activePackageProtocolNames(iu.getUserId(),
                    LineKey.of(in.getNodeId(), in.getLandingId()), in.getProtocol(), System.currentTimeMillis());
            if (!packages.isEmpty()) {
                return R.err("该协议仍由套餐授予：" + String.join("、", packages) + "，请先修改套餐线路或绑定");
            }
        }
        if (iu.getGostForwardId() != null) {
            String reason = deleteForwardOrReason(iu.getGostForwardId());
            if (reason != null) {
                return R.err("转发[" + iu.getGostForwardId() + "]没删掉,分配先保留,请稍后重试:" + reason);
            }
        }
        inboundUserMapper.deleteById(inboundUserId);
        nodeNameStore.deleteUserInbound(iu.getUserId(), iu.getInboundId());
        if (in != null) {
            if (packageGroupStore != null) {
                packageGroupStore.removeManualProtocol(iu.getUserId(), LineKey.of(in.getNodeId(), in.getLandingId()), in.getId());
            }
            clearLineAliasIfEmpty(iu.getUserId(), in.getNodeId(), in.getLandingId());
            pushNodeSingbox(in.getNodeId());
        }
        return R.ok();
    }

    /**
     * 停用 / 恢复某个车友的一条线路(机器 × 落地)。
     *
     * 停用不删数据:该线路的转发停掉、订阅里不再出现,流量和到期原样留着,
     * 想恢复就恢复。车主临时不想给某人用某台机器时用这个 —— 比删掉再重新
     * 分配安全得多,重分配会换掉 UUID 和端口,等于让对方重新导一次订阅。
     *
     * 注意和「账号总闸」的区别:User.status 一关是这个人所有线路一起停,
     * 这里只动一条。
     */
    /**
     * 改一条线路的额度 / 到期 / 限速 —— 也就是「续费」。
     *
     * 【为什么非要单开一个】原来分配完就改不了了:界面上只有停用和取消,
     * 想加流量或者续期只能删了重新分配,而重分会换 UUID 和端口,
     * 车友手上的订阅当场作废,得重导一次。卖号的每个月都要续,
     * 等于每次续费都把客户弄坏一次。
     *
     * 【三件事一件都不能少,少一件就是"界面改了、实际没生效"】
     *   1. 线路记录的 flow / exp_time —— 订阅和 CheckExpiryAsync 看的是这个
     *   2. 每条 gost 转发自己的 exp_time —— resumeForward 拿转发的到期做拦截,
     *      不同步的话续了费也恢复不了(报「该转发已到期,无法恢复」)
     *   3. 限速器要真下发到节点 —— limiter 挂在 gost 的服务上,只改库不推等于没限
     *
     * 【为什么必须自己把线路拉起来】CheckExpiryAsync 开头就是
     * if (line.getStatus() == 0) continue —— 它只负责停,永远不会自己恢复;
     * ResetFlowAsync 每月也只复活「跑满」那一批,到期的不管。
     * 所以续费之后要不要活过来,只能在这里判、在这里做。
     * 判据和 CheckExpiryAsync 逐字一致,免得两边对同一条线路给出相反结论。
     */
    @Override
    public R updateLine(Long userId, Long nodeId, Long landingId, Long flowGb, Long expTime, Integer speedId) {
        synchronized (packageGroupStore == null ? this : packageGroupStore) {
            return updateManualLine(userId, nodeId, landingId, flowGb, expTime, speedId);
        }
    }

    private R updateManualLine(Long userId, Long nodeId, Long landingId, Long flowGb, Long expTime, Integer speedId) {
        if (userId == null || nodeId == null) {
            return R.err("参数不全");
        }
        InboundLine line = getLine(userId, nodeId, landingId);
        if (line == null) {
            return R.err("线路不存在");
        }
        if (packageGroupStore != null && !packageGroupStore.sources(List.of(userId), System.currentTimeMillis())
                .line(userId, nodeId, landingId).hasManualGrant()) {
            return R.err("该线路由套餐管理，请在套餐绑定中调整到期时间、流量或限速");
        }
        List<InboundUser> ius = lineInboundUsers(userId, nodeId, landingId);
        if (packageGroupStore != null) {
            ius = ius.stream().filter(iu -> !Integer.valueOf(0).equals(iu.getStatus())
                    || !packageGroupStore.ownsProtocol(userId, LineKey.of(nodeId, landingId), iu.getInboundId())).toList();
        }
        if (ius.isEmpty()) {
            return R.err("这条线路下没有协议,先去「分配协议」");
        }

        // 1) 线路本身(null = 该项不改,方便前端只改其中一样)
        if (flowGb != null) {
            line.setFlow(flowGb);
        }
        if (expTime != null) {
            line.setExpTime(expTime);
        }

        // 2) 限速:先把车友专属限速器下发到这台机器,再换到每条转发上。
        //    车友专属而不是共享一个 —— gost 的 UDP 转发只认服务级限速器,
        //    共用会互相挤(assignUser 里也是这么做的,保持一致)。
        Integer limiter = null;
        if (speedId != null) {
            limiter = perUserLimiterName(userId);
            R lr = speedLimitService.pushUserLimiter(speedId, limiter.longValue(), nodeId);
            if (lr.getCode() != 0) {
                return R.err("下发限速器失败:" + lr.getMsg());
            }
        }

        List<Forward> forwards = new java.util.ArrayList<>();
        for (InboundUser iu : ius) {
            if (iu.getGostForwardId() == null) {
                continue;
            }
            Forward f = forwardService.getById(iu.getGostForwardId());
            if (f != null) {
                forwards.add(f);
            }
        }

        // 这次重推过的转发:gost 的 UpdateService 会把暂停着的服务拉起来(不保留暂停标记)
        java.util.Set<Long> pushed = new java.util.HashSet<>();
        for (Forward f : forwards) {
            boolean touched = false;
            if (expTime != null) {
                f.setExpTime(expTime);
                touched = true;
            }
            if (speedId != null) {
                f.setSpeedId(limiter);
                touched = true;
            }
            if (touched) {
                forwardService.updateById(f);
                // 推到节点:限速换了要立刻生效,只写库的话面板显示改了、实际没限住
                try {
                    pushed.add(f.getId());
                    forwardService.updateForwardA(f);
                } catch (Exception e) {
                    // 节点掉线时不该让整笔续费失败 —— 额度和到期是面板侧判的,已经写进去了;
                    // 限速下次 CheckGostConfigAsync 对账时会补上。
                    log.warn("续费后推转发[" + f.getId() + "]到节点失败(额度/到期已生效): " + e.getMessage());
                }
            }
        }

        // 3) 改完之后这条线还该不该停 —— 判据抄 CheckExpiryAsync,别让两边打架
        long now = System.currentTimeMillis();
        boolean expired = line.getExpTime() != null && line.getExpTime() > 0 && line.getExpTime() <= now;
        boolean depleted = false;
        if (!expired && line.getFlow() != null && line.getFlow() > 0) {
            long used = 0L;
            for (Forward f : forwards) {
                used += (f.getInFlow() == null ? 0L : f.getInFlow())
                        + (f.getOutFlow() == null ? 0L : f.getOutFlow());
            }
            depleted = com.admin.common.utils.AccountLimits.lineDepleted(line.getFlow(), used);
        }
        boolean shouldRun = !expired && !depleted;

        line.setStatus(shouldRun ? 1 : 0);
        line.setUpdatedTime(now);
        inboundLineMapper.updateById(line);

        // 检查账号级总闸：若账号已停用/到期/总流量超额，不能越过账号总闸直接拉起 gost，
        // 而是保持暂停并记入 accountPauseStore，待管理员后续恢复账号本身时自动一并拉起。
        User lineOwner = userMapper != null ? userMapper.selectById(userId) : null;
        boolean accountBlocked = lineOwner != null && com.admin.common.utils.AccountLimits.accountBlocked(lineOwner, now);

        int touchedFwd = 0;
        for (Forward f : forwards) {
            boolean running = f.getStatus() != null && f.getStatus() != 0;
            if (shouldRun && !accountBlocked) {
                if (!running) {
                    forwardService.resumeForward(f.getId());
                    touchedFwd++;
                }
            } else {
                if (running) {
                    forwardService.pauseForward(f.getId());
                    touchedFwd++;
                } else if (pushed.contains(f.getId())) {
                    // 库里本来就停着,但上面重推把节点上的服务拉起来了 —— 再停一次,不计入 touchedFwd
                    forwardService.pauseForward(f.getId());
                }
                if (shouldRun && accountBlocked && accountPauseStore != null) {
                    accountPauseStore.record(f, accountBlockReason(lineOwner, now));
                }
            }
        }

        JSONObject data = new JSONObject();
        data.put("status", line.getStatus());
        data.put("flow", line.getFlow());
        data.put("expTime", line.getExpTime());
        data.put("resumed", shouldRun && !accountBlocked && touchedFwd > 0);
        data.put("reason", !shouldRun ? (expired ? "已到期" : "流量已跑满")
                : (accountBlocked ? "账号整体受限，待账号恢复后自动拉起" : ""));
        return R.ok(data);
    }

    @Override
    public R setLineStatus(Long userId, Long nodeId, Long landingId, Integer status) {
        synchronized (packageGroupStore == null ? this : packageGroupStore) {
            return setManualLineStatus(userId, nodeId, landingId, status);
        }
    }

    private R setManualLineStatus(Long userId, Long nodeId, Long landingId, Integer status) {
        if (userId == null || nodeId == null || status == null) {
            return R.err("参数不全");
        }
        InboundLine line = getLine(userId, nodeId, landingId);
        if (line == null) {
            return R.err("线路不存在");
        }
        List<InboundUser> ius = lineInboundUsers(userId, nodeId, landingId);
        long now = System.currentTimeMillis();
        // 启用线路前先校验线路自身是否已到期或流量耗尽，防止仅改线路开关而底层转发拒绝恢复导致状态不一致
        if (status != 0) {
            if (packageGroupStore != null && packageGroupStore.sources(List.of(userId), now)
                    .line(userId, nodeId, landingId).packageBlockedReason() != null) {
                return R.err("该套餐线路已暂停，请先续费或启用套餐绑定");
            }
            if (line.getExpTime() != null && line.getExpTime() > 0 && line.getExpTime() <= now) {
                return R.err("该线路已到期，请先续期后再启用");
            }
            if (line.getFlow() != null && line.getFlow() > 0) {
                java.util.Map<Long, Forward> fwdMap = preloadForwardsForUsers(ius);
                long used = 0L;
                for (Forward f : fwdMap.values()) {
                    used += (f.getInFlow() == null ? 0L : f.getInFlow())
                            + (f.getOutFlow() == null ? 0L : f.getOutFlow());
                }
                if (com.admin.common.utils.AccountLimits.lineDepleted(line.getFlow(), used)) {
                    return R.err("该线路流量已跑满，请先加流量后再启用");
                }
            }
        }
        line.setStatus(status);
        line.setUpdatedTime(now);
        inboundLineMapper.updateById(line);

        User lineOwner = userMapper != null ? userMapper.selectById(userId) : null;
        boolean accountBlocked = status != 0 && lineOwner != null
                && com.admin.common.utils.AccountLimits.accountBlocked(lineOwner, now);

        for (InboundUser iu : ius) {
            if (iu.getGostForwardId() == null) {
                continue;
            }
            if (status != 0 && Integer.valueOf(0).equals(iu.getStatus()) && packageGroupStore != null
                    && packageGroupStore.ownsProtocol(userId, LineKey.of(nodeId, landingId), iu.getInboundId())) {
                continue;
            }
            try {
                if (status == 0) {
                    forwardService.pauseForward(iu.getGostForwardId());
                } else if (accountBlocked) {
                    Forward f = forwardService != null ? forwardService.getById(iu.getGostForwardId()) : null;
                    if (f != null && (f.getStatus() == null || f.getStatus() == 0) && accountPauseStore != null) {
                        accountPauseStore.record(f, accountBlockReason(lineOwner, now));
                    }
                } else {
                    forwardService.resumeForward(iu.getGostForwardId());
                }
            } catch (Exception e) {
                log.warn("线路[" + userId + "/" + nodeId + "/" + landingId + "] 转发["
                        + iu.getGostForwardId() + "] 状态切换失败: " + e.getMessage());
            }
        }
        return R.ok();
    }

    /**
     * 彻底收回某个车友的一条线路:删掉该线路下所有协议的分配记录和对应转发,
     * 端口一并释放。和停用不同,这个不可逆 —— 之后要再给他用,得重新分配,
     * UUID 和端口都会是新的。
     */
    @Override
    public R deleteLine(Long userId, Long nodeId, Long landingId) {
        synchronized (packageGroupStore == null ? this : packageGroupStore) {
            if (packageGroupStore != null && userId != null && nodeId != null) {
                var origins = packageGroupStore.sources(List.of(userId), System.currentTimeMillis())
                        .line(userId, nodeId, landingId);
                if (origins.activePackage()) {
                    return R.err("该线路仍由套餐授予：" + String.join("、", origins.grantedByPackages()) + "，请先修改套餐绑定");
                }
            }
            return deleteLine(userId, nodeId, landingId, false);
        }
    }

    private R deleteLine(Long userId, Long nodeId, Long landingId, boolean packageSync) {
        if (userId == null || nodeId == null) {
            return R.err("参数不全");
        }
        List<InboundUser> ius = lineInboundUsers(userId, nodeId, landingId);
        if (ius.isEmpty() && !packageSync) {
            return R.err("线路不存在");
        }
        List<String> failed = new java.util.ArrayList<>();
        for (InboundUser iu : ius) {
            if (iu.getGostForwardId() != null) {
                // 转发早就被手工删了 → deleteForwardOrReason 视为已删,照常清分配记录。
                // 节点离线/超时照删(见 deleteForwardOrReason);节点在线、gost 明确报错 → 这条分配保留,别的继续清,最后如实报失败。
                String reason = deleteForwardOrReason(iu.getGostForwardId(), packageSync);
                if (reason != null) {
                    log.warn("删除转发[" + iu.getGostForwardId() + "]失败,保留分配记录: " + reason);
                    failed.add("转发[" + iu.getGostForwardId() + "]" + reason);
                    continue;
                }
            }
            inboundUserMapper.deleteById(iu.getId());
        }
        if (!failed.isEmpty()) {
            if (!packageSync && failed.size() < ius.size()) {
                pushNodeSingbox(nodeId);
            }
            return R.err("有 " + failed.size() + " 条转发没删掉,线路先保留,请稍后重试:" + String.join(";", failed));
        }
        InboundLine line = getLine(userId, nodeId, landingId);
        if (line != null) {
            inboundLineMapper.deleteById(line.getId());
        }
        // 这条线路的别名和其下协议的车友名一起清(吞异常,不影响删除)
        nodeNameStore.deleteUserLine(userId, SubNames.lineKey(nodeId, landingId));
        for (InboundUser iu : ius) {
            nodeNameStore.deleteUserInbound(userId, iu.getInboundId());
        }
        if (!packageSync) {
            if (packageGroupStore != null) packageGroupStore.clearLine(userId, nodeId, landingId);
            pushNodeSingbox(nodeId);
        }
        return R.ok();
    }

    /** 给协议改显示名:只写 Inbound.remark。订阅链接按需从 remark 生成,不必重推 sing-box。 */
    @Override
    public R renameInbound(Long id, String remark) {
        if (id == null) {
            return R.err("参数不全");
        }
        Inbound in = this.getById(id);
        if (in == null) {
            return R.err("协议不存在");
        }
        String clean = remark == null ? "" : remark.replaceAll("[\\p{Cntrl}\\u2028\\u2029]+", " ").trim();
        in.setRemark(clean);
        this.updateById(in);
        return R.ok();
    }

    private static final String NAME_TABLE_MISSING = "车友节点名表暂时不可用(多半是数据库还没起来),面板会自己重试 —— 半分钟后再试,一直不行再重启面板";

    /**
     * 车友节点名弹窗的数据:这个车友的每条线路(别名 + 每个协议的名字)、每条转发的名字,
     * 以及「单条订阅 / 聚合订阅里实际显示成什么」(effLine / effAll)—— 用和订阅同一个函数算,
     * 客户端照着显示,不用自己再实现一遍规则。
     */
    @Override
    public R getUserNodeNames(Long userId) {
        if (userId == null) {
            return R.err("参数不全");
        }
        User u = userMapper.selectById(userId);
        if (u == null) {
            return R.err("用户不存在");
        }
        SubNames.UserNames names = nodeNameStore.load(userId);
        List<InboundUser> userIus = inboundUserMapper.selectList(new QueryWrapper<InboundUser>().eq("user_id", userId));
        java.util.Map<Long, Inbound> inboundMap = preloadInboundsForUsers(userIus);
        java.util.Map<Long, Node> nodeCache = preloadNodesForInbounds(inboundMap.values());
        java.util.Map<Long, String> landingNames = preloadLandingNamesForInbounds(inboundMap.values());
        java.util.Map<String, JSONObject> lineMap = new java.util.LinkedHashMap<>();
        for (InboundUser iu : userIus) {
            if (iu.getStatus() != null && iu.getStatus() == 0) {
                continue;
            }
            Inbound in = inboundMap.get(iu.getInboundId());
            if (in == null) {
                continue;
            }
            Long lid = in.getLandingId();
            String key = SubNames.lineKey(in.getNodeId(), lid);
            Node node = nodeCache.get(in.getNodeId());
            String nodeName = node != null ? node.getName() : ("机器#" + in.getNodeId());
            String ln = lid == null ? null : landingNameCached(lid, landingNames);
            String alias = names.line(in.getNodeId(), lid);
            JSONObject line = lineMap.get(key);
            if (line == null) {
                line = new JSONObject(true);
                line.put("nodeId", in.getNodeId());
                line.put("landingId", lid);
                line.put("nodeName", nodeName);
                line.put("landingName", ln);
                line.put("alias", alias == null ? "" : alias);
                line.put("inbounds", new com.alibaba.fastjson.JSONArray());
                lineMap.put(key, line);
            }
            String own = names.inbound(in.getId());
            JSONObject ib = new JSONObject(true);
            ib.put("inboundId", in.getId());
            ib.put("protocol", in.getProtocol());
            ib.put("remark", in.getRemark() == null ? "" : in.getRemark());
            ib.put("name", own == null ? "" : own);
            ib.put("effLine", SubNames.resolve(in.getProtocol(), in.getRemark(), nodeName, ln, lid != null, false, alias, own).text);
            ib.put("effAll", SubNames.resolve(in.getProtocol(), in.getRemark(), nodeName, ln, lid != null, true, alias, own).text);
            line.getJSONArray("inbounds").add(ib);
        }
        com.alibaba.fastjson.JSONArray fwds = new com.alibaba.fastjson.JSONArray();
        try {
            for (Forward f : forwardMapper.selectList(new QueryWrapper<Forward>().eq("user_id", userId.intValue()))) {
                // 协议线路自己的前置转发(inbound-{入站}-user-{车友})不单独进订阅,名字跟着协议走,不列
                if (f.getName() != null && f.getName().matches("^inbound-\\d+-user-\\d+$")) {
                    continue;
                }
                String own = names.forward(f.getId());
                String def = SubNames.forwardLinkName(f.getClientLink());
                JSONObject fj = new JSONObject(true);
                fj.put("forwardId", f.getId());
                fj.put("forwardName", f.getName());
                fj.put("inPort", f.getInPort());
                fj.put("hasLink", f.getClientLink() != null && !f.getClientLink().trim().isEmpty());
                fj.put("name", own == null ? "" : own);
                fj.put("defaultName", def);
                fj.put("effName", own != null ? own : def);
                fwds.add(fj);
            }
        } catch (Exception e) {
            log.warn("节点名弹窗取转发失败(client_link 列可能没建成): " + e.getMessage());
        }
        JSONObject res = new JSONObject(true);
        res.put("available", nodeNameStore.isAvailable());
        res.put("lines", new com.alibaba.fastjson.JSONArray(new java.util.ArrayList<>(lineMap.values())));
        res.put("forwards", fwds);
        return R.ok(res);
    }

    /**
     * 批量保存车友节点名。items[{scope:line|inbound|forward, nodeId, landingId, inboundId, forwardId, name}],
     * name 为空 = 清掉。先全部校验(归属 + 名字),有一条不对就一条都不写。
     */
    @Override
    public R saveUserNodeNames(Long userId, List<java.util.Map<String, Object>> items) {
        if (userId == null || items == null) {
            return R.err("参数不全");
        }
        if (!nodeNameStore.isAvailable()) {
            return R.err(NAME_TABLE_MISSING);
        }
        if (userMapper.selectById(userId) == null) {
            return R.err("用户不存在");
        }
        if (items.size() > 500) {
            return R.err("一次改得太多了");
        }
        List<String[]> writes = new java.util.ArrayList<>(); // [scope, refKey, name]
        for (java.util.Map<String, Object> it : items) {
            if (it == null) {
                continue;
            }
            String scope = it.get("scope") == null ? "" : String.valueOf(it.get("scope"));
            Object rawName = it.get("name");
            if (rawName != null && !(rawName instanceof String)) {
                return R.err("名字要填文字");
            }
            String[] nv = SubNames.normalize((String) rawName);
            if (nv[1] != null) {
                return R.err(nv[1] + ":" + nv[0]);
            }
            String refKey;
            try {
                switch (scope) {
                    case com.admin.common.task.UserNodeNameStore.SCOPE_LINE: {
                        Long nodeId = optLong(it.get("nodeId"));
                        Long landingId = optLong(it.get("landingId"));
                        if (landingId != null && landingId == 0L) {
                            landingId = null;
                        }
                        if (nodeId == null || lineInboundUsers(userId, nodeId, landingId).isEmpty()) {
                            return R.err("这个车友没有这条线路(机器 " + nodeId + ")");
                        }
                        refKey = SubNames.lineKey(nodeId, landingId);
                        break;
                    }
                    case com.admin.common.task.UserNodeNameStore.SCOPE_INBOUND: {
                        Long inboundId = optLong(it.get("inboundId"));
                        if (inboundId == null || inboundUserMapper.selectCount(new QueryWrapper<InboundUser>()
                                .eq("user_id", userId).eq("inbound_id", inboundId)) == 0) {
                            return R.err("这个车友没有这个协议(" + inboundId + ")");
                        }
                        refKey = String.valueOf(inboundId);
                        break;
                    }
                    case com.admin.common.task.UserNodeNameStore.SCOPE_FORWARD: {
                        Long forwardId = optLong(it.get("forwardId"));
                        Forward f = forwardId == null ? null : forwardMapper.selectById(forwardId);
                        if (f == null || f.getUserId() == null || f.getUserId().longValue() != userId) {
                            return R.err("这条转发不是这个车友的(" + forwardId + ")");
                        }
                        refKey = String.valueOf(forwardId);
                        break;
                    }
                    default:
                        return R.err("不认识的类型:" + scope);
                }
            } catch (NumberFormatException e) {
                return R.err("编号格式不对");
            }
            writes.add(new String[]{scope, refKey, nv[0]});
        }
        try {
            // 一个事务写完:中途数据库出错就整批回滚,不会只改了一半
            nodeNameStore.putAll(userId, writes);
        } catch (Exception e) {
            log.warn("保存车友节点名失败(已整批回滚): " + e.getMessage());
            String m = String.valueOf(e.getMessage());
            if (m.contains("doesn't exist") || e instanceof IllegalStateException) {
                return R.err(NAME_TABLE_MISSING);
            }
            // 原始 SQL 报错只进日志,不往界面上甩
            return R.err("保存失败,数据库没写进去(这次一条都没改),请稍后再试");
        }
        return getUserNodeNames(userId);
    }

    private static Long optLong(Object v) {
        if (v == null) {
            return null;
        }
        String s = String.valueOf(v).trim();
        if (s.isEmpty() || "null".equals(s)) {
            return null;
        }
        return Long.valueOf(s);
    }

    /**
     * 车友在这条线路上已经一个协议都没了 → 线路别名也清掉(取消分配、删协议、重启清理一个口径;
     * 不然以后再给他分配同一台机器 × 落地的协议,旧别名会冒出来)。吞异常,不影响原操作。
     */
    private void clearLineAliasIfEmpty(Long userId, Long nodeId, Long landingId) {
        try {
            if (userId != null && nodeId != null && lineInboundUsers(userId, nodeId, landingId).isEmpty()) {
                nodeNameStore.deleteUserLine(userId, SubNames.lineKey(nodeId, landingId));
                InboundLine orphanLine = getLine(userId, nodeId, landingId);
                if (orphanLine != null && orphanLine.getId() != null) {
                    inboundLineMapper.deleteById(orphanLine.getId());
                }
            }
        } catch (Exception e) {
            log.warn("清线路别名失败(不影响原操作): " + e.getMessage());
        }
    }

    /** 该车友在这条线路(机器 × 落地)下的所有协议分配记录 */
    private List<InboundUser> lineInboundUsers(Long userId, Long nodeId, Long landingId) {
        List<InboundUser> all = inboundUserMapper.selectList(
                new QueryWrapper<InboundUser>().eq("user_id", userId));
        java.util.Map<Long, Inbound> inboundMap = preloadInboundsForUsers(all);
        List<InboundUser> hit = new java.util.ArrayList<>();
        for (InboundUser iu : all) {
            Inbound in = inboundMap.get(iu.getInboundId());
            if (in == null || !nodeId.equals(in.getNodeId())) {
                continue;
            }
            Long lid = in.getLandingId();
            boolean same = (landingId == null) ? (lid == null) : landingId.equals(lid);
            if (same) {
                hit.add(iu);
            }
        }
        return hit;
    }

    // -------- helpers --------

    /** 汇总该节点所有入站 + 各入站用户,推 sing-box 配置到节点 */
    private R pushNodeSingbox(Long nodeId) {
        if (Boolean.TRUE.equals(DEFER_SINGBOX_PUSH.get())) {
            return R.ok();
        }
        List<Inbound> inbounds = this.list(new QueryWrapper<Inbound>().eq("node_id", nodeId));
        Map<Long, List<InboundUser>> usersByInbound = new HashMap<>();
        Map<Long, String> landingOutbounds = new HashMap<>();
        if (inbounds != null && !inbounds.isEmpty()) {
            java.util.List<Long> inboundIds = new java.util.ArrayList<>();
            java.util.Set<Long> landingIds = new java.util.LinkedHashSet<>();
            for (Inbound in : inbounds) {
                if (in == null || in.getId() == null) {
                    continue;
                }
                inboundIds.add(in.getId());
                usersByInbound.put(in.getId(), new java.util.ArrayList<>());
                if (in.getLandingId() != null) {
                    landingIds.add(in.getLandingId());
                }
            }
            if (!inboundIds.isEmpty()) {
                List<InboundUser> allUsers = inboundUserMapper.selectList(
                        new QueryWrapper<InboundUser>().in("inbound_id", inboundIds));
                if (allUsers != null) {
                    for (InboundUser iu : allUsers) {
                        if (iu != null && iu.getInboundId() != null) {
                            usersByInbound.computeIfAbsent(iu.getInboundId(), k -> new java.util.ArrayList<>()).add(iu);
                        }
                    }
                }
            }
            if (!landingIds.isEmpty()) {
                List<com.admin.entity.Landing> landings = landingIds.size() == 1
                        ? java.util.Collections.singletonList(landingMapper.selectById(landingIds.iterator().next()))
                        : landingMapper.selectBatchIds(landingIds);
                if (landings != null) {
                    for (com.admin.entity.Landing landing : landings) {
                        if (landing != null && landing.getId() != null && landing.getOutboundJson() != null) {
                            landingOutbounds.put(landing.getId(), landing.getOutboundJson());
                        }
                    }
                }
            }
        }
        GostDto r = SingboxUtil.SetSingboxConfig(nodeId, inbounds, usersByInbound, landingOutbounds, null);
        if (r == null || !"OK".equals(r.getMsg())) {
            if (nodeId != null) {
                DIRTY_SINGBOX_NODES.add(nodeId);
            }
            return R.err("下发 sing-box 配置失败:" + (r != null && r.getMsg() != null ? r.getMsg() : "节点无响应/超时"));
        }
        if (nodeId != null) {
            DIRTY_SINGBOX_NODES.remove(nodeId);
        }
        return R.ok();
    }

    public record PortCapacity(int used, int available) {}

    public PortCapacity packagePortCapacity(long nodeId) {
        return packagePortCapacity(nodeId, Set.of());
    }

    private PortCapacity packagePortCapacity(long nodeId, Set<Integer> busyPorts) {
        Set<Integer> used = collectNodeUsedPorts(nodeId);
        used.addAll(busyPorts);
        int[] bounds = resolveHybridPortBounds(nodeId);
        int occupied = (int) used.stream().filter(p -> p >= bounds[2] && p <= bounds[3]).count();
        return new PortCapacity(occupied, bounds[3] - bounds[2] + 1 - occupied);
    }

    public record PackageLineSnapshot(InboundLine line, Map<Long, InboundUser> assignments, Map<Long, Forward> forwards) {
        public boolean exists() {
            return line != null || !assignments.isEmpty();
        }

        Forward forward(InboundUser assignment) {
            return assignment.getGostForwardId() == null ? null : forwards.get(assignment.getGostForwardId());
        }
    }

    public PackageLineSnapshot packageLineSnapshot(long userId, LineKey key) {
        Long landingId = key.inboundLandingId();
        List<InboundUser> assignments = lineInboundUsers(userId, key.nodeId(), landingId);
        Map<Long, InboundUser> byInbound = new LinkedHashMap<>();
        assignments.forEach(iu -> byInbound.putIfAbsent(iu.getInboundId(), iu));
        return new PackageLineSnapshot(getLine(userId, key.nodeId(), landingId), byInbound,
                preloadForwardsForUsers(assignments));
    }

    /**
     * 对账只补缺失协议，已有的凭据、订阅和公网端口原地保留。
     * 套餐调用方按节点持有批次并统一下发 sing-box。
     */
    public R applyPackageLine(User user, Node node, LineKey key, PackageLineSnapshot snapshot,
                              List<Inbound> desired, Set<Long> manualInbounds, boolean manual, boolean active,
                              boolean delete, long expTime, long flow, Integer limiter, boolean online,
                              Set<Integer> busyPorts) {
        long now = System.currentTimeMillis();
        InboundLine line = snapshot.line();
        boolean changed = !active && !manual && line != null
                && writePackageLine(line, 0, line.getExpTime(), line.getFlow(), now);
        if (!online) {
            return R.err("节点离线，线路待同步");
        }
        if (delete && !active && !manual) {
            return deleteLine(user.getId(), key.nodeId(), key.inboundLandingId(), true);
        }

        Map<Long, InboundUser> byInbound = snapshot.assignments();
        Set<Long> desiredIds = desired.stream().map(Inbound::getId).collect(java.util.stream.Collectors.toSet());
        int needed = (int) desired.stream().filter(in -> {
            InboundUser iu = byInbound.get(in.getId());
            return iu == null || snapshot.forward(iu) == null;
        }).count();
        List<String> errors = new java.util.ArrayList<>();
        if (needed > 0) {
            int free = packagePortCapacity(node.getId(), busyPorts).available();
            if (needed > free) {
                String error = "公网端口不足，需要 " + needed + " 个，剩余 " + free + " 个";
                if (!snapshot.exists()) return R.err(error);
                errors.add(error);
            }
        }

        boolean canAllocate = errors.isEmpty();
        if (active && (line == null || line.getSubToken() == null || line.getSubToken().isBlank())) {
            line = getOrCreateLine(user.getId(), key.nodeId(), key.inboundLandingId(), manual ? null : flow,
                    manual ? null : expTime);
            changed = true;
        }

        long used = snapshot.forwards().values().stream().mapToLong(f ->
                java.util.Objects.requireNonNullElse(f.getInFlow(), 0L)
                        + java.util.Objects.requireNonNullElse(f.getOutFlow(), 0L)).sum();
        Long effectiveFlow = manual && line != null ? line.getFlow() : Long.valueOf(flow);
        boolean accountBlocked = com.admin.common.utils.AccountLimits.accountBlocked(user, now);
        boolean lineEnabled = manual
                ? line == null || (Integer.valueOf(1).equals(line.getStatus())
                    && !com.admin.common.utils.AccountLimits.expired(line.getExpTime(), now)
                    && !com.admin.common.utils.AccountLimits.lineDepleted(effectiveFlow, used))
                : active && !com.admin.common.utils.AccountLimits.lineDepleted(effectiveFlow, used);
        if (!manual && active) {
            changed |= writePackageLine(line, lineEnabled ? 1 : 0, expTime, flow, now);
        }

        for (InboundUser iu : byInbound.values()) {
            if (manualInbounds.contains(iu.getInboundId())) continue;
            boolean selected = desiredIds.contains(iu.getInboundId());
            // 整线暂停保留协议开关，便于节点用户列表和到期诊断显示原有分配。
            if ((active || manual) && !java.util.Objects.equals(iu.getStatus(), selected ? 1 : 0)) {
                iu.setStatus(selected ? 1 : 0);
                inboundUserMapper.updateById(iu);
                changed = true;
            }
            Forward forward = snapshot.forward(iu);
            if (forward != null) {
                changed |= applyPackageForward(user, forward, selected, lineEnabled, accountBlocked, expTime, limiter, now, errors);
            }
        }
        for (Inbound in : canAllocate ? desired : List.<Inbound>of()) {
            InboundUser existing = byInbound.get(in.getId());
            if (existing != null && (manualInbounds.contains(in.getId()) || snapshot.forward(existing) != null)) continue;
            R result = assignOneNoPush(in, node, user, limiter, expTime, line.getSubToken(), busyPorts, existing);
            if (result.getCode() != 0) {
                errors.add(in.getProtocol() + "：" + result.getMsg());
                continue;
            }
            changed = true;
            InboundUser assignment = (InboundUser) result.getData();
            if (lineEnabled && !accountBlocked) continue;
            Forward forward = forwardMapper.selectById(assignment.getGostForwardId());
            if (forward != null) {
                applyPackageForward(user, forward, true, lineEnabled, accountBlocked, expTime, limiter, now, errors);
            }
        }
        return errors.isEmpty() ? R.ok(changed) : R.err(String.join("；", errors));
    }

    private boolean writePackageLine(InboundLine line, int status, Long expTime, Long flow, long now) {
        if (java.util.Objects.equals(line.getStatus(), status) && java.util.Objects.equals(line.getExpTime(), expTime)
                && java.util.Objects.equals(line.getFlow(), flow)) return false;
        inboundLineMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<InboundLine>()
                .eq("id", line.getId()).set("status", status).set("exp_time", expTime)
                .set("flow", flow).set("updated_time", now));
        return true;
    }

    private boolean applyPackageForward(User user, Forward f, boolean selected, boolean lineEnabled, boolean accountBlocked,
                                     long expTime, Integer limiter, long now, List<String> errors) {
        boolean run = selected && lineEnabled && !accountBlocked;
        boolean paused = Integer.valueOf(0).equals(f.getStatus());
        boolean speedChanged = !java.util.Objects.equals(f.getSpeedId(), limiter);
        boolean expiryChanged = !java.util.Objects.equals(f.getExpTime(), expTime);
        if (!run) {
            if (!paused) {
                R result = forwardService.pauseForwardAsSystem(f.getId());
                if (result.getCode() != 0) {
                    errors.add("暂停转发 " + f.getId() + " 失败：" + result.getMsg());
                    return false;
                }
            }
            if (accountPauseStore != null) {
                if (accountBlocked && selected && lineEnabled) {
                    accountPauseStore.record(f, accountBlockReason(user, now));
                } else {
                    accountPauseStore.remove(f.getId());
                }
            }
            if (selected && (expiryChanged || speedChanged)) {
                forwardMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<Forward>()
                        .eq("id", f.getId()).set("exp_time", expTime).set("speed_id", limiter).set("updated_time", now));
                return true;
            }
            return !paused;
        }
        if (!Integer.valueOf(1).equals(f.getStatus()) || speedChanged) {
            f.setSpeedId(limiter);
            f.setExpTime(expTime);
            f.setStatus(1);
            R result = forwardService.repushPackageForward(f);
            if (result.getCode() != 0) {
                errors.add("下发转发 " + f.getId() + " 失败：" + result.getMsg());
                return false;
            }
            forwardMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<Forward>()
                    .eq("id", f.getId()).set("speed_id", limiter).set("exp_time", expTime)
                    .set("status", 1).set("updated_time", now));
            if (accountPauseStore != null) accountPauseStore.remove(f.getId());
            return true;
        }
        if (expiryChanged) {
            forwardMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<Forward>()
                    .eq("id", f.getId()).set("exp_time", expTime).set("updated_time", now));
            return true;
        }
        return false;
    }

    /** 收集该节点上已被 Inbound(listenPort) 与 Forward(inPort / outPort) 占用的全部端口 */
    private java.util.Set<Integer> collectNodeUsedPorts(Long nodeId) {
        java.util.Set<Integer> used = new java.util.HashSet<>();
        if (nodeId == null) {
            return used;
        }
        List<Inbound> inbounds = this.list(new QueryWrapper<Inbound>().eq("node_id", nodeId));
        if (inbounds != null) {
            for (Inbound in : inbounds) {
                if (in != null && in.getListenPort() != null) {
                    used.add(in.getListenPort());
                }
            }
        }
        if (tunnelMapper != null && forwardMapper != null) {
            List<Tunnel> inTunnels = tunnelMapper.selectList(new QueryWrapper<Tunnel>().eq("in_node_id", nodeId));
            if (inTunnels != null && !inTunnels.isEmpty()) {
                java.util.List<Long> tids = new java.util.ArrayList<>();
                for (Tunnel t : inTunnels) {
                    if (t != null && t.getId() != null) {
                        tids.add(t.getId());
                    }
                }
                if (!tids.isEmpty()) {
                    List<Forward> fs = forwardMapper.selectList(new QueryWrapper<Forward>().in("tunnel_id", tids));
                    if (fs != null) {
                        for (Forward f : fs) {
                            if (f != null && f.getInPort() != null) {
                                used.add(f.getInPort());
                            }
                        }
                    }
                }
            }
            List<Tunnel> outTunnels = tunnelMapper.selectList(new QueryWrapper<Tunnel>().eq("out_node_id", nodeId));
            if (outTunnels != null && !outTunnels.isEmpty()) {
                java.util.List<Long> tids = new java.util.ArrayList<>();
                for (Tunnel t : outTunnels) {
                    if (t != null && t.getId() != null) {
                        tids.add(t.getId());
                    }
                }
                if (!tids.isEmpty()) {
                    List<Forward> fs = forwardMapper.selectList(new QueryWrapper<Forward>().in("tunnel_id", tids));
                    if (fs != null) {
                        for (Forward f : fs) {
                            if (f != null && f.getOutPort() != null) {
                                used.add(f.getOutPort());
                            }
                        }
                    }
                }
            }
        }
        return used;
    }

    /**
     * 计算当前节点的 hybrid 公网端口区间：[preferredMin, preferredMax, fallbackMin, fallbackMax]。
     * 优先与 20000-39999 求交集；若节点自身配置了不相交的 [portSta, portEnd]（如 10000-19999 或 50000-60000），
     * 自动回落到节点允许区间，避免连试 25 次全因「不在允许范围」失败。
     */
    private int[] resolveHybridPortBounds(Long nodeId) {
        Node node = nodeMapper != null ? nodeMapper.selectById(nodeId) : null;
        if (node != null && node.getPortSta() != null && node.getPortEnd() != null
                && node.getPortSta() >= 1 && node.getPortEnd() <= 65535
                && node.getPortEnd() >= node.getPortSta()) {
            int interMin = Math.max(20000, node.getPortSta());
            int interMax = Math.min(39999, node.getPortEnd());
            if (interMin <= interMax) {
                return new int[]{interMin, interMax, node.getPortSta(), node.getPortEnd()};
            }
            return new int[]{node.getPortSta(), node.getPortEnd(), node.getPortSta(), node.getPortEnd()};
        }
        return new int[]{20000, 39999, 20000, 39999};
    }

    /** 给 hybrid 转发分配公网口，优先走 [20000-39999] 与节点端口范围的交集，耗尽或不相交时回落节点允许范围 */
    private Integer allocateHybridPort(Long nodeId, java.util.Set<Integer> knownBusy) {
        java.util.Set<Integer> used = collectNodeUsedPorts(nodeId);
        if (knownBusy != null && !knownBusy.isEmpty()) {
            used.addAll(knownBusy);
        }
        int[] bounds = resolveHybridPortBounds(nodeId);
        for (int p = bounds[0]; p <= bounds[1]; p++) {
            if (!used.contains(p)) {
                return p;
            }
        }
        for (int p = bounds[2]; p <= bounds[3]; p++) {
            if (!used.contains(p)) {
                return p;
            }
        }
        return null;
    }

    /**
     * 车友专属限速器名(每车友唯一)。避开规则 id 的小数字段(900000000 偏移),用于 gost 服务级 `$` 限速。
     * gost 的 UDP 转发(Hy2/TUIC)只认 `$`、不认 per-IP;每车友独立一个限速器 → TCP+UDP 都限住、车友间互不影响。
     */
    private Integer perUserLimiterName(Long userId) {
        return (int) (com.admin.common.task.CheckGostConfigAsync.PER_USER_LIMITER_BASE + userId);
    }

    private static final int MAX_PORT_TRIES = 25;

    private R createForwardAutoPort(ForwardDto fdto, User user, Long nodeId) {
        return createForwardAutoPort(fdto, user, nodeId, new java.util.HashSet<>());
    }

    private R createForwardAutoPort(ForwardDto fdto, User user, Long nodeId, java.util.Set<Integer> knownBusy) {
        int[] bounds = resolveHybridPortBounds(nodeId);
        Integer firstCandidate = allocateHybridPort(nodeId, knownBusy);
        if (firstCandidate == null) {
            return R.err("当前节点可用端口范围(" + bounds[2] + "-" + bounds[3] + ")已无空闲端口");
        }
        int from = firstCandidate;
        int tried = 0;
        int lastTried = from;
        while (tried < MAX_PORT_TRIES) {
            Integer p = (tried == 0) ? firstCandidate : allocateHybridPort(nodeId, knownBusy);
            if (p == null) {
                break;
            }
            tried++;
            lastTried = p;
            fdto.setInPort(p);
            R fr = forwardService.createForwardForUser(fdto, user.getId().intValue(), user.getUser());
            if (fr.getCode() == 0 && fr.getData() != null) {
                return fr;
            }
            String msg = fr.getMsg() == null ? "" : fr.getMsg();
            if (msg.contains("already in use") || msg.contains("已被占用") || msg.contains("不在允许范围")) {
                knownBusy.add(p);
                continue;
            }
            return fr;
        }
        return R.err("连续试了 " + tried + " 个端口(" + from + "-" + lastTried
                + ")都被占用,分配中止。请检查这台机器上是否有其它程序占着这段端口,"
                + "或在转发机设置里把端口范围调开。");
    }

    /** 确保节点有一条端口转发隧道(入口机=该节点),没有则建 */
    private Tunnel ensurePortForwardTunnel(Long nodeId) {
        String name = "inbound-tunnel-node" + nodeId;
        // 【为什么要按名字认,而不是"这台机上随便哪条端口转发隧道"】
        // 原来的条件是 in_node_id=nodeId AND type=1 limit 1 —— 只要这台机上有任何一条端口转发
        // 隧道就拿来用,包括用户自己手建的那条。于是协议/车友的转发全被塞进用户的隧道里。
        // 用户哪天把那条隧道连带转发一起删了,这些转发跟着没,inbound_user 就变成
        // 指向不存在转发的孤儿:链接空掉、订阅空掉,而「一键全协议」看到记录还在只会跳过 ——
        // 表现就是"协议都在,但一条链接都出不来",而且怎么点都修不回来。
        // 三月就是这么踩的:隧道页那条手建的「香港端口转发」里躺着 12 条协议/车友转发。
        Tunnel tunnel = tunnelMapper.selectOne(new QueryWrapper<Tunnel>()
                .eq("in_node_id", nodeId).eq("type", TUNNEL_TYPE_PORT_FORWARD)
                .eq("name", name).last("limit 1"));
        // 【IPv6 机器】默认监听 0.0.0.0,节点程序(gost)看到 0.0.0.0 就只开 IPv4 监听(go-gost/x/internal/net/net.go
        // IsIPv4 → tcp4/udp4),只有 IPv6 的机器上客户端根本连不进来。粉丝反馈「v6 机器 TMS 的节点不通、
        // S-UI 的能通」(S-UI 监听 ::)(2026-10-28)。
        // 只对「节点地址是 IPv6」的机器改成 [::](双栈):IPv4 机器一个字节都不变 —— 有的 VPS 关了 IPv6,
        // 那里绑 [::] 会失败,不能动老用户。IPv6 机器上原来就不通,改了不会影响正在用的人。
        // 【车主在客户端开了 IPv6(ipv6_dual=1)】同样用 [::]:开启时这台还没有自动隧道的话,开关只记了 ipv6_dual,
        // 之后分配协议新建的隧道若还是 0.0.0.0,新协议只听 IPv4,卡片却显示已开启(2026-11-03 复验)。
        // [::] 下发给节点是 ":端口"(GostUtil.listenAddr),和开关切过去的地址同一个写法;老节点程序也认
        // (":端口" 不是 IPv4 写法 → tcp/udp 双栈,机器没 IPv6 时 Go 自动回落 IPv4)。关闭 IPv6 后 ipv6_dual=0,照旧 0.0.0.0。
        boolean v6Node = listensDualStack(nodeId);
        if (tunnel != null) {
            if (v6Node) {
                tunnel = upgradeTunnelToDualStack(tunnel);
            }
            return tunnel;
        }
        TunnelDto tdto = new TunnelDto();
        tdto.setName(name);
        tdto.setInNodeId(nodeId);
        tdto.setType(TUNNEL_TYPE_PORT_FORWARD);
        tdto.setFlow(1);
        tdto.setTrafficRatio(BigDecimal.ONE);
        tdto.setProtocol("tls");
        if (v6Node) {
            tdto.setTcpListenAddr(DUAL_STACK_LISTEN);
            tdto.setUdpListenAddr(DUAL_STACK_LISTEN);
        }
        R r = tunnelService.createTunnel(tdto);
        if (r.getCode() != 0) {
            return null;
        }
        // 建完回查也要按名字认:以前这里漏了名字,机器上已有手建的端口转发隧道时,
        // 第一次分配协议的转发会落进那条手建隧道(之后的分配走上面按名字查,才进自动隧道)
        return tunnelMapper.selectOne(new QueryWrapper<Tunnel>()
                .eq("in_node_id", nodeId).eq("type", TUNNEL_TYPE_PORT_FORWARD)
                .eq("name", name).last("limit 1"));
    }

    /** IPv6 机器上转发要监听的地址:[::] 让 gost 用双栈 tcp/udp(还能顺带收 IPv4) */
    private static final String DUAL_STACK_LISTEN = "[::]";

    /** 新建 / 空的自动隧道要不要听 [::]:节点登记的地址是 IPv6 字面量(IPv6 机器),或车主开了 IPv6(ipv6_dual=1) */
    private boolean listensDualStack(Long nodeId) {
        Node node = nodeMapper.selectById(nodeId);
        if (node == null) {
            return false;
        }
        return SingboxUtil.isIpv6Literal(node.getServerIp() == null ? null : node.getServerIp().trim())
                || Integer.valueOf(1).equals(node.getIpv6Dual());
    }

    /**
     * IPv6 机器上已有、还监听 0.0.0.0 的自动隧道 → 只在【隧道上一条转发都没有】时改成 [::]。
     *
     * 【为什么不升级有转发的隧道】要让已有转发换监听地址只能让节点重新下发,而节点程序(gost)更新服务是
     * 「先关旧监听、再起新的」,tcp/udp 逐条处理、中途失败就停、不回滚 —— 新地址一旦绑不上,原来的 IPv4 监听
     * 已经没了,线路断掉且推不回来(2026-10-28 四轮真跑验收:限速被清、暂停被恢复、重试死循环、推回失败……)。
     * 「不能影响老用户」→ 有转发的一律不动:只有 IPv6 的机器上这些线路本来就不通;靠域名走 IPv4 的照常能用。
     * 想修好的 IPv6 机器:删掉这台机器上的协议/线路(本来就用不了),再一键重建,这里看到空隧道就会升级。
     * 没有转发 = 节点上没有要动的服务,只改库,零风险。只改值为 0.0.0.0 的列,用户手改过的地址不动。
     */
    private Tunnel upgradeTunnelToDualStack(Tunnel tunnel) {
        boolean tcpOld = "0.0.0.0".equals(tunnel.getTcpListenAddr());
        boolean udpOld = "0.0.0.0".equals(tunnel.getUdpListenAddr());
        if (!tcpOld && !udpOld) {
            return tunnel;
        }
        long forwards = forwardService.count(new QueryWrapper<Forward>().eq("tunnel_id", tunnel.getId()));
        if (forwards > 0) {
            return tunnel;
        }
        // 只 SET 这两列(不能 new Tunnel() 再 updateById:Tunnel.flow 是 int,默认 0 会被一起写进去)
        LambdaUpdateWrapper<Tunnel> uw = new LambdaUpdateWrapper<Tunnel>().eq(Tunnel::getId, tunnel.getId());
        if (tcpOld) uw.eq(Tunnel::getTcpListenAddr, "0.0.0.0").set(Tunnel::getTcpListenAddr, DUAL_STACK_LISTEN);
        if (udpOld) uw.eq(Tunnel::getUdpListenAddr, "0.0.0.0").set(Tunnel::getUdpListenAddr, DUAL_STACK_LISTEN);
        tunnelMapper.update(null, uw);
        Tunnel fresh = tunnelMapper.selectById(tunnel.getId());
        return fresh != null ? fresh : tunnel;
    }

    /** 分配 sing-box 本机监听口(40000-65535,避开 gost 公网口段与当前节点已占用端口) */
    private Integer allocateListenPort(Long nodeId, java.util.Set<Integer> usedPorts) {
        List<Inbound> inbounds = this.list(new QueryWrapper<Inbound>().eq("node_id", nodeId));
        int max = SINGBOX_LISTEN_BASE - 1;
        if (inbounds != null) {
            for (Inbound in : inbounds) {
                Integer lp = in == null ? null : in.getListenPort();
                if (lp != null && lp >= SINGBOX_LISTEN_BASE && lp < 65535 && lp > max) {
                    max = lp;
                }
            }
        }
        java.util.Set<Integer> used = usedPorts != null ? usedPorts : collectNodeUsedPorts(nodeId);
        for (int p = max + 1; p <= 65535; p++) {
            if (!used.contains(p)) {
                return p;
            }
        }
        for (int p = SINGBOX_LISTEN_BASE; p <= max; p++) {
            if (!used.contains(p)) {
                return p;
            }
        }
        return null;
    }

    /** 随机 8 位十六进制 shortId */
    private String randomShortId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    @Override
    public R resetSubToken(Long userId, Long nodeId, Long landingId, boolean resetAll) {
        if (userId == null) {
            return R.err("缺少用户ID");
        }
        User u = userMapper.selectById(userId);
        if (u == null) {
            return R.err("用户不存在");
        }
        String newToken = UUID.randomUUID().toString().replace("-", "");
        if (resetAll) {
            User update = new User();
            update.setId(userId);
            update.setAllSubToken(newToken);
            update.setUpdatedTime(System.currentTimeMillis());
            userMapper.updateById(update);
            JSONObject data = new JSONObject();
            data.put("allSubToken", newToken);
            return R.ok(data);
        }
        if (nodeId == null) {
            return R.err("缺少节点ID");
        }
        InboundLine line = getLine(userId, nodeId, landingId);
        if (line != null) {
            line.setSubToken(newToken);
            line.setUpdatedTime(System.currentTimeMillis());
            inboundLineMapper.updateById(line);
        }
        QueryWrapper<Inbound> iqw = new QueryWrapper<Inbound>().eq("node_id", nodeId);
        if (landingId == null) {
            iqw.isNull("landing_id");
        } else {
            iqw.eq("landing_id", landingId);
        }
        List<Inbound> inbounds = this.list(iqw);
        int updated = 0;
        if (inbounds != null && !inbounds.isEmpty()) {
            List<Long> inboundIds = new java.util.ArrayList<>();
            for (Inbound in : inbounds) {
                if (in != null && in.getId() != null) {
                    inboundIds.add(in.getId());
                }
            }
            if (!inboundIds.isEmpty()) {
                List<InboundUser> ius = inboundUserMapper.selectList(
                        new QueryWrapper<InboundUser>().in("inbound_id", inboundIds).eq("user_id", userId));
                if (ius != null) {
                    for (InboundUser iu : ius) {
                        iu.setSubToken(newToken);
                        inboundUserMapper.updateById(iu);
                        updated++;
                    }
                }
            }
        }
        if (line == null && updated == 0) {
            return R.err("未找到该线路的订阅记录");
        }
        JSONObject data = new JSONObject();
        data.put("subToken", newToken);
        return R.ok(data);
    }

    @Override
    public R resetSocksPassword(Long inboundUserId) {
        if (inboundUserId == null) {
            return R.err("缺少分配记录ID");
        }
        InboundUser iu = inboundUserMapper.selectById(inboundUserId);
        if (iu == null) {
            return R.err("分配记录不存在");
        }
        Inbound in = this.getById(iu.getInboundId());
        if (in == null || !isStandaloneProxy(in.getProtocol())) {
            return R.err("该记录不是独立代理协议(SOCKS5/HTTP/HTTPS)");
        }
        String newUuid = UUID.randomUUID().toString();
        String newPassword = UUID.randomUUID().toString().replace("-", "");
        iu.setUuid(newUuid);
        iu.setPassword(newPassword);
        inboundUserMapper.updateById(iu);
        pushNodeSingbox(in.getNodeId());
        JSONObject data = new JSONObject();
        data.put("username", SingboxUtil.socksUsername(newUuid));
        data.put("password", newPassword);
        return R.ok(data);
    }

    @Override
    public R testSocksNode(Long inboundUserId, Long requesterUserId, boolean isAdmin) {
        if (inboundUserId == null) {
            return R.err("缺少分配记录ID");
        }
        InboundUser iu = inboundUserMapper.selectById(inboundUserId);
        if (iu == null) {
            return R.err("分配记录不存在");
        }
        Inbound in = this.getById(iu.getInboundId());
        if (in == null || !isStandaloneProxy(in.getProtocol())) {
            return R.err("该记录不是独立代理协议(SOCKS5/HTTP/HTTPS)");
        }
        if (!isAdmin) {
            boolean own = requesterUserId != null && requesterUserId.equals(iu.getUserId());
            boolean nodeAdmin = com.admin.common.utils.NodePermissionHelper.canManageNode(userMapper, in.getNodeId());
            if (!own && !nodeAdmin) {
                return R.err(403, "无权测试该 SOCKS5 代理");
            }
        }
        Node node = nodeMapper.selectById(in.getNodeId());
        Forward f = iu.getGostForwardId() == null ? null : forwardMapper.selectById(iu.getGostForwardId());
        if (node == null || f == null || f.getInPort() == null) {
            return R.err("未找到节点或端口信息");
        }
        String host = linkHost(node);
        if (host == null || host.isEmpty()) {
            return R.err("节点缺少可连接地址");
        }
        String username = SingboxUtil.socksUsername(iu.getUuid());
        String password = iu.getPassword();
        String protoLower = in.getProtocol().toLowerCase();
        JSONObject probe = "socks".equals(protoLower)
                ? com.admin.common.utils.SocksProbeUtil.probe(host, f.getInPort(), username, password)
                : com.admin.common.utils.SocksProbeUtil.probeHttp(host, f.getInPort(), username, password, "https".equals(protoLower));
        return R.ok(probe);
    }

    @Override
    public R getNodeUsers(Long nodeId, Long landingId) {
        if (Long.valueOf(0).equals(landingId)) landingId = null;
        if (nodeId == null) {
            return R.err("缺少节点ID");
        }
        Node node = nodeMapper.selectById(nodeId);
        if (node == null) {
            return R.err("节点不存在");
        }
        String landingName = null;
        if (landingId != null) {
            com.admin.entity.Landing l = landingMapper.selectById(landingId);
            if (l != null) landingName = l.getName();
        }
        QueryWrapper<Inbound> iqw = new QueryWrapper<Inbound>().eq("node_id", nodeId);
        if (landingId == null) {
            iqw.isNull("landing_id");
        } else {
            iqw.eq("landing_id", landingId);
        }
        List<Inbound> inbounds = this.list(iqw);
        if (inbounds.isEmpty()) {
            return R.ok(new com.alibaba.fastjson.JSONArray());
        }
        java.util.Map<Long, Inbound> inboundMap = new java.util.HashMap<>();
        List<Long> inboundIds = new java.util.ArrayList<>();
        for (Inbound in : inbounds) {
            inboundMap.put(in.getId(), in);
            inboundIds.add(in.getId());
        }
        List<InboundUser> ius = inboundUserMapper.selectList(
                new QueryWrapper<InboundUser>().in("inbound_id", inboundIds));
        java.util.Map<Long, List<InboundUser>> byUser = new java.util.LinkedHashMap<>();
        for (InboundUser iu : ius) {
            if (iu.getStatus() != null && iu.getStatus() == 0) continue;
            byUser.computeIfAbsent(iu.getUserId(), k -> new java.util.ArrayList<>()).add(iu);
        }
        java.util.Map<Long, Forward> forwardCache = preloadForwardsForUsers(ius);
        java.util.Map<Long, User> userCache = preloadUsersByIds(byUser.keySet());
        java.util.Map<Long, InboundLine> lineByUser = preloadNodeLines(nodeId, landingId);
        PackageGroupStore.SourceView packageSources = packageGroupStore == null ? null
                : packageGroupStore.sources(byUser.keySet(), System.currentTimeMillis());
        String host = linkHost(node);
        com.alibaba.fastjson.JSONArray result = new com.alibaba.fastjson.JSONArray();
        for (java.util.Map.Entry<Long, List<InboundUser>> entry : byUser.entrySet()) {
            Long uid = entry.getKey();
            User u = userCache.get(uid);
            String userName = u != null ? u.getUser() : ("用户#" + uid);
            InboundLine lineRec = lineByUser.get(uid);
            Integer lineStatus = lineRec != null ? lineRec.getStatus() : 1;
            String token = lineRec != null ? lineRec.getSubToken() : null;
            long lineFlow = 0L;
            com.alibaba.fastjson.JSONArray protocols = new com.alibaba.fastjson.JSONArray();
            com.alibaba.fastjson.JSONArray socksNodes = new com.alibaba.fastjson.JSONArray();
            for (InboundUser iu : entry.getValue()) {
                if ((token == null || token.isEmpty()) && iu.getSubToken() != null && !iu.getSubToken().isEmpty()) {
                    token = iu.getSubToken();
                }
                Forward f = null;
                if (iu.getGostForwardId() != null) {
                    f = forwardCache.get(iu.getGostForwardId());
                    if (f != null) {
                        lineFlow += (f.getInFlow() == null ? 0L : f.getInFlow())
                                + (f.getOutFlow() == null ? 0L : f.getOutFlow());
                    }
                }
                Inbound in = inboundMap.get(iu.getInboundId());
                if (in == null) continue;
                JSONObject pObj = new JSONObject();
                pObj.put("id", iu.getId());
                pObj.put("inboundId", in.getId());
                pObj.put("protocol", in.getProtocol());
                pObj.put("remark", in.getRemark());
                protocols.add(pObj);

                if (isStandaloneProxy(in.getProtocol()) && f != null && f.getInPort() != null
                        && host != null && !host.isEmpty()) {
                    String username = SingboxUtil.socksUsername(iu.getUuid());
                    String password = iu.getPassword();
                    if (!username.isEmpty() && password != null && !password.isEmpty()) {
                        String remark = SubNames.resolve(in.getProtocol(), in.getRemark(), node.getName(),
                                landingName, landingId != null, true, null, null).text;
                        String protoLower = in.getProtocol().toLowerCase();
                        String proxyLink = "socks".equals(protoLower)
                                ? SingboxUtil.buildSocksLink(iu.getUuid(), password, host, f.getInPort(), remark)
                                : SingboxUtil.buildHttpLink(protoLower, iu.getUuid(), password, host, f.getInPort(), remark);
                        JSONObject sn = new JSONObject();
                        sn.put("inboundUserId", iu.getId());
                        sn.put("inboundId", in.getId());
                        sn.put("protocol", protoLower);
                        sn.put("nodeId", nodeId);
                        sn.put("nodeName", node.getName());
                        sn.put("landingId", landingId);
                        sn.put("type", landingId != null ? "relay" : "direct");
                        sn.put("landingName", landingName);
                        sn.put("remark", in.getRemark());
                        sn.put("host", host);
                        sn.put("port", f.getInPort());
                        sn.put("username", username);
                        sn.put("password", password);
                        sn.put("colonFormat", SingboxUtil.uriHost(host) + ":" + f.getInPort() + ":" + username + ":" + password);
                        sn.put("link", proxyLink);
                        sn.put("lineStatus", lineStatus);
                        socksNodes.add(sn);
                    }
                }
            }
            JSONObject item = new JSONObject();
            item.put("userId", uid);
            item.put("userName", userName);
            item.put("nodeId", nodeId);
            item.put("nodeName", node.getName());
            item.put("landingId", landingId);
            item.put("landingName", landingName);
            item.put("subToken", token);
            item.put("flow", lineFlow);
            item.put("quotaGb", lineRec != null ? lineRec.getFlow() : null);
            item.put("lineExpTime", lineRec != null ? lineRec.getExpTime() : null);
            item.put("lineStatus", lineStatus);
            item.put("protocolCount", protocols.size());
            item.put("protocols", protocols);
            item.put("socksNodes", socksNodes);
            if (packageSources != null) packageSources.line(uid, nodeId, landingId).addTo(item, false);
            result.add(item);
        }
        return R.ok(result);
    }

    // -------- 批量预加载与输入清洗辅助方法(消除 N+1 查询风暴) --------

    private static String sanitizeWsPath(String raw) {
        if (raw == null) {
            return null;
        }
        String cleaned = raw.replaceAll("[\\p{Cntrl}\\s#]+", "");
        return cleaned.isEmpty() ? null : cleaned;
    }

    private static String sanitizeWsHost(String raw) {
        if (raw == null) {
            return null;
        }
        String cleaned = raw.replaceAll("[\\p{Cntrl}\\s/#?]+", "");
        return cleaned.isEmpty() ? null : cleaned;
    }

    private static String accountBlockReason(User owner, long now) {
        if (owner == null) {
            return com.admin.common.task.AccountPauseStore.REASON_DISABLED;
        }
        if (com.admin.common.utils.AccountLimits.expired(owner.getExpTime(), now)) {
            return com.admin.common.task.AccountPauseStore.REASON_EXPIRED;
        }
        if (com.admin.common.utils.AccountLimits.disabled(owner.getStatus())) {
            return com.admin.common.task.AccountPauseStore.REASON_DISABLED;
        }
        return com.admin.common.task.AccountPauseStore.REASON_FLOW;
    }

    private java.util.Map<Long, Inbound> preloadInboundsForUsers(List<InboundUser> ius) {
        java.util.Map<Long, Inbound> map = new HashMap<>();
        if (ius == null || ius.isEmpty()) {
            return map;
        }
        java.util.Set<Long> ids = new java.util.LinkedHashSet<>();
        for (InboundUser iu : ius) {
            if (iu != null && iu.getInboundId() != null) {
                ids.add(iu.getInboundId());
            }
        }
        if (ids.isEmpty()) {
            return map;
        }
        if (ids.size() > 1 && this.getBaseMapper() != null) {
            List<Inbound> batch = this.getBaseMapper().selectBatchIds(ids);
            if (batch != null) {
                for (Inbound in : batch) {
                    if (in != null && in.getId() != null) {
                        map.put(in.getId(), in);
                    }
                }
            }
            return map;
        }
        for (Long id : ids) {
            Inbound in = this.getById(id);
            if (in != null) {
                map.put(id, in);
            }
        }
        return map;
    }

    private java.util.Map<Long, Forward> preloadForwardsForUsers(List<InboundUser> ius) {
        java.util.Map<Long, Forward> map = new HashMap<>();
        if (ius == null || ius.isEmpty() || forwardMapper == null) {
            return map;
        }
        java.util.Set<Long> ids = new java.util.LinkedHashSet<>();
        for (InboundUser iu : ius) {
            if (iu != null && iu.getGostForwardId() != null) {
                ids.add(iu.getGostForwardId());
            }
        }
        if (ids.isEmpty()) {
            return map;
        }
        if (ids.size() == 1) {
            Long single = ids.iterator().next();
            Forward f = forwardMapper.selectById(single);
            if (f != null) {
                map.put(single, f);
            }
            return map;
        }
        List<Forward> batch = forwardMapper.selectBatchIds(ids);
        if (batch != null && !batch.isEmpty()) {
            for (Forward f : batch) {
                if (f != null && f.getId() != null) {
                    map.put(f.getId(), f);
                }
            }
        }
        return map;
    }

    private java.util.Map<Long, Node> preloadNodesForInbounds(java.util.Collection<Inbound> inbounds) {
        java.util.Map<Long, Node> map = new HashMap<>();
        if (inbounds == null || inbounds.isEmpty() || nodeMapper == null) {
            return map;
        }
        java.util.Set<Long> ids = new java.util.LinkedHashSet<>();
        for (Inbound in : inbounds) {
            if (in != null && in.getNodeId() != null) {
                ids.add(in.getNodeId());
            }
        }
        if (ids.isEmpty()) {
            return map;
        }
        if (ids.size() == 1) {
            Long single = ids.iterator().next();
            Node n = nodeMapper.selectById(single);
            if (n != null) {
                map.put(single, n);
            }
            return map;
        }
        List<Node> batch = nodeMapper.selectBatchIds(ids);
        if (batch != null && !batch.isEmpty()) {
            for (Node n : batch) {
                if (n != null && n.getId() != null) {
                    map.put(n.getId(), n);
                }
            }
        }
        return map;
    }

    private java.util.Map<Long, com.admin.entity.Landing> preloadLandingsForInbounds(java.util.Collection<Inbound> inbounds) {
        java.util.Map<Long, com.admin.entity.Landing> map = new HashMap<>();
        if (inbounds == null || inbounds.isEmpty() || landingMapper == null) {
            return map;
        }
        java.util.Set<Long> ids = new java.util.LinkedHashSet<>();
        for (Inbound in : inbounds) {
            if (in != null && in.getLandingId() != null) {
                ids.add(in.getLandingId());
            }
        }
        if (ids.isEmpty()) {
            return map;
        }
        if (ids.size() == 1) {
            Long single = ids.iterator().next();
            com.admin.entity.Landing l = landingMapper.selectById(single);
            if (l != null) {
                map.put(single, l);
            }
            return map;
        }
        List<com.admin.entity.Landing> batch = landingMapper.selectBatchIds(ids);
        if (batch != null && !batch.isEmpty()) {
            for (com.admin.entity.Landing l : batch) {
                if (l != null && l.getId() != null) {
                    map.put(l.getId(), l);
                }
            }
        }
        return map;
    }

    private java.util.Map<Long, String> preloadLandingNamesForInbounds(java.util.Collection<Inbound> inbounds) {
        java.util.Map<Long, String> names = new HashMap<>();
        java.util.Map<Long, com.admin.entity.Landing> loaded = preloadLandingsForInbounds(inbounds);
        if (inbounds != null) {
            for (Inbound in : inbounds) {
                if (in != null && in.getLandingId() != null) {
                    Long lid = in.getLandingId();
                    com.admin.entity.Landing l = loaded.get(lid);
                    names.put(lid, (l != null && l.getName() != null) ? l.getName() : ("落地#" + lid));
                }
            }
        }
        return names;
    }

    private java.util.Map<String, InboundLine> preloadUserLines(Long userId) {
        java.util.Map<String, InboundLine> map = new HashMap<>();
        if (userId == null || inboundLineMapper == null) {
            return map;
        }
        List<InboundLine> lines = inboundLineMapper.selectList(new QueryWrapper<InboundLine>().eq("user_id", userId));
        if (lines != null) {
            for (InboundLine line : lines) {
                if (line != null && line.getNodeId() != null) {
                    long lid = line.getLandingId() == null ? 0L : line.getLandingId();
                    map.put(line.getNodeId() + "|" + lid, line);
                }
            }
        }
        return map;
    }

    private java.util.Map<Long, InboundLine> preloadNodeLines(Long nodeId, Long landingId) {
        java.util.Map<Long, InboundLine> map = new HashMap<>();
        if (nodeId == null || inboundLineMapper == null) {
            return map;
        }
        QueryWrapper<InboundLine> lw = new QueryWrapper<InboundLine>().eq("node_id", nodeId);
        if (landingId != null) {
            lw.eq("landing_id", landingId);
        } else {
            lw.isNull("landing_id");
        }
        List<InboundLine> lines = inboundLineMapper.selectList(lw);
        if (lines != null) {
            for (InboundLine line : lines) {
                if (line != null && line.getUserId() != null) {
                    map.putIfAbsent(line.getUserId(), line);
                }
            }
        }
        return map;
    }

    private java.util.Map<Long, User> preloadUsersByIds(java.util.Collection<Long> userIds) {
        java.util.Map<Long, User> map = new HashMap<>();
        if (userIds == null || userIds.isEmpty() || userMapper == null) {
            return map;
        }
        if (userIds.size() == 1) {
            Long single = userIds.iterator().next();
            User u = userMapper.selectById(single);
            if (u != null) {
                map.put(single, u);
            }
            return map;
        }
        List<User> batch = userMapper.selectBatchIds(userIds);
        if (batch != null && !batch.isEmpty()) {
            for (User u : batch) {
                if (u != null && u.getId() != null) {
                    map.put(u.getId(), u);
                }
            }
        }
        return map;
    }
}
