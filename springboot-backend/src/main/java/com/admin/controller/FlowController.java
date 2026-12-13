package com.admin.controller;

import com.admin.common.aop.LogAnnotation;
import com.admin.common.aop.LogRedact;
import com.admin.common.dto.FlowDto;
import com.admin.common.dto.GostConfigDto;
import com.admin.common.lang.R;
import com.admin.common.task.AccountPauseStore;
import com.admin.common.task.CheckGostConfigAsync;
import com.admin.common.utils.AESCrypto;
import com.admin.common.utils.AccountLimits;
import com.admin.common.utils.AutoPauseSkips;
import com.admin.common.utils.GostDeleteFallback;
import com.admin.common.utils.GostUtil;
import com.admin.common.utils.OnlineTracker;
import com.admin.entity.*;
import com.admin.service.RelayTrafficStore;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import org.springframework.web.bind.annotation.*;
import lombok.extern.slf4j.Slf4j;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * 流量上报控制器
 * 处理节点上报的流量数据，更新用户和隧道的流量统计
 * <p>
 * 主要功能：
 * 1. 接收并处理节点上报的流量数据
 * 2. 更新转发、用户和隧道的流量统计
 * 3. 检查用户总流量限制，超限时暂停所有服务
 * 4. 检查隧道流量限制，超限时暂停对应服务
 * 5. 检查用户到期时间，到期时暂停所有服务
 * 6. 检查隧道权限到期时间，到期时暂停对应服务
 * 7. 检查用户状态，状态不为1时暂停所有服务
 * 8. 检查转发状态，状态不为1时暂停对应转发
 * 9. 检查用户隧道权限状态，状态不为1时暂停对应转发
 * <p>
 * 计数使用数据库原子增量。新版样本的序号和增量在同一事务提交。
 */
@RestController
@RequestMapping("/flow")
@CrossOrigin
@Slf4j
public class FlowController extends BaseController {

    // 常量定义
    private static final String SUCCESS_RESPONSE = "ok";
    private static final String DEFAULT_USER_TUNNEL_ID = "0";
    private static final long BYTES_TO_GB = 1024L * 1024L * 1024L;

    private static final Pattern STREAM_ID = Pattern.compile("[0-9a-v]{20}");
    private static final Pattern REPORTED_SERVICE = Pattern.compile("[0-9]+_[0-9]+_[0-9]+(?:_(?:tcp|udp|tls))?");

    @Resource
    RelayTrafficStore relayTraffic;

    // 缓存加密器实例，避免重复创建
    private static final ConcurrentHashMap<String, AESCrypto> CRYPTO_CACHE = new ConcurrentHashMap<>();

    @Resource
    CheckGostConfigAsync checkGostConfigAsync;

    // 协议/中转的线路级配额检查用
    @Resource
    com.admin.mapper.InboundMapper inboundMapper;
    @Resource
    com.admin.mapper.InboundUserMapper inboundUserMapper;
    @Resource
    com.admin.mapper.InboundLineMapper inboundLineMapper;

    /** 账号总闸停掉的转发记账 */
    @Resource
    AccountPauseStore accountPauseStore;

    /**
     * 加密消息包装器
     */
    public static class EncryptedMessage {
        private boolean encrypted;
        private String data;
        private Long timestamp;

        // getters and setters
        public boolean isEncrypted() {
            return encrypted;
        }

        public void setEncrypted(boolean encrypted) {
            this.encrypted = encrypted;
        }

        public String getData() {
            return data;
        }

        public void setData(String data) {
            this.data = data;
        }

        public Long getTimestamp() {
            return timestamp;
        }

        public void setTimestamp(Long timestamp) {
            this.timestamp = timestamp;
        }
    }

    @PostMapping("/config")
    @LogAnnotation(quiet = true)
    public String config(@RequestBody String rawData, String secret) {
        Node node = nodeService.getOne(new QueryWrapper<Node>().eq("secret", secret));
        if (node == null) return SUCCESS_RESPONSE;

        try {
            // 尝试解密数据
            String decryptedData = decryptIfNeeded(rawData, secret);

            // 解析为GostConfigDto
            GostConfigDto gostConfigDto = JSON.parseObject(decryptedData, GostConfigDto.class);
            checkGostConfigAsync.cleanNodeConfigs(node.getId().toString(), gostConfigDto);

            log.debug("🔓 节点 {} 配置数据接收成功{}", node.getId(), isEncryptedMessage(rawData) ? "（已解密）" : "");

        } catch (Exception e) {
            log.error("处理节点 {} 配置数据失败: {}", node.getId(), e.getMessage());
        }

        return SUCCESS_RESPONSE;
    }

    @RequestMapping("/test")
    @LogAnnotation(quiet = true)
    public String test() {
        return "test";
    }

    /**
     * 处理流量数据上报
     *
     * @param rawData 原始数据（可能是加密的）
     * @param secret  节点密钥
     * @return 处理结果
     */
    @RequestMapping("/upload")
    @LogAnnotation(quiet = true)
    public String uploadFlowData(@RequestBody String rawData, String secret) {
        // 1. 验证节点权限
        // 不认识的密钥不能回 "ok":gost 只有收到 "ok" 才把流量计数清零(go-gost/x/service/service.go observeStats),
        // 回 ok 等于让它把这段流量悄悄扔掉。回别的,它会留着计数,等这条转发下一次有流量时连同新流量一起再报
        // (不会自己定时重报;这期间 gost 重启就丢)—— 比如换面板机切换时密钥还没对上,对上之后流量照样补进来
        // (2026-11-10,换面板机 1B 核源码 + Docker 实测)
        Node node = nodeService.getOne(new QueryWrapper<Node>().select("id").eq("secret", secret));
        if (node == null) {
            return "unknown node";
        }

        // 2. 尝试解密数据
        String decryptedData = decryptIfNeeded(rawData, secret);

        FlowDto sample = JSONObject.parseObject(decryptedData, FlowDto.class);
        if (sample == null || sample.getN() == null || sample.getN().trim().isEmpty()) {
            return SUCCESS_RESPONSE;
        }
        if (Objects.equals(sample.getN(), "web_api")) {
            return SUCCESS_RESPONSE;
        }

        log.debug("节点上报流量数据{}", sample);
        boolean sequenced = sample.getStream() != null || sample.getSeq() != null || sample.getStartedAt() != null;
        if (sequenced && (sample.getStream() == null || !STREAM_ID.matcher(sample.getStream()).matches()
                || sample.getSeq() == null || sample.getSeq() <= 0
                || sample.getStartedAt() == null || sample.getStartedAt() <= 0)) {
            return "invalid sample";
        }
        if (sequenced && (sample.getN().length() > 96 || !REPORTED_SERVICE.matcher(sample.getN()).matches())) {
            return SUCCESS_RESPONSE;
        }
        return processFlowData(sample, node, sequenced);
    }

    /**
     * 检测消息是否为加密格式
     */
    private boolean isEncryptedMessage(String data) {
        try {
            JSONObject json = JSON.parseObject(data);
            return json.getBooleanValue("encrypted");
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 根据需要解密数据
     */
    private String decryptIfNeeded(String rawData, String secret) {
        if (rawData == null || rawData.trim().isEmpty()) {
            throw new IllegalArgumentException("数据不能为空");
        }

        try {
            // 尝试解析为加密消息格式
            EncryptedMessage encryptedMessage = JSON.parseObject(rawData, EncryptedMessage.class);

            if (encryptedMessage.isEncrypted() && encryptedMessage.getData() != null) {
                // 获取或创建加密器
                AESCrypto crypto = getOrCreateCrypto(secret);
                if (crypto == null) {
                    log.info("⚠️ 收到加密消息但无法创建解密器，使用原始数据");
                    return rawData;
                }

                // 解密数据
                String decryptedData = crypto.decryptString(encryptedMessage.getData());
                return decryptedData;
            }
        } catch (Exception e) {
            // 解析失败，可能是非加密格式，直接返回原始数据
            // fastjson 的解析异常消息带原文,打码再打
            log.info("数据未加密或解密失败，使用原始数据: {}", LogRedact.redact(e.getMessage()));
        }

        return rawData;
    }

    /**
     * 获取或创建加密器实例
     */
    private AESCrypto getOrCreateCrypto(String secret) {
        return CRYPTO_CACHE.computeIfAbsent(secret, AESCrypto::create);
    }

    /**
     * 处理流量数据的核心逻辑
     */
    private String processFlowData(FlowDto sample, Node node, boolean sequenced) {
        String[] serviceIds = parseServiceName(sample.getN());
        if (serviceIds.length < 3) {
            return SUCCESS_RESPONSE;
        }
        String forwardId = serviceIds[0];
        String userId = serviceIds[1];
        String userTunnelId = serviceIds[2];
        Forward forward = forwardService.getById(forwardId);
        Tunnel tunnel = forward == null ? null : tunnelService.getById(forward.getTunnelId());

        if (sequenced && (forward == null || tunnel == null || !Objects.equals(node.getId(), tunnel.getInNodeId())
                || !userId.equals(String.valueOf(forward.getUserId())) || sample.getN().endsWith("_tls"))) {
            // 已删除的转发或非入口的报告不计量；入口 TCP/UDP 各自独立采样。
            return SUCCESS_RESPONSE;
        }

        long rawU = sample.getU() == null ? 0L : sample.getU();
        long rawD = sample.getD() == null ? 0L : sample.getD();
        Runnable book = () -> {
            BigDecimal override = null;
            if (sequenced && DEFAULT_USER_TUNNEL_ID.equals(userTunnelId) && Objects.equals(tunnel.getType(), 1)) {
                override = relayTraffic.overrideAt(forward.getId(), forward.getUserId(), node.getId(), sample.getStartedAt());
            }
            FlowDto flow = filterFlowData(sample, tunnel, override);
            updateForwardFlow(forwardId, flow);
            updateUserFlow(userId, flow);
            updateUserTunnelFlow(userTunnelId, flow);
        };
        boolean booked = true;
        if (sequenced) {
            booked = relayTraffic.bookSample(node.getId(), sample.getN(), sample.getStream(), sample.getSeq(), book);
        } else {
            book.run();
        }

        if (booked) {
            try {
                OnlineTracker.record(sample.getN(), rawU, rawD, System.currentTimeMillis());
            } catch (Exception e) {
                log.debug("记录在用状态失败: {}", e.getMessage());
            }
        }

        // 7. 检查和服务暂停操作
        String name = buildServiceName(forwardId, userId, userTunnelId);
        if (!Objects.equals(userTunnelId, DEFAULT_USER_TUNNEL_ID)) { // 走隧道权限的转发(老转发业务)
            checkUserRelatedLimits(userId, name);
            checkUserTunnelRelatedLimits(userTunnelId, name, userId);
        } else if (forward != null && forward.getUserId() != null && forward.getUserId() != 0) {
            // 协议/中转的转发:userTunnelId 恒为 0(没有 user_tunnel),以前整个被跳过 → 配额从未生效。
            // 改为走【线路】检查:一条线路 = 一个套餐,流量/到期各算各的,超了只停这条。
            // 账号级总闸(账号停用 / 账号到期 / 账号总流量跑满)仍然全停 —— 账号总流量以前这里不查,
            // 车主设了 50G 用到 70G 照样能用;2026-11-17 起也算(flow 0 = 不限,见 AccountLimits)。
            checkLineRelatedLimits(forward, userId);
            checkUserAccountLimits(userId, name);
        }

        return SUCCESS_RESPONSE;
    }

    /**
     * 协议/中转的账号级检查:账号被停用、账号整体到期、账号总流量跑满 → 这个人名下全停(账号级总闸)。
     * 账号总流量:flow 为 0 / 空 = 不限(和老的隧道权限路径 checkUserRelatedLimits 把 0 当「停」不同,那条不动);
     * 管理员自己不按账号总流量停。线路自己的配额仍由 checkLineRelatedLimits 管。
     * 这一次真从运行停下来的转发记进 account_pause;账号放开后(改车友 / 清零 / 每月重置 / 每分钟补恢复)
     * 由 AccountLineResume 只恢复这些。
     */
    private void checkUserAccountLimits(String userId, String name) {
        User u = userService.getById(userId);
        if (u == null) {
            return;
        }
        if (u.getExpTime() != null && u.getExpTime() > 0 && u.getExpTime() <= System.currentTimeMillis()) {
            pauseAllUserServices(userId, name, AccountPauseStore.REASON_EXPIRED);
            return;
        }
        if (u.getStatus() != null && u.getStatus() != 1) {
            pauseAllUserServices(userId, name, AccountPauseStore.REASON_DISABLED);
            return;
        }
        if (AccountLimits.accountFlowExceeded(u)) {
            log.info("账号[{}]总流量已跑满({} GB),停该账号所有转发", u.getUser(), u.getFlow());
            pauseAllUserServices(userId, name, AccountPauseStore.REASON_FLOW);
        }
    }

    /**
     * 协议/中转的线路级检查:该转发属于哪条线路(车友×机器×落地组)→ 汇总该线路已用流量,
     * 超过线路配额、或线路到期 → 暂停这条线路的所有转发(不影响车友其它线路)。
     */
    private void checkLineRelatedLimits(Forward forward, String userId) {
        try {
            InboundUser iu = inboundUserMapper.selectOne(new QueryWrapper<InboundUser>()
                    .eq("gost_forward_id", forward.getId()).last("limit 1"));
            if (iu == null) {
                return; // 不是协议/中转的转发
            }
            Inbound in = inboundMapper.selectById(iu.getInboundId());
            if (in == null) {
                return;
            }
            QueryWrapper<InboundLine> lw = new QueryWrapper<InboundLine>()
                    .eq("user_id", iu.getUserId()).eq("node_id", in.getNodeId());
            if (in.getLandingId() != null) {
                lw.eq("landing_id", in.getLandingId());
            } else {
                lw.isNull("landing_id");
            }
            InboundLine line = inboundLineMapper.selectOne(lw.last("limit 1"));
            if (line == null) {
                return; // 老数据没有线路记录 → 只受账号总量约束
            }

            boolean overFlow = false;
            if (line.getFlow() != null && line.getFlow() > 0) {
                long used = sumLineFlow(iu.getUserId(), in.getNodeId(), in.getLandingId());
                overFlow = used >= line.getFlow() * BYTES_TO_GB;
            }
            boolean expired = line.getExpTime() != null && line.getExpTime() > 0 && line.getExpTime() <= System.currentTimeMillis();
            if (!overFlow && !expired) {
                return;
            }
            pauseLineForwards(iu.getUserId(), in.getNodeId(), in.getLandingId());
            inboundLineMapper.update(null, new UpdateWrapper<InboundLine>().eq("id", line.getId())
                    .set("status", 0).set("updated_time", System.currentTimeMillis()));
            log.info("线路已停:user={} node={} landing={} 超额={} 到期={}",
                    iu.getUserId(), in.getNodeId(), in.getLandingId(), overFlow, expired);
        } catch (Exception e) {
            log.warn("线路流量检查失败", e);
        }
    }

    /** 汇总某条线路已用流量(该线路各协议对应转发的上下行之和) */
    private long sumLineFlow(Long userId, Long nodeId, Long landingId) {
        long total = 0L;
        for (Forward f : lineForwards(userId, nodeId, landingId)) {
            total += (f.getInFlow() == null ? 0L : f.getInFlow())
                    + (f.getOutFlow() == null ? 0L : f.getOutFlow());
        }
        return total;
    }

    /** 暂停某条线路的所有转发 */
    private void pauseLineForwards(Long userId, Long nodeId, Long landingId) {
        for (Forward f : lineForwards(userId, nodeId, landingId)) {
            Tunnel tunnel = tunnelService.getById(f.getTunnelId());
            if (tunnel != null) {
                // 自动批量停:和老版本一样按 _0 发、只停入口;节点回 not found 就跳过,库里不改(见 pauseByOriginalName)
                boolean found = GostDeleteFallback.pauseByOriginalName(
                        buildServiceName(String.valueOf(f.getId()), String.valueOf(f.getUserId()), DEFAULT_USER_TUNNEL_ID),
                        n -> GostUtil.PauseService(tunnel.getInNodeId(), n), null);
                if (!found) {
                    AutoPauseSkips.remember(f);
                    continue;
                }
            }
            markForwardPaused(f);
        }
    }

    /** 找出某条线路(车友×机器×落地组)下的所有转发 */
    private List<Forward> lineForwards(Long userId, Long nodeId, Long landingId) {
        List<Forward> result = new java.util.ArrayList<>();
        QueryWrapper<Inbound> iw = new QueryWrapper<Inbound>().eq("node_id", nodeId);
        if (landingId != null) {
            iw.eq("landing_id", landingId);
        } else {
            iw.isNull("landing_id");
        }
        List<Inbound> inbounds = inboundMapper.selectList(iw);
        if (inbounds.isEmpty()) {
            return result;
        }
        List<Long> inboundIds = new java.util.ArrayList<>();
        for (Inbound in : inbounds) {
            inboundIds.add(in.getId());
        }
        List<InboundUser> ius = inboundUserMapper.selectList(new QueryWrapper<InboundUser>()
                .eq("user_id", userId).in("inbound_id", inboundIds));
        for (InboundUser iu : ius) {
            if (iu.getGostForwardId() == null) {
                continue;
            }
            Forward f = forwardService.getById(iu.getGostForwardId());
            if (f != null) {
                result.add(f);
            }
        }
        return result;
    }

    private void checkUserRelatedLimits(String userId, String name) {

        // 重新查询用户以获取最新的流量数据
        User updatedUser = userService.getById(userId);
        if (updatedUser == null) return;

        // 检查用户总流量限制
        long userFlowGb = updatedUser.getFlow() == null ? 0L : updatedUser.getFlow();
        long userFlowLimit = userFlowGb > Long.MAX_VALUE / BYTES_TO_GB ? Long.MAX_VALUE : userFlowGb * BYTES_TO_GB;
        long userCurrentFlow = (updatedUser.getInFlow() == null ? 0L : updatedUser.getInFlow())
                + (updatedUser.getOutFlow() == null ? 0L : updatedUser.getOutFlow());
        // 停的判据一字未改。只是在「和 AccountLimits 同义」的情况下记账,账号放开后能拉回来:
        // 账号总流量只在 flow > 0 时记(这条路把 0 当「停」,AccountLimits 当「不限」,记了会停了拉、拉了停)
        if (userFlowLimit < userCurrentFlow) {
            if (AccountLimits.accountFlowExceeded(updatedUser)) {
                pauseAllUserServices(userId, name, AccountPauseStore.REASON_FLOW);
            } else {
                pauseAllUserServices(userId, name);
            }
            return;
        }

        // 检查用户到期时间
        if (updatedUser.getExpTime() != null && updatedUser.getExpTime() > 0 && updatedUser.getExpTime() <= new Date().getTime()) {
            pauseAllUserServices(userId, name, AccountPauseStore.REASON_EXPIRED);
            return;
        }

        // 检查用户状态
        if (updatedUser.getStatus() != null && updatedUser.getStatus() != 1) {
            pauseAllUserServices(userId, name, AccountPauseStore.REASON_DISABLED);
        }
    }

    public void pauseAllUserServices(String userId, String name) {
        List<Forward> forwardList = forwardService.list(new QueryWrapper<Forward>().eq("user_id", userId));
        pauseService(forwardList, name);
    }

    /** 账号原因停:停法和上面一模一样,另把这次真从运行停下来的记进 account_pause(账号放开后只恢复这些) */
    private void pauseAllUserServices(String userId, String name, String reason) {
        List<Forward> forwardList = forwardService.list(new QueryWrapper<Forward>().eq("user_id", userId));
        for (Forward f : pauseService(forwardList, name)) {
            accountPauseStore.record(f, reason);
        }
    }

    public void checkUserTunnelRelatedLimits(String userTunnelId, String name, String userId) {

        UserTunnel userTunnel = userTunnelService.getById(userTunnelId);
        if (userTunnel == null) return;
        long flow = (userTunnel.getInFlow() == null ? 0L : userTunnel.getInFlow())
                + (userTunnel.getOutFlow() == null ? 0L : userTunnel.getOutFlow());
        long tunnelFlowGb = userTunnel.getFlow() == null ? 0L : userTunnel.getFlow();
        long tunnelFlowLimit = tunnelFlowGb > Long.MAX_VALUE / BYTES_TO_GB ? Long.MAX_VALUE : tunnelFlowGb * BYTES_TO_GB;
        if (flow >= tunnelFlowLimit) {
            pauseSpecificForward(userTunnel.getTunnelId(), name, userId);
            return;
        }

        if (userTunnel.getExpTime() != null && userTunnel.getExpTime() > 0 && userTunnel.getExpTime() <= System.currentTimeMillis()) {
            pauseSpecificForward(userTunnel.getTunnelId(), name, userId);
            return;
        }

        if (userTunnel.getStatus() != null && userTunnel.getStatus() != 1) {
            pauseSpecificForward(userTunnel.getTunnelId(), name, userId);
        }


    }

    private void pauseSpecificForward(Integer tunnelId, String name, String userId) {
        List<Forward> forwardList = forwardService.list(new QueryWrapper<Forward>().eq("tunnel_id", tunnelId).eq("user_id", userId));
        pauseService(forwardList, name);
    }

    /**
     * 批量暂停转发。
     *
     * name 参数保留只为不动上层调用签名,【已不再用于停服务】——
     * 服务名是 forwardId_userId_userTunnelId,每条转发各不相同,而这里是对一批
     * 转发循环。以前整批都用调用方传进来的那一个 name,结果只有那一条真在 gost 上
     * 停掉,其余的仅仅把数据库 status 改成 0、实际还在跑。
     * 表现就是「账号到期了,里面的线路照样能用」,而单独停某条线路反倒有效
     * (那条路径 pauseLineForwards 一直是按每条转发算名字的)。
     */
    public List<Forward> pauseService(List<Forward> forwardList, String name) {
        // 这一次真从运行(status=1)停下来的,给账号总闸记账用;本来就停着的不算
        List<Forward> stopped = new java.util.ArrayList<>();
        for (Forward forward : forwardList) {
            boolean wasRunning = forward.getStatus() != null && forward.getStatus() == 1;
            Tunnel tunnel = tunnelService.getById(forward.getTunnelId());
            if (tunnel != null){
                // 自动批量停(账号/隧道权限超额、到期、停用):只按老版本的原名发,入口 + 隧道转发的远端,不走 _0 兜底。
                // 节点回原名 not found → 节点上没动,库里也不改(老版本这里会写成 0,节点却还在跑)
                String svc = serviceNameOf(forward);
                boolean found = GostDeleteFallback.pauseByOriginalName(svc,
                        n -> GostUtil.PauseService(tunnel.getInNodeId(), n),
                        tunnel.getType() == 2 ? n -> GostUtil.PauseRemoteService(tunnel.getOutNodeId(), n) : null);
                if (!found) {
                    AutoPauseSkips.remember(forward);
                    continue;
                }
            }
            markForwardPaused(forward);
            if (wasRunning) {
                stopped.add(forward);
            }
        }
        return stopped;
    }

    /**
     * 这条转发在 gost 上的服务名。
     * 协议/中转的转发没有 user_tunnel,userTunnelId 恒为 0;老隧道业务要按
     * (userId, tunnelId) 反查 UserTunnel 拿 id —— Forward 表本身不存这个字段。
     */
    private String serviceNameOf(Forward forward) {
        int userTunnelId = 0;
        try {
            UserTunnel ut = userTunnelService.getOne(new QueryWrapper<UserTunnel>()
                    .eq("user_id", forward.getUserId())
                    .eq("tunnel_id", forward.getTunnelId())
                    .last("limit 1"));
            if (ut != null && ut.getId() != null) {
                userTunnelId = ut.getId();
            }
        } catch (Exception e) {
            // 查不到就按 0 处理:协议/中转的转发本来就没有 user_tunnel,
            // 这里失败也不能让整批暂停中断。
            log.warn("查 user_tunnel 失败,转发[{}]按 userTunnelId=0 处理: {}", forward.getId(), e.getMessage());
        }
        return forward.getId() + "_" + forward.getUserId() + "_" + userTunnelId;
    }

    private FlowDto filterFlowData(FlowDto sample, Tunnel tunnel, BigDecimal override) {
        long safeD = sample.getD() == null || sample.getD() < 0 ? 0L : sample.getD();
        long safeU = sample.getU() == null || sample.getU() < 0 ? 0L : sample.getU();
        if (tunnel != null) {
            BigDecimal ratio = override != null ? override : tunnel.getTrafficRatio();
            if (ratio == null) {
                ratio = BigDecimal.ONE;
            }
            int flowType = tunnel.getFlow() <= 0 ? 2 : tunnel.getFlow();
            safeD = scaleBytes(safeD, ratio, flowType);
            safeU = scaleBytes(safeU, ratio, flowType);
        }
        FlowDto flow = new FlowDto();
        flow.setD(safeD);
        flow.setU(safeU);
        return flow;
    }

    private long scaleBytes(long bytes, BigDecimal ratio, int flowType) {
        // 保留先按倍率截断、再乘计费方向系数的顺序。超出 BIGINT 时让事务回滚。
        BigDecimal scaled = BigDecimal.valueOf(bytes).multiply(ratio).setScale(0, RoundingMode.DOWN)
                .max(BigDecimal.ZERO);
        return scaled.multiply(BigDecimal.valueOf(flowType)).longValueExact();
    }

    private void markForwardPaused(Forward forward) {
        forwardService.update(null, new UpdateWrapper<Forward>().eq("id", forward.getId()).set("status", 0));
        forward.setStatus(0);
    }

    private void updateForwardFlow(String forwardId, FlowDto flowStats) {
        UpdateWrapper<Forward> update = new UpdateWrapper<Forward>().eq("id", forwardId);
        update.setSql("in_flow = in_flow + " + flowStats.getD());
        update.setSql("out_flow = out_flow + " + flowStats.getU());
        forwardService.update(null, update);
    }

    private void updateUserFlow(String userId, FlowDto flowStats) {
        UpdateWrapper<User> update = new UpdateWrapper<User>().eq("id", userId);
        update.setSql("in_flow = in_flow + " + flowStats.getD());
        update.setSql("out_flow = out_flow + " + flowStats.getU());
        userService.update(null, update);
    }

    private void updateUserTunnelFlow(String userTunnelId, FlowDto flowStats) {
        if (Objects.equals(userTunnelId, DEFAULT_USER_TUNNEL_ID)) {
            return;
        }
        UpdateWrapper<UserTunnel> update = new UpdateWrapper<UserTunnel>().eq("id", userTunnelId);
        update.setSql("in_flow = in_flow + " + flowStats.getD());
        update.setSql("out_flow = out_flow + " + flowStats.getU());
        userTunnelService.update(null, update);
    }

    private String[] parseServiceName(String serviceName) {
        return serviceName.split("_");
    }

    private String buildServiceName(String forwardId, String userId, String userTunnelId) {
        return forwardId + "_" + userId + "_" + userTunnelId;
    }
}
