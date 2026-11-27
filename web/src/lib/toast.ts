import { useSyncExternalStore } from "react";

export type ToastKind = "info" | "success" | "warning" | "danger";
export interface ToastItem {
  id: number;
  text: string;
  kind: ToastKind;
}

let items: ToastItem[] = [];
let seq = 0;
const listeners = new Set<() => void>();

function emit(): void {
  for (const l of listeners) l();
}

export function toast(text: string, kind: ToastKind = "info", durationMs = 4000): void {
  const item: ToastItem = { id: ++seq, text, kind };
  items = [...items, item];
  emit();
  setTimeout(() => {
    items = items.filter((i) => i.id !== item.id);
    emit();
  }, durationMs);
}

function subscribe(cb: () => void): () => void {
  listeners.add(cb);
  return () => listeners.delete(cb);
}

export function useToasts(): ToastItem[] {
  return useSyncExternalStore(
    subscribe,
    () => items,
    () => items,
  );
}
