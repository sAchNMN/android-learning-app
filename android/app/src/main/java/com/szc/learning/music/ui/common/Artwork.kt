package com.szc.learning.music.ui.common

import android.graphics.drawable.Drawable
import android.widget.ImageView
import androidx.core.content.ContextCompat
import coil.dispose
import coil.load
import com.szc.learning.R
import com.szc.learning.core.common.music.MusicTrack
import java.util.WeakHashMap

/**
 * 每个 ImageView 当前捆绑的封面 token（artUri，或占位图的档位）。
 *
 * 列表复用重绑、收藏状态刷新都会重复走到 [bindArt]；同一个 View 已经是同一张图时
 * 再 `load()` 会取消并重启请求、重播一次 crossfade —— 既浪费也容易闪。
 * 命中就直接跳过；View 被回收后弱引用自然清掉。
 */
private val boundArt = WeakHashMap<ImageView, String>()

/** 背景封面单独记一份 token：它的尺寸/透明度跟封面不同。 */
private val boundBackdrop = WeakHashMap<ImageView, String>()

/**
 * 占位图分三档，同一张设计（[docs/brand/cover-placeholder.svg]）导出：
 *
 * - ≤256px：列表行、队列、下载、迷你播放器、头像，用 256 位图；
 * - ≤640px：歌单卡、详情页封面，用 640 位图；
 * - 更大：播放页 / 沉浸页大封面，用矢量（[R.drawable.cover_placeholder_vector]）。
 *
 * 小图标用位图：列表一屏十几张、迷你封面还在旋转，位图只是一次纹理贴图，
 * 矢量则要每帧重放十几条路径。大封面一屏最多一两张且是静态的，用矢量
 * 既不会糊、也省掉 1024 位图的 4MB 内存。
 */
private fun placeholderRes(sizePx: Int): Int = when {
    sizePx <= 256 -> R.drawable.cover_placeholder_small
    sizePx <= 640 -> R.drawable.cover_placeholder_medium
    else -> R.drawable.cover_placeholder_vector
}

/**
 * 封面加载。
 *
 * 本地封面是 `content://media/external/audio/albumart/{albumId}`，
 * 云端是 http 地址 —— Coil 两边都能吃，所以这里不需要分叉。
 *
 * 真正要做的是**兜底**：没有封面（或封面加载失败）时贴一张设计好的占位图
 * （见 [placeholderRes]），而不是留白或纯色方块 —— 列表里一排空白是
 * 廉价感最大的来源。占位图是全曲库共用的静态图，不参与每首歌的哈希配色。
 *
 * 圆角交给 ShapeableImageView 自己裁，不再叠一层 transformation，
 * 免得两处圆角半径对不上，看起来像"圆角里还有一层圆角"。
 */
fun ImageView.bindArt(track: MusicTrack, sizePx: Int = 320) {
    // 已经量过就用真实宽度：调用方传的 sizePx 都是估的，普遍偏大（列表行 48dp 却画 220px），
    // 白白多占 2~3 倍显存和绘制时间。还没量到时才退回调用方的估值。
    val art = track.artUri
    val placeholder = placeholderRes(sizePx)
    // 同一张占位图 + 同一档分辨率才复用，换档位要重新贴
    val token = art ?: "placeholder:$placeholder"
    if (boundArt[this] == token) return
    boundArt[this] = token
    val fallback: Drawable? = ContextCompat.getDrawable(context, placeholder)
    if (art.isNullOrBlank()) {
        // 上一张封面可能还在请求中：先取消，否则它稍后返回会盖掉占位图
        dispose()
        setImageDrawable(fallback)
        return
    }
    load(art) {
        placeholder(fallback)
        error(fallback)
        fallback(fallback)
        crossfade(180)
    }
}

/**
 * 背景专用封面：只要一张很小的图，放大铺满。
 *
 * 不能直接用 [bindArt] —— 它会拿 View 的实测宽度当请求尺寸，而背景 View 是全屏的，
 * 等于请求一张 1080px 的图。背景要的是「160px 放大」这种自带柔化的效果：
 * 小图由 GPU 双线性放大，天然就是一坨柔光，低版本和高版本看起来一模一样，
 * 也不再需要 RenderEffect 去对 1400px 大图做 GPU 模糊（那是播放页最贵的一笔）。
 *
 * [alpha] 故意压得很低：背景只是给渐变垫一层「这歌的质感」，颜色由渐变层主导。
 */
fun ImageView.bindBackdropArt(track: MusicTrack, sizePx: Int = 160, alpha: Float = 0.35f) {
    this.alpha = alpha
    val art = track.artUri
    val token = art ?: "fallback:${track.key}"
    if (boundBackdrop[this] == token) return
    boundBackdrop[this] = token
    val fallback: Drawable = CoverArtDrawable(track.key)
    if (art.isNullOrBlank()) {
        setImageDrawable(fallback)
        return
    }
    load(art) {
        // 显式给尺寸，绕开 bindArt 里「按 View 宽度」那一套
        size(sizePx)
        placeholder(fallback)
        error(fallback)
        fallback(fallback)
        crossfade(220)
    }
}
