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
    `.tmp-pkg-bundle-${process.pid}-${++bundleSeq}.mjs`,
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
            loader: "js",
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

describe("套餐小组（Package Group）前端工具与契约测试", () => {
  it("区分服务端默认到期和显式永久，续费只提交修改过的字段", async () => {
    const { packageAssignmentExpiry, packageBindingTermPatch, formatLocalIsoDate, endOfDayTimestampFromIso, countPackageSyncIssues } =
      await loadTsModule("src/utils/package-group.ts");
    assert.equal(countPackageSyncIssues(undefined), 0);
    assert.equal(countPackageSyncIssues([{ syncStatus: "partial" }, { syncStatus: "failed" }, { syncStatus: "synced" }]), 2);
    assert.equal(packageAssignmentExpiry(null, true), null);
    assert.equal(packageAssignmentExpiry(null, false), 0);
    assert.equal(packageAssignmentExpiry("2031-02-03", false), endOfDayTimestampFromIso("2031-02-03"));
    const expired = { expTime: new Date(2030, 0, 1, 10, 30).getTime(), status: 0 };
    assert.deepEqual(packageBindingTermPatch(expired, formatLocalIsoDate(expired.expTime), 0), {});
    assert.deepEqual(packageBindingTermPatch(expired, "2031-02-03", 0), { expTime: endOfDayTimestampFromIso("2031-02-03") });
    assert.deepEqual(packageBindingTermPatch(expired, null, 1), { expTime: 0, status: 1 });
  });

  it("套餐表单与协议模式 items payload 构建、去重与校验符合前后端契约", async () => {
    const pkgUtils = await loadTsModule("src/utils/package-group.ts");

    assert.equal(pkgUtils.packageLineKey(10, null), "10|0");
    assert.equal(pkgUtils.packageLineKey(10, 0), "10|0");
    assert.equal(pkgUtils.packageLineKey(10, 5), "10|5");

    const createPayload = pkgUtils.buildPackageGroupFormPayload(
      {
        name: "  基础日常组  ",
        description: "  适合日常使用  ",
        defaultSpeedId: 3,
        defaultLineFlow: 200,
        defaultDurationDays: 30,
        sortOrder: 10,
        status: 1,
        syncMembers: true,
      },
      false,
    );
    assert.deepEqual(createPayload, {
      name: "基础日常组",
      description: "适合日常使用",
      defaultSpeedId: 3,
      defaultLineFlow: 200,
      defaultDurationDays: 30,
      sortOrder: 10,
      status: 1,
    });
    assert.equal("syncMembers" in createPayload, false);

    const updatePayload = pkgUtils.buildPackageGroupFormPayload(
      {
        id: 8,
        name: "全节点高配组",
        description: "   ",
        defaultSpeedId: null,
        defaultLineFlow: -10,
        defaultDurationDays: 0,
        sortOrder: 2,
        status: 0,
        syncMembers: false,
      },
      true,
    );
    assert.deepEqual(updatePayload, {
      id: 8,
      name: "全节点高配组",
      description: null,
      defaultSpeedId: null,
      defaultLineFlow: 0,
      defaultDurationDays: 0,
      sortOrder: 2,
      status: 0,
      syncMembers: false,
    });

    const availableLines = [
      {
        nodeId: 1,
        nodeName: "东京",
        nodeStatus: 1,
        landingId: 0,
        landingName: null,
        lineType: "direct",
        lineLabel: "东京 · 直连",
        protocols: ["vless", "hysteria2", "socks"],
        inboundCount: 3,
        usedPortCount: 10,
        availablePortCount: 90,
      },
      {
        nodeId: 2,
        nodeName: "上海前置",
        nodeStatus: 1,
        landingId: 9,
        landingName: "日本落地",
        lineType: "relay",
        lineLabel: "上海前置 → 日本落地",
        protocols: ["vless", "trojan"],
        inboundCount: 2,
        usedPortCount: 5,
        availablePortCount: 95,
      },
      {
        nodeId: 3,
        nodeName: "新加坡",
        nodeStatus: 0,
        landingId: 0,
        landingName: null,
        lineType: "direct",
        lineLabel: "新加坡 · 直连",
        protocols: ["vmess"],
        inboundCount: 1,
        usedPortCount: 0,
        availablePortCount: 100,
      },
    ];

    const built = pkgUtils.buildPackageGroupItemsPayload(
      ["1|0", "2|9", "1|0", "3|0"],
      {
        "1|0": { protocolMode: "selected", protocols: ["vless", "hysteria2", "nonexistent"] },
        "2|9": { protocolMode: "all", protocols: ["vless"] },
        "3|0": { protocolMode: "selected", protocols: [] },
      },
      availableLines,
    );

    assert.equal(built.items.length, 3);
    assert.deepEqual(built.items[0], {
      itemType: "line",
      nodeId: 1,
      landingId: 0,
      protocolMode: "selected",
      protocols: ["vless", "hysteria2"],
    });
    assert.deepEqual(built.items[1], {
      itemType: "line",
      nodeId: 2,
      landingId: 9,
      protocolMode: "all",
    });
    assert.deepEqual(built.invalidLabels, ["新加坡 · 直连"]);

    assert.equal(
      pkgUtils.countRemovedPackageItems(
        [
          { nodeId: 1, landingId: 0 },
          { nodeId: 2, landingId: 9 },
        ],
        ["1|0", "3|0"],
      ),
      1,
    );
  });

  it("默认到期时间计算遵循本地当日 23:59:59，且同步状态与到期状态映射准确", async () => {
    const pkgUtils = await loadTsModule("src/utils/package-group.ts");

    const base = new Date(2026, 5, 10, 10, 15, 0); // 2026-06-10 10:15:00 local
    assert.equal(pkgUtils.computeDefaultExpIsoDate(0, base), null);
    assert.equal(pkgUtils.computeDefaultExpTime(0, base), 0);
    assert.equal(pkgUtils.computeDefaultExpIsoDate(30, base), "2026-07-10");

    const ts = pkgUtils.computeDefaultExpTime(30, base);
    const parsed = new Date(ts);
    assert.equal(parsed.getFullYear(), 2026);
    assert.equal(parsed.getMonth(), 6);
    assert.equal(parsed.getDate(), 10);
    assert.equal(parsed.getHours(), 23);
    assert.equal(parsed.getMinutes(), 59);
    assert.equal(parsed.getSeconds(), 59);

    assert.equal(pkgUtils.formatPackageExpTime(0), "永久");
    assert.equal(pkgUtils.formatPackageExpTime(null), "永久");
    assert.equal(pkgUtils.formatPackageExpTime(ts), "2026-07-10");

    assert.deepEqual(pkgUtils.getSyncStatusMeta("synced"), {
      status: "synced",
      label: "已同步",
      color: "success",
      needsAttention: false,
    });
    assert.deepEqual(pkgUtils.getSyncStatusMeta("pending"), {
      status: "pending",
      label: "待同步",
      color: "default",
      needsAttention: false,
    });
    assert.deepEqual(pkgUtils.getSyncStatusMeta("syncing"), {
      status: "syncing",
      label: "同步中",
      color: "primary",
      needsAttention: false,
    });
    assert.deepEqual(pkgUtils.getSyncStatusMeta("partial"), {
      status: "partial",
      label: "部分异常",
      color: "warning",
      needsAttention: true,
    });
    assert.deepEqual(pkgUtils.getSyncStatusMeta("failed"), {
      status: "failed",
      label: "同步失败",
      color: "danger",
      needsAttention: true,
    });

    const now = new Date(2026, 5, 10, 12, 0, 0).getTime();
    assert.equal(pkgUtils.getPackageExpiryMeta(now - 1000, 1, now).isExpired, true);
    assert.equal(pkgUtils.getPackageExpiryMeta(now + 3 * 86400000, 1, now).isExpiringSoon, true);
    assert.equal(pkgUtils.getPackageExpiryMeta(0, 0, now).label, "已停用");
    assert.equal(pkgUtils.getPackageExpiryMeta(0, 1, now, 0).label, "套餐已停用");

    assert.equal(pkgUtils.getLinePackageGrantWarning([], "删除"), "");
    assert.match(
      pkgUtils.getLinePackageGrantWarning(["基础日常组", "日本专线"], "删除"),
      /「基础日常组」、「日本专线」/,
    );
  });

  it("subscription-line-diagnostics 兼容 packageBlockedReason、grantedByPackages 与 hasManualGrant", async () => {
    const diagMod = await loadTsModule("src/utils/subscription-line-diagnostics.ts");

    assert.equal(
      diagMod.getSubscriptionDiagnosticReasonLabel("line_stopped", "package_expired"),
      "所属套餐已到期，线路已自动暂停。",
    );
    assert.equal(
      diagMod.getSubscriptionDiagnosticReasonLabel("line_stopped", "package_disabled"),
      "所属套餐已停用，线路已自动暂停。",
    );
    assert.equal(
      diagMod.getSubscriptionDiagnosticReasonLabel("line_expired", null),
      "线路已到期。",
    );
    assert.equal(
      diagMod.getSubscriptionDiagnosticReasonLabel("account_quota"),
      "账号总流量已用完。",
    );

    const activeLines = [
      {
        nodeId: 10,
        landingId: null,
        grantedByPackages: ["基础日常组"],
        hasManualGrant: true,
      },
    ];
    const diagnostics = [
      {
        nodeId: 10,
        landingId: 0,
        includedByAggregate: true,
        excludeReason: null,
      },
      {
        nodeId: 12,
        landingId: 5,
        includedByAggregate: false,
        excludeReason: "line_stopped",
        packageBlockedReason: "package_expired",
        grantedByPackages: ["VIP高配组"],
      },
    ];

    const merged = diagMod.mergeSubscriptionLineDiagnostics(activeLines, diagnostics);
    assert.equal(merged.length, 2);
    assert.deepEqual(merged[0].grantedByPackages, ["基础日常组"]);
    assert.equal(merged[0].hasManualGrant, true);
    assert.equal(merged[1].packageBlockedReason, "package_expired");
    assert.deepEqual(merged[1].grantedByPackages, ["VIP高配组"]);
  });

  it("api/index.ts 完整封装 13 个 /package-group/* 接口且严格区分只读 retryable 与写操作", async () => {
    const calls = [];
    globalThis.__pkgApiTestCalls = calls;
    const api = await loadTsModule("src/api/index.ts", {
      "./network": `
        export default {
          post(url, data, opts) {
            globalThis.__pkgApiTestCalls.push({ url, data, opts });
            return Promise.resolve({ code: 0, msg: "ok", data: null });
          }
        };
      `,
    });

    await api.getPackageGroupList({ keyword: "VIP", status: 1 });
    await api.getPackageGroupDetail(7);
    await api.createPackageGroup({ name: "套餐A", defaultLineFlow: 0, defaultDurationDays: 30 });
    await api.updatePackageGroup({ id: 7, name: "套餐A+", syncMembers: true });
    await api.deletePackageGroup(7, "pause");
    await api.getAvailablePackageLines();
    await api.savePackageGroupItems({
      groupId: 7,
      items: [{ itemType: "line", nodeId: 1, landingId: 0, protocolMode: "all" }],
      syncMembers: true,
      releaseMode: "delete",
    });
    await api.assignUsersToPackageGroup({ groupId: 7, userIds: [11, 12], expTime: 0, speedId: null, lineFlow: null });
    await api.unassignUserFromPackageGroup({ groupId: 7, userId: 11, releaseMode: "pause" });
    await api.updateUserPackageBinding({ id: 99, groupId: 7, userId: 11, status: 1, expTime: 0 });
    await api.getUserPackageGroups(11);
    await api.getUserPackageBadges([11, 12]);
    await api.syncPackageGroup({ groupId: 7, onlyFailed: true });

    assert.equal(calls.length, 13);

    const byUrl = new Map(calls.map((c) => [c.url, c]));
    assert.deepEqual(byUrl.get("/package-group/list"), {
      url: "/package-group/list",
      data: { keyword: "VIP", status: 1 },
      opts: { retryable: true },
    });
    assert.deepEqual(byUrl.get("/package-group/detail"), {
      url: "/package-group/detail",
      data: { id: 7 },
      opts: { retryable: true },
    });
    assert.deepEqual(byUrl.get("/package-group/available-lines"), {
      url: "/package-group/available-lines",
      data: {},
      opts: { retryable: true },
    });
    assert.deepEqual(byUrl.get("/package-group/user-groups"), {
      url: "/package-group/user-groups",
      data: { userId: 11 },
      opts: { retryable: true },
    });
    assert.deepEqual(byUrl.get("/package-group/user-badges"), {
      url: "/package-group/user-badges",
      data: { userIds: [11, 12] },
      opts: { retryable: true },
    });

    // 写接口不得启用 retryable
    for (const writeUrl of [
      "/package-group/create",
      "/package-group/update",
      "/package-group/delete",
      "/package-group/items/save",
      "/package-group/assign-users",
      "/package-group/unassign-user",
      "/package-group/user-binding/update",
      "/package-group/sync",
    ]) {
      const call = byUrl.get(writeUrl);
      assert.ok(call, `应封装写接口 ${writeUrl}`);
      assert.equal(call.opts, undefined, `写接口 ${writeUrl} 严禁开启 retryable`);
    }

    assert.deepEqual(byUrl.get("/package-group/delete").data, { id: 7, releaseMode: "pause" });
    assert.deepEqual(byUrl.get("/package-group/unassign-user").data, {
      groupId: 7,
      userId: 11,
      releaseMode: "pause",
    });
  });

  it("路由、侧栏菜单与核心联动页面静态防回归检查", () => {
    const readSrc = (rel) => fs.readFileSync(path.resolve(FRONTEND_ROOT, rel), "utf8");

    const appTsx = readSrc("src/App.tsx");
    assert.match(appTsx, /path="\/package-group"[\s\S]*?isAdmin\(\)\s*\?\s*<PackageGroupPage\s*\/>/);

    const adminTsx = readSrc("src/layouts/admin.tsx");
    assert.match(adminTsx, /path:\s*'\/package-group'[\s\S]*?label:\s*'套餐小组'[\s\S]*?adminOnly:\s*true/);
    assert.ok(
      adminTsx.indexOf("'/user'") < adminTsx.indexOf("'/package-group'"),
      "套餐小组菜单应位于用户管理相邻位置",
    );

    const mySubTsx = readSrc("src/pages/my-sub.tsx");
    assert.match(mySubTsx, /已开通套餐/);
    assert.match(mySubTsx, /grantedByPackages/);
    assert.match(mySubTsx, /getSubscriptionDiagnosticReasonLabel/);

    const userTsx = readSrc("src/pages/user.tsx");
    assert.match(userTsx, /getUserPackageBadges/);
    assert.match(userTsx, /UserPackageGroupsModal/);
    assert.match(userTsx, /grantedByPackages/);

    const nodeModalTsx = readSrc("src/components/node-assigned-users-modal.tsx");
    assert.match(nodeModalTsx, /grantedByPackages/);
    assert.match(nodeModalTsx, /getLinePackageGrantWarning/);
  });
});
