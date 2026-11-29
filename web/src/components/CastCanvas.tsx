import { forwardRef } from "react";

export type CastFit = "fit" | "fill" | "raw";

interface Props {
  fit: CastFit;
  hasVideo: boolean;
  overlay?: React.ReactNode;
  placeholder?: string;
  capture?: boolean;
  onCaptureRef?: (el: HTMLDivElement | null) => void;
}

/**
 * 投屏画布：固定纯黑背景，不叠加装饰（§13.2）
 * overlay 仅用于状态信息（延迟/码率等），半透明黑底。
 */
export const CastCanvas = forwardRef<HTMLVideoElement, Props>(function CastCanvas(
  { fit, hasVideo, overlay, placeholder = "等待画面…", capture, onCaptureRef },
  videoRef,
) {
  return (
    <div
      className={`cast-canvas ${fit}`}
      ref={(el) => {
        if (capture) onCaptureRef?.(el);
      }}
      style={capture ? { outline: "2px dashed var(--color-primary)", outlineOffset: -2 } : undefined}
      data-capture={capture ? "on" : "off"}
      data-empty={hasVideo ? "off" : "on"}
      tabIndex={capture ? 0 : undefined}
    >
      <video ref={videoRef} autoPlay playsInline />
      {!hasVideo && (
        <div className="cast-empty">
          <span className="spinner" />
          <span>{placeholder}</span>
        </div>
      )}
      {hasVideo && overlay ? <div className="cast-overlay">{overlay}</div> : null}
    </div>
  );
});
