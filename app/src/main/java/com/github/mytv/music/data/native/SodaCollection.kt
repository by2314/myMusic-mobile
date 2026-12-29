package com.github.mytv.music.data.native

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 汽水收藏（「我喜欢的音乐」、收藏的歌单），逐条对齐 libresoda `collection.rs`（AGPL-3.0，见 THIRD_PARTY_NOTICES.md）。
 * 请求体形状（实测自官方客户端 `collect.ts`）：
 * `{ "scene": "", "media": [{ "type": "track", "id": "7501674235158431760" }] }`；取消收藏时没有 `scene`。
 */
internal object SodaCollection {
    const val COLLECT_MEDIA_PATH = "/luna/pc/me/collection/media"
    const val UNCOLLECT_MEDIA_PATH = "/luna/pc/me/collection/media/delete"
    const val COLLECT_PLAYLIST_PATH = "/luna/pc/me/collection/playlist"

    /** 收藏单曲：带 `scene`（客户端固定传空串）。 */
    fun collectMediaBody(ids: List<String>): String = buildJsonObject {
        put("scene", "")
        put("media", mediaArray(ids))
    }.toString()

    /** 取消收藏单曲：没有 `scene`。 */
    fun uncollectMediaBody(ids: List<String>): String = buildJsonObject {
        put("media", mediaArray(ids))
    }.toString()

    private fun mediaArray(ids: List<String>): JsonArray = buildJsonArray {
        ids.forEach { raw ->
            val id = raw.trim()
            if (id.isEmpty()) return@forEach
            add(buildJsonObject {
                put("id", id)
                put("type", "track")
            })
        }
    }

    /** 歌单的收藏与取消收藏都只是 id 数组，字段名不同。 */
    fun idsBody(field: String, ids: List<String>): String = buildJsonObject {
        put(field, buildJsonArray {
            ids.forEach { raw ->
                val id = raw.trim()
                if (id.isNotEmpty()) add(kotlinx.serialization.json.JsonPrimitive(id))
            }
        })
    }.toString()

    fun cleanIds(ids: List<String>): List<String> =
        ids.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
}
