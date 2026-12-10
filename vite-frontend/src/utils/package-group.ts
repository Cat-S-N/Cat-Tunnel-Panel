import type {
  AvailablePackageLine,
  PackageGroupCreatePayload,
  PackageGroupItemInput,
  PackageGroupUpdatePayload,
  PackageProtocolMode,
  PackageSyncStatus,
} from "@/types/package-group";

export interface PackageLineDraft {
  protocolMode: PackageProtocolMode;
  protocols: string[];
}

export interface PackageGroupFormState {
  id?: number;
  name: string;
  description: string;
  defaultSpeedId: number | null;
  defaultLineFlow: number;
  defaultDurationDays: number;
  sortOrder: number;
  status: number;
  syncMembers: boolean;
}

const DAY_MS = 24 * 60 * 60 * 1000;

/** 归一化线路唯一键：landingId 为空或 <= 0 统一视为 0（直连线路）。 */
export function packageLineKey(nodeId: number | string, landingId?: number | string | null): string {
  const normalizedLanding = landingId == null || Number(landingId) <= 0 ? 0 : Number(landingId);
  return `${Number(nodeId)}|${normalizedLanding}`;
}

/** 按本地时区格式化 YYYY-MM-DD，避免 toISOString 在东八区回退一天。 */
export function formatLocalIsoDate(input: Date | number | null | undefined): string {
  if (input == null) return "";
  if (typeof input === "number" && input <= 0) return "";
  const d = input instanceof Date ? input : new Date(input);
  if (Number.isNaN(d.getTime())) return "";
  const pad = (n: number) => String(n).padStart(2, "0");
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
}

/** 将 YYYY-MM-DD 转为当日 23:59:59 本地时间戳；留空返回 0（永久）。 */
export function endOfDayTimestampFromIso(isoDate: string | null | undefined): number {
  if (!isoDate || !isoDate.trim()) return 0;
  const parts = isoDate.trim().split("-").map(Number);
  if (parts.length !== 3 || parts.some((n) => !Number.isFinite(n))) return 0;
  const [year, month, day] = parts;
  const d = new Date(year, month - 1, day, 23, 59, 59, 0);
  if (Number.isNaN(d.getTime())) return 0;
  return d.getTime();
}

export function countPackageSyncIssues(results?: { syncStatus: string }[]): number {
  return results?.filter(({ syncStatus }) => syncStatus === "partial" || syncStatus === "failed").length ?? 0;
}

/** 分配时由服务端计算默认到期；显式留空表示永久。 */
export function packageAssignmentExpiry(isoDate: string | null, useDefault: boolean): number | null {
  return useDefault ? null : endOfDayTimestampFromIso(isoDate);
}

/** 只提交改过的日期和启停，避免改额度时重算到期，或续费时把到期暂停写回。 */
export function packageBindingTermPatch(
  original: { expTime: number | null; status: number },
  isoDate: string | null,
  status: number,
): { expTime?: number; status?: number } {
  const expiryChanged = formatLocalIsoDate(original.expTime) !== (isoDate ?? "");
  return {
    ...(expiryChanged ? { expTime: endOfDayTimestampFromIso(isoDate) } : {}),
    ...(status !== original.status ? { status } : {}),
  };
}

/** 按套餐默认有效天数计算预填的本地 ISO 日期；<= 0 时返回 null（永久）。 */
export function computeDefaultExpIsoDate(
  defaultDurationDays?: number | null,
  baseDate: Date = new Date(),
): string | null {
  const days = Number(defaultDurationDays ?? 0);
  if (!Number.isFinite(days) || days <= 0) return null;
  const target = new Date(
    baseDate.getFullYear(),
    baseDate.getMonth(),
    baseDate.getDate() + Math.floor(days),
    23,
    59,
    59,
    0,
  );
  return formatLocalIsoDate(target) || null;
}

/** 按套餐默认有效天数计算当日 23:59:59 到期时间戳；<= 0 返回 0（永久）。 */
export function computeDefaultExpTime(
  defaultDurationDays?: number | null,
  baseDate: Date = new Date(),
): number {
  const iso = computeDefaultExpIsoDate(defaultDurationDays, baseDate);
  return iso ? endOfDayTimestampFromIso(iso) : 0;
}

/** 在给定基准时间（或当前时间）上顺延指定天数，返回当日 23:59:59 本地 ISO 日期。 */
export function addDaysToExpIsoDate(
  currentExpTime: number | null | undefined,
  days: number,
  now: Date = new Date(),
): string {
  const baseMs = currentExpTime && currentExpTime > now.getTime() ? currentExpTime : now.getTime();
  const base = new Date(baseMs);
  const target = new Date(
    base.getFullYear(),
    base.getMonth(),
    base.getDate() + Math.floor(days),
    23,
    59,
    59,
    0,
  );
  return formatLocalIsoDate(target);
}

export function formatPackageExpTime(expTime?: number | null): string {
  if (!expTime || expTime <= 0) return "永久";
  const iso = formatLocalIsoDate(expTime);
  return iso || "-";
}

export function formatPackageDateTime(timestamp?: number | null): string {
  if (!timestamp || timestamp <= 0) return "-";
  const d = new Date(timestamp);
  if (Number.isNaN(d.getTime())) return "-";
  const pad = (n: number) => String(n).padStart(2, "0");
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
}

export interface PackageExpiryMeta {
  isDisabled: boolean;
  isExpired: boolean;
  isExpiringSoon: boolean;
  leftDays: number | null;
  color: "success" | "warning" | "danger" | "default";
  label: string;
}

export function getPackageExpiryMeta(
  expTime?: number | null,
  status: number = 1,
  now: number = Date.now(),
  groupStatus: number = 1,
): PackageExpiryMeta {
  const hasExp = Boolean(expTime && expTime > 0);
  const leftMs = hasExp ? Number(expTime) - now : null;
  const isExpired = leftMs !== null && leftMs <= 0;
  const leftDays = leftMs !== null ? Math.ceil(leftMs / DAY_MS) : null;
  const isExpiringSoon = leftDays !== null && leftDays > 0 && leftDays <= 7;
  const isDisabled = status !== 1 || groupStatus !== 1;

  if (groupStatus !== 1) {
    return { isDisabled: true, isExpired, isExpiringSoon, leftDays, color: "default", label: "套餐已停用" };
  }
  if (isExpired) {
    return { isDisabled, isExpired: true, isExpiringSoon: false, leftDays: 0, color: "danger", label: "已到期" };
  }
  if (status !== 1) {
    return { isDisabled: true, isExpired: false, isExpiringSoon, leftDays, color: "default", label: "已停用" };
  }
  if (isExpiringSoon && leftDays !== null) {
    return { isDisabled: false, isExpired: false, isExpiringSoon: true, leftDays, color: "warning", label: `剩 ${leftDays} 天` };
  }
  return { isDisabled: false, isExpired: false, isExpiringSoon: false, leftDays, color: "success", label: hasExp ? "有效" : "永久有效" };
}

export interface SyncStatusMeta {
  status: PackageSyncStatus;
  label: string;
  color: "success" | "warning" | "danger" | "primary" | "default";
  needsAttention: boolean;
}

export function getSyncStatusMeta(syncStatus?: string | null): SyncStatusMeta {
  switch (syncStatus) {
    case "synced":
      return { status: "synced", label: "已同步", color: "success", needsAttention: false };
    case "syncing":
      return { status: "syncing", label: "同步中", color: "primary", needsAttention: false };
    case "pending":
      return { status: "pending", label: "待同步", color: "default", needsAttention: false };
    case "partial":
      return { status: "partial", label: "部分异常", color: "warning", needsAttention: true };
    case "failed":
      return { status: "failed", label: "同步失败", color: "danger", needsAttention: true };
    default:
      return { status: "pending", label: "待同步", color: "default", needsAttention: false };
  }
}

export function formatProtocolLabel(protocol: string): string {
  const lower = String(protocol || "").toLowerCase();
  if (lower === "vless") return "VLESS";
  if (lower === "trojan") return "Trojan";
  if (lower === "vmess") return "VMess";
  if (lower === "vmess-ws") return "VMess-WS";
  if (lower === "hysteria2") return "Hysteria2";
  if (lower === "tuic") return "TUIC";
  if (lower === "anytls") return "AnyTLS";
  if (lower === "shadowsocks") return "SS-2022";
  if (lower === "socks") return "SOCKS5";
  if (lower === "http") return "HTTP";
  if (lower === "https") return "HTTPS";
  return protocol.toUpperCase();
}

export function buildPackageGroupFormPayload(
  form: PackageGroupFormState,
  isEdit: boolean,
): PackageGroupCreatePayload | PackageGroupUpdatePayload {
  const base: PackageGroupCreatePayload = {
    name: form.name.trim(),
    description: form.description.trim() ? form.description.trim() : null,
    defaultSpeedId: form.defaultSpeedId && form.defaultSpeedId > 0 ? form.defaultSpeedId : null,
    defaultLineFlow: Math.max(0, Math.floor(Number(form.defaultLineFlow) || 0)),
    defaultDurationDays: Math.max(0, Math.floor(Number(form.defaultDurationDays) || 0)),
    sortOrder: Math.floor(Number(form.sortOrder) || 0),
    status: form.status === 0 ? 0 : 1,
  };
  if (isEdit && form.id != null) {
    return {
      ...base,
      id: form.id,
      syncMembers: form.syncMembers,
    };
  }
  return base;
}

/**
 * 构建 `/package-group/items/save` 的 items 载荷，并同时校验指定协议模式下是否至少选了 1 个协议。
 */
export function buildPackageGroupItemsPayload(
  selectedKeys: string[],
  drafts: Record<string, PackageLineDraft>,
  availableLines: AvailablePackageLine[],
): { items: PackageGroupItemInput[]; invalidLabels: string[] } {
  const lineMap = new Map(
    availableLines.map((line) => [packageLineKey(line.nodeId, line.landingId), line]),
  );
  const seen = new Set<string>();
  const items: PackageGroupItemInput[] = [];
  const invalidLabels: string[] = [];

  for (const rawKey of selectedKeys) {
    if (seen.has(rawKey)) continue;
    seen.add(rawKey);

    const matchedLine = lineMap.get(rawKey);
    const [nodePart, landingPart] = rawKey.split("|");
    const nodeId = matchedLine ? matchedLine.nodeId : Number(nodePart);
    const landingId = matchedLine
      ? (matchedLine.landingId > 0 ? matchedLine.landingId : 0)
      : (Number(landingPart) > 0 ? Number(landingPart) : 0);

    if (!Number.isFinite(nodeId) || nodeId <= 0) continue;

    const draft = drafts[rawKey];
    const protocolMode: PackageProtocolMode = draft?.protocolMode === "selected" ? "selected" : "all";
    const availableSet = matchedLine ? new Set(matchedLine.protocols) : null;
    const rawProtocols = Array.isArray(draft?.protocols) ? draft.protocols : [];
    const normalizedProtocols = Array.from(
      new Set(
        rawProtocols
          .map((p) => String(p).trim())
          .filter((p) => p.length > 0 && (!availableSet || availableSet.size === 0 || availableSet.has(p))),
      ),
    );

    if (protocolMode === "selected" && normalizedProtocols.length === 0) {
      invalidLabels.push(matchedLine?.lineLabel || `节点 #${nodeId}`);
    }

    const item: PackageGroupItemInput = {
      itemType: "line",
      nodeId,
      landingId,
      protocolMode,
    };
    if (protocolMode === "selected") {
      item.protocols = normalizedProtocols;
    }
    items.push(item);
  }

  return { items, invalidLabels };
}

/** 计算与原套餐线路相比被移除的线路数量（用于决定是否提示回收模式）。 */
export function countRemovedPackageItems(
  originalItems: Array<{ nodeId: number; landingId?: number | null }>,
  nextKeys: string[],
): number {
  const nextSet = new Set(nextKeys);
  let removed = 0;
  for (const item of originalItems) {
    const key = packageLineKey(item.nodeId, item.landingId);
    if (!nextSet.has(key)) removed += 1;
  }
  return removed;
}

/** 管理员/节点管理员手工删停套餐授予线路时的醒目确认提示。 */
export function getLinePackageGrantWarning(
  grantedByPackages?: string[] | null,
  actionLabel: string = "操作",
): string {
  if (!Array.isArray(grantedByPackages) || grantedByPackages.length === 0) return "";
  const names = grantedByPackages.map((n) => `「${n}」`).join("、");
  return `\n\n⚠️ 注意：该线路来源于套餐 ${names}。手工${actionLabel}可能导致与套餐状态不一致，建议优先在「套餐小组」中调整成员或套餐线路。`;
}
