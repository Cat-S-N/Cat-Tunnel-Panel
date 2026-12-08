import { useEffect, useRef, useState } from "react";
import { Modal, ModalContent, ModalHeader, ModalBody } from "@heroui/modal";
import { Button } from "@heroui/button";
import { Spinner } from "@heroui/spinner";
import toast from "react-hot-toast";
import {
  ResponsiveContainer, AreaChart, Area, BarChart, Bar,
  XAxis, YAxis, CartesianGrid, Tooltip, Legend, LineChart, Line,
} from "recharts";
import { getNodeMetrics, getNodeProbes } from "@/api";
import { copyTextToClipboard } from "@/utils/clipboard";
import { SKIN_CHANGED_EVENT } from "@/config/skins";

// 转发机历史曲线(面板每分钟存一条,7 天后汇总成每小时一条)
type Range = "1h" | "24h" | "7d" | "30d";
const RANGES: { key: Range; label: string }[] = [
  { key: "1h", label: "1 小时" },
  { key: "24h", label: "24 小时" },
  { key: "7d", label: "7 天" },
  { key: "30d", label: "30 天" },
];

const UPGRADE_CMD =
  "curl -L https://github.com/Cat-S-N/Cat-Tunnel-Panel/releases/latest/download/install.sh -o install.sh && bash install.sh";

const fmtBytes = (v: number) => {
  if (!v) return "0";
  const u = ["B", "K", "M", "G", "T"];
  let i = 0;
  while (v >= 1024 && i < u.length - 1) { v /= 1024; i++; }
  return `${v.toFixed(v < 10 && i > 0 ? 1 : 0)}${u[i]}`;
};

const fmtTime = (ts: number, range: Range) => {
  const d = new Date(ts);
  const p = (n: number) => String(n).padStart(2, "0");
  const hm = `${p(d.getHours())}:${p(d.getMinutes())}`;
  return range === "1h" || range === "24h" ? hm : `${d.getMonth() + 1}/${d.getDate()} ${p(d.getHours())}时`;
};

const AXIS = { fontSize: 11, fill: "currentColor" };

// recharts 把颜色写成 SVG 属性,属性里不认 var(),只能先从当前皮肤读出实际颜色
const themeColor = (name: string, fallback: string) => {
  const v = getComputedStyle(document.documentElement).getPropertyValue(`--heroui-${name}`).trim();
  return v ? `hsl(${v.split(/\s+/).join(", ")})` : fallback;
};

function ChartBox({ title, children }: { title: string; children: React.ReactNode }) {
  return (
    <div className="tms-subpanel-card rounded-xl border border-divider bg-content1/60 p-3">
      <div className="text-xs font-medium text-default-600 mb-2">{title}</div>
      <div className="h-44 w-full text-default-500">
        <ResponsiveContainer width="100%" height="100%">{children as any}</ResponsiveContainer>
      </div>
    </div>
  );
}

const cssVar = (name: string, fallback: string) => {
  if (typeof document === "undefined") return fallback;
  return getComputedStyle(document.documentElement).getPropertyValue(name).trim() || fallback;
};

const PIXEL_LIGHT_LINES = ["#111111", "#525252", "#262626", "#737373", "#404040", "#0a0a0a", "#666666", "#333333"];
const PIXEL_DARK_LINES = ["#fafafa", "#a3a3a3", "#e5e5e5", "#737373", "#d4d4d4", "#ffffff", "#b5b5b5", "#8a8a8a"];
const PIXEL_DASHES: (string | undefined)[] = [undefined, "6 3", "2 2", "8 3 2 3", "4 4", "10 2", "3 2 1 2", "6 2 2 2"];

export default function NodeMonitorModal({ node, onClose }: { node: any | null; onClose: () => void }) {
  const [range, setRange] = useState<Range>("24h");
  const [loading, setLoading] = useState(false);
  const [points, setPoints] = useState<any[]>([]);
  const [error, setError] = useState("");
  const [probe, setProbe] = useState<any>(null);
  const [probeError, setProbeError] = useState("");
  const [step, setStep] = useState(60);
  const [reloadTick, setReloadTick] = useState(0);
  const [cmdCopied, setCmdCopied] = useState(false);
  const copyTimerRef = useRef<number | null>(null);
  const [, setSkinVersion] = useState(0);

  useEffect(() => {
    const onSkinChanged = () => setSkinVersion((v) => v + 1);
    window.addEventListener(SKIN_CHANGED_EVENT, onSkinChanged);
    return () => {
      window.removeEventListener(SKIN_CHANGED_EVENT, onSkinChanged);
      if (copyTimerRef.current !== null) window.clearTimeout(copyTimerRef.current);
    };
  }, []);

  useEffect(() => {
    if (!node) return;
    let alive = true;
    setLoading(true);
    setError("");
    setProbe(null);
    setProbeError("");
    getNodeMetrics(node.id, range)
      .then((res: any) => {
        if (!alive) return;
        if (res.code === 0) {
          setPoints((res.data?.points || []).map((p: any) => ({ ...p, t: fmtTime(p.ts, range) })));
          setStep(res.data?.stepSeconds || 60);
        } else {
          setError(res.msg || "获取历史指标失败");
        }
      })
      .catch(() => alive && setError("网络请求异常，获取历史指标失败"))
      .finally(() => alive && setLoading(false));
    getNodeProbes(node.id, range)
      .then((res: any) => {
        if (!alive) return;
        if (res.code === 0) {
          setProbe(res.data);
        } else {
          setProbeError(res.msg || "获取延迟监测失败");
        }
      })
      .catch(() => alive && setProbeError("网络请求异常，获取延迟监测失败"));
    return () => { alive = false; };
  }, [node?.id, range, reloadTick]);

  const handleCopyUpgradeCmd = async () => {
    const ok = await copyTextToClipboard(UPGRADE_CMD);
    if (ok) {
      setCmdCopied(true);
      if (copyTimerRef.current !== null) window.clearTimeout(copyTimerRef.current);
      copyTimerRef.current = window.setTimeout(() => setCmdCopied(false), 1800);
      toast.success("已复制节点升级命令");
    } else {
      toast.error("复制失败，请手动选中复制");
    }
  };

  const isPixel =
    typeof document !== "undefined" &&
    document.documentElement.getAttribute("data-skin") === "pixel";
  const isDark =
    typeof document !== "undefined" &&
    document.documentElement.classList.contains("dark");

  const C = isPixel
    ? {
        primary: cssVar("--pixel-text", isDark ? "#fafafa" : "#111111"),
        secondary: cssVar("--pixel-text-muted", isDark ? "#a3a3a3" : "#525252"),
        success: cssVar("--pixel-border", isDark ? "#d4d4d4" : "#171717"),
        warning: cssVar("--pixel-border-muted", isDark ? "#737373" : "#525252"),
      }
    : {
        primary: themeColor("primary", "#7b5cff"),
        secondary: themeColor("secondary", "#4f8bff"),
        success: themeColor("success", "#22c55e"),
        warning: themeColor("warning", "#f59e0b"),
      };
  const tip = isPixel
    ? {
        background: cssVar("--pixel-surface", isDark ? "#161616" : "#ffffff"),
        color: cssVar("--pixel-text", isDark ? "#fafafa" : "#111111"),
        border: `2px solid ${cssVar("--pixel-border", isDark ? "#d4d4d4" : "#171717")}`,
        borderRadius: 2,
        boxShadow: `3px 3px 0 0 ${cssVar("--pixel-shadow", isDark ? "#4a4a4a" : "#171717")}`,
      }
    : { background: themeColor("content1", "#111"), border: "none", borderRadius: 8 };
  // 延迟:每个目标一条线。key = "a<目标id>" / "l<目标id>"
  const probeTargets: any[] = probe?.targets || [];
  const probeRows: any[] = (() => {
    const m = new Map<number, any>();
    for (const p of probe?.points || []) {
      const row = m.get(p.ts) || { ts: p.ts, t: fmtTime(p.ts, range) };
      row["a" + p.targetId] = p.avg;
      row["l" + p.targetId] = p.loss;
      m.set(p.ts, row);
    }
    return [...m.values()].sort((a, b) => a.ts - b.ts);
  })();
  const LINE_COLORS = isPixel
    ? (isDark ? PIXEL_DARK_LINES : PIXEL_LIGHT_LINES)
    : [C.primary, C.secondary, C.success, C.warning, "#ec4899", "#14b8a6", "#f97316", "#a3e635"];
  const totalRx = points.reduce((s, p) => s + (p.rx || 0), 0);
  const totalTx = points.reduce((s, p) => s + (p.tx || 0), 0);

  return (
    <Modal isOpen={!!node} onClose={onClose} size="4xl" scrollBehavior="inside" placement="center">
      <ModalContent>
        <ModalHeader className="flex flex-col gap-1">
          <div className="flex items-center justify-between gap-2 flex-wrap pr-6">
            <span className="truncate">{node?.name} · 历史监控</span>
            <div className="flex flex-wrap gap-1">
              {RANGES.map((r) => (
                <Button
                  key={r.key}
                  size="sm"
                  variant={range === r.key ? "solid" : "flat"}
                  color={range === r.key ? "primary" : "default"}
                  onPress={() => setRange(r.key)}
                >
                  {r.label}
                </Button>
              ))}
            </div>
          </div>
        </ModalHeader>
        <ModalBody className="pb-6">
          {loading ? (
            <div className="flex justify-center py-16">
              <Spinner label="正在加载曲线数据..." />
            </div>
          ) : error ? (
            <div className="tms-inline-alert-danger rounded-lg border border-danger/40 bg-danger/10 py-10 px-4 text-center space-y-3">
              <div className="text-sm font-medium text-danger">{error}</div>
              <div>
                <Button
                  size="sm"
                  color="danger"
                  variant="flat"
                  onPress={() => setReloadTick((v) => v + 1)}
                >
                  重试加载
                </Button>
              </div>
            </div>
          ) : points.length === 0 ? (
            <div className="tms-empty-dashed rounded-lg border border-dashed border-divider text-center text-default-500 py-12 px-4 text-sm leading-relaxed">
              该时间范围内暂无采样记录。转发机保持在线时面板每分钟自动采集一次，请稍后再查看。
            </div>
          ) : (
            <div className="space-y-3">
              <div className="grid grid-cols-2 gap-3 text-sm">
                <div className="tms-metric-tile rounded-xl bg-primary/10 px-3 py-2">
                  <div className="text-xs text-default-500">所选时段 下行总计</div>
                  <div className="font-semibold font-mono tabular-nums">{fmtBytes(totalRx)}</div>
                </div>
                <div className="tms-metric-tile rounded-xl bg-secondary/10 px-3 py-2">
                  <div className="text-xs text-default-500">所选时段 上行总计</div>
                  <div className="font-semibold font-mono tabular-nums">{fmtBytes(totalTx)}</div>
                </div>
              </div>
              <div className="grid grid-cols-1 md:grid-cols-2 gap-3">
                <ChartBox title="CPU (%)">
                  <AreaChart data={points}>
                    <CartesianGrid strokeDasharray="3 3" strokeOpacity={0.15} />
                    <XAxis dataKey="t" tick={AXIS} minTickGap={40} />
                    <YAxis tick={AXIS} domain={[0, 100]} width={32} />
                    <Tooltip contentStyle={tip} />
                    <Area type="monotone" dataKey="cpu" name="平均" stroke={C.primary} fill={C.primary} fillOpacity={0.2} dot={false} isAnimationActive={false} />
                    <Area type="monotone" dataKey="cpuMax" name="峰值" stroke={C.warning} fill="none" strokeDasharray="3 3" dot={false} isAnimationActive={false} />
                  </AreaChart>
                </ChartBox>
                <ChartBox title="内存 (%)">
                  <AreaChart data={points}>
                    <CartesianGrid strokeDasharray="3 3" strokeOpacity={0.15} />
                    <XAxis dataKey="t" tick={AXIS} minTickGap={40} />
                    <YAxis tick={AXIS} domain={[0, 100]} width={32} />
                    <Tooltip contentStyle={tip} />
                    <Area type="monotone" dataKey="mem" name="内存" stroke={C.success} fill={C.success} fillOpacity={0.2} dot={false} isAnimationActive={false} />
                  </AreaChart>
                </ChartBox>
                <ChartBox title="网速(平均,每秒)">
                  <AreaChart data={points}>
                    <CartesianGrid strokeDasharray="3 3" strokeOpacity={0.15} />
                    <XAxis dataKey="t" tick={AXIS} minTickGap={40} />
                    <YAxis tick={AXIS} tickFormatter={fmtBytes} width={44} />
                    <Tooltip formatter={(v: any) => fmtBytes(Number(v)) + "/s"} contentStyle={tip} />
                    <Legend wrapperStyle={{ fontSize: 11 }} />
                    <Area type="monotone" dataKey="rxRate" name="下行" stroke={C.primary} fill={C.primary} fillOpacity={0.15} dot={false} isAnimationActive={false} />
                    <Area type="monotone" dataKey="txRate" name="上行" stroke={C.secondary} fill={C.secondary} fillOpacity={0.15} dot={false} isAnimationActive={false} />
                  </AreaChart>
                </ChartBox>
                <ChartBox title={`流量(每${step >= 3600 ? (step === 3600 ? "小时" : ` ${step / 3600} 小时`) : step === 60 ? "分钟" : ` ${step / 60} 分钟`})`}>
                  <BarChart data={points}>
                    <CartesianGrid strokeDasharray="3 3" strokeOpacity={0.15} />
                    <XAxis dataKey="t" tick={AXIS} minTickGap={40} />
                    <YAxis tick={AXIS} tickFormatter={fmtBytes} width={44} />
                    <Tooltip formatter={(v: any) => fmtBytes(Number(v))} contentStyle={tip} />
                    <Legend wrapperStyle={{ fontSize: 11 }} />
                    <Bar dataKey="rx" name="下行" stackId="a" fill={C.primary} isAnimationActive={false} />
                    <Bar dataKey="tx" name="上行" stackId="a" fill={C.secondary} isAnimationActive={false} />
                  </BarChart>
                </ChartBox>
              </div>
            </div>
          )}
          {!loading && probeError && (
            <div className="tms-inline-alert-danger rounded-lg border border-danger/40 bg-danger/10 p-3 mt-1 flex items-center justify-between gap-3 flex-wrap" role="alert">
              <span className="text-xs text-danger">{probeError}</span>
              <Button size="sm" color="danger" variant="flat" onPress={() => setReloadTick((v) => v + 1)}>
                重试延迟监测
              </Button>
            </div>
          )}
          {!loading && !probeError && probe && (
            <div className="tms-subpanel-card rounded-xl border border-divider bg-content1/60 p-3 mt-1">
              <div className="text-xs font-medium text-default-600 mb-2">延迟(TCP 建连,毫秒) · 每 5 分钟测一次</div>
              {!probe.supported ? (
                <div className="text-xs text-default-500 leading-relaxed py-2 space-y-2">
                  <div>
                    当前转发机节点程序版本为 <span className="font-mono">{probe.version || "旧版本"}</span>，延迟监测需要 <span className="font-mono">{probe.minVersion}</span> 及以上版本。在转发机上执行以下命令并选择「2. 更新」即可平滑升级（保留原有配置）：
                  </div>
                  <div className="flex flex-col sm:flex-row sm:items-center gap-2">
                    <code className="flex-1 font-mono text-[11px] break-all bg-default-100 rounded p-2">
                      {UPGRADE_CMD}
                    </code>
                    <Button
                      size="sm"
                      variant="flat"
                      color={cmdCopied ? "success" : "default"}
                      className="shrink-0"
                      onPress={handleCopyUpgradeCmd}
                    >
                      {cmdCopied ? "已复制 ✓" : "复制命令"}
                    </Button>
                  </div>
                </div>
              ) : probeTargets.length === 0 ? (
                <div className="text-xs text-default-500 py-3">暂无探测目标，可前往「监控」页的「延迟目标」标签添加。</div>
              ) : probeRows.length === 0 ? (
                <div className="text-xs text-default-500 py-3">暂无探测采样，节点在线连接后约 5 分钟产出首批数据。</div>
              ) : (
                <div className="h-56 w-full text-default-500">
                  <ResponsiveContainer width="100%" height="100%">
                    <LineChart data={probeRows}>
                      <CartesianGrid strokeDasharray="3 3" strokeOpacity={0.15} />
                      <XAxis dataKey="t" tick={AXIS} minTickGap={40} />
                      <YAxis tick={AXIS} width={40} />
                      <Tooltip
                        contentStyle={tip}
                        formatter={(v: any, name: any, item: any) => {
                          const id = String(item?.dataKey || "").slice(1);
                          const loss = item?.payload?.["l" + id];
                          return [v == null ? "不通" : `${v} ms${loss ? `(丢包 ${loss}%)` : ""}`, name];
                        }}
                      />
                      <Legend wrapperStyle={{ fontSize: 11 }} />
                      {probeTargets.map((t: any, i: number) => (
                        <Line
                          key={t.id}
                          type="monotone"
                          dataKey={"a" + t.id}
                          name={t.name}
                          stroke={LINE_COLORS[i % LINE_COLORS.length]}
                          strokeDasharray={isPixel ? PIXEL_DASHES[i % PIXEL_DASHES.length] : undefined}
                          dot={false}
                          connectNulls={false}
                          isAnimationActive={false}
                        />
                      ))}
                    </LineChart>
                  </ResponsiveContainer>
                </div>
              )}
            </div>
          )}
        </ModalBody>
      </ModalContent>
    </Modal>
  );
}
