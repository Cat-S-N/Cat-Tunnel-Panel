package com.admin.service.packagegroup;

import com.admin.common.task.CheckGostConfigAsync;
import com.admin.common.utils.WebSocketServer;
import com.admin.entity.Inbound;
import com.admin.entity.Node;
import com.admin.entity.PackageGroup;
import com.admin.entity.PackageGroupItem;
import com.admin.entity.PackageGroupLineGrant;
import com.admin.entity.SpeedLimit;
import com.admin.entity.User;
import com.admin.entity.UserPackageGroup;
import com.admin.mapper.InboundMapper;
import com.admin.mapper.NodeMapper;
import com.admin.mapper.SpeedLimitMapper;
import com.admin.mapper.UserMapper;
import com.admin.service.SpeedLimitService;
import com.admin.service.impl.InboundServiceImpl;
import com.admin.service.impl.InboundServiceImpl.PackageLineSnapshot;
import com.admin.service.packagegroup.PackageGroupStore.LineKey;
import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static com.admin.service.packagegroup.PackageGroupStore.MANUAL;
import static com.admin.service.packagegroup.PackageGroupStore.PACKAGE;

@Slf4j
@Component
@RequiredArgsConstructor
public class PackageGroupReconciler {

    private final PackageGroupStore store;
    private final InboundServiceImpl inbound;
    private final InboundMapper inbounds;
    private final NodeMapper nodes;
    private final UserMapper users;
    private final SpeedLimitMapper speeds;
    private final SpeedLimitService speedLimitService;

    enum Outcome { CREATED, UPDATED, RELEASED, SHARED, UNCHANGED }

    record LineResult(Outcome outcome, String error, boolean offline) {}

    static final class Result {
        private final Map<LineKey, LineResult> lines = new LinkedHashMap<>();

        int count(Outcome outcome) {
            return (int) lines.values().stream().filter(x -> x.error() == null && x.outcome() == outcome).count();
        }

        int failedLines() {
            return (int) lines.values().stream().filter(x -> x.error() != null).count();
        }

        String error() {
            if (failedLines() == 0) return null;
            String message = lines.entrySet().stream().filter(x -> x.getValue().error() != null)
                    .map(x -> "节点 " + x.getKey().nodeId() + " / 线路 " + x.getKey().landingId() + "：" + x.getValue().error())
                    .collect(Collectors.joining("；"));
            return message.substring(0, Math.min(message.length(), 1000));
        }

        String syncStatus() {
            if (failedLines() == 0) return "synced";
            return failedLines() < lines.size() || lines.values().stream().anyMatch(LineResult::offline) ? "partial" : "failed";
        }

        void fail(LineKey key, String error) {
            lines.put(key, new LineResult(Outcome.UNCHANGED, error, false));
        }

        Result forLines(Set<LineKey> scope) {
            Result subset = new Result();
            lines.forEach((key, result) -> {
                if (scope.contains(key)) subset.lines.put(key, result);
            });
            return subset;
        }
    }

    record Batch(Map<Long, Result> users, Map<Long, Set<LineKey>> bindingScopes) {
        Result binding(UserPackageGroup binding) {
            return users.getOrDefault(binding.getUserId(), new Result())
                    .forLines(bindingScopes.getOrDefault(binding.getId(), Set.of()));
        }
    }

    private record Source(UserPackageGroup binding, PackageGroup group, PackageGroupItem item) {
        Long speedId() {
            return binding.getSpeedId() == null ? group.getDefaultSpeedId() : binding.getSpeedId();
        }

        Long flow() {
            return binding.getLineFlow() == null ? group.getDefaultLineFlow() : binding.getLineFlow();
        }
    }

    private record Work(User user, LineKey key, List<Source> active, List<PackageGroupLineGrant> grants) {
        boolean releasePending() {
            return grants.stream().anyMatch(g -> g.getReleaseMode() != null && g.getReleasedTime() == null);
        }

        boolean deletePending() {
            return grants.stream().anyMatch(g -> "delete".equals(g.getReleaseMode()) && g.getReleasedTime() == null);
        }
    }

    private record NodeUser(long userId, long nodeId) {}

    private record Applied(Work work, LineResult result) {}

    /** 同一节点的全部差量先落库和下发转发，再合并推一次 sing-box。 */
    Batch reconcile(List<UserPackageGroup> requested, Collection<PackageGroupLineGrant> releases) {
        Map<Long, Set<LineKey>> bindingScopes = new HashMap<>();
        Map<Long, Set<LineKey>> userScopes = new LinkedHashMap<>();
        Map<Long, List<PackageGroupLineGrant>> grantsByBinding = releases.stream()
                .collect(Collectors.groupingBy(PackageGroupLineGrant::getUserPackageId));
        releases.forEach(g -> userScopes.computeIfAbsent(g.getUserId(), k -> new HashSet<>()).add(PackageGroupStore.key(g)));
        for (UserPackageGroup member : requested) userScopes.computeIfAbsent(member.getUserId(), k -> new HashSet<>());
        if (userScopes.isEmpty()) return new Batch(Map.of(), Map.of());

        List<UserPackageGroup> allMembers = store.userBindings(userScopes.keySet());
        Set<Long> groupIds = allMembers.stream().map(UserPackageGroup::getGroupId).collect(Collectors.toSet());
        Map<Long, PackageGroup> packages = store.groupsById(groupIds);
        Map<Long, List<PackageGroupItem>> itemsByGroup = store.lineItems(groupIds).stream()
                .collect(Collectors.groupingBy(PackageGroupItem::getGroupId));
        for (UserPackageGroup member : requested) {
            Set<LineKey> scope = new HashSet<>();
            itemsByGroup.getOrDefault(member.getGroupId(), List.of()).forEach(i -> scope.add(PackageGroupStore.key(i)));
            grantsByBinding.getOrDefault(member.getId(), List.of()).forEach(g -> scope.add(PackageGroupStore.key(g)));
            bindingScopes.put(member.getId(), scope);
            userScopes.get(member.getUserId()).addAll(scope);
        }

        Map<Long, List<UserPackageGroup>> byUser = allMembers.stream()
                .collect(Collectors.groupingBy(UserPackageGroup::getUserId));
        Map<Long, List<PackageGroupLineGrant>> userGrants = store.userGrants(userScopes.keySet()).stream()
                .collect(Collectors.groupingBy(PackageGroupLineGrant::getUserId));
        Map<Long, List<Work>> byNode = new TreeMap<>();
        Map<Long, Result> results = new LinkedHashMap<>();
        long now = System.currentTimeMillis();
        for (User user : users.selectBatchIds(userScopes.keySet())) {
            long userId = user.getId();
            results.put(userId, new Result());
            Set<LineKey> touched = userScopes.get(userId);
            Set<Long> touchedNodes = touched.stream().map(LineKey::nodeId).collect(Collectors.toSet());
            Map<LineKey, List<PackageGroupLineGrant>> grantMap = userGrants.getOrDefault(userId, List.of()).stream()
                    .collect(Collectors.groupingBy(PackageGroupStore::key));
            Map<LineKey, List<Source>> active = new HashMap<>();
            for (UserPackageGroup member : byUser.getOrDefault(userId, List.of())) {
                PackageGroup group = packages.get(member.getGroupId());
                if (group == null) continue;
                for (PackageGroupItem item : itemsByGroup.getOrDefault(group.getId(), List.of())) {
                    LineKey line = PackageGroupStore.key(item);
                    if (!touchedNodes.contains(line.nodeId())) continue;
                    if (PackageGroupStore.active(member, group, now)) {
                        active.computeIfAbsent(line, ignored -> new ArrayList<>()).add(new Source(member, group, item));
                    }
                }
            }
            // 同机其它线路也需要重新裁决车友共用限速器。
            Set<LineKey> work = new HashSet<>(touched);
            work.addAll(active.keySet());
            work.stream().sorted(java.util.Comparator.comparingLong(LineKey::nodeId).thenComparingLong(LineKey::landingId))
                    .forEach(key -> byNode.computeIfAbsent(key.nodeId(), ignored -> new ArrayList<>()).add(
                            new Work(user, key, active.getOrDefault(key, List.of()), grantMap.getOrDefault(key, List.of()))));
        }

        Map<Long, SpeedLimit> rules = loadRules(byNode.values());
        for (var entry : byNode.entrySet()) {
            applyNode(entry.getKey(), entry.getValue(), results, rules);
        }
        // 同机其它线路失败也会影响选中的绑定，保留重试入口。
        for (var entry : requested) {
            Result result = results.get(entry.getUserId());
            Set<LineKey> scope = bindingScopes.get(entry.getId());
            if (result == null || scope.isEmpty()) continue;
            Set<Long> touchedNodes = scope.stream().map(LineKey::nodeId).collect(Collectors.toSet());
            result.lines.forEach((line, value) -> {
                if (value.error() != null && touchedNodes.contains(line.nodeId())) scope.add(line);
            });
        }
        return new Batch(results, bindingScopes);
    }

    private Map<Long, SpeedLimit> loadRules(Collection<List<Work>> nodes) {
        Set<Long> ids = nodes.stream().flatMap(Collection::stream).flatMap(w -> w.active().stream())
                .map(Source::speedId).filter(x -> x != null && x > 0).collect(Collectors.toSet());
        return ids.isEmpty() ? Map.of() : speeds.selectBatchIds(ids).stream().collect(Collectors.toMap(SpeedLimit::getId, x -> x));
    }

    private void applyNode(long nodeId, List<Work> work, Map<Long, Result> results, Map<Long, SpeedLimit> rules) {
        Node node = nodes.selectById(nodeId);
        boolean online = node != null && WebSocketServer.isNodeOnline(nodeId);
        Map<LineKey, List<Inbound>> available = inbounds.selectList(new QueryWrapper<Inbound>().eq("node_id", nodeId))
                .stream().filter(PackageGroupReconciler::enabled).collect(Collectors.groupingBy(
                        i -> LineKey.of(nodeId, i.getLandingId())));
        Map<NodeUser, List<Source>> sources = new HashMap<>();
        for (Work line : work) {
            sources.computeIfAbsent(new NodeUser(line.user().getId(), nodeId), x -> new ArrayList<>()).addAll(line.active());
        }
        Map<NodeUser, SpeedLimit> limiters = new HashMap<>();
        Map<NodeUser, String> limiterErrors = new HashMap<>();
        if (online) {
            for (var entry : sources.entrySet()) {
                SpeedLimit rule = fastest(entry.getValue(), rules);
                if (rule == null) continue;
                long limiterId = CheckGostConfigAsync.PER_USER_LIMITER_BASE + entry.getKey().userId();
                try {
                    var pushed = speedLimitService.pushUserLimiter(Math.toIntExact(rule.getId()), limiterId, nodeId);
                    if (pushed.getCode() == 0) limiters.put(entry.getKey(), rule);
                    else limiterErrors.put(entry.getKey(), "下发限速器失败：" + pushed.getMsg());
                } catch (RuntimeException e) {
                    log.warn("套餐限速器下发失败，节点 {}，用户 {}", nodeId, entry.getKey().userId(), e);
                    limiterErrors.put(entry.getKey(), "下发限速器失败，请查看后台日志后重试");
                }
            }
        }

        List<Applied> applied = new ArrayList<>();
        Set<Integer> busyPorts = new HashSet<>();
        for (Work line : work) {
            NodeUser owner = new NodeUser(line.user().getId(), nodeId);
            List<Inbound> enabled = available.getOrDefault(line.key(), List.of());
            try {
                Integer limiter = limiters.containsKey(owner)
                        ? Math.toIntExact(CheckGostConfigAsync.PER_USER_LIMITER_BASE + owner.userId()) : null;
                applied.add(new Applied(line, applyLine(line, node, online, enabled, limiter, limiterErrors.get(owner), busyPorts)));
            } catch (RuntimeException e) {
                log.warn("套餐线路同步失败，用户 {}，线路 {}", owner.userId(), line.key(), e);
                applied.add(new Applied(line, new LineResult(Outcome.UNCHANGED, "线路同步遇到内部错误，请查看后台日志后重试", !online)));
            }
        }

        String pushError = null;
        if (online && applied.stream().anyMatch(x -> x.result().outcome() != Outcome.UNCHANGED
                || !x.work().active().isEmpty() || x.work().releasePending() || !x.work().grants().isEmpty())) {
            try {
                var response = inbound.pushNodeConfig(nodeId);
                if (response.getCode() != 0) pushError = response.getMsg();
            } catch (RuntimeException e) {
                log.warn("套餐 sing-box 配置下发失败，节点 {}", nodeId, e);
                pushError = "下发 sing-box 配置失败，请查看后台日志后重试";
            }
        }
        for (Applied operation : applied) {
            Work line = operation.work();
            LineResult result = operation.result();
            if (result.error() == null && pushError != null) {
                result = new LineResult(result.outcome(), pushError, !WebSocketServer.isNodeOnline(nodeId));
            }
            finishReleases(line, result);
            results.get(line.user().getId()).lines.put(line.key(), result);
        }
    }

    private LineResult applyLine(Work work, Node node, boolean online, List<Inbound> available, Integer limiter,
                                 String limiterError, Set<Integer> busyPorts) {
        long userId = work.user().getId();
        PackageLineSnapshot snapshot = inbound.packageLineSnapshot(userId, work.key());
        Set<Long> manualIds = new HashSet<>();
        boolean manual = work.grants().stream().anyMatch(g -> MANUAL.equals(g.getSourceType()));
        for (PackageGroupLineGrant source : work.grants()) {
            if (MANUAL.equals(source.getSourceType())) manualIds.addAll(PackageGroupStore.manualInbounds(source));
        }
        if (work.grants().isEmpty() && snapshot.exists() && !work.active().isEmpty()) {
            // 必须在写入首个套餐来源前保留存量归属，保证随后解绑仍能识别它。
            manual = true;
            manualIds.addAll(snapshot.assignments().keySet());
            store.recordManual(userId, work.key(), manualIds, manualIds);
        }
        if (work.active().isEmpty() && (work.grants().isEmpty() || (!snapshot.exists() && !work.releasePending()))) {
            return new LineResult(Outcome.UNCHANGED, null, false);
        }

        Map<Long, PackageGroupLineGrant> byBinding = work.grants().stream().filter(g -> PACKAGE.equals(g.getSourceType()))
                .collect(Collectors.toMap(PackageGroupLineGrant::getUserPackageId, g -> g));
        for (Source source : work.active()) {
            PackageGroupLineGrant grant = byBinding.get(source.binding().getId());
            if (grant == null) store.insertGrant(userId, work.key(), PACKAGE, source.binding().getId());
            else if (grant.getReleaseMode() != null) {
                grant.setReleaseMode(null);
                grant.setReleasedTime(null);
                grant.setRetryAfter(null);
                store.grants.updateById(grant);
            }
        }

        List<Inbound> desired = selectProtocols(available, work.active());
        boolean active = !work.active().isEmpty();
        if (active && limiterError != null) return new LineResult(Outcome.UNCHANGED, limiterError, false);
        boolean noProtocols = active && desired.isEmpty();
        long expires = maximum(work.active().stream().map(s -> s.binding().getExpTime()).toList());
        long flow = maximum(work.active().stream().map(Source::flow).toList());
        var response = inbound.applyPackageLine(work.user(), node, work.key(), snapshot, desired, manualIds, manual,
                active && !noProtocols, !active && work.deletePending(), expires, flow, limiter, online, busyPorts);
        if (noProtocols && online && response.getCode() == 0) {
            return new LineResult(Outcome.UPDATED, "线路没有已启用的所选协议", false);
        }
        Outcome state = work.releasePending()
                ? active || manual ? Outcome.SHARED : snapshot.exists() ? Outcome.RELEASED : Outcome.UNCHANGED
                : !snapshot.exists() ? Outcome.CREATED
                    : Boolean.TRUE.equals(response.getData()) ? Outcome.UPDATED : Outcome.UNCHANGED;
        String error = response.getCode() == 0 ? null : response.getMsg();
        return new LineResult(state, error, !online || (error != null && !WebSocketServer.isNodeOnline(work.key().nodeId())));
    }

    private void finishReleases(Work work, LineResult result) {
        for (PackageGroupLineGrant grant : work.grants()) {
            if (grant.getReleaseMode() == null || grant.getReleasedTime() != null) continue;
            if (result.error() != null) {
                grant.setRetryAfter(System.currentTimeMillis() + 300_000);
                store.grants.updateById(grant);
            } else if (result.outcome() == Outcome.RELEASED && "pause".equals(grant.getReleaseMode()) && !work.deletePending()) {
                grant.setReleasedTime(System.currentTimeMillis());
                grant.setRetryAfter(null);
                store.grants.updateById(grant);
            } else {
                store.grants.deleteById(grant.getId());
            }
        }
        // 彻底删除成功后，或新套餐已经接管线路时，旧的暂停保留标记可清理。
        if (result.error() == null && (work.deletePending() || !work.active().isEmpty())) {
            work.grants().stream().filter(g -> g.getReleasedTime() != null)
                    .forEach(g -> store.grants.deleteById(g.getId()));
        }
    }

    static boolean enabled(Inbound inbound) {
        return !Integer.valueOf(0).equals(inbound.getStatus());
    }

    private static List<Inbound> selectProtocols(List<Inbound> available, List<Source> sources) {
        if (sources.stream().anyMatch(x -> "all".equals(x.item().getProtocolMode()))) return available;
        Set<String> names = sources.stream().flatMap(x -> protocols(x.item()).stream()).collect(Collectors.toSet());
        return available.stream().filter(i -> names.contains(i.getProtocol())).toList();
    }

    static List<String> protocols(PackageGroupItem item) {
        return item.getProtocolsJson() == null ? List.of() : JSON.parseArray(item.getProtocolsJson(), String.class);
    }

    static long maximum(List<Long> values) {
        if (values.stream().anyMatch(x -> x == null || x == 0)) return 0;
        return values.stream().mapToLong(Long::longValue).max().orElse(0);
    }

    private static SpeedLimit fastest(List<Source> sources, Map<Long, SpeedLimit> rules) {
        SpeedLimit winner = null;
        for (Source source : sources) {
            Long id = source.speedId();
            SpeedLimit candidate = id == null ? null : rules.get(id);
            if (candidate == null || candidate.getSpeed() == null || candidate.getSpeed() <= 0) return null;
            if (winner == null || candidate.getSpeed() > winner.getSpeed()
                    || (candidate.getSpeed().equals(winner.getSpeed()) && candidate.getId() < winner.getId())) winner = candidate;
        }
        return winner;
    }
}
