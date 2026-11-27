/**
 * 滑动窗口限流（§6.8：房间码 1 分钟 10 次尝试；连接级消息速率保护）
 */
export class SlidingWindowLimiter {
  private readonly hits = new Map<string, number[]>();
  private lastSweep = Date.now();

  constructor(
    private readonly limit: number,
    private readonly windowMs: number,
  ) {}

  /** 返回 true = 允许；false = 超限 */
  try(key: string, now = Date.now()): boolean {
    this.maybeSweep(now);
    const arr = (this.hits.get(key) ?? []).filter((t) => now - t < this.windowMs);
    if (arr.length >= this.limit) {
      this.hits.set(key, arr);
      return false;
    }
    arr.push(now);
    this.hits.set(key, arr);
    return true;
  }

  private maybeSweep(now: number): void {
    if (now - this.lastSweep < this.windowMs) return;
    this.lastSweep = now;
    for (const [key, arr] of this.hits) {
      const alive = arr.filter((t) => now - t < this.windowMs);
      if (alive.length === 0) this.hits.delete(key);
      else this.hits.set(key, alive);
    }
  }

  reset(): void {
    this.hits.clear();
  }
}
