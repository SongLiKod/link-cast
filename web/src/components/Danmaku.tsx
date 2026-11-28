import type { DanmakuNewMsg } from "@linkcast/protocol";

export type DanmakuItem = DanmakuNewMsg;

function laneOf(id: string): number {
  let h = 0;
  for (let i = 0; i < id.length; i++) h = (h * 31 + id.charCodeAt(i)) | 0;
  return Math.abs(h);
}

/** 发送端/房间内使用的弹幕列表（带发送者名称） */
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
            <span>{item.text}</span>
          </div>
        ))
      )}
    </div>
  );
}

/** 观看端画布上的滚动弹幕层 */
export function DanmakuLayer({ items, visible }: { items: DanmakuItem[]; visible: boolean }) {
  if (!visible) return null;
  return (
    <div className="danmaku-layer" aria-hidden="true">
      {items.slice(-24).map((item) => {
        const lane = laneOf(item.id) % 6;
        const duration = 8 + (laneOf(item.id) % 4);
        return (
          <span
            className="danmaku-item"
            key={item.id}
            style={{ top: `${6 + lane * 13}%`, animationDuration: `${duration}s` }}
          >
            <span className="danmaku-name">{item.deviceName}</span>
            {item.text}
          </span>
        );
      })}
    </div>
  );
}
