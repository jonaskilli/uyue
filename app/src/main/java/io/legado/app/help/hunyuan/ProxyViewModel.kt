package io.legado.app.help.hunyuan

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import io.legado.app.help.hunyuan.proxy.BailianClient
import io.legado.app.help.hunyuan.proxy.LogStore
import io.legado.app.help.hunyuan.proxy.LongCatClient
import io.legado.app.help.hunyuan.proxy.MiniMaxClient
import io.legado.app.help.hunyuan.proxy.ProxyServer

/** 一条聊天消息：可含文本和/或图片 URL 列表。 */
data class ChatMessageItem(
    val role: String,
    val text: String = "",
    val images: List<String> = emptyList()
)

/** 生图比例选项：展示名 → 豆包 ratio 串。
 *  竖版（含默认 9:16）排在前，横版在后。高清/低清尺寸对豆包无效，仅比例生效。 */
val IMAGE_SIZE_OPTIONS = listOf(
    "9:16 (竖屏)" to "9:16",
    "3:4 (竖版)" to "3:4",
    "1:1 (方形)" to "1:1",
    "16:9 (横屏)" to "16:9",
    "4:3 (横版)" to "4:3",
    "2:5 (长竖屏)" to "2:5",
    "5:2 (长横屏)" to "5:2"
)

class ProxyViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("ds_proxy", Context.MODE_PRIVATE)
    // 必须挂上混元太极本地网关：界面自带的聊天/生图框直接请求 127.0.0.1:<端口>，
    // 不挂网关就只能连真实端口——服务未启动时必然 Failed to connect to /127.0.0.1:8801。
    // 挂上后未启动服务时由网关进程内直连（除 DeepSeek 依赖 PoW 仍需真实端口）。
    private val http = OkHttpClient.Builder()
        .addInterceptor(HunyuanLocalGateway)
        .connectTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(120, java.util.concurrent.TimeUnit.SECONDS)
        .build()

    /** 当前选中的服务商：doubao（豆包）/ kimi（Kimi）/ qwen（千问）。 */
    val provider = MutableStateFlow(prefs.getString("provider", "doubao") ?: "doubao")

    /** 豆包 Cookie 列表（索引 0 为「默认Cookie」），支持多个并自动轮换。 */
    private val doubaoCookies = MutableStateFlow(loadList("doubao_cookies", "doubao_cookie"))
    /** Kimi Cookie 列表（索引 0 为「默认Cookie」，内含登录 JWT），支持多个并自动轮换。 */
    private val kimiCookies = MutableStateFlow(loadList("kimi_cookies", "kimi_tokens"))

    /** 千问（Qwen）Cookie 列表（索引 0 为「默认Cookie」，含 tongyi_sso_ticket），支持多个并自动轮换。 */
    private val qwenCookies = MutableStateFlow(loadList("qwen_cookies", "qwen_cookie"))

    /**
     * 混元（aistudio.tencent.com 网页版）Cookie 列表（索引 0 为「默认Cookie」，
     * 含 hunyuan_user / hunyuan_token / hunyuan_source），支持多个并自动轮换。
     * 注意：与「混元3」(cnb) 是两套独立凭证，互不干扰。
     */
    private val hunyuanCookies = MutableStateFlow(loadList("hunyuan_cookies", "hunyuan_cookie"))

    /** 混元3（CNB）登录 Cookie 列表，需在内置浏览器登录 cnb.cool 后提取（含 CNBSESSION）。 */
    private val cnbCookies = MutableStateFlow(loadList("cnb_cookies", "cnb_cookie"))

    /** DeepSeek Bearer Token 列表（索引 0 为「默认Token」），支持多个并自动轮换。 */
    private val deepseekTokens = MutableStateFlow(loadList("deepseek_tokens", "deepseek_token"))

    /** MiniMax（max）凭证列表，独立于豆包，避免误用豆包 Cookie。 */
    private val maxTokens = MutableStateFlow(loadList("max_tokens", "max_token"))

    /** 与 maxTokens 对齐的附加信息（refresh_token / expires_at）。 */
    private val maxTokenDetails = MutableStateFlow(loadList("max_token_details", "max_token_detail"))

    /** MiniMax 每日签到记录：token -> yyyy-MM-dd，仅当天首次调用模型时签到。 */
    private val minimaxCheckinDates = MutableStateFlow(
        runCatching {
            JSONObject(prefs.getString("minimax_checkin_dates", "{}") ?: "{}").let { o ->
                o.keys().asSequence().associateWith { o.optString(it) }
            }
        }.getOrDefault(emptyMap())
    )

    /** 当前选中的 DeepSeek Token 下标（浏览器提取会写入此下标）。 */
    val deepseekSelectedIndex = MutableStateFlow(loadDeepSeekSelectedIndex())

    /** 暴露给 UI 的 DeepSeek Token 列表（供切换/新建弹窗）。 */
    val deepseekTokensFlow: StateFlow<List<String>> = deepseekTokens

    /** 当前 DeepSeek Token（供 UI 输入框展示/编辑，取选中下标那一条）。 */
    val deepseekToken: StateFlow<String> = combine(deepseekTokens, deepseekSelectedIndex) { list, idx ->
        list.getOrNull(idx) ?: ""
    }.stateIn(viewModelScope, SharingStarted.Eagerly, "")

    /** DeepSeek 网页中转模式：default（快速模式）/ expert（专家模式）。 */
    val deepseekMode = MutableStateFlow(prefs.getString("deepseek_mode", "default") ?: "default")

    /** LongCat（美团龙猫）配置 JSON 列表（索引 0 为「默认配置」），支持多个并自动轮换。 */
    private val longCatConfigs = MutableStateFlow(loadList("longcat_configs", "longcat_config"))

    /** 当前选中的 LongCat 配置下标（浏览器提取会写入此下标）。 */
    val longCatSelectedIndex = MutableStateFlow(loadLongCatSelectedIndex())

    /** 暴露给 UI 的 LongCat 配置列表（供切换/新建弹窗）。 */
    val longCatConfigsFlow: StateFlow<List<String>> = longCatConfigs

    /** 当前选中的 LongCat 配置（供 UI 输入框展示/编辑，取选中下标那一条）。 */
    val longCatConfig: StateFlow<String> = combine(longCatConfigs, longCatSelectedIndex) { list, idx ->
        list.getOrNull(idx) ?: ""
    }.stateIn(viewModelScope, SharingStarted.Eagerly, "")

    init {
        // 启动时把当前选中的 LongCat 配置应用到客户端，并把列表交给服务端用于轮换
        applyLongCatConfig(longCatConfigs.value.getOrNull(longCatSelectedIndex.value) ?: "")
        ProxyServer.setLongCatConfigList(longCatConfigs.value)
        ProxyServer.setMiniMaxCheckinDatesJson(
            prefs.getString("minimax_checkin_dates", "{}") ?: "{}"
        )
        ProxyServer.onMiniMaxCheckedIn = { token, date ->
            val updated = minimaxCheckinDates.value.toMutableMap().apply { put(token, date) }
            minimaxCheckinDates.value = updated
            prefs.edit().putString("minimax_checkin_dates", JSONObject(updated).toString()).apply()
        }
        ProxyServer.onMiniMaxTokenRefreshed = { old, access, refresh, expires ->
            val tokens = maxTokens.value.toMutableList()
            val details = maxTokenDetails.value.toMutableList()
            val i = tokens.indexOf(old)
            if (i >= 0) {
                tokens[i] = access
                while (details.size <= i) details.add("{}")
                details[i] = JSONObject(details[i].ifBlank { "{}" })
                    .put("refresh_token", refresh)
                    .put("expires_at", expires)
                    .toString()
                maxTokens.value = tokens
                maxTokenDetails.value = details
                // 签到日期按 token 记录，token 刷新后迁移，避免当天重复签到
                val dates = minimaxCheckinDates.value.toMutableMap()
                dates[old]?.let { dates[access] = it }
                dates.remove(old)
                minimaxCheckinDates.value = dates
                prefs.edit()
                    .putString("max_tokens", JSONArray(tokens).toString())
                    .putString("max_token_details", JSONArray(details).toString())
                    .putString("minimax_checkin_dates", JSONObject(dates).toString())
                    .apply()
            }
        }
    }

    // ── 百炼（阿里云）配置：cookies + 无痕验证三件套（bx_ua/bx_et/bx_umidtoken）+ model_id ──

    /** 百炼配置 JSON 列表（索引 0 为「默认配置」），支持多个并自动轮换。 */
    private val bailianConfigs = MutableStateFlow(loadList("bailian_configs", "bailian_config"))

    /** 当前选中的百炼配置下标（浏览器提取会写入此下标）。 */
    val bailianSelectedIndex = MutableStateFlow(loadBailianSelectedIndex())

    /** 暴露给 UI 的百炼配置列表（供切换/新建弹窗）。 */
    val bailianConfigsFlow: StateFlow<List<String>> = bailianConfigs

    /** 当前选中的百炼配置（供 UI 输入框展示/编辑）。 */
    val bailianConfig: StateFlow<String> = combine(bailianConfigs, bailianSelectedIndex) { list, idx ->
        list.getOrNull(idx) ?: ""
    }.stateIn(viewModelScope, SharingStarted.Eagerly, "")

    init {
        // 启动时同步百炼配置到客户端与服务端轮换列表
        applyBailianConfig(bailianConfigs.value.getOrNull(bailianSelectedIndex.value) ?: "")
        ProxyServer.setBailianConfigList(bailianConfigs.value)
    }

    /**
     * 浏览器页「百炼模型名」输入框的内容：一键捕获时写入配置 model_id 的唯一来源。
     * 必须独立持久化，不能从选中的配置反推——否则一键获取新开空白槽位（配置里没有
     * model_id）或刷新页面时，会把用户刚输入的模型名重置回 qwen3.8-max，等于白输。
     */
    val bailianModelName =
        MutableStateFlow(prefs.getString("bailian_model_name", "qwen3.8-max") ?: "qwen3.8-max")

    fun setBailianModelName(name: String) {
        bailianModelName.value = name
        prefs.edit().putString("bailian_model_name", name).apply()
    }

    /** 设置百炼配置（写入选中下标并持久化+应用）。 */
    fun setBailianConfig(value: String) {
        val i = bailianSelectedIndex.value
        val list = bailianConfigs.value.toMutableList()
        if (i in list.indices) list[i] = value else list.add(value)
        bailianConfigs.value = list
        persistBailian()
        applyBailianConfig(value)
        ProxyServer.setBailianConfigList(bailianConfigs.value)
    }

    private fun persistBailian() {
        val arr = org.json.JSONArray()
        bailianConfigs.value.forEach { arr.put(it) }
        prefs.edit().putString("bailian_configs", arr.toString()).apply()
    }

    private fun loadBailianSelectedIndex(): Int {
        val list = bailianConfigs.value
        return prefs.getInt("bailian_config_selected", 0).coerceIn(0, list.lastIndex.coerceAtLeast(0))
    }

    /** 选中某个百炼配置。 */
    fun setBailianSelectedIndex(i: Int) {
        if (i in bailianConfigs.value.indices) {
            bailianSelectedIndex.value = i
            prefs.edit().putInt("bailian_config_selected", i).apply()
            applyBailianConfig(bailianConfigs.value[i])
        }
    }

    /** 新增一条空白百炼配置并选中。 */
    fun addBailianConfig() {
        val list = bailianConfigs.value.toMutableList()
        list.add("")
        bailianConfigs.value = list
        persistBailian()
        setBailianSelectedIndex(list.lastIndex)
        ProxyServer.setBailianConfigList(bailianConfigs.value)
    }

    /** 删除指定下标的百炼配置（至少保留 1 条）。 */
    fun removeBailianConfig(i: Int) {
        val list = bailianConfigs.value.toMutableList()
        if (list.size <= 1) {
            list[0] = ""
        } else {
            list.removeAt(i)
        }
        bailianConfigs.value = list
        persistBailian()
        val ni = bailianSelectedIndex.value.coerceIn(0, list.lastIndex.coerceAtLeast(0))
        bailianSelectedIndex.value = ni
        applyBailianConfig(list.getOrNull(ni) ?: "")
        ProxyServer.setBailianConfigList(bailianConfigs.value)
    }

    /**
     * 浏览器抓包一键写入：拼接百炼配置 JSON。
     * @param cookie 阿里云控制台完整 Cookie（含 login_aliyunid_ticket）
     * @param bxUa / bxEt / bxUmidToken 无痕验证风控三件套
     */
    fun setBailianFromRequest(
        cookie: String,
        bxUa: String,
        bxEt: String,
        bxUmidToken: String,
        modelId: String
    ) {
        val o = runCatching {
            org.json.JSONObject(bailianConfig.value.ifBlank { "{}" })
        }.getOrElse { org.json.JSONObject() }
        o.put("cookies", cookie)
        if (bxUa.isNotBlank()) o.put("bx_ua", bxUa)
        if (bxEt.isNotBlank()) o.put("bx_et", bxEt)
        if (bxUmidToken.isNotBlank()) o.put("bx_umidtoken", bxUmidToken)
        // 模型名一律以浏览器页输入框为准：显式传入优先，其次取持久化的输入框值，
        // 都为空才回默认。绝不保留旧配置里的 model_id，否则用户改了输入名也不生效。
        val finalModelId = modelId.ifBlank { bailianModelName.value }.ifBlank { "qwen3.8-max" }
        o.put("model_id", finalModelId)
        setBailianConfig(o.toString())
    }

    private fun applyBailianConfig(json: String) {
        BailianClient.applyConfig(json)
    }

    /**
     * 当前服务商对应的凭证列表（供 UI 展示/编辑）。
     * 用 vararg 版 combine：服务商 6 个凭证列表 + provider 共 7 个流，
     * 超出带类型的 combine 重载上限（5 个），只能走 Array<*> 形式。
     */
    val cookies: StateFlow<List<String>> = combine(
        provider, doubaoCookies, kimiCookies, qwenCookies, cnbCookies, hunyuanCookies, maxTokens
    ) { arr ->
        val p = arr[0] as String
        val d = arr[1] as List<String>
        val k = arr[2] as List<String>
        val q = arr[3] as List<String>
        val c = arr[4] as List<String>
        val h = arr[5] as List<String>
        val m = arr[6] as List<String>
        when (p) {
            "kimi" -> k
            "qwen" -> q
            "cnb" -> c
            "hunyuan" -> h
            "max" -> m
            else -> d
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, doubaoCookies.value)

    /** 当前选中的凭证下标（浏览器提取会写入此下标）。 */
    val selectedIndex = MutableStateFlow(loadSelectedIndex())

    private fun loadList(key: String, legacyKey: String): List<String> {
        val legacy = prefs.getString(legacyKey, null)
        val raw = prefs.getString(key, null)
        return if (raw != null) {
            try {
                val arr = org.json.JSONArray(raw)
                val list = (0 until arr.length()).map { arr.optString(it, "") }
                if (list.isEmpty()) listOf("") else list
            } catch (_: Exception) { listOf(legacy ?: "") }
        } else if (!legacy.isNullOrEmpty()) {
            listOf(legacy)
        } else {
            listOf("")
        }
    }

    private fun loadSelectedIndex(): Int {
        val p = provider.value
        val key = when (p) {
            "kimi" -> "kimi_cookie_selected"
            "qwen" -> "qwen_cookie_selected"
            "cnb" -> "cnb_cookie_selected"
            "hunyuan" -> "hunyuan_cookie_selected"
            "max" -> "max_token_selected"
            else -> "doubao_cookie_selected"
        }
        val list = when (p) {
            "kimi" -> kimiCookies
            "qwen" -> qwenCookies
            "cnb" -> cnbCookies
            "hunyuan" -> hunyuanCookies
            "max" -> maxTokens
            else -> doubaoCookies
        }.value
        return prefs.getInt(key, 0).coerceIn(0, list.lastIndex)
    }

    private fun activeList(): MutableStateFlow<List<String>> =
        when (provider.value) {
            "kimi" -> kimiCookies
            "qwen" -> qwenCookies
            "cnb" -> cnbCookies
            "hunyuan" -> hunyuanCookies
            "max" -> maxTokens
            else -> doubaoCookies
        }

    private fun persistActive() {
        val arr = org.json.JSONArray()
        activeList().value.forEach { arr.put(it) }
        val key = when (provider.value) {
            "kimi" -> "kimi_cookies"
            "qwen" -> "qwen_cookies"
            "cnb" -> "cnb_cookies"
            "hunyuan" -> "hunyuan_cookies"
            "max" -> "max_tokens"
            else -> "doubao_cookies"
        }
        prefs.edit().putString(key, arr.toString()).apply()
    }

    private fun persistSelectedIndex() {
        val key = when (provider.value) {
            "kimi" -> "kimi_cookie_selected"
            "qwen" -> "qwen_cookie_selected"
            "cnb" -> "cnb_cookie_selected"
            "hunyuan" -> "hunyuan_cookie_selected"
            "max" -> "max_token_selected"
            else -> "doubao_cookie_selected"
        }
        prefs.edit().putInt(key, selectedIndex.value).apply()
    }

    /** 凭证展示名：豆包与 Kimi 统一用 Cookie。 */
    fun cookieLabel(i: Int): String {
        val isKimi = provider.value == "kimi"
        return if (i == 0) "默认Cookie" else "Cookie ${i + 1}"
    }

    /** 当前选中的凭证文本。 */
    fun currentCookie(): String = cookies.value.getOrNull(selectedIndex.value) ?: ""

    /** 选中某个凭证（点击弹窗中的某一项）。 */
    fun setSelectedIndex(i: Int) {
        if (i in activeList().value.indices) {
            selectedIndex.value = i
            persistSelectedIndex()
        }
    }

    /** 切换服务商（豆包 / Kimi）。 */
    fun setProvider(p: String) {
        if (p == provider.value) return
        provider.value = p
        prefs.edit().putString("provider", p).apply()
        val key = when (p) {
            "kimi" -> "kimi_cookie_selected"
            "qwen" -> "qwen_cookie_selected"
            "cnb" -> "cnb_cookie_selected"
            "hunyuan" -> "hunyuan_cookie_selected"
            "max" -> "max_token_selected"
            else -> "doubao_cookie_selected"
        }
        val list = activeList().value
        selectedIndex.value = prefs.getInt(key, 0).coerceIn(0, list.lastIndex.coerceAtLeast(0))
        syncServerCookies()
    }

    /** 更新当前选中的凭证文本（输入框编辑 / 浏览器提取）。 */
    fun updateSelectedCookie(value: String) {
        val i = selectedIndex.value
        val list = activeList().value.toMutableList()
        if (i in list.indices) list[i] = value else list.add(value)
        activeList().value = list
        persistActive()
        syncServerCookies()
    }

    /** 新增一个空的凭证（默认排在最后，并自动选中）。 */
    fun addCookie() {
        val list = activeList().value.toMutableList()
        list.add("")
        activeList().value = list
        persistActive()
        setSelectedIndex(list.lastIndex)
        syncServerCookies()
    }

    /** 删除指定凭证（至少保留默认一项）。 */
    fun removeCookie(i: Int) {
        if (activeList().value.size <= 1) return
        val list = activeList().value.toMutableList()
        list.removeAt(i)
        activeList().value = list
        persistActive()
        if (selectedIndex.value >= list.size) selectedIndex.value = list.lastIndex
        persistSelectedIndex()
        syncServerCookies()
    }

    /** 将两个服务商的凭证同步给本地中转服务。 */
    private fun syncServerCookies() {
        ProxyServer.setDoubaoCookieList(doubaoCookies.value)
        ProxyServer.setKimiCookieList(kimiCookies.value)
        ProxyServer.setQwenCookieList(qwenCookies.value)
        ProxyServer.setCnbCookieList(cnbCookies.value)
        ProxyServer.setHunyuanCookieList(hunyuanCookies.value)
        ProxyServer.setDeepSeekTokenList(deepseekTokens.value)
        ProxyServer.setMiniMaxTokenList(maxTokens.value, maxTokenDetails.value)
        ProxyServer.setLongCatConfigList(longCatConfigs.value)
        ProxyServer.setBailianConfigList(bailianConfigs.value)
        // 界面改了凭证 → 让本地网关下次请求重新读取，避免沿用旧缓存
        HunyuanLocalGateway.invalidateConfig()
    }

    /** 当前 DeepSeek Token（供 UI 展示/编辑，取选中下标那一条）。 */
    fun currentDeepSeekToken(): String = deepseekTokens.value.getOrNull(deepseekSelectedIndex.value) ?: ""

    /** 更新当前选中的 DeepSeek Token（输入框编辑 / 浏览器提取）。 */
    fun setDeepSeekToken(value: String) {
        val i = deepseekSelectedIndex.value
        val list = deepseekTokens.value.toMutableList()
        if (i in list.indices) list[i] = value else list.add(value)
        deepseekTokens.value = list
        persistDeepSeek()
        syncServerCookies()
    }

    private fun persistDeepSeek() {
        val arr = org.json.JSONArray()
        deepseekTokens.value.forEach { arr.put(it) }
        prefs.edit().putString("deepseek_tokens", arr.toString()).apply()
    }

    private fun loadDeepSeekSelectedIndex(): Int {
        val list = deepseekTokens.value
        return prefs.getInt("deepseek_token_selected", 0).coerceIn(0, list.lastIndex.coerceAtLeast(0))
    }

    /** 选中某个 DeepSeek Token（点击弹窗中的某一项）。 */
    fun setDeepSeekSelectedIndex(i: Int) {
        if (i in deepseekTokens.value.indices) {
            deepseekSelectedIndex.value = i
            prefs.edit().putInt("deepseek_token_selected", i).apply()
        }
    }

    /** 设置 DeepSeek 网页中转模式（default 快速 / expert 专家），同步给本地中转服务。 */
    fun setDeepSeekMode(m: String) {
        deepseekMode.value = m
        prefs.edit().putString("deepseek_mode", m).apply()
        ProxyServer.deepseekMode = m
    }

    /** 设置 LongCat 配置（JSON），写入当前选中的账号，解析并同步给 LongCatClient，持久化保存。 */
    fun setLongCatConfig(value: String) {
        val i = longCatSelectedIndex.value
        val list = longCatConfigs.value.toMutableList()
        if (i in list.indices) list[i] = value else list.add(value)
        longCatConfigs.value = list
        persistLongCat()
        applyLongCatConfig(value)
        ProxyServer.setLongCatConfigList(longCatConfigs.value)
    }

    /**
     * 浏览器页「清空」时调用：只清掉**当前选中这一条**凭证，已保存的其余条目全部保留。
     *
     * 语义（与错误修改前的原版一致）：「清空」是清浏览器的登录态，好让你重新登录/换号，
     * 保存的那几条凭证本来就是用来多号轮换的，绝不能一次全清。
     * 原版龙猫就是这个做法：`onLongCatConfigClear = { vm.setLongCatConfig("") }`
     * ——只把当前选中那条写空，列表长度不变。
     *
     * 曾一度被改成 `xxx.value = listOf("")`（整个列表清成一条空串），
     * 结果点一次「清空」，攒的所有配置全没了，无法轮换。这里恢复原版语义。
     */
    fun clearProviderCredentials(p: String) {
        when (p) {
            "deepseek" -> setDeepSeekToken("")
            "max" -> {
                setMiniMaxTokenDetails(selectedIndex.value, "", 0L)
                updateSelectedCookie("")
            }
            "longcat" -> setLongCatConfig("")   // 原版行为：只清当前选中这条
            "bailian" -> {
                // 百炼的「清空」是为了轮换游客身份：清掉浏览器里的访客标识，重新提取一份新的。
                // 所以**不能**清掉已保存的配置列表——那样攒的多条游客配置全没了，没法轮换
                // （旧实现 listOf("") 会把用户辛苦攒的 N 条配置一次性清空）。
                // 正确做法：旧条目原样保留，新开一条空槽位并选中，
                // 之后点「提取」就写进这条新的，多条配置交给 ProxyServer 轮换。
                val list = bailianConfigs.value
                if (list.isEmpty() || list.last().isNotBlank()) {
                    addBailianConfig()   // 新增空配置并选中（内部已持久化 + 同步轮换列表）
                } else {
                    setBailianSelectedIndex(list.lastIndex)
                }
                // 只复位内存中转当前用的那份凭证；磁盘上保存的配置不动
                BailianClient.applyConfig("")
            }
            // Cookie 类凭证（混元3 / Kimi / 千问 / 豆包）：
            // updateSelectedCookie("") 只把当前选中那条写空，其余条目与选中下标保持不变。
            else -> updateSelectedCookie("")
        }
        syncServerCookies()
        LogStore.i("Proxy", "已清空 $p 当前选中的凭证（其余条目保留，仍可轮换）")
    }

    private fun persistLongCat() {
        val arr = org.json.JSONArray()
        longCatConfigs.value.forEach { arr.put(it) }
        prefs.edit().putString("longcat_configs", arr.toString()).apply()
    }

    private fun loadLongCatSelectedIndex(): Int {
        val list = longCatConfigs.value
        return prefs.getInt("longcat_config_selected", 0).coerceIn(0, list.lastIndex.coerceAtLeast(0))
    }

    /** 选中某个 LongCat 配置（点击弹窗中的某一项），并应用到 LongCatClient。 */
    fun setLongCatSelectedIndex(i: Int) {
        if (i in longCatConfigs.value.indices) {
            longCatSelectedIndex.value = i
            prefs.edit().putInt("longcat_config_selected", i).apply()
            applyLongCatConfig(longCatConfigs.value[i])
        }
    }

    /** 新增一个空的 LongCat 配置（默认排在最后，并自动选中）。 */
    fun addLongCatConfig() {
        val list = longCatConfigs.value.toMutableList()
        list.add("")
        longCatConfigs.value = list
        persistLongCat()
        setLongCatSelectedIndex(list.lastIndex)
        ProxyServer.setLongCatConfigList(longCatConfigs.value)
    }

    /** 删除指定 LongCat 配置（至少保留默认一项）。 */
    fun removeLongCatConfig(i: Int) {
        if (longCatConfigs.value.size <= 1) return
        val list = longCatConfigs.value.toMutableList()
        list.removeAt(i)
        longCatConfigs.value = list
        persistLongCat()
        if (longCatSelectedIndex.value >= list.size) longCatSelectedIndex.value = list.lastIndex
        prefs.edit().putInt("longcat_config_selected", longCatSelectedIndex.value).apply()
        applyLongCatConfig(longCatConfigs.value.getOrNull(longCatSelectedIndex.value) ?: "")
        ProxyServer.setLongCatConfigList(longCatConfigs.value)
    }

    /** 浏览器拦截到 LongCat 网站请求后，把请求头里的 mtgsig / m_traceid / Cookie / base_url 直接写入配置（像 DeepSeek 抓 Authorization 一样）。
     *  注意：抓到的请求 URL 可能是 task-check / chat-completion-V2 等任意接口，必须统一重建为聊天接口地址，
     *  仅借用其 query 参数（yodaReady / csecplatform / csecversion）。 */
    fun setLongCatFromRequest(mtgsig: String, mTraceId: String, cookie: String, baseUrl: String) {
        val o = try {
            org.json.JSONObject(longCatConfig.value.ifBlank { "{}" })
        } catch (_: Exception) {
            org.json.JSONObject()
        }
        o.put("mtgsig", mtgsig)
        o.put("m_traceid", mTraceId)
        o.put("cookies", cookie)
        val chatUrl = runCatching {
            val u = android.net.Uri.parse(baseUrl)
            val host = u.host ?: "longcat.chat"
            val query = u.encodedQuery?.let { "?$it" } ?: ""
            "https://$host/api/v1/chat-completion-V2$query"
        }.getOrElse { baseUrl }
        o.put("base_url", chatUrl)
        if (!o.has("agent_id")) o.put("agent_id", "1")
        setLongCatConfig(o.toString())
    }

    /** 解析 LongCat 配置 JSON，写入 LongCatClient 的静态字段；空串则复位为默认。 */
    private fun applyLongCatConfig(json: String) {
        LongCatClient.applyConfig(json)
    }

    /** 更新当前选中的 DeepSeek Token 文本（与 setDeepSeekToken 同义，供 UI 语义化调用）。 */
    fun updateSelectedDeepSeekToken(value: String) = setDeepSeekToken(value)

    /** 新增一个空的 DeepSeek Token（默认排在最后，并自动选中）。 */
    fun addDeepSeekToken() {
        val list = deepseekTokens.value.toMutableList()
        list.add("")
        deepseekTokens.value = list
        persistDeepSeek()
        setDeepSeekSelectedIndex(list.lastIndex)
        syncServerCookies()
    }

    /** 删除指定 DeepSeek Token（至少保留默认一项）。 */
    fun removeDeepSeekToken(i: Int) {
        if (deepseekTokens.value.size <= 1) return
        val list = deepseekTokens.value.toMutableList()
        list.removeAt(i)
        deepseekTokens.value = list
        persistDeepSeek()
        if (deepseekSelectedIndex.value >= list.size) deepseekSelectedIndex.value = list.lastIndex
        prefs.edit().putInt("deepseek_token_selected", deepseekSelectedIndex.value).apply()
        syncServerCookies()
    }
    val chatModel = MutableStateFlow(prefs.getString("chat_model", "hy3-preview") ?: "hy3-preview")

    /**
     * 混元太极独立端口，与「转发器」(SystemTtsForwarderConfig.port) 互不干扰，
     * 各自可单独设置。默认 8801。
     */
    val port: MutableStateFlow<Int> = MutableStateFlow(prefs.getInt("proxy_port", 8801))
    val streamMode = MutableStateFlow(prefs.getBoolean("stream_mode", true))
    /** 完成回复后是否删除会话（Kimi / DeepSeek 通用）。默认开启，与之前 Kimi 的默认行为一致。 */
    val deleteSessionAfterReply = MutableStateFlow(prefs.getBoolean("delete_session_after_reply", true))
    val serverRunning = MutableStateFlow(prefs.getBoolean("running", false))
    val logs = LogStore.lines
    val chatMessages = MutableStateFlow<List<ChatMessageItem>>(emptyList())
    val imageSize = MutableStateFlow(prefs.getString("image_size", "9:16") ?: "9:16")
    val chatInput = MutableStateFlow("")

    fun setChatModel(m: String) {
        chatModel.value = m
        prefs.edit().putString("chat_model", m).apply()
    }

    /** 保存 MiniMax 账号的 refresh_token / 过期时间，与 max_tokens 下标对齐。 */
    fun setMiniMaxTokenDetails(index: Int, refresh: String, expiresAt: Long) {
        val details = maxTokenDetails.value.toMutableList()
        while (details.size <= index) details.add("{}")
        val o = runCatching { JSONObject(details[index].ifBlank { "{}" }) }.getOrElse { JSONObject() }
        o.put("refresh_token", refresh).put("expires_at", expiresAt)
        details[index] = o.toString()
        maxTokenDetails.value = details
        prefs.edit().putString("max_token_details", JSONArray(details).toString()).apply()
        syncServerCookies()
    }

    /** 测试用：把所有 MiniMax 账号的签到日期设为上海时区昨天，并清除失败冷却。 */
    fun resetMiniMaxCheckinDatesToYesterday() {
        val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("Asia/Shanghai"))
        cal.add(java.util.Calendar.DATE, -1)
        val yesterday = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA).format(cal.time)
        val updated = maxTokens.value.filter { it.isNotBlank() }.associateWith { yesterday }
        minimaxCheckinDates.value = updated
        prefs.edit().putString("minimax_checkin_dates", JSONObject(updated).toString()).apply()
        ProxyServer.resetMiniMaxCheckinDates(updated)
        HunyuanLocalGateway.invalidateConfig()
        LogStore.i("MiniMax", "已重置签到记录为昨天: ${updated.size} 个账号")
    }

    /**
     * MiniMax 设备码授权：申请 device_code → 回调 UI 打开授权页 → 轮询 token → 保存。
     * 返回的 access_token 会写入当前选中的 max 凭证槽位。
     */
    suspend fun authorizeMiniMax(
        onPending: suspend (String, String) -> Unit,
        onStatus: suspend (String) -> Unit
    ): String = withContext(Dispatchers.IO) {
        val pending = MiniMaxClient.startDeviceAuth()
        withContext(Dispatchers.Main) { onPending(pending.url, pending.userCode) }
        val deadline = System.currentTimeMillis() + pending.expiresIn * 1000L
        var grant: MiniMaxClient.Grant? = null
        while (System.currentTimeMillis() < deadline) {
            delay(pending.interval * 1000L)
            grant = MiniMaxClient.pollToken(pending)
            if (grant != null) break
        }
        val g = grant ?: throw IllegalStateException("MiniMax 授权超时，请重新点击「获取授权」")
        val idx = selectedIndex.value.coerceIn(0, maxTokens.value.lastIndex.coerceAtLeast(0))
        val tokens = maxTokens.value.toMutableList()
        while (tokens.size <= idx) tokens.add("")
        tokens[idx] = g.accessToken
        maxTokens.value = tokens
        prefs.edit().putString("max_tokens", JSONArray(tokens).toString()).apply()
        setMiniMaxTokenDetails(idx, g.refreshToken, System.currentTimeMillis() / 1000 + g.expiresIn)
        withContext(Dispatchers.Main) { onStatus("MiniMax 授权完成，token 已填入") }
        g.accessToken
    }

    fun setPort(p: Int) {
        port.value = p
        prefs.edit().putInt("proxy_port", p).apply()
    }

    fun setStreamMode(v: Boolean) {
        streamMode.value = v
        ProxyServer.streamMode = v
        prefs.edit().putBoolean("stream_mode", v).apply()
    }

    /** 更新「完成回复后删除会话」开关，并实时同步给中转服务。 */
    fun setDeleteSessionAfterReply(v: Boolean) {
        deleteSessionAfterReply.value = v
        ProxyServer.deleteSessionAfterReply = v
        prefs.edit().putBoolean("delete_session_after_reply", v).apply()
    }

    fun setImageSize(s: String) {
        imageSize.value = s
        ProxyServer.defaultImageSize = s
        prefs.edit().putString("image_size", s).apply()
    }

    fun startServer() {
        val app = getApplication<Application>()
        val intent = Intent(app, ProxyService::class.java).apply {
            putExtra(ProxyService.EXTRA_PORT, port.value)
            putExtra(ProxyService.EXTRA_DOUBAO_COOKIES, ArrayList(doubaoCookies.value))
            putExtra(ProxyService.EXTRA_KIMI_COOKIES, ArrayList(kimiCookies.value))
            putExtra(ProxyService.EXTRA_QWEN_COOKIES, ArrayList(qwenCookies.value))
            putExtra(ProxyService.EXTRA_STREAM, streamMode.value)
        }
        ContextCompat.startForegroundService(app, intent)
        ProxyServer.streamMode = streamMode.value
        ProxyServer.defaultImageSize = imageSize.value
        ProxyServer.deepseekMode = deepseekMode.value
        ProxyServer.deleteSessionAfterReply = deleteSessionAfterReply.value
        syncServerCookies()
        applyLongCatConfig(longCatConfig.value)
        serverRunning.value = true
        prefs.edit().putBoolean("running", true).apply()
        LogStore.i("Proxy", "▶ 启动前台服务: http://0.0.0.0:${port.value}/v1/chat/completions (混元3 / 豆包 / Kimi, 流式=${streamMode.value})")
    }

    fun stopServer() {
        val app = getApplication<Application>()
        app.stopService(Intent(app, ProxyService::class.java))
        ProxyServer.stop()
        // 服务已停 → 本地网关重新接管，置为待加载以便下次请求重新读取最新凭证
        HunyuanLocalGateway.invalidateConfig()
        serverRunning.value = false
        prefs.edit().putBoolean("running", false).apply()
        LogStore.i("Proxy", "■ 服务已停止")
    }

    fun sendChat() {
        val prompt = chatInput.value
        if (prompt.isBlank()) return
        chatInput.value = ""
        chatMessages.value = chatMessages.value + ChatMessageItem("user", prompt)
        LogStore.i("App", "发送消息: ${prompt.take(80)} (model=${chatModel.value})")

        val endpoint = "http://127.0.0.1:${port.value}/v1/chat/completions"
        val body = JSONObject().apply {
            put("model", chatModel.value)
            put("stream", false)
            put("messages", JSONArray().apply {
                put(JSONObject().put("role", "user").put("content", prompt))
            })
        }.toString()

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val req = Request.Builder().url(endpoint)
                    .post(body.toRequestBody("application/json".toMediaType()))
                    .addHeader("Content-Type", "application/json")
                    .build()
                http.newCall(req).execute().use { resp ->
                    val respBody = resp.body!!.string()
                    if (!resp.isSuccessful) {
                        val err = try {
                            JSONObject(respBody).optString("error", respBody.take(300))
                        } catch (_: Exception) {
                            respBody.take(300)
                        }
                        LogStore.e("App", "请求失败 HTTP ${resp.code}: $err")
                        chatMessages.value = chatMessages.value + ChatMessageItem("assistant", "⚠️ 错误: $err")
                        return@use
                    }
                    val json = JSONObject(respBody)
                    val content = json.getJSONArray("choices").getJSONObject(0)
                        .getJSONObject("message").getString("content")
                    chatMessages.value = chatMessages.value + ChatMessageItem("assistant", content)
                }
            } catch (e: Exception) {
                LogStore.e("App", "sendChat 异常: ${e.stackTraceToString()}")
                chatMessages.value = chatMessages.value + ChatMessageItem("assistant", "⚠️ 错误: ${e.localizedMessage}")
            }
        }
    }

    /** 生图测试：调用本地 /v1/images/generations（豆包生图接口）。 */
    fun generateImage() {
        val prompt = chatInput.value
        if (prompt.isBlank()) return
        chatInput.value = ""
        chatMessages.value = chatMessages.value + ChatMessageItem("user", "【生图】$prompt")
        LogStore.i("App", "生图请求: ${prompt.take(80)} (size=${imageSize.value})")

        val endpoint = "http://127.0.0.1:${port.value}/v1/images/generations"
        val body = JSONObject().apply {
            put("prompt", prompt)
            put("size", imageSize.value)
            put("n", 1)
            // 携带当前模型，便于后端区分生图后端（如选中「智谱」→ 智谱生图）
            put("model", chatModel.value)
        }.toString()

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val req = Request.Builder().url(endpoint)
                    .post(body.toRequestBody("application/json".toMediaType()))
                    .addHeader("Content-Type", "application/json")
                    .build()
                http.newCall(req).execute().use { resp ->
                    val respBody = resp.body!!.string()
                    if (!resp.isSuccessful) {
                        val err = try {
                            JSONObject(respBody).optString("error", respBody.take(300))
                        } catch (_: Exception) {
                            respBody.take(300)
                        }
                        LogStore.e("App", "生图失败 HTTP ${resp.code}: $err")
                        chatMessages.value = chatMessages.value + ChatMessageItem("assistant", "⚠️ 生图错误: $err")
                        return@use
                    }
                    val data = JSONObject(respBody).optJSONArray("data") ?: JSONArray()
                    val urls = (0 until data.length()).mapNotNull { i ->
                        data.optJSONObject(i)?.optString("url", "")
                    }.filter { it.isNotBlank() }
                    if (urls.isEmpty()) {
                        chatMessages.value = chatMessages.value + ChatMessageItem("assistant", "⚠️ 生图未返回图片")
                    } else {
                        chatMessages.value = chatMessages.value + ChatMessageItem("assistant", images = urls)
                    }
                }
            } catch (e: Exception) {
                LogStore.e("App", "generateImage 异常: ${e.stackTraceToString()}")
                chatMessages.value = chatMessages.value + ChatMessageItem("assistant", "⚠️ 生图错误: ${e.localizedMessage}")
            }
        }
    }
}
