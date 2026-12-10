import { useEffect, useMemo, useRef, useState } from "react";
import { Button } from "@heroui/button";
import { Card, CardBody, CardHeader } from "@heroui/card";
import { Chip } from "@heroui/chip";
import { Input } from "@heroui/input";
import { Select, SelectItem } from "@heroui/select";
import { Switch } from "@heroui/switch";
import { RadioGroup, Radio } from "@heroui/radio";
import { Spinner } from "@heroui/spinner";
import {
  Modal,
  ModalContent,
  ModalHeader,
  ModalBody,
  ModalFooter,
} from "@heroui/modal";
import toast from "react-hot-toast";
import {
  createPackageGroup,
  deletePackageGroup,
  getPackageGroupList,
  getSpeedLimitList,
  syncPackageGroup,
  updatePackageGroup,
} from "@/api";
import type {
  PackageGroupSummary,
  PackageReleaseMode,
  SpeedLimit,
} from "@/types";
import {
  buildPackageGroupFormPayload,
  formatPackageDateTime,
  type PackageGroupFormState,
  countPackageSyncIssues,
} from "@/utils/package-group";
import { SearchIcon, EditIcon, DeleteIcon } from "@/components/icons";
import { PackageGroupItemsModal } from "@/components/package-group/package-group-items-modal";
import { PackageGroupMembersModal } from "@/components/package-group/package-group-members-modal";

type StatusFilter = "all" | "enabled" | "disabled";

const EMPTY_FORM: PackageGroupFormState = {
  name: "",
  description: "",
  defaultSpeedId: null,
  defaultLineFlow: 0,
  defaultDurationDays: 0,
  sortOrder: 0,
  status: 1,
  syncMembers: true,
};

export default function PackageGroupPage() {
  const [groups, setGroups] = useState<PackageGroupSummary[]>([]);
  const [speedLimits, setSpeedLimits] = useState<SpeedLimit[]>([]);
  const [loading, setLoading] = useState(true);
  const [refreshing, setRefreshing] = useState(false);
  const [searchKeyword, setSearchKeyword] = useState("");
  const [statusFilter, setStatusFilter] = useState<StatusFilter>("all");

  // 新建/编辑弹窗
  const [formOpen, setFormOpen] = useState(false);
  const [isEdit, setIsEdit] = useState(false);
  const [editingMemberCount, setEditingMemberCount] = useState(0);
  const [form, setForm] = useState<PackageGroupFormState>(EMPTY_FORM);
  const [formSaving, setFormSaving] = useState(false);

  // 配置节点弹窗
  const [itemsGroup, setItemsGroup] = useState<PackageGroupSummary | null>(null);

  // 管理成员弹窗
  const [membersGroup, setMembersGroup] = useState<PackageGroupSummary | null>(null);
  const [membersInitialFilter, setMembersInitialFilter] = useState<"all" | "issue">("all");

  // 删除弹窗
  const [deletingGroup, setDeletingGroup] = useState<PackageGroupSummary | null>(null);
  const [deleteReleaseMode, setDeleteReleaseMode] = useState<PackageReleaseMode>("delete");
  const [deleteLoading, setDeleteLoading] = useState(false);

  // 卡片级快捷操作中状态
  const [busyGroupId, setBusyGroupId] = useState<number | null>(null);

  const loadSeqRef = useRef(0);

  const loadGroups = async (showFullSpinner = false) => {
    const seq = ++loadSeqRef.current;
    if (showFullSpinner) setLoading(true);
    else setRefreshing(true);
    try {
      const [listRes, speedRes] = await Promise.all([
        getPackageGroupList(),
        getSpeedLimitList().catch(() => ({ code: -1, data: [] } as any)),
      ]);
      if (seq !== loadSeqRef.current) return;
      if (listRes.code === 0) {
        setGroups(Array.isArray(listRes.data) ? listRes.data : []);
      } else {
        toast.error(listRes.msg || "加载套餐小组列表失败");
      }
      if (speedRes.code === 0 && Array.isArray(speedRes.data)) {
        setSpeedLimits(speedRes.data);
      }
    } catch {
      if (seq === loadSeqRef.current) {
        toast.error("加载套餐小组列表失败");
      }
    } finally {
      if (seq === loadSeqRef.current) {
        setLoading(false);
        setRefreshing(false);
      }
    }
  };

  useEffect(() => {
    loadGroups(true);
  }, []);

  const stats = useMemo(() => {
    let enabled = 0;
    let disabled = 0;
    let issueGroups = 0;
    let totalSyncIssues = 0;
    let totalMembers = 0;
    for (const g of groups) {
      if (g.status === 1) enabled += 1;
      else disabled += 1;
      if ((g.syncIssueCount || 0) > 0) {
        issueGroups += 1;
        totalSyncIssues += g.syncIssueCount || 0;
      }
      totalMembers += g.memberCount || 0;
    }
    return {
      total: groups.length,
      enabled,
      disabled,
      issueGroups,
      totalSyncIssues,
      totalMembers,
    };
  }, [groups]);

  const displayedGroups = useMemo(() => {
    const kw = searchKeyword.trim().toLowerCase();
    return groups.filter((g) => {
      if (statusFilter === "enabled" && g.status !== 1) return false;
      if (statusFilter === "disabled" && g.status !== 0) return false;
      if (!kw) return true;
      return (
        (g.name || "").toLowerCase().includes(kw) ||
        (g.description || "").toLowerCase().includes(kw) ||
        (g.defaultSpeedName || "").toLowerCase().includes(kw)
      );
    });
  }, [groups, searchKeyword, statusFilter]);

  const handleOpenCreate = () => {
    setIsEdit(false);
    setEditingMemberCount(0);
    setForm(EMPTY_FORM);
    setFormOpen(true);
  };

  const handleOpenEdit = (g: PackageGroupSummary) => {
    setIsEdit(true);
    setEditingMemberCount(g.memberCount || 0);
    setForm({
      id: g.id,
      name: g.name || "",
      description: g.description || "",
      defaultSpeedId: g.defaultSpeedId ?? null,
      defaultLineFlow: g.defaultLineFlow ?? 0,
      defaultDurationDays: g.defaultDurationDays ?? 0,
      sortOrder: g.sortOrder ?? 0,
      status: g.status === 0 ? 0 : 1,
      syncMembers: true,
    });
    setFormOpen(true);
  };

  const handleSubmitForm = async () => {
    if (formSaving) return;
    if (!form.name.trim()) {
      toast.error("请输入套餐名称");
      return;
    }
    if (form.name.trim().length > 100) {
      toast.error("套餐名称不能超过 100 个字符");
      return;
    }

    setFormSaving(true);
    try {
      const payload = buildPackageGroupFormPayload(form, isEdit);
      if (isEdit && "id" in payload) {
        const res = await updatePackageGroup(payload);
        if (res.code === 0) {
          const info = res.data;
          toast.success(
            info?.syncTriggered
              ? `已更新套餐并触发成员同步（影响 ${info.affectedMembers} 人）`
              : "套餐更新成功",
          );
          setFormOpen(false);
          await loadGroups(false);
        } else {
          toast.error(res.msg || "更新套餐失败");
        }
      } else {
        const res = await createPackageGroup(payload);
        if (res.code === 0) {
          toast.success("套餐创建成功");
          setFormOpen(false);
          await loadGroups(false);
        } else {
          toast.error(res.msg || "创建套餐失败");
        }
      }
    } catch {
      toast.error(isEdit ? "更新套餐失败" : "创建套餐失败");
    } finally {
      setFormSaving(false);
    }
  };

  const handleQuickToggleStatus = async (g: PackageGroupSummary) => {
    if (busyGroupId != null) return;
    const nextStatus = g.status === 1 ? 0 : 1;
    if (
      nextStatus === 0 &&
      g.memberCount > 0 &&
      !confirm(
        `停用套餐「${g.name}」后，该套餐下 ${g.memberCount} 位成员的独有线路将暂停保留（共有或手工线路不受影响）。确定继续吗？`,
      )
    ) {
      return;
    }
    setBusyGroupId(g.id);
    try {
      const res = await updatePackageGroup({
        id: g.id,
        name: g.name,
        description: g.description,
        defaultSpeedId: g.defaultSpeedId,
        defaultLineFlow: g.defaultLineFlow,
        defaultDurationDays: g.defaultDurationDays,
        sortOrder: g.sortOrder,
        status: nextStatus,
        syncMembers: true,
      });
      if (res.code === 0) {
        toast.success(nextStatus === 1 ? `已启用套餐「${g.name}」` : `已停用套餐「${g.name}」`);
        await loadGroups(false);
      } else {
        toast.error(res.msg || "切换套餐状态失败");
      }
    } catch {
      toast.error("切换套餐状态失败");
    } finally {
      setBusyGroupId(null);
    }
  };

  const handleSyncGroup = async (g: PackageGroupSummary) => {
    if (busyGroupId != null) return;
    const onlyFailed = (g.syncIssueCount || 0) > 0;
    setBusyGroupId(g.id);
    try {
      const res = await syncPackageGroup({ groupId: g.id, onlyFailed });
      if (res.code === 0) {
        const count = res.data?.triggeredCount ?? 0;
        if (count === 0) {
          toast.success("当前没有需要同步的成员");
        } else if (countPackageSyncIssues(res.data?.results)) {
          toast.error(`${countPackageSyncIssues(res.data?.results)} 位成员仍有线路同步异常`);
        } else {
          toast.success(
            res.data?.async
              ? `已提交 ${count} 位成员进入后台同步队列`
              : `已完成 ${count} 位成员的对账同步`,
          );
        }
        await loadGroups(false);
      } else {
        toast.error(res.msg || "触发同步失败");
      }
    } catch {
      toast.error("触发同步失败");
    } finally {
      setBusyGroupId(null);
    }
  };

  const handleConfirmDelete = async () => {
    if (!deletingGroup || deleteLoading) return;
    setDeleteLoading(true);
    try {
      const res = await deletePackageGroup(deletingGroup.id, deleteReleaseMode);
      if (res.code === 0) {
        const d = res.data;
        const suffix =
          d && d.unassignedUsers > 0
            ? `（已解绑 ${d.unassignedUsers} 人${d.failedUsers > 0 ? `，${d.failedUsers} 人存在回收失败` : ""}）`
            : "";
        if (d?.failedUsers && d.failedUsers > 0) {
          toast.error(`已删除套餐「${deletingGroup.name}」${suffix}`);
        } else {
          toast.success(`已删除套餐「${deletingGroup.name}」${suffix}`);
        }
        setDeletingGroup(null);
        await loadGroups(false);
      } else {
        toast.error(res.msg || "删除套餐失败");
      }
    } catch {
      toast.error("删除套餐失败");
    } finally {
      setDeleteLoading(false);
    }
  };

  return (
    <div className="px-3 lg:px-6 py-8 space-y-6">
      {/* 顶部标题、统计徽章与操作区 */}
      <div className="flex flex-col gap-3">
        <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-3">
          <div className="space-y-1">
            <div className="flex items-center gap-2 flex-wrap">
              <h1 className="text-xl font-bold text-foreground">套餐小组</h1>
              <Chip size="sm" variant="flat" color="default">
                共 {stats.total} 个
              </Chip>
              <Chip size="sm" variant="flat" color="success">
                启用 {stats.enabled}
              </Chip>
              {stats.disabled > 0 && (
                <Chip size="sm" variant="flat" color="default">
                  停用 {stats.disabled}
                </Chip>
              )}
              <Chip
                size="sm"
                variant="flat"
                color={stats.totalSyncIssues > 0 ? "danger" : "default"}
              >
                同步异常 {stats.totalSyncIssues}
              </Chip>
            </div>
            <p className="text-xs text-default-500">
              将直连与中转线路打包为套餐小组，一键批量授权给用户；多套餐叠加自动取并集，变动自动差量同步且保护已有 UUID 与公网端口。
            </p>
          </div>
          <div className="flex items-center gap-2 shrink-0">
            <Button size="sm" variant="flat" isLoading={refreshing} onPress={() => loadGroups(false)}>
              刷新
            </Button>
            <Button size="sm" color="primary" onPress={handleOpenCreate}>
              新建套餐
            </Button>
          </div>
        </div>

        {/* 搜索与状态筛选栏 */}
        <div className="tms-subpanel rounded-md border border-default-200 bg-default-50/70 p-2.5 flex flex-col sm:flex-row sm:items-center justify-between gap-2.5">
          <div className="flex items-center gap-2 flex-1 max-w-md">
            <Input
              size="sm"
              value={searchKeyword}
              onValueChange={setSearchKeyword}
              placeholder="搜索套餐名称 / 描述 / 限速名..."
              startContent={<SearchIcon className="w-4 h-4 text-default-400 shrink-0" />}
              isClearable
              onClear={() => setSearchKeyword("")}
            />
          </div>
          <div className="flex flex-wrap items-center gap-1.5">
            <span className="text-xs text-default-500 mr-0.5 select-none">状态筛选:</span>
            {(
              [
                { key: "all", label: "全部", count: stats.total, color: "primary" as const },
                { key: "enabled", label: "启用", count: stats.enabled, color: "success" as const },
                { key: "disabled", label: "停用", count: stats.disabled, color: "default" as const },
              ] as const
            ).map((item) => (
              <Button
                key={item.key}
                size="sm"
                variant={statusFilter === item.key ? "solid" : "flat"}
                color={statusFilter === item.key ? item.color : "default"}
                className="h-7 min-w-0 px-2.5 text-xs font-mono tabular-nums"
                onPress={() => setStatusFilter(item.key)}
              >
                {item.label} ({item.count})
              </Button>
            ))}
          </div>
        </div>
      </div>

      {/* 主体套餐卡片网格 */}
      {loading ? (
        <div className="flex items-center justify-center h-64 gap-3">
          <Spinner size="sm" />
          <span className="text-default-600 text-sm">正在加载套餐小组...</span>
        </div>
      ) : groups.length === 0 ? (
        <Card className="shadow-sm border border-divider">
          <CardBody className="text-center py-16 space-y-3">
            <h3 className="text-base font-semibold text-foreground">还没有创建任何套餐小组</h3>
            <p className="text-sm text-default-500">
              创建套餐小组并配置直连/中转线路后，即可在套餐页或用户管理页一键批量授权。
            </p>
            <div>
              <Button color="primary" onPress={handleOpenCreate}>
                新建第一个套餐
              </Button>
            </div>
          </CardBody>
        </Card>
      ) : displayedGroups.length === 0 ? (
        <Card className="shadow-sm border border-divider">
          <CardBody className="text-center py-14 space-y-3">
            <h3 className="text-base font-semibold text-foreground">无匹配套餐</h3>
            <p className="text-xs text-default-500">当前搜索或状态筛选条件下没有匹配的套餐小组</p>
            <div>
              <Button
                size="sm"
                color="primary"
                variant="flat"
                onPress={() => {
                  setSearchKeyword("");
                  setStatusFilter("all");
                }}
              >
                重置筛选
              </Button>
            </div>
          </CardBody>
        </Card>
      ) : (
        <div className="grid grid-cols-1 md:grid-cols-2 xl:grid-cols-3 gap-4">
          {displayedGroups.map((g) => {
            const isBusy = busyGroupId === g.id;
            const hasSyncIssue = (g.syncIssueCount || 0) > 0;
            return (
              <Card
                key={g.id}
                className={`shadow-sm border hover:shadow-md transition-shadow duration-200 ${
                  hasSyncIssue ? "border-danger/50" : "border-divider"
                }`}
              >
                <CardHeader className="pb-2">
                  <div className="flex items-start justify-between gap-2 w-full">
                    <div className="min-w-0 flex-1 space-y-1">
                      <div className="flex items-center gap-1.5 flex-wrap">
                        <h3 className="font-semibold text-foreground text-base truncate">
                          {g.name}
                        </h3>
                        <Chip
                          size="sm"
                          variant="flat"
                          color={g.status === 1 ? "success" : "default"}
                          className="h-5 text-[11px]"
                        >
                          {g.status === 1 ? "启用" : "停用"}
                        </Chip>
                      </div>
                      {g.description ? (
                        <p className="text-xs text-default-500 line-clamp-2">{g.description}</p>
                      ) : (
                        <p className="text-xs text-default-400">暂无描述</p>
                      )}
                    </div>
                    {hasSyncIssue && (
                      <Chip
                        size="sm"
                        color="danger"
                        variant="flat"
                        className="cursor-pointer shrink-0"
                        title="点击查看同步异常成员明细"
                        onClick={() => {
                          setMembersInitialFilter("issue");
                          setMembersGroup(g);
                        }}
                      >
                        ⚠️ 异常 {g.syncIssueCount}
                      </Chip>
                    )}
                  </div>
                </CardHeader>

                <CardBody className="pt-0 pb-3 space-y-3">
                  {/* 关键摘要指标 */}
                  <div className="grid grid-cols-2 gap-2 text-xs pt-2 border-t border-divider">
                    <div className="rounded-md bg-default-50 dark:bg-default-100/40 px-2.5 py-2">
                      <div className="text-default-500">包含线路</div>
                      <div className="font-semibold text-sm font-mono tabular-nums mt-0.5">
                        {g.itemCount} 条
                      </div>
                    </div>
                    <div className="rounded-md bg-default-50 dark:bg-default-100/40 px-2.5 py-2">
                      <div className="text-default-500">成员数 (有效/总数)</div>
                      <div className="font-semibold text-sm font-mono tabular-nums mt-0.5">
                        <span className="text-success">{g.activeMemberCount}</span>
                        <span className="text-default-400"> / {g.memberCount}</span>
                      </div>
                    </div>
                  </div>

                  <div className="space-y-1 text-xs">
                    <div className="flex justify-between">
                      <span className="text-default-500">默认限速</span>
                      <span className="font-medium">{g.defaultSpeedName || "不限速"}</span>
                    </div>
                    <div className="flex justify-between">
                      <span className="text-default-500">默认单线路流量</span>
                      <span className="font-medium font-mono tabular-nums">
                        {g.defaultLineFlow > 0 ? `${g.defaultLineFlow} GB` : "不单独限"}
                      </span>
                    </div>
                    <div className="flex justify-between">
                      <span className="text-default-500">默认有效天数</span>
                      <span className="font-medium font-mono tabular-nums">
                        {g.defaultDurationDays > 0 ? `${g.defaultDurationDays} 天` : "永久"}
                      </span>
                    </div>
                    <div className="flex justify-between">
                      <span className="text-default-500">排序 / 更新时间</span>
                      <span className="text-default-400 font-mono tabular-nums">
                        #{g.sortOrder} · {formatPackageDateTime(g.updatedTime)}
                      </span>
                    </div>
                  </div>

                  {/* 操作按钮区 */}
                  <div className="space-y-1.5 pt-2 border-t border-divider">
                    <div className="flex gap-1.5">
                      <Button
                        size="sm"
                        variant="flat"
                        color="primary"
                        className="flex-1 min-h-8"
                        onPress={() => setItemsGroup(g)}
                      >
                        配置节点
                      </Button>
                      <Button
                        size="sm"
                        variant="flat"
                        color="secondary"
                        className="flex-1 min-h-8"
                        onPress={() => {
                          setMembersInitialFilter("all");
                          setMembersGroup(g);
                        }}
                      >
                        管理成员
                      </Button>
                    </div>
                    <div className="flex gap-1.5">
                      <Button
                        size="sm"
                        variant="flat"
                        color={hasSyncIssue ? "warning" : "default"}
                        className="flex-1 min-h-8"
                        isLoading={isBusy}
                        isDisabled={g.memberCount === 0}
                        onPress={() => handleSyncGroup(g)}
                      >
                        {hasSyncIssue ? `重试异常 (${g.syncIssueCount})` : "同步对账"}
                      </Button>
                      <Button
                        size="sm"
                        variant="flat"
                        className="min-h-8"
                        startContent={<EditIcon className="w-3.5 h-3.5" />}
                        onPress={() => handleOpenEdit(g)}
                      >
                        编辑
                      </Button>
                      <Button
                        size="sm"
                        variant="flat"
                        color={g.status === 1 ? "warning" : "success"}
                        className="min-h-8"
                        isLoading={isBusy}
                        onPress={() => handleQuickToggleStatus(g)}
                      >
                        {g.status === 1 ? "停用" : "启用"}
                      </Button>
                      <Button
                        size="sm"
                        variant="light"
                        color="danger"
                        isIconOnly
                        title="删除套餐"
                        aria-label={`删除套餐 ${g.name}`}
                        onPress={() => {
                          setDeletingGroup(g);
                          setDeleteReleaseMode("delete");
                        }}
                      >
                        <DeleteIcon className="w-4 h-4" />
                      </Button>
                    </div>
                  </div>
                </CardBody>
              </Card>
            );
          })}
        </div>
      )}

      {/* 新建 / 编辑套餐弹窗 */}
      <Modal
        isOpen={formOpen}
        onClose={() => !formSaving && setFormOpen(false)}
        size="2xl"
        backdrop="blur"
        placement="center"
        scrollBehavior="inside"
      >
        <ModalContent>
          <ModalHeader>{isEdit ? "编辑套餐小组" : "新建套餐小组"}</ModalHeader>
          <ModalBody className="space-y-4">
            <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
              <Input
                label="套餐名称"
                placeholder="例如：基础日常组 / 全节点高配组"
                value={form.name}
                onValueChange={(v) => setForm((prev) => ({ ...prev, name: v }))}
                isRequired
              />
              <Select
                label="默认限速规则"
                selectedKeys={form.defaultSpeedId ? [String(form.defaultSpeedId)] : ["none"]}
                onSelectionChange={(keys) => {
                  const val = Array.from(keys)[0] as string;
                  setForm((prev) => ({
                    ...prev,
                    defaultSpeedId: !val || val === "none" ? null : Number(val),
                  }));
                }}
              >
                {[
                  <SelectItem key="none" textValue="不限速">
                    不限速
                  </SelectItem>,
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
                label="默认单线路流量 (GB)"
                description="0 = 不单独限制单线路流量，统一走账号总流量"
                value={String(form.defaultLineFlow)}
                onValueChange={(v) =>
                  setForm((prev) => ({
                    ...prev,
                    defaultLineFlow: Math.max(0, Number(v) || 0),
                  }))
                }
              />
              <Input
                type="number"
                min={0}
                label="默认有效天数"
                description="0 = 永久有效；分配成员时将自动按此天数预填到期日"
                value={String(form.defaultDurationDays)}
                onValueChange={(v) =>
                  setForm((prev) => ({
                    ...prev,
                    defaultDurationDays: Math.max(0, Number(v) || 0),
                  }))
                }
              />
              <Input
                type="number"
                label="排序值"
                description="数字越小排越前"
                value={String(form.sortOrder)}
                onValueChange={(v) =>
                  setForm((prev) => ({
                    ...prev,
                    sortOrder: Number(v) || 0,
                  }))
                }
              />
              <RadioGroup
                label="启用状态"
                orientation="horizontal"
                value={String(form.status)}
                onValueChange={(v) => setForm((prev) => ({ ...prev, status: Number(v) }))}
              >
                <Radio value="1">启用</Radio>
                <Radio value="0">停用</Radio>
              </RadioGroup>
            </div>

            <Input
              label="套餐描述（可选）"
              placeholder="简要说明套餐覆盖区域、适用人群或注意事项"
              value={form.description}
              onValueChange={(v) => setForm((prev) => ({ ...prev, description: v }))}
            />

            {isEdit && editingMemberCount > 0 && (
              <div className="tms-subpanel rounded-lg border border-default-200 bg-default-50/70 p-3 flex items-center justify-between gap-3">
                <div>
                  <div className="text-sm font-medium text-foreground">
                    保存后自动同步已绑定成员
                  </div>
                  <div className="text-xs text-default-500">
                    当前已有 {editingMemberCount} 位成员绑定本套餐，勾选后将把默认限速、流量与启停状态差量同步至成员线路。
                  </div>
                </div>
                <Switch
                  size="sm"
                  isSelected={form.syncMembers}
                  onValueChange={(v) => setForm((prev) => ({ ...prev, syncMembers: v }))}
                  aria-label="保存后自动同步已绑定成员"
                />
              </div>
            )}
          </ModalBody>
          <ModalFooter>
            <Button variant="light" onPress={() => setFormOpen(false)} isDisabled={formSaving}>
              取消
            </Button>
            <Button color="primary" isLoading={formSaving} onPress={handleSubmitForm}>
              {isEdit ? "保存修改" : "立即创建"}
            </Button>
          </ModalFooter>
        </ModalContent>
      </Modal>

      {/* 删除套餐确认弹窗 */}
      <Modal
        isOpen={Boolean(deletingGroup)}
        onClose={() => !deleteLoading && setDeletingGroup(null)}
        size="lg"
        backdrop="blur"
        placement="center"
        scrollBehavior="inside"
      >
        <ModalContent>
          <ModalHeader>确认删除套餐小组</ModalHeader>
          <ModalBody className="space-y-3">
            <p className="text-sm text-foreground">
              确定要删除套餐小组 <span className="font-semibold text-danger">「{deletingGroup?.name}」</span> 吗？
            </p>
            {(deletingGroup?.memberCount ?? 0) > 0 ? (
              <>
                <div className="text-xs text-default-500">
                  该套餐当前仍有 <b>{deletingGroup?.memberCount}</b> 位已绑定成员，删除套餐前将自动解绑这些成员。请选择引用归零线路的回收方式：
                </div>
                <RadioGroup
                  label="回收模式"
                  value={deleteReleaseMode}
                  onValueChange={(v) => setDeleteReleaseMode(v === "pause" ? "pause" : "delete")}
                >
                  <Radio value="delete" description="释放公网端口并删除仅由本套餐授予的线路（默认）">
                    彻底释放端口
                  </Radio>
                  <Radio value="pause" description="仅暂停保留线路与端口，不释放公网端口">
                    仅暂停保留
                  </Radio>
                </RadioGroup>
                <div className="tms-inline-alert-warning rounded-lg border border-warning/30 bg-warning/10 p-2.5 text-xs text-warning-700 dark:text-warning-300">
                  🛡️ 其他有效套餐共有线路与管理员手工分配线路均受来源追踪保护，不会被误删。
                </div>
              </>
            ) : (
              <p className="text-xs text-default-500">该套餐当前没有绑定成员，删除后不可恢复。</p>
            )}
          </ModalBody>
          <ModalFooter>
            <Button variant="light" onPress={() => setDeletingGroup(null)} isDisabled={deleteLoading}>
              取消
            </Button>
            <Button color="danger" isLoading={deleteLoading} onPress={handleConfirmDelete}>
              确认删除
            </Button>
          </ModalFooter>
        </ModalContent>
      </Modal>

      {/* 配置节点/线路弹窗 */}
      <PackageGroupItemsModal
        isOpen={Boolean(itemsGroup)}
        onClose={() => setItemsGroup(null)}
        group={itemsGroup}
        onSaved={() => loadGroups(false)}
      />

      {/* 管理成员弹窗 */}
      <PackageGroupMembersModal
        isOpen={Boolean(membersGroup)}
        onClose={() => setMembersGroup(null)}
        group={membersGroup}
        speedLimits={speedLimits}
        initialFilter={membersInitialFilter}
        onChanged={() => loadGroups(false)}
      />
    </div>
  );
}
