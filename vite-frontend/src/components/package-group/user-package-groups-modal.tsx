import { useEffect, useMemo, useRef, useState } from "react";
import { Modal, ModalContent, ModalHeader, ModalBody, ModalFooter } from "@heroui/modal";
import { Button } from "@heroui/button";
import { Chip } from "@heroui/chip";
import { Input } from "@heroui/input";
import { Select, SelectItem } from "@heroui/select";
import { DatePicker } from "@heroui/date-picker";
import { RadioGroup, Radio } from "@heroui/radio";
import { Spinner } from "@heroui/spinner";
import { parseDate } from "@internationalized/date";
import toast from "react-hot-toast";
import {
  assignUsersToPackageGroup,
  getPackageGroupList,
  getUserPackageGroups,
  syncPackageGroup,
  unassignUserFromPackageGroup,
  updateUserPackageBinding,
} from "@/api";
import type {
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

interface UserPackageGroupsModalProps {
  isOpen: boolean;
  onClose: () => void;
  user: User | null;
  speedLimits: SpeedLimit[];
  onChanged: () => void;
}

export function UserPackageGroupsModal({
  isOpen,
  onClose,
  user,
  speedLimits,
  onChanged,
}: UserPackageGroupsModalProps) {
  const [loading, setLoading] = useState(false);
  const [bindings, setBindings] = useState<PackageGroupMemberDto[]>([]);
  const [allGroups, setAllGroups] = useState<PackageGroupSummary[]>([]);

  // 快速添加套餐表单
  const [selectedGroupId, setSelectedGroupId] = useState<string>("");
  const [addExpIso, setAddExpIso] = useState<string | null>(null);
  const [addUsesDefaultExpiry, setAddUsesDefaultExpiry] = useState(true);
  const [addSpeedId, setAddSpeedId] = useState<string>("inherit");
  const [addLineFlow, setAddLineFlow] = useState<string>("");
  const [adding, setAdding] = useState(false);

  // 行级操作中
  const [busyBindingId, setBusyBindingId] = useState<number | null>(null);

  // 编辑/续费弹窗
  const [editingBinding, setEditingBinding] = useState<PackageGroupMemberDto | null>(null);
  const [editExpIso, setEditExpIso] = useState<string | null>(null);
  const [editSpeedId, setEditSpeedId] = useState<string>("inherit");
  const [editLineFlow, setEditLineFlow] = useState<string>("");
  const [editStatus, setEditStatus] = useState<number>(1);
  const [editSaving, setEditSaving] = useState(false);

  // 移除确认弹窗
  const [removingBinding, setRemovingBinding] = useState<PackageGroupMemberDto | null>(null);
  const [removeReleaseMode, setRemoveReleaseMode] = useState<PackageReleaseMode>("delete");
  const [removing, setRemoving] = useState(false);

  const loadSeqRef = useRef(0);

  const loadData = async (userId: number, showSpinner = false) => {
    const seq = ++loadSeqRef.current;
    if (showSpinner) setLoading(true);
    try {
      const [userGroupsRes, allGroupsRes] = await Promise.all([
        getUserPackageGroups(userId),
        getPackageGroupList({ status: 1 }).catch(() => ({ code: -1, data: [] } as any)),
      ]);
      if (seq !== loadSeqRef.current) return;
      if (userGroupsRes.code === 0) {
        setBindings(Array.isArray(userGroupsRes.data) ? userGroupsRes.data : []);
      } else {
        toast.error(userGroupsRes.msg || "加载用户套餐失败");
      }
      if (allGroupsRes.code === 0 && Array.isArray(allGroupsRes.data)) {
        setAllGroups(allGroupsRes.data);
      }
    } catch {
      if (seq === loadSeqRef.current) {
        toast.error("加载用户套餐失败");
      }
    } finally {
      if (seq === loadSeqRef.current) {
        setLoading(false);
      }
    }
  };

  useEffect(() => {
    if (!isOpen || !user) return;
    setSelectedGroupId("");
    setAddExpIso(null);
    setAddUsesDefaultExpiry(true);
    setAddSpeedId("inherit");
    setAddLineFlow("");
    loadData(user.id, true);
  }, [isOpen, user]);

  const boundGroupIds = useMemo(() => new Set(bindings.map((b) => b.groupId)), [bindings]);

  const availableGroupsToAdd = useMemo(
    () => allGroups.filter((g) => g.status === 1 && !boundGroupIds.has(g.id)),
    [allGroups, boundGroupIds],
  );

  const selectedGroupObj = useMemo(
    () => allGroups.find((g) => String(g.id) === selectedGroupId) || null,
    [allGroups, selectedGroupId],
  );

  const handleSelectGroupToAdd = (groupIdStr: string) => {
    setSelectedGroupId(groupIdStr);
    setAddExpIso(null);
    setAddUsesDefaultExpiry(true);
  };

  const handleAddPackage = async () => {
    if (!user || adding) return;
    const gid = Number(selectedGroupId);
    if (!gid) {
      toast.error("请先选择要分配的套餐");
      return;
    }

    let parsedLineFlow: number | null = null;
    if (addLineFlow.trim() !== "") {
      const n = Number(addLineFlow.trim());
      if (!Number.isFinite(n) || n < 0) {
        toast.error("覆盖单线路流量必须为大于等于 0 的数字");
        return;
      }
      parsedLineFlow = Math.floor(n);
    }

    setAdding(true);
    try {
      const res = await assignUsersToPackageGroup({
        groupId: gid,
        userIds: [user.id],
        expTime: packageAssignmentExpiry(addExpIso, addUsesDefaultExpiry),
        speedId: addSpeedId === "inherit" ? null : Number(addSpeedId),
        lineFlow: parsedLineFlow,
      });
      if (res.code === 0 && res.data) {
        const result = res.data.results?.[0];
        if (res.data.async) {
          toast.success("已添加套餐并进入后台同步队列");
        } else if (result && (result.syncStatus === "failed" || result.syncStatus === "partial")) {
          toast.error(
            `已添加套餐，但部分/全部线路同步异常：${result.error || `失败 ${result.failedLines} 条`}`,
          );
        } else {
          const summary = result
            ? `（新增 ${result.createdLines} 条，复用更新 ${result.updatedLines} 条）`
            : "";
          toast.success(`套餐添加并同步成功${summary}`);
        }
        setSelectedGroupId("");
        setAddExpIso(null);
        setAddSpeedId("inherit");
        setAddLineFlow("");
        await loadData(user.id, false);
        onChanged();
      } else {
        toast.error(res.msg || "添加套餐失败");
      }
    } catch {
      toast.error("添加套餐失败");
    } finally {
      setAdding(false);
    }
  };

  const handleToggleStatus = async (b: PackageGroupMemberDto) => {
    if (!user || busyBindingId != null) return;
    const nextStatus = b.status === 1 ? 0 : 1;
    setBusyBindingId(b.id);
    try {
      const res = await updateUserPackageBinding({
        id: b.id,
        groupId: b.groupId,
        userId: user.id,
        status: nextStatus,
      });
      if (res.code === 0) {
        if (nextStatus === 1 && res.data?.status === 0) {
          toast.error("套餐绑定已到期，请先续费");
        } else {
            toast.success(nextStatus === 1 ? `已启用「${b.groupName}」` : `已停用「${b.groupName}」`);
        }
        await loadData(user.id, false);
        onChanged();
      } else {
        toast.error(res.msg || "操作失败");
      }
    } catch {
      toast.error("操作失败");
    } finally {
      setBusyBindingId(null);
    }
  };

  const handleSyncBinding = async (b: PackageGroupMemberDto) => {
    if (!user || busyBindingId != null) return;
    setBusyBindingId(b.id);
    try {
      const res = await syncPackageGroup({
        bindingId: b.id,
        groupId: b.groupId,
        userId: user.id,
      });
      if (res.code === 0) {
        if (countPackageSyncIssues(res.data?.results)) {
          toast.error(res.data?.results?.[0]?.error || "套餐线路仍有同步异常");
        } else {
          toast.success(res.data?.async ? "已提交同步队列" : `已完成「${b.groupName}」对账同步`);
        }
        await loadData(user.id, false);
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

  const openEditBinding = (b: PackageGroupMemberDto) => {
    setEditingBinding(b);
    setEditExpIso(b.expTime && b.expTime > 0 ? formatLocalIsoDate(b.expTime) : null);
    setEditSpeedId(b.speedId != null ? String(b.speedId) : "inherit");
    setEditLineFlow(b.lineFlow != null ? String(b.lineFlow) : "");
    setEditStatus(b.status === 0 ? 0 : 1);
  };

  const handleSaveEdit = async () => {
    if (!user || !editingBinding || editSaving) return;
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
        id: editingBinding.id,
        groupId: editingBinding.groupId,
        userId: user.id,
        ...packageBindingTermPatch(editingBinding, editExpIso, editStatus),
        speedId: editSpeedId === "inherit" ? null : Number(editSpeedId),
        lineFlow: parsedLineFlow,
      });
      if (res.code === 0) {
        toast.success(`已更新「${editingBinding.groupName}」绑定`);
        setEditingBinding(null);
        await loadData(user.id, false);
        onChanged();
      } else {
        toast.error(res.msg || "更新失败");
      }
    } catch {
      toast.error("更新失败");
    } finally {
      setEditSaving(false);
    }
  };

  const handleConfirmRemove = async () => {
    if (!user || !removingBinding || removing) return;
    setRemoving(true);
    try {
      const res = await unassignUserFromPackageGroup({
        groupId: removingBinding.groupId,
        userId: user.id,
        releaseMode: removeReleaseMode,
      });
      if (res.code === 0) {
        const d = res.data;
        const hint = d
          ? `（回收 ${d.releasedLines} 条，保留共有/手工 ${d.keptSharedLines} 条${d.failedLines > 0 ? `，失败 ${d.failedLines} 条` : ""}）`
          : "";
        if (d?.failedLines && d.failedLines > 0) {
          toast.error(`已移除套餐，但有线路回收失败${hint}`);
        } else {
          toast.success(`已移除「${removingBinding.groupName}」${hint}`);
        }
        setRemovingBinding(null);
        await loadData(user.id, false);
        onChanged();
      } else {
        toast.error(res.msg || "移除失败");
      }
    } catch {
      toast.error("移除失败");
    } finally {
      setRemoving(false);
    }
  };

  return (
    <>
      <Modal
        isOpen={isOpen}
        onClose={onClose}
        size="3xl"
        backdrop="blur"
        placement="center"
        scrollBehavior="inside"
      >
        <ModalContent>
          <ModalHeader className="flex flex-wrap items-center justify-between gap-2 pr-8">
            <span>📦 用户套餐管理 — {user?.user}</span>
            <Chip size="sm" variant="flat" color="secondary">
              已绑定 {bindings.length} 个套餐
            </Chip>
          </ModalHeader>
          <ModalBody className="space-y-4">
            {/* 快速添加新套餐 */}
            <div className="tms-subpanel rounded-lg border border-default-200 bg-default-50/70 p-3.5 space-y-3">
              <div className="text-sm font-semibold text-foreground">快速分配新套餐</div>
              <div className="grid grid-cols-1 md:grid-cols-2 gap-3">
                <Select
                  size="sm"
                  label="选择套餐"
                  placeholder={
                    availableGroupsToAdd.length > 0
                      ? "请选择要添加的启用套餐"
                      : "暂无可新添加的启用套餐"
                  }
                  selectedKeys={selectedGroupId ? [selectedGroupId] : []}
                  onSelectionChange={(keys) => {
                    const val = Array.from(keys)[0] as string;
                    handleSelectGroupToAdd(val || "");
                  }}
                  isDisabled={availableGroupsToAdd.length === 0}
                >
                  {availableGroupsToAdd.map((g) => (
                    <SelectItem
                      key={String(g.id)}
                      textValue={g.name}
                      description={`${g.itemCount} 条线路 · ${g.defaultSpeedName || "不限速"} · ${
                        g.defaultDurationDays > 0 ? `默认 ${g.defaultDurationDays} 天` : "默认永久"
                      }`}
                    >
                      {g.name}
                    </SelectItem>
                  ))}
                </Select>

                <DatePicker
                  size="sm"
                  label="自定义到期日期（当日 23:59:59）"
                  value={addExpIso ? (parseDate(addExpIso) as any) : null}
                  onChange={(d: any) => {
                    setAddUsesDefaultExpiry(false);
                    if (d) {
                      setAddExpIso(
                        `${d.year}-${String(d.month).padStart(2, "0")}-${String(d.day).padStart(2, "0")}`,
                      );
                    } else {
                      setAddExpIso(null);
                    }
                  }}
                  showMonthAndYearPickers
                  className="cursor-pointer"
                />
                <div className="flex flex-wrap gap-2 items-center text-xs text-default-600">
                  <span>{addUsesDefaultExpiry
                    ? (selectedGroupObj?.defaultDurationDays ? `套餐默认 ${selectedGroupObj.defaultDurationDays} 天` : "套餐默认永久")
                    : (addExpIso ? "自定义到期" : "永久")}</span>
                </div>

                <Select
                  size="sm"
                  label="覆盖限速（可选）"
                  selectedKeys={[addSpeedId]}
                  onSelectionChange={(keys) => {
                    const val = Array.from(keys)[0] as string;
                    setAddSpeedId(val || "inherit");
                  }}
                >
                  {[
                    <SelectItem
                      key="inherit"
                      textValue={`继承套餐默认 (${selectedGroupObj?.defaultSpeedName || "不限速"})`}
                    >
                      继承套餐默认 ({selectedGroupObj?.defaultSpeedName || "不限速"})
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
                  label="覆盖单线路流量 GB（可选）"
                  placeholder={
                    selectedGroupObj?.defaultLineFlow
                      ? `继承默认 (${selectedGroupObj.defaultLineFlow} GB)`
                      : "留空继承套餐默认，0 = 不单独限"
                  }
                  value={addLineFlow}
                  onValueChange={setAddLineFlow}
                />
              </div>

              <div className="flex flex-wrap items-center justify-between gap-2">
                <div className="flex flex-wrap items-center gap-1.5">
                  <span className="text-xs text-default-500">快捷到期：</span>
                  <Button size="sm" variant="flat" className="h-6 min-w-0 px-2 text-xs" onPress={() => {
                    setAddExpIso(null);
                    setAddUsesDefaultExpiry(true);
                  }}>使用套餐默认</Button>
                  {[30, 90, 365].map((days) => (
                    <Button
                      key={days}
                      size="sm"
                      variant="flat"
                      className="h-6 min-w-0 px-2 text-xs"
                      onPress={() => { setAddExpIso(computeDefaultExpIsoDate(days)); setAddUsesDefaultExpiry(false); }}
                    >
                      {days}天
                    </Button>
                  ))}
                  <Button
                    size="sm"
                    variant="flat"
                    className="h-6 min-w-0 px-2 text-xs"
                    onPress={() => { setAddExpIso(null); setAddUsesDefaultExpiry(false); }}
                  >
                    永久
                  </Button>
                </div>
                <Button
                  size="sm"
                  color="primary"
                  isLoading={adding}
                  isDisabled={!selectedGroupId}
                  onPress={handleAddPackage}
                >
                  添加套餐
                </Button>
              </div>
            </div>

            {/* 已绑定套餐列表 */}
            <div className="space-y-2.5">
              <div className="flex items-center justify-between">
                <span className="text-sm font-semibold text-foreground">已绑定套餐</span>
                <Button
                  size="sm"
                  variant="light"
                  onPress={() => user && loadData(user.id, false)}
                >
                  刷新
                </Button>
              </div>

              {loading ? (
                <div className="flex items-center justify-center py-8 gap-3">
                  <Spinner size="sm" />
                  <span className="text-sm text-default-500">正在加载已绑定套餐...</span>
                </div>
              ) : bindings.length === 0 ? (
                <div className="rounded-lg border border-dashed border-default-300 py-8 text-center text-sm text-default-400">
                  该用户暂未绑定任何套餐小组
                </div>
              ) : (
                <div className="space-y-2.5">
                  {bindings.map((b) => {
                    const expMeta = getPackageExpiryMeta(b.expTime, b.status, Date.now(), b.groupStatus ?? 1);
                    const syncMeta = getSyncStatusMeta(b.syncStatus);
                    const isBusy = busyBindingId === b.id;
                    return (
                      <div
                        key={b.id}
                        className="tms-subpanel rounded-lg border border-default-200 p-3 space-y-2"
                      >
                        <div className="flex items-center justify-between gap-2 flex-wrap">
                          <div className="flex items-center gap-2 flex-wrap min-w-0">
                            <span className="font-semibold text-sm text-foreground">
                              {b.groupName || `套餐 #${b.groupId}`}
                            </span>
                            {b.itemCount != null && (
                              <Chip size="sm" variant="flat" color="default" className="h-5 text-[11px]">
                                {b.itemCount} 条线路
                              </Chip>
                            )}
                            <Chip size="sm" variant="flat" color={expMeta.color} className="h-5 text-[11px]">
                              {expMeta.label}
                            </Chip>
                            <Chip
                              size="sm"
                              variant="flat"
                              color={syncMeta.color}
                              className="h-5 text-[11px]"
                              title={b.syncError || undefined}
                            >
                              {syncMeta.label}
                            </Chip>
                          </div>

                          <div className="flex flex-wrap items-center gap-1">
                            <Button
                              size="sm"
                              variant="flat"
                              color="primary"
                              className="h-7 min-w-0 px-2 text-xs"
                              isDisabled={isBusy}
                              onPress={() => openEditBinding(b)}
                            >
                              续费/编辑
                            </Button>
                            <Button
                              size="sm"
                              variant="flat"
                              color={b.status === 1 ? "warning" : "success"}
                              className="h-7 min-w-0 px-2 text-xs"
                              isLoading={isBusy}
                              onPress={() => handleToggleStatus(b)}
                            >
                              {b.status === 1 ? "停用" : "启用"}
                            </Button>
                            <Button
                              size="sm"
                              variant="flat"
                              className="h-7 min-w-0 px-2 text-xs"
                              isLoading={isBusy}
                              onPress={() => handleSyncBinding(b)}
                            >
                              同步重试
                            </Button>
                            <Button
                              size="sm"
                              variant="light"
                              color="danger"
                              className="h-7 min-w-0 px-2 text-xs"
                              isDisabled={isBusy}
                              onPress={() => {
                                setRemovingBinding(b);
                                setRemoveReleaseMode("delete");
                              }}
                            >
                              移除
                            </Button>
                          </div>
                        </div>

                        <div className="flex flex-wrap gap-x-5 gap-y-1 text-xs text-default-500">
                          <span>到期：{formatPackageExpTime(b.expTime)}</span>
                          <span>
                            生效限速：{b.effectiveSpeedName || "不限速"}
                            {b.speedId != null ? "（覆盖）" : ""}
                          </span>
                          <span>
                            单线流量：{b.effectiveLineFlow > 0 ? `${b.effectiveLineFlow} GB` : "不单独限"}
                            {b.lineFlow != null ? "（覆盖）" : ""}
                          </span>
                          {b.syncedTime && (
                            <span>最近同步：{formatPackageDateTime(b.syncedTime)}</span>
                          )}
                        </div>

                        {b.syncError && (
                          <div className="rounded bg-danger/10 text-danger text-xs px-2.5 py-1.5 break-words">
                            同步异常：{b.syncError}
                          </div>
                        )}
                      </div>
                    );
                  })}
                </div>
              )}
            </div>
          </ModalBody>
          <ModalFooter>
            <Button variant="light" onPress={onClose}>
              关闭
            </Button>
          </ModalFooter>
        </ModalContent>
      </Modal>

      {/* 编辑 / 续费弹窗 */}
      <Modal
        isOpen={Boolean(editingBinding)}
        onClose={() => !editSaving && setEditingBinding(null)}
        size="lg"
        backdrop="blur"
        placement="center"
        scrollBehavior="inside"
      >
        <ModalContent>
          <ModalHeader>✏️ 续费 / 编辑套餐 — {editingBinding?.groupName}</ModalHeader>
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
                        editExpIso ? endOfDayTimestampFromIso(editExpIso) : editingBinding?.expTime,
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
                <SelectItem key="inherit" textValue="继承套餐默认">
                  继承套餐默认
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
              placeholder="留空继承默认，填 0 = 不单独限"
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
            <Button variant="light" onPress={() => setEditingBinding(null)} isDisabled={editSaving}>
              取消
            </Button>
            <Button color="primary" isLoading={editSaving} onPress={handleSaveEdit}>
              保存并同步
            </Button>
          </ModalFooter>
        </ModalContent>
      </Modal>

      {/* 移除套餐确认弹窗 */}
      <Modal
        isOpen={Boolean(removingBinding)}
        onClose={() => !removing && setRemovingBinding(null)}
        size="lg"
        backdrop="blur"
        placement="center"
        scrollBehavior="inside"
      >
        <ModalContent>
          <ModalHeader>确认移除用户套餐</ModalHeader>
          <ModalBody className="space-y-3">
            <p className="text-sm text-foreground">
              确定移除用户 <span className="font-semibold">{user?.user}</span> 的套餐{" "}
              <span className="font-semibold text-danger">「{removingBinding?.groupName}」</span> 吗？
            </p>
            <RadioGroup
              label="引用归零线路的回收方式"
              value={removeReleaseMode}
              onValueChange={(v) => setRemoveReleaseMode(v === "pause" ? "pause" : "delete")}
            >
              <Radio value="delete" description="释放公网端口并删除仅由本套餐授予的线路（默认）">
                彻底释放端口
              </Radio>
              <Radio value="pause" description="仅停用保留线路与端口，方便后续恢复">
                仅暂停保留
              </Radio>
            </RadioGroup>
            <div className="tms-inline-alert-warning rounded-lg border border-warning/30 bg-warning/10 p-2.5 text-xs text-warning-700 dark:text-warning-300">
              🛡️ 其他有效套餐共有线路及管理员手工分配线路不会被误删。
            </div>
          </ModalBody>
          <ModalFooter>
            <Button variant="light" onPress={() => setRemovingBinding(null)} isDisabled={removing}>
              取消
            </Button>
            <Button color="danger" isLoading={removing} onPress={handleConfirmRemove}>
              确认移除
            </Button>
          </ModalFooter>
        </ModalContent>
      </Modal>
    </>
  );
}
