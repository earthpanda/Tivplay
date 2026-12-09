# 功能索引



- [test-sample](sample/test-sample.md)：模板技术预览，纯本地 3 页数据，演示 model Contract、MVI 与 AndroidX 列表；启用 refresh 时使用安全刷新容器。
- [媒体资料与图片](media-metadata-artwork.md)：频道台标、影视海报与背景图的匹配、本地保存及删除；底层试验中，尚未接入页面。
- [片库与添加来源](source-library.md)：首页"片库 / 添加来源"、按来源与电影/剧集/直播自动分类、手机扫码与局域网提交仓库链接、Emby 连接与媒体库浏览播放、局域网 HTTP（debug，模拟器初验）、内容封面与直播频道名称封面。
- [播放设置](player-settings.md)：播放页右侧设置面板：画面比例、倍速、音轨、内嵌字幕与字号、播放完成后、定时关闭、解码方式与播放信息（debug，模拟器验证）。
- [已保存条目搜索](source-search.md)：debug 入口中的本地搜索与播放跳转；待设备验收。
- [SMB 网络文件](test-smb.md)：添加来源、片库浏览及 SMB2/SMB3 播放。正式入口待电视验收，SDK 历史验证见同一记录。
- [分享码](share-code.md) 记录查询、清单和应用安装的功能草案。
- [来源入口](source-entry.md) 说明添加来源、播放记录和搜索。
- [片库预览内容](library-card-content.md) 说明继续观看、最近直播和最近来源的选取规则。



真实业务在用户明确需求后创建正式 Spec，代码不放在 test 包；更新本索引与启动页。技术预览不是已经确认的新产品需求。

使用 [功能 Spec 模板](../rule/ui-feature-spec.md)，按 AGENTS 的规则分工查阅业务、Manager、存储、权限和生命周期要求，只填写本功能的决策与差异。
