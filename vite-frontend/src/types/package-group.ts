export type PackageGroupItemType = "line" | "tunnel";
export type PackageProtocolMode = "all" | "selected";
export type PackageSyncStatus = "pending" | "syncing" | "synced" | "partial" | "failed";
export type PackageReleaseMode = "delete" | "pause";
export type PackageBlockedReason = "package_expired" | "package_disabled" | null;

export interface PackageGroupSummary {
  id: number;
  name: string;
  description: string | null;
  defaultSpeedId: number | null;
  defaultSpeedName: string | null;
  defaultLineFlow: number; // GB, 0 = 不单独限
  defaultDurationDays: number; // 天, 0 = 永久
  sortOrder: number;
  status: number; // 1=启用, 0=停用
  itemCount: number;
  memberCount: number;
  activeMemberCount: number;
  syncIssueCount: number; // sync_status in ('partial', 'failed') 的成员数
  createdTime: number;
  updatedTime: number;
}

export interface PackageGroupItemDto {
  id: number;
  groupId: number;
  itemType: PackageGroupItemType;
  nodeId: number;
  nodeName: string;
  nodeStatus: number; // 1=在线, 0=离线
  landingId: number; // 0=直连, >0=中转
  landingName: string | null;
  lineLabel: string;
  protocolMode: PackageProtocolMode;
  protocols: string[];
  availableProtocols: string[];
  createdTime: number;
}

export interface PackageGroupMemberDto {
  id: number;
  userId: number;
  userName: string;
  userStatus: number;
  groupId: number;
  groupName?: string;
  groupStatus?: number;
  itemCount?: number;
  status: number; // 1=正常, 0=停用/到期暂停
  expTime: number | null; // ms, null/0=永久
  speedId: number | null; // 覆盖值, null=继承套餐默认
  effectiveSpeedId: number | null;
  effectiveSpeedName: string | null;
  lineFlow: number | null; // 覆盖值(GB), null=继承套餐默认
  effectiveLineFlow: number;
  syncStatus: PackageSyncStatus;
  syncError: string | null;
  syncedTime: number | null;
  createdTime: number;
  updatedTime: number;
}

export interface PackageGroupDetail {
  group: PackageGroupSummary;
  items: PackageGroupItemDto[];
  members: PackageGroupMemberDto[];
}

export interface AvailablePackageLine {
  nodeId: number;
  nodeName: string;
  nodeStatus: number; // 1=在线, 0=离线
  landingId: number; // 0=直连, >0=落地ID
  landingName: string | null;
  lineType: "direct" | "relay";
  lineLabel: string;
  protocols: string[];
  inboundCount: number;
  usedPortCount: number;
  availablePortCount: number;
}

export interface PackageGroupListParams {
  keyword?: string;
  status?: number | null;
}

export interface PackageGroupCreatePayload {
  name: string;
  description?: string | null;
  defaultSpeedId?: number | null;
  defaultLineFlow?: number;
  defaultDurationDays?: number;
  sortOrder?: number;
  status?: number;
}

export interface PackageGroupUpdatePayload extends PackageGroupCreatePayload {
  id: number;
  syncMembers?: boolean;
}

export interface PackageGroupUpdateResponse {
  group: PackageGroupSummary;
  syncTriggered: boolean;
  affectedMembers: number;
}

export interface PackageGroupDeleteResponse {
  deletedId: number;
  unassignedUsers: number;
  failedUsers: number;
}

export interface PackageGroupItemInput {
  itemType?: "line";
  nodeId: number;
  landingId: number;
  protocolMode: PackageProtocolMode;
  protocols?: string[];
}

export interface PackageGroupItemsSavePayload {
  groupId: number;
  items: PackageGroupItemInput[];
  syncMembers?: boolean;
  releaseMode?: PackageReleaseMode;
}

export interface PackageGroupItemsSaveResponse {
  groupId: number;
  itemCount: number;
  syncTriggered: boolean;
  affectedMembers: number;
  async: boolean;
}

export interface AssignUsersToPackageGroupPayload {
  groupId: number;
  userIds: number[];
  expTime?: number | null;
  speedId?: number | null;
  lineFlow?: number | null;
}

export interface AssignUserSyncResult {
  userId: number;
  userName: string;
  bindingId: number;
  syncStatus: PackageSyncStatus;
  createdLines: number;
  updatedLines: number;
  failedLines: number;
  error: string | null;
}

export interface AssignUsersToPackageGroupResponse {
  groupId: number;
  async: boolean;
  results: AssignUserSyncResult[];
}

export interface UnassignUserFromPackageGroupPayload {
  groupId: number;
  userId: number;
  releaseMode?: PackageReleaseMode;
}

export interface UnassignUserFromPackageGroupResponse {
  groupId: number;
  userId: number;
  releasedLines: number;
  keptSharedLines: number;
  failedLines: number;
  error: string | null;
}

export interface UpdateUserPackageBindingPayload {
  id?: number;
  groupId?: number;
  userId?: number;
  status?: number;
  expTime?: number | null;
  speedId?: number | null;
  lineFlow?: number | null;
}

export interface UserPackageBadge {
  bindingId: number;
  groupId: number;
  groupName: string;
  groupStatus: number;
  status: number;
  expTime: number | null;
  syncStatus: PackageSyncStatus;
}

export interface SyncPackageGroupPayload {
  groupId?: number;
  userId?: number;
  bindingId?: number;
  onlyFailed?: boolean;
}

export interface SyncPackageGroupResponse {
  triggeredCount: number;
  async: boolean;
  results?: AssignUserSyncResult[];
}

// 既有接口向后兼容扩展类型

export interface UserSubscriptionPackageGroup {
  bindingId: number;
  groupId: number;
  groupName: string;
  status: number; // 1=正常, 0=停用/到期
  expTime: number | null;
  syncStatus: string;
  syncError: string | null;
}

export interface SubscriptionLineGrantFields {
  grantedByPackages?: string[];
  hasManualGrant?: boolean;
  packageBlockedReason?: PackageBlockedReason;
}

export interface SubscriptionLineItem extends SubscriptionLineGrantFields {
  nodeId: number;
  nodeName: string;
  landingId?: number | null;
  landingName?: string | null;
  type?: string;
  subToken?: string;
  protocolCount?: number;
  flow?: number;
  quotaGb?: number;
  lineExpTime?: number | null;
  lineStatus?: number;
  protocols?: any[];
  [key: string]: any;
}

export interface SubscriptionLineDiagnosticItem extends SubscriptionLineGrantFields {
  nodeId: number;
  nodeName?: string;
  landingId?: number | null;
  landingName?: string | null;
  includedByAggregate: boolean | null;
  excludeReason: string | null;
  recoveryHint?: string | null;
  diagnosticAvailable?: boolean;
  [key: string]: any;
}

export interface UserLinesPayload {
  lines?: SubscriptionLineItem[];
  lineDiagnostics?: SubscriptionLineDiagnosticItem[];
  socksNodes?: any[];
  allSubToken?: string;
  quantumultXEnabled?: boolean;
  packageGroups?: UserSubscriptionPackageGroup[];
}

export interface NodeUserLineItem {
  userId: number;
  userName: string;
  nodeId: number;
  landingId?: number | null;
  subToken?: string;
  protocolCount?: number;
  flow?: number;
  quotaGb?: number;
  lineExpTime?: number | null;
  lineStatus?: number;
  protocols?: any[];
  socksNodes?: any[];
  grantedByPackages?: string[];
  hasManualGrant?: boolean;
  [key: string]: any;
}
