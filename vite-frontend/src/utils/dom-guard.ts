/**
 * 浏览器自动翻译与外部扩展 DOM 篡改容错守卫。
 *
 * 背景：
 * Chrome / Edge 自动翻译、沉浸式翻译等外部工具会直接改写页面真实 DOM（典型行为是将裸 Text 节点抽离并
 * 包裹进 `<font>` 标签，或替换/移动宿主容器内的节点）。当 React 在 commit 阶段调用
 * `Node.prototype.insertBefore` 或 `Node.prototype.removeChild` 时，若参考节点或目标子节点已不再是
 * 当前父节点的直接子节点，原生方法会抛出 `NotFoundError`，触发全局 ErrorBoundary 中断页面交互。
 *
 * 设计约束：
 * 1. 对所有合法 DOM 操作（`child.parentNode === this` 或 `referenceNode === null`）100% 透传原生实现，零副作用。
 * 2. 仅在原生调用必抛 `NotFoundError` 时介入容错：
 *    - `insertBefore`：若参考节点被包裹在当前父节点子树内（如 `<font>`），定位到该直接子级包裹层正前方插入，
 *      保持渲染顺序一致；若已脱离当前父节点子树，安全降级追加到末尾。
 *    - `removeChild`：若目标子节点仍在当前父节点子树内但被外部标签包裹，从其实际父节点安全移除，
 *      并自动清理因此变空的 `<font>` 包裹壳；若已不在子树中，安全返回目标节点。
 * 3. 幂等安装：防止 HMR 或测试重复挂载原型补丁。
 */

const GUARD_INSTALLED_FLAG = "__tmsDomMutationGuardInstalled__";
const WARN_WINDOW_MS = 5000;
const MAX_WARNS_PER_WINDOW = 5;
const MAX_ANCESTOR_DEPTH = 1024;

interface GuardedNodePrototype extends Node {
  [GUARD_INSTALLED_FLAG]?: boolean;
}

export interface DomMutationGuardOptions {
  targetPrototype?: Node;
  onWarn?: (message: string, detail?: Record<string, unknown>) => void;
}

function isNodeLike(value: unknown): value is Node {
  return (
    typeof value === "object" &&
    value !== null &&
    typeof (value as { nodeType?: unknown }).nodeType === "number"
  );
}

/**
 * 若 `target` 位于 `container` 子树内部但并非其直接子节点，
 * 向上回溯并返回作为 `container` 直接子节点的包裹祖先；若不在 `container` 内则返回 null。
 */
function findDirectChildAncestor(container: Node, target: Node): Node | null {
  let cursor: Node | null = target.parentNode;
  let depth = 0;

  while (cursor && cursor !== container && depth < MAX_ANCESTOR_DEPTH) {
    if (cursor.parentNode === container) {
      return cursor;
    }
    cursor = cursor.parentNode;
    depth += 1;
  }

  return null;
}

/**
 * 仅清理子节点被移出后完全变空的 `<font>` 翻译包裹壳，不触碰仍含其他内容的外部节点。
 */
function cleanupEmptyFontAncestors(
  stopAt: Node,
  startParent: Node | null,
  originalRemoveChild: Node["removeChild"],
): void {
  let wrapper: Node | null = startParent;
  let depth = 0;

  while (
    wrapper &&
    wrapper !== stopAt &&
    depth < MAX_ANCESTOR_DEPTH &&
    wrapper.nodeName.toUpperCase() === "FONT" &&
    wrapper.childNodes.length === 0 &&
    wrapper.parentNode
  ) {
    const parentOfWrapper: Node | null = wrapper.parentNode;

    originalRemoveChild.call(parentOfWrapper, wrapper);
    wrapper = parentOfWrapper;
    depth += 1;
  }
}

function createThrottledConsoleWarn() {
  let windowStart = 0;
  let countInWindow = 0;

  return (message: string, detail?: Record<string, unknown>) => {
    // eslint-disable-next-line no-console
    if (typeof console === "undefined" || typeof console.warn !== "function") {
      return;
    }

    const now = Date.now();

    if (now - windowStart > WARN_WINDOW_MS) {
      windowStart = now;
      countInWindow = 0;
    }

    countInWindow += 1;
    if (countInWindow <= MAX_WARNS_PER_WINDOW) {
      // eslint-disable-next-line no-console
      console.warn(message, detail ?? "");
    }
  };
}

export function installDomMutationGuard(
  options?: DomMutationGuardOptions,
): void {
  const proto = (options?.targetPrototype ??
    (typeof Node !== "undefined" ? Node.prototype : undefined)) as
    | GuardedNodePrototype
    | undefined;

  if (!proto || proto[GUARD_INSTALLED_FLAG]) {
    return;
  }

  const warn = options?.onWarn ?? createThrottledConsoleWarn();
  const originalRemoveChild = proto.removeChild;
  const originalInsertBefore = proto.insertBefore;

  proto.removeChild = function patchedRemoveChild<T extends Node>(
    this: Node,
    child: T,
  ): T {
    if (!isNodeLike(child) || child.parentNode === this) {
      return originalRemoveChild.call(this, child) as T;
    }

    const directAncestor = findDirectChildAncestor(this, child);

    if (directAncestor && child.parentNode) {
      const wrapper: Node = child.parentNode;

      originalRemoveChild.call(wrapper, child);
      cleanupEmptyFontAncestors(this, wrapper, originalRemoveChild);

      warn(
        "[DOMGuard] removeChild 检测到外部包裹节点，已安全移除目标子节点。",
        {
          parentNode: this.nodeName,
          childNode: child.nodeName,
        },
      );

      return child;
    }

    warn(
      "[DOMGuard] removeChild 目标节点不是当前父节点的子节点，已安全忽略。",
      {
        parentNode: this.nodeName,
        childNode: child.nodeName,
      },
    );

    return child;
  };

  proto.insertBefore = function patchedInsertBefore<T extends Node>(
    this: Node,
    newNode: T,
    referenceNode: Node | null,
  ): T {
    if (
      !isNodeLike(newNode) ||
      (referenceNode !== null &&
        referenceNode !== undefined &&
        !isNodeLike(referenceNode))
    ) {
      return originalInsertBefore.call(this, newNode, referenceNode) as T;
    }

    const oldParentOfNewNode: Node | null =
      newNode.parentNode &&
      newNode.parentNode !== this &&
      findDirectChildAncestor(this, newNode)
        ? newNode.parentNode
        : null;

    if (!referenceNode || referenceNode.parentNode === this) {
      const inserted = originalInsertBefore.call(
        this,
        newNode,
        referenceNode ?? null,
      ) as T;

      if (oldParentOfNewNode) {
        cleanupEmptyFontAncestors(
          this,
          oldParentOfNewNode,
          originalRemoveChild,
        );
      }

      return inserted;
    }

    const directAncestor = findDirectChildAncestor(this, referenceNode);

    if (directAncestor) {
      if (directAncestor === newNode) {
        return newNode;
      }

      warn(
        "[DOMGuard] insertBefore 参考节点被外部包裹，已定位至包裹节点前安全插入。",
        {
          parentNode: this.nodeName,
          newNode: newNode.nodeName,
          referenceNode: referenceNode.nodeName,
          wrapperNode: directAncestor.nodeName,
        },
      );

      const inserted = originalInsertBefore.call(
        this,
        newNode,
        directAncestor,
      ) as T;

      if (oldParentOfNewNode) {
        cleanupEmptyFontAncestors(
          this,
          oldParentOfNewNode,
          originalRemoveChild,
        );
      }

      return inserted;
    }

    warn(
      "[DOMGuard] insertBefore 参考节点不是当前父节点的子节点，已安全降级追加至末尾。",
      {
        parentNode: this.nodeName,
        newNode: newNode.nodeName,
        referenceNode: referenceNode.nodeName,
      },
    );

    const inserted = originalInsertBefore.call(this, newNode, null) as T;

    if (oldParentOfNewNode) {
      cleanupEmptyFontAncestors(this, oldParentOfNewNode, originalRemoveChild);
    }

    return inserted;
  };

  Object.defineProperty(proto, GUARD_INSTALLED_FLAG, {
    value: true,
    configurable: true,
    enumerable: false,
    writable: false,
  });
}
