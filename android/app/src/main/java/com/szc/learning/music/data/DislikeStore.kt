package com.szc.learning.music.data

import android.content.Context
import com.szc.learning.core.common.music.MusicTrack
import java.util.Locale

/**
 * 「不喜欢」。
 *
 * 只记「这一首不想要」，**不封歌手**：没有音频特征、也没有曲风标签，
 * 按歌手连坐会把整批候选一起删掉，候选池很容易被踩空，最后推荐页只剩空态。
 * 被踩过的曲子不再出现在推荐 / 刷歌流里，其余照常推荐。
 *
 * 只影响推荐和刷歌流，不碰本机曲库、歌单和收藏。
 */
class DislikeStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun dislike(track: MusicTrack) {
        val keys = prefs.getStringSet(KEY_TRACKS, emptySet()).orEmpty().toMutableSet()
        keys += track.key
        keys += titleKey(track)
        prefs.edit().putStringSet(KEY_TRACKS, keys).apply()
    }

    /** 这首歌（或同名同歌手的别的音源版本）不该再推荐。 */
    fun isBlocked(track: MusicTrack): Boolean {
        val keys = prefs.getStringSet(KEY_TRACKS, emptySet()).orEmpty()
        return track.key in keys || titleKey(track) in keys
    }

    private fun titleKey(track: MusicTrack): String =
        "t:" + track.title.lowercase(Locale.ROOT).trim() + "|" + mainArtist(track.artist)

    private fun mainArtist(artist: String): String =
        artist.split('/', '、', ',', '，', '&')
            .firstOrNull { it.isNotBlank() }
            ?.trim()
            ?.lowercase(Locale.ROOT)
            .orEmpty()

    private companion object {
        const val PREFS = "aurora_dislike"
        const val KEY_TRACKS = "tracks"
    }
}
