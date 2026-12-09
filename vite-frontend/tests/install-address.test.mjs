import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { describe, it } from "node:test";
import { fileURLToPath } from "node:url";
import ts from "typescript";

const sourcePath = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../src/utils/install-address.ts");
const source = fs.readFileSync(sourcePath, "utf8");
const js = ts.transpile(source, { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 });
const module = { exports: {} };
new Function("module", "exports", js)(module, module.exports);
const { isValidInstallAddress, resolveInstallAddressDecision } = module.exports;
const nodePageSource = fs.readFileSync(path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../src/pages/node.tsx"), "utf8");

describe("node install address validation", () => {
  it("accepts proxy hosts, custom ports, IPv4 and bracketed IPv6", () => {
    for (const address of ["panel.example.com", "panel.example.com:8443", "203.0.113.4:9443", "[2001:db8::1]:6365", "[2001:0db8:0000:0000:0000:0000:0000:0001]:7443", "2001:db8::1", "2001:db8::1:6365", "[::1]", "localhost:5000"]) {
      assert.equal(isValidInstallAddress(address), true, address);
    }
  });

  it("rejects schemes, paths, malformed hosts and invalid ports", () => {
    for (const address of ["https://panel.example.com", "panel.example.com/path", "panel.example.com:0", "panel.example.com:65536", "999.1.1.1", "999.1.1.1:443", "bad_domain.example:443", "panel;example.com:6365", "[2001:db8::1]:65536", "[not-ipv6]:443", ""]) {
      assert.equal(isValidInstallAddress(address), false, address);
    }
  });

  it("requires explicit save and never infers the backend port from the panel URL", () => {
    assert.match(nodePageSource, /updateConfig\('ip', installAddress\.trim\(\)\)/);
    assert.doesNotMatch(nodePageSource, /window\.location\.hostname}:6365/);
    assert.match(nodePageSource, /保存地址并生成命令/);
    assert.match(nodePageSource, /地址已保存，但生成命令失败/);
  });

  it("covers copy modal, cancellation, fetch failures and saved-address retry recovery", () => {
    assert.match(nodePageSource, /toast\.success\('安装命令已复制到剪贴板'\)[\s\S]*closeInstallDialog\(\)/);
    assert.match(nodePageSource, /if \(await copyText\(res\.data\)\)[\s\S]*setShowInstallCommand\(true\)[\s\S]*setInstallCommandModal\(true\)/);
    assert.match(nodePageSource, /const closeInstallDialog = \(\) => \{[\s\S]*setPendingInstallNode\(null\)[\s\S]*setInstallAddress\(''\)[\s\S]*setInstallCommand\(''\)/);
    assert.match(nodePageSource, /retryInstallGeneration \? <Button[\s\S]*>重试<\/Button>/);
    assert.match(nodePageSource, /getConfigByName\('ip'\)[\s\S]*catch \(error\)[\s\S]*读取节点安装地址失败，请重试/);
    assert.doesNotMatch(nodePageSource, /读取节点安装地址失败，请在弹窗中确认并保存地址/);
    assert.match(nodePageSource, /typeof config\.data\.value === 'string'/);
  });

  it("routes blank rows and invalid backend addresses to confirmation, keeps valid legacy values on copy", () => {
    const generatedCommand = { code: 0, data: "./install.sh -a panel.example.com:8443 -s secret" };
    assert.equal(resolveInstallAddressDecision(generatedCommand, { code: 0, data: { name: "ip", value: "   " } }), "confirm");
    assert.equal(resolveInstallAddressDecision(generatedCommand, { code: 0, data: { name: "ip", value: "https://panel.example.com" } }), "confirm");
    assert.equal(resolveInstallAddressDecision(generatedCommand, { code: 0, data: { name: "ip", value: "panel.example.com:8443" } }), "copy");
    assert.equal(resolveInstallAddressDecision(generatedCommand, { code: -1, msg: "配置不存在" }), "copy");
    assert.equal(resolveInstallAddressDecision({ code: -1, msg: "NODE_INSTALL_ADDRESS_MISSING" }, { code: 0, data: { name: "ip", value: "" } }), "confirm");
    assert.equal(resolveInstallAddressDecision(generatedCommand, { code: -1, msg: "网络请求失败" }), "retry");
    assert.equal(resolveInstallAddressDecision({ code: -1, msg: "服务器不可用" }, null), "retry");
  });
});
