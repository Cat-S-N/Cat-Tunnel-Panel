import { useEffect, useMemo, useRef, useState } from "react";
import { Modal, ModalContent, ModalHeader, ModalBody, ModalFooter } from "@heroui/modal";
import { Button } from "@heroui/button";
import { Chip } from "@heroui/chip";
import { Input } from "@heroui/input";
import { Switch } from "@heroui/switch";
import { RadioGroup, Radio } from "@heroui/radio";
import { Spinner } from "@heroui/spinner";
import toast from "react-hot-toast";
import {
  getAvailablePackageLines,
  getPackageGroupDetail,
  savePackageGroupItems,
} from "@/api";
import type {
  AvailablePackageLine,
  PackageGroupItemDto,
  PackageGroupSummary,
  PackageProtocolMode,
  PackageReleaseMode,
} from "@/types";
import {
  buildPackageGroupItemsPayload,
  countRemovedPackageItems,
  formatProtocolLabel,
  packageLineKey,
  type PackageLineDraft,
} from "@/utils/package-group";

interface PackageGroupItemsModalProps {
  isOpen: boolean;
  onClose: () => void;
  group: PackageGroupSummary | null;
  onSaved: () => void;
}

export function PackageGroupItemsModal({
  isOpen,
  onClose,
  group,
  onSaved,
}: PackageGroupItemsModalProps) {
  const [loading, setLoading] = useState(false);
  const [canSave, setCanSave] = useState(false);
  const [saving, setSaving] = useState(false);
  const [availableLines, setAvailableLines] = useState<AvailablePackageLine[]>([]);
  const [originalItems, setOriginalItems] = useState<PackageGroupItemDto[]>([]);
  const [memberCount, setMemberCount] = useState(0);
  const [selectedKeys, setSelectedKeys] = useState<string[]>([]);
  const [drafts, setDrafts] = useState<Record<string, PackageLineDraft>>({});
  const [keyword, setKeyword] = useState("");
  const [syncMembers, setSyncMembers] = useState(true);
  const [releaseMode, setReleaseMode] = useState<PackageReleaseMode>("delete");
  const loadSeqRef = useRef(0);

  useEffect(() => {
    if (!isOpen || !group) return;
    const seq = ++loadSeqRef.current;
    setLoading(true);
    setCanSave(false);
    setKeyword("");
    setSyncMembers(true);
    setReleaseMode("delete");

    Promise.all([getAvailablePackageLines(), getPackageGroupDetail(group.id)])
      .then(([linesRes, detailRes]) => {
        if (seq !== loadSeqRef.current) return;
        const lines = linesRes.code === 0 && Array.isArray(linesRes.data) ? linesRes.data : [];
        if (linesRes.code !== 0) {
          toast.error(linesRes.msg || "加载可用线路失败");
        }
        setAvailableLines(lines);
        setCanSave(linesRes.code === 0 && detailRes.code === 0 && Boolean(detailRes.data));

        if (detailRes.code === 0 && detailRes.data) {
          const items = Array.isArray(detailRes.data.items) ? detailRes.data.items : [];
          setOriginalItems(items);
          setMemberCount(detailRes.data.group?.memberCount ?? group.memberCount ?? 0);
          const nextKeys: string[] = [];
          const nextDrafts: Record<string, PackageLineDraft> = {};
          for (const item of items) {
            const key = packageLineKey(item.nodeId, item.landingId);
            nextKeys.push(key);
            nextDrafts[key] = {
              protocolMode: item.protocolMode === "selected" ? "selected" : "all",
              protocols:
                Array.isArray(item.protocols) && item.protocols.length > 0
                  ? item.protocols
                  : Array.isArray(item.availableProtocols)
                  ? item.availableProtocols
                  : [],
            };
          }
          setSelectedKeys(nextKeys);
          setDrafts(nextDrafts);
        } else {
          setOriginalItems([]);
          setSelectedKeys([]);
          setDrafts({});
          setMemberCount(group.memberCount ?? 0);
          toast.error(detailRes.msg || "加载套餐详情失败");
        }
      })
      .catch(() => {
        if (seq === loadSeqRef.current) {
          toast.error("加载套餐线路数据失败");
        }
      })
      .finally(() => {
        if (seq === loadSeqRef.current) {
          setLoading(false);
        }
      });
  }, [isOpen, group]);

  const lineMap = useMemo(
    () => new Map(availableLines.map((line) => [packageLineKey(line.nodeId, line.landingId), line])),
    [availableLines],
  );

  const originalItemMap = useMemo(
    () => new Map(originalItems.map((item) => [packageLineKey(item.nodeId, item.landingId), item])),
    [originalItems],
  );

  const filteredLines = useMemo(() => {
    const kw = keyword.trim().toLowerCase();
    if (!kw) return availableLines;
    return availableLines.filter((line) => {
      const fields = [line.nodeName, line.landingName, line.lineLabel, ...(line.protocols || [])];
      return fields.some((f) => f && String(f).toLowerCase().includes(kw));
    });
  }, [availableLines, keyword]);

  const directLines = useMemo(
    () => filteredLines.filter((line) => line.lineType !== "relay" && (!line.landingId || line.landingId === 0)),
    [filteredLines],
  );
  const relayLines = useMemo(
    () => filteredLines.filter((line) => line.lineType === "relay" || (line.landingId && line.landingId > 0)),
    [filteredLines],
  );

  const removedCount = useMemo(
    () => countRemovedPackageItems(originalItems, selectedKeys),
    [originalItems, selectedKeys],
  );

  const addedCount = useMemo(() => {
    const origSet = new Set(originalItems.map((i) => packageLineKey(i.nodeId, i.landingId)));
    return selectedKeys.filter((k) => !origSet.has(k)).length;
  }, [originalItems, selectedKeys]);

  const toggleLine = (line: AvailablePackageLine) => {
    const key = packageLineKey(line.nodeId, line.landingId);
    setSelectedKeys((prev) => {
      if (prev.includes(key)) {
        return prev.filter((k) => k !== key);
      }
      return [...prev, key];
    });
    setDrafts((prev) => {
      if (prev[key]) return prev;
      return {
        ...prev,
        [key]: {
          protocolMode: "all",
          protocols: [...(line.protocols || [])],
        },
      };
    });
  };

  const selectBatch = (linesToSelect: AvailablePackageLine[]) => {
    const keysToAdd = linesToSelect.map((l) => packageLineKey(l.nodeId, l.landingId));
    setSelectedKeys((prev) => Array.from(new Set([...prev, ...keysToAdd])));
    setDrafts((prev) => {
      const next = { ...prev };
      for (const line of linesToSelect) {
        const key = packageLineKey(line.nodeId, line.landingId);
        if (!next[key]) {
          next[key] = {
            protocolMode: "all",
            protocols: [...(line.protocols || [])],
          };
        }
      }
      return next;
    });
  };

  const updateProtocolMode = (key: string, mode: PackageProtocolMode, defaultProtocols: string[]) => {
    setDrafts((prev) => {
      const cur = prev[key] || { protocolMode: "all", protocols: defaultProtocols };
      return {
        ...prev,
        [key]: {
          protocolMode: mode,
          protocols:
            mode === "selected" && (!cur.protocols || cur.protocols.length === 0)
              ? [...defaultProtocols]
              : cur.protocols,
        },
      };
    });
  };

  const toggleProtocol = (key: string, proto: string, allProtocols: string[]) => {
    setDrafts((prev) => {
      const cur = prev[key] || { protocolMode: "selected", protocols: allProtocols };
      const exists = cur.protocols.includes(proto);
      return {
        ...prev,
        [key]: {
          ...cur,
          protocolMode: "selected",
          protocols: exists ? cur.protocols.filter((p) => p !== proto) : [...cur.protocols, proto],
        },
      };
    });
  };

  const handleSave = async () => {
    if (!group || saving || !canSave) return;
    const { items, invalidLabels } = buildPackageGroupItemsPayload(selectedKeys, drafts, availableLines);
    if (invalidLabels.length > 0) {
      toast.error(`以下线路选择「指定协议」但未勾选任何协议：${invalidLabels.join("、")}`);
      return;
    }

    setSaving(true);
    try {
      const res = await savePackageGroupItems({
        groupId: group.id,
        items,
        syncMembers,
        releaseMode,
      });
      if (res.code === 0) {
        const data = res.data;
        if (data?.syncTriggered) {
          toast.success(
            data.async
              ? `已保存 ${data.itemCount} 条线路，已提交后台差量同步（影响 ${data.affectedMembers} 位成员）`
              : `已保存 ${data.itemCount} 条线路并完成同步（影响 ${data.affectedMembers} 位成员）`,
          );
        } else {
          toast.success(`已保存 ${data?.itemCount ?? items.length} 条线路`);
        }
        onSaved();
        onClose();
      } else {
        toast.error(res.msg || "保存套餐线路失败");
      }
    } catch {
      toast.error("保存套餐线路失败");
    } finally {
      setSaving(false);
    }
  };

  const renderLineSection = (title: string, lines: AvailablePackageLine[], emptyText: string) => (
    <div className="space-y-2">
      <div className="flex items-center justify-between gap-2">
        <span className="text-xs font-semibold text-default-600">
          {title} ({lines.length})
        </span>
        {lines.length > 0 && (
          <Button
            size="sm"
            variant="light"
            className="h-6 min-w-0 px-2 text-xs"
            onPress={() => selectBatch(lines)}
          >
            全选此组
          </Button>
        )}
      </div>
      {lines.length === 0 ? (
        <div className="text-xs text-default-400 py-2">{emptyText}</div>
      ) : (
        <div className="flex flex-wrap gap-2">
          {lines.map((line) => {
            const key = packageLineKey(line.nodeId, line.landingId);
            const checked = selectedKeys.includes(key);
            const online = line.nodeStatus === 1;
            const lowPort = line.availablePortCount <= 5;
            return (
              <Chip
                key={key}
                size="sm"
                color={checked ? (line.lineType === "relay" ? "warning" : "primary") : "default"}
                variant={checked ? "solid" : "bordered"}
                className="cursor-pointer select-none h-auto max-w-full whitespace-normal py-1"
                classNames={{ content: "min-w-0" }}
                onClick={() => toggleLine(line)}
              >
                <span className="flex items-center gap-1.5">
                  <span
                    className={`w-1.5 h-1.5 rounded-full shrink-0 ${online ? "bg-success" : "bg-danger"}`}
                    title={online ? "节点在线" : "节点离线"}
                  />
                  <span className="min-w-0 wrap-anywhere">
                    {checked ? "✓ " : ""}{line.lineLabel || line.nodeName}{" "}
                    <span className={`whitespace-nowrap text-[10px] ${checked ? "opacity-85" : lowPort ? "text-warning" : "text-default-400"}`}>
                      ({line.protocols?.length ?? line.inboundCount ?? 0}协议 · 余{line.availablePortCount}口)
                    </span>
                  </span>
                </span>
              </Chip>
            );
          })}
        </div>
      )}
    </div>
  );

  return (
    <Modal
      isOpen={isOpen}
      onClose={onClose}
      size="3xl"
      backdrop="blur"
      placement="center"
      scrollBehavior="inside"
      classNames={{
        base: "[@media(max-height:480px)]:my-2 [@media(max-height:480px)]:max-h-[calc(100%-1rem)]",
      }}
      isDismissable={!saving}
    >
      <ModalContent>
        <ModalHeader className="flex flex-wrap items-center justify-between gap-2 pr-8">
          <span>🧭 配置节点 / 线路 — {group?.name}</span>
          <div className="flex items-center gap-1.5 font-normal">
            <Chip size="sm" variant="flat" color="primary">已选 {selectedKeys.length} 条</Chip>
            {memberCount > 0 && (
              <Chip size="sm" variant="flat" color="secondary">已绑成员 {memberCount} 人</Chip>
            )}
          </div>
        </ModalHeader>
        <ModalBody className="space-y-4">
          {loading ? (
            <div className="flex items-center justify-center py-12 gap-3">
              <Spinner size="sm" />
              <span className="text-sm text-default-500">正在加载可编排线路...</span>
            </div>
          ) : (
            <>
              <div className="flex flex-col sm:flex-row gap-2 sm:items-center justify-between">
                <Input
                  size="sm"
                  className="flex-1"
                  placeholder="搜索节点名、落地名或协议..."
                  isClearable
                  value={keyword}
                  onValueChange={setKeyword}
                  onClear={() => setKeyword("")}
                />
                <div className="flex flex-wrap items-center gap-1.5 shrink-0">
                  <Button
                    size="sm"
                    variant="flat"
                    className="h-8 min-w-0 px-2.5 text-xs"
                    onPress={() => selectBatch(filteredLines)}
                  >
                    全选筛选 ({filteredLines.length})
                  </Button>
                  <Button
                    size="sm"
                    variant="light"
                    color="danger"
                    className="h-8 min-w-0 px-2.5 text-xs"
                    onPress={() => setSelectedKeys([])}
                  >
                    清空已选
                  </Button>
                </div>
              </div>

              <div className="tms-subpanel rounded-lg border border-default-200 p-3 space-y-4 max-h-[min(18rem,40dvh)] shrink-0 overflow-y-auto">
                {renderLineSection("🖥️ 直连线路", directLines, "暂无可用直连线路")}
                <div className="border-t border-divider pt-3">
                  {renderLineSection("🔀 中转线路", relayLines, "暂无可用中转线路")}
                </div>
              </div>

              {/* 已选线路协议配置 */}
              <div className="space-y-2">
                <div className="flex items-center justify-between">
                  <span className="text-sm font-semibold text-foreground">
                    已选线路协议配置 ({selectedKeys.length})
                  </span>
                  <span className="text-xs text-default-500">
                    默认同步全部已启用协议，可按需切为指定协议子集以节省端口
                  </span>
                </div>
                {selectedKeys.length === 0 ? (
                  <div className="rounded-lg border border-dashed border-default-300 p-4 text-center text-xs text-default-400">
                    尚未选择任何线路，请点击上方直连或中转线路标签进行勾选
                  </div>
                ) : (
                  <div className="space-y-2">
                    {selectedKeys.map((key) => {
                      const avail = lineMap.get(key);
                      const orig = originalItemMap.get(key);
                      const label = avail?.lineLabel || orig?.lineLabel || `线路 ${key}`;
                      const online = (avail?.nodeStatus ?? orig?.nodeStatus ?? 1) === 1;
                      const protocols = avail?.protocols || orig?.availableProtocols || orig?.protocols || [];
                      const draft: PackageLineDraft = drafts[key] || {
                        protocolMode: "all",
                        protocols,
                      };
                      const isRelay = (avail?.landingId ?? orig?.landingId ?? 0) > 0;
                      const nonSocksProtocols = protocols.filter(
                        (p) => !["socks", "http", "https"].includes(p.toLowerCase()),
                      );

                      return (
                        <div
                          key={key}
                          className="tms-subpanel rounded-lg border border-default-200 p-3 space-y-2"
                        >
                          <div className="flex items-center justify-between gap-2 flex-wrap">
                            <div className="flex items-center gap-2 min-w-0">
                              <span
                                className={`w-2 h-2 rounded-full shrink-0 ${online ? "bg-success" : "bg-danger"}`}
                                title={online ? "节点在线" : "节点离线"}
                              />
                              <Chip size="sm" variant="flat" color={isRelay ? "warning" : "primary"}>
                                {isRelay ? "中转" : "直连"}
                              </Chip>
                              <span className="text-sm font-medium truncate">{label}</span>
                              {avail && (
                                <span
                                  className={`text-xs ${avail.availablePortCount <= 5 ? "text-warning" : "text-default-400"}`}
                                >
                                  余 {avail.availablePortCount} 端口
                                </span>
                              )}
                              {!avail && (
                                <Chip size="sm" color="warning" variant="flat">原配置线路（当前未在线路池）</Chip>
                              )}
                            </div>
                            <div className="flex items-center gap-1.5">
                              <Button
                                size="sm"
                                variant={draft.protocolMode === "all" ? "solid" : "flat"}
                                color={draft.protocolMode === "all" ? "primary" : "default"}
                                className="h-7 min-w-0 px-2.5 text-xs"
                                onPress={() => updateProtocolMode(key, "all", protocols)}
                              >
                                全部协议
                              </Button>
                              <Button
                                size="sm"
                                variant={draft.protocolMode === "selected" ? "solid" : "flat"}
                                color={draft.protocolMode === "selected" ? "secondary" : "default"}
                                className="h-7 min-w-0 px-2.5 text-xs"
                                onPress={() => updateProtocolMode(key, "selected", protocols)}
                              >
                                指定协议
                              </Button>
                              <Button
                                size="sm"
                                variant="light"
                                color="danger"
                                className="h-7 min-w-0 px-2 text-xs"
                                onPress={() => setSelectedKeys((prev) => prev.filter((k) => k !== key))}
                              >
                                移除
                              </Button>
                            </div>
                          </div>

                          {draft.protocolMode === "selected" && (
                            <div className="pt-1 border-t border-divider space-y-2">
                              <div className="flex items-center justify-between gap-2 flex-wrap">
                                <span className="text-xs text-default-500">
                                  勾选需要下发的协议 ({draft.protocols.length}/{protocols.length})
                                </span>
                                <div className="flex gap-1.5">
                                  <Button
                                    size="sm"
                                    variant="flat"
                                    className="h-6 min-w-0 px-2 text-xs"
                                    onPress={() =>
                                      setDrafts((prev) => ({
                                        ...prev,
                                        [key]: { protocolMode: "selected", protocols: [...protocols] },
                                      }))
                                    }
                                  >
                                    全选
                                  </Button>
                                  {nonSocksProtocols.length > 0 && nonSocksProtocols.length < protocols.length && (
                                    <Button
                                      size="sm"
                                      variant="flat"
                                      className="h-6 min-w-0 px-2 text-xs"
                                      onPress={() =>
                                        setDrafts((prev) => ({
                                          ...prev,
                                          [key]: { protocolMode: "selected", protocols: [...nonSocksProtocols] },
                                        }))
                                      }
                                    >
                                      仅代理协议
                                    </Button>
                                  )}
                                </div>
                              </div>
                              <div className="flex flex-wrap gap-1.5">
                                {protocols.length === 0 ? (
                                  <span className="text-xs text-danger">该线路暂无可选协议</span>
                                ) : (
                                  protocols.map((proto) => {
                                    const active = draft.protocols.includes(proto);
                                    return (
                                      <Chip
                                        key={proto}
                                        size="sm"
                                        color={active ? "secondary" : "default"}
                                        variant={active ? "solid" : "bordered"}
                                        className="cursor-pointer select-none"
                                        onClick={() => toggleProtocol(key, proto, protocols)}
                                      >
                                        {active ? "✓ " : ""}{formatProtocolLabel(proto)}
                                      </Chip>
                                    );
                                  })
                                )}
                              </div>
                            </div>
                          )}
                        </div>
                      );
                    })}
                  </div>
                )}
              </div>

              {/* 同步与回收策略 */}
              <div className="tms-subpanel rounded-lg border border-default-200 bg-default-50/70 p-3 space-y-3">
                <div className="flex items-center justify-between gap-3 flex-wrap">
                  <div className="space-y-0.5">
                    <div className="text-sm font-medium text-foreground">
                      保存后立即差量同步已绑定成员
                    </div>
                    <div className="text-xs text-default-500">
                      当前变更：新增 {addedCount} 条 / 移除 {removedCount} 条；受影响成员 {memberCount} 人（已有线路原地复用 UUID 与公网端口）。
                    </div>
                  </div>
                  <Switch
                    size="sm"
                    isSelected={syncMembers}
                    onValueChange={setSyncMembers}
                    aria-label="保存后立即差量同步已绑定成员"
                  />
                </div>

                {removedCount > 0 && memberCount > 0 && (
                  <div className="pt-2 border-t border-divider space-y-1.5">
                    <RadioGroup
                      label="被移除线路的回收模式（仅对无其他有效套餐且无手工授权的归零线路生效）"
                      orientation="horizontal"
                      size="sm"
                      value={releaseMode}
                      onValueChange={(v) => setReleaseMode(v === "pause" ? "pause" : "delete")}
                    >
                      <Radio value="delete">彻底释放端口（默认）</Radio>
                      <Radio value="pause">仅暂停保留（保留 UUID/端口）</Radio>
                    </RadioGroup>
                  </div>
                )}
              </div>
            </>
          )}
        </ModalBody>
        <ModalFooter>
          <Button variant="light" onPress={onClose} isDisabled={saving}>
            取消
          </Button>
          <Button color="primary" isLoading={saving} isDisabled={loading || !canSave} onPress={handleSave}>
            保存线路配置
          </Button>
        </ModalFooter>
      </ModalContent>
    </Modal>
  );
}
