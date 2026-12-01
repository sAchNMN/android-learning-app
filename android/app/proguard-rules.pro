# R8 保持规则。
#
# 只保「运行期靠名字找代码」的面：反射反序列化、本地存档格式。
# 不要写 `-dontwarn **` —— 它会把真实的缺类问题一起吞掉，等到运行时才炸。

# ---------------------------------------------------------------------------
# Gson：按「字段名」读写 JSON。
#
# 这些类既用于网络响应解析，也是本地存档的格式（收藏、推荐缓存、导入歌单、
# 音源配置都直接把 JSON 串存进 SharedPreferences）。字段名就是协议的一部分：
# 混淆后新包读不出旧包写下的数据，用户升级一次收藏就全空了。
# Gson 自带的 consumer rules 只保 `@SerializedName` 标注的字段，
# 而 MusicTrack / StoredPlaylist / SourceConfig 的字段全部没有标注，这里必须整类保留。
# ---------------------------------------------------------------------------
-keep class com.szc.learning.core.common.music.** { *; }
-keep class com.szc.learning.core.network.** { *; }
-keep class com.szc.learning.music.data.StoredPlaylist { *; }
-keep class com.szc.learning.music.data.SourceConfig { *; }

# ---------------------------------------------------------------------------
# Gson 模型的第二类问题：字段是**泛型容器**时，光保字段名不够，还要保泛型签名。
#
# `Map<String, DiaryDay> tracks` / `List<MusicTrack> tracks` 这类字段，期望类型
# 写在 dex 的 Signature 属性里；Gson 读不到它就只能按擦除后的 `Map` / `List` 解析，
# 值退化成 LinkedTreeMap，业务代码取值时 checkcast 直接
# `ClassCastException: LinkedTreeMap cannot be cast to xxx`。
#
# 关键事实（2026-11-25 在 release 包上实测）：**全局写 `-keepattributes Signature`
# 没用**。R8 只给「被 keep 住的类」保留字段签名，没 keep 的类里
# `Ljava/util/Map<Ljava/lang/String;Lec2;>;` 这个字符串在 dex 里根本不存在。
# 所以下面每加一个 Gson 模型类，就必须配一行 keep，否则只在 release 包里炸、
# debug 包（不混淆）永远复现不出来。
#
# DiaryDay/TrackTime        听歌日记（Map<String, DiaryDay> → Map<String, TrackTime>）
# LocalPlaylist             自建歌单（List<MusicTrack>）
# QueueSnapshot             播放现场恢复（List<MusicTrack>）
# OfflineTrack              离线下载列表
# room.**                   局域网同步协议（List<MemberInfo>），字段名就是报文 key
# ---------------------------------------------------------------------------
-keep class com.szc.learning.music.data.DiaryDay { *; }
-keep class com.szc.learning.music.data.TrackTime { *; }
-keep class com.szc.learning.music.data.LocalPlaylist { *; }
-keep class com.szc.learning.music.data.QueueSnapshot { *; }
-keep class com.szc.learning.music.data.download.OfflineTrack { *; }
-keep class com.szc.learning.music.data.room.** { *; }

# 枚举以 name() 参与序列化（TrackSource、PlaylistTag），名字被改就还原不回来
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
