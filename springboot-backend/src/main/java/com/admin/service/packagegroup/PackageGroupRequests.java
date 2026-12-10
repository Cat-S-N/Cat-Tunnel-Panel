package com.admin.service.packagegroup;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;

public final class PackageGroupRequests {
    private PackageGroupRequests() {}

    public record Filter(String keyword, Integer status) {}
    public record Id(Long id) {}
    public record UserId(Long userId) {}
    public record Badges(List<Long> userIds) {}
    public record Group(Long id, String name, JsonNode description, JsonNode defaultSpeedId, Long defaultLineFlow,
                        Integer defaultDurationDays, Integer sortOrder, Integer status, Boolean syncMembers) {}
    public record Delete(Long id, String releaseMode) {}
    public record Unassign(Long groupId, Long userId, String releaseMode) {}
    public record Item(String itemType, Long nodeId, Long landingId, String protocolMode, List<String> protocols) {}
    public record Items(Long groupId, List<Item> items, Boolean syncMembers, String releaseMode) {}
    public record Assign(Long groupId, List<Long> userIds, Long expTime, Long speedId, Long lineFlow) {}
    public record Binding(Long id, Long groupId, Long userId, Integer status, JsonNode expTime,
                          JsonNode speedId, JsonNode lineFlow) {}
    public record Sync(Long groupId, Long userId, Long bindingId, Boolean onlyFailed) {}
}
