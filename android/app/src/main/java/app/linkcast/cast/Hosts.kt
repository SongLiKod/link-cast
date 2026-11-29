package app.linkcast.cast

/** 主机名/IP 的 URL 处理：IPv6 字面量在 URL 里必须带方括号 */
object Hosts {
    /** 去掉方括号与协议前缀，得到裸地址 */
    fun bare(host: String): String =
        host.trim()
            .removePrefix("http://")
            .removePrefix("https://")
            .trimEnd('/')
            .removePrefix("[")
            .let { if (it.endsWith("]")) it.dropLast(1) else it }

    /** 拼进 URL 用的主机部分：IPv6 自动补方括号 */
    fun forUrl(host: String): String {
        val h = bare(host)
        return if (h.contains(':')) "[$h]" else h
    }
}
