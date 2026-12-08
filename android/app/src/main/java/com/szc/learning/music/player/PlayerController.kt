package com.szc.learning.music.player

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.szc.learning.core.common.music.MusicTrack
import com.szc.learning.core.common.music.TrackSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 播放器的应用级门面。
 *
 * 它是 UI 与 media3 之间唯一的接触面：
 * - UI 只订阅 [state]，不直接碰 MediaController
 * - 连接是异步的，未连上时所有操作静默忽略，UI 不会崩
 * - 位置不是事件驱动的，所以自己起一个 350ms 的轮询（暂停时降到 800ms 省电）
 *
 * 注意：不要在这里持有 Activity 的 Context，否则播放活着而页面已销毁时就是内存泄漏。
 */
class PlayerController(context: Context, private val scope: CoroutineScope) {

    private val appContext: Context = context.applicationContext

    /**
     * 播放器的连接。
     *
     * 不在构造时就连：冷启动时播放器本来就是空队列，先让首帧出来再连服务。
     * 连接完成前的命令先排进 [pendingCommands]，连上后按顺序补发 —— 否则用户
     * 在首帧那一下点「播放」会被静默丢掉。
     */
    private var controllerFuture: com.google.common.util.concurrent.ListenableFuture<MediaController>? = null
    private val pendingCommands = ArrayDeque<(MediaController) -> Unit>()

    /** 位置轮询只允许一份：重连会再走一次连接回调，多份 ticker 会抢着写同一个进度。 */
    private var tickerJob: Job? = null

    /** 断线重连：已经试了几次、这一轮的等待协程。主线程访问，不加锁。 */
    private var reconnectAttempt = 0
    private var reconnectJob: Job? = null

    private val _state = MutableStateFlow(PlayerUiState())
    val state: StateFlow<PlayerUiState> = _state.asStateFlow()

    private val _queue = MutableStateFlow<List<MusicTrack>>(emptyList())
    val queue: StateFlow<List<MusicTrack>> = _queue.asStateFlow()

    /**
     * 播放进度，独立于 [state]。
     *
     * 拆出来的原因：进度是唯一每 350ms 变一次的量。混在 [PlayerUiState] 里，
     * 每次 tick 都会换掉整份状态对象，所有订阅者都要跑一遍 render ——
     * 包括 `setImageResource`、`contentDescription`、文字重设这些跟进度无关的活。
     * 现在 tick 只写这里，UI 用第二个 collector 只刷进度相关控件。
     *
     * [PlayerUiState.positionMs] 仍然保留，但只在 seek / 切歌 / 暂停等**离散事件**时更新。
     */
    private val _position = MutableStateFlow(0L)
    val position: StateFlow<Long> = _position.asStateFlow()

    /** 定时关闭的结束时刻（elapsedRealtime 基准）。null = 没设定时。 */
    private val _sleepTimerEndAt = MutableStateFlow<Long?>(null)
    val sleepTimerEndAt: StateFlow<Long?> = _sleepTimerEndAt.asStateFlow()

    /** 「播完当前歌曲就停」：没有结束时刻可以倒计时，只能单独记一位。 */
    private val _sleepAtEndOfTrack = MutableStateFlow(false)
    val sleepAtEndOfTrack: StateFlow<Boolean> = _sleepAtEndOfTrack.asStateFlow()

    @Volatile
    private var controller: MediaController? = null

    /** 一起听的纠偏速度正在生效：此时 [publish] 不能把微调值写进 UI 状态。 */
    @Volatile
    private var syncSpeedActive = false

    private val listener = object : Player.Listener {
        /**
         * 只在**离散事件**刷新位置。
         *
         * 播放中位置一直在走，以前每次 onEvents 都重读 currentPosition，
         * 于是只要事件带了 isLoading / tracks / metadata 之类与 UI 无关的变化，
         * 整份状态就不相等、重新发给迷你条和所有存活页。连续推进交给 ticker。
         */
        override fun onEvents(player: Player, events: Player.Events) {
            val refreshPosition = events.containsAny(
                Player.EVENT_POSITION_DISCONTINUITY,
                Player.EVENT_MEDIA_ITEM_TRANSITION,
                Player.EVENT_IS_PLAYING_CHANGED,
                Player.EVENT_PLAYBACK_STATE_CHANGED,
                Player.EVENT_TIMELINE_CHANGED,
            )
            publish(player, refreshPosition)
        }
    }

    /**
     * 断连回调。
     *
     * 只在 media3 判定连接真的没了时触发：播放服务被系统回收、进程被清理工具掐掉、
     * binder 死亡。**回调之后这个 controller 就作废了**（media3 内部会 release 它），
     * 所以这里只清引用、收状态、安排重连，不再对它下任何命令。
     */
    private val controllerListener = object : MediaController.Listener {
        override fun onDisconnected(controller: MediaController) {
            onControllerDisconnected(controller)
        }
    }

    /**
     * 连接播放服务。由 `LearningApp` 在首个页面启动后调用；[whenConnected] 也会兜底调用。
     * 重复调用无副作用。
     */
    fun connect() {
        if (controllerFuture != null) return
        reconnectJob?.cancel()
        reconnectJob = null
        val future = MediaController.Builder(
            appContext,
            SessionToken(
                appContext,
                ComponentName(appContext, PlaybackService::class.java),
            ),
        )
            .setListener(controllerListener)
            .buildAsync()
        controllerFuture = future
        future.addListener(
            {
                val connected = runCatching { future.get() }.getOrNull()
                if (connected == null) {
                    // 连不上（服务没起来 / 被系统拒绝）：必须把 future 清空。
                    // 留着非空值的话，之后每次 connect() 都会在第一行 return，
                    // 播放器就永久失联，只剩界面在原地动。
                    controllerFuture = null
                    MediaController.releaseFuture(future)
                    scheduleReconnect()
                    return@addListener
                }
                controller = connected
                connected.addListener(listener)
                // 重连后把播放方式/倍速写回去：Service 重启等于一台全新的 ExoPlayer，
                // 循环、随机、倍速全回到默认值，界面上的选择会和实际行为对不上
                restoreSelectableState(connected)
                reconnectAttempt = 0
                publish(connected)
                startPositionTicker()
                // 连接期间积压的命令按原顺序补发
                while (pendingCommands.isNotEmpty()) {
                    pendingCommands.removeFirst().invoke(connected)
                }
            },
            ContextCompat.getMainExecutor(appContext),
        )
    }

    /** 已连接就立即执行；否则先排队，等 [connect] 完成后再执行。 */
    private fun whenConnected(command: (MediaController) -> Unit) {
        val current = controller
        if (current != null) {
            command(current)
            return
        }
        connect()
        pendingCommands.addLast(command)
    }

    /**
     * 断连后的收尾。
     *
     * 最关键的是把 [state] 收住：MediaController 断开后所有 getter 都只是读断开前的
     * 缓存快照，`isPlaying` 会一直返回 true、`currentPosition` 也不再前进。不收这一帧，
     * 界面就会永远停在最后一刻 —— 转圈的都是进度条，按钮却还是「暂停」。
     */
    private fun onControllerDisconnected(disconnected: MediaController) {
        // 重连之后旧实例也可能回调一次，只认当前这一个
        if (controller !== disconnected) return
        controller = null
        controllerFuture = null
        // 断开前排队的命令是给旧连接点的播放/切歌，补发到新连接上等于用户没点过也突然响
        pendingCommands.clear()
        _state.value = _state.value.copy(isPlaying = false)
        scheduleReconnect()
    }

    /**
     * 退避重连。1s → 2s → 4s，连上或次数用完就停。
     *
     * 不无限重试：服务被系统连续拒绝（省电白名单、权限被收回）时反复拉起只会更耗电。
     * 重试期间用户点任何播放控件都会走 [whenConnected] → [connect]，等于手动重连。
     */
    private fun scheduleReconnect() {
        if (reconnectJob?.isActive == true) return
        if (reconnectAttempt >= MAX_RECONNECT_ATTEMPTS) {
            // 彻底连不上了：排队的命令再留着也没意义，下次连上时补发等于"凭空开始播放"
            pendingCommands.clear()
            return
        }
        val waitMs = RECONNECT_BASE_MS shl reconnectAttempt
        reconnectAttempt++
        reconnectJob = scope.launch {
            delay(waitMs)
            reconnectJob = null
            connect()
        }
    }

    /**
     * 把用户选过的播放方式、倍速写回连接。
     *
     * 顺序沿用 [applyMode] 的约定（先关随机再改循环）。倍速不动一起听的微调值：
     * 同步期间 speed 字段记的是用户设定，不是当前实际速度。
     */
    private fun restoreSelectableState(player: Player) {
        val known = _state.value
        if (known.track == null) {
            // 冷启动默认列表循环：顺序播放播完就停，容易被当成"播放器坏了"
            player.repeatMode = Player.REPEAT_MODE_ALL
            return
        }
        player.applyMode(known.repeatMode, shuffle = known.shuffle)
        if (!syncSpeedActive && known.speed != player.playbackParameters.speed) {
            player.setPlaybackSpeed(known.speed)
        }
    }

    // ---------------------------------------------------------------- 播放控制

    /** 整队播放：列表页点某一行时，把整个列表作为队列塞进去，而不是只播一首。 */
    fun play(tracks: List<MusicTrack>, startIndex: Int = 0) {
        if (tracks.isEmpty()) return
        _queue.value = tracks
        val index = startIndex.coerceIn(0, tracks.lastIndex)
        whenConnected { current ->
            current.setMediaItems(tracks.map { TrackMediaItem.toMediaItem(it) }, index, 0L)
            current.prepare()
            current.play()
        }
    }

    fun toggle() = whenConnected { current ->
        if (current.isPlaying) {
            current.pause()
        } else {
            if (current.playbackState == Player.STATE_IDLE) current.prepare()
            current.play()
        }
    }

    /**
     * 把队列对齐成 [tracks]（刷歌流专用）。
     *
     * 两种情况：
     * - 队列里出现了**不属于这批**的曲目（用户点了收藏、歌单、搜索结果）→ 直接放弃，
     *   别往他的队列里塞推荐流；
     * - 队列是这批的子序列 → 按位置补差，缺哪首插哪首。
     *
     * 补差而不是重设，是为了不打断正在播的那首；也顺手解决了「先滑过的曲目
     * 后面才解析完地址」这种顺序错位：它会被插回它该在的位置，而不是被追加到末尾。
     */
    fun syncQueue(tracks: List<MusicTrack>) {
        val current = controller ?: return
        val existing = _queue.value
        if (existing.isEmpty() || tracks.isEmpty()) return
        if (existing.size == tracks.size && existing.indices.all { existing[it].key == tracks[it].key }) {
            return
        }
        // 队列里有这批之外的曲目：这不是刷歌流的队列，不碰。
        // 用 HashSet 判断成员关系：原来是 tracks.none { ... } 的两两比对，千首队列是 O(n·m)。
        val incoming = HashSet<String>(tracks.size * 2)
        for (track in tracks) incoming += track.key
        if (existing.any { it.key !in incoming }) return

        var cursor = 0
        tracks.forEachIndexed { index, track ->
            if (cursor < existing.size && existing[cursor].key == track.key) {
                cursor++
            } else {
                current.addMediaItems(index, listOf(TrackMediaItem.toMediaItem(track)))
            }
        }
        _queue.value = tracks
    }

    fun next() = whenConnected { it.seekToNextMediaItem() }

    /**
     * 追加到队列末尾，不动正在播的那首、也不改变播放状态。
     *
     * 返回 false 表示这首已经在队列里 —— 重复点「加入播放列表」不该出现两行一样的歌，
     * 也不能靠调用方去比对，跨进程读队列是异步的（这一帧读到的还是旧队列）。
     */
    fun appendToQueue(track: MusicTrack): Boolean {
        if (_queue.value.any { it.key == track.key }) return false
        // 复制现有列表：_queue 是 StateFlow 的旧值，直接 add 会改到同一份快照上
        _queue.value = _queue.value + track
        whenConnected { current ->
            // 队列还是空的时候不能只 add：播放器没有当前项，加进去也不会被当成第一首。
            // 这里只 setMediaItem 不 prepare —— 用户是「加入列表」不是「现在播放」，
            // 真点播放时 toggle() 会自己补 prepare。
            if (current.mediaItemCount == 0) {
                current.setMediaItem(TrackMediaItem.toMediaItem(track))
            } else {
                current.addMediaItem(TrackMediaItem.toMediaItem(track))
            }
        }
        return true
    }

    /**
     * 插到当前曲**后面**并立刻播放，其余队列保持原顺序。
     *
     * 用户正在听自己的歌单，从搜索页点一首，预期是「这首放完接着听原来的」，
     * 不是把歌单清掉。已经在队列里的就直接跳过去，不插重复项。
     */
    fun playInserted(track: MusicTrack): Boolean {
        val list = _queue.value
        val existing = list.indexOfFirst { it.key == track.key }
        if (existing >= 0) {
            whenConnected { current ->
                current.seekToDefaultPosition(existing)
                current.prepare()
                current.play()
            }
            return true
        }
        if (list.isEmpty()) return false

        val current = controller ?: return false
        val playing = current.currentMediaItemIndex
        val insertAt = if (playing in list.indices) playing + 1 else list.size
        current.addMediaItem(insertAt, TrackMediaItem.toMediaItem(track))
        current.seekToDefaultPosition(insertAt)
        current.prepare()
        current.play()
        _queue.value = list.toMutableList().apply { add(insertAt, track) }
        return true
    }

    /**
     * 从「还没播到」的部分移除命中的曲目。已播过的和正在播的不动 ——
     * 移除正在播的会打断播放，移除已播的会让「上一首」错位。
     */
    fun removeUpcoming(shouldRemove: (MusicTrack) -> Boolean) {
        val current = controller ?: return
        val queue = _queue.value
        val playing = current.currentMediaItemIndex
        // 先算出命中集合，再合并成连续区间从后往前删：
        // 逐条 removeMediaItem 每条都是一次跨进程命令 + 一次整队快照。
        val removed = HashSet<Int>()
        var changed = false
        for (index in queue.indices) {
            if (index <= playing) continue
            if (shouldRemove(queue[index])) {
                removed += index
                changed = true
            }
        }
        if (!changed) return
        // 合并成连续区间，从后往前删：往前删会让后面的索引整体前移
        for (range in QueueEdit.ranges(removed).asReversed()) {
            current.removeMediaItems(range.first, range.last + 1)
        }
        _queue.value = queue.filterIndexed { index, _ -> index !in removed }
    }

    /*
     * ========================================================================
     * 队列编辑
     * ========================================================================
     * 三条限制写在方法里，UI 不用重复判断：
     * 1) 不动正在播的那一首 —— 移除它会让音乐当场停掉，用户以为是 bug；
     * 2) 索引以 [_queue] 为准，它和 media3 的时间线是同一份顺序；
     * 3) 先算再改：media3 的 index 在删除后会整体前移，边删边读会删错歌。
     *
     * 命令发给跨进程的 MediaController，回执要等 onEvents；所以这里直接改
     * [_queue] 并返回新值，不回头读 state（会读到上一帧）。
     */

    /**
     * 队列内换位置。长按拖动排序用。
     *
     * `moveMediaItem` 的 to 是**移动前**的目标索引，和 UI 列表里"拖到第几行"
     * 一致；所以本地 [_queue] 用同样的语义重排，两边不会错位。
     */
    fun moveItem(from: Int, to: Int): Boolean {
        val current = controller ?: return false
        val list = _queue.value
        if (from !in list.indices || to !in list.indices || from == to) return false
        current.moveMediaItem(from, to)
        _queue.value = list.toMutableList().apply { add(to, removeAt(from)) }
        return true
    }

    /** 从队列移除一首。正在播的那首拒绝移除，返回 false 让 UI 把行还原。 */
    fun removeItem(index: Int): Boolean {
        val current = controller ?: return false
        val list = _queue.value
        if (index !in list.indices) return false
        if (index == current.currentMediaItemIndex) return false
        current.removeMediaItem(index)
        _queue.value = list.toMutableList().apply { removeAt(index) }
        return true
    }

    /**
     * 清空**整个**队列，连正在播的那首一起删掉，播放停止。
     *
     * 早期版本保留当前曲，理由是"删了它音乐会当场停"。但队列只剩一首时
     * 清空按钮永远是灰的，用户没法把队列真的清干净 —— 语义上也不对，
     * 「清空」就该是 0 首。现在按用户预期来：停播、时间线清空、
     * 播放页落到空态，点新歌即重新起播。
     *
     * 一次 `clearMediaItems` 而不是逐条删：千首队列逐条删是 2000 次跨进程命令。
     */
    fun clearQueue(): Int {
        val current = controller ?: return 0
        val count = current.mediaItemCount
        if (count == 0) return 0
        // 先 stop 再清时间线：不清停止态的话，AudioFocus 和通知要等下一次
        // 播放状态回调才释放，中间会留一个"停在半空"的播放器
        current.stop()
        current.clearMediaItems()
        _queue.value = emptyList()
        // 进度归零：否则空态下迷你播放器/进度条还挂着上一首的秒数
        _position.value = 0L
        return count
    }

    /**
     * 推荐续流的兜底：队列变长时播放器可能已经停在 ENDED，加 MediaItem 不会自动起播。
     *
     * 正常路径下追加发生在最后一首还在播的时候（hasNext 已经为 false），
     * 新歌入队后 ExoPlayer 自然往下走；这个方法只处理"已经停了"的那一帧。
     */
    fun resumeIfEnded() = whenConnected { current ->
        if (current.playbackState != Player.STATE_ENDED) return@whenConnected
        when {
            current.hasNextMediaItem() -> current.seekToNextMediaItem()
            current.mediaItemCount > 0 -> current.seekToDefaultPosition(0)
            else -> return@whenConnected
        }
        current.prepare()
        current.play()
    }

    /** 播放超过 3 秒时，"上一首"按 iOS 习惯回到本曲开头，而不是真的切上一首。 */
    fun previous() = whenConnected { current ->
        if (current.currentPosition > RESTART_THRESHOLD_MS) {
            current.seekTo(0L)
        } else {
            current.seekToPreviousMediaItem()
        }
    }

    fun seekTo(positionMs: Long) {
        val target = positionMs.coerceAtLeast(0L)
        whenConnected { it.seekTo(target) }
        // 指尖离开进度条那一刻就要看到新位置，不能等下一个 tick
        _position.value = target
    }

    /** 音量走播放器而不是 AudioManager：后者会改动系统全局音量，退出去还得还原。 */
    fun setVolume(volume: Float) {
        val target = volume.coerceIn(0f, 1f)
        whenConnected { it.volume = target }
    }

    // ---------------------------------------------------------------- 一起听

    /**
     * 一起听专用：单曲入队并定位到 [positionMs] 准备好，但**不起播**。
     *
     * 拆成 prepare / start 两步是为了"预定起播"：远端换歌时各端先各自准备，
     * 到约定时刻一起响。直接 `play()` 的话，谁先准备好谁先响，
     * 网络快的那台已经唱了两秒，另一台才刚开始 —— 这就是普通"同步播放"常见的错位。
     *
     * 队列被整个替换成单曲：一起听的语义是"大家听同一首"，
     * 各端维护自己的推荐队列没有意义，反而会在切歌时产生两条不同的时间线。
     */
    fun prepareSingle(track: MusicTrack, positionMs: Long) {
        _queue.value = listOf(track)
        val start = positionMs.coerceAtLeast(0L)
        whenConnected { current ->
            current.setMediaItem(TrackMediaItem.toMediaItem(track), start)
            current.prepare()
        }
        _position.value = start
    }

    /** 配合 [prepareSingle]：到点统一起播。 */
    fun startNow() = whenConnected { it.play() }

    /** 远端下达的暂停。与 [toggle] 分开是因为它不该再触发一次"用户操作"回传。 */
    fun pauseQuiet() = whenConnected { it.pause() }

    /** 真实播放位置。ticker 的 [_position] 有 350ms 粒度，纠偏要看精确值。 */
    fun positionNow(): Long = controller?.currentPosition?.coerceAtLeast(0L) ?: 0L

    fun isPlayingNow(): Boolean = controller?.isPlaying == true

    /**
     * 纠正漂移用的速度微调（±4% 量级）。
     *
     * 不写进 [_state.speed]：那个字段是给用户看的"倍速"，同步期间应该一直是 1.0x。
     * 让它显示 1.04x 的话，用户打开倍速菜单会看到一串莫名其妙的小数，
     * 而且退出一起听后还可能残留。
     */
    fun applySyncSpeed(speed: Float) {
        val current = controller ?: return
        val target = speed.coerceIn(MIN_SYNC_SPEED, MAX_SYNC_SPEED)
        if (kotlin.math.abs(current.playbackParameters.speed - target) < 0.001f) return
        syncSpeedActive = true
        current.setPlaybackSpeed(target)
    }

    /** 退出同步时把速度还原成用户设定的倍速。 */
    fun restoreSpeed() {
        if (!syncSpeedActive) return
        syncSpeedActive = false
        controller?.setPlaybackSpeed(_state.value.speed)
    }

    // ---------------------------------------------------------------- AB 循环

    /**
     * AB 段循环。
     *
     * 只在 [startPositionTicker] 里判一次「越过 B 点就回 A」，不额外起协程：
     * ticker 本来就是 350ms 一跳，循环的粒度跟着它走，精度对练琴/听播客足够。
     *
     * 循环状态**不进 [_state]**：它不属于播放器状态（Service 不知道这回事），
     * 只是 UI 侧的一个播放习惯。放进去会和「远端快照」的合并逻辑纠缠。
     */
    private val _loopRange = MutableStateFlow<LoopRange?>(null)
    val loopRange: StateFlow<LoopRange?> = _loopRange.asStateFlow()

    /** 只设了 A 还没设 B 的中间态，用来给 UI 显示「再点一次设 B」。 */
    private val _loopDraft = MutableStateFlow<Long?>(null)
    val loopDraft: StateFlow<Long?> = _loopDraft.asStateFlow()

    /** 把当前位置记为 A。重设 A 会作废已有的区间 —— 用户显然想重新圈一段。 */
    fun markLoopStart(positionMs: Long = positionNow()) {
        _loopRange.value = null
        _loopDraft.value = positionMs.coerceAtLeast(0L)
    }

    /**
     * 把当前位置记为 B 并开始循环。
     *
     * B 必须落在 A 之后才接受；返回 false 表示这次点击没生效（A 还没设，或 B 在 A 之前）。
     */
    fun markLoopEnd(positionMs: Long = positionNow()): Boolean {
        val start = _loopDraft.value ?: return false
        if (positionMs <= start + MIN_LOOP_MS) return false
        _loopRange.value = LoopRange(start, positionMs)
        _loopDraft.value = null
        return true
    }

    fun clearLoop() {
        _loopRange.value = null
        _loopDraft.value = null
    }

    // ---------------------------------------------------------------- 倍速 / 定时

    /**
     * 倍速。ExoPlayer 默认保持音高，所以 1.5x 只是快，不会变调。
     *
     * 命令发给 Service 执行而不是只改本地：[倍速] 要在切歌后仍然生效，
     * 而切歌是 Service 那边的播放器在做的；只改 UI 侧等于下次切歌就丢。
     */
    fun setSpeed(speed: Float) {
        val target = speed.coerceIn(MIN_SPEED, MAX_SPEED)
        whenConnected {
            it.sendCustomCommand(
                SessionCommands.setSpeed,
                Bundle().apply { putFloat(ARG_SPEED, target) },
            )
        }
        // 乐观写入：等 Service 回调会有 1~2 帧延迟，按钮上的"1.25x"不该慢半拍
        _state.value = _state.value.copy(speed = target)
    }

    /**
     * 定时关闭。[minutes] &gt; 0 = 倒计时分钟数；0 = 关闭定时；-1 = 播完当前歌曲。
     *
     * 倒计时跑在 Service 里 —— UI 侧的对象活不过一次划掉任务卡片，
     * 而"定时关闭"最常见的用法恰恰是「放着音乐去睡觉」。
     * [sleepTimerEndAt] 只是给界面显示剩余时间的镜像，到点后由 [startPositionTicker] 自清。
     */
    fun setSleepTimer(minutes: Int) {
        whenConnected {
            it.sendCustomCommand(
                SessionCommands.setSleepTimer,
                Bundle().apply { putInt(ARG_MINUTES, minutes) },
            )
        }
        _sleepTimerEndAt.value = if (minutes > 0) {
            SystemClock.elapsedRealtime() + minutes * MINUTE_MS
        } else {
            null
        }
        _sleepAtEndOfTrack.value = minutes == SLEEP_MODE_TRACK_END
    }

    /**
     * 播放方式按 顺序 → 列表循环 → 单曲循环 → 随机 → 歌曲推荐 循环切换。
     *
     * 底层还是 media3 的两个开关，第五态「歌曲推荐」靠 [PlayerUiState.recommendMode]
     * 单独记。它映射成顺序播放（不循环、不随机），这样队列播完才有 "hasNext=false"
     * 这个明确的续流时机。
     *
     * 返回值是切完之后生效的模式，UI 必须用它去显示提示，不能回头读 [state]：
     * controller 是跨进程的 MediaController，setter 只是把命令丢给 Service，
     * 真正的状态要等 binder 回来、服务端 Player 回调 onEvents 才会发布到 [state]。
     * 这段时间里读 [state] 拿到的是**旧模式** —— 图标已经晚了，提示要是也读旧值就文不对题。
     * 顺带解决了连点：以前每次点击都基于同一个旧值算 next，连点 5 次只前进一格。
     */
    fun cyclePlayMode(): PlayMode? {
        val next = state.value.playMode.next()
        setPlayMode(next)
        return next
    }

    /**
     * 直接切到指定播放方式（长按弹出的竖列表里选的那种）。
     *
     * 和 [cyclePlayMode] 共用同一套映射与乐观写入：列表里点「随机」不需要先
     * 从当前模式一格一格轮过去。命令发出后图标与提示立刻更新，真正的播放
     * 状态仍以 Service 回调为准。
     */
    fun setPlayMode(mode: PlayMode) {
        val repeat = when (mode) {
            PlayMode.SEQUENCE, PlayMode.RECOMMEND -> Player.REPEAT_MODE_OFF
            PlayMode.REPEAT_ALL, PlayMode.SHUFFLE -> Player.REPEAT_MODE_ALL
            PlayMode.REPEAT_ONE -> Player.REPEAT_MODE_ONE
        }
        val shuffle = mode == PlayMode.SHUFFLE
        whenConnected { it.applyMode(repeat, shuffle = shuffle) }
        // 乐观写入：让图标和提示在同一帧就对上，后面 publish() 拿到的真值会覆盖它
        _state.value = _state.value.copy(
            shuffle = shuffle,
            repeatMode = repeat,
            recommendMode = mode == PlayMode.RECOMMEND,
        )
    }

    /** 先关随机再改循环：顺序反过来的话，中间那一帧会出现两个都亮的状态。 */
    private fun Player.applyMode(repeat: Int, shuffle: Boolean) {
        if (!shuffle && shuffleModeEnabled) shuffleModeEnabled = false
        repeatMode = repeat
        if (shuffle && !shuffleModeEnabled) shuffleModeEnabled = true
    }

    /** 点队列里的某一项：直接跳到对应索引继续播。 */
    fun playAt(index: Int) = whenConnected { it.seekToDefaultPosition(index) }

    /**
     * 队列里已有这首就跳过去，返回是否命中。
     *
     * 刷歌流追加曲目后队列会变长，切页时如果目标已经在队列里，
     * 用 seekToDefaultPosition 比 setMediaItems 便宜得多 —— 后者会重建时间线，
     * 正在缓冲的那首会被打断。
     */
    fun playAtKeyInQueue(key: String): Boolean {
        val index = _queue.value.indexOfFirst { it.key == key }
        if (index < 0) return false
        whenConnected {
            it.seekToDefaultPosition(index)
            it.play()
        }
        return true
    }

    // ---------------------------------------------------------------- 内部

    private fun startPositionTicker() {
        if (tickerJob?.isActive == true) return
        tickerJob = scope.launch {
            while (isActive) {
                clearElapsedSleepTimer()
                val current = controller
                if (current != null && current.isPlaying) {
                    // 越过 B 点就回 A。放在取位置之前：seek 之后 currentPosition 已经是 A，
                    // 下面写进 _position 的就是循环内的位置，进度条不会闪一下 B
                    _loopRange.value?.let { loop ->
                        if (current.currentPosition >= loop.endMs) current.seekTo(loop.startMs)
                    }
                    _position.value = current.currentPosition.coerceAtLeast(0L)
                    delay(POSITION_INTERVAL_PLAYING_MS)
                } else {
                    // 暂停时不再每 800ms 唤醒一次主线程：挂起，等「开始播放」或「定时到点」
                    awaitResumeOrSleepTimerEnd()
                    clearElapsedSleepTimer()
                }
            }
        }
    }

    /**
     * 暂停期间的等待。
     *
     * 定时结束时刻可能在等待途中被改（重设 / 取消），所以每轮都重新读一次；
     * 播放开始或到点，任一发生就返回。
     */
    private suspend fun awaitResumeOrSleepTimerEnd() {
        while (true) {
            val end = _sleepTimerEndAt.value
            if (end == null) {
                state.first { it.isPlaying }
                return
            }
            val wait = end - SystemClock.elapsedRealtime()
            if (wait <= 0L) return
            val changed = withTimeoutOrNull(wait) {
                combine(state, _sleepTimerEndAt) { uiState, sleepEnd ->
                    uiState.isPlaying || sleepEnd != end
                }.first { it }
            }
            if (changed == null) return
            if (state.value.isPlaying) return
        }
    }

    /**
     * 定时到点后把镜像清掉。
     *
     * 真正的倒计时在 Service，它到点就直接暂停了，没有回执通道；
     * 这里按结束时刻自清，UI 上的"还有 N 分钟"不会挂着一个已经过期的数字。
     */
    private fun clearElapsedSleepTimer() {
        val end = _sleepTimerEndAt.value ?: return
        if (SystemClock.elapsedRealtime() >= end) _sleepTimerEndAt.value = null
    }

    /**
     * 队列只在 [play] / [syncQueue] 里写过。但有两种情况队列是"别人塞进来的"：
     * 服务被系统重启后由 `onPlaybackResumption` 恢复，或者别的控制器改过队列。
     * 那种时候 [_queue] 是空的，而播放页要拿它当数据源 —— 这里按播放器的真相补一次。
     */
    private fun hydrateQueueIfNeeded(player: Player) {
        if (_queue.value.isNotEmpty() || player.mediaItemCount == 0) return
        _queue.value = (0 until player.mediaItemCount).map {
            TrackMediaItem.toTrack(player.getMediaItemAt(it))
        }
    }

    private fun publish(player: Player, refreshPosition: Boolean = true) {
        val item = player.currentMediaItem
        val reportedDuration = player.duration
        val duration = when {
            reportedDuration > 0L -> reportedDuration
            item != null -> item.mediaMetadata.extras?.getLong(TrackMediaItem.KEY_DURATION) ?: 0L
            else -> 0L
        }
        // 离散事件（切歌 / seek / 暂停 / 恢复）时把进度对齐一次：
        // ticker 只管「播放中」的连续推进，这些关键时刻的跳变必须立刻反映出来。
        // 其它事件沿用旧值，让 StateFlow 按相等性去重，避免整份状态无意义重发。
        val position = if (refreshPosition) {
            player.currentPosition.coerceAtLeast(0L).also { _position.value = it }
        } else {
            _state.value.positionMs
        }
        hydrateQueueIfNeeded(player)
        _state.value = PlayerUiState(
            track = item?.let(TrackMediaItem::toTrack),
            isPlaying = player.isPlaying,
            positionMs = position,
            durationMs = duration,
            hasNext = player.hasNextMediaItem(),
            hasPrevious = player.hasPreviousMediaItem(),
            shuffle = player.shuffleModeEnabled,
            repeatMode = player.repeatMode,
            // publish 是整份重建；推荐模式是客户端状态，media3 不会回传，必须带过去
            recommendMode = _state.value.recommendMode,
            queueSize = player.mediaItemCount,
            // 倍速不需要从旧 state 带：ExoPlayer 自己就记着，回调里读回来即可
            speed = if (syncSpeedActive) _state.value.speed else player.playbackParameters.speed,
        )
    }

    private companion object {

        const val RESTART_THRESHOLD_MS = 3_000L
        const val POSITION_INTERVAL_PLAYING_MS = 350L

        /** 断线重连的首次等待，之后每失败一次翻倍（1s / 2s / 4s）。 */
        const val RECONNECT_BASE_MS = 1_000L

        /** 最多试 3 次：服务被系统连续拒绝时，无限重试只会更耗电。 */
        const val MAX_RECONNECT_ATTEMPTS = 3

        /** AB 区间最短 2 秒：比 ticker 的 350ms 粒度大一个量级，否则一设完就立刻触发回跳。 */
        const val MIN_LOOP_MS = 2_000L

        /** 倍速的可用区间。超过 2x 人声已经听不清，低于 0.5x 只剩轰鸣。 */
        const val MIN_SPEED = 0.5f
        const val MAX_SPEED = 3.0f

        /**
         * 一起听纠偏的速度范围。
         *
         * ±4% 是听感分界线：再大就能听出音调在爬（ExoPlayer 虽然保持音高，
         * 但变速本身会让人声有轻微的"赶"感）；再小则追不上音乐本身的漂移，
         * 白白来回切速度反而更明显。
         */
        const val MIN_SYNC_SPEED = 0.96f
        const val MAX_SYNC_SPEED = 1.04f
        const val MINUTE_MS = 60_000L
    }
}
