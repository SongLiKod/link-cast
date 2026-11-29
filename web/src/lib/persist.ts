import { useState } from "react";

/**
 * 带 localStorage 记忆的字符串状态：
 * 刷新页面后仍保留上次选择的画质/帧率/编码等参数。
 */
export function usePersistedState(key: string, initial: string): [string, (next: string) => void] {
  const [value, setValue] = useState<string>(() => {
    try {
      return localStorage.getItem(key) ?? initial;
    } catch {
      return initial;
    }
  });
  const set = (next: string) => {
    try {
      localStorage.setItem(key, next);
    } catch {
      /* 隐私模式下忽略 */
    }
    setValue(next);
  };
  return [value, set];
}
