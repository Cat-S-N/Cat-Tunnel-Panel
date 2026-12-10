import { useState, useEffect, useMemo, useRef } from "react";
import { Card, CardBody } from "@heroui/card";
import { Button } from "@heroui/button";
import { Input } from "@heroui/input";
import { Chip } from "@heroui/chip";
import { Spinner } from "@heroui/spinner";
import toast from "react-hot-toast";
import { getMyLines, getUserPackageInfo, deleteLine } from "@/api";
import { isAdmin } from "@/utils/auth";
import { JwtUtil } from "@/utils/jwt";
import { copyTextToClipboard } from "@/utils/clipboard";
import { SubQrToggle } from "@/components/sub-qr";
import { QuanxPermission, QuanxSubscription } from "@/components/quanx-subscription";
import { SocksNodesSection, SocksNodeItem } from "@/components/socks-nodes-card";
import { getSubBase } from "@/utils/sub-base";
import {
  getSubscriptionDiagnosticReasonLabel,
  mergeSubscriptionLineDiagnostics,
  subscriptionLineKey,
} from "@/utils/subscription-line-diagnostics";
import {
  formatPackageExpTime,
  getLinePackageGrantWarning,
  getPackageExpiryMeta,
} from "@/utils/package-group";
import type { UserSubscriptionPackageGroup } from "@/types";

/**
 * 我的订阅(车友视角)· 一条订阅 = 一个套餐。
 * 每条线路各自带流量配额、到期、状态;账号本身另有到期和(可选的)账号总流量,
 * 账号总流量是所有线路一起算的总闸(2026-11-17 起对协议 / 中转也生效),跑满了所有线路一起停。
 * 车友只管复制链接导客户端,内部的机器/端口/转发对他隐藏。
 */
export default function MySubPage() {
  const [lines, setLines] = useState<any[]>([]);
  const [lineDiagnostics, setLineDiagnostics] = useState<any[] | null>(null);
  const [packageGroups, setPackageGroups] = useState<UserSubscriptionPackageGroup[]>([]);
  const [socksNodes, setSocksNodes] = useState<SocksNodeItem[]>([]);
  // 「全部线路」聚合订阅:一条链接包含他所有线路,以后新开线路也不用重发
  const [allSubToken, setAllSubToken] = useState<string>("");
  const [quantumultXEnabled, setQuantumultXEnabled] = useState<boolean>(false);
  const [account, setAccount] = useState<any>(null); // 账号到期 / 账号总流量 / 是否被停用
  const [loading, setLoading] = useState(true);
  const [refreshing, setRefreshing] = useState(false);
  const [hasLoaded, setHasLoaded] = useState(false);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [copiedKey, setCopiedKey] = useState<string | null>(null);
  const [copyingKey, setCopyingKey] = useState<string | null>(null);
  const copyTimerRef = useRef<number | null>(null);
  const [lineTypeFilter, setLineTypeFilter] = useState<"all" | "direct" | "relay">("all");
  const [searchKeyword, setSearchKeyword] = useState("");

  useEffect(() => {
    return () => {
      if (copyTimerRef.current !== null) {
        window.clearTimeout(copyTimerRef.current);
      }
    };
  }, []);

  const copyWithFeedback = async (key: string, text: string, successMsg: string, failMsg = "复制失败,请手动选中") => {
    if (copyingKey === key) return;
    setCopyingKey(key);
    try {
      const ok = await copyTextToClipboard(text);
      if (ok) {
        setCopiedKey(key);
        if (copyTimerRef.current !== null) {
          window.clearTimeout(copyTimerRef.current);
        }
        copyTimerRef.current = window.setTimeout(() => {
          setCopiedKey(null);
          copyTimerRef.current = null;
        }, 2000);
        toast.success(successMsg);
      } else {
        toast.error(failMsg);
      }
    } finally {
      setCopyingKey(null);
    }
  };

  // 订阅链接开头:管理员设了「订阅地址(给车友的)」就用它,没设 = 网页地址(和以前一样)。
  // 和线路一起在 load() 里取,线路出来时地址已经是对的
  const [subBase, setSubBase] = useState<string>(window.location.origin);
  const subUrl = (token: string) => `${subBase}/api/v1/open_api/sub?token=${token}`;
  // Clash / Mihomo 是另一套格式(YAML),和上面那条 base64 链接列表不通用。
  // 用 Clash Verge、ClashMeta 的人贴上面那条会得到一个空订阅。
  const clashUrl = (token: string) => `${subBase}/api/v1/open_api/clash?token=${token}`;
  const flClashPresetUrl = (token: string) => `${subBase}/api/v1/open_api/clash/google-chatgpt?token=${token}`;

  const load = async (showFullSpinner = false) => {
    if (showFullSpinner) {
      setLoading(true);
    } else {
      setRefreshing(true);
    }
    try {
      const [ln, pkg, sb] = await Promise.all([
        getMyLines(),
        getUserPackageInfo().catch(() => ({ code: -1, data: null } as any)),
        getSubBase(),
      ]);
      setSubBase(sb);
      if (ln.code === 0) {
        // 后端返回结构从数组改成了 {lines, allSubToken},这里两种都认,
        // 万一前后端镜像版本不同步也不会白屏
        const d: any = ln.data;
        setLines(Array.isArray(d) ? d : (d?.lines || []));
        setLineDiagnostics(Array.isArray(d) ? null : (Array.isArray(d?.lineDiagnostics) ? d.lineDiagnostics : null));
        setPackageGroups(!Array.isArray(d) && Array.isArray(d?.packageGroups) ? d.packageGroups : []);
        setSocksNodes(!Array.isArray(d) && Array.isArray(d?.socksNodes) ? d.socksNodes : []);
        if (!Array.isArray(d) && d?.allSubToken) setAllSubToken(d.allSubToken);
        setQuantumultXEnabled(!Array.isArray(d) && d?.quantumultXEnabled === true);
        setLoadError(null);
        setHasLoaded(true);
      } else {
        const msg = ln.msg || "加载订阅线路失败";
        setLoadError(msg);
        toast.error(msg);
      }
      if (pkg.code === 0) setAccount(pkg.data?.userInfo || null);
    } catch (e) {
      const msg = "网络异常，加载订阅线路失败";
      setLoadError(msg);
      toast.error(msg);
    } finally {
      setLoading(false);
      setRefreshing(false);
    }
  };

  useEffect(() => {
    load(true);
  }, []);

  const GB = 1024 * 1024 * 1024;
  const fmtGB = (bytes: number) => ((bytes || 0) / GB).toFixed(2) + " GB";
  const fmtDate = (ms: number) => new Date(ms).toLocaleDateString();

  // 账号级异常(被管理员停用 / 账号到期)才提示,平时不打扰
  // 必须转成真正的布尔值:exp_time = 0 表示「永久」,而 `0 && ...` 返回的是 0 不是 false,
  // React 会把这个 0 原样渲染到页面上(标题下面凭空多出一个 "0")
  const accountDisabled = !!account && account.status !== undefined && account.status !== 1;
  const accountExpired = !!account?.expTime && account.expTime > 0 && account.expTime <= Date.now();
  // 账号总流量:flow 单位 GB,0 / 空 = 不限;已用 = 账号 in_flow + out_flow(字节,所有线路一起算)。
  // 管理员自己不受账号总流量限制(后端 AccountLimits),所以管理员看这页时不显示这一项。
  const accountQuotaGb = !!account && !isAdmin() && account.flow > 0 ? Number(account.flow) : 0;
  const accountUsed = account ? (account.inFlow || 0) + (account.outFlow || 0) : 0;
  const accountOverFlow = accountQuotaGb > 0 && accountUsed >= accountQuotaGb * GB;

  // 全部线路合计(2026-11-13 车主留言:给车友开了 4 条线路,车友只能看到每条各自的限额,看不到总量)。
  // 数字就是下面各条线路自己的额度相加;账号总流量(总闸)单独在标题下面那行显示。
  // 只有 1 条线路时不显示:合计和那张卡上的数字一模一样,重复一遍没有新信息。
  const totalUsed = lines.reduce((n: number, l: any) => n + (l.flow || 0), 0);
  const totalQuotaGb = lines.reduce((n: number, l: any) => n + (l.quotaGb > 0 ? l.quotaGb : 0), 0);
  const unlimitedCount = lines.filter((l: any) => !(l.quotaGb > 0)).length;

  const lineStats = useMemo(() => {
    let directCount = 0;
    let relayCount = 0;
    let totalProtocols = 0;
    for (const l of lines) {
      if (l.type === "relay") relayCount += 1;
      else directCount += 1;
      totalProtocols += Number(l.protocolCount || 0);
    }
    return { total: lines.length, directCount, relayCount, totalProtocols };
  }, [lines]);
  const diagnosticRows = useMemo(() => mergeSubscriptionLineDiagnostics(lines, lineDiagnostics), [lines, lineDiagnostics]);
  const excludedDiagnosticRows = diagnosticRows.filter((row: any) => row.diagnosticAvailable && !row.includedByAggregate && !lines.some((line: any) => subscriptionLineKey(line) === subscriptionLineKey(row)));

  const filteredLines = useMemo(() => {
    const kw = searchKeyword.trim().toLowerCase();
    return lines.filter((ln: any) => {
      const isRelay = ln.type === "relay";
      if (lineTypeFilter === "direct" && isRelay) return false;
      if (lineTypeFilter === "relay" && !isRelay) return false;
      if (!kw) return true;
      const fields = [ln.nodeName, ln.landingName];
      return fields.some((f) => f && String(f).toLowerCase().includes(kw));
    });
  }, [lines, lineTypeFilter, searchKeyword]);

  const handleCopyFilteredLinks = async () => {
    const urls = filteredLines
      .map((ln: any) => (ln.subToken ? subUrl(ln.subToken) : ""))
      .filter(Boolean);
    if (urls.length === 0) {
      toast.error("当前筛选下没有可复制的订阅链接");
      return;
    }
    await copyWithFeedback("batch", urls.join("\n"), `已复制 ${urls.length} 条订阅链接`, "复制失败");
  };

  return (
    <div className="p-4 space-y-4 max-w-4xl">
      <div className="flex items-center justify-between gap-3 flex-wrap">
        <div className="flex items-baseline gap-3 flex-wrap">
          <h1 className="text-xl font-bold">我的订阅</h1>
          <span className="text-sm text-default-500">共 {lines.length} 条线路,每条各自独立</span>
        </div>
        <Button size="sm" variant="flat" isLoading={refreshing} onPress={() => load(false)}>
          刷新
        </Button>
      </div>

      {loadError && hasLoaded && (
        <div className="tms-inline-alert-danger rounded-lg border border-danger/40 bg-danger/10 px-3.5 py-2.5 flex items-center justify-between gap-3 flex-wrap">
          <div className="text-xs sm:text-sm text-danger font-medium min-w-0 break-words">
            ⚠️ 刷新失败：{loadError}（当前展示上次已加载的数据）
          </div>
          <Button size="sm" color="danger" variant="flat" isLoading={refreshing} onPress={() => load(false)}>
            重试
          </Button>
        </div>
      )}

      {!loading && account && (
        <div className="text-sm flex items-center gap-6 flex-wrap">
          <div>
            <span className="text-default-500 text-xs">账号到期 </span>
            <span className="font-semibold">{account.expTime > 0 ? fmtDate(account.expTime) : "永久"}</span>
          </div>
          {accountQuotaGb > 0 && (
            <div>
              <span className="text-default-500 text-xs">账号总流量 </span>
              <span className="font-semibold">已用 {fmtGB(accountUsed)}</span>
              <span className="text-default-400"> / {accountQuotaGb} GB</span>
            </div>
          )}
        </div>
      )}

      {!loading && lines.length > 1 && (
        <div className="text-sm">
          <span className="text-default-500 text-xs">全部线路合计 </span>
          <span className="font-semibold">已用 {fmtGB(totalUsed)}</span>
          <span className="text-default-400">
            {unlimitedCount === lines.length
              ? " / 不限"
              : ` / ${totalQuotaGb} GB${unlimitedCount > 0 ? `(另有 ${unlimitedCount} 条不限)` : ""}`}
          </span>
        </div>
      )}

      {(accountDisabled || accountExpired || accountOverFlow) && (
        <Card className="tms-alert-card-danger border border-danger/40 bg-danger/5">
          <CardBody className="text-sm text-danger">
            ⚠️ 你的账号{accountExpired ? "已到期" : accountDisabled ? "已被停用" : "总流量已用完"},所有线路暂时不可用,请联系管理员。
          </CardBody>
        </Card>
      )}

      {!loading && packageGroups.length > 0 && (
        <Card className="border border-secondary/30 bg-secondary/5">
          <CardBody className="py-3 space-y-2">
            <div className="flex items-center justify-between gap-2 flex-wrap">
              <span className="text-sm font-semibold text-foreground">📦 已开通套餐</span>
              <span className="text-xs text-default-500">共 {packageGroups.length} 个套餐</span>
            </div>
            <div className="flex flex-wrap gap-2">
              {packageGroups.map((pg) => {
                const expMeta = getPackageExpiryMeta(pg.expTime, pg.status);
                const statusLabel = expMeta.isExpired
                  ? "已到期"
                  : pg.status !== 1
                  ? "已停用"
                  : expMeta.isExpiringSoon && expMeta.leftDays != null
                  ? `有效 · 剩${expMeta.leftDays}天`
                  : "有效";
                const chipColor = expMeta.isExpired
                  ? "danger"
                  : pg.status !== 1
                  ? "default"
                  : expMeta.isExpiringSoon
                  ? "warning"
                  : "success";
                return (
                  <div
                    key={pg.bindingId}
                    className="inline-flex items-center gap-2 rounded-lg border border-divider bg-background/80 px-2.5 py-1.5 text-xs"
                  >
                    <span className="font-medium text-foreground">{pg.groupName}</span>
                    <Chip size="sm" variant="flat" color={chipColor} className="h-5 text-[11px]">
                      {statusLabel}
                    </Chip>
                    <span className="text-default-500">
                      到期：{formatPackageExpTime(pg.expTime)}
                    </span>
                  </div>
                );
              })}
            </div>
          </CardBody>
        </Card>
      )}
      {isAdmin() && JwtUtil.getUserIdFromToken() != null && (
        <QuanxPermission
          userId={JwtUtil.getUserIdFromToken()!}
          enabled={quantumultXEnabled}
          onChange={setQuantumultXEnabled}
        />
      )}

      {!loading && allSubToken && lines.length >= 1 && (
        <Card className="tms-featured-card border border-primary/40 bg-primary/5">
          <CardBody className="space-y-3">
            <div className="flex items-center gap-2 flex-wrap">
              <Chip size="sm" color="primary" variant="flat">⭐ 全部线路</Chip>
              <span className="text-sm text-default-600">一条链接包含下面所有线路,推荐用这条</span>
              <Chip size="sm" variant="flat" className="ml-auto">
                {lines.reduce((n: number, l: any) => n + (l.protocolCount || 0), 0)} 协议
              </Chip>
            </div>
            <Input
              readOnly
              size="sm"
              value={subUrl(allSubToken)}
              onClick={(e: any) => { if (e.target?.select) e.target.select(); }}
            />
            <div className="flex flex-wrap gap-2 items-start">
              <Button
                size="sm"
                color={copiedKey === "all-sub" ? "success" : "primary"}
                isDisabled={copyingKey === "all-sub"}
                onPress={() =>
                  copyWithFeedback(
                    "all-sub",
                    subUrl(allSubToken),
                    "已复制,去客户端粘贴",
                    "复制失败,点框内已全选,按 Ctrl+C",
                  )
                }
              >
                {copiedKey === "all-sub" ? "✓ 已复制订阅" : "复制订阅链接"}
              </Button>
              <SubQrToggle url={subUrl(allSubToken)} />
              <Button
                size="sm"
                color={copiedKey === "all-clash" ? "success" : "default"}
                variant="flat"
                isDisabled={copyingKey === "all-clash"}
                onPress={() =>
                  copyWithFeedback(
                    "all-clash",
                    clashUrl(allSubToken),
                    "已复制 Clash / Mihomo 版",
                  )
                }
              >
                {copiedKey === "all-clash" ? "✓ 已复制 Clash 版" : "Clash / Mihomo 版"}
              </Button>
              <Button
                size="sm"
                color={copiedKey === "all-google-chatgpt" ? "success" : "default"}
                variant="flat"
                isDisabled={copyingKey === "all-google-chatgpt"}
                onPress={() =>
                  copyWithFeedback(
                    "all-google-chatgpt",
                    flClashPresetUrl(allSubToken),
                    "已复制 Google / ChatGPT 分流预设",
                  )
                }
              >
                {copiedKey === "all-google-chatgpt" ? "✓ 已复制分流预设" : "FlClash：Google / ChatGPT 走节点"}
              </Button>
            </div>
            {quantumultXEnabled && <QuanxSubscription base={subBase} token={allSubToken} />}
            <div className="text-xs text-default-400">
              节点名前面带线路标识(如「香港机器 VLESS」),方便区分从哪出口。
              以后管理员给你新开线路,更新一下订阅就自动出现,不用再要新链接。
            </div>
            <div className="text-xs text-default-400">
              用 <span className="text-default-500">v2rayN / 小火箭 / v2rayNG</span> 复制上面那条;
              用 <span className="text-default-500">Clash Verge / ClashMeta / Mihomo</span> 复制「Clash / Mihomo 版」——
              两种格式不通用,贴错了客户端里会是空的。
            </div>
            <div className="text-xs text-default-400">
              FlClash 预设将 Google 与 ChatGPT / OpenAI 官方所列的登录、静态资源及验证域名交给「节点选择」，其余流量直连；YouTube 视频 CDN 不在规则内。Google 登录、搜索及依赖所列 OpenAI 域名的页面功能可能走节点，通用 Cloudflare 域名保持直连。
            </div>
          </CardBody>
        </Card>
      )}

      {loading && !hasLoaded ? (
        <div className="flex items-center justify-center py-12 gap-3">
          <Spinner size="sm" />
          <span className="text-sm text-default-500">正在加载订阅线路...</span>
        </div>
      ) : loadError && !hasLoaded ? (
        <Card className="tms-alert-card-danger border border-danger/40 bg-danger/5">
          <CardBody className="py-10 text-center space-y-3">
            <div className="text-sm font-semibold text-danger">加载订阅线路失败</div>
            <div className="text-xs text-default-500 break-words">{loadError}</div>
            <div>
              <Button size="sm" color="primary" variant="flat" onPress={() => load(true)}>
                重试加载
              </Button>
            </div>
          </CardBody>
        </Card>
      ) : lines.length === 0 && excludedDiagnosticRows.length === 0 ? (
        <Card className="border border-divider">
          <CardBody className="text-center text-default-500 py-10 text-sm leading-relaxed">
            {lineDiagnostics === null ? "线路诊断暂不可用，无法判断是尚未分配还是线路被过滤。请刷新页面或联系管理员。" : <>
              还没有分配线路。管理员可在「协议管理」或「中转」分配线路；符合条件后刷新并更新客户端订阅。
            </>}
          </CardBody>
        </Card>
      ) : (
        <div className="space-y-3">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div className="flex flex-wrap items-center gap-2">
              <Chip size="sm" variant="flat" color="default">总线路：{lineStats.total}</Chip>
              <Chip size="sm" variant="flat" color="primary">直连：{lineStats.directCount}</Chip>
              <Chip size="sm" variant="flat" color="warning">中转：{lineStats.relayCount}</Chip>
              <Chip size="sm" variant="flat" color="secondary">总协议：{lineStats.totalProtocols}</Chip>
            </div>
            <div className="flex flex-wrap items-center gap-2 w-full sm:w-auto">
              <Input
                size="sm"
                className="w-full sm:w-48"
                placeholder="搜索节点 / 落地名称"
                isClearable
                value={searchKeyword}
                onValueChange={setSearchKeyword}
                onClear={() => setSearchKeyword("")}
              />
              <div className="flex flex-wrap items-center gap-1">
                {(
                  [
                    { key: "all", label: "全部" },
                    { key: "direct", label: "直连" },
                    { key: "relay", label: "中转" },
                  ] as const
                ).map((item) => (
                  <Button
                    key={item.key}
                    size="sm"
                    variant={lineTypeFilter === item.key ? "solid" : "flat"}
                    color={
                      lineTypeFilter === item.key
                        ? item.key === "relay"
                          ? "warning"
                          : "primary"
                        : "default"
                    }
                    onPress={() => setLineTypeFilter(item.key)}
                  >
                    {item.label}
                  </Button>
                ))}
              </div>
              <Button
                size="sm"
                color={copiedKey === "batch" ? "success" : "primary"}
                variant="flat"
                isDisabled={filteredLines.length === 0 || copyingKey === "batch"}
                onPress={handleCopyFilteredLinks}
              >
                {copiedKey === "batch" ? "✓ 已复制当前筛选链接" : "📋 一键复制当前筛选全部链接"}
              </Button>
            </div>
          </div>

          {filteredLines.length === 0 ? (
            <Card>
              <CardBody className="text-center py-10 space-y-3">
                <div className="text-sm font-medium text-foreground">无匹配线路</div>
                <div className="text-xs text-default-500">当前筛选或搜索条件下没有匹配的线路</div>
                <div>
                  <Button
                    size="sm"
                    color="primary"
                    variant="flat"
                    onPress={() => {
                      setLineTypeFilter("all");
                      setSearchKeyword("");
                    }}
                  >
                    重置筛选
                  </Button>
                </div>
              </CardBody>
            </Card>
          ) : (
            [...filteredLines, ...excludedDiagnosticRows].map((ln: any, idx: number) => {
            const diagnostic = lineDiagnostics?.find((d: any) => subscriptionLineKey(d) === subscriptionLineKey(ln));
            const legacyLine = lines.find((line: any) => subscriptionLineKey(line) === subscriptionLineKey(ln));
            const displayLine = legacyLine || ln;
            const grantedPackages: string[] = Array.isArray(displayLine?.grantedByPackages)
              ? displayLine.grantedByPackages
              : Array.isArray(diagnostic?.grantedByPackages)
              ? diagnostic.grantedByPackages
              : [];
            const hasManualGrant = Boolean(displayLine?.hasManualGrant ?? diagnostic?.hasManualGrant);
            const packageBlockedReason = diagnostic?.packageBlockedReason ?? displayLine?.packageBlockedReason ?? null;
            if (!legacyLine) return <Card key={`diagnostic-${subscriptionLineKey(ln)}`}><CardBody className="space-y-2 text-sm" role="status">
              <div className="flex items-center gap-1.5 flex-wrap">
                <div className="font-semibold">{ln.nodeName}{ln.landingName ? ` → ${ln.landingName}` : ""} · 未纳入聚合订阅</div>
                {grantedPackages.map((pkgName) => (
                  <Chip key={pkgName} size="sm" variant="flat" color="secondary" className="h-5 text-[11px]">
                    📦 套餐：{pkgName}
                  </Chip>
                ))}
                {hasManualGrant && grantedPackages.length > 0 && (
                  <Chip size="sm" variant="flat" color="default" className="h-5 text-[11px]">
                    手工分配
                  </Chip>
                )}
              </div>
              <div className="text-default-600">{getSubscriptionDiagnosticReasonLabel(ln.excludeReason, packageBlockedReason)} {ln.recoveryHint}</div>
            </CardBody></Card>;
            const url = displayLine.subToken ? subUrl(displayLine.subToken) : "";
            const isRelay = displayLine.type === "relay";
            const used = displayLine.flow || 0;
            const quota = displayLine.quotaGb > 0 ? displayLine.quotaGb * GB : 0;
            const pct = quota > 0 ? Math.min(100, (used / quota) * 100) : 0;
            const stopped = displayLine.lineStatus === 0;
            return (
              <Card key={idx} className={stopped ? "opacity-70" : ""}>
                <CardBody className="space-y-3">
                  {diagnostic ? <div className="rounded-lg border border-default-200 p-3 text-sm" role="status">
                    <div className="font-semibold">{diagnostic.includedByAggregate ? "满足聚合订阅线路准入条件" : "未纳入聚合订阅"}</div>
                    {!diagnostic.includedByAggregate && <div className="mt-1 text-default-600">{getSubscriptionDiagnosticReasonLabel(diagnostic.excludeReason, packageBlockedReason)} {diagnostic.recoveryHint}</div>}
                    {diagnostic.includedByAggregate && <div className="mt-1 text-default-600">这只表示线路满足账号、线路及协议类型的准入条件；生成器或不同客户端格式仍可能过滤个别协议。</div>}
                  </div> : <div className="rounded-lg border border-default-200 p-3 text-sm text-default-600" role="status">线路诊断暂不可用，无法确认是否纳入聚合订阅。请刷新页面或联系管理员。</div>}
                  {/* 标题行:类型 + 机器 + 套餐来源 + 协议数 */}
                  <div className="flex items-center gap-2 flex-wrap">
                    <Chip size="sm" variant="flat" color={isRelay ? "warning" : "primary"}>
                      {isRelay ? `🔀 中转${ln.landingName ? "→" + ln.landingName : ""}` : "🖥️ 直连"}
                    </Chip>
                    <span className="font-medium truncate">{ln.nodeName}</span>
                    {stopped && <Chip size="sm" color="danger" variant="flat">已停用</Chip>}
                    {grantedPackages.map((pkgName) => (
                      <Chip key={pkgName} size="sm" color="secondary" variant="flat">
                        📦 套餐：{pkgName}
                      </Chip>
                    ))}
                    {hasManualGrant && grantedPackages.length > 0 && (
                      <Chip size="sm" color="default" variant="flat">
                        手工分配
                      </Chip>
                    )}
                    <Chip size="sm" variant="flat" className="ml-auto">{ln.protocolCount} 协议</Chip>
                  </div>

                  {/* 这条订阅自己的套餐:流量 + 到期 */}
                  <div className="flex items-center gap-6 text-sm">
                    <div>
                      <span className="text-default-500 text-xs">流量 </span>
                      <span className="font-semibold">{fmtGB(used)}</span>
                      <span className="text-default-400">
                        {quota > 0 ? ` / ${ln.quotaGb} GB` : " / 不限"}
                      </span>
                    </div>
                    <div>
                      <span className="text-default-500 text-xs">到期 </span>
                      <span className="font-semibold">
                        {ln.lineExpTime ? fmtDate(ln.lineExpTime) : "永久"}
                      </span>
                    </div>
                  </div>
                  {quota > 0 && (
                    <div className="w-full h-1.5 bg-default-200 rounded-full overflow-hidden">
                      <div
                        className={`h-full rounded-full ${pct > 90 ? "bg-danger" : pct > 70 ? "bg-warning" : "bg-primary"}`}
                        style={{ width: `${pct}%` }}
                      />
                    </div>
                  )}

                  {/* 订阅链接 */}
                  <Input
                    readOnly
                    size="sm"
                    value={url}
                    onClick={(e: any) => { if (e.target?.select) e.target.select(); }}
                  />
                  <div className="flex flex-wrap gap-2 items-start">
                    <Button
                      size="sm"
                      color={copiedKey === `sub-${idx}` ? "success" : "primary"}
                      isDisabled={copyingKey === `sub-${idx}`}
                      onPress={() =>
                        copyWithFeedback(
                          `sub-${idx}`,
                          url,
                          "已复制,去客户端粘贴",
                          "复制失败,点框内已全选,按 Ctrl+C",
                        )
                      }
                    >
                      {copiedKey === `sub-${idx}` ? "✓ 已复制订阅" : "复制订阅链接"}
                    </Button>
                    <Button
                      size="sm"
                      color={copiedKey === `clash-${idx}` ? "success" : "default"}
                      variant="flat"
                      isDisabled={copyingKey === `clash-${idx}`}
                      onPress={() =>
                        copyWithFeedback(
                          `clash-${idx}`,
                          clashUrl(ln.subToken),
                          "已复制 Clash / Mihomo 订阅链接",
                        )
                      }
                    >
                      {copiedKey === `clash-${idx}` ? "✓ 已复制 Clash 版" : "Clash 版"}
                    </Button>
                    <SubQrToggle url={url} />
                    {/* 删除只给管理员看。这一页车友也在用,而删线路是不可逆的 ——
                        端口会释放,以后要再用得管理员重新分配、重新发一遍链接。
                        车友手滑点一下就得来找人重开,这个成本不该由界面制造。
                        要收回别人的线路仍然走「用户管理」,那边还多一个可逆的「停用」。 */}
                    {isAdmin() && (
                      <>
                        <div className="flex-1" />
                        <Button
                          size="sm"
                          variant="light"
                          color="danger"
                          onPress={async () => {
                            const myId = JwtUtil.getUserIdFromToken();
                            if (myId == null) return toast.error("登录状态异常,刷新一下再试");
                            if (!confirm(`彻底删除「${ln.nodeName}」这条线路?\n该线路下 ${ln.protocolCount} 个协议的分配和转发会一并删掉,端口释放。\n这一步不可逆,以后要再用得重新分配。${getLinePackageGrantWarning(grantedPackages, "删除")}`)) return;
                            const res = await deleteLine(myId, ln.nodeId, ln.landingId ?? null);
                            if (res.code === 0) {
                              toast.success("已删掉这条线路");
                              await load(false);
                            } else {
                              toast.error(res.msg || "删除失败");
                            }
                          }}
                        >
                          删除
                        </Button>
                      </>
                    )}
                  </div>
                  {quantumultXEnabled && <QuanxSubscription base={subBase} token={ln.subToken} />}
                </CardBody>
              </Card>
            );
          }))}
        </div>
      )}

      {!loading && socksNodes.length > 0 && (
        <SocksNodesSection nodes={socksNodes} />
      )}

      {/* 用法 */}
      <Card>
        <CardBody className="space-y-2 text-sm text-default-600">
          <div className="font-semibold">怎么用</div>
          <div>复制上面任意一条订阅链接,在客户端里添加订阅:</div>
          <ul className="list-disc pl-5 space-y-1 text-default-500">
            <li><b>v2rayN (Windows)</b>：订阅分组 → 订阅分组设置 → 添加 → 粘贴通用订阅地址 → 确定 → 更新订阅</li>
            <li><b>Clash Verge Rev / Mihomo Party (桌面端)</b>：订阅 → 新建/导入 → 粘贴「Clash / Mihomo 版」链接 → 下载并启用</li>
            <li><b>小火箭 / Shadowrocket (iOS)</b>：右上角 + → 类型选「Subscribe」→ 粘贴通用订阅地址 → 完成</li>
            <li><b>v2rayNG (安卓)</b>：左侧菜单 → 订阅分组设置 → + → 粘贴通用订阅地址 → 更新订阅</li>
            <li><b>Sing-box (全平台)</b>：配置 / Profiles → 新建远程配置 → 粘贴订阅地址并启用自动更新</li>
          </ul>
          <div className="text-xs text-default-500">
            <b>更新频率建议：</b>建议在客户端开启「自动更新订阅」（推荐间隔 12～24 小时），管理员新增或调整协议后可及时自动同步。
          </div>
          <div className="text-xs text-default-400">
            每条线路是独立的套餐:流量、到期各算各的,一条用完不影响另一条;如果账号设了总流量,所有线路的用量加起来算,用完了所有线路一起停。管理员在某条线路上加了新协议,你更新订阅就自动出现。
          </div>
        </CardBody>
      </Card>
    </div>
  );
}
