# SQL 脚本

本目录是业务表的版本化脚本。当前有效业务是**云端曲库**；
外卖点餐时代的 `01`~`04` 脚本保留在历史里，表结构仍在，但 App 端已经不再使用。

| 文件 | 内容 |
| --- | --- |
| `05_music_schema.sql` | `biz_music_track` 云端曲库表 + 8 条演示数据（接入步骤见 `docs/cloud-music.md`） |
| `06_music_source.sql` | `biz_music_source` 音源开关 / 优先级 / Cookie |
| `07_music_user.sql` | `biz_music_user_like` 跨音源「我喜欢」（按 deviceId 归属，同时是推荐的口味来源） |
| `08_music_cover.sql` | 云端曲库封面回填（`cover` 指向 `/profile/music/cover/0X.jpg`，图片由 `server/tools/fetch_cover.py` 抓取） |
| `09_music_share.sql` | `biz_music_share` 歌单分享码（6 位短码，字符集去掉 `0/O/1/I/L`；`payload_json` 原样存客户端提交的曲目数组） |
| `10_music_comment.sql` | `biz_music_comment` + `biz_music_comment_like`（按 `song_key` 归属，不是平台 `track_id`；点赞走唯一键 + `INSERT IGNORE`） |

`09` / `10` 都是**可选导入**：表没建时 App 的分享码与评论入口会明确报
「后端未记录」/「评论功能未就绪」，不影响播放、收藏与推荐。

历史脚本（外卖点餐，已下线）：

| 文件 | 内容 |
| --- | --- |
| `01_takeout_schema.sql` | 四张业务表：`takeout_shop` / `takeout_dish` / `takeout_order` / `takeout_order_item` |
| `02_takeout_data.sql` | 店铺与菜品的初始化数据 |
| `03_takeout_p2_schema.sql` | P2 的 8 张表：店铺分类、菜品规格 / 选项、地址、订单状态日志、评价、收藏、热搜词。**开头会 `DROP TABLE`，重复执行清空业务数据** |
| `04_takeout_p2_data.sql` | P2 初始化数据（规格组 / 选项 / 热搜词） |

前置条件是先导入若依自带的表结构，脚本在 `server/RuoYi-Vue/sql/`：

| 文件 | 内容 |
| --- | --- |
| `ry_20260417.sql` | 系统表（用户、角色、菜单、字典、参数等） |
| `quartz.sql` | 定时任务表 |

完整导入顺序见仓库根 `README.md` 的「快速开始」。

## 加业务表时

1. 放在本目录，命名 `01_xxx_schema.sql`（结构）、`02_xxx_data.sql`（初始化数据）
2. 字段风格跟若依保持一致：`create_by` / `create_time` / `update_by` / `update_time` / `remark` / `del_flag`
3. 表名加业务前缀，避免和 `sys_*`、`gen_*`、`qrtz_*` 撞
4. 同步更新 `server/README.md` 里的导入顺序
