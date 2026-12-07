package com.evwatch.xiaoha.data.credentials

import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * 从本机哈啰 App 的私有数据里读取登录凭证（token / ticket）。
 *
 * 前提：设备已 root（KernelSU / Magisk），且用户已授予本 App root 权限。
 * 只读，不修改哈啰任何数据。凭证不写日志、不外发。
 */
object HbCredentialImporter {

    data class Credentials(
        val token: String,
        val ticket: String,
        val key: String? = null
    )

    sealed class ImportResult {
        data class Success(val credentials: Credentials) : ImportResult()
        data class Failure(val message: String) : ImportResult()
    }

    private const val PKG = "com.jingyao.easybike"
    private const val USERINFO =
        "/data/data/$PKG/shared_prefs/sp_user_login_success_userinfo.xml"
    private const val TOKEN_CACHE =
        "/data/data/$PKG/shared_prefs/sp_hello_token_cache.xml"

    private class SuResult(val code: Int, val out: String, val err: String)

    /**
     * 执行 su -c。用绝对路径 /system/bin/su：Runtime.exec 不经过 shell，
     * 相对名 "su" 依赖进程 PATH，App 进程 PATH 可能不含 /system/bin 导致找不到。
     * 用数组形式传参避免命令被错误分词。
     */
    private fun execSu(script: String): SuResult = try {
        // -M/--mount-master：KernelSU 默认在 App 的隔离 mount namespace 运行，
        // 看不到其他 App 的 /data/data；-M 强制进入全局 mount namespace 才能读到哈啰数据。
        val proc = Runtime.getRuntime().exec(arrayOf("/system/bin/su", "-M", "-c", script))
        val out = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).readText()
        val err = BufferedReader(InputStreamReader(proc.errorStream, Charsets.UTF_8)).readText()
        SuResult(proc.waitFor(), out, err)
    } catch (e: Exception) {
        SuResult(-1, "", e.message ?: "执行 su 失败")
    }

    /** 解析 SharedPreferences XML 里某个 string 项 */
    private fun xmlString(xml: String, name: String): String? {
        val re = Regex("""<string\s+name="$name">(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
        return re.find(xml)?.groupValues?.get(1)?.let(::unescapeXml)
    }

    private fun unescapeXml(s: String): String = s
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&amp;", "&")
        .replace("&#10;", "\n")
        .replace("&#13;", "\r")
        .replace("&#9;", "\t")

    /**
     * 导入凭证。用一次 su 调用完成 root 检查 + 读取两个 XML，
     * 规避多次 su 之间的授权/竞态问题；失败时把 su 的真实错误带回，便于定位。
     */
    fun import(): ImportResult {
        val script = buildString {
            append("/system/bin/id -u; echo __EVW_UID__; ")
            append("/system/bin/cat '$USERINFO'; echo; echo __EVW_INFO__; ")
            append("/system/bin/cat '$TOKEN_CACHE'; echo; echo __EVW_END__")
        }
        val r = execSu(script)
        if (r.code != 0) {
            val detail = r.err.trim().ifBlank { r.out.trim() }.take(120)
            return ImportResult.Failure("su 执行失败(code=${r.code})：${detail.ifBlank { "无输出，请确认 KernelSU 已授权本 App root" }}")
        }

        val uid = r.out.substringBefore("__EVW_UID__").trim()
        if (uid != "0") {
            return ImportResult.Failure("无法获取 root（id=$uid），请在 KernelSU / Magisk 中授予本 App root 权限。")
        }

        val body = r.out.substringAfter("__EVW_UID__")
        val infoXml = body.substringBefore("__EVW_INFO__")
        val cacheXml = body.substringAfter("__EVW_INFO__").substringBefore("__EVW_END__")

        if (infoXml.isBlank()) {
            return ImportResult.Failure(
                "读不到哈啰登录信息：请确认哈啰 App 已安装并登录，且已授予本 App root 权限。"
            )
        }

        val infoJson = xmlString(infoXml, "user_login_success_userinfo")
            ?: return ImportResult.Failure("哈啰登录信息为空或格式异常，请重新登录哈啰 App。")

        return try {
            val obj = JSONObject(infoJson)
            var token = obj.optString("token", "")
            var ticket = obj.optString("ticket", "")
            val key = obj.optString("key", "").takeIf { it.isNotBlank() }

            // 回退：token 为空时用 token_cache 的 key_hello_token
            if (token.isBlank() && cacheXml.isNotBlank()) {
                xmlString(cacheXml, "key_hello_token")?.let { token = it }
            }

            if (token.isBlank() || ticket.isBlank()) {
                ImportResult.Failure("凭证不完整（token 或 ticket 为空），请在哈啰 App 重新登录。")
            } else {
                ImportResult.Success(Credentials(token, ticket, key))
            }
        } catch (e: Exception) {
            ImportResult.Failure("解析凭证失败：${e.message}")
        }
    }
}
