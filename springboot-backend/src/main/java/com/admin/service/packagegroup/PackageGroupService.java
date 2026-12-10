package com.admin.service.packagegroup;

import com.admin.common.utils.AccountLimits;
import com.admin.common.utils.WebSocketServer;
import com.admin.entity.Inbound;
import com.admin.entity.Landing;
import com.admin.entity.Node;
import com.admin.entity.PackageGroup;
import com.admin.entity.PackageGroupItem;
import com.admin.entity.PackageGroupLineGrant;
import com.admin.entity.SpeedLimit;
import com.admin.entity.User;
import com.admin.entity.UserPackageGroup;
import com.admin.mapper.InboundMapper;
import com.admin.mapper.LandingMapper;
import com.admin.mapper.NodeMapper;
import com.admin.mapper.SpeedLimitMapper;
import com.admin.mapper.UserMapper;
import com.admin.service.impl.InboundServiceImpl;
import com.admin.service.packagegroup.PackageGroupReconciler.Batch;
import com.admin.service.packagegroup.PackageGroupReconciler.Result;
import com.admin.service.packagegroup.PackageGroupStore.LineKey;
import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import javax.annotation.PreDestroy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.admin.service.packagegroup.PackageGroupReconciler.Outcome.CREATED;
import static com.admin.service.packagegroup.PackageGroupReconciler.Outcome.RELEASED;
import static com.admin.service.packagegroup.PackageGroupReconciler.Outcome.SHARED;
import static com.admin.service.packagegroup.PackageGroupReconciler.Outcome.UPDATED;

@Slf4j
@Service
@RequiredArgsConstructor
public class PackageGroupService {

    private static final int SYNC_LINE_LIMIT = 10;
    private static final int RETRY_BATCH = 30;
    private static final List<String> ISSUES = List.of("partial", "failed");

    private final PackageGroupStore store;
    private final PackageGroupReconciler reconciler;
    private final TransactionTemplate transactions;
    private final InboundServiceImpl inboundService;
    private final InboundMapper inbounds;
    private final NodeMapper nodes;
    private final LandingMapper landings;
    private final SpeedLimitMapper speeds;
    private final UserMapper users;

    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(8), task -> {
                Thread thread = new Thread(task, "package-group-sync");
                thread.setDaemon(true);
                return thread;
            });

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    public List<PackageGroupViews.Summary> list(PackageGroupRequests.Filter request) {
        QueryWrapper<PackageGroup> query = new QueryWrapper<PackageGroup>().orderByAsc("sort_order", "id");
        if (request != null) {
            if (request.keyword() != null && !request.keyword().isBlank()) {
                query.like("name", request.keyword().trim());
            }
            if (request.status() != null) query.eq("status", status(request.status()));
        }
        List<PackageGroup> groups = store.groups.selectList(query);
        if (groups.isEmpty()) return List.of();
        List<Long> ids = groups.stream().map(PackageGroup::getId).toList();
        Map<Long, Long> counts = itemCounts(ids);
        Map<Long, List<UserPackageGroup>> members = store.bindings.selectList(new QueryWrapper<UserPackageGroup>()
                        .in("group_id", ids)).stream().collect(Collectors.groupingBy(UserPackageGroup::getGroupId));
        Map<Long, SpeedLimit> limits = loadSpeeds(groups.stream().map(PackageGroup::getDefaultSpeedId).toList());
        long now = System.currentTimeMillis();
        return groups.stream().map(group -> summary(group, counts.getOrDefault(group.getId(), 0L).intValue(),
                members.getOrDefault(group.getId(), List.of()), limits, now)).toList();
    }

    public PackageGroupViews.Detail detail(Long id) {
        PackageGroup group = requireGroup(id);
        List<PackageGroupItem> original = allItems(group.getId());
        Catalog catalog = catalog();
        List<PackageGroupViews.Item> items = original.stream().map(item -> itemView(item, catalog)).toList();
        List<UserPackageGroup> members = groupMembers(group.getId());
        return new PackageGroupViews.Detail(summary(group, items.size(), members, loadSpeeds(
                java.util.Collections.singletonList(group.getDefaultSpeedId())), System.currentTimeMillis()), items,
                memberViews(members));
    }

    public PackageGroupViews.Summary create(PackageGroupRequests.Group request) {
        synchronized (store) {
            PackageGroup group = new PackageGroup();
            long now = System.currentTimeMillis();
            group.setDefaultLineFlow(0L);
            group.setDefaultDurationDays(0);
            group.setSortOrder(0);
            group.setStatus(1);
            group.setCreatedTime(now);
            populateGroup(group, request);
            store.groups.insert(group);
            return summary(group);
        }
    }

    public PackageGroupViews.Update update(PackageGroupRequests.Group request) {
        synchronized (store) {
            PackageGroup group = requireGroup(request.id());
            Long speed = group.getDefaultSpeedId();
            Long flow = group.getDefaultLineFlow();
            Integer status = group.getStatus();
            populateGroup(group, request);
            List<UserPackageGroup> members = groupMembers(group.getId());
            boolean changed = !Objects.equals(speed, group.getDefaultSpeedId()) || !Objects.equals(flow, group.getDefaultLineFlow())
                    || !Objects.equals(status, group.getStatus());
            boolean trigger = changed && !Boolean.FALSE.equals(request.syncMembers()) && !members.isEmpty();
            transactions.executeWithoutResult(tx -> {
                store.groups.updateById(group);
                if (trigger) markPending(members);
            });
            if (trigger) dispatch(members, pendingReleasesFor(members));
            return new PackageGroupViews.Update(summary(group), trigger, changed ? members.size() : 0);
        }
    }

    public PackageGroupViews.Delete delete(PackageGroupRequests.Delete request) {
        synchronized (store) {
            PackageGroup group = requireGroup(request.id());
            String mode = releaseMode(request.releaseMode());
            List<UserPackageGroup> members = groupMembers(group.getId());
            List<Long> ids = bindingIds(members);
            transactions.executeWithoutResult(tx -> {
                store.stageRelease(ids, null, mode, true);
                if (!ids.isEmpty()) store.bindings.deleteBatchIds(ids);
                store.items.delete(new QueryWrapper<PackageGroupItem>().eq("group_id", group.getId()));
                store.groups.deleteById(group.getId());
            });
            Batch batch = run(List.of(), pendingReleases(ids));
            long failed = batch.users().values().stream().filter(x -> x.failedLines() > 0).count();
            return new PackageGroupViews.Delete(group.getId(), members.size(), failed);
        }
    }

    public List<PackageGroupViews.AvailableLine> availableLines() {
        Catalog catalog = catalog();
        Map<Long, InboundServiceImpl.PortCapacity> capacities = new HashMap<>();
        return catalog.inbounds().entrySet().stream()
                .sorted(Map.Entry.comparingByKey(Comparator.comparingLong(LineKey::nodeId).thenComparingLong(LineKey::landingId)))
                .map(entry -> {
                    LineKey line = entry.getKey();
                    InboundServiceImpl.PortCapacity ports = capacities.computeIfAbsent(line.nodeId(), inboundService::packagePortCapacity);
                    return new PackageGroupViews.AvailableLine(line.nodeId(), catalog.nodeName(line), catalog.nodeStatus(line),
                            line.landingId(), catalog.landingName(line), line.landingId() == 0 ? "direct" : "relay",
                            catalog.label(line), catalog.protocols(line), entry.getValue().size(), ports.used(), ports.available());
                }).toList();
    }

    public PackageGroupViews.ItemsSaved saveItems(PackageGroupRequests.Items request) {
        synchronized (store) {
            PackageGroup group = requireGroup(request.groupId());
            String mode = releaseMode(request.releaseMode());
            require(request.items() != null, "缺少套餐线路列表");
            Catalog catalog = catalog();
            Map<LineKey, PackageGroupRequests.Item> input = new LinkedHashMap<>();
            for (PackageGroupRequests.Item item : request.items()) {
                require(item != null, "套餐线路不能为空");
                require(item.itemType() == null || "line".equals(item.itemType()), "暂仅支持协议线路");
                long node = positive(item.nodeId(), "节点 ID");
                require(item.landingId() != null && item.landingId() >= 0, "落地 ID 必须是非负整数");
                LineKey key = new LineKey(node, item.landingId());
                require(catalog.inbounds().containsKey(key), "线路不存在或没有已启用的协议");
                require("all".equals(item.protocolMode()) || "selected".equals(item.protocolMode()), "无效的协议模式");
                if ("selected".equals(item.protocolMode())) {
                    require(item.protocols() != null && !item.protocols().isEmpty()
                            && catalog.protocols(key).containsAll(item.protocols()), "请选择该线路已启用的协议");
                }
                require(input.putIfAbsent(key, item) == null, "套餐线路重复");
            }
            Map<LineKey, PackageGroupItem> current = store.lineItems(List.of(group.getId())).stream()
                    .collect(Collectors.toMap(PackageGroupStore::key, x -> x));
            List<UserPackageGroup> members = groupMembers(group.getId());
            List<Long> ids = bindingIds(members);
            boolean trigger = !Boolean.FALSE.equals(request.syncMembers()) && !members.isEmpty();
            transactions.executeWithoutResult(tx -> {
                for (var entry : current.entrySet()) {
                    if (input.containsKey(entry.getKey())) continue;
                    store.stageRelease(ids, entry.getKey(), mode, trigger);
                    store.items.deleteById(entry.getValue().getId());
                }
                for (var entry : input.entrySet()) {
                    PackageGroupItem old = current.get(entry.getKey());
                    saveItem(group.getId(), entry.getKey(), entry.getValue(), old);
                }
                group.setUpdatedTime(System.currentTimeMillis());
                store.groups.updateById(group);
                if (trigger) markPending(members);
            });
            boolean async = trigger && dispatch(members, pendingReleases(ids)).async();
            return new PackageGroupViews.ItemsSaved(group.getId(), input.size(), trigger, members.size(), async);
        }
    }

    private void saveItem(long groupId, LineKey key, PackageGroupRequests.Item input, PackageGroupItem item) {
        String protocols = "all".equals(input.protocolMode()) ? null
                : JSON.toJSONString(input.protocols().stream().distinct().sorted().toList());
        if (item != null && Objects.equals(item.getProtocolMode(), input.protocolMode())
                && Objects.equals(item.getProtocolsJson(), protocols)) return;
        boolean create = item == null;
        if (create) {
            item = new PackageGroupItem();
            item.setGroupId(groupId);
            item.setItemType("line");
            item.setNodeId(key.nodeId());
            item.setLandingId(key.landingId());
            item.setTunnelId(0L);
            item.setCreatedTime(System.currentTimeMillis());
        }
        item.setProtocolMode(input.protocolMode());
        item.setProtocolsJson(protocols);
        if (create) store.items.insert(item);
        else store.items.updateById(item);
    }

    public PackageGroupViews.Assign assign(PackageGroupRequests.Assign request) {
        synchronized (store) {
            PackageGroup group = requireGroup(request.groupId());
            require(Integer.valueOf(1).equals(group.getStatus()), "已停用的套餐不能分配");
            require(request.userIds() != null && !request.userIds().isEmpty(), "请选择需要分配套餐的用户");
            Set<Long> userIds = new LinkedHashSet<>(request.userIds());
            userIds.forEach(id -> positive(id, "用户 ID"));
            Map<Long, User> owners = byId(users.selectBatchIds(userIds), User::getId);
            require(owners.size() == userIds.size(), "部分用户不存在");
            validateSpeed(request.speedId());
            nonnegative(request.lineFlow(), "单线路流量");
            nonnegative(request.expTime(), "到期时间");
            long now = System.currentTimeMillis();
            Long expiry = request.expTime();
            if (expiry == null && group.getDefaultDurationDays() > 0) {
                expiry = now + Duration.ofDays(group.getDefaultDurationDays()).toMillis();
            }
            Long expTime = expiry;
            List<UserPackageGroup> rows = new ArrayList<>();
            Map<Long, UserPackageGroup> existing = byId(store.bindings.selectList(new QueryWrapper<UserPackageGroup>()
                    .eq("group_id", group.getId()).in("user_id", userIds)), UserPackageGroup::getUserId);
            transactions.executeWithoutResult(tx -> {
                for (Long userId : userIds) {
                    UserPackageGroup binding = existing.get(userId);
                    if (binding == null) {
                        binding = new UserPackageGroup();
                        binding.setUserId(userId);
                        binding.setGroupId(group.getId());
                        binding.setCreatedTime(now);
                    }
                    binding.setExpTime(expTime);
                    binding.setStatus(AccountLimits.expired(expTime, now) ? 0 : 1);
                    binding.setSpeedId(request.speedId());
                    binding.setLineFlow(request.lineFlow());
                    setPending(binding, now);
                    if (binding.getId() == null) store.bindings.insert(binding);
                    else store.bindings.updateById(binding);
                    rows.add(binding);
                }
            });
            Dispatch sync = dispatch(rows, pendingReleasesFor(rows));
            return new PackageGroupViews.Assign(group.getId(), sync.async(), sync.results());
        }
    }

    public PackageGroupViews.Unassign unassign(PackageGroupRequests.Unassign request) {
        synchronized (store) {
            long groupId = positive(request.groupId(), "套餐 ID");
            long userId = positive(request.userId(), "用户 ID");
            String mode = releaseMode(request.releaseMode());
            UserPackageGroup member = requireBinding(null, groupId, userId);
            List<Long> ids = List.of(member.getId());
            transactions.executeWithoutResult(tx -> {
                store.stageRelease(ids, null, mode, true);
                store.bindings.deleteById(member.getId());
            });
            Result result = run(List.of(), pendingReleases(ids)).users().getOrDefault(userId, new Result());
            return new PackageGroupViews.Unassign(groupId, userId, result.count(RELEASED), result.count(SHARED), result.failedLines(),
                    result.error());
        }
    }

    public PackageGroupViews.Member updateBinding(PackageGroupRequests.Binding request) {
        synchronized (store) {
            UserPackageGroup binding = requireBinding(request.id(), request.groupId(), request.userId());
            long now = System.currentTimeMillis();
            if (request.expTime() != null) {
                boolean previouslyExpired = AccountLimits.expired(binding.getExpTime(), now);
                binding.setExpTime(nullableNumber(request.expTime(), "到期时间"));
                if (previouslyExpired && !AccountLimits.expired(binding.getExpTime(), now)) binding.setStatus(1);
            }
            if (request.speedId() != null) {
                Long speedId = nullableNumber(request.speedId(), "限速模板");
                validateSpeed(speedId);
                binding.setSpeedId(speedId);
            }
            if (request.lineFlow() != null) binding.setLineFlow(nullableNumber(request.lineFlow(), "单线路流量"));
            if (request.status() != null) binding.setStatus(status(request.status()));
            if (AccountLimits.expired(binding.getExpTime(), now)) binding.setStatus(0);
            List<UserPackageGroup> row = List.of(binding);
            markPending(row);
            dispatch(row, pendingReleasesFor(row));
            return memberViews(row).getFirst();
        }
    }

    public List<PackageGroupViews.Member> userGroups(Long userId) {
        return memberViews(store.userBindings(List.of(positive(userId, "用户 ID"))));
    }

    public Map<String, List<PackageGroupViews.Badge>> userBadges(List<Long> userIds) {
        if (userIds != null && userIds.isEmpty()) return Map.of();
        if (userIds != null) userIds.forEach(id -> positive(id, "用户 ID"));
        List<UserPackageGroup> members = store.bindings.selectList(new QueryWrapper<UserPackageGroup>()
                .in(userIds != null, "user_id", userIds).orderByAsc("id"));
        Map<Long, PackageGroup> groups = store.groupsById(members.stream().map(UserPackageGroup::getGroupId).collect(Collectors.toSet()));
        Map<String, List<PackageGroupViews.Badge>> result = new LinkedHashMap<>();
        if (userIds != null) userIds.forEach(id -> result.put(String.valueOf(id), new ArrayList<>()));
        for (UserPackageGroup member : members) {
            PackageGroup group = groups.get(member.getGroupId());
            if (group == null) continue;
            result.computeIfAbsent(String.valueOf(member.getUserId()), x -> new ArrayList<>())
                    .add(new PackageGroupViews.Badge(member.getId(), group.getId(), group.getName(), group.getStatus(),
                            member.getStatus(), member.getExpTime(), member.getSyncStatus()));
        }
        return result;
    }

    public PackageGroupViews.Sync sync(PackageGroupRequests.Sync request) {
        synchronized (store) {
            QueryWrapper<UserPackageGroup> query = new QueryWrapper<UserPackageGroup>().orderByAsc("id");
            if (request != null) {
                if (request.groupId() != null) query.eq("group_id", positive(request.groupId(), "套餐 ID"));
                if (request.userId() != null) query.eq("user_id", positive(request.userId(), "用户 ID"));
                if (request.bindingId() != null) query.eq("id", positive(request.bindingId(), "绑定 ID"));
                if (Boolean.TRUE.equals(request.onlyFailed())) query.in("sync_status", ISSUES);
            }
            List<UserPackageGroup> members = store.bindings.selectList(query);
            transactions.executeWithoutResult(tx -> markPending(members));
            Dispatch sync = dispatch(members, pendingReleasesFor(members));
            return new PackageGroupViews.Sync(members.size(), sync.async(), sync.async() ? null : sync.results());
        }
    }

    public void reconcileExpiredPackageGroups() {
        synchronized (store) {
            long now = System.currentTimeMillis();
            List<UserPackageGroup> expired = store.bindings.selectList(new QueryWrapper<UserPackageGroup>()
                    .eq("status", 1).gt("exp_time", 0).le("exp_time", now).orderByAsc("exp_time").last("LIMIT " + RETRY_BATCH));
            if (expired.isEmpty()) return;
            transactions.executeWithoutResult(tx -> {
                expired.forEach(member -> member.setStatus(0));
                markPending(expired);
            });
            dispatch(expired, pendingReleasesFor(expired));
        }
    }

    public void retryPendingPackageSyncs() {
        synchronized (store) {
            long now = System.currentTimeMillis();
            List<UserPackageGroup> pending = store.bindings.selectList(new QueryWrapper<UserPackageGroup>()
                    .in("sync_status", List.of("pending", "syncing", "partial", "failed"))
                    .and(q -> q.isNull("retry_after").or().le("retry_after", now))
                    .orderByAsc("retry_after", "id").last("LIMIT " + RETRY_BATCH));
            List<PackageGroupLineGrant> releases = store.grants.selectList(pendingReleaseQuery()
                    .le("retry_after", now).orderByAsc("retry_after", "id").last("LIMIT " + RETRY_BATCH));
            Map<Long, PackageGroupLineGrant> all = byId(pendingReleasesFor(pending), PackageGroupLineGrant::getId);
            releases.forEach(grant -> all.put(grant.getId(), grant));
            if (!pending.isEmpty() || !all.isEmpty()) dispatch(pending, all.values());
        }
    }

    private record Dispatch(boolean async, List<PackageGroupViews.SyncResult> results) {}

    private Dispatch dispatch(List<UserPackageGroup> members, Collection<PackageGroupLineGrant> releases) {
        boolean async = workSize(members, releases) > SYNC_LINE_LIMIT;
        if (!async) {
            Batch batch = run(members, releases);
            return new Dispatch(false, results(members, batch));
        }
        List<Long> membersToSync = bindingIds(members);
        List<Long> releaseIds = releases.stream().map(PackageGroupLineGrant::getId).toList();
        try {
            executor.execute(() -> {
                synchronized (store) {
                    long now = System.currentTimeMillis();
                    List<UserPackageGroup> latest = membersToSync.isEmpty() ? List.of()
                            : store.bindings.selectList(new QueryWrapper<UserPackageGroup>().in("id", membersToSync)
                                    .in("sync_status", List.of("pending", "syncing", "partial", "failed"))
                                    .and(q -> q.isNull("retry_after").or().le("retry_after", now)));
                    List<PackageGroupLineGrant> remaining = releaseIds.isEmpty() ? List.of()
                            : store.grants.selectList(pendingReleaseQuery().in("id", releaseIds).and(q -> {
                                q.isNull("retry_after").or().le("retry_after", now);
                                if (!latest.isEmpty()) q.or().in("user_package_id", bindingIds(latest));
                            }));
                    run(latest, remaining);
                }
            });
        } catch (RejectedExecutionException e) {
            // 待处理状态已持久化，由巡检补跑。
            log.debug("套餐同步队列已满，等待下一轮巡检");
        }
        return new Dispatch(true, results(members, null));
    }

    private long workSize(List<UserPackageGroup> members, Collection<PackageGroupLineGrant> releases) {
        Map<Long, List<PackageGroupItem>> items = store.lineItems(members.stream()
                .map(UserPackageGroup::getGroupId).distinct().toList()).stream()
                .collect(Collectors.groupingBy(PackageGroupItem::getGroupId));
        Map<Long, Set<LineKey>> lines = new HashMap<>();
        members.forEach(member -> {
            Set<LineKey> scope = lines.computeIfAbsent(member.getUserId(), ignored -> new LinkedHashSet<>());
            items.getOrDefault(member.getGroupId(), List.of()).forEach(item -> scope.add(PackageGroupStore.key(item)));
        });
        releases.forEach(grant -> lines.computeIfAbsent(grant.getUserId(), ignored -> new LinkedHashSet<>())
                .add(PackageGroupStore.key(grant)));
        return lines.values().stream().mapToLong(Set::size).sum();
    }

    private Batch run(List<UserPackageGroup> members, Collection<PackageGroupLineGrant> releases) {
        long now = System.currentTimeMillis();
        for (UserPackageGroup member : members) {
            member.setSyncStatus("syncing");
            member.setRetryAfter(now + Duration.ofMinutes(10).toMillis());
            store.bindings.updateById(member);
        }
        Batch batch;
        try {
            batch = reconciler.reconcile(members, releases);
        } catch (RuntimeException e) {
            log.error("套餐同步批次失败", e);
            for (UserPackageGroup member : members) finish(member, "failed", "套餐批次同步失败，请重试", now);
            Map<Long, Result> failures = new HashMap<>();
            for (PackageGroupLineGrant grant : releases) {
                failures.computeIfAbsent(grant.getUserId(), ignored -> new Result())
                        .fail(PackageGroupStore.key(grant), "套餐批次同步失败，请重试");
                grant.setRetryAfter(now + Duration.ofMinutes(5).toMillis());
                store.grants.updateById(grant);
            }
            return new Batch(failures, Map.of());
        }
        for (UserPackageGroup member : members) {
            Result result = batch.binding(member);
            finish(member, result.syncStatus(), result.error(), now);
        }
        return batch;
    }

    private void finish(UserPackageGroup member, String status, String error, long now) {
        member.setSyncStatus(status);
        member.setSyncError(error);
        member.setSyncedTime(now);
        member.setUpdatedTime(now);
        if ("synced".equals(status)) {
            member.setRetryCount(0);
            member.setRetryAfter(null);
        } else {
            int retries = Math.min(7, Objects.requireNonNullElse(member.getRetryCount(), 0) + 1);
            member.setRetryCount(retries);
            member.setRetryAfter(now + Duration.ofMinutes(1L << (retries - 1)).toMillis());
        }
        store.bindings.updateById(member);
    }

    private void markPending(List<UserPackageGroup> members) {
        long now = System.currentTimeMillis();
        for (UserPackageGroup member : members) {
            setPending(member, now);
            store.bindings.updateById(member);
        }
    }

    private static void setPending(UserPackageGroup member, long now) {
        member.setSyncStatus("pending");
        member.setSyncError(null);
        member.setRetryAfter(null);
        member.setRetryCount(0);
        member.setUpdatedTime(now);
    }

    private List<PackageGroupViews.SyncResult> results(List<UserPackageGroup> members, Batch batch) {
        if (members.isEmpty()) return List.of();
        Map<Long, User> owners = byId(users.selectBatchIds(members.stream().map(UserPackageGroup::getUserId).distinct().toList()), User::getId);
        return members.stream().map(member -> {
            User user = owners.get(member.getUserId());
            Result result = batch == null ? new Result() : batch.binding(member);
            return new PackageGroupViews.SyncResult(member.getUserId(), userName(user, member.getUserId()),
                    member.getId(), member.getSyncStatus(), result.count(CREATED), result.count(UPDATED),
                    result.failedLines(), member.getSyncError());
        }).toList();
    }

    private List<PackageGroupLineGrant> pendingReleasesFor(List<UserPackageGroup> members) {
        return pendingReleases(bindingIds(members));
    }

    private List<PackageGroupLineGrant> pendingReleases(Collection<Long> ids) {
        return ids.isEmpty() ? List.of() : store.grants.selectList(pendingReleaseQuery().in("user_package_id", ids));
    }

    private static QueryWrapper<PackageGroupLineGrant> pendingReleaseQuery() {
        return new QueryWrapper<PackageGroupLineGrant>().isNotNull("release_mode").isNull("released_time");
    }

    private static List<Long> bindingIds(List<UserPackageGroup> members) {
        return members.stream().map(UserPackageGroup::getId).toList();
    }

    private List<UserPackageGroup> groupMembers(long id) {
        return store.bindings.selectList(new QueryWrapper<UserPackageGroup>().eq("group_id", id).orderByAsc("id"));
    }

    private List<PackageGroupItem> allItems(long id) {
        return store.items.selectList(new QueryWrapper<PackageGroupItem>().eq("group_id", id).orderByAsc("id"));
    }

    private Map<Long, Long> itemCounts(Collection<Long> groupIds) {
        if (groupIds.isEmpty()) return Map.of();
        return store.items.selectList(new QueryWrapper<PackageGroupItem>().in("group_id", groupIds)).stream()
                .collect(Collectors.groupingBy(PackageGroupItem::getGroupId, Collectors.counting()));
    }

    private PackageGroupViews.Summary summary(PackageGroup group) {
        return summary(group, allItems(group.getId()).size(), groupMembers(group.getId()),
                loadSpeeds(java.util.Collections.singletonList(group.getDefaultSpeedId())), System.currentTimeMillis());
    }

    private static PackageGroupViews.Summary summary(PackageGroup group, int itemCount, List<UserPackageGroup> members,
                                                      Map<Long, SpeedLimit> limits, long now) {
        String speed = speedName(limits, group.getDefaultSpeedId());
        long active = members.stream().filter(m -> PackageGroupStore.active(m, group, now)).count();
        long issues = members.stream().filter(m -> ISSUES.contains(m.getSyncStatus())).count();
        return new PackageGroupViews.Summary(group.getId(), group.getName(), group.getDescription(), group.getDefaultSpeedId(),
                speed, group.getDefaultLineFlow(), group.getDefaultDurationDays(), group.getSortOrder(), group.getStatus(),
                itemCount, members.size(), active, issues, group.getCreatedTime(), group.getUpdatedTime());
    }

    private List<PackageGroupViews.Member> memberViews(List<UserPackageGroup> members) {
        if (members.isEmpty()) return List.of();
        Set<Long> ids = members.stream().map(UserPackageGroup::getGroupId).collect(Collectors.toSet());
        Map<Long, PackageGroup> groups = store.groupsById(ids);
        Map<Long, User> userMap = byId(users.selectBatchIds(members.stream().map(UserPackageGroup::getUserId).distinct().toList()), User::getId);
        Map<Long, Long> counts = itemCounts(ids);
        List<Long> speedIds = new ArrayList<>();
        groups.values().forEach(g -> speedIds.add(g.getDefaultSpeedId()));
        members.forEach(m -> speedIds.add(m.getSpeedId()));
        Map<Long, SpeedLimit> limits = loadSpeeds(speedIds);
        return members.stream().filter(member -> groups.containsKey(member.getGroupId())).map(member -> {
            PackageGroup group = groups.get(member.getGroupId());
            User user = userMap.get(member.getUserId());
            Long speed = member.getSpeedId() == null ? group.getDefaultSpeedId() : member.getSpeedId();
            long flow = member.getLineFlow() == null ? group.getDefaultLineFlow() : member.getLineFlow();
            return new PackageGroupViews.Member(member.getId(), member.getUserId(), userName(user, member.getUserId()),
                    user == null ? 0 : Objects.requireNonNullElse(user.getStatus(), 1), group.getId(), group.getName(),
                    group.getStatus(), counts.getOrDefault(group.getId(), 0L).intValue(), member.getStatus(), member.getExpTime(),
                    member.getSpeedId(), speed, speedName(limits, speed), member.getLineFlow(), flow, member.getSyncStatus(),
                    member.getSyncError(), member.getSyncedTime(), member.getCreatedTime(), member.getUpdatedTime());
        }).toList();
    }

    private Map<Long, SpeedLimit> loadSpeeds(Collection<Long> ids) {
        List<Long> valid = ids.stream().filter(id -> id != null && id > 0).distinct().toList();
        return valid.isEmpty() ? Map.of() : byId(speeds.selectBatchIds(valid), SpeedLimit::getId);
    }

    private static String speedName(Map<Long, SpeedLimit> speeds, Long id) {
        SpeedLimit speed = id == null ? null : speeds.get(id);
        return speed == null ? null : speed.getName();
    }

    private static String userName(User user, long id) {
        return user == null ? "用户#" + id : user.getUser();
    }

    private PackageGroupViews.Item itemView(PackageGroupItem item, Catalog catalog) {
        LineKey line = PackageGroupStore.key(item);
        return new PackageGroupViews.Item(item.getId(), item.getGroupId(), item.getItemType(), line.nodeId(),
                catalog.nodeName(line), catalog.nodeStatus(line), line.landingId(), catalog.landingName(line),
                catalog.label(line), item.getProtocolMode(), PackageGroupReconciler.protocols(item),
                catalog.protocols(line), item.getCreatedTime());
    }

    private record Catalog(Map<LineKey, List<Inbound>> inbounds, Map<Long, Node> nodes, Map<Long, Landing> landings) {
        String nodeName(LineKey key) {
            Node node = nodes.get(key.nodeId());
            return node == null ? "节点#" + key.nodeId() : node.getName();
        }

        int nodeStatus(LineKey key) {
            return nodes.containsKey(key.nodeId()) && WebSocketServer.isNodeOnline(key.nodeId()) ? 1 : 0;
        }

        String landingName(LineKey key) {
            if (key.landingId() == 0) return null;
            Landing landing = landings.get(key.landingId());
            return landing == null ? "落地#" + key.landingId() : landing.getName();
        }

        String label(LineKey key) {
            return nodeName(key) + (key.landingId() == 0 ? " · 直连" : " → " + landingName(key));
        }

        List<String> protocols(LineKey line) {
            return inbounds.getOrDefault(line, List.of()).stream().map(Inbound::getProtocol).distinct().sorted().toList();
        }
    }

    private Catalog catalog() {
        Map<Long, Node> nodeMap = byId(nodes.selectList(new QueryWrapper<>()), Node::getId);
        Map<Long, Landing> landingMap = byId(landings.selectList(new QueryWrapper<>()), Landing::getId);
        Map<LineKey, List<Inbound>> lines = inbounds.selectList(new QueryWrapper<>()).stream()
                .filter(PackageGroupReconciler::enabled).filter(i -> nodeMap.containsKey(i.getNodeId()))
                .filter(i -> i.getLandingId() == null || landingMap.containsKey(i.getLandingId()))
                .collect(Collectors.groupingBy(i -> LineKey.of(i.getNodeId(), i.getLandingId())));
        return new Catalog(lines, nodeMap, landingMap);
    }

    private void populateGroup(PackageGroup group, PackageGroupRequests.Group input) {
        require(input.name() != null && !input.name().isBlank() && input.name().trim().length() <= 100,
                "套餐名称需填写且不超过 100 字");
        group.setName(input.name().trim());
        if (input.description() != null) {
            require(input.description().isNull() || input.description().isTextual(), "套餐描述必须是文本");
            String description = input.description().isNull() ? null : input.description().asText();
            require(description == null || description.length() <= 512, "套餐描述不能超过 512 字");
            group.setDescription(description);
        }
        if (input.defaultSpeedId() != null) {
            Long rule = nullableNumber(input.defaultSpeedId(), "默认限速");
            validateSpeed(rule);
            group.setDefaultSpeedId(rule);
        }
        if (input.defaultLineFlow() != null) {
            nonnegative(input.defaultLineFlow(), "单线路流量");
            group.setDefaultLineFlow(input.defaultLineFlow());
        }
        if (input.defaultDurationDays() != null) {
            nonnegative(input.defaultDurationDays().longValue(), "默认有效天数");
            group.setDefaultDurationDays(input.defaultDurationDays());
        }
        if (input.sortOrder() != null) group.setSortOrder(input.sortOrder());
        if (input.status() != null) group.setStatus(status(input.status()));
        group.setUpdatedTime(System.currentTimeMillis());
    }

    private PackageGroup requireGroup(Long id) {
        PackageGroup group = store.groups.selectById(positive(id, "套餐 ID"));
        require(group != null, "套餐不存在");
        return group;
    }

    private UserPackageGroup requireBinding(Long id, Long groupId, Long userId) {
        UserPackageGroup binding;
        if (id != null) {
            binding = store.bindings.selectById(positive(id, "绑定 ID"));
        } else {
            binding = store.bindings.selectOne(new QueryWrapper<UserPackageGroup>()
                    .eq("group_id", positive(groupId, "套餐 ID")).eq("user_id", positive(userId, "用户 ID")));
        }
        require(binding != null, "套餐绑定不存在");
        return binding;
    }

    private void validateSpeed(Long id) {
        nonnegative(id, "限速模板");
        require(id == null || id == 0 || (id <= Integer.MAX_VALUE && speeds.selectById(id) != null), "限速模板不存在");
    }

    private static String releaseMode(String mode) {
        if (mode == null) return "delete";
        require(mode.equals("delete") || mode.equals("pause"), "无效的线路回收方式");
        return mode;
    }

    private static int status(int value) {
        require(value == 0 || value == 1, "状态只能为 0 或 1");
        return value;
    }

    private static long positive(Long value, String label) {
        require(value != null && value > 0, label + " 必须是正整数");
        return value;
    }

    private static void nonnegative(Long value, String label) {
        require(value == null || value >= 0, label + " 必须是非负整数");
    }

    private static Long nullableNumber(JsonNode node, String label) {
        if (node.isNull()) return null;
        require(node.isIntegralNumber() && node.canConvertToLong(), label + " 必须是整数");
        long value = node.longValue();
        nonnegative(value, label);
        return value;
    }

    private static void require(boolean valid, String message) {
        if (!valid) throw new IllegalArgumentException(message);
    }

    private static <T> Map<Long, T> byId(Collection<T> values, Function<T, Long> id) {
        return values.stream().collect(Collectors.toMap(id, x -> x, (a, b) -> a, LinkedHashMap::new));
    }
}
