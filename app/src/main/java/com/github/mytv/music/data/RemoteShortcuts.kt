package com.github.mytv.music.data

import android.view.KeyEvent

/** 电视遥控器快捷指令能执行的动作。[id] 会写入本机设置，改名时不能改 id。 */
enum class RemoteShortcutAction(val id: String, val label: String) {
    PlayPause("play_pause", "播放 / 暂停"),
    OpenPlayer("open_player", "打开播放页"),
    PosterWall("poster_wall", "海报墙"),
    Exit("exit", "退出应用"),
    ;

    companion object {
        fun byId(id: String?): RemoteShortcutAction? = entries.firstOrNull { it.id == id?.trim() }
    }
}

/** 一条遥控器快捷指令：同一个 [keyCode] 的短按和长按各最多一条。 */
data class RemoteShortcut(
    val keyCode: Int,
    val longPress: Boolean,
    val action: RemoteShortcutAction,
)

/** 最多保留的快捷指令条数。 */
const val REMOTE_SHORTCUT_MAX = 12

/** 留给系统、导航和原有功能的按键：不能绑定成快捷指令。 */
internal val RESERVED_REMOTE_SHORTCUT_KEYS: Set<Int> = setOf(
    KeyEvent.KEYCODE_UNKNOWN,
    KeyEvent.KEYCODE_HOME,
    KeyEvent.KEYCODE_BACK,
    KeyEvent.KEYCODE_POWER,
    KeyEvent.KEYCODE_SLEEP,
    KeyEvent.KEYCODE_WAKEUP,
    KeyEvent.KEYCODE_VOLUME_UP,
    KeyEvent.KEYCODE_VOLUME_DOWN,
    KeyEvent.KEYCODE_VOLUME_MUTE,
    KeyEvent.KEYCODE_DPAD_UP,
    KeyEvent.KEYCODE_DPAD_DOWN,
    KeyEvent.KEYCODE_DPAD_LEFT,
    KeyEvent.KEYCODE_DPAD_RIGHT,
    KeyEvent.KEYCODE_DPAD_CENTER,
    KeyEvent.KEYCODE_ENTER,
    KeyEvent.KEYCODE_NUMPAD_ENTER,
    KeyEvent.KEYCODE_ESCAPE,
    KeyEvent.KEYCODE_TAB,
    KeyEvent.KEYCODE_APP_SWITCH,
    KeyEvent.KEYCODE_ASSIST,
    KeyEvent.KEYCODE_VOICE_ASSIST,
    KeyEvent.KEYCODE_CALL,
    KeyEvent.KEYCODE_ENDCALL,
    KeyEvent.KEYCODE_HEADSETHOOK,
)

/** 这个键能不能被绑定成遥控器快捷指令。 */
fun isBindableRemoteShortcutKey(keyCode: Int): Boolean = keyCode !in RESERVED_REMOTE_SHORTCUT_KEYS


/**
 * DataStore 里的 `remote_shortcuts` 键编解码：逗号分隔的 `keyCode:short|long:actionId`。
 * 空串表示没有快捷指令；认不出来的项直接丢弃，同键同方式只保留后写进去的那条。
 */
object RemoteShortcutCodec {
    fun parse(raw: String?): List<RemoteShortcut> {
        if (raw.isNullOrBlank()) return emptyList()
        val parsed = raw.split(',').mapNotNull { part ->
            val fields = part.split(':')
            if (fields.size != 3) return@mapNotNull null
            val keyCode = fields[0].trim().toIntOrNull() ?: return@mapNotNull null
            val longPress = when (fields[1].trim()) {
                "short" -> false
                "long" -> true
                else -> return@mapNotNull null
            }
            val action = RemoteShortcutAction.byId(fields[2]) ?: return@mapNotNull null
            if (!isBindableRemoteShortcutKey(keyCode)) return@mapNotNull null
            RemoteShortcut(keyCode, longPress, action)
        }
        return normalize(parsed)
    }

    fun format(shortcuts: List<RemoteShortcut>): String =
        normalize(shortcuts).joinToString(",") { shortcut ->
            "${shortcut.keyCode}:${if (shortcut.longPress) "long" else "short"}:${shortcut.action.id}"
        }

    /** 丢掉不能绑定的键、同键同方式后写的覆盖先写的，按按键、短按在前排序，最多 [REMOTE_SHORTCUT_MAX] 条。 */
    fun normalize(shortcuts: List<RemoteShortcut>): List<RemoteShortcut> {
        val byTrigger = LinkedHashMap<Pair<Int, Boolean>, RemoteShortcut>()
        shortcuts.forEach { shortcut ->
            if (isBindableRemoteShortcutKey(shortcut.keyCode)) {
                byTrigger[shortcut.keyCode to shortcut.longPress] = shortcut
            }
        }
        return byTrigger.values.sortedWith(compareBy({ it.keyCode }, { it.longPress })).take(REMOTE_SHORTCUT_MAX)
    }
}
