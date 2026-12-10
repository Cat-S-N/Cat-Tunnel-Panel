package com.admin.service.packagegroup;

import com.admin.common.utils.AccountLimits;
import com.alibaba.fastjson.JSON;
import com.admin.entity.PackageGroup;
import com.admin.entity.PackageGroupItem;
import com.admin.entity.PackageGroupLineGrant;
import com.admin.entity.UserPackageGroup;
import com.admin.mapper.PackageGroupItemMapper;
import com.admin.mapper.PackageGroupLineGrantMapper;
import com.admin.mapper.PackageGroupMapper;
import com.admin.mapper.UserPackageGroupMapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

@Component
@RequiredArgsConstructor
public class PackageGroupStore {

    static final String MANUAL = "manual";
    static final String PACKAGE = "package";

    final PackageGroupMapper groups;
    final PackageGroupItemMapper items;
    final UserPackageGroupMapper bindings;
    final PackageGroupLineGrantMapper grants;

    public record LineKey(long nodeId, long landingId) {
        public static LineKey of(long nodeId, Long landingId) {
            return new LineKey(nodeId, landingId == null ? 0 : landingId);
        }

        public Long inboundLandingId() {
            return landingId == 0 ? null : landingId;
        }
    }

    static LineKey key(PackageGroupItem item) {
        return new LineKey(item.getNodeId(), item.getLandingId());
    }

    static LineKey key(PackageGroupLineGrant grant) {
        return new LineKey(grant.getNodeId(), grant.getLandingId());
    }

    static boolean active(UserPackageGroup binding, PackageGroup group, long now) {
        return group != null && Integer.valueOf(1).equals(group.getStatus())
                && Integer.valueOf(1).equals(binding.getStatus())
                && !AccountLimits.expired(binding.getExpTime(), now);
    }

    List<PackageGroupItem> lineItems(Collection<Long> groupIds) {
        if (groupIds.isEmpty()) return List.of();
        return items.selectList(new QueryWrapper<PackageGroupItem>().in("group_id", groupIds)
                .eq("item_type", "line").orderByAsc("id"));
    }

    Map<Long, PackageGroup> groupsById(Collection<Long> ids) {
        if (ids.isEmpty()) return Map.of();
        return groups.selectBatchIds(ids).stream().collect(Collectors.toMap(PackageGroup::getId, x -> x));
    }

    List<UserPackageGroup> userBindings(Collection<Long> userIds) {
        if (userIds.isEmpty()) return List.of();
        return bindings.selectList(new QueryWrapper<UserPackageGroup>().in("user_id", userIds).orderByAsc("id"));
    }

    List<PackageGroupLineGrant> userGrants(Collection<Long> userIds) {
        if (userIds.isEmpty()) return List.of();
        return grants.selectList(new QueryWrapper<PackageGroupLineGrant>().in("user_id", userIds));
    }

    public synchronized void recordManual(long userId, LineKey line, Collection<Long> inboundIds,
                                          Collection<Long> existingAssignments) {
        List<PackageGroupLineGrant> sources = grants.selectList(lineGrants(userId, line));
        PackageGroupLineGrant manual = sources.stream().filter(x -> MANUAL.equals(x.getSourceType())).findFirst().orElse(null);
        Set<Long> protectedIds = new TreeSet<>(inboundIds);
        if (sources.isEmpty()) {
            protectedIds.addAll(existingAssignments);
        } else if (manual != null) {
            protectedIds.addAll(manualInbounds(manual));
        }
        if (manual == null) manual = insertGrant(userId, line, MANUAL, 0);
        manual.setProtocolsJson(JSON.toJSONString(protectedIds));
        grants.updateById(manual);
    }

    public synchronized void removeManualProtocol(long userId, LineKey line, long inboundId) {
        PackageGroupLineGrant manual = grants.selectOne(lineGrants(userId, line).eq("source_type", MANUAL));
        if (manual == null) return;
        Set<Long> remaining = new TreeSet<>(manualInbounds(manual));
        if (!remaining.remove(inboundId)) return;
        if (remaining.isEmpty()) {
            grants.deleteById(manual.getId());
        } else {
            manual.setProtocolsJson(JSON.toJSONString(remaining));
            grants.updateById(manual);
        }
    }

    static List<Long> manualInbounds(PackageGroupLineGrant manual) {
        return manual.getProtocolsJson() == null ? List.of() : JSON.parseArray(manual.getProtocolsJson(), Long.class);
    }

    PackageGroupLineGrant insertGrant(long userId, LineKey line, String source, long bindingId) {
        PackageGroupLineGrant grant = new PackageGroupLineGrant();
        grant.setUserId(userId);
        grant.setNodeId(line.nodeId());
        grant.setLandingId(line.landingId());
        grant.setSourceType(source);
        grant.setUserPackageId(bindingId);
        grant.setCreatedTime(System.currentTimeMillis());
        grants.insert(grant);
        return grant;
    }

    private QueryWrapper<PackageGroupLineGrant> lineGrants(long userId, LineKey line) {
        return new QueryWrapper<PackageGroupLineGrant>().eq("user_id", userId)
                .eq("node_id", line.nodeId()).eq("landing_id", line.landingId());
    }

    public synchronized void deleteUser(long userId) {
        grants.delete(new QueryWrapper<PackageGroupLineGrant>().eq("user_id", userId));
        bindings.delete(new QueryWrapper<UserPackageGroup>().eq("user_id", userId));
    }

    public synchronized void deleteNode(long nodeId) {
        items.delete(new QueryWrapper<PackageGroupItem>().eq("node_id", nodeId).eq("item_type", "line"));
        grants.delete(new QueryWrapper<PackageGroupLineGrant>().eq("node_id", nodeId));
    }

    public synchronized void deleteLanding(long landingId) {
        items.delete(new QueryWrapper<PackageGroupItem>().eq("landing_id", landingId).eq("item_type", "line"));
        grants.delete(new QueryWrapper<PackageGroupLineGrant>().eq("landing_id", landingId));
    }

    public synchronized void deleteInbounds(long nodeId, boolean relay, Long landingId) {
        QueryWrapper<PackageGroupItem> target = new QueryWrapper<PackageGroupItem>()
                .eq("node_id", nodeId).eq("item_type", "line");
        QueryWrapper<PackageGroupLineGrant> sources = new QueryWrapper<PackageGroupLineGrant>().eq("node_id", nodeId);
        if (relay && landingId == null) {
            target.gt("landing_id", 0);
            sources.gt("landing_id", 0);
        } else {
            long key = relay ? landingId : 0;
            target.eq("landing_id", key);
            sources.eq("landing_id", key);
        }
        items.delete(target);
        grants.delete(sources);
    }

    public synchronized void clearLine(long userId, long nodeId, Long landingId) {
        grants.delete(lineGrants(userId, LineKey.of(nodeId, landingId)));
    }

    void stageRelease(Collection<Long> bindingIds, LineKey line, String mode, boolean scheduled) {
        if (bindingIds.isEmpty()) return;
        grants.update(null, new UpdateWrapper<PackageGroupLineGrant>()
                .in("user_package_id", bindingIds).eq("source_type", PACKAGE)
                .eq(line != null, "node_id", line == null ? null : line.nodeId())
                .eq(line != null, "landing_id", line == null ? null : line.landingId())
                .isNull("released_time")
                .set("release_mode", mode)
                .set("retry_after", scheduled ? System.currentTimeMillis() : null));
    }

    public record SubscriptionGroup(long bindingId, long groupId, String groupName, int status,
                                    Long expTime, String syncStatus, String syncError) {}

    public record LineSources(List<String> grantedByPackages, boolean hasManualGrant, String packageBlockedReason, boolean activePackage) {
        public void addTo(Map<String, Object> output, boolean includeBlockedReason) {
            output.put("grantedByPackages", grantedByPackages);
            output.put("hasManualGrant", hasManualGrant);
            if (includeBlockedReason) output.put("packageBlockedReason", packageBlockedReason);
        }
    }

    public record SourceView(Map<Long, List<SubscriptionGroup>> groups, Map<Long, Map<LineKey, LineSources>> lines) {
        public LineSources line(long userId, long nodeId, Long landingId) {
            return lines.getOrDefault(userId, Map.of()).getOrDefault(LineKey.of(nodeId, landingId),
                    new LineSources(List.of(), true, null, false));
        }
    }

    /** 共享线路仍有有效套餐或手工来源时，不报告套餐阻断。 */
    public SourceView sources(Collection<Long> userIds, long now) {
        List<UserPackageGroup> members = userBindings(userIds);
        Map<Long, UserPackageGroup> byId = members.stream()
                .collect(Collectors.toMap(UserPackageGroup::getId, x -> x));
        Set<Long> groupIds = members.stream().map(UserPackageGroup::getGroupId).collect(Collectors.toSet());
        Map<Long, PackageGroup> packages = groupsById(groupIds);
        Map<Long, List<SubscriptionGroup>> subscriptions = new HashMap<>();
        Map<Long, Map<LineKey, SourceFlags>> flags = new HashMap<>();
        for (UserPackageGroup member : members) {
            PackageGroup group = packages.get(member.getGroupId());
            if (group == null) continue;
            subscriptions.computeIfAbsent(member.getUserId(), ignored -> new ArrayList<>()).add(
                    new SubscriptionGroup(member.getId(), group.getId(), group.getName(),
                            active(member, group, now) ? 1 : 0, member.getExpTime(), member.getSyncStatus(), member.getSyncError()));
        }
        for (PackageGroupLineGrant grant : userGrants(userIds)) {
            SourceFlags line = flags.computeIfAbsent(grant.getUserId(), ignored -> new LinkedHashMap<>())
                    .computeIfAbsent(key(grant), ignored -> new SourceFlags());
            if (MANUAL.equals(grant.getSourceType())) {
                line.manual = true;
                continue;
            }
            UserPackageGroup member = byId.get(grant.getUserPackageId());
            PackageGroup group = member == null ? null : packages.get(member.getGroupId());
            if (group != null && grant.getReleaseMode() == null) {
                line.names.add(group.getName());
                line.active |= active(member, group, now);
                line.expired |= AccountLimits.expired(member.getExpTime(), now);
            }
        }
        Map<Long, Map<LineKey, LineSources>> result = new HashMap<>();
        flags.forEach((uid, values) -> {
            Map<LineKey, LineSources> lines = new HashMap<>();
            values.forEach((key, flag) -> lines.put(key, flag.result()));
            result.put(uid, lines);
        });
        return new SourceView(subscriptions, result);
    }

    /** 单协议回收时核对当前生效的协议子集，避免删掉套餐仍在用的凭据。 */
    public List<String> activePackageProtocolNames(long userId, LineKey line, String protocol, long now) {
        Set<Long> sourceIds = grants.selectList(lineGrants(userId, line).eq("source_type", PACKAGE)
                .isNull("release_mode")).stream().map(PackageGroupLineGrant::getUserPackageId).collect(Collectors.toSet());
        if (sourceIds.isEmpty()) return List.of();
        List<UserPackageGroup> members = bindings.selectBatchIds(sourceIds);
        Set<Long> groupIds = members.stream().map(UserPackageGroup::getGroupId).collect(Collectors.toSet());
        Map<Long, PackageGroup> packages = groupsById(groupIds);
        Set<Long> matchingGroups = lineItems(groupIds).stream().filter(item -> key(item).equals(line))
                .filter(item -> "all".equals(item.getProtocolMode()) || PackageGroupReconciler.protocols(item).contains(protocol))
                .map(PackageGroupItem::getGroupId).collect(Collectors.toSet());
        return members.stream().filter(member -> matchingGroups.contains(member.getGroupId()))
                .filter(member -> active(member, packages.get(member.getGroupId()), now))
                .map(member -> packages.get(member.getGroupId()).getName()).distinct().sorted().toList();
    }

    public boolean ownsProtocol(long userId, LineKey line, long inboundId) {
        List<PackageGroupLineGrant> sources = grants.selectList(lineGrants(userId, line));
        return sources.stream().anyMatch(x -> PACKAGE.equals(x.getSourceType()))
                && sources.stream().filter(x -> MANUAL.equals(x.getSourceType()))
                    .noneMatch(x -> manualInbounds(x).contains(inboundId));
    }

    private static class SourceFlags {
        final Set<String> names = new TreeSet<>();
        boolean manual;
        boolean active;
        boolean expired;

        LineSources result() {
            String reason = active || manual ? null : (expired ? "package_expired" : "package_disabled");
            return new LineSources(List.copyOf(names), manual, reason, active);
        }
    }
}
