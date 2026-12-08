package com.szc.learning.music.ui.common

import android.app.Activity
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.PopupWindow
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.szc.learning.R
import com.szc.learning.databinding.ItemPlayOptionBinding
import com.szc.learning.music.player.PlayMode
import com.szc.learning.music.ui.MusicViewModel
import com.szc.learning.music.ui.widget.dp
import com.szc.learning.ui.theme.themeColor

/**
 * 播放方式的图标与文案。
 *
 * 放在 UI 层而不是 PlayMode 里：player 包不引 R，
 * 否则以后写 JVM 单测会被资源表拖住。
 */
@get:DrawableRes
val PlayMode.iconRes: Int
    get() = when (this) {
        PlayMode.SEQUENCE -> R.drawable.ic_sequence
        PlayMode.REPEAT_ALL -> R.drawable.ic_repeat
        PlayMode.REPEAT_ONE -> R.drawable.ic_repeat_one
        PlayMode.SHUFFLE -> R.drawable.ic_shuffle
        PlayMode.RECOMMEND -> R.drawable.ic_recommend
    }

@get:StringRes
val PlayMode.labelRes: Int
    get() = when (this) {
        PlayMode.SEQUENCE -> R.string.player_mode_sequence
        PlayMode.REPEAT_ALL -> R.string.player_mode_repeat_all
        PlayMode.REPEAT_ONE -> R.string.player_mode_repeat_one
        PlayMode.SHUFFLE -> R.string.player_mode_shuffle
        PlayMode.RECOMMEND -> R.string.player_mode_recommend
    }

/**
 * 长按播放方式按钮：在按钮上方展开一列所有播放方式，当前模式带勾选。
 *
 * 用 PopupWindow 而不是 PopupMenu：列表要带图标、当前项高亮，还要贴着屏幕底部
 * 的按钮向上展开。位置自己算一次，右对齐到按钮，靠近屏幕边缘时留出安全边距。
 *
 * @param onPicked 选完之后的通知（页面各自决定提示抬多高），切换本身已经在这里做掉。
 */
fun showPlayModePopup(
    activity: Activity,
    anchor: View,
    viewModel: MusicViewModel,
    onPicked: (PlayMode) -> Unit,
) {
    val current = viewModel.playerState.value.playMode
    val accent = activity.themeColor(R.attr.auAccent)
    val ink = activity.themeColor(R.attr.auInk)
    val pad = activity.dp(POPUP_PAD_DP).toInt()

    val content = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(pad, pad, pad, pad)
    }
    // rows 先建，popup 之后才存在；点击回调里用 lateinit 引用
    lateinit var popup: PopupWindow

    PlayMode.entries.forEach { mode ->
        val row = ItemPlayOptionBinding.inflate(activity.layoutInflater, content, false)
        val selected = mode == current
        row.optionIcon.visibility = View.VISIBLE
        row.optionIcon.setImageResource(mode.iconRes)
        row.optionIcon.imageTintList = ColorStateList.valueOf(if (selected) accent else ink)
        row.optionTitle.text = activity.getString(mode.labelRes)
        row.optionTitle.setTextColor(if (selected) accent else ink)
        row.optionCheck.visibility = if (selected) View.VISIBLE else View.INVISIBLE
        row.optionCheck.imageTintList = ColorStateList.valueOf(accent)
        row.root.contentDescription = activity.getString(mode.labelRes)
        row.root.setOnClickListener {
            popup.dismiss()
            viewModel.setPlayMode(mode)
            onPicked(mode)
        }
        content.addView(row.root)
    }

    val width = activity.dp(POPUP_WIDTH_DP).toInt()
    content.measure(
        View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
    )
    val height = content.measuredHeight
    popup = PopupWindow(content, width, height, true).apply {
        setBackgroundDrawable(activity.getDrawable(R.drawable.bg_dialog))
        elevation = activity.dp(POPUP_ELEVATION_DP)
        isOutsideTouchable = true
    }

    val location = IntArray(2)
    anchor.getLocationOnScreen(location)
    val margin = activity.dp(POPUP_MARGIN_DP).toInt()
    val x = (location[0] + anchor.width - width).coerceAtLeast(margin)
    val y = (location[1] - height - margin).coerceAtLeast(margin)
    popup.showAtLocation(anchor, Gravity.NO_GRAVITY, x, y)
}

private const val POPUP_WIDTH_DP = 212f
private const val POPUP_PAD_DP = 8f
private const val POPUP_MARGIN_DP = 8f
private const val POPUP_ELEVATION_DP = 12f
