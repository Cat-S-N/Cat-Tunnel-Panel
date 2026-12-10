import type { PackageBlockedReason } from "@/types/package-group";

export const subscriptionLineKey = (line: { nodeId: number | string; landingId?: number | string | null }) =>
  `${line.nodeId}|${line.landingId == null || Number(line.landingId) === 0 ? 0 : line.landingId}`;

export const getPackageBlockedReasonLabel = (
  packageBlockedReason?: PackageBlockedReason | string | null,
): string | null => {
  if (packageBlockedReason === "package_expired") {
    return "所属套餐已到期，线路已自动暂停。";
  }
  if (packageBlockedReason === "package_disabled") {
    return "所属套餐已停用，线路已自动暂停。";
  }
  return null;
};

/**
 * 统一解析逐线路聚合订阅排除原因；当后端附带 packageBlockedReason 时优先给出套餐原因说明。
 */
export const getSubscriptionDiagnosticReasonLabel = (
  reason: string | null | undefined,
  packageBlockedReason?: PackageBlockedReason | string | null,
): string => {
  const pkgLabel = getPackageBlockedReasonLabel(packageBlockedReason ?? reason);
  if (pkgLabel) return pkgLabel;

  switch (reason) {
    case "account_expired":
      return "账号已到期。";
    case "account_disabled":
      return "账号已停用。";
    case "account_quota":
      return "账号总流量已用完。";
    case "line_expired":
      return "线路已到期。";
    case "line_quota":
      return "线路流量额度已用完。";
    case "line_stopped":
      return "线路已停用。";
    case "no_active_assignment":
      return "没有启用的协议分配。";
    default:
      return "没有可输出到通用聚合订阅的协议。";
  }
};

/** Merge backend diagnostics with legacy active lines, showing each line once. */
export const mergeSubscriptionLineDiagnostics = (lines: any[], diagnostics: any[] | null) => {
  const rows = (diagnostics || []).map((diagnostic) => ({ ...diagnostic, diagnosticAvailable: true }));
  const byKey = new Map(rows.map((row) => [subscriptionLineKey(row), row]));
  for (const line of lines || []) {
    const key = subscriptionLineKey(line);
    const existing = byKey.get(key);
    if (!existing) {
      const row = { ...line, includedByAggregate: null, excludeReason: null, diagnosticAvailable: false };
      rows.push(row);
      byKey.set(key, row);
    } else {
      // 保留套餐来源等可选元数据：诊断项缺省时回退读取活跃线路项，兼容不同版本后端
      if (!Array.isArray(existing.grantedByPackages) && Array.isArray(line.grantedByPackages)) {
        existing.grantedByPackages = line.grantedByPackages;
      }
      if (existing.hasManualGrant === undefined && line.hasManualGrant !== undefined) {
        existing.hasManualGrant = line.hasManualGrant;
      }
      if (existing.packageBlockedReason === undefined && line.packageBlockedReason !== undefined) {
        existing.packageBlockedReason = line.packageBlockedReason;
      }
    }
  }
  return rows;
};
