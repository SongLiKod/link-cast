import { useSyncExternalStore } from "react";

export interface ConfirmRequest {
  title: string;
  message?: string;
  okText?: string;
  cancelText?: string;
  danger?: boolean;
}

interface Pending {
  req: ConfirmRequest;
  resolve: (ok: boolean) => void;
}

let pending: Pending | null = null;
const listeners = new Set<() => void>();

function emit(): void {
  for (const l of [...listeners]) l();
}

/** 应用内确认弹窗（替代 window.confirm，样式统一、可键盘操作） */
export function confirmDialog(req: ConfirmRequest): Promise<boolean> {
  if (pending) pending.resolve(false);
  return new Promise((resolve) => {
    pending = { req, resolve };
    emit();
  });
}

export function answerConfirm(ok: boolean): void {
  const p = pending;
  pending = null;
  emit();
  p?.resolve(ok);
}

function getConfirm(): Pending | null {
  return pending;
}

function subscribeConfirm(cb: () => void): () => void {
  listeners.add(cb);
  return () => listeners.delete(cb);
}

export function useConfirmState(): Pending | null {
  return useSyncExternalStore(subscribeConfirm, getConfirm, getConfirm);
}
