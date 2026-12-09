const PRESERVED_PREFERENCE_KEYS = [
  "heroui-theme",
  "theme",
  "skin",
  "skinDefaultV3",
  "pixel_mode",
  "forward-view-mode",
] as const;

/**
 * 安全退出登录函数
 * 清除登录态与账号缓存数据，同时保留用户界面偏好设置（皮肤、明暗模式、视图模式）
 */
export const safeLogout = () => {
  const savedPrefs: Array<[string, string]> = [];

  try {
    for (const key of PRESERVED_PREFERENCE_KEYS) {
      const val = localStorage.getItem(key);

      if (val !== null) {
        savedPrefs.push([key, val]);
      }
    }
    localStorage.clear();
    for (const [key, val] of savedPrefs) {
      localStorage.setItem(key, val);
    }
  } catch {
    // 极端隐私模式下兜底逐项移除认证凭据
    try {
      localStorage.removeItem("token");
      localStorage.removeItem("role_id");
      localStorage.removeItem("name");
      localStorage.removeItem("admin");
    } catch {
      // ignore storage errors
    }
  }
};
