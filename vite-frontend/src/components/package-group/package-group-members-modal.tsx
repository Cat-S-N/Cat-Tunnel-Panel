import { useEffect, useMemo, useRef, useState } from "react";
import { Modal, ModalContent, ModalHeader, ModalBody, ModalFooter } from "@heroui/modal";
import { Button } from "@heroui/button";
import { Chip } from "@heroui/chip";
import { Input } from "@heroui/input";
import { Select, SelectItem } from "@heroui/select";
import { Autocomplete, AutocompleteItem } from "@heroui/autocomplete";
import { DatePicker } from "@heroui/date-picker";
import { RadioGroup, Radio } from "@heroui/radio";
import { Spinner } from "@heroui/spinner";
import {
  Table,
  TableHeader,
  TableColumn,
  TableBody,
  TableRow,
  TableCell,
} from "@heroui/table";
import { parseDate } from "@internationalized/date";
import toast from "react-hot-toast";
import {
  assignUsersToPackageGroup,
  getAllUsers,
  getPackageGroupDetail,
  syncPackageGroup,
  unassignUserFromPackageGroup,
  updateUserPackageBinding,
} from "@/api";
import type {
  AssignUserSyncResult,
  PackageGroupMemberDto,
  PackageGroupSummary,
  PackageReleaseMode,
  SpeedLimit,
  User,
} from "@/types";
import {
  addDaysToExpIsoDate,
  computeDefaultExpIsoDate,
  packageAssignmentExpiry,
  packageBindingTermPatch,
  endOfDayTimestampFromIso,
  formatLocalIsoDate,
  formatPackageDateTime,
  formatPackageExpTime,
  getPackageExpiryMeta,
  getSyncStatusMeta,
  countPackageSyncIssues,
} from "@/utils/package-group";

interface PackageGroupMembersModalProps {
  isOpen: boolean;
  onClose: () => void;
  group: PackageGroupSummary | null;
  speedLimits: SpeedLimit[];
  initialFilter?: "all" | "issue";
  onChanged: () => void;
}

export function PackageGroupMembersModal({
  isOpen,
  onClose,
  group,
  speedLimits,
  initialFilter = "all",
  onChanged,
}: PackageGroupMembersModalProps) {
  const [loading, setLoading] = useState(false);
  const [groupDetail, setGroupDetail] = useState<PackageGroupSummary | null>(null);
  const [members, setMembers] = useState<PackageGroupMemberDto[]>([]);
  const [allUsers, setAllUsers] = useState<User[]>([]);
  const [memberKeyword, setMemberKeyword] = useState("");
  const [syncFilter, setSyncFilter] = useState<"all" | "issue">("all");
  const [expandedErrorId, setExpandedErrorId] = useState<number | null>(null);

  // 快捷分配区状态
  const [selectedUserIds, setSelectedUserIds] = useState<number[]>([]);
  const [userSearchText, setUserSearchText] = useState("");
  const [assignExpIso, setAssignExpIso] = useState<string | null>(null);
  const [assignUsesDefaultExpiry, setAssignUsesDefaultExpiry] = useState(true);
  const [assignSpeedId, setAssignSpeedId] = useState<string>("inherit");
  const [assignLineFlow, setAssignLineFlow] = useState<string>("");
  const [assigning, setAssigning] = useState(false);
  const [lastAssignResults, setLastAssignResults] = useState<{
    async: boolean;
    results: AssignUserSyncResult[];
  } | null>(null);

  // 单行操作中状态
  const [busyBindingId, setBusyBindingId] = useState<number | null>(null);
  const [batchSyncing, setBatchSyncing] = useState(false);

  // 编辑/续费绑定弹窗
  const [editingMember, setEditingMember] = useState<PackageGroupMemberDto | null>(null);
  const [editExpIso, setEditExpIso] = useState<string | null>(null);
  const [editSpeedId, setEditSpeedId] = useState<string>("inherit");
  const [editLineFlow, setEditLineFlow] = useState<string>("");
  const [editStatus, setEditStatus] = useState<number>(1);
  const [editSaving, setEditSaving] = useState(false);

  // 移除确认弹窗
  const [unassignMember, setUnassignMember] = useState<PackageGroupMemberDto | null>(null);
  const [unassignReleaseMode, setUnassignReleaseMode] = useState<PackageReleaseMode>("delete");
  const [unassigning, setUnassigning] = useState(false);

  const loadSeqRef = useRef(0);

  const loadDetail = async (groupId: number, showSpinner = false) => {
    const seq = ++loadSeqRef.current;
    if (showSpinner) setLoading(true);
    try {
      const [detailRes, usersRes] = await Promise.all([
        getPackageGroupDetail(groupId),
        getAllUsers({ current: 1, size: 1000 }).catch(() => ({ code: -1, data: [] } as any)),
      ]);
      if (seq !== loadSeqRef.current) return;

      if (detailRes.code === 0 && detailRes.data) {
        setGroupDetail(detailRes.data.group);
        setMembers(Array.isArray(detailRes.data.members) ? detailRes.data.members : []);
      } else {
        toast.error(detailRes.msg || "加载套餐成员失败");
      }

      if (usersRes.code === 0) {
        const raw: any = usersRes.data;
        const list: User[] = Array.isArray(raw)
          ? raw
          : Array.isArray(raw?.records)
          ? raw.records
          : [];
        setAllUsers(list);
      }
    } catch {
      if (seq === loadSeqRef.current) {
        toast.error("加载套餐成员失败");
      }
    } finally {
      if (seq === loadSeqRef.current) {
        setLoading(false);
      }
    }
  };

  useEffect(() => {
    if (!isOpen || !group) return;
    setGroupDetail(group);
    setMemberKeyword("");
    setSyncFilter(initialFilter);
    setExpandedErrorId(null);
    setSelectedUserIds([]);
    setUserSearchText("");
    setAssignExpIso(null);
    setAssignUsesDefaultExpiry(true);
    setAssignSpeedId("inherit");
    setAssignLineFlow("");
    setLastAssignResults(null);
    loadDetail(group.id, true);
  }, [isOpen, group, initialFilter]);

  const activeGroup = groupDetail || group;

  const memberUserIdSet = useMemo(() => new Set(members.map((m) => m.userId)), [members]);

  const selectableUsers = useMemo(() => {
    return allUsers.filter((u) => !selectedUserIds.includes(u.id));
  }, [allUsers, selectedUserIds]);

  const selectedUsers = useMemo(() => {
    const map = new Map(allUsers.map((u) => [u.id, u]));
    return selectedUserIds.map((id) => map.get(id)).filter(Boolean) as User[];
  }, [allUsers, selectedUserIds]);

  const syncIssueCount = useMemo(
    () => members.filter((m) => m.syncStatus === "partial" || m.syncStatus === "failed").length,
    [members],
  );

  const filteredMembers = useMemo(() => {
    const kw = memberKeyword.trim().toLowerCase();
    return members.filter((m) => {
      if (syncFilter === "issue" && m.syncStatus !== "partial" && m.syncStatus !== "failed") {
        return false;
      }
      if (!kw) return true;
      return (
        (m.userName || "").toLowerCase().includes(kw) ||
        String(m.userId) === kw ||
        (m.syncError || "").toLowerCase().includes(kw)
      );
    });
  }, [members, memberKeyword, syncFilter]);

  const handleAssignUsers = async () => {
    if (!activeGroup || assigning) return;
    if (selectedUserIds.length === 0) {
      toast.error("请至少选择一名用户");
      return;
    }

    let parsedLineFlow: number | null = null;
    if (assignLineFlow.trim() !== "") {
      const n = Number(assignLineFlow.trim());
      if (!Number.isFinite(n) || n < 0) {
        toast.error("覆盖单线路流量必须为大于等于 0 的数字");
        return;
      }
      parsedLineFlow = Math.floor(n);
    }

    setAssigning(true);
    try {
      const res = await assignUsersToPackageGroup({
        groupId: activeGroup.id,
        userIds: selectedUserIds,
        expTime: packageAssignmentExpiry(assignExpIso, assignUsesDefaultExpiry),
        speedId: assignSpeedId === "inherit" ? null : Number(assignSpeedId),
        lineFlow: parsedLineFlow,
      });
      if (res.code === 0 && res.data) {
        setLastAssignResults({
          async: Boolean(res.data.async),
          results: Array.isArray(res.data.results) ? res.data.results : [],
        });
        setSelectedUserIds([]);
        setUserSearchText("");
        if (res.data.async) {
          toast.success(`已为 ${res.data.results?.length || selectedUserIds.length} 位用户提交后台同步队列`);
        } else {
          const failed = (res.data.results || []).filter(
            (r) => r.syncStatus === "failed" || r.syncStatus === "partial",
          ).length;
          if (failed > 0) {
            toast.error(`分配完成，但有 ${failed} 位用户存在部分或全部线路同步异常`);
          } else {
            toast.success(`已成功分配并同步 ${res.data.results?.length || selectedUserIds.length} 位用户`);
          }
        }
        await loadDetail(activeGroup.id, false);
        onChanged();
      } else {
        toast.error(res.msg || "分配用户失败");
      }
    } catch {
      toast.error("分配用户失败");
    } finally {
      setAssigning(false);
    }
  };

  const handleBatchSync = async (onlyFailed: boolean) => {
    if (!activeGroup || batchSyncing) return;
    setBatchSyncing(true);
    try {
      const res = await syncPackageGroup({ groupId: activeGroup.id, onlyFailed });
      if (res.code === 0) {
        const count = res.data?.triggeredCount ?? 0;
        if (count === 0) {
          toast.success(onlyFailed ? "当前没有需要重试的异常成员" : "当前没有需要同步的成员");
        } else if (countPackageSyncIssues(res.data?.results)) {
          toast.error(`${countPackageSyncIssues(res.data?.results)} 位成员仍有线路同步异常`);
        } else {
          toast.success(
            res.data?.async
              ? `已提交 ${count} 位成员进入后台同步队列`
              : `已完成 ${count} 位成员的对账同步`,
          );
        }
        await loadDetail(activeGroup.id, false);
        onChanged();
      } else {
        toast.error(res.msg || "触发同步失败");
      }
    } catch {
      toast.error("触发同步失败");
    } finally {
      setBatchSyncing(false);
    }
  };

  const handleToggleMemberStatus = async (member: PackageGroupMemberDto) => {
    if (!activeGroup || busyBindingId != null) return;
    const nextStatus = member.status === 1 ? 0 : 1;
    setBusyBindingId(member.id);
    try {
      const res = await updateUserPackageBinding({
        id: member.id,
        groupId: activeGroup.id,
        userId: member.userId,
        status: nextStatus,
      });
      if (res.code === 0) {
        if (nextStatus === 1 && res.data?.status === 0) {
          toast.error("套餐绑定已到期，请先续费");
        } else {
            toast.success(nextStatus === 1 ? `已启用「${member.userName}」的套餐绑定` : `已停用「${member.userName}」的套餐绑定`);
        }
        await loadDetail(activeGroup.id, false);
        onChanged();
      } else {
        toast.error(res.msg || "切换状态失败");
      }
    } catch {
      toast.error("切换状态失败");
    } finally {
      setBusyBindingId(null);
    }
  };

  const handleSyncSingleMember = async (member: PackageGroupMemberDto) => {
    if (!activeGroup || busyBindingId != null) return;
    setBusyBindingId(member.id);
    try {
      const res = await syncPackageGroup({
        bindingId: member.id,
        groupId: activeGroup.id,
        userId: member.userId,
      });
      if (res.code === 0) {
        if (countPackageSyncIssues(res.data?.results)) {
          toast.error(res.data?.results?.[0]?.error || "套餐线路仍有同步异常");
        } else {
          toast.success(res.data?.async ? `已提交「${member.userName}」进入同步队列` : `已完成「${member.userName}」的对账同步`);
        }
        await loadDetail(activeGroup.id, false);
        onChanged();
      } else {
        toast.error(res.msg || "同步失败");
      }
    } catch {
      toast.error("同步失败");
    } finally {
      setBusyBindingId(null);
    }
  };

  const openEditBinding = (member: PackageGroupMemberDto) => {
    setEditingMember(member);
    setEditExpIso(member.expTime && member.expTime > 0 ? formatLocalIsoDate(member.expTime) : null);
    setEditSpeedId(member.speedId != null ? String(member.speedId) : "inherit");
    setEditLineFlow(member.lineFlow != null ? String(member.lineFlow) : "");
    setEditStatus(member.status === 0 ? 0 : 1);
  };

  const handleSaveBinding = async () => {
    if (!editingMember || !activeGroup || editSaving) return;
    let parsedLineFlow: number | null = null;
    if (editLineFlow.trim() !== "") {
      const n = Number(editLineFlow.trim());
      if (!Number.isFinite(n) || n < 0) {
        toast.error("单线路流量必须为大于等于 0 的数字");
        return;
      }
      parsedLineFlow = Math.floor(n);
    }

    setEditSaving(true);
    try {
      const res = await updateUserPackageBinding({
        id: editingMember.id,
        groupId: activeGroup.id,
        userId: editingMember.userId,
        ...packageBindingTermPatch(editingMember, editExpIso, editStatus),
        speedId: editSpeedId === "inherit" ? null : Number(editSpeedId),
        lineFlow: parsedLineFlow,
      });
      if (res.code === 0) {
        toast.success(`已更新「${editingMember.userName}」的套餐绑定`);
        setEditingMember(null);
        await loadDetail(activeGroup.id, false);
        onChanged();
      } else {
        toast.error(res.msg || "更新绑定失败");
      }
    } catch {
      toast.error("更新绑定失败");
    } finally {
      setEditSaving(false);
    }
  };

  const handleConfirmUnassign = async () => {
    if (!unassignMember || !activeGroup || unassigning) return;
    setUnassigning(true);
    try {
      const res = await unassignUserFromPackageGroup({
        groupId: activeGroup.id,
        userId: unassignMember.userId,
        releaseMode: unassignReleaseMode,
      });
      if (res.code === 0) {
        const d = res.data;
        const detailHint = d
          ? `（回收 ${d.releasedLines} 条，保留共有/手工 ${d.keptSharedLines} 条${d.failedLines > 0 ? `，失败 ${d.failedLines} 条` : ""}）`
          : "";
        if (d?.failedLines && d.failedLines > 0) {
          toast.error(`已移除「${unassignMember.userName}」，但部分线路回收失败${detailHint}`);
        } else {
          toast.success(`已移除「${unassignMember.userName}」${detailHint}`);
        }
        setUnassignMember(null);
        await loadDetail(activeGroup.id, false);
        onChanged();
      } else {
        toast.error(res.msg || "移除成员失败");
      }
    } catch {
      toast.error("移除成员失败");
    } finally {
      setUnassigning(false);
    }
  };

  return (
    <>
      <Modal
        isOpen={isOpen}
        onClose={onClose}
        size="4xl"
        backdrop="blur"
        placement="center"
        scrollBehavior="inside"
      >
        <ModalContent>
          <ModalHeader className="flex flex-wrap items-center justify-between gap-2 pr-8">
            <span>👥 管理套餐成员 — {activeGroup?.name}</span>
            <div className="flex items-center gap-1.5 font-normal">
              <Chip size="sm" variant="flat" color="primary">
                成员 {members.length} 人
              </Chip>
              {syncIssueCount > 0 && (
                <Chip size="sm" variant="flat" color="danger">
                  同步异常 {syncIssueCount} 人
                </Chip>
              )}
            </div>
          </ModalHeader>
          <ModalBody className="space-y-4">
            {/* 顶部快捷分配区 */}
            <div className="tms-subpanel rounded-lg border border-default-200 bg-default-50/60 p-3.5 space-y-3">
              <div className="flex items-center justify-between gap-2 flex-wrap">
                <span className="text-sm font-semibold text-foreground">快捷分配用户到本套餐</span>
                {activeGroup?.status !== 1 && (
                  <Chip size="sm" color="warning" variant="flat">
                    当前套餐已停用，建议先启用再分配
                  </Chip>
                )}
              </div>

              <div className="grid grid-cols-1 md:grid-cols-2 gap-3">
                <Autocomplete
                  size="sm"
                  label="搜索并添加用户（可连续多选）"
                  placeholder="输入用户名 / 备注 / ID 搜索"
                  defaultItems={selectableUsers}
                  inputValue={userSearchText}
                  onInputChange={setUserSearchText}
                  onSelectionChange={(key) => {
                    if (!key) return;
                    const uid = Number(key);
                    if (Number.isFinite(uid) && !selectedUserIds.includes(uid)) {
                      setSelectedUserIds((prev) => [...prev, uid]);
                    }
                    setUserSearchText("");
                  }}
                >
                  {(user) => {
                    const alreadyBound = memberUserIdSet.has(user.id);
                    return (
                      <AutocompleteItem
                        key={String(user.id)}
                        textValue={`${user.user} ${user.name || ""} #${user.id}`}
                        description={`${user.name ? `${user.name} · ` : ""}#${user.id}${alreadyBound ? " · 已在本套餐（重复分配将刷新绑定）" : ""}`}
                      >
                        {user.user}
                      </AutocompleteItem>
                    );
                  }}
                </Autocomplete>

                <DatePicker
                  size="sm"
                  label="自定义到期日期（当日 23:59:59）"
                  value={assignExpIso ? (parseDate(assignExpIso) as any) : null}
                  onChange={(d: any) => {
                    setAssignUsesDefaultExpiry(false);
                    if (d) {
                      setAssignExpIso(
                        `${d.year}-${String(d.month).padStart(2, "0")}-${String(d.day).padStart(2, "0")}`,
                      );
                    } else {
                      setAssignExpIso(null);
                    }
                  }}
                  showMonthAndYearPickers
                  className="cursor-pointer"
                />
                <div className="flex flex-wrap gap-2 items-center text-xs text-default-600">
                  <span>{assignUsesDefaultExpiry
                    ? (activeGroup?.defaultDurationDays ? `套餐默认 ${activeGroup.defaultDurationDays} 天` : "套餐默认永久")
                    : (assignExpIso ? "自定义到期" : "永久")}</span>
                </div>

                <Select
                  size="sm"
                  label="覆盖限速（可选）"
                  selectedKeys={[assignSpeedId]}
                  onSelectionChange={(keys) => {
                    const val = Array.from(keys)[0] as string;
                    setAssignSpeedId(val || "inherit");
                  }}
                >
                  {[
                    <SelectItem
                      key="inherit"
                      textValue={`继承套餐默认 (${activeGroup?.defaultSpeedName || "不限速"})`}
                    >
                      继承套餐默认 ({activeGroup?.defaultSpeedName || "不限速"})
                    </SelectItem>,
                    <SelectItem key="0" textValue="不限速">不限速</SelectItem>,
                    ...speedLimits.map((s) => (
                      <SelectItem key={String(s.id)} textValue={s.name}>
                        {s.name}
                      </SelectItem>
                    )),
                  ]}
                </Select>

                <Input
                  size="sm"
                  type="number"
                  min={0}
                  label="覆盖单线路流量 GB（留空 = 继承默认）"
                  placeholder={
                    activeGroup?.defaultLineFlow
                      ? `继承默认 (${activeGroup.defaultLineFlow} GB)`
                      : "继承默认 (不单独限)，填 0 = 不单独限"
                  }
                  value={assignLineFlow}
                  onValueChange={setAssignLineFlow}
                />
              </div>

              {/* 快捷日期与已选用户标签 */}
              <div className="flex flex-wrap items-center justify-between gap-2">
                <div className="flex flex-wrap items-center gap-1.5">
                  <span className="text-xs text-default-500">快捷到期：</span>
                  <Button size="sm" variant="flat" className="h-6 min-w-0 px-2 text-xs" onPress={() => {
                    setAssignExpIso(null);
                    setAssignUsesDefaultExpiry(true);
                  }}>使用套餐默认</Button>
                  <Button
                    size="sm"
                    variant="flat"
                    className="h-6 min-w-0 px-2 text-xs"
                    onPress={() => { setAssignExpIso(computeDefaultExpIsoDate(30)); setAssignUsesDefaultExpiry(false); }}
                  >
                    30天
                  </Button>
                  <Button
                    size="sm"
                    variant="flat"
                    className="h-6 min-w-0 px-2 text-xs"
                    onPress={() => { setAssignExpIso(computeDefaultExpIsoDate(90)); setAssignUsesDefaultExpiry(false); }}
                  >
                    90天
                  </Button>
                  <Button
                    size="sm"
                    variant="flat"
                    className="h-6 min-w-0 px-2 text-xs"
                    onPress={() => { setAssignExpIso(null); setAssignUsesDefaultExpiry(false); }}
                  >
                    设为永久
                  </Button>
                </div>

                <Button
                  size="sm"
                  color="primary"
                  isLoading={assigning}
                  isDisabled={selectedUserIds.length === 0 || activeGroup?.status !== 1}
                  onPress={handleAssignUsers}
                >
                  一键分配 ({selectedUserIds.length})
                </Button>
              </div>

              {selectedUsers.length > 0 && (
                <div className="flex flex-wrap items-center gap-1.5 pt-1 border-t border-divider">
                  <span className="text-xs text-default-500">待分配用户：</span>
                  {selectedUsers.map((u) => (
                    <Chip
                      key={u.id}
                      size="sm"
                      color="primary"
                      variant="flat"
                      onClose={() =>
                        setSelectedUserIds((prev) => prev.filter((id) => id !== u.id))
                      }
                    >
                      {u.user} (#{u.id})
                    </Chip>
                  ))}
                  <Button
                    size="sm"
                    variant="light"
                    color="danger"
                    className="h-6 min-w-0 px-2 text-xs"
                    onPress={() => setSelectedUserIds([])}
                  >
                    清空
                  </Button>
                </div>
              )}

              {lastAssignResults && (
                <div className="rounded-lg border border-primary/30 bg-primary/5 p-2.5 space-y-1.5 text-xs">
                  <div className="flex items-center justify-between gap-2">
                    <span className="font-semibold text-primary">
                      {lastAssignResults.async
                        ? "已提交后台异步同步任务，可稍后点击刷新查看最新状态"
                        : "本次分配同步结果明细"}
                    </span>
                    <button
                      type="button"
                      className="text-default-400 hover:text-foreground"
                      onClick={() => setLastAssignResults(null)}
                    >
                      关闭提示
                    </button>
                  </div>
                  {lastAssignResults.results.map((r) => {
                    const meta = getSyncStatusMeta(r.syncStatus);
                    return (
                      <div key={`${r.userId}-${r.bindingId}`} className="flex flex-wrap items-center gap-2">
                        <span className="font-medium">{r.userName}</span>
                        <Chip size="sm" variant="flat" color={meta.color} className="h-5 text-[11px]">
                          {meta.label}
                        </Chip>
                        <span className="text-default-500">
                          新增 {r.createdLines} · 复用更新 {r.updatedLines}
                          {r.failedLines > 0 ? ` · 失败 ${r.failedLines}` : ""}
                        </span>
                        {r.error && <span className="text-danger break-all">{r.error}</span>}
                      </div>
                    );
                  })}
                </div>
              )}
            </div>

            {/* 成员列表筛选与批量同步操作 */}
            <div className="flex flex-col sm:flex-row gap-2 sm:items-center justify-between">
              <div className="flex items-center gap-2 flex-1">
                <Input
                  size="sm"
                  className="max-w-xs"
                  placeholder="搜索成员用户名或同步错误..."
                  isClearable
                  value={memberKeyword}
                  onValueChange={setMemberKeyword}
                  onClear={() => setMemberKeyword("")}
                />
                <Button
                  size="sm"
                  variant={syncFilter === "all" ? "solid" : "flat"}
                  color={syncFilter === "all" ? "primary" : "default"}
                  onPress={() => setSyncFilter("all")}
                >
                  全部 ({members.length})
                </Button>
                <Button
                  size="sm"
                  variant={syncFilter === "issue" ? "solid" : "flat"}
                  color={syncFilter === "issue" ? "danger" : "default"}
                  onPress={() => setSyncFilter("issue")}
                >
                  同步异常 ({syncIssueCount})
                </Button>
              </div>
              <div className="flex flex-wrap items-center gap-1.5">
                {syncIssueCount > 0 && (
                  <Button
                    size="sm"
                    color="warning"
                    variant="flat"
                    isLoading={batchSyncing}
                    onPress={() => handleBatchSync(true)}
                  >
                    重试失败项 ({syncIssueCount})
                  </Button>
                )}
                <Button
                  size="sm"
                  variant="flat"
                  isLoading={batchSyncing}
                  isDisabled={members.length === 0}
                  onPress={() => handleBatchSync(false)}
                >
                  全员对账同步
                </Button>
                <Button
                  size="sm"
                  variant="light"
                  onPress={() => activeGroup && loadDetail(activeGroup.id, false)}
                >
                  刷新
                </Button>
              </div>
            </div>

            {/* 成员列表表格 */}
            {loading ? (
              <div className="flex items-center justify-center py-10 gap-3">
                <Spinner size="sm" />
                <span className="text-sm text-default-500">正在加载成员列表...</span>
              </div>
            ) : (
              <Table
                aria-label="套餐成员列表"
                classNames={{
                  wrapper: "shadow-none border border-divider rounded-lg p-0 overflow-x-auto",
                }}
              >
                <TableHeader>
                  <TableColumn>用户名</TableColumn>
                  <TableColumn>状态</TableColumn>
                  <TableColumn>到期时间</TableColumn>
                  <TableColumn>生效限速 / 单线流量</TableColumn>
                  <TableColumn>同步状态</TableColumn>
                  <TableColumn>操作</TableColumn>
                </TableHeader>
                <TableBody
                  items={filteredMembers}
                  emptyContent={
                    members.length === 0
                      ? "该套餐还没有绑定任何成员，可在上方选择用户一键分配"
                      : "没有匹配的成员记录"
                  }
                >
                  {(m) => {
                    const expMeta = getPackageExpiryMeta(m.expTime, m.status, Date.now(), activeGroup?.status ?? 1);
                    const syncMeta = getSyncStatusMeta(m.syncStatus);
                    const isBusy = busyBindingId === m.id;
                    return (
                      <TableRow key={m.id}>
                        <TableCell>
                          <div className="space-y-0.5">
                            <div className="font-medium text-sm">{m.userName}</div>
                            <div className="text-[11px] text-default-400 font-mono">
                              #{m.userId}
                              {m.userStatus !== 1 ? " · 账号已禁用" : ""}
                            </div>
                          </div>
                        </TableCell>
                        <TableCell>
                          <Chip size="sm" variant="flat" color={expMeta.color}>
                            {expMeta.label}
                          </Chip>
                        </TableCell>
                        <TableCell>
                          <div className="text-xs font-mono tabular-nums">
                            {formatPackageExpTime(m.expTime)}
                          </div>
                        </TableCell>
                        <TableCell>
                          <div className="text-xs space-y-0.5">
                            <div>
                              {m.effectiveSpeedName || "不限速"}
                              {m.speedId != null && (
                                <span className="text-[10px] text-primary ml-1">(覆盖)</span>
                              )}
                            </div>
                            <div className="text-default-500">
                              {m.effectiveLineFlow > 0 ? `${m.effectiveLineFlow} GB` : "不单独限"}
                              {m.lineFlow != null && (
                                <span className="text-[10px] text-primary ml-1">(覆盖)</span>
                              )}
                            </div>
                          </div>
                        </TableCell>
                        <TableCell>
                          <div className="space-y-1">
                            <div className="flex items-center gap-1.5">
                              <Chip
                                size="sm"
                                variant="flat"
                                color={syncMeta.color}
                                title={m.syncError || (m.syncedTime ? `最近同步：${formatPackageDateTime(m.syncedTime)}` : undefined)}
                                className={m.syncError ? "cursor-pointer" : ""}
                                onClick={() => {
                                  if (!m.syncError) return;
                                  setExpandedErrorId((prev) => (prev === m.id ? null : m.id));
                                }}
                              >
                                {syncMeta.label}
                                {m.syncError ? " ⓘ" : ""}
                              </Chip>
                            </div>
                            {m.syncedTime && (
                              <div className="text-[10px] text-default-400 font-mono">
                                {formatPackageDateTime(m.syncedTime)}
                              </div>
                            )}
                            {m.syncError && (expandedErrorId === m.id || syncMeta.needsAttention) && (
                              <div className="text-[11px] text-danger bg-danger/10 rounded px-2 py-1 max-w-xs break-words">
                                {m.syncError}
                              </div>
                            )}
                          </div>
                        </TableCell>
                        <TableCell>
                          <div className="flex flex-wrap items-center gap-1">
                            <Button
                              size="sm"
                              variant="flat"
                              color="primary"
                              className="h-7 min-w-0 px-2 text-xs"
                              isDisabled={isBusy}
                              onPress={() => openEditBinding(m)}
                            >
                              续费/编辑
                            </Button>
                            <Button
                              size="sm"
                              variant="flat"
                              color={m.status === 1 ? "warning" : "success"}
                              className="h-7 min-w-0 px-2 text-xs"
                              isLoading={isBusy}
                              onPress={() => handleToggleMemberStatus(m)}
                            >
                              {m.status === 1 ? "停用" : "启用"}
                            </Button>
                            <Button
                              size="sm"
                              variant="flat"
                              className="h-7 min-w-0 px-2 text-xs"
                              isLoading={isBusy}
                              onPress={() => handleSyncSingleMember(m)}
                            >
                              同步
                            </Button>
                            <Button
                              size="sm"
                              variant="light"
                              color="danger"
                              className="h-7 min-w-0 px-2 text-xs"
                              isDisabled={isBusy}
                              onPress={() => {
                                setUnassignMember(m);
                                setUnassignReleaseMode("delete");
                              }}
                            >
                              移除
                            </Button>
                          </div>
                        </TableCell>
                      </TableRow>
                    );
                  }}
                </TableBody>
              </Table>
            )}
          </ModalBody>
          <ModalFooter>
            <Button variant="light" onPress={onClose}>
              关闭
            </Button>
          </ModalFooter>
        </ModalContent>
      </Modal>

      {/* 编辑 / 续费单成员绑定弹窗 */}
      <Modal
        isOpen={Boolean(editingMember)}
        onClose={() => !editSaving && setEditingMember(null)}
        size="lg"
        backdrop="blur"
        placement="center"
        scrollBehavior="inside"
      >
        <ModalContent>
          <ModalHeader>✏️ 续费 / 编辑绑定 — {editingMember?.userName}</ModalHeader>
          <ModalBody className="space-y-4">
            <DatePicker
              label="到期日期（留空 = 永久，当日 23:59:59 生效）"
              value={editExpIso ? (parseDate(editExpIso) as any) : null}
              onChange={(d: any) => {
                if (d) {
                  setEditExpIso(
                    `${d.year}-${String(d.month).padStart(2, "0")}-${String(d.day).padStart(2, "0")}`,
                  );
                } else {
                  setEditExpIso(null);
                }
              }}
              showMonthAndYearPickers
              className="cursor-pointer"
            />
            <div className="flex flex-wrap gap-1.5 items-center">
              <span className="text-xs text-default-500">快捷顺延：</span>
              {[30, 90, 365].map((days) => (
                <Button
                  key={days}
                  size="sm"
                  variant="flat"
                  className="h-7 min-w-0 px-2 text-xs"
                  onPress={() =>
                    setEditExpIso(
                      addDaysToExpIsoDate(
                        editExpIso ? endOfDayTimestampFromIso(editExpIso) : editingMember?.expTime,
                        days,
                      ),
                    )
                  }
                >
                  +{days} 天
                </Button>
              ))}
              <Button
                size="sm"
                variant="flat"
                className="h-7 min-w-0 px-2 text-xs"
                onPress={() => setEditExpIso(null)}
              >
                设为永久
              </Button>
            </div>

            <Select
              label="覆盖限速（可选）"
              selectedKeys={[editSpeedId]}
              onSelectionChange={(keys) => {
                const val = Array.from(keys)[0] as string;
                setEditSpeedId(val || "inherit");
              }}
            >
              {[
                <SelectItem
                  key="inherit"
                  textValue={`继承套餐默认 (${activeGroup?.defaultSpeedName || "不限速"})`}
                >
                  继承套餐默认 ({activeGroup?.defaultSpeedName || "不限速"})
                </SelectItem>,
                <SelectItem key="0" textValue="不限速">不限速</SelectItem>,
                ...speedLimits.map((s) => (
                  <SelectItem key={String(s.id)} textValue={s.name}>
                    {s.name}
                  </SelectItem>
                )),
              ]}
            </Select>

            <Input
              type="number"
              min={0}
              label="覆盖单线路流量 GB（留空 = 继承套餐默认）"
              placeholder={
                activeGroup?.defaultLineFlow
                  ? `继承默认 (${activeGroup.defaultLineFlow} GB)`
                  : "留空继承默认，填 0 表示不单独限"
              }
              value={editLineFlow}
              onValueChange={setEditLineFlow}
            />

            <RadioGroup
              label="绑定状态"
              orientation="horizontal"
              value={String(editStatus)}
              onValueChange={(v) => setEditStatus(Number(v))}
            >
              <Radio value="1">正常启用</Radio>
              <Radio value="0">暂停保留</Radio>
            </RadioGroup>
          </ModalBody>
          <ModalFooter>
            <Button variant="light" onPress={() => setEditingMember(null)} isDisabled={editSaving}>
              取消
            </Button>
            <Button color="primary" isLoading={editSaving} onPress={handleSaveBinding}>
              保存并同步
            </Button>
          </ModalFooter>
        </ModalContent>
      </Modal>

      {/* 移除套餐确认弹窗 */}
      <Modal
        isOpen={Boolean(unassignMember)}
        onClose={() => !unassigning && setUnassignMember(null)}
        size="lg"
        backdrop="blur"
        placement="center"
        scrollBehavior="inside"
      >
        <ModalContent>
          <ModalHeader>确认移除成员套餐</ModalHeader>
          <ModalBody className="space-y-3">
            <p className="text-sm text-foreground">
              确定将用户 <span className="font-semibold text-danger">「{unassignMember?.userName}」</span> 从套餐{" "}
              <span className="font-semibold">「{activeGroup?.name}」</span> 中移除吗？
            </p>
            <RadioGroup
              label="引用归零线路的回收方式"
              value={unassignReleaseMode}
              onValueChange={(v) => setUnassignReleaseMode(v === "pause" ? "pause" : "delete")}
            >
              <Radio
                value="delete"
                description="释放公网端口并删除该套餐独有的转发与协议分配（默认）"
              >
                彻底释放端口
              </Radio>
              <Radio
                value="pause"
                description="仅停用并保留 UUID 与公网端口，后续重新分配可无缝恢复"
              >
                仅暂停保留
              </Radio>
            </RadioGroup>
            <div className="tms-inline-alert-warning rounded-lg border border-warning/30 bg-warning/10 p-2.5 text-xs text-warning-700 dark:text-warning-300">
              🛡️ 多套餐重叠与手工线路保护：若该用户的某些线路同时被其他有效套餐授予，或属于管理员手工单独分配的线路，本次移除不会误删这些共有/手工线路，且保留原有 UUID 与端口。
            </div>
          </ModalBody>
          <ModalFooter>
            <Button variant="light" onPress={() => setUnassignMember(null)} isDisabled={unassigning}>
              取消
            </Button>
            <Button color="danger" isLoading={unassigning} onPress={handleConfirmUnassign}>
              确认移除
            </Button>
          </ModalFooter>
        </ModalContent>
      </Modal>
    </>
  );
}
