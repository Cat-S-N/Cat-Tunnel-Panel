import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { describe, it } from "node:test";
import { fileURLToPath, pathToFileURL } from "node:url";
import esbuild from "esbuild";
import React from "react";
import { flushSync } from "react-dom";
import ReactDOMClient from "react-dom/client";

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const FRONTEND_ROOT = path.resolve(__dirname, "..");

let bundleSeq = 0;
async function loadTsModule(entryRelPath, mocks = {}) {
  const absEntry = path.resolve(FRONTEND_ROOT, entryRelPath);
  const tmpFile = path.resolve(
    __dirname,
    `.tmp-audit-bundle-${process.pid}-${++bundleSeq}.mjs`,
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

function createMemoryStorage() {
  const map = new Map();
  return {
    getItem(k) {
      return map.has(String(k)) ? map.get(String(k)) : null;
    },
    setItem(k, v) {
      map.set(String(k), String(v));
    },
    removeItem(k) {
      map.delete(String(k));
    },
    clear() {
      map.clear();
    },
    get size() {
      return map.size;
    },
  };
}

function createMinimalDom() {
  class MiniNode {
    constructor(nodeType, nodeName, ownerDocument = null) {
      this.nodeType = nodeType;
      this.nodeName = nodeName;
      this.ownerDocument = ownerDocument;
      this.parentNode = null;
      this.childNodes = [];
    }
    get firstChild() {
      return this.childNodes[0] ?? null;
    }
    get nextSibling() {
      if (!this.parentNode) return null;
      const idx = this.parentNode.childNodes.indexOf(this);
      return idx >= 0 && idx + 1 < this.parentNode.childNodes.length
        ? this.parentNode.childNodes[idx + 1]
        : null;
    }
    appendChild(n) {
      return this.insertBefore(n, null);
    }
    insertBefore(newNode, refNode) {
      if (!newNode || !(newNode instanceof MiniNode)) {
        throw new TypeError("parameter 1 is not of type 'Node'.");
      }
      if (refNode !== null && refNode !== undefined) {
        if (!(refNode instanceof MiniNode)) {
          throw new TypeError("parameter 2 is not of type 'Node'.");
        }
        if (refNode.parentNode !== this) {
          const err = new Error("Not a child of this node.");
          err.name = "NotFoundError";
          throw err;
        }
      }
      if (newNode.parentNode) {
        const oldIdx = newNode.parentNode.childNodes.indexOf(newNode);
        if (oldIdx >= 0) newNode.parentNode.childNodes.splice(oldIdx, 1);
      }
      newNode.parentNode = this;
      if (refNode === null || refNode === undefined) {
        this.childNodes.push(newNode);
      } else {
        const idx = this.childNodes.indexOf(refNode);
        this.childNodes.splice(idx, 0, newNode);
      }
      return newNode;
    }
    removeChild(child) {
      if (!child || !(child instanceof MiniNode)) {
        throw new TypeError("parameter 1 is not of type 'Node'.");
      }
      if (child.parentNode !== this) {
        const err = new Error("Not a child of this node.");
        err.name = "NotFoundError";
        throw err;
      }
      const idx = this.childNodes.indexOf(child);
      if (idx >= 0) this.childNodes.splice(idx, 1);
      child.parentNode = null;
      return child;
    }
    get textContent() {
      if (this.nodeType === 3) return this._data ?? "";
      return this.childNodes.map((c) => c.textContent).join("");
    }
    set textContent(val) {
      const str = String(val ?? "");
      if (this.nodeType === 3) {
        this._data = str;
        return;
      }
      for (const c of this.childNodes) {
        c.parentNode = null;
      }
      this.childNodes = [];
      if (str.length > 0 && this.ownerDocument) {
        this.appendChild(this.ownerDocument.createTextNode(str));
      }
    }
  }

  class MiniText extends MiniNode {
    constructor(data, doc) {
      super(3, "#text", doc);
      this._data = String(data ?? "");
    }
    get nodeValue() {
      return this._data;
    }
    set nodeValue(v) {
      this._data = String(v ?? "");
    }
  }

  class MiniElement extends MiniNode {
    constructor(tag, doc) {
      const upper = String(tag).toUpperCase();
      super(1, upper, doc);
      this.tagName = upper;
      this.namespaceURI = "http://www.w3.org/1999/xhtml";
      this.style = {};
      this.attributes = new Map();
    }
    setAttribute(k, v) {
      this.attributes.set(k, String(v));
    }
    removeAttribute(k) {
      this.attributes.delete(k);
    }
    addEventListener() {}
    removeEventListener() {}
    get innerHTML() {
      return this.childNodes
        .map((c) =>
          c.nodeType === 3
            ? c._data
            : c.nodeType === 1
              ? `<${c.tagName.toLowerCase()}>${c.innerHTML}</${c.tagName.toLowerCase()}>`
              : "",
        )
        .join("");
    }
  }

  class MiniDoc extends MiniNode {
    constructor() {
      super(9, "#document", null);
      this.documentElement = new MiniElement("html", this);
      this.body = new MiniElement("body", this);
      this.documentElement.appendChild(this.body);
      this.appendChild(this.documentElement);
      this.activeElement = this.body;
    }
    createElement(tag) {
      return new MiniElement(tag, this);
    }
    createElementNS(_ns, tag) {
      return new MiniElement(tag, this);
    }
    createTextNode(t) {
      return new MiniText(t, this);
    }
    createComment() {
      return new MiniText("", this);
    }
    addEventListener() {}
    removeEventListener() {}
  }

  const doc = new MiniDoc();
  const sessionStorage = createMemoryStorage();
  const localStorage = createMemoryStorage();
  const win = {
    document: doc,
    Node: MiniNode,
    Element: MiniElement,
    HTMLElement: MiniElement,
    HTMLIFrameElement: class HTMLIFrameElement extends MiniElement {},
    Text: MiniText,
    navigator: { userAgent: "NodeTest", onLine: true },
    sessionStorage,
    localStorage,
    location: {
      href: "http://localhost/dashboard",
      pathname: "/dashboard",
      reloadCalls: 0,
      reload() {
        this.reloadCalls += 1;
      },
    },
    history: {
      length: 2,
      backCalls: 0,
      back() {
        this.backCalls += 1;
      },
    },
    addEventListener() {},
    removeEventListener() {},
    setTimeout: globalThis.setTimeout.bind(globalThis),
    clearTimeout: globalThis.clearTimeout.bind(globalThis),
  };
  doc.defaultView = win;
  return { MiniNode, MiniElement, MiniText, doc, win, sessionStorage, localStorage };
}

describe("前端与 Nginx 全栈审计回归测试", () => {
  it("Favicon 404 修复：public/favicon.ico 包含合法多尺寸 ICO 头，且 index.html 与 nginx.conf 均已配置", () => {
    const icoPath = path.resolve(FRONTEND_ROOT, "public/favicon.ico");
    assert.ok(fs.existsSync(icoPath), "public/favicon.ico 必须存在以随 Vite 构建输出到根目录");
    assert.equal(
      fs.existsSync(path.resolve(FRONTEND_ROOT, "favicon.ico")),
      false,
      "项目根目录不应残留未被 Vite 打包的孤立 favicon.ico",
    );

    const buf = fs.readFileSync(icoPath);
    assert.ok(buf.length > 6 + 32, "ICO 文件长度应包含目录头与图像数据");
    assert.equal(buf.readUInt16LE(0), 0, "ICO reserved 字段应为 0");
    assert.equal(buf.readUInt16LE(2), 1, "ICO type 字段应为 1 (ICON)");
    assert.equal(buf.readUInt16LE(4), 2, "ICO 应包含 16x16 与 32x32 两个尺寸条目");
    assert.equal(buf[6], 16);
    assert.equal(buf[6 + 16], 32);

    const indexHtml = fs.readFileSync(path.resolve(FRONTEND_ROOT, "index.html"), "utf8");
    assert.match(indexHtml, /<link\s+rel="alternate icon"\s+href="\/favicon\.ico"\s*\/?>/);

    const nginxConf = fs.readFileSync(path.resolve(FRONTEND_ROOT, "nginx.conf"), "utf8");
    assert.match(nginxConf, /location\s*=\s*\/favicon\.ico\s*\{/);
    assert.match(nginxConf, /try_files\s+\/favicon\.ico\s+\/favicon\.svg\s+=204;/);
  });

  it("DOM 守卫边界：非 Node 参数保持原生 TypeError、移动被 <font> 包裹节点自动清理空壳、循环祖先链不死循环", async () => {
    const { installDomMutationGuard } = await loadTsModule("src/utils/dom-guard.ts");
    const env = createMinimalDom();
    installDomMutationGuard({
      targetPrototype: env.MiniNode.prototype,
      onWarn: () => {},
    });

    const parent = env.doc.createElement("div");
    const validChild = env.doc.createElement("span");
    parent.appendChild(validChild);

    // 1) 非 Node 参数必须透传原生方法抛出 TypeError，而非静默追加或忽略
    assert.throws(() => parent.removeChild("not-a-node"), TypeError);
    assert.throws(() => parent.insertBefore("not-a-node", null), TypeError);
    assert.throws(() => parent.insertBefore(validChild, "not-a-node"), TypeError);

    // 2) 当原本被双层 <font> 包裹的文本节点通过 insertBefore 重排到宿主下时，自动清理变空的 <font> 外壳
    const host = env.doc.createElement("p");
    const outerFont = env.doc.createElement("font");
    const innerFont = env.doc.createElement("font");
    const wrappedText = env.doc.createTextNode("Hello");
    const tailSpan = env.doc.createElement("span");
    tailSpan.appendChild(env.doc.createTextNode("World"));

    host.appendChild(outerFont);
    outerFont.appendChild(innerFont);
    innerFont.appendChild(wrappedText);
    host.appendChild(tailSpan);
    assert.equal(host.innerHTML, "<font><font>Hello</font></font><span>World</span>");

    host.insertBefore(wrappedText, tailSpan);
    assert.equal(host.innerHTML, "Hello<span>World</span>", "移出被包裹节点后不应残留空 <font></font> 外壳");

    // 3) 异常循环祖先链必须在深度上限内安全返回，不卡死主线程
    const cycleA = env.doc.createElement("div");
    const cycleB = env.doc.createElement("div");
    cycleA.parentNode = cycleB;
    cycleB.parentNode = cycleA;
    assert.doesNotThrow(() => {
      parent.removeChild(cycleA);
    });
  });

  it("ErrorBoundary 边界：sessionStorage 脏值不阻断分包自愈刷新，且卸载时清理延迟刷新定时器", async () => {
    const { ErrorBoundary } = await loadTsModule("src/components/error-boundary.tsx", {
      "@heroui/button": `
        import React from "react";
        export function Button({ children, onPress }) {
          return <button type="button" onClick={onPress}>{children}</button>;
        }
      `,
    });

    const env = createMinimalDom();
    globalThis.window = env.win;
    globalThis.document = env.doc;
    globalThis.sessionStorage = env.sessionStorage;
    globalThis.Node = env.MiniNode;
    globalThis.Element = env.MiniElement;
    globalThis.HTMLElement = env.MiniElement;
    globalThis.HTMLIFrameElement = env.win.HTMLIFrameElement;
    globalThis.Text = env.MiniText;

    // 写入脏非数字值，验证 Number.isFinite 防护仍能触发 reload
    env.sessionStorage.setItem("tms_chunk_reload_at", "corrupted-nan-value");
    const container = env.doc.createElement("div");
    env.doc.body.appendChild(container);
    const root = ReactDOMClient.createRoot(container);

    const chunkError = new Error("Failed to fetch dynamically imported module: /assets/user-123.js");
    function BrokenLazyPage() {
      throw chunkError;
    }

    const origConsoleError = console.error;
    console.error = () => {};
    try {
      flushSync(() => {
        root.render(React.createElement(ErrorBoundary, null, React.createElement(BrokenLazyPage)));
      });
    } finally {
      console.error = origConsoleError;
    }

    assert.equal(env.win.location.reloadCalls, 1, "sessionStorage 为 NaN 时仍应正常触发一次分包刷新");

    // 验证 handleGoBack 启动的 80ms 定时器在组件卸载时被清理
    const instance = new ErrorBoundary({ children: null });
    instance.state = { hasError: true, error: chunkError };
    instance.handleGoBack();
    assert.equal(env.win.history.backCalls, 1);
    instance.componentWillUnmount();

    await new Promise((r) => setTimeout(r, 120));
    assert.equal(env.win.location.reloadCalls, 1, "卸载后延迟 reload 定时器不应继续触发");
  });

  it("safeLogout 保留皮肤、明暗模式与视图偏好，同时彻底清除登录凭据与业务缓存", async () => {
    const env = createMinimalDom();
    globalThis.localStorage = env.localStorage;
    globalThis.window = env.win;

    env.localStorage.setItem("token", "jwt-secret-token");
    env.localStorage.setItem("role_id", "0");
    env.localStorage.setItem("admin", "true");
    env.localStorage.setItem("name", "admin");
    env.localStorage.setItem("vite_config_app_name", "MyPanel");
    env.localStorage.setItem("skin", "cyber");
    env.localStorage.setItem("skinDefaultV3", "1");
    env.localStorage.setItem("pixel_mode", "dark");
    env.localStorage.setItem("heroui-theme", "dark");
    env.localStorage.setItem("forward-view-mode", "direct");

    const { safeLogout } = await loadTsModule("src/utils/logout.ts");
    safeLogout();

    assert.equal(env.localStorage.getItem("token"), null);
    assert.equal(env.localStorage.getItem("role_id"), null);
    assert.equal(env.localStorage.getItem("admin"), null);
    assert.equal(env.localStorage.getItem("vite_config_app_name"), null);
    assert.equal(env.localStorage.getItem("skin"), "cyber");
    assert.equal(env.localStorage.getItem("skinDefaultV3"), "1");
    assert.equal(env.localStorage.getItem("pixel_mode"), "dark");
    assert.equal(env.localStorage.getItem("heroui-theme"), "dark");
    assert.equal(env.localStorage.getItem("forward-view-mode"), "direct");
  });

  it("Network 401 处理：防抖窗口内二次 401 仍可靠调度跳转，且切回公开页时不悬挂 Promise", async () => {
    const env = createMinimalDom();
    globalThis.window = env.win;
    globalThis.localStorage = env.localStorage;
    Object.defineProperty(globalThis, "navigator", {
      value: env.win.navigator,
      configurable: true,
    });

    let toastCount = 0;
    const mod = await loadTsModule("src/api/network.ts", {
      axios: `
        const axiosMock = {
          defaults: { baseURL: "/api/v1/" },
          isCancel: () => false,
          get: async () => ({ data: { code: 401, msg: "token expired", data: null } }),
          post: async () => ({ data: { code: 401, msg: "token expired", data: null } }),
        };
        export default axiosMock;
      `,
      "react-hot-toast": `
        const toast = {
          error: () => { globalThis.__testToastCount = (globalThis.__testToastCount || 0) + 1; },
        };
        export default toast;
      `,
      "@/utils/panel": `
        export const getPanelAddresses = () => {};
        export const isWebViewFunc = () => false;
      `,
    });
    globalThis.__testToastCount = 0;
    const Network = mod.default;

    // 第一次在受保护路由 /dashboard 收到 401，20ms 后（在 150ms 跳转定时器触发前）路由已切回公开页 /
    env.win.location.pathname = "/dashboard";
    env.win.location.href = "http://localhost/dashboard";
    const firstPromise = Network.post("/node/list", {});
    await new Promise((r) => setTimeout(r, 20));
    env.win.location.pathname = "/";

    const firstResolved = await Promise.race([
      firstPromise,
      new Promise((_, reject) => setTimeout(() => reject(new Error("401 Promise 永久悬挂")), 500)),
    ]);
    assert.equal(firstResolved.code, 401, "切回公开页未整页跳转时，挂起的 401 请求必须正常结算");
    toastCount = globalThis.__testToastCount;
    assert.equal(toastCount, 1);

    // 紧接着在 1500ms 防抖窗口内，受保护页 /node 再次触发 401：不重复弹 toast，但必须调度重定向到 '/'
    env.win.location.pathname = "/node";
    env.win.location.href = "http://localhost/node";
    void Network.post("/node/list", {});
    await new Promise((r) => setTimeout(r, 220));
    assert.equal(globalThis.__testToastCount, 1, "1.5s 防抖窗口内不重复弹错误提示");
    assert.equal(env.win.location.href, "/", "防抖窗口内受保护路由仍必须可靠重定向回登录页");
  });

  it("核心页面源码防回归校验：配额 0 值保留、本地时区日期格式化、路由鉴权守卫与到期告警分支可达", () => {
    const readSrc = (rel) => fs.readFileSync(path.resolve(FRONTEND_ROOT, rel), "utf8");

    // 1) App.tsx 路由守卫与 resetKey
    const appTsx = readSrc("src/App.tsx");
    assert.match(appTsx, /resetKey=\{\`\$\{location\.pathname\}\$\{location\.search\}\`\}/);
    assert.match(appTsx, /path="\/tunnel"[\s\S]*?isAdmin\(\)\s*\?\s*<TunnelPage\s*\/>/);
    assert.match(appTsx, /path="\/user"[\s\S]*?isAdmin\(\)\s*\?\s*<UserPage\s*\/>/);
    assert.match(appTsx, /path="\/limit"[\s\S]*?isAdmin\(\)\s*\?\s*<LimitPage\s*\/>/);
    assert.match(appTsx, /path="\/landing"[\s\S]*?isAdmin\(\)\s*\?\s*<LandingPage\s*\/>/);
    assert.match(appTsx, /path="\*"/);

    // 2) dashboard.tsx 已过期告警分支不再被 expDate > now 死锁屏蔽
    const dashboardTsx = readSrc("src/pages/dashboard.tsx");
    assert.equal(
      dashboardTsx.includes("!isNaN(expDate.getTime()) && expDate > now"),
      false,
      "dashboard.tsx 不得再用 expDate > now 屏蔽 diffDays <= 0 的已过期提示分支",
    );

    // 3) user.tsx 使用本地日期格式化替代 UTC toISOString().split('T')[0]
    const userTsx = readSrc("src/pages/user.tsx");
    assert.equal(
      userTsx.includes(".toISOString().split('T')[0]"),
      false,
      "user.tsx 不得使用 UTC toISOString() 导致东八区日期回退一天",
    );
    assert.match(userTsx, /const formatLocalIsoDate =/);
    assert.match(userTsx, /if \(!timestamp \|\| timestamp <= 0\) return '永久有效';/);

    // 4) inbound.tsx 与 relay.tsx 允许显式传 0 GB (不单独限)
    const inboundTsx = readSrc("src/pages/inbound.tsx");
    const relayTsx = readSrc("src/pages/relay.tsx");
    assert.equal(inboundTsx.includes("if (assignForm.flowGb) payload.flow"), false);
    assert.equal(relayTsx.includes("if (assignForm.flowGb) payload.flow"), false);
    assert.match(inboundTsx, /assignForm\.flowGb !== null && assignForm\.flowGb !== undefined/);
    assert.match(relayTsx, /assignForm\.flowGb !== null && assignForm\.flowGb !== undefined/);

    // 5) H5 布局管理菜单隔离与站点名称动态监听
    const h5Tsx = readSrc("src/layouts/h5.tsx");
    const h5SimpleTsx = readSrc("src/layouts/h5-simple.tsx");
    assert.match(h5Tsx, /path:\s*'\/dashboard'[\s\S]*?adminOnly:\s*true/);
    assert.match(h5Tsx, /SITE_CONFIG_UPDATED/);
    assert.match(h5SimpleTsx, /SITE_CONFIG_UPDATED/);

    // 6) Rules of Hooks 崩溃防护：tunnel.tsx / limit.tsx / forward.tsx 严禁在 useMemo / useSortable 之前提前 return
    const tunnelTsx = readSrc("src/pages/tunnel.tsx");
    assert.ok(
      tunnelTsx.lastIndexOf("useMemo(") < tunnelTsx.indexOf("if (loading) {"),
      "tunnel.tsx 所有 useMemo 必须在 if (loading) 提前返回之前执行，防止加载完成后抛 React #310 崩溃",
    );
    const limitTsx = readSrc("src/pages/limit.tsx");
    assert.ok(
      limitTsx.lastIndexOf("useMemo(") < limitTsx.indexOf("if (loading) {"),
      "limit.tsx 所有 useMemo 必须在 if (loading) 提前返回之前执行，防止加载完成后抛 React #310 崩溃",
    );
    const forwardTsx = readSrc("src/pages/forward.tsx");
    const sortableIdx = forwardTsx.indexOf("const SortableForwardCard");
    const useSortableCallIdx = forwardTsx.indexOf("useSortable(", sortableIdx);
    const earlyNullIdx = forwardTsx.indexOf("return null;", sortableIdx);
    assert.ok(
      useSortableCallIdx > sortableIdx && earlyNullIdx > useSortableCallIdx,
      "forward.tsx SortableForwardCard 必须先调用 useSortable 再做空返回判断",
    );
  });

  it("节点历史监控切换范围时清空旧探测数据，且探测请求失败可见并支持重试", () => {
    const monitorTsx = fs.readFileSync(
      path.resolve(FRONTEND_ROOT, "src/components/node-monitor.tsx"),
      "utf8",
    );
    assert.match(monitorTsx, /setProbe\(null\);\s*setProbeError\(""\);/);
    assert.match(monitorTsx, /setProbeError\(res\.msg \|\| "获取延迟监测失败"\)/);
    assert.match(monitorTsx, /setProbeError\("网络请求异常，获取延迟监测失败"\)/);
    assert.match(monitorTsx, /!loading && probeError[\s\S]*?重试延迟监测/);
    assert.match(monitorTsx, /!loading && !probeError && probe/);
  });
});
