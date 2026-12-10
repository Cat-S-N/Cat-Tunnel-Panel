package com.admin.common.task;

import com.admin.common.utils.AutoPauseSkips;
import com.admin.common.utils.GostDeleteFallback;
import com.admin.common.utils.GostUtil;
import com.admin.entity.Forward;
import com.admin.entity.Inbound;
import com.admin.entity.InboundLine;
import com.admin.entity.InboundUser;
import com.admin.entity.Tunnel;
import com.admin.entity.User;
import com.admin.mapper.InboundLineMapper;
import com.admin.mapper.InboundMapper;
import com.admin.mapper.InboundUserMapper;
import com.admin.service.ForwardService;
import com.admin.service.TunnelService;
import com.admin.service.UserService;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 到期巡检。
 *
 * 为什么需要它:账号到期、线路到期、线路流量跑满,这三件事原来【只在节点上报流量时
 * 顺带检查】(FlowController.checkUserAccountLimits / checkLineRelatedLimits)。
 * 那是被动的、事后的 —— 到期那一刻没有任何东西去停他,必须等这个人再产生流量、
 * 节点把流量报上来才会被发现。用得少的用户可能很久都停不掉,而卖节点最怕的就是这个。
 *
 * 这个任务把它变成主动的:每分钟扫一遍,该停的当场停。
 * 原来那套被动检查保留不动,继续当兜底。
 *
 * 只处理「状态需要变化」的记录 —— 已经 status=0 的转发不会被反复下发暂停指令,
 * 否则每分钟都要给节点推一轮,机器多了就是无谓的压力。
 */
@Slf4j
@Service
public class CheckExpiryAsync {

    @Resource
    @Lazy
    private UserService userService;

    @Resource
    @Lazy
    private ForwardService forwardService;

    @Resource
    @Lazy
    private TunnelService tunnelService;

    @Resource
    private InboundMapper inboundMapper;

    @Resource
    private InboundUserMapper inboundUserMapper;

    @Resource
    private InboundLineMapper inboundLineMapper;

    @Resource
    private AccountPauseStore accountPauseStore;

    @Resource
    private AccountLineResume accountLineResume;

    @Resource
    @Lazy
    private com.admin.service.UserTunnelService userTunnelService;

    @Resource
    @Lazy
    private com.admin.service.InboundService inboundService;

    @Resource
    private com.admin.service.packagegroup.PackageGroupService packageGroups;

    private static final long BYTES_TO_GB = 1024L * 1024L * 1024L;

    /**
     * 每分钟一次。纯数据库查询 + 只对需要变化的记录下发指令,不变化的不动,
     * 所以频率高一点也不会给节点造成压力。
     */
    @Scheduled(fixedDelay = 60_000, initialDelay = 30_000)
    public void run() {
        try {
            reconcileExpiredPackageGroups();
            retryPendingPackageSyncs();
        } catch (Exception e) {
            log.warn("套餐到期与同步巡检失败", e);
        }
        try {
            pauseExpiredAccounts();
        } catch (Exception e) {
            log.error("账号到期巡检失败: {}", e.getMessage(), e);
        }
        try {
            pauseExpiredOrDepletedLines();
        } catch (Exception e) {
            log.error("线路到期/超额巡检失败: {}", e.getMessage(), e);
        }
        try {
            retryAccountResume();
        } catch (Exception e) {
            log.warn("账号放开后补恢复失败: {}", e.getMessage());
        }
        try {
            if (inboundService != null) {
                inboundService.reconcileDirtySingboxNodes();
            }
        } catch (Exception e) {
            log.warn("节点 sing-box 脏配置对账补推失败: {}", e.getMessage());
        }
    }

    public void reconcileExpiredPackageGroups() {
        if (packageGroups != null) packageGroups.reconcileExpiredPackageGroups();
    }

    public void retryPendingPackageSyncs() {
        if (packageGroups != null) packageGroups.retryPendingPackageSyncs();
    }

    /**
     * 补恢复:账号已经放开、但 account_pause 里还有记录的(改车友那一刻节点离线、恢复没成),每分钟再试一次。
     * 只动记录里的转发;账号仍被挡的跳过。成功了才打日志,失败只在 debug 里,免得每分钟刷屏。
     */
    private void retryAccountResume() {
        // 兜底:账号放开后连续 7 天都没拉起来的记录不再重试
        int dropped = accountPauseStore.dropStaleRetries(7L * 24 * 3600 * 1000);
        if (dropped > 0) {
            log.info("账号放开后补恢复:{} 条连续 7 天都没拉起来,不再重试(转发保持暂停,需要车主手动处理)", dropped);
        }
        // 和到期巡检共用一个调度线程:每轮最多试 20 条、最多 30 秒,剩下的下一轮;打乱顺序免得总卡在同几个人身上
        AccountLineResume.Budget budget = new AccountLineResume.Budget(20, 30_000L);
        List<Long> uids = new ArrayList<>(accountPauseStore.userIds());
        java.util.Collections.shuffle(uids);
        for (Long uid : uids) {
            if (budget.exhausted()) {
                break;
            }
            int n = accountLineResume.resumeIfAccountOk(uid, false, budget);
            if (n > 0) {
                log.info("账号放开后补恢复:用户 {} 恢复 {} 条转发", uid, n);
            }
        }
    }

    /** 账号总闸:到期、被停用或账号总流量跑满 → 这个人名下所有转发一起停 */
    private void pauseExpiredAccounts() {
        long now = System.currentTimeMillis();
        List<User> users = userService.list();
        for (User u : users) {
            if (u == null || u.getId() == null || com.admin.common.utils.AccountLimits.isAdmin(u)) {
                continue;
            }
            boolean expired = com.admin.common.utils.AccountLimits.expired(u.getExpTime(), now);
            boolean disabled = com.admin.common.utils.AccountLimits.disabled(u.getStatus());
            boolean flowExceeded = com.admin.common.utils.AccountLimits.accountFlowExceeded(u);
            if (!expired && !disabled && !flowExceeded) {
                continue;
            }
            // 只挑还在跑的:已经停掉的不再重复下发
            List<Forward> live = AutoPauseSkips.withoutTreatedAsPaused(forwardService.list(new QueryWrapper<Forward>()
                    .eq("user_id", u.getId())
                    .ne("status", 0)));
            if (live.isEmpty()) {
                continue;
            }
            String reason = expired ? AccountPauseStore.REASON_EXPIRED
                    : (disabled ? AccountPauseStore.REASON_DISABLED : AccountPauseStore.REASON_FLOW);
            List<Forward> pausedNow = pauseAccountForwards(live);
            for (Forward f : pausedNow) {
                accountPauseStore.record(f, reason);
            }
            if (!pausedNow.isEmpty()) {
                log.info("账号[{}] {} → 已停 {} 条转发", u.getUser(),
                        expired ? "已到期" : (disabled ? "被停用" : "总流量跑满"), pausedNow.size());
            }
        }
    }

    /**
     * 线路级:线路自己的到期时间到了,或者该线路用量超过它自己的配额 → 停这条线路的转发。
     * 不动这个人的其它线路 —— 协议/中转是按线路卖的,一条线路一个套餐。
     */
    private void pauseExpiredOrDepletedLines() {
        long now = System.currentTimeMillis();
        List<InboundLine> lines = inboundLineMapper.selectList(new QueryWrapper<InboundLine>());
        if (lines == null || lines.isEmpty()) {
            return;
        }
        List<InboundLine> activeLines = new ArrayList<>();
        java.util.Set<Long> userIds = new java.util.LinkedHashSet<>();
        for (InboundLine line : lines) {
            if (line == null || line.getUserId() == null || line.getNodeId() == null) {
                continue;
            }
            // 已经被标记停用的线路不用再处理:要么早停过了,要么是车主手动停的
            if (line.getStatus() != null && line.getStatus() == 0) {
                continue;
            }
            activeLines.add(line);
            userIds.add(line.getUserId());
        }
        if (activeLines.isEmpty()) {
            return;
        }

        // 批量预加载所有活跃线路涉及的 InboundUser / Inbound / Forward，消除每分钟 N+1 查询风暴
        List<InboundUser> allIus = inboundUserMapper.selectList(new QueryWrapper<InboundUser>().in("user_id", userIds));
        if (allIus == null || allIus.isEmpty()) {
            return;
        }
        java.util.Set<Long> inboundIds = new java.util.LinkedHashSet<>();
        java.util.Set<Long> forwardIds = new java.util.LinkedHashSet<>();
        for (InboundUser iu : allIus) {
            if (iu == null || iu.getGostForwardId() == null || iu.getInboundId() == null) {
                continue;
            }
            inboundIds.add(iu.getInboundId());
            forwardIds.add(iu.getGostForwardId());
        }
        if (inboundIds.isEmpty() || forwardIds.isEmpty()) {
            return;
        }
        Map<Long, Inbound> inboundMap = new HashMap<>();
        List<Inbound> loadedInbounds = inboundIds.size() == 1
                ? java.util.Collections.singletonList(inboundMapper.selectById(inboundIds.iterator().next()))
                : inboundMapper.selectBatchIds(inboundIds);
        if (loadedInbounds != null) {
            for (Inbound in : loadedInbounds) {
                if (in != null && in.getId() != null) {
                    inboundMap.put(in.getId(), in);
                }
            }
        }
        Map<Long, Forward> forwardMap = new HashMap<>();
        List<Forward> loadedForwards = forwardService.list(new QueryWrapper<Forward>().in("id", forwardIds));
        if (loadedForwards != null) {
            for (Forward f : loadedForwards) {
                if (f != null && f.getId() != null) {
                    forwardMap.put(f.getId(), f);
                }
            }
        }
        // 按 (userId|nodeId|landingId) 归桶转发列表
        Map<String, List<Forward>> forwardsByLineKey = new HashMap<>();
        for (InboundUser iu : allIus) {
            if (iu == null || iu.getUserId() == null || iu.getGostForwardId() == null) {
                continue;
            }
            Inbound in = inboundMap.get(iu.getInboundId());
            Forward f = forwardMap.get(iu.getGostForwardId());
            if (in == null || f == null || in.getNodeId() == null) {
                continue;
            }
            String key = lineBucketKey(iu.getUserId(), in.getNodeId(), in.getLandingId());
            forwardsByLineKey.computeIfAbsent(key, k -> new ArrayList<>()).add(f);
        }

        for (InboundLine line : activeLines) {
            List<Forward> forwards = forwardsByLineKey.get(
                    lineBucketKey(line.getUserId(), line.getNodeId(), line.getLandingId()));
            if (forwards == null || forwards.isEmpty()) {
                continue;
            }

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
            if (!expired && !depleted) {
                continue;
            }

            List<Forward> live = new ArrayList<>();
            for (Forward f : forwards) {
                if ((f.getStatus() == null || f.getStatus() != 0) && !AutoPauseSkips.treatedAsPaused(f)) {
                    live.add(f);
                }
            }
            if (!live.isEmpty()) {
                pauseForwards(live);
            }
            // 线路标记成停用:订阅里不再出现,面板上也能看出来是哪条被停了。
            // 注意「跑满」和「到期」都置 0,但 ResetFlowAsync 每月只恢复跑满的那一批,
            // 到期的不会跟着复活 —— 那个边界在 ResetFlowAsync 里,别改坏。
            line.setStatus(0);
            inboundLineMapper.updateById(line);
            log.info("线路[user={} node={} landing={}] {} → 已停 {} 条转发",
                    line.getUserId(), line.getNodeId(), line.getLandingId(),
                    expired ? "已到期" : "流量跑满", live.size());
        }
    }

    private static String lineBucketKey(Long userId, Long nodeId, Long landingId) {
        return userId + "|" + nodeId + "|" + (landingId == null ? 0L : landingId);
    }

    /**
     * 账号级暂停:既可能包含协议转发(_0),也可能包含手工隧道权限转发(_{userTunnelId})。
     * 先按 (userId, tunnelId) 查候选服务名,利用 GostDeleteFallback.firstFound 精确命中真实服务名。
     */
    private List<Forward> pauseAccountForwards(List<Forward> forwards) {
        List<Forward> stopped = new ArrayList<>();
        Map<String, Integer> utCache = new HashMap<>();
        for (Forward f : forwards) {
            boolean wasRunning = f.getStatus() != null && f.getStatus() == 1;
            boolean found = true;
            try {
                Tunnel tunnel = tunnelService.getById(f.getTunnelId());
                if (tunnel != null) {
                    Integer utId = resolveUserTunnelId(f.getUserId(), f.getTunnelId(), utCache);
                    List<String> candidates = GostDeleteFallback.candidateNames(f.getId(), f.getUserId(), utId);
                    String[] hit = new String[1];
                    com.admin.common.dto.GostDto inRes = GostDeleteFallback.firstFound(
                            candidates, n -> GostUtil.PauseService(tunnel.getInNodeId(), n), hit);
                    if (tunnel.getType() != null && tunnel.getType() == 2) {
                        GostDeleteFallback.firstFound(
                                candidates, n -> GostUtil.PauseRemoteService(tunnel.getOutNodeId(), n));
                    }
                    found = !GostDeleteFallback.isNotFound(inRes, hit[0]);
                }
            } catch (Exception e) {
                log.warn("账号巡检暂停转发[{}]异常,留待下轮重试: {}", f.getId(), e.getMessage());
                continue;
            }
            if (!found) {
                AutoPauseSkips.remember(f);
                continue;
            }
            f.setStatus(0);
            forwardService.updateById(f);
            if (wasRunning) {
                stopped.add(f);
            }
        }
        return stopped;
    }

    private Integer resolveUserTunnelId(Integer userId, Integer tunnelId, Map<String, Integer> cache) {
        if (userId == null || tunnelId == null || userTunnelService == null) {
            return null;
        }
        String key = userId + "|" + tunnelId;
        if (cache.containsKey(key)) {
            return cache.get(key);
        }
        Integer utId = null;
        try {
            com.admin.entity.UserTunnel ut = userTunnelService.getOne(
                    new QueryWrapper<com.admin.entity.UserTunnel>()
                            .eq("user_id", userId)
                            .eq("tunnel_id", tunnelId)
                            .last("limit 1"));
            if (ut != null) {
                utId = ut.getId();
            }
        } catch (Exception ignored) {
        }
        cache.put(key, utId);
        return utId;
    }

    /**
     * 线路级暂停:这里的转发都来自协议/中转,没有 user_tunnel,服务名恒为 _0。
     */
    private List<Forward> pauseForwards(List<Forward> forwards) {
        List<Forward> stopped = new ArrayList<>();
        for (Forward f : forwards) {
            boolean wasRunning = f.getStatus() != null && f.getStatus() == 1;
            boolean found = true;
            try {
                Tunnel tunnel = tunnelService.getById(f.getTunnelId());
                if (tunnel != null) {
                    String svc = f.getId() + "_" + f.getUserId() + "_0";
                    found = GostDeleteFallback.pauseByOriginalName(svc,
                            n -> GostUtil.PauseService(tunnel.getInNodeId(), n),
                            tunnel.getType() != null && tunnel.getType() == 2 ? n -> GostUtil.PauseRemoteService(tunnel.getOutNodeId(), n) : null);
                }
            } catch (Exception e) {
                // 单条失败不能中断整批,且不提前把 DB 写成 0,保证下一轮巡检会再试
                log.warn("暂停转发[{}]失败: {}", f.getId(), e.getMessage());
                continue;
            }
            if (!found) {
                AutoPauseSkips.remember(f);
                continue;
            }
            f.setStatus(0);
            forwardService.updateById(f);
            if (wasRunning) {
                stopped.add(f);
            }
        }
        return stopped;
    }
}
