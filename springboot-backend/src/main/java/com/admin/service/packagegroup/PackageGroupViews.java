package com.admin.service.packagegroup;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

public final class PackageGroupViews {
    private PackageGroupViews() {}

    public record Summary(long id, String name, String description, Long defaultSpeedId, String defaultSpeedName,
                          long defaultLineFlow, int defaultDurationDays, int sortOrder, int status, int itemCount,
                          int memberCount, long activeMemberCount, long syncIssueCount, long createdTime,
                          long updatedTime) {}

    public record Item(long id, long groupId, String itemType, long nodeId, String nodeName, int nodeStatus,
                       long landingId, String landingName, String lineLabel, String protocolMode,
                       List<String> protocols, List<String> availableProtocols, long createdTime) {}

    public record Member(long id, long userId, String userName, int userStatus, long groupId, String groupName,
                         int groupStatus, int itemCount, int status, Long expTime, Long speedId, Long effectiveSpeedId,
                         String effectiveSpeedName, Long lineFlow, long effectiveLineFlow, String syncStatus,
                         String syncError, Long syncedTime, long createdTime, long updatedTime) {}

    public record Detail(Summary group, List<Item> items, List<Member> members) {}

    public record AvailableLine(long nodeId, String nodeName, int nodeStatus, long landingId, String landingName,
                                String lineType, String lineLabel, List<String> protocols, int inboundCount,
                                int usedPortCount, int availablePortCount) {}

    public record Update(Summary group, boolean syncTriggered, int affectedMembers) {}

    public record Delete(long deletedId, int unassignedUsers, long failedUsers) {}

    public record ItemsSaved(long groupId, int itemCount, boolean syncTriggered, int affectedMembers, boolean async) {}

    public record SyncResult(long userId, String userName, long bindingId, String syncStatus, int createdLines,
                             int updatedLines, int failedLines, String error) {}

    public record Assign(long groupId, boolean async, List<SyncResult> results) {}

    public record Unassign(long groupId, long userId, int releasedLines, int keptSharedLines, int failedLines,
                           String error) {}

    public record Badge(long bindingId, long groupId, String groupName, int groupStatus, int status,
                        Long expTime, String syncStatus) {}

    public record Sync(int triggeredCount, boolean async,
                       @JsonInclude(JsonInclude.Include.NON_NULL) List<SyncResult> results) {}
}
