package com.szc.learning.music.ui.source

import android.webkit.CookieManager
import com.szc.learning.R
import java.util.Locale

/**
 * 用桌面 UA 打开酷狗：网页版登录入口（二维码/手机号）是给桌面浏览器做的，
 * 移动 UA 会被引导去下载 App，反而拿不到登录态。
 *
 * 登录页直接用「统一登录」页（login-user.kugou.com，带 appid），
 * 不再从首页右上角找那个小「登录」入口。
 */
private const val DESKTOP_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

/**
 * 一个平台的「登录页 → 登录态」映射。
 *
 * 只声明登录页和 Cookie 白名单：登录动作由平台自己的网页完成，
 * App 不接触账号密码，也不解析登录接口。
 */
data class SourceLoginSpec(
    val sourceKey: String,
    val labelRes: Int,
    val loginUrl: String,
    /** 从这些 URL 的 Cookie 罐里读；覆盖主域和接口域，避免漏掉 HttpOnly 登录票据。 */
    val cookieUrls: List<String>,
    /** 小写名字白名单：只把鉴权/设备相关的 Cookie 交给后端，不把统计 Cookie 一起带走。 */
    val allowedCookies: Set<String>,
    /** 任意一个存在且非空即视为已登录。 */
    val requiredCookies: Set<String>,
    /** null 表示用 WebView 默认的移动 UA（网易云移动登录页才有手机号登录）。 */
    val userAgent: String? = null,
    /**
     * 按设备宽度排版（CSS px ≈ dp），而不是桌面默认的 980px 宽视口。
     * 桌面版登录页在 980px 视口里会被整体缩小到看不清；打开这个开关后
     * 页面按手机宽度重新排版，二维码/手机号登录保持可读大小。
     */
    val fitWidth: Boolean = false,
)

object SourceLoginSpecs {

    private val NETEASE = SourceLoginSpec(
        sourceKey = "netease",
        labelRes = R.string.source_netease,
        loginUrl = "https://music.163.com/#/login",
        cookieUrls = listOf("https://music.163.com/"),
        allowedCookies = setOf(
            "music_u",
            "music_a",
            "__csrf",
            "nmtid",
            "_ntes_nuid",
            "_ntes_nnid",
            "os",
            "appver",
            "channel",
            "mode",
        ),
        requiredCookies = setOf("music_u"),
    )

    private val KUGOU = SourceLoginSpec(
        sourceKey = "kugou",
        labelRes = R.string.source_kugou,
        // 统一登录页：appid 1014 是酷狗网页版自己的登录应用 ID，缺失会提示"参数错误"
        loginUrl = "https://login-user.kugou.com/login/?appid=1014",
        cookieUrls = listOf(
            "https://www.kugou.com/",
            "https://kugou.com/",
            "https://m.kugou.com/",
            "https://login-user.kugou.com/",
        ),
        allowedCookies = setOf(
            "kugoo",
            "kugou",
            "token",
            "userid",
            "kg_mid",
            "kg_mid_temp",
            "kg_dfid",
            "dfid",
            "mid",
            "kugoumusic_session",
        ),
        requiredCookies = setOf("kugoo", "userid"),
        userAgent = DESKTOP_UA,
        fitWidth = true,
    )

    /**
     * 只保留网易云和酷狗：QQ 的网页登录态即便拿到，匿名/会员曲目取址仍大面积失败，
     * 酷我的抗抓取接口已失效（返回的是提示音）。给一个登不进也听不了的入口没有意义。
     */
    fun of(sourceKey: String): SourceLoginSpec? = when (sourceKey) {
        "netease" -> NETEASE
        "kugou" -> KUGOU
        else -> null
    }
}

object SourceCookieReader {

    /** 把 Cookie 罐里的白名单项按 `name=value; ...` 拼回请求头。 */
    fun read(spec: SourceLoginSpec): LinkedHashMap<String, String> {
        val manager = CookieManager.getInstance()
        val result = LinkedHashMap<String, String>()
        spec.cookieUrls.forEach { url ->
            val raw = runCatching { manager.getCookie(url) }.getOrNull() ?: return@forEach
            raw.split(';').forEach { chunk ->
                val part = chunk.trim()
                val eq = part.indexOf('=')
                if (eq <= 0) return@forEach
                val name = part.substring(0, eq).trim()
                if (name.lowercase(Locale.ROOT) !in spec.allowedCookies) return@forEach
                val value = part.substring(eq + 1).trim()
                if (value.isEmpty()) return@forEach
                // 同名 Cookie 以更具体的路径/后读到的为准；LinkedHashMap 保留首次顺序
                result[name] = value
            }
        }
        return result
    }

    fun header(cookies: Map<String, String>): String =
        cookies.entries.joinToString("; ") { (name, value) -> "$name=$value" }

    /** `userid=0` 是酷狗的游客态，不能被当成登录成功。 */
    fun hasLogin(spec: SourceLoginSpec, cookies: Map<String, String>): Boolean =
        cookies.any { (name, value) ->
            name.lowercase(Locale.ROOT) in spec.requiredCookies &&
                value.isNotBlank() &&
                value != "0" &&
                !value.equals("deleted", ignoreCase = true)
        }
}