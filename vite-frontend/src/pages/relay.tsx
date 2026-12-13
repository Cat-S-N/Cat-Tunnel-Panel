import { useState, useEffect, useMemo } from "react";
import { Card, CardBody } from "@heroui/card";
import { Button } from "@heroui/button";
import { Input, Textarea } from "@heroui/input";
import { Select, SelectItem } from "@heroui/select";
import { Modal, ModalContent, ModalHeader, ModalBody, ModalFooter } from "@heroui/modal";
import { Chip } from "@heroui/chip";
import { Autocomplete, AutocompleteItem } from "@heroui/autocomplete";
import { DatePicker } from "@heroui/date-picker";
import { parseDate } from "@internationalized/date";
import toast from "react-hot-toast";
import { toastResult } from "@/utils/partial-success";
import {
  getInboundList,
  getRelayTrafficRatios,
  updateRelayTrafficRatio,
  createInbound,
  oneClickRelay,
  testLanding,
  deleteInbound,
  deleteInboundsByNode,
  assignAllToUser,
  assignSelf,
  getMyLines,
  getNodeList,
  getAllUsers,
  getSpeedLimitList,
  getLandingList,
} from "@/api";
import { copyTextToClipboard } from "@/utils/clipboard";
import { SNI_PRESETS, DEFAULT_SNI, cleanSni } from "@/config/sni";
import { SubQr } from "@/components/sub-qr";
import { SocksNodesSection, SocksNodeItem } from "@/components/socks-nodes-card";
import { NodeAssignedUsersModal } from "@/components/node-assigned-users-modal";
import { getSubBase } from "@/utils/sub-base";
import { isAdmin } from "@/utils/auth";

/**
 * 中转(前置机协议 + 落地出口)· 机器卡模式。
 * 搭中转时当场填落地(粘贴分享链接/住宅socks)→ 经前置机测试通 → 保存搭建。
 * 车友连的还是前置机的订阅,只是出口 IP 在落地那台。
 */
export default function RelayPage() {
  const canEditRatio = isAdmin();
  const [inbounds, setInbounds] = useState<any[]>([]);
  const [nodes, setNodes] = useState<any[]>([]);
  const [users, setUsers] = useState<any[]>([]);
  const [speedRules, setSpeedRules] = useState<any[]>([]);
  const [landings, setLandings] = useState<any[]>([]);
  const [searchKeyword, setSearchKeyword] = useState("");
  const [statusFilter, setStatusFilter] = useState<"all" | "online" | "offline">("all");
  const [protoFilter, setProtoFilter] = useState<string>("all");
  const [trafficRatios, setTrafficRatios] = useState<Record<string, number> | null>(null);
  const [ratioForm, setRatioForm] = useState<{ nodeId: number; landingId: number; title: string; value: string } | null>(null);
  const [ratioSaving, setRatioSaving] = useState(false);

  const [buildOpen, setBuildOpen] = useState(false);
  const [buildForm, setBuildForm] = useState<any>({ nodeId: null, name: "", link: "", sni: DEFAULT_SNI });
  const [buildLoading, setBuildLoading] = useState(false);
  const [testLoading, setTestLoading] = useState(false);
  const [testResult, setTestResult] = useState<any>(null); // {ok, exitIp, latencyMs, skipped, msg}

  const [assignOpen, setAssignOpen] = useState(false);
  const [assignForm, setAssignForm] = useState<any>({ nodeId: null, nodeName: "", protocolCount: 0, userId: null, speedId: null, expDate: null, flowGb: null });
  const [assignLoading, setAssignLoading] = useState(false);

  // 查看/管理该中转线路已分配用户
  const [nodeUsersModal, setNodeUsersModal] = useState<{ open: boolean; nodeId: number | null; landingId: number | null; title: string }>({
    open: false,
    nodeId: null,
    landingId: null,
    title: "",
  });

  // 「我自己用」:一键把这条中转开给当前管理员自己,完事直接弹订阅链接
  const [selfLoading, setSelfLoading] = useState<string | null>(null);
  const [selfSubUrl, setSelfSubUrl] = useState<string>("");
  const [selfClashUrl, setSelfClashUrl] = useState<string>("");
  const [selfSocksNodes, setSelfSocksNodes] = useState<SocksNodeItem[]>([]);
  // 中转这边更容易混:同一台前置机可能有好几条落地,弹出来的链接域名部分还都一样
  const [selfLineName, setSelfLineName] = useState<string>("");
  const [selfOpen, setSelfOpen] = useState(false);

  // 中转线路单独补加协议
  const [addProtoOpen, setAddProtoOpen] = useState(false);
  const [addProtoForm, setAddProtoForm] = useState<any>({
    nodeId: null,
    landingId: null,
    lineLabel: "",
    protocol: "socks",
    sni: DEFAULT_SNI,
    dest: "",
    remark: "",
    wsPath: "",
    wsHost: "",
  });
  const [addProtoLoading, setAddProtoLoading] = useState(false);

  const [deletingInboundId, setDeletingInboundId] = useState<number | null>(null);
  const [clearingLineKey, setClearingLineKey] = useState<string | null>(null);

  const handleAssignSelf = async (nodeId: number, landingId: any, lineName?: string) => {
    if (selfLoading !== null) return;
    const key = `${nodeId}-${landingId}`;
    setSelfLoading(key);
    setSelfLineName(lineName || "");
    setSelfSocksNodes([]);
    try {
      const res = await assignSelf({ nodeId, relay: true, landingId });
      if (res.code === 0 && res.data?.subToken) {
        // 设了「订阅地址(给车友的)」就用它开头,没设 = 网页地址(和以前一样)
        const [sb, myRes] = await Promise.all([getSubBase(), getMyLines().catch(() => null)]);
        setSelfSubUrl(`${sb}/api/v1/open_api/sub?token=${res.data.subToken}`);
        setSelfClashUrl(`${sb}/api/v1/open_api/clash?token=${res.data.subToken}`);
        const allSocks: SocksNodeItem[] = myRes?.code === 0 && Array.isArray(myRes.data?.socksNodes)
          ? myRes.data.socksNodes
          : [];
        setSelfSocksNodes(allSocks.filter((s) => s.nodeId === nodeId && s.landingId === landingId));
        setSelfOpen(true);
        loadAll();
      } else {
        toast.error(res.msg || "开通失败");
      }
    } catch (e) {
      toast.error("开通失败");
    } finally {
      setSelfLoading(null);
    }
  };

  const openAddProto = (n: any, landingId: any, landingName: string) => {
    setAddProtoForm({
      nodeId: n.id,
      landingId,
      lineLabel: `${n.name} → ${landingName}`,
      protocol: "socks",
      sni: DEFAULT_SNI,
      dest: "",
      remark: "",
      wsPath: "",
      wsHost: "",
    });
    setAddProtoOpen(true);
  };

  const handleAddProto = async () => {
    if (addProtoLoading) return;
    const isReal = addProtoForm.protocol === "vless" || addProtoForm.protocol === "trojan";
    if (isReal && !addProtoForm.sni) return toast.error("Reality 协议需要填 SNI");
    const isWs = addProtoForm.protocol === "vmess-ws";
    const targetProto = isWs ? "vmess" : addProtoForm.protocol;
    const targetRemark = (addProtoForm.remark || "").trim();
    const dup = inbounds.some(
      (ib) =>
        ib.nodeId === addProtoForm.nodeId &&
        ib.landingId === addProtoForm.landingId &&
        ib.protocol === targetProto &&
        (ib.remark || "").trim() === targetRemark
    );
    if (dup && !window.confirm(`这条中转线路上已经有一个「${protoLabel(targetProto)}」协议，确定要再新建一个重复协议吗？`)) {
      return;
    }
    setAddProtoLoading(true);
    try {
      const payload: any = {
        nodeId: addProtoForm.nodeId,
        landingId: addProtoForm.landingId,
        protocol: targetProto,
        remark: addProtoForm.remark,
      };
      if (isWs) {
        payload.transport = "ws";
        payload.wsPath = addProtoForm.wsPath || "";
        payload.wsHost = addProtoForm.wsHost || "";
      }
      if (isReal) {
        payload.sni = cleanSni(addProtoForm.sni);
        payload.dest = addProtoForm.dest;
      }
      const res = await createInbound(payload);
      if (res.code === 0) {
        toast.success("中转协议已添加");
        setAddProtoOpen(false);
        loadAll();
      } else {
        toast.error(res.msg || "添加失败");
      }
    } catch (e) {
      toast.error("添加失败");
    }
    setAddProtoLoading(false);
  };

  const loadAll = async () => {
    try {
      const [ib, nd, us, sp, ld] = await Promise.all([
        getInboundList(),
        getNodeList(),
        getAllUsers(),
        getSpeedLimitList(),
        getLandingList(),
      ]);
      if (ib.code === 0) setInbounds(ib.data || []);
      if (nd.code === 0) setNodes(nd.data || []);
      if (us.code === 0) {
        const d: any = us.data;
        setUsers(Array.isArray(d) ? d : (d && d.records ? d.records : []));
      }
      if (sp.code === 0) setSpeedRules(sp.data || []);
      if (ld.code === 0) setLandings(ld.data || []);
    } catch (e) {
      toast.error("加载失败");
    }
  };

  const saveRatio = async () => {
    if (!ratioForm || ratioSaving) return;
    const { nodeId, landingId, value } = ratioForm;
    const text = value.trim();
    const trafficRatio = text === "" ? null : Number(text);
    if (trafficRatio !== null && (!/^\d+(?:\.\d)?$/.test(text) || trafficRatio > 100)) {
      toast.error("流量倍率须在 0–100 之间，最多一位小数");
      return;
    }
    setRatioSaving(true);
    try {
      const r = await updateRelayTrafficRatio({ nodeId, landingId, trafficRatio });
      if (r.code !== 0) {
        toast.error(r.msg || "保存倍率失败");
        return;
      }
      setTrafficRatios((previous) => {
        const next = { ...previous };
        const key = `${nodeId}-${landingId}`;
        if (trafficRatio === null) delete next[key];
        else next[key] = trafficRatio;
        return next;
      });
      setRatioForm(null);
      toast.success("倍率已保存");
    } catch {
      toast.error("保存倍率失败");
    } finally {
      setRatioSaving(false);
    }
  };

  useEffect(() => {
    loadAll();
    if (canEditRatio) {
      getRelayTrafficRatios().then((r) => {
        if (r.code === 0) {
          setTrafficRatios(Object.fromEntries((r.data || []).map(
            (item: { nodeId: number; landingId: number; trafficRatio: number }) =>
              [`${item.nodeId}-${item.landingId}`, item.trafficRatio],
          )));
        } else {
          toast.error(r.msg || "加载流量倍率失败");
        }
      }).catch(() => toast.error("加载流量倍率失败"));
    }
  }, [canEditRatio]);

  const protoLabel = (p: string) =>
    (({ vless: "VLESS-Reality", trojan: "Trojan-Reality", vmess: "VMess", shadowsocks: "Shadowsocks-2022", hysteria2: "Hysteria2", tuic: "TUIC", anytls: "AnyTLS", socks: "SOCKS5", http: "HTTP", https: "HTTPS" } as any)[p] || p);
  const landingById = (id: any) => landings.find((l) => l.id === id);

  const handleTest = async () => {
    if (testLoading || buildLoading) return;
    if (!buildForm.nodeId) return toast.error("先选前置机(要经它测落地)");
    if (!buildForm.link) return toast.error("先粘贴落地链接");
    setTestLoading(true);
    setTestResult(null);
    try {
      const res = await testLanding(buildForm.nodeId, buildForm.link);
      if (res.code === 0) {
        setTestResult(res.data);
        if (res.data?.skipped) toast.success(res.data?.msg || "格式已校验");
        else if (res.data?.ok) toast.success(`通了,出口 IP ${res.data?.exitIp}`);
      } else {
        setTestResult({ ok: false, msg: res.msg });
        toast.error(res.msg || "测试失败");
      }
    } catch (e) {
      toast.error("测试失败");
    } finally {
      setTestLoading(false);
    }
  };

  const handleBuild = async () => {
    if (buildLoading) return;
    if (!buildForm.nodeId) return toast.error("请选择前置机");
    if (!buildForm.link) return toast.error("请粘贴落地链接");
    setBuildLoading(true);
    try {
      const res = await oneClickRelay(buildForm.nodeId, buildForm.link, buildForm.name, cleanSni(buildForm.sni));
      // 同 inbound 页:半成功(「中转已入库,但下发配置失败」「中断…已成功 N 个」)
      // 协议是真建出来了,不该报红条、不该把弹窗晾着让人再点一次。
      if (toastResult(res, "一键搭中转完成:整机协议已建好,出口走落地", "搭建失败", toast)) {
        setBuildOpen(false);
      }
      loadAll(); // 真失败也刷,列表要回到面板真实的样子
    } catch (e) {
      toast.error("搭建失败");
    } finally {
      setBuildLoading(false);
    }
  };

  const openNodeAssign = (n: any, landingId: any, landingName: string, lineInbounds: any[]) => {
    setAssignForm({
      nodeId: n.id,
      nodeName: n.name,
      landingId,
      landingName,
      protocolCount: lineInbounds.length,
      inbounds: lineInbounds,
      inboundIds: lineInbounds.map((ib: any) => ib.id),
      userId: null,
      speedId: null,
      expDate: null,
      flowGb: null,
    });
    setAssignOpen(true);
  };

  const toggleAssignInbound = (id: number) => {
    setAssignForm((prev: any) => {
      const exists = (prev.inboundIds || []).includes(id);
      return {
        ...prev,
        inboundIds: exists
          ? prev.inboundIds.filter((x: number) => x !== id)
          : [...(prev.inboundIds || []), id],
      };
    });
  };

  const handleNodeAssign = async () => {
    if (assignLoading) return;
    if (!assignForm.userId) return toast.error("请选择车友");
    if (!assignForm.inboundIds || assignForm.inboundIds.length === 0) {
      return toast.error("请至少选择一个协议");
    }
    if (
      assignForm.flowGb !== null &&
      assignForm.flowGb !== undefined &&
      (!Number.isFinite(assignForm.flowGb) || assignForm.flowGb < 0)
    ) {
      return toast.error("流量配额必须为不小于 0 的数字");
    }
    setAssignLoading(true);
    try {
      const payload: any = {
        userId: assignForm.userId,
        nodeId: assignForm.nodeId,
        relay: true,
        landingId: assignForm.landingId,
        inboundIds: assignForm.inboundIds,
      };
      if (assignForm.speedId) payload.speedId = assignForm.speedId;
      // 到期直接选日期(当天 23:59:59 截止),续费就是把日期往后改
      if (assignForm.expDate) payload.expTime = new Date(`${assignForm.expDate}T23:59:59`).getTime();
      if (assignForm.flowGb !== null && assignForm.flowGb !== undefined) {
        payload.flow = Math.round(assignForm.flowGb); // 单位 GB(线路配额按 GB 存，0 = 不单独限)
      }
      const res = await assignAllToUser(payload);
      if (res.code === 0) {
        {
          const a = res.data?.assigned ?? 0, u = res.data?.updated ?? 0;
          const warnMsg = res.data?.firstError;
          if (warnMsg) {
            toast.error(`已保存分配，但节点同步告警：${warnMsg}`);
          } else {
            toast.success(
              a > 0
                ? `已分配 ${a} 个协议` + (u ? `,更新 ${u} 个` : "") + " · 订阅去「用户管理」拿"
                : u > 0
                ? `已更新这条中转的限速/到期/流量(${u} 个协议)`
                : "配额和到期已更新"
            );
          }
        }
        setAssignOpen(false);
        loadAll();
      } else {
        toast.error(res.msg || "分配失败");
      }
    } catch (e) {
      toast.error("分配失败");
    } finally {
      setAssignLoading(false);
    }
  };

  const handleDeleteInbound = async (ib: any, labelPrefix: string) => {
    if (deletingInboundId !== null || clearingLineKey !== null) return;
    const label = `${protoLabel(ib.protocol)}${ib.remark ? ` (${ib.remark})` : ""}`;
    if (!window.confirm(`确定删除「${labelPrefix}」上的单个协议【${label}】？\n（该协议已分配的用户转发会一并清理，其它协议不受影响）`)) return;
    setDeletingInboundId(ib.id);
    try {
      const res = await deleteInbound(ib.id);
      if (res.code === 0) {
        toast.success(`已删除协议 ${label}`);
        loadAll();
      } else {
        toast.error(res.msg || "删除失败");
      }
    } catch {
      toast.error("删除失败，请重试");
    } finally {
      setDeletingInboundId(null);
    }
  };

  const handleClearNode = async (nodeId: number, nodeName: string, landingId: any, landingName: string) => {
    if (clearingLineKey !== null || deletingInboundId !== null) return;
    if (!window.confirm(`确定清空「${nodeName} → ${landingName}」这条中转?(连带其转发/用户;直连和其它落地不受影响)`)) return;
    setClearingLineKey(`${nodeId}-${landingId ?? ""}`);
    try {
      const res = await deleteInboundsByNode(nodeId, true, landingId);
      if (res.code === 0) {
        toast.success("已清空该条中转");
        loadAll();
      } else {
        toast.error(res.msg || "清空失败");
      }
    } catch {
      toast.error("清空失败，请重试");
    } finally {
      setClearingLineKey(null);
    }
  };

  // 中转线路 = 每(前置机 × 落地)一条卡
  const relayLines: any[] = [];
  nodes.forEach((n) => {
    const relayIbs = inbounds.filter((ib) => ib.nodeId === n.id && ib.landingId);
    const lids = Array.from(new Set(relayIbs.map((ib) => ib.landingId)));
    lids.forEach((lid) => {
      relayLines.push({ node: n, landingId: lid, inbounds: relayIbs.filter((ib) => ib.landingId === lid) });
    });
  });

  const relayStats = useMemo(() => {
    let online = 0;
    let offline = 0;
    let totalProtocols = 0;
    for (const ln of relayLines) {
      if (ln.node.status === 1) online += 1;
      else offline += 1;
      totalProtocols += ln.inbounds.length;
    }
    return { total: relayLines.length, online, offline, totalProtocols };
  }, [relayLines]);

  const availableProtos = useMemo(() => {
    const set = new Set<string>();
    for (const ln of relayLines) {
      for (const ib of ln.inbounds) {
        if (ib.protocol) set.add(String(ib.protocol));
      }
    }
    return Array.from(set);
  }, [relayLines]);

  const filteredRelayLines = useMemo(() => {
    const kw = searchKeyword.trim().toLowerCase();
    return relayLines.filter((ln) => {
      const n = ln.node;
      if (statusFilter === "online" && n.status !== 1) return false;
      if (statusFilter === "offline" && n.status === 1) return false;
      if (protoFilter !== "all" && !ln.inbounds.some((ib: any) => ib.protocol === protoFilter)) {
        return false;
      }
      if (!kw) return true;
      const l = landingById(ln.landingId);
      const landingName = l ? `${l.name} ${l.type}` : "";
      const protoText = ln.inbounds.map((ib: any) => `${ib.protocol || ""} ${ib.remark || ""}`).join(" ");
      const fields = [n.name, n.ip, n.serverIp, landingName, protoText];
      return fields.some((f) => f && String(f).toLowerCase().includes(kw));
    });
  }, [relayLines, statusFilter, protoFilter, searchKeyword, landings]);

  return (
    <div className="p-4 space-y-4">
      <div className="flex justify-between items-center flex-wrap gap-2">
        <div className="flex flex-wrap items-center gap-2">
          <h1 className="text-xl font-bold">中转</h1>
          <Chip size="sm" variant="flat" color="default">
            总线路：{relayStats.total}
          </Chip>
          <Chip size="sm" variant="flat" color="success">
            在线：{relayStats.online}
          </Chip>
          <Chip size="sm" variant="flat" color={relayStats.offline > 0 ? "danger" : "default"}>
            离线：{relayStats.offline}
          </Chip>
          <Chip size="sm" variant="flat" color="primary">
            总协议：{relayStats.totalProtocols}
          </Chip>
        </div>
        <Button
          color="secondary"
          onPress={() => {
            setBuildForm({ nodeId: null, name: "", link: "", sni: DEFAULT_SNI });
            setTestResult(null);
            setBuildOpen(true);
          }}
        >
          ⚡ 搭中转
        </Button>
      </div>

      <div className="text-xs text-default-500">
        中转 = 前置机搭协议(抗封锁),流量经「落地」出网。车友连的还是前置机的订阅,只是出口 IP 换成落地那台的。分配/限速/订阅与协议管理完全一致。
      </div>

      {relayLines.length > 0 && (
        <div className="flex flex-wrap items-center gap-2">
          <Input
            size="sm"
            className="w-full sm:w-60"
            placeholder="搜索前置机 / 落地 / IP / 协议"
            isClearable
            value={searchKeyword}
            onValueChange={setSearchKeyword}
            onClear={() => setSearchKeyword("")}
          />
          <div className="flex items-center gap-1">
            {(
              [
                { key: "all", label: "全部" },
                { key: "online", label: "在线" },
                { key: "offline", label: "离线" },
              ] as const
            ).map((item) => (
              <Button
                key={item.key}
                size="sm"
                variant={statusFilter === item.key ? "solid" : "flat"}
                color={
                  statusFilter === item.key
                    ? item.key === "online"
                      ? "success"
                      : item.key === "offline"
                      ? "danger"
                      : "primary"
                    : "default"
                }
                onPress={() => setStatusFilter(item.key)}
              >
                {item.label}
              </Button>
            ))}
          </div>
          {availableProtos.length > 0 && (
            <div className="flex flex-wrap items-center gap-1">
              <Button
                size="sm"
                variant={protoFilter === "all" ? "solid" : "flat"}
                color={protoFilter === "all" ? "secondary" : "default"}
                onPress={() => setProtoFilter("all")}
              >
                全部协议
              </Button>
              {availableProtos.map((p) => (
                <Button
                  key={p}
                  size="sm"
                  variant={protoFilter === p ? "solid" : "flat"}
                  color={protoFilter === p ? "secondary" : "default"}
                  onPress={() => setProtoFilter(p)}
                >
                  {protoLabel(p)}
                </Button>
              ))}
            </div>
          )}
        </div>
      )}

      {/* 每(前置机 × 落地)一张卡 = 一条中转线路 */}
      {relayLines.length > 0 && filteredRelayLines.length === 0 ? (
        <Card>
          <CardBody className="text-center py-12 space-y-3">
            <div className="text-sm font-medium text-foreground">无匹配中转线路</div>
            <div className="text-xs text-default-500">当前筛选或搜索条件下没有匹配的中转线路</div>
            <div>
              <Button
                size="sm"
                color="primary"
                variant="flat"
                onPress={() => {
                  setSearchKeyword("");
                  setStatusFilter("all");
                  setProtoFilter("all");
                }}
              >
                重置筛选
              </Button>
            </div>
          </CardBody>
        </Card>
      ) : (
      <div className="grid gap-3 md:grid-cols-2">
        {filteredRelayLines.map((ln) => {
          const n = ln.node;
          const l = landingById(ln.landingId);
          const landingName = l ? `${l.name}(${l.type})` : `落地#${ln.landingId}`;
          const online = n.status === 1;
          const trafficRatio = trafficRatios?.[`${n.id}-${ln.landingId}`];
          const firstIp = n.ip ? String(n.ip).split(",")[0].trim() : (n.serverIp || "");
          return (
            <Card key={`${n.id}-${ln.landingId}`}>
              <CardBody className="space-y-3">
                <div className="flex items-center gap-2">
                  <span className="text-lg font-semibold truncate">🖥️ {n.name}</span>
                  <Chip size="sm" variant="flat" color={online ? "success" : "default"}>{online ? "在线" : "离线"}</Chip>
                  <Chip size="sm" variant="flat" color="primary" className="ml-auto">{ln.inbounds.length} 协议</Chip>
                </div>
                {firstIp && <div className="text-xs text-default-500 font-mono">前置机 {firstIp}</div>}
                <div className="flex flex-wrap items-center gap-1 text-xs">
                  <span className="text-default-500">落地 →</span>
                  <Chip size="sm" variant="flat" color="warning">{landingName}</Chip>
                  {trafficRatios !== null && (
                    <Button
                      size="sm"
                      variant="light"
                      onPress={() => setRatioForm({
                        nodeId: n.id, landingId: ln.landingId, title: `${n.name} → ${landingName}`,
                        value: trafficRatio == null ? "" : String(trafficRatio),
                      })}
                    >
                      流量倍率 · {trafficRatio == null ? "沿用隧道" : `${trafficRatio}×`}
                    </Button>
                  )}
                </div>
                <div className="flex flex-wrap gap-1">
                  {ln.inbounds.map((ib: any) => (
                    <Chip
                      key={ib.id}
                      size="sm"
                      variant="flat"
                      color={ib.protocol === "socks" ? "warning" : "secondary"}
                      onClose={() => handleDeleteInbound(ib, `${n.name} → ${landingName}`)}
                    >
                      {protoLabel(ib.protocol)}{ib.remark ? ` (${ib.remark})` : ""}
                    </Chip>
                  ))}
                </div>
                <div className="flex flex-wrap gap-2">
                  <Button size="sm" color="primary" className="flex-1" onPress={() => openNodeAssign(n, ln.landingId, landingName, ln.inbounds)}>
                    👤 分配用户
                  </Button>
                  <Button
                    size="sm"
                    color="secondary"
                    variant="flat"
                    onPress={() => setNodeUsersModal({ open: true, nodeId: n.id, landingId: ln.landingId, title: `${n.name} → ${landingName}` })}
                  >
                    👥 已分用户
                  </Button>
                  {/* 自己用不必先建车友:一键开给当前管理员,不限速不限量不到期 */}
                  <Button
                    size="sm"
                    color="success"
                    variant="flat"
                    isLoading={selfLoading === `${n.id}-${ln.landingId}`}
                    onPress={() => handleAssignSelf(n.id, ln.landingId, `${n.name} → ${landingName}`)}
                  >
                    🔑 我自己用
                  </Button>
                  <Button size="sm" color="secondary" variant="flat" onPress={() => openAddProto(n, ln.landingId, landingName)}>
                    + 协议
                  </Button>
                  <Button size="sm" color="danger" variant="flat" onPress={() => handleClearNode(n.id, n.name, ln.landingId, landingName)}>
                    清空该条
                  </Button>
                </div>
              </CardBody>
            </Card>
          );
        })}
      </div>
      )}
      {relayLines.length === 0 && (
        <div className="text-center text-default-400 py-8">
          还没有中转。点右上角「⚡ 搭中转」→ 选前置机 + 粘贴落地(住宅 socks 或协议链接)→ 测试通 → 搭建。
        </div>
      )}

      {/* 「我自己用」结果:直接把订阅链接给出来 */}
      <Modal isOpen={selfOpen} onClose={() => setSelfOpen(false)} size="2xl" scrollBehavior="inside">
        <ModalContent>
          <ModalHeader className="flex flex-col gap-1">
            <span>🔑 已开给你自己(不限速 · 不限流量 · 不限到期)</span>
            {selfLineName && (
              <span className="text-sm font-normal text-default-500">
                线路:<b className="text-foreground">{selfLineName}</b>
              </span>
            )}
          </ModalHeader>
          <ModalBody className="space-y-2">
            <div className="text-sm text-default-500">
              这条中转订阅是给你自己用的,复制到客户端就能用,出口走落地。以后在「我的订阅」页也能找到。
            </div>
            <div className="tms-inline-panel text-xs text-default-400 bg-default-100 rounded-lg px-3 py-2">
              💡 链接前半段是<b>面板地址</b>,所以每条线路点出来都一样 —— 真正区分线路的是末尾的
              <b> token</b>。拉下来的节点才是这条线路的。
            </div>
            <Input
              readOnly
              value={selfSubUrl}
              onClick={(e: any) => { if (e.target?.select) e.target.select(); }}
            />
            <SubQr url={selfSubUrl} />
            {selfSocksNodes.length > 0 && <SocksNodesSection nodes={selfSocksNodes} />}
          </ModalBody>
          <ModalFooter className="flex-wrap gap-2">
            <Button variant="light" onPress={() => setSelfOpen(false)}>关闭</Button>
            {selfClashUrl && (
              <Button
                variant="flat"
                onPress={async () => {
                  (await copyTextToClipboard(selfClashUrl))
                    ? toast.success("已复制 Clash / Mihomo 订阅链接")
                    : toast.error("复制失败,请手动复制");
                }}
              >
                复制 Clash / Mihomo 版
              </Button>
            )}
            <Button
              color="primary"
              onPress={async () => {
                (await copyTextToClipboard(selfSubUrl))
                  ? toast.success("已复制订阅链接")
                  : toast.error("复制失败,点框内已全选,按 Ctrl+C");
              }}
            >
              复制订阅链接
            </Button>
          </ModalFooter>
        </ModalContent>
      </Modal>

      {/* 分配用户(复用协议管理的整机分配) */}
      <Modal isOpen={assignOpen} onClose={() => setAssignOpen(false)} scrollBehavior="inside">
        <ModalContent>
          <ModalHeader>👤 中转分配「{assignForm.nodeName} → {assignForm.landingName}」</ModalHeader>
          <ModalBody className="space-y-3">
            <div className="text-sm text-default-500">
              勾选要分给车友的协议（已选 <b>{(assignForm.inboundIds || []).length} / {assignForm.protocolCount} 个</b>），出口走 {assignForm.landingName}。分配完到「用户管理」拿这条中转订阅链接。
            </div>
            <Select
              label="子账号(车友)"
              placeholder="选一个车友"
              selectedKeys={assignForm.userId ? [String(assignForm.userId)] : []}
              onSelectionChange={(k) => setAssignForm({ ...assignForm, userId: Number(Array.from(k)[0]) })}
            >
              {users.map((u) => (<SelectItem key={u.id}>{u.user}</SelectItem>))}
            </Select>
            <div className="tms-subpanel space-y-2 rounded-lg border border-default-200 p-3">
              <div className="flex items-center justify-between gap-2 flex-wrap">
                <span className="text-xs font-medium text-default-600">
                  选择协议 ({(assignForm.inboundIds || []).length}/{assignForm.protocolCount})
                </span>
                <div className="flex gap-1.5">
                  <Button
                    size="sm"
                    variant="flat"
                    className="h-6 min-w-0 px-2 text-xs"
                    onPress={() => setAssignForm((p: any) => ({ ...p, inboundIds: (p.inbounds || []).map((ib: any) => ib.id) }))}
                  >
                    全选
                  </Button>
                  <Button
                    size="sm"
                    variant="light"
                    className="h-6 min-w-0 px-2 text-xs"
                    onPress={() => setAssignForm((p: any) => ({ ...p, inboundIds: [] }))}
                  >
                    清空
                  </Button>
                </div>
              </div>
              <div className="flex flex-wrap gap-1.5">
                {(assignForm.inbounds || []).map((ib: any) => {
                  const selected = (assignForm.inboundIds || []).includes(ib.id);
                  return (
                    <Chip
                      key={ib.id}
                      size="sm"
                      color={selected ? (ib.protocol === "socks" ? "secondary" : "primary") : "default"}
                      variant={selected ? "solid" : "bordered"}
                      className="cursor-pointer select-none"
                      onClick={() => toggleAssignInbound(ib.id)}
                    >
                      {selected ? "✓ " : ""}{protoLabel(ib.protocol)}{ib.remark ? ` (${ib.remark})` : ""}
                    </Chip>
                  );
                })}
              </div>
            </div>
            <Select
              label="限速规则(可空)"
              placeholder="不限速"
              selectedKeys={assignForm.speedId ? [String(assignForm.speedId)] : []}
              onSelectionChange={(k) => setAssignForm({ ...assignForm, speedId: Number(Array.from(k)[0]) })}
            >
              {speedRules.map((s) => (<SelectItem key={s.id}>{s.name}</SelectItem>))}
            </Select>
            <DatePicker
              label="到期日期(留空=永久)"
              value={assignForm.expDate ? parseDate(assignForm.expDate) as any : null}
              onChange={(d: any) => setAssignForm({
                ...assignForm,
                expDate: d ? `${d.year}-${String(d.month).padStart(2, "0")}-${String(d.day).padStart(2, "0")}` : null,
              })}
              showMonthAndYearPickers
              className="cursor-pointer"
              description="到这天 23:59 自动停;续费直接把日期往后改再点一次分配"
            />
            <Input
              type="number"
              min="0"
              label="这条中转的流量配额(GB,留空=不单独限)"
              value={assignForm.flowGb === null || assignForm.flowGb === undefined ? "" : String(assignForm.flowGb)}
              onChange={(e) => setAssignForm({ ...assignForm, flowGb: e.target.value.trim() === "" ? null : Number(e.target.value) })}
              description="中转走落地流量成本高,建议单独设:超了只停这条中转,车友的直连线路照用"
            />
          </ModalBody>
          <ModalFooter>
            <Button variant="light" onPress={() => setAssignOpen(false)}>关闭</Button>
            <Button color="primary" isLoading={assignLoading} onPress={handleNodeAssign}>分配</Button>
          </ModalFooter>
        </ModalContent>
      </Modal>

      {/* 搭中转:选前置机 + 内联填落地 + 测试 + 搭建 */}
      <Modal isOpen={buildOpen} onClose={() => setBuildOpen(false)} size="2xl">
        <ModalContent>
          <ModalHeader>⚡ 搭中转</ModalHeader>
          <ModalBody className="space-y-3">
            <div className="text-sm text-default-500">
              选前置机 + 填落地出口 → 测试通了 → 搭建。前置机上建全套协议,流量经落地出网。
            </div>
            <Select
              label="前置机(客户端连的那台)"
              placeholder="选一台前置机(需在线)"
              selectedKeys={buildForm.nodeId ? [String(buildForm.nodeId)] : []}
              onSelectionChange={(k) => { setBuildForm({ ...buildForm, nodeId: Number(Array.from(k)[0]) }); setTestResult(null); }}
            >
              {nodes.map((n) => (<SelectItem key={n.id}>{n.name}</SelectItem>))}
            </Select>
            <Input
              label="落地名称(自己起)"
              placeholder="如 泰国住宅"
              value={buildForm.name}
              onChange={(e) => setBuildForm({ ...buildForm, name: e.target.value })}
            />
            <Textarea
              label="落地出口(粘贴)"
              placeholder="住宅socks: IP:端口:账号:密码    协议节点: ss:// / vmess:// / vless:// / trojan:// / hysteria2://"
              minRows={2}
              value={buildForm.link}
              onChange={(e) => { setBuildForm({ ...buildForm, link: e.target.value }); setTestResult(null); }}
              description="住宅 socks 直接填 IP:端口:账号:密码;机场/别人节点整条分享链接粘进来。测试会经前置机试连、显示出口 IP"
            />
            <div className="flex items-center gap-2">
              <Button size="sm" variant="flat" color="secondary" isLoading={testLoading} onPress={handleTest}>🔌 测试落地</Button>
              {testResult && (
                testResult.skipped ? (
                  <span className="text-xs text-default-500">{testResult.msg}</span>
                ) : testResult.ok ? (
                  <span className="text-xs text-success">✅ 通了 · 出口 IP <b className="font-mono">{testResult.exitIp}</b> · {testResult.latencyMs}ms</span>
                ) : (
                  <span className="text-xs text-danger">❌ {testResult.msg || "不通"}</span>
                )
              )}
            </div>
            {/* Reality 借壳域名:建在前置机上的协议用,给个常用列表也允许自己输 */}
            <Autocomplete
              label="伪装域名(Reality 借壳)"
              allowsCustomValue
              defaultItems={SNI_PRESETS}
              inputValue={buildForm.sni}
              onInputChange={(v) => setBuildForm({ ...buildForm, sni: v })}
              onSelectionChange={(k) => { if (k) setBuildForm({ ...buildForm, sni: String(k) }); }}
              description="只影响前置机上 VLESS / Trojan 这两个 Reality 协议。可以直接输入别的域名;别用 www.microsoft.com(它上了后量子,握不上手)"
            >
              {(item: any) => <AutocompleteItem key={item.value} description={item.desc || undefined}>{item.label}</AutocompleteItem>}
            </Autocomplete>
          </ModalBody>
          <ModalFooter>
            <Button variant="light" onPress={() => setBuildOpen(false)}>取消</Button>
            <Button color="secondary" isLoading={buildLoading} onPress={handleBuild}>保存并搭建</Button>
          </ModalFooter>
        </ModalContent>
      </Modal>
      {/* 给中转线路单独补加一个协议 */}
      <Modal isOpen={addProtoOpen} onClose={() => setAddProtoOpen(false)}>
        <ModalContent>
          <ModalHeader>+ 给中转线路加协议（{addProtoForm.lineLabel}）</ModalHeader>
          <ModalBody className="space-y-3">
            <Select
              label="协议"
              maxListboxHeight={520}
              selectedKeys={[addProtoForm.protocol]}
              onSelectionChange={(k) => setAddProtoForm({ ...addProtoForm, protocol: String(Array.from(k)[0]) })}
            >
              <SelectItem key="vless">VLESS-Reality(无域名,推荐)</SelectItem>
              <SelectItem key="trojan">Trojan-Reality(无域名)</SelectItem>
              <SelectItem key="vmess">VMess(无域名,兼容老客户端)</SelectItem>
              <SelectItem key="vmess-ws">VMess + WebSocket(可挂 CDN/反代)</SelectItem>
              <SelectItem key="hysteria2">Hysteria2(QUIC,快,自签证书)</SelectItem>
              <SelectItem key="tuic">TUIC(QUIC,自签证书)</SelectItem>
              <SelectItem key="anytls">AnyTLS(自签证书)</SelectItem>
              <SelectItem key="shadowsocks">Shadowsocks-2022(无TLS,全客户端通用)</SelectItem>
              <SelectItem key="socks">SOCKS5(账号密码认证,独立展示不进订阅)</SelectItem>
              <SelectItem key="http">HTTP 代理(账号密码认证,独立展示不进订阅)</SelectItem>
              <SelectItem key="https">HTTPS 代理(自签TLS+账号密码,独立展示不进订阅)</SelectItem>
            </Select>
            {addProtoForm.protocol === "vmess-ws" && (
              <>
                <Input
                  label="WebSocket 路径"
                  placeholder="留空自动随机,如 /a1b2c3d4"
                  value={addProtoForm.wsPath || ""}
                  onChange={(e) => setAddProtoForm({ ...addProtoForm, wsPath: e.target.value })}
                />
                <Input
                  label="Host 头(可选)"
                  placeholder="套 CDN 时填你的域名,直连留空"
                  value={addProtoForm.wsHost || ""}
                  onChange={(e) => setAddProtoForm({ ...addProtoForm, wsHost: e.target.value })}
                />
              </>
            )}
            {(addProtoForm.protocol === "vless" || addProtoForm.protocol === "trojan") && (
              <>
                <Autocomplete
                  label="伪装域名(Reality 借壳)"
                  allowsCustomValue
                  defaultItems={SNI_PRESETS}
                  inputValue={addProtoForm.sni}
                  onInputChange={(v) => setAddProtoForm({ ...addProtoForm, sni: v })}
                  onSelectionChange={(k) => { if (k) setAddProtoForm({ ...addProtoForm, sni: String(k) }); }}
                >
                  {(item: any) => <AutocompleteItem key={item.value} description={item.desc || undefined}>{item.label}</AutocompleteItem>}
                </Autocomplete>
                <Input
                  label="Reality 目标(留空=同 SNI)"
                  value={addProtoForm.dest}
                  onChange={(e) => setAddProtoForm({ ...addProtoForm, dest: e.target.value })}
                />
              </>
            )}
            <Input
              label="备注"
              value={addProtoForm.remark}
              onChange={(e) => setAddProtoForm({ ...addProtoForm, remark: e.target.value })}
            />
          </ModalBody>
          <ModalFooter>
            <Button variant="light" onPress={() => setAddProtoOpen(false)}>取消</Button>
            <Button color="primary" isLoading={addProtoLoading} onPress={handleAddProto}>创建</Button>
          </ModalFooter>
        </ModalContent>
      </Modal>
      <Modal isOpen={ratioForm !== null} onClose={() => { if (!ratioSaving) setRatioForm(null); }}>
        <ModalContent>
          <ModalHeader>流量倍率（{ratioForm?.title}）</ModalHeader>
          <ModalBody>
            <Input
              label="倍率"
              inputMode="decimal"
              value={ratioForm?.value ?? ""}
              onValueChange={(value) => setRatioForm((previous) => previous && { ...previous, value })}
              description="留空沿用隧道倍率。已升级节点从保存后的新采样区间开始使用设置。"
              isDisabled={ratioSaving}
              autoFocus
            />
          </ModalBody>
          <ModalFooter>
            <Button variant="light" isDisabled={ratioSaving} onPress={() => setRatioForm(null)}>取消</Button>
            <Button color="primary" isLoading={ratioSaving} onPress={saveRatio}>保存</Button>
          </ModalFooter>
        </ModalContent>
      </Modal>
      <NodeAssignedUsersModal
        isOpen={nodeUsersModal.open}
        onClose={() => setNodeUsersModal((prev) => ({ ...prev, open: false }))}
        nodeId={nodeUsersModal.nodeId}
        landingId={nodeUsersModal.landingId}
        title={nodeUsersModal.title}
      />
    </div>
  );
}
