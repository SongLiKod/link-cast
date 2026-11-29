/**
 * 当前正在投屏的房间（跨页面保持）。
 * 发送页挂载时写入，结束投屏时清空；首页据此显示「正在投屏，点击返回」。
 */
import { useSyncExternalStore } from "react";

export interface ActiveRoomInfo {
  roomCode: string;
  /** 接收页地址（可分享给观看端） */
  link: string;
  viewers: number;
}

let current: ActiveRoomInfo | null = null;
const listeners = new Set<() => void>();

function emit(): void {
  for (const l of [...listeners]) l();
}

export function setActiveRoom(info: ActiveRoomInfo | null): void {
  const same =
    (current === null && info === null) ||
    (current !== null &&
      info !== null &&
      current.roomCode === info.roomCode &&
      current.link === info.link &&
      current.viewers === info.viewers);
  if (same) return;
  current = info;
  emit();
}

export function getActiveRoom(): ActiveRoomInfo | null {
  return current;
}

export function subscribeActiveRoom(cb: () => void): () => void {
  listeners.add(cb);
  return () => listeners.delete(cb);
}

export function useActiveRoom(): ActiveRoomInfo | null {
  return useSyncExternalStore(subscribeActiveRoom, getActiveRoom, getActiveRoom);
}
