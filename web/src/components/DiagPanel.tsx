export interface DiagItem {
  label: string;
  status: "ok" | "warn" | "fail" | "idle";
  detail?: string;
}

/**
 * 一键诊断面板（NFR-USAB-02：网络/权限/编码/防火墙四项）
 * 由页面注入实时检测结果。
 */
export function DiagPanel({ items, onRerun }: { items: DiagItem[]; onRerun?: () => void }) {
  const dotOf = (s: DiagItem["status"]) => (s === "ok" ? "success" : s === "warn" ? "warning" : s === "fail" ? "danger" : "");
  const summary = items.filter((i) => i.status === "fail").length === 0 ? "检查通过" : "存在异常项";
  return (
    <div className="card">
      <div className="card-title">
        一键诊断 <span className={`tag ${items.some((i) => i.status === "fail") ? "danger" : "success"}`}>{summary}</span>
        {onRerun && (
          <button className="btn btn-sm" style={{ marginLeft: "auto" }} onClick={onRerun}>
            重新检测
          </button>
        )}
      </div>
      <table className="kv">
        <tbody>
          {items.map((i) => (
            <tr key={i.label}>
              <th style={{ width: 80 }}>
                <span className={`dot ${dotOf(i.status)}`} /> {i.label}
              </th>
              <td className="v">{i.detail ?? "—"}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}
