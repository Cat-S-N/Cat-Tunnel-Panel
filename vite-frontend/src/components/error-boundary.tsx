import React from "react";
import { Button } from "@heroui/button";

export type BoundaryErrorKind = "chunk" | "dom_mutation" | "runtime";

export interface ClassifiedBoundaryError {
  kind: BoundaryErrorKind;
  title: string;
  hint: string;
  detail: string;
}

export interface ErrorBoundaryProps {
  children: React.ReactNode;
  /** 当路由地址等标识变化时自动重置错误边界，使浏览器后退或路由跳转能够恢复渲染 */
  resetKey?: string;
}

interface State {
  hasError: boolean;
  error: Error | null;
}

const CHUNK_RELOAD_KEY = "tms_chunk_reload_at";

export function isChunkLoadError(err: unknown): boolean {
  const name = String((err as { name?: unknown })?.name || "");

  if (name === "ChunkLoadError") {
    return true;
  }

  const msg = String((err as { message?: unknown })?.message || err || "");

  return /Loading chunk|Failed to fetch dynamically imported module|Importing a module script failed|error loading dynamically imported module|Unable to preload CSS|ChunkLoadError/i.test(
    msg,
  );
}

export function isDomMutationError(err: unknown): boolean {
  const name = String((err as { name?: unknown })?.name || "");
  const msg = String((err as { message?: unknown })?.message || err || "");

  if (name === "NotFoundError" && /insertBefore|removeChild|Node/i.test(msg)) {
    return true;
  }

  return /Failed to execute '(insertBefore|removeChild)' on 'Node'|not a child of this node|不是此节点的子节点/i.test(
    msg,
  );
}

export function classifyBoundaryError(err: unknown): ClassifiedBoundaryError {
  const detail = String(
    (err as { message?: unknown })?.message || err || "未知异常",
  );

  if (isChunkLoadError(err)) {
    return {
      kind: "chunk",
      title: "页面资源已更新或加载异常",
      hint: "检测到面板前端版本已更新或分包资源加载失败，请刷新页面获取最新资源。",
      detail,
    };
  }

  if (isDomMutationError(err)) {
    return {
      kind: "dom_mutation",
      title: "页面渲染受到外部扩展干扰",
      hint: "检测到页面节点被浏览器自动翻译或扩展脚本修改，建议关闭当前站点的自动翻译后点击重试。",
      detail,
    };
  }

  return {
    kind: "runtime",
    title: "页面运行出现异常",
    hint: "当前页面在渲染过程中遇到意外错误，可尝试重新渲染、返回上一页或刷新页面。",
    detail,
  };
}

/**
 * 全局错误边界：区分懒加载分包失效、外部 DOM 篡改异常与普通运行时错误，并提供可靠的自愈恢复路径。
 */
export class ErrorBoundary extends React.Component<ErrorBoundaryProps, State> {
  private reloadTimerId: number | null = null;

  constructor(props: ErrorBoundaryProps) {
    super(props);
    this.state = { hasError: false, error: null };
  }

  static getDerivedStateFromError(error: Error): State {
    return { hasError: true, error };
  }

  componentDidMount() {
    if (typeof window !== "undefined") {
      window.addEventListener("popstate", this.handlePopState);
    }
  }

  componentDidUpdate(prevProps: ErrorBoundaryProps) {
    if (this.state.hasError && prevProps.resetKey !== this.props.resetKey) {
      this.resetErrorBoundary();
    }
  }

  componentWillUnmount() {
    if (typeof window !== "undefined") {
      window.removeEventListener("popstate", this.handlePopState);
      if (this.reloadTimerId !== null) {
        window.clearTimeout(this.reloadTimerId);
        this.reloadTimerId = null;
      }
    }
  }

  componentDidCatch(error: Error) {
    if (isChunkLoadError(error)) {
      try {
        const rawLast = Number(sessionStorage.getItem(CHUNK_RELOAD_KEY) || "0");
        const last = Number.isFinite(rawLast) && rawLast > 0 ? rawLast : 0;

        if (Date.now() - last > 10000) {
          sessionStorage.setItem(CHUNK_RELOAD_KEY, String(Date.now()));
          window.location.reload();
        }
      } catch {
        // ignore storage errors
      }
    }
  }

  handlePopState = () => {
    if (this.state.hasError && !isChunkLoadError(this.state.error)) {
      this.resetErrorBoundary();
    }
  };

  resetErrorBoundary = () => {
    this.setState({ hasError: false, error: null });
  };

  handleGoBack = () => {
    const chunkError = isChunkLoadError(this.state.error);

    if (!chunkError) {
      this.resetErrorBoundary();
    }

    if (window.history.length > 1) {
      window.history.back();
      if (chunkError) {
        if (this.reloadTimerId !== null) {
          window.clearTimeout(this.reloadTimerId);
        }
        this.reloadTimerId = window.setTimeout(() => {
          this.reloadTimerId = null;
          window.location.reload();
        }, 80);
      }
    } else {
      window.location.href = "/";
    }
  };

  render() {
    if (this.state.hasError) {
      const info = classifyBoundaryError(this.state.error);

      return (
        <div
          className="notranslate min-h-screen flex items-center justify-center p-6"
          translate="no"
        >
          <div className="max-w-md w-full rounded-xl border border-default-200 bg-content1 p-6 text-center space-y-4 shadow-lg">
            <div className="text-lg font-semibold">{info.title}</div>
            <p className="text-sm text-default-600 leading-relaxed">
              {info.hint}
            </p>
            <div className="text-xs text-default-400 break-all bg-default-100/70 rounded-lg px-3 py-2">
              {info.detail}
            </div>
            <div className="flex flex-wrap items-center justify-center gap-2 pt-1">
              <Button variant="flat" onPress={this.handleGoBack}>
                <span>返回上一页</span>
              </Button>
              <Button
                variant="flat"
                onPress={() => {
                  window.location.href = "/";
                }}
              >
                <span>返回首页</span>
              </Button>
              {info.kind !== "chunk" && (
                <Button
                  color="secondary"
                  variant="flat"
                  onPress={this.resetErrorBoundary}
                >
                  <span>重试渲染</span>
                </Button>
              )}
              <Button color="primary" onPress={() => window.location.reload()}>
                <span>刷新重试</span>
              </Button>
            </div>
          </div>
        </div>
      );
    }

    return this.props.children;
  }
}
