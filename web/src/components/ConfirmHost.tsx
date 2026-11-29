import { useEffect } from "react";
import { answerConfirm, useConfirmState } from "../lib/confirm";

/** 全局确认弹窗宿主：挂在 App 根部，任意页面调用 confirmDialog() 即可 */
export function ConfirmHost() {
  const pending = useConfirmState();

  useEffect(() => {
    if (!pending) return;
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") answerConfirm(false);
      if (e.key === "Enter") answerConfirm(true);
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [pending]);

  if (!pending) return null;
  const { title, message, okText, cancelText, danger } = pending.req;

  return (
    <div className="modal-scrim" role="presentation" onClick={() => answerConfirm(false)}>
      <div className="modal" role="dialog" aria-modal="true" aria-label={title} onClick={(e) => e.stopPropagation()}>
        <div className="modal-title">{title}</div>
        {message && <div className="modal-body">{message}</div>}
        <div className="modal-actions">
          <button type="button" className="btn" onClick={() => answerConfirm(false)}>
            {cancelText ?? "取消"}
          </button>
          <button
            type="button"
            className={`btn ${danger ? "btn-danger" : "btn-primary"}`}
            autoFocus
            onClick={() => answerConfirm(true)}
          >
            {okText ?? "确定"}
          </button>
        </div>
      </div>
    </div>
  );
}
