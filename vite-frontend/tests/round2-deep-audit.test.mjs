import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { describe, it } from "node:test";
import { fileURLToPath, pathToFileURL } from "node:url";
import esbuild from "esbuild";

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const FRONTEND_ROOT = path.resolve(__dirname, "..");

let bundleSeq = 0;
async function loadTsModule(entryRelPath, mocks = {}) {
  const absEntry = path.resolve(FRONTEND_ROOT, entryRelPath);
  const tmpFile = path.resolve(
    __dirname,
    `.tmp-round2-bundle-${process.pid}-${++bundleSeq}.mjs`,
  );

  await esbuild.build({
    entryPoints: [absEntry],
    bundle: true,
    outfile: tmpFile,
    format: "esm",
    platform: "node",
    jsx: "automatic",
    define: {
      "import.meta.env": "{}",
    },
    external: ["react", "react-dom", "react/jsx-runtime"],
    plugins: [
      {
        name: "alias-and-mocks",
        setup(build) {
          for (const pkg of Object.keys(mocks)) {
            build.onResolve(
              {
                filter: new RegExp(
                  `^${pkg.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}$`,
                ),
              },
              () => ({
                path: pkg,
                namespace: "test-mock",
              }),
            );
          }
          build.onLoad({ filter: /.*/, namespace: "test-mock" }, (args) => ({
            contents: mocks[args.path],
            loader: "jsx",
          }));
          build.onResolve({ filter: /^@\// }, (args) => ({
            path: path.resolve(FRONTEND_ROOT, "src", args.path.slice(2)),
          }));
        },
      },
    ],
  });

  try {
    return await import(pathToFileURL(tmpFile).href);
  } finally {
    try {
      fs.unlinkSync(tmpFile);
    } catch {
      // ignore cleanup error
    }
  }
}

describe("第 2 轮前端核心业务链路回归测试", () => {
  it("formatProxyHostPort 对裸 IPv6 自动包裹方括号且不二次包裹，IPv4 与域名保持原样", async () => {
    const { formatProxyHostPort } = await loadTsModule(
      "src/components/socks-nodes-card.tsx",
      {
        "@heroui/button": `export function Button() { return null; }`,
        "@heroui/chip": `export function Chip() { return null; }`,
        "@heroui/input": `export function Input() { return null; }`,
        "react-hot-toast": `export default { success() {}, error() {} };`,
        "@/utils/clipboard": `export async function copyTextToClipboard() { return true; }`,
        "@/api": `export async function testSocksNode() { return { code: 0 }; }`,
      },
    );

    assert.equal(formatProxyHostPort("203.0.113.5", 20001), "203.0.113.5:20001");
    assert.equal(formatProxyHostPort("hk.example.com", 443), "hk.example.com:443");
    assert.equal(formatProxyHostPort("2001:db8::1", 20001), "[2001:db8::1]:20001");
    assert.equal(formatProxyHostPort("  2001:db8::1  ", 20001), "[2001:db8::1]:20001");
    assert.equal(formatProxyHostPort("[2001:db8::1]", 20001), "[2001:db8::1]:20001");
  });

  it("user.tsx reloadSubLines 在重置聚合订阅后同步刷新 subAllToken 与 subQuantumultXEnabled", () => {
    const userTsx = fs.readFileSync(
      path.resolve(FRONTEND_ROOT, "src/pages/user.tsx"),
      "utf8",
    );
    const reloadStart = userTsx.indexOf("const reloadSubLines =");
    assert.ok(reloadStart > 0, "user.tsx 应包含 reloadSubLines 函数");
    const reloadBlock = userTsx.slice(reloadStart, reloadStart + 650);
    assert.match(reloadBlock, /setSubAllToken\(d\.allSubToken\)/);
    assert.match(reloadBlock, /setSubQuantumultXEnabled\(d\.quantumultXEnabled\)/);
  });

  it("relay.tsx 与 inbound.tsx：中转自用弹窗支持 Clash 订阅复制，且分配接口透传 firstError 同步告警", () => {
    const relayTsx = fs.readFileSync(
      path.resolve(FRONTEND_ROOT, "src/pages/relay.tsx"),
      "utf8",
    );
    const inboundTsx = fs.readFileSync(
      path.resolve(FRONTEND_ROOT, "src/pages/inbound.tsx"),
      "utf8",
    );

    // 1) relay.tsx 自用弹窗补齐 Clash / Mihomo 订阅地址与复制按钮（与 inbound.tsx 对齐）
    assert.match(
      relayTsx,
      /setSelfClashUrl\(`\$\{sb\}\/api\/v1\/open_api\/clash\?token=\$\{res\.data\.subToken\}`\)/,
    );
    assert.match(relayTsx, /复制 Clash \/ Mihomo 版/);

    // 2) relay.tsx 与 inbound.tsx 分配结果遇到 res.data?.firstError 时必须弹出错误告警而非静默提示成功
    assert.match(relayTsx, /const warnMsg = res\.data\?\.firstError;/);
    assert.match(inboundTsx, /const warnMsg = res\.data\?\.firstError;/);
  });

  it("forward.tsx 与 tunnel.tsx 提交时清洗空白 interfaceName，且编辑转发完整保留 expTime 与 speedId", () => {
    const forwardTsx = fs.readFileSync(
      path.resolve(FRONTEND_ROOT, "src/pages/forward.tsx"),
      "utf8",
    );
    const tunnelTsx = fs.readFileSync(
      path.resolve(FRONTEND_ROOT, "src/pages/tunnel.tsx"),
      "utf8",
    );

    assert.match(forwardTsx, /expTime:\s*forward\.expTime\s*\?\?\s*null/);
    assert.match(forwardTsx, /speedId:\s*forward\.speedId\s*\?\?\s*null/);
    assert.match(forwardTsx, /interfaceName:\s*\(form\.interfaceName\s*\|\|\s*['"]{2}\)\.trim\(\)/);
    assert.match(tunnelTsx, /interfaceName:\s*\(form\.interfaceName\s*\|\|\s*['"]{2}\)\.trim\(\)/);
  });
});
