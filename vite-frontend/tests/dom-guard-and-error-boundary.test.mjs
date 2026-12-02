import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { describe, it } from "node:test";
import { fileURLToPath, pathToFileURL } from "node:url";
import esbuild from "esbuild";
import React, { useState } from "react";
import { flushSync } from "react-dom";
import ReactDOMClient from "react-dom/client";

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const FRONTEND_ROOT = path.resolve(__dirname, "..");

/**
 * 构建一套严格遵循 W3C DOM 规范（非直接子节点操作必抛 NotFoundError）的独立 DOM 环境，
 * 用于驱动真实 React 18 Fiber reconciler (createRoot + flushSync) 复现与验证外部翻译篡改场景。
 */
function createSpecCompliantDom() {
  function createNotFoundError(op, detail) {
    const err = new Error(`Failed to execute '${op}' on 'Node': ${detail}`);
    err.name = "NotFoundError";
    return err;
  }

  class MockNode {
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

    get lastChild() {
      return this.childNodes[this.childNodes.length - 1] ?? null;
    }

    get nextSibling() {
      if (!this.parentNode) return null;
      const idx = this.parentNode.childNodes.indexOf(this);
      return idx >= 0 && idx + 1 < this.parentNode.childNodes.length
        ? this.parentNode.childNodes[idx + 1]
        : null;
    }

    get previousSibling() {
      if (!this.parentNode) return null;
      const idx = this.parentNode.childNodes.indexOf(this);
      return idx > 0 ? this.parentNode.childNodes[idx - 1] : null;
    }

    get parentElement() {
      return this.parentNode && this.parentNode.nodeType === 1 ? this.parentNode : null;
    }

    contains(other) {
      let cur = other;
      while (cur) {
        if (cur === this) return true;
        cur = cur.parentNode;
      }
      return false;
    }

    appendChild(newNode) {
      return this.insertBefore(newNode, null);
    }

    insertBefore(newNode, referenceNode) {
      if (!newNode || !(newNode instanceof MockNode)) {
        throw new TypeError("Failed to execute 'insertBefore' on 'Node': parameter 1 is not of type 'Node'.");
      }
      if (referenceNode !== null && referenceNode !== undefined) {
        if (!(referenceNode instanceof MockNode)) {
          throw new TypeError("Failed to execute 'insertBefore' on 'Node': parameter 2 is not of type 'Node'.");
        }
        if (referenceNode.parentNode !== this) {
          throw createNotFoundError(
            "insertBefore",
            "The node before which the new node is to be inserted is not a child of this node.",
          );
        }
      }

      if (newNode.parentNode) {
        const oldIdx = newNode.parentNode.childNodes.indexOf(newNode);
        if (oldIdx >= 0) {
          newNode.parentNode.childNodes.splice(oldIdx, 1);
        }
      }

      newNode.parentNode = this;
      if (referenceNode === null || referenceNode === undefined) {
        this.childNodes.push(newNode);
      } else {
        const refIdx = this.childNodes.indexOf(referenceNode);
        this.childNodes.splice(refIdx, 0, newNode);
      }
      return newNode;
    }

    removeChild(child) {
      if (!child || !(child instanceof MockNode)) {
        throw new TypeError("Failed to execute 'removeChild' on 'Node': parameter 1 is not of type 'Node'.");
      }
      if (child.parentNode !== this) {
        throw createNotFoundError(
          "removeChild",
          "The node to be removed is not a child of this node.",
        );
      }
      const idx = this.childNodes.indexOf(child);
      if (idx >= 0) {
        this.childNodes.splice(idx, 1);
      }
      child.parentNode = null;
      return child;
    }

    get textContent() {
      if (this.nodeType === 3 || this.nodeType === 8) {
        return this._data ?? "";
      }
      return this.childNodes.map((c) => c.textContent).join("");
    }

    set textContent(val) {
      const str = String(val ?? "");
      if (this.nodeType === 3 || this.nodeType === 8) {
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

  class MockText extends MockNode {
    constructor(data, ownerDocument) {
      super(3, "#text", ownerDocument);
      this._data = String(data ?? "");
    }

    get nodeValue() {
      return this._data;
    }

    set nodeValue(val) {
      this._data = String(val ?? "");
    }

    get data() {
      return this._data;
    }

    set data(val) {
      this._data = String(val ?? "");
    }
  }

  class MockComment extends MockNode {
    constructor(data, ownerDocument) {
      super(8, "#comment", ownerDocument);
      this._data = String(data ?? "");
    }

    get nodeValue() {
      return this._data;
    }

    set nodeValue(val) {
      this._data = String(val ?? "");
    }
  }

  class MockElement extends MockNode {
    constructor(tagName, ownerDocument, namespaceURI = "http://www.w3.org/1999/xhtml") {
      const upper = String(tagName).toUpperCase();
      super(1, upper, ownerDocument);
      this.tagName = upper;
      this.namespaceURI = namespaceURI;
      this.style = {};
      this.attributes = new Map();
      this.className = "";
    }

    setAttribute(name, value) {
      const v = String(value);
      this.attributes.set(name, v);
      if (name === "class") this.className = v;
    }

    getAttribute(name) {
      return this.attributes.has(name) ? this.attributes.get(name) : null;
    }

    removeAttribute(name) {
      this.attributes.delete(name);
      if (name === "class") this.className = "";
    }

    addEventListener() {}
    removeEventListener() {}

    get innerHTML() {
      return this.childNodes
        .map((c) => {
          if (c.nodeType === 3) return c.data;
          if (c.nodeType === 8) return `<!--${c.nodeValue}-->`;
          if (c.nodeType === 1) {
            const tag = c.tagName.toLowerCase();
            return `<${tag}>${c.innerHTML}</${tag}>`;
          }
          return "";
        })
        .join("");
    }

    set innerHTML(val) {
      for (const c of this.childNodes) {
        c.parentNode = null;
      }
      this.childNodes = [];
      if (val) {
        this.appendChild(this.ownerDocument.createTextNode(String(val)));
      }
    }
  }

  class MockDocument extends MockNode {
    constructor() {
      super(9, "#document", null);
      this.documentElement = new MockElement("html", this);
      this.body = new MockElement("body", this);
      this.documentElement.appendChild(this.body);
      this.appendChild(this.documentElement);
      this.activeElement = this.body;
    }

    createElement(tag) {
      return new MockElement(tag, this);
    }

    createElementNS(ns, tag) {
      return new MockElement(tag, this, ns);
    }

    createTextNode(text) {
      return new MockText(text, this);
    }

    createComment(data) {
      return new MockComment(data, this);
    }

    addEventListener() {}
    removeEventListener() {}
  }

  const doc = new MockDocument();
  const win = {
    document: doc,
    Node: MockNode,
    Element: MockElement,
    HTMLElement: MockElement,
    HTMLIFrameElement: class HTMLIFrameElement extends MockElement {},
    Text: MockText,
    navigator: { userAgent: "NodeTest" },
    location: {
      href: "http://localhost/",
      pathname: "/",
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

  return { MockNode, MockElement, MockText, doc, win };
}

function installGlobalDom(env) {
  globalThis.window = env.win;
  globalThis.document = env.doc;
  globalThis.Node = env.MockNode;
  globalThis.Element = env.MockElement;
  globalThis.HTMLElement = env.MockElement;
  globalThis.HTMLIFrameElement = env.win.HTMLIFrameElement;
  globalThis.Text = env.MockText;
}

/**
 * 使用 esbuild 编译加载项目内真实 TypeScript / TSX 模块。
 * 通过临时文件在项目目录树内加载，确保与测试宿主共享同一个 React 单例。
 */
let moduleCounter = 0;
async function loadTsModule(entryRelPath, mocks = {}) {
  const absEntry = path.resolve(FRONTEND_ROOT, entryRelPath);
  const tmpFile = path.resolve(
    __dirname,
    `.tmp-test-bundle-${process.pid}-${++moduleCounter}.mjs`,
  );

  await esbuild.build({
    entryPoints: [absEntry],
    bundle: true,
    outfile: tmpFile,
    format: "esm",
    platform: "node",
    jsx: "automatic",
    external: ["react", "react-dom", "react/jsx-runtime"],
    plugins: [
      {
        name: "alias-and-mocks",
        setup(build) {
          for (const pkg of Object.keys(mocks)) {
            build.onResolve(
              { filter: new RegExp(`^${pkg.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}$`) },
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

/**
 * 模拟 Chrome / Edge 浏览器自动翻译行为：
 * 将指定宿主元素下的裸 Text 节点抽离并包裹进双层 `<font style="vertical-align: inherit;">` 中。
 */
function simulateBrowserTranslateWrapping(doc, element, translatedText) {
  const textNode = element.childNodes.find((n) => n.nodeType === 3);
  assert.ok(textNode, "预期找到原始裸 Text 节点");

  const outerFont = doc.createElement("font");
  outerFont.setAttribute("style", "vertical-align: inherit;");
  const innerFont = doc.createElement("font");
  innerFont.setAttribute("style", "vertical-align: inherit;");

  element.insertBefore(outerFont, textNode);
  outerFont.appendChild(innerFont);
  innerFont.appendChild(textNode);
  if (translatedText !== undefined) {
    textNode.data = translatedText;
  }

  return { textNode, outerFont, innerFont };
}

describe("浏览器翻译 DOM 篡改防护与 ErrorBoundary 回归测试", () => {
  it("对照组：未安装守卫时，外部将文本包裹进 <font> 后触发 React insertBefore / removeChild 均会抛出 NotFoundError", () => {
    const env = createSpecCompliantDom();
    installGlobalDom(env);

    const origConsoleError = console.error;
    console.error = () => {};
    try {
      // 1) 复现 insertBefore 崩溃
      const container1 = env.doc.createElement("div");
      env.doc.body.appendChild(container1);
      const root1 = ReactDOMClient.createRoot(container1);

      let setLoadingState;
      function VulnerableButton() {
        const [loading, setLoading] = useState(false);
        setLoadingState = setLoading;
        return React.createElement(
          "button",
          null,
          loading ? React.createElement("span", { className: "spinner" }, "⏳") : null,
          "登录",
        );
      }

      flushSync(() => {
        root1.render(React.createElement(VulnerableButton));
      });
      simulateBrowserTranslateWrapping(env.doc, container1.firstChild, "Login");

      assert.throws(
        () => {
          flushSync(() => {
            setLoadingState(true);
          });
        },
        (err) => err?.name === "NotFoundError" && /insertBefore/.test(err.message),
      );

      // 2) 复现 removeChild 崩溃（含相邻元素兄弟时卸载被包裹的裸文本）
      const container2 = env.doc.createElement("div");
      env.doc.body.appendChild(container2);
      const root2 = ReactDOMClient.createRoot(container2);

      let setVisibleState;
      function VulnerableBadge() {
        const [visible, setVisible] = useState(true);
        setVisibleState = setVisible;
        return React.createElement(
          "div",
          null,
          React.createElement("i", null, "•"),
          visible ? "在线" : null,
        );
      }

      flushSync(() => {
        root2.render(React.createElement(VulnerableBadge));
      });
      simulateBrowserTranslateWrapping(env.doc, container2.firstChild, "Online");

      assert.throws(
        () => {
          flushSync(() => {
            setVisibleState(false);
          });
        },
        (err) => err?.name === "NotFoundError" && /removeChild/.test(err.message),
      );
    } finally {
      console.error = origConsoleError;
    }
  });

  it("安装守卫后：外部 <font> 双层包裹裸文本时触发 React insertBefore 不崩溃且保持正确前插顺序", async () => {
    const { installDomMutationGuard } = await loadTsModule("src/utils/dom-guard.ts");
    const env = createSpecCompliantDom();
    installGlobalDom(env);

    const warnings = [];
    installDomMutationGuard({
      targetPrototype: env.MockNode.prototype,
      onWarn: (msg, detail) => warnings.push({ msg, detail }),
    });

    const container = env.doc.createElement("div");
    env.doc.body.appendChild(container);
    const root = ReactDOMClient.createRoot(container);

    let setLoadingState;
    function GuardedButton() {
      const [loading, setLoading] = useState(false);
      setLoadingState = setLoading;
      return React.createElement(
        "button",
        null,
        loading ? React.createElement("span", { className: "spinner" }, "⏳") : null,
        loading ? "登录中..." : "登录",
      );
    }

    flushSync(() => {
      root.render(React.createElement(GuardedButton));
    });

    const btn = container.firstChild;
    simulateBrowserTranslateWrapping(env.doc, btn, "Login");

    assert.doesNotThrow(() => {
      flushSync(() => {
        setLoadingState(true);
      });
    });

    assert.equal(btn.childNodes[0].tagName, "SPAN", "新插入的 spinner 应位于外层 <font> 正前方");
    assert.equal(btn.childNodes[1].tagName, "FONT", "包裹文本节点的外层 <font> 位于其后");
    assert.equal(btn.textContent, "⏳登录中...");
    assert.equal(warnings.length, 1);
    assert.match(warnings[0].msg, /insertBefore/);

    assert.doesNotThrow(() => {
      flushSync(() => {
        setLoadingState(false);
      });
    });
    assert.equal(btn.textContent, "登录");
  });

  it("安装守卫后：外部 <font> 包裹节点被 React removeChild 卸载时安全解包并清理空 <font> 外壳", async () => {
    const { installDomMutationGuard } = await loadTsModule("src/utils/dom-guard.ts");
    const env = createSpecCompliantDom();
    installGlobalDom(env);

    const warnings = [];
    installDomMutationGuard({
      targetPrototype: env.MockNode.prototype,
      onWarn: (msg, detail) => warnings.push({ msg, detail }),
    });

    const container = env.doc.createElement("div");
    env.doc.body.appendChild(container);
    const root = ReactDOMClient.createRoot(container);

    let setVisibleState;
    function ConditionalStatusWithSibling() {
      const [visible, setVisible] = useState(true);
      setVisibleState = setVisible;
      return React.createElement(
        "div",
        null,
        React.createElement("i", null, "•"),
        visible ? "正在加载节点状态..." : React.createElement("em", null, "就绪"),
      );
    }

    flushSync(() => {
      root.render(React.createElement(ConditionalStatusWithSibling));
    });

    const wrapperDiv = container.firstChild;
    simulateBrowserTranslateWrapping(env.doc, wrapperDiv, "Loading node status...");
    assert.equal(wrapperDiv.innerHTML, "<i>•</i><font><font>Loading node status...</font></font>");

    // 切换状态触发 React 对被 <font> 包裹的旧 Text 节点调用 removeChild，并挂载 <em>
    assert.doesNotThrow(() => {
      flushSync(() => {
        setVisibleState(false);
      });
    });

    assert.equal(wrapperDiv.innerHTML, "<i>•</i><em>就绪</em>", "空 <font> 包裹壳应被彻底清理，不损伤相邻兄弟元素");
    assert.ok(warnings.some((w) => /removeChild/.test(w.msg)));
  });

  it("安装守卫后：当参考节点或目标节点已被外部脚本彻底摘除时安全降级且不破坏合法 DOM 操作", async () => {
    const { installDomMutationGuard } = await loadTsModule("src/utils/dom-guard.ts");
    const env = createSpecCompliantDom();
    installGlobalDom(env);

    const warnings = [];
    installDomMutationGuard({
      targetPrototype: env.MockNode.prototype,
      onWarn: (msg) => warnings.push(msg),
    });

    // 幂等性验证：重复安装不会二次包裹
    const patchedInsert = env.MockNode.prototype.insertBefore;
    installDomMutationGuard({ targetPrototype: env.MockNode.prototype });
    assert.equal(env.MockNode.prototype.insertBefore, patchedInsert);

    const parent = env.doc.createElement("ul");
    const a = env.doc.createElement("li");
    a.textContent = "A";
    const b = env.doc.createElement("li");
    b.textContent = "B";
    parent.appendChild(a);
    parent.appendChild(b);

    // 合法 DOM 重排：将 B 插到 A 前面，零告警且语义一致
    parent.insertBefore(b, a);
    assert.equal(parent.textContent, "BA");
    assert.equal(warnings.length, 0);

    // 异常场景：孤立节点 detached 不属于 parent
    const detached = env.doc.createElement("li");
    const c = env.doc.createElement("li");
    c.textContent = "C";

    assert.doesNotThrow(() => {
      parent.insertBefore(c, detached);
    });
    assert.equal(parent.textContent, "BAC", "参考节点脱离时应安全追加到末尾");

    assert.doesNotThrow(() => {
      const res = parent.removeChild(detached);
      assert.equal(res, detached);
    });
    assert.equal(warnings.length, 2);
  });

  it("ErrorBoundary 准确区分分包加载失败、外部 DOM 篡改与普通运行时异常，并支持 resetKey / 重试恢复", async () => {
    const { classifyBoundaryError, ErrorBoundary } = await loadTsModule(
      "src/components/error-boundary.tsx",
      {
        "@heroui/button": `
          import React from "react";
          export function Button({ children, onPress }) {
            return <button type="button" onClick={onPress}>{children}</button>;
          }
        `,
      },
    );

    // 1. 验证三类错误精确分类
    const domCnErr = new Error("无法在“Node”上执行“insertBefore”操作：要插入新节点的节点不是此节点的子节点。");
    domCnErr.name = "NotFoundError";
    const domInfo = classifyBoundaryError(domCnErr);
    assert.equal(domInfo.kind, "dom_mutation");
    assert.equal(domInfo.title, "页面渲染受到外部扩展干扰");

    const chunkErr = new TypeError(
      "Failed to fetch dynamically imported module: https://panel.example.com/assets/node-abc.js",
    );
    const chunkInfo = classifyBoundaryError(chunkErr);
    assert.equal(chunkInfo.kind, "chunk");
    assert.equal(chunkInfo.title, "页面资源已更新或加载异常");

    const runtimeErr = new Error("Cannot read properties of undefined (reading 'map')");
    const runtimeInfo = classifyBoundaryError(runtimeErr);
    assert.equal(runtimeInfo.kind, "runtime");
    assert.equal(runtimeInfo.title, "页面运行出现异常");

    // 2. 验证真实挂载下捕获异常并随 resetKey（路由变化）自动恢复渲染
    const env = createSpecCompliantDom();
    installGlobalDom(env);
    const container = env.doc.createElement("div");
    env.doc.body.appendChild(container);
    const root = ReactDOMClient.createRoot(container);

    let shouldCrash = true;
    function FlakyPage() {
      if (shouldCrash) {
        throw domCnErr;
      }
      return React.createElement("div", null, "节点页面正常渲染");
    }

    const origConsoleError = console.error;
    console.error = () => {};
    try {
      flushSync(() => {
        root.render(
          React.createElement(ErrorBoundary, { resetKey: "/node" }, React.createElement(FlakyPage)),
        );
      });
    } finally {
      console.error = origConsoleError;
    }

    assert.match(container.textContent, /页面渲染受到外部扩展干扰/);
    assert.match(container.textContent, /重试渲染/);

    // 修复条件后模拟路由变化（resetKey 改变），ErrorBoundary 应自动重置并正常渲染子组件
    shouldCrash = false;
    flushSync(() => {
      root.render(
        React.createElement(ErrorBoundary, { resetKey: "/dashboard" }, React.createElement(FlakyPage)),
      );
    });
    assert.equal(container.textContent, "节点页面正常渲染");
  });

  it("静态入口防回归：index.html 声明 zh-CN 与防翻译属性，且 main.tsx 在 createRoot 前安装 DOM 守卫", () => {
    const indexHtml = fs.readFileSync(path.resolve(FRONTEND_ROOT, "index.html"), "utf8");
    assert.match(indexHtml, /<html[^>]*\blang="zh-CN"/);
    assert.match(indexHtml, /<html[^>]*\btranslate="no"/);
    assert.match(indexHtml, /<html[^>]*\bclass="[^"]*\bnotranslate\b[^"]*"/);
    assert.match(indexHtml, /<meta\s+name="google"\s+content="notranslate"\s*\/?>/);

    const mainTsx = fs.readFileSync(path.resolve(FRONTEND_ROOT, "src/main.tsx"), "utf8");
    const guardCallIdx = mainTsx.indexOf("installDomMutationGuard()");
    const createRootIdx = mainTsx.indexOf("ReactDOM.createRoot");
    assert.ok(guardCallIdx >= 0, "main.tsx 必须调用 installDomMutationGuard()");
    assert.ok(createRootIdx > guardCallIdx, "installDomMutationGuard() 必须在 ReactDOM.createRoot 之前执行");
  });
});
