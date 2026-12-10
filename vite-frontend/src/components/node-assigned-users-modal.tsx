import { useEffect, useRef, useState } from "react";
import { Modal, ModalContent, ModalHeader, ModalBody, ModalFooter } from "@heroui/modal";
import { Button } from "@heroui/button";
import { Chip } from "@heroui/chip";
import { Input } from "@heroui/input";
import toast from "react-hot-toast";
import {
  getNodeUsers,
  setLineStatus,
  updateLine,
  deleteLine,
  unassignInboundUser,
  resetSubToken,
  resetSocksPassword,
} from "@/api";
import { copyTextToClipboard } from "@/utils/clipboard";
import { getSubBase } from "@/utils/sub-base";
import { SubQrToggle } from "@/components/sub-qr";
import { SocksNodesSection, SocksNodeItem } from "@/components/socks-nodes-card";
import { SubAccessLogsPanel } from "@/components/sub-access-logs-panel";
import { getLinePackageGrantWarning } from "@/utils/package-group";

const GB = 1024 * 1024 * 1024;
const fmtGB = (bytes: number) => `${((bytes || 0) / GB).toFixed(2)} GB`;
const fmtDate = (ms?: number | null) => (ms ? new Date(ms).toLocaleDateString() : "永久");

type StatusFilter = "all" | "normal" | "alert";

/**
 * 计算单条已分配用户线路的流量与到期预警状态。
 */
function getLineHealth(ln: any) {
  const stopped = ln.lineStatus === 0;
  const quotaBytes = ln.quotaGb > 0 ? ln.quotaGb * GB : 0;
  const flowRatio = quotaBytes > 0 ? (ln.flow || 0) / quotaBytes : 0;
  const isFlowExhausted = quotaBytes > 0 && flowRatio >= 1;
  const isFlowWarning = quotaBytes > 0 && flowRatio >= 0.8 && flowRatio < 1;

  const hasExp = Boolean(ln.lineExpTime);
  const leftMs = hasExp ? ln.lineExpTime - Date.now() : Infinity;
  const leftDays = hasExp ? Math.ceil(leftMs / 86400000) : Infinity;
  const isExpired = hasExp && leftMs <= 0;
  const isExpiringSoon = hasExp && leftMs > 0 && leftDays <= 7;

  const isAlert = stopped || isExpired || isExpiringSoon || isFlowExhausted || isFlowWarning;

  return {
    stopped,
    quotaBytes,
    flowRatio,
    isFlowExhausted,
    isFlowWarning,
    hasExp,
    leftDays,
    isExpired,
    isExpiringSoon,
    isAlert,
  };
}

/**
 * 查看/管理某节点线路下所有已分配用户的弹窗（超级管理员和该节点的节点管理员均可用）。
 */
export function NodeAssignedUsersModal({
  isOpen,
  onClose,
  nodeId,
  landingId,
  title,
}: {
  isOpen: boolean;
  onClose: () => void;
  nodeId: number | null;
  landingId?: number | null;
  title: string;
}) {
  const [loading, setLoading] = useState(false);
  const [items, setItems] = useState<any[]>([]);
  const [subBase, setSubBase] = useState<string>(window.location.origin);
  const [keyword, setKeyword] = useState<string>("");
  const [statusFilter, setStatusFilter] = useState<StatusFilter>("all");
  const loadSeqRef = useRef(0);

  const load = async () => {
    if (nodeId == null) return;
    const seq = ++loadSeqRef.current;
    setLoading(true);
    try {
      const [res, sb] = await Promise.all([getNodeUsers(nodeId, landingId ?? null), getSubBase()]);
      if (seq !== loadSeqRef.current) return;
      setSubBase(sb);
      if (res.code === 0) {
        setItems(Array.isArray(res.data) ? res.data : []);
      } else {
        toast.error(res.msg || "加载已分用户失败");
      }
    } catch {
      if (seq === loadSeqRef.current) {
        toast.error("加载已分用户失败");
      }
    } finally {
      if (seq === loadSeqRef.current) {
        setLoading(false);
      }
    }
  };

  useEffect(() => {
    if (isOpen && nodeId != null) {
      setKeyword("");
      setStatusFilter("all");
      load();
    }
  }, [isOpen, nodeId, landingId]);

  const subUrl = (token: string) => `${subBase}/api/v1/open_api/sub?token=${token}`;
  const clashUrl = (token: string) => `${subBase}/api/v1/open_api/clash?token=${token}`;

  const alertCount = items.filter((u) => getLineHealth(u).isAlert).length;
  const normalCount = items.length - alertCount;

  const kw = keyword.trim().toLowerCase();
  const filtered = items.filter((u) => {
    if (statusFilter === "normal" && getLineHealth(u).isAlert) return false;
    if (statusFilter === "alert" && !getLineHealth(u).isAlert) return false;
    if (!kw) return true;
    const baseFields = [u.userName, u.remark, u.tunnelName];
    if (baseFields.some((f) => String(f || "").toLowerCase().includes(kw))) return true;
    if (
      Array.isArray(u.grantedByPackages) &&
      u.grantedByPackages.some((pkgName: string) => String(pkgName || "").toLowerCase().includes(kw))
    ) {
      return true;
    }
    if (
      Array.isArray(u.protocols) &&
      u.protocols.some(
        (p: any) =>
          String(p.remark || "").toLowerCase().includes(kw) ||
          String(p.protocol || "").toLowerCase().includes(kw)
      )
    ) {
      return true;
    }
    if (
      Array.isArray(u.socksNodes) &&
      u.socksNodes.some(
        (s: any) =>
          String(s.remark || "").toLowerCase().includes(kw) ||
          String(s.name || "").toLowerCase().includes(kw)
      )
    ) {
      return true;
    }
    return false;
  });

  return (
    <Modal isOpen={isOpen} onClose={onClose} size="3xl" scrollBehavior="inside" backdrop="blur" placement="center">
      <ModalContent>
        <ModalHeader className="flex flex-wrap items-center justify-between gap-2 pr-8">
          <span>👥 已分配用户 — {title} ({items.length})</span>
          {items.length > 0 && (
            <div className="flex items-center gap-1.5 flex-wrap font-normal">
              <Chip size="sm" variant="flat" color="default">总数 {items.length}</Chip>
              <Chip size="sm" variant="flat" color="success">正常 {normalCount}</Chip>
              <Chip size="sm" variant="flat" color={alertCount > 0 ? "warning" : "default"}>
                预警/受限 {alertCount}
              </Chip>
            </div>
          )}
        </ModalHeader>
        <ModalBody className="space-y-3">
          {items.length > 0 && (
            <div className="flex flex-col sm:flex-row gap-2 sm:items-center">
              <Input
                size="sm"
                className="flex-1"
                placeholder="搜索用户名、备注或协议/隧道名称..."
                isClearable
                value={keyword}
                onValueChange={setKeyword}
              />
              <div className="flex items-center gap-1 shrink-0">
                <Button
                  size="sm"
                  variant={statusFilter === "all" ? "solid" : "flat"}
                  color={statusFilter === "all" ? "primary" : "default"}
                  onPress={() => setStatusFilter("all")}
                >
                  全部 ({items.length})
                </Button>
                <Button
                  size="sm"
                  variant={statusFilter === "normal" ? "solid" : "flat"}
                  color={statusFilter === "normal" ? "success" : "default"}
                  onPress={() => setStatusFilter("normal")}
                >
                  正常 ({normalCount})
                </Button>
                <Button
                  size="sm"
                  variant={statusFilter === "alert" ? "solid" : "flat"}
                  color={statusFilter === "alert" ? "warning" : "default"}
                  onPress={() => setStatusFilter("alert")}
                >
                  预警/受限 ({alertCount})
                </Button>
              </div>
            </div>
          )}

          {loading ? (
            <div className="text-center text-default-400 py-8">加载中...</div>
          ) : filtered.length === 0 ? (
            <div className="text-center text-default-400 py-8 space-y-2">
              <div>{items.length === 0 ? "这条线路还没有分配给任何用户" : "没有匹配的用户记录"}</div>
              {items.length > 0 && (
                <Button
                  size="sm"
                  variant="flat"
                  onPress={() => {
                    setKeyword("");
                    setStatusFilter("all");
                  }}
                >
                  重置筛选
                </Button>
              )}
            </div>
          ) : (
            filtered.map((ln) => {
              const health = getLineHealth(ln);
              const { stopped, quotaBytes, flowRatio, isFlowExhausted, isFlowWarning, hasExp, leftDays, isExpired, isExpiringSoon } = health;
              const socksNodes: SocksNodeItem[] = Array.isArray(ln.socksNodes) ? ln.socksNodes : [];
              const flowColor = isFlowExhausted ? "danger" : isFlowWarning ? "warning" : quotaBytes > 0 ? "success" : "default";
              const expColor = isExpired ? "danger" : isExpiringSoon ? "warning" : "default";
              return (
                <div
                  key={ln.userId}
                  className={`tms-subpanel border border-default-200 rounded-lg p-3 space-y-2.5 ${stopped ? "opacity-70" : ""}`}
                >
                  <div className="flex items-center gap-2 flex-wrap">
                    <button
                      type="button"
                      title="点击复制用户名"
                      className="font-semibold text-sm cursor-pointer hover:text-primary transition-colors text-left"
                      onClick={async () => {
                        (await copyTextToClipboard(String(ln.userName || "")))
                          ? toast.success(`已复制用户名: ${ln.userName}`)
                          : toast.error("复制失败");
                      }}
                    >
                      👤 {ln.userName}
                    </button>
                    {stopped && <Chip size="sm" color="danger" variant="flat">已停用</Chip>}
                    {Array.isArray(ln.grantedByPackages) &&
                      ln.grantedByPackages.map((pkgName: string) => (
                        <Chip
                          key={pkgName}
                          size="sm"
                          color="secondary"
                          variant="flat"
                          title="该线路由超级管理员通过套餐小组授予，请勿随意手工删停"
                        >
                          📦 套餐：{pkgName}
                        </Chip>
                      ))}
                    {ln.hasManualGrant && Array.isArray(ln.grantedByPackages) && ln.grantedByPackages.length > 0 && (
                      <Chip size="sm" color="default" variant="flat">
                        手工分配
                      </Chip>
                    )}
                    <Chip size="sm" variant="flat" color={flowColor}>
                      流量 {fmtGB(ln.flow)} / {ln.quotaGb > 0 ? `${ln.quotaGb} GB (${Math.round(flowRatio * 100)}%)` : "不限"}
                    </Chip>
                    <Chip size="sm" variant="flat" color={expColor}>
                      到期 {fmtDate(ln.lineExpTime)}
                      {hasExp && (isExpired ? " (已过期)" : isExpiringSoon ? ` (剩 ${leftDays} 天)` : "")}
                    </Chip>
                    <Chip size="sm" variant="flat" className="ml-auto">{ln.protocolCount} 协议</Chip>
                  </div>

                  {ln.subToken && (
                    <>
                      <Input
                        readOnly
                        size="sm"
                        value={subUrl(ln.subToken)}
                        onClick={(e: any) => e.target?.select?.()}
                      />
                      <div className="flex flex-wrap gap-1.5 items-center">
                        <Button
                          size="sm"
                          color="primary"
                          onPress={async () => {
                            (await copyTextToClipboard(subUrl(ln.subToken)))
                              ? toast.success("已复制订阅链接")
                              : toast.error("复制失败");
                          }}
                        >
                          复制订阅
                        </Button>
                        <SubQrToggle url={subUrl(ln.subToken)} />
                        <Button
                          size="sm"
                          variant="flat"
                          onPress={async () => {
                            (await copyTextToClipboard(clashUrl(ln.subToken)))
                              ? toast.success("已复制 Clash / Mihomo 订阅")
                              : toast.error("复制失败");
                          }}
                        >
                          Clash 版
                        </Button>
                        <Button
                          size="sm"
                          color="warning"
                          variant="light"
                          onPress={async () => {
                            if (!confirm(`确定重置「${ln.userName}」在此节点的订阅链接？旧链接将立即失效。`)) return;
                            const res = await resetSubToken({ userId: ln.userId, nodeId: ln.nodeId, landingId: ln.landingId ?? null });
                            if (res.code === 0) {
                              toast.success("已重置订阅链接");
                              load();
                            } else {
                              toast.error(res.msg || "重置失败");
                            }
                          }}
                        >
                          重置链接
                        </Button>
                        <div className="flex-1" />
                        <Button
                          size="sm"
                          variant="flat"
                          onPress={async () => {
                            const fRaw = prompt(`「${ln.userName}」流量额度(G, 0=不限)`, String(ln.quotaGb ?? 0));
                            if (fRaw === null) return;
                            if (fRaw.trim() === "") return toast.error("流量要填数字");
                            const flow = Number(fRaw.trim());
                            if (!Number.isFinite(flow) || flow < 0) return toast.error("流量要填数字");
                            const leftDays = ln.lineExpTime ? Math.max(0, Math.ceil((ln.lineExpTime - Date.now()) / 86400000)) : 0;
                            const dRaw = prompt("还有多少天到期(0=永久)", String(leftDays));
                            if (dRaw === null) return;
                            if (dRaw.trim() === "") return toast.error("天数要填数字");
                            const days = Number(dRaw.trim());
                            if (!Number.isFinite(days) || days < 0) return toast.error("天数要填数字");
                            const res = await updateLine(ln.userId, ln.nodeId, ln.landingId ?? null, {
                              flow,
                              expTime: days > 0 ? Date.now() + days * 86400000 : 0,
                            });
                            if (res.code === 0) {
                              toast.success("已更新配额/到期");
                              load();
                            } else {
                              toast.error(res.msg || "更新失败");
                            }
                          }}
                        >
                          续费
                        </Button>
                        <Button
                          size="sm"
                          variant="flat"
                          color={stopped ? "success" : "warning"}
                          onPress={async () => {
                            const to = stopped ? 1 : 0;
                            const pkgWarn = getLinePackageGrantWarning(ln.grantedByPackages, "停用");
                            if (to === 0 && pkgWarn) {
                              if (!confirm(`确定停用「${ln.userName}」在此节点的线路？${pkgWarn}`)) return;
                            }
                            const res = await setLineStatus(ln.userId, ln.nodeId, ln.landingId ?? null, to);
                            if (res.code === 0) {
                              toast.success(to === 0 ? "已停用" : "已恢复");
                              load();
                            } else {
                              toast.error(res.msg || "操作失败");
                            }
                          }}
                        >
                          {stopped ? "恢复" : "停用"}
                        </Button>
                        <Button
                          size="sm"
                          variant="light"
                          color="danger"
                          onPress={async () => {
                            const pkgWarn = getLinePackageGrantWarning(ln.grantedByPackages, "删除");
                            if (!confirm(`确定彻底收回「${ln.userName}」在此节点的全部 ${ln.protocolCount} 个协议？${pkgWarn}`)) return;
                            const res = await deleteLine(ln.userId, ln.nodeId, ln.landingId ?? null);
                            if (res.code === 0) {
                              toast.success("已收回该用户线路");
                              load();
                            } else {
                              toast.error(res.msg || "收回失败");
                            }
                          }}
                        >
                          删除
                        </Button>
                      </div>
                    </>
                  )}

                  {Array.isArray(ln.protocols) && ln.protocols.length > 0 && (
                    <div className="flex flex-wrap items-center gap-1.5">
                      <span className="text-xs text-default-400">已分协议:</span>
                      {ln.protocols.map((p: any) => (
                        <Chip
                          key={p.id}
                          size="sm"
                          variant="flat"
                          color={p.protocol === "socks" ? "warning" : "secondary"}
                          onClose={async () => {
                            const label = `${p.protocol.toUpperCase()}${p.remark ? ` (${p.remark})` : ""}`;
                            const pkgWarn = getLinePackageGrantWarning(ln.grantedByPackages, "删除单协议");
                            if (!confirm(`确定单独收回「${ln.userName}」的 ${label} 协议？${pkgWarn}`)) return;
                            const res = await unassignInboundUser(p.id);
                            if (res.code === 0) {
                              toast.success(`已收回 ${label}`);
                              load();
                            } else {
                              toast.error(res.msg || "收回失败");
                            }
                          }}
                        >
                          {p.protocol === "socks" ? "SOCKS5" : p.protocol === "shadowsocks" ? "SS-2022" : p.protocol.toUpperCase()}
                          {p.remark ? ` (${p.remark})` : ""}
                        </Chip>
                      ))}
                    </div>
                  )}

                  {socksNodes.length > 0 && (
                    <SocksNodesSection
                      nodes={socksNodes}
                      onResetPassword={async (item) => {
                        if (item.inboundUserId == null) return;
                        if (!confirm(`确定重置「${ln.userName}」的 SOCKS5 账号密码？旧凭据将立即失效。`)) return;
                        const res = await resetSocksPassword(item.inboundUserId);
                        if (res.code === 0) {
                          toast.success("已重置 SOCKS5 账号密码");
                          load();
                        } else {
                          toast.error(res.msg || "重置失败");
                        }
                      }}
                      onRemove={async (item) => {
                        if (item.inboundUserId == null) return;
                        const pkgWarn = getLinePackageGrantWarning(ln.grantedByPackages, "删除 SOCKS5 代理");
                        if (!confirm(`确定收回「${ln.userName}」的 SOCKS5 代理？${pkgWarn}`)) return;
                        const res = await unassignInboundUser(item.inboundUserId);
                        if (res.code === 0) {
                          toast.success("已收回 SOCKS5 代理");
                          load();
                        } else {
                          toast.error(res.msg || "收回失败");
                        }
                      }}
                    />
                  )}
                  <SubAccessLogsPanel key={`${ln.userId}-${ln.nodeId}`} userId={ln.userId} nodeId={ln.nodeId} compact />
                </div>
              );
            })
          )}
        </ModalBody>
        <ModalFooter>
          <Button variant="light" onPress={onClose}>关闭</Button>
        </ModalFooter>
      </ModalContent>
    </Modal>
  );
}
