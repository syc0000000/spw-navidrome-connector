@file:OptIn(
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class,
    com.moriafly.salt.ui.UnstableSaltUiApi::class,
)

package com.nbbnbb.spw.navidrome.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moriafly.salt.ui.Button
import com.moriafly.salt.ui.ButtonAppearance
import com.moriafly.salt.ui.ButtonIntent
import com.moriafly.salt.ui.ControlSize
import com.moriafly.salt.ui.ItemButton
import com.moriafly.salt.ui.ItemEdit
import com.moriafly.salt.ui.ItemEditPassword
import com.moriafly.salt.ui.ItemOuterSpacer
import com.moriafly.salt.ui.ItemOuterTitle
import com.moriafly.salt.ui.ItemSwitcher
import com.moriafly.salt.ui.RoundedColumn
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import com.nbbnbb.spw.navidrome.NavidromePlugin
import com.nbbnbb.spw.navidrome.host.HostConfigTarget
import com.xuncorp.spw.workshop.api.PluginPermission
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.config.ConfigHelper
import com.xuncorp.spw.workshop.api.hook.ComposableHook
import com.xuncorp.spw.workshop.api.hook.HookHandle
import com.xuncorp.spw.workshop.api.hook.UiHookCall

/**
 * 配置页表单：用宿主自己的 Salt UI 组件画一页「地址 + 账号 + 密码 + 确定」。
 *
 * <p>宿主自带配置页只有逐项的 `edittext`（每项点开一个对话框），没有表单。这里用官方 UI Hook 在
 * 宿主配置页 Composable 之后追加内容，并且只在路由的 pluginId 是本插件时绘制；
 * 页面整屏铺开盖住宿主自动生成的那几行，所以用户看到的是一页完整表单。
 *
 * <p>点「确定」时：[NavidromePlugin.login] 先 ping 校验连接，通过才加密保存凭据并开始同步曲库；
 * 密码留空且地址、用户名与已保存凭据一致时沿用已保存的密码。
 *
 * <p>Hook 注册失败（没授予 class-transform、宿主结构变了）时返回中文说明，调用方沿用宿主自带配置页。
 */
object ConfigPage {

    private var handle: HookHandle? = null
    private var target: HostConfigTarget.Target? = null

    /** 在插件 start() 线程调用：注册官方 UI Hook（幂等）。返回一行中文摘要。 */
    @JvmStatic
    fun install(): String {
        if (handle != null) return "配置页表单 Hook 已注册"
        if (!WorkshopApi.manager.isPermissionGranted(PluginPermission.CLASS_TRANSFORM)) {
            return "未授予「允许修改应用行为与界面」，沿用宿主自带配置页"
        }
        return try {
            val resolved = HostConfigTarget.resolve(ConfigPage::class.java.classLoader)
            val h =
                WorkshopApi.hookRegistrar.afterComposable(
                    resolved.ownerClass(),
                    resolved.methodName(),
                    resolved.callerClass(),
                    resolved.paramTypes(),
                    100,
                    Panel,
                )
            target = resolved
            handle = h
            "已注册配置页表单 Hook：${resolved.ownerClass()}#${resolved.methodName()}"
        } catch (t: Throwable) {
            target = null
            handle = null
            "配置页表单 Hook 注册失败，沿用宿主自带配置页：" + t.javaClass.simpleName
        }
    }

    @JvmStatic
    fun uninstall() {
        val h = handle
        handle = null
        target = null
        try {
            h?.unhook()
        } catch (_: Throwable) {
            // 卸载失败不影响宿主
        }
    }

    private object Panel : ComposableHook() {
        @Composable
        override fun Content(call: UiHookCall) {
            val binding = target ?: return
            val route = call.arguments.firstOrNull() ?: return
            val id =
                try {
                    if (binding.routeClass().isInstance(route)) binding.pluginId().invoke(route) as? String else null
                } catch (_: Exception) {
                    null
                }
            if (id != NavidromePlugin.ID) return
            Page()
        }
    }
}

// ------------------------------------------------------------------ 表单状态

private object Form {
    var address by mutableStateOf("")
    var username by mutableStateOf("")
    var password by mutableStateOf("")
    var allowHttp by mutableStateOf(true)
    var busy by mutableStateOf(false)
    var message by mutableStateOf("")
    var failed by mutableStateOf(false)

    var nowPlaying by mutableStateOf(true)
    var scrobble by mutableStateOf(true)
    var playlists by mutableStateOf(true)
    var playCount by mutableStateOf(true)
    var covers by mutableStateOf(true)

    private fun config(): ConfigHelper? =
        try {
            WorkshopApi.manager.createConfigManager().getConfig("sync.json")
        } catch (_: Throwable) {
            null
        }

    fun load() {
        try {
            address = NavidromePlugin.savedAddress()
            username = NavidromePlugin.savedUsername()
            allowHttp = NavidromePlugin.savedAllowHttp()
            password = ""
        } catch (_: Throwable) {
            // 保持默认值
        }
        val cfg = config() ?: return
        nowPlaying = read(cfg, "sync.nowPlaying")
        scrobble = read(cfg, "sync.scrobble")
        playlists = read(cfg, "sync.playlists")
        playCount = read(cfg, "sync.playCount")
        covers = read(cfg, "sync.covers")
    }

    private fun read(cfg: ConfigHelper, key: String): Boolean =
        try {
            cfg.get(key, true)
        } catch (_: Throwable) {
            true
        }

    fun write(key: String, value: Boolean) {
        val cfg = config() ?: return
        try {
            cfg.set(key, value)
            cfg.save()
        } catch (_: Throwable) {
            // 写回失败不影响本次操作
        }
    }

    fun submit() {
        if (busy) return
        val addr = address.trim()
        val user = username.trim()
        if (addr.isEmpty() || user.isEmpty()) {
            failed = true
            message = "请先填写服务器地址和用户名"
            return
        }
        busy = true
        failed = false
        message = "正在连接服务器…"
        NavidromePlugin.login(addr, user, password, allowHttp) { ok, text ->
            busy = false
            failed = !ok
            message = text
            if (ok) password = ""
        }
    }
}

// ------------------------------------------------------------------ 页面

@Composable
private fun FieldLabel(text: String) {
    Text(
        text = text,
        color = SaltTheme.colors.subText,
        fontSize = 12.sp,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 0.dp),
    )
}

@Composable
private fun Page() {
    LaunchedEffect(Unit) { Form.load() }
    val colors = SaltTheme.colors
    Column(
        modifier =
            Modifier.fillMaxSize()
                .background(colors.background)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(top = 12.dp, bottom = 120.dp)
    ) {
        ItemOuterTitle("Navidrome 连接")
        RoundedColumn {
            FieldLabel("服务器地址")
            ItemEdit(
                Form.address,
                { Form.address = it },
                hint = "例如 https://music.example.com，不要追加 /rest",
                readOnly = Form.busy,
            )
            FieldLabel("用户名")
            ItemEdit(
                Form.username,
                { Form.username = it },
                hint = "Navidrome 账号",
                readOnly = Form.busy,
            )
            FieldLabel("密码")
            ItemEditPassword(
                Form.password,
                { Form.password = it },
                hint = if (NavidromePlugin.hasSavedLogin()) "留空则沿用已保存的密码" else "登录密码",
                readOnly = Form.busy,
            )
            ItemSwitcher(
                state = Form.allowHttp,
                onChange = { Form.allowHttp = it },
                text = "允许明文 HTTP",
                sub = "仅在可信局域网使用；公网请用 HTTPS",
                enabled = !Form.busy,
            )
            Button(
                onClick = { Form.submit() },
                text = if (Form.busy) "正在登录…" else "确定",
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                enabled = !Form.busy,
                appearance = ButtonAppearance.Filled,
                intent = ButtonIntent.Normal,
                size = ControlSize.Regular,
            )
        }
        if (Form.message.isNotEmpty()) {
            ItemOuterSpacer()
            Text(
                text = Form.message,
                color = if (Form.failed) colors.error else colors.subText,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
        ItemOuterSpacer()

        ItemOuterTitle("同步")
        RoundedColumn {
            ItemSwitcher(
                state = Form.nowPlaying,
                onChange = {
                    Form.nowPlaying = it
                    Form.write("sync.nowPlaying", it)
                },
                text = "上报正在播放",
                sub = "把当前曲目与进度同步给 Navidrome",
            )
            ItemSwitcher(
                state = Form.scrobble,
                onChange = {
                    Form.scrobble = it
                    Form.write("sync.scrobble", it)
                },
                text = "上报播放记录",
                sub = "有效收听达到门槛后计一次播放",
            )
            ItemSwitcher(
                state = Form.playlists,
                onChange = {
                    Form.playlists = it
                    Form.write("sync.playlists", it)
                },
                text = "同步歌单",
                sub = "把 Navidrome 歌单写进椒盐歌单，并回传插件歌单的改动",
            )
            ItemSwitcher(
                state = Form.playCount,
                onChange = {
                    Form.playCount = it
                    Form.write("sync.playCount", it)
                },
                text = "导入播放次数",
                sub = "同步时把 Navidrome 的播放次数写进曲库",
            )
            ItemSwitcher(
                state = Form.covers,
                onChange = {
                    Form.covers = it
                    Form.write("sync.covers", it)
                },
                text = "下载封面",
                sub = "为专辑与艺术家生成宿主可读的封面",
            )
            ItemButton(onClick = { NavidromePlugin.syncNow() }, text = "立即同步曲库")
            ItemButton(onClick = { NavidromePlugin.showStatus() }, text = "查看同步状态")
        }
        ItemOuterSpacer()

        ItemOuterTitle("维护")
        RoundedColumn {
            ItemButton(onClick = { NavidromePlugin.disconnect() }, text = "断开并清除凭据")
            ItemButton(onClick = { NavidromePlugin.purgeLibrary() }, text = "撤销写入曲库的行")
            ItemButton(onClick = { NavidromePlugin.showLogPath() }, text = "查看日志位置")
        }
    }
}
