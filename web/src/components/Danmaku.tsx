import type { DanmakuNewMsg } from "@linkcast/protocol";

export type DanmakuItem = DanmakuNewMsg;

export type DanmakuSpeed = "slow" | "normal" | "fast";

/** 可选颜色（发送端选择，观看端按发送者选的颜色显示） */
export const DANMAKU_COLORS = [
  { value: "#FFFFFF", label: "白" },
  { value: "#FFE14D", label: "黄" },
  { value: "#6FD3FF", label: "蓝" },
  { value: "#7BF29B", label: "绿" },
  { value: "#FF8FA3", label: "粉" },
  { value: "#C9A7FF", label: "紫" },
] as const;

function laneOf(id: string): number {
  let h = 0;
  for (let i = 0; i < id.length; i++) h = (h * 31 + id.charCodeAt(i)) | 0;
  return Math.abs(h);
}

/** 发送端/房间内使用的弹幕列表（带发送者名称与颜色） */
export function DanmakuFeed({ items }: { items: DanmakuItem[] }) {
  const recent = items.slice(-20);
  return (
    <div className="danmaku-feed" aria-live="polite">
      {recent.length === 0 ? (
        <span className="caption">还没有弹幕，来发第一条吧</span>
      ) : (
        recent.map((item) => (
          <div className="danmaku-feed-item" key={item.id}>
            <span className="danmaku-name">{item.deviceName}</span>
            <span style={item.color ? { color: item.color } : undefined}>{item.text}</span>
          </div>
        ))
      )}
    </div>
  );
}

/**
 * 观看端画布上的滚动弹幕层。
 * - fontSize：字号（px）
 * - speed：滚动速度（慢/正常/快）
 * - 每条弹幕用发送者选的颜色（缺省白色）
 */
export function DanmakuLayer({
  items,
  visible,
  fontSize = 14,
  speed = "normal",
}: {
  items: DanmakuItem[];
  visible: boolean;
  fontSize?: number;
  speed?: DanmakuSpeed;
}) {
  if (!visible) return null;
  const factor = speed === "slow" ? 1.55 : speed === "fast" ? 0.62 : 1;
  const lanes = fontSize >= 26 ? 3 : fontSize >= 20 ? 4 : fontSize >= 16 ? 5 : 6;
  const lineHeight = Math.round(fontSize * 1.5);
  return (
    <div className="danmaku-layer" aria-hidden="true">
      {items.slice(-24).map((item) => {
        const lane = laneOf(item.id) % lanes;
        const duration = (8 + (laneOf(item.id) % 4)) * factor;
        return (
          <span
            className="danmaku-item"
            key={item.id}
            style={{
              top: `${8 + lane * lineHeight}px`,
              animationDuration: `${duration}s`,
              fontSize: `${fontSize}px`,
              color: item.color ?? "#FFFFFF",
            }}
          >
            <span className="danmaku-name">{item.deviceName}</span>
            {item.text}
          </span>
        );
      })}
    </div>
  );
}
