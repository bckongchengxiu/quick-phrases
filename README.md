# 快捷短语（Quick Phrases）1.0.3

原名「超级复制」，2026-12-24 改名为「快捷短语」，版本号重新从 1.0.0 开始，现为 1.0.3。
包名（com.supercopy.app）与签名不变，且 versionCode 为 12，
所以可直接覆盖安装旧版、数据不丢。Release 资产文件名暂保留 super-copy 前缀。

可以快速复制你自己编辑的文本短语的 Android 工具 App。

「快捷短语」是主名称 → 快捷短语两级结构：主名称下挂多条带标题的快捷短语，
点短语只复制内容（标题只是标签、不复制），适合存地址、账号、常用回复、车辆信息等
需要反复粘贴的文本。

1.0.3 删除了桌面小部件、变量填空、分享接收三个功能（不适合本 App）；
已收藏状态保留，含 {变量} 的短语内容保留、点复制直接复制原文。

## 下载安装

到本仓库 [Releases](https://github.com/bckongchengxiu/quick-phrases/releases) 下载最新版
`super-copy-1.0.3.apk`，在手机上打开安装。安装时需允许「未知来源」。
当前为测试版（debug 签名）。

注意签名：仓库配置签名 Secrets 后，GitHub Actions 构建版与作者本地构建版为
同一签名，可互相覆盖安装、数据不丢；未配置 Secrets 时为临时签名，
与本地版互装需先卸载旧版（App 内数据会清除）。

## 功能

- 主名称页：列表只显示主名称，顶部搜索按主名称搜，右下角「＋添加」，右上角 ⋮
  排序（手动/最近使用/名称/添加时间）、置顶优先、展开/收起全部；说明默认收起。
- 添加：第一项主名称，下面顺便加关联快捷短语，连续加多条；同名自动合并。
- 二级菜单：点主名称展开，顶部含主名称本身（点复制）；每条短语标题格与内容格
  左右分开，点短语只复制内容；「新增快捷短语」保存后表单不消失、可连续添加，
  点「完成」收起。
- 说明：每条短语可带可选说明（⋮ 菜单或新增表单里填），显示在内容下面灰色小字、
  不参与复制，单击标题展开/收起说明。
- 照片：每条短语可带多张可选照片（相册多选上传，压缩后存本地、不参与复制），
  缩略图网格显示、点图看大图；有照片时双击标题展开/收起照片。点开主名称后
  说明和照片默认收起。
- 分割线：二级菜单里可添加分割线（可带中间文字标签），样式（线型/颜色/粗细）
  在符号页 ⋮ 整体设置里修改。
- 每条主名称/短语后面 ⋮ 修改菜单：复制、编辑、复制一份、上移/下移、置顶、删除。
- 长按拖动排序（带阻力），顺序保存在本地。
- 自动滚动：逐条复制到屏幕中间以下自动下滚一格；复制最后一条后滚回顶部；
  下滑后显示回到最顶箭头。
- 历史页：复制历史（搜索、置顶、删除），⋮ 为历史相关功能。
- 符号页：取消原拼接功能，改为分类符号（中文标点、英文标点、数学、箭头、货币、单位/度量、几何图形、星形/装饰、括号、希腊字母、拼音/注音、特殊符号、序号/圈字、天气/杂项、线条/制表、日文假名，共 16 类 1486 个），点分类切换、可搜索符号或分类名，点击符号即复制并记入历史；⋮ 为整体设置（自动滚动、复制最后回顶、已复制提示、分割线样式）。
- 导出备份 / 导入恢复：符号页 ⋮ 整体设置里导出单个 JSON 备份文件（含主名称、
  短语、说明、照片、分割线、历史、设置，系统文件保存选位置）；导入恢复选
  备份文件，先确认覆盖警告再恢复。换手机/卸载前先导出备份。

- 拼音搜索：主名称搜索支持拼音全拼与首字母（如 zs 找张三、shdz 找收货地址），
  原文字搜索不受影响。
- 收藏置顶：短语 ⋮「收藏短语」后排在所属主名称最前（⭐ 标记）；主名称也可收藏。


- 返回键/手势返回：先关大图/弹窗/表单；历史/符号页先回主名称页；有主名称
  展开时返回收起展开项；没有展开项时弹出确认退出框，点「退出」才退出。
- 复制后底部显示「已复制」1 秒。内容上限 20000 字，主名称/标题 100 字。

## 数据说明

数据保存在手机本地（WebView localStorage），不上传任何服务器；
卸载 App 会清除数据，卸载/换机前请先在符号页 ⋮ 整体设置里导出备份。照片多了会占用本地空间。

## 本地构建

需要 JDK 17 与 Android SDK（platforms/android-34、build-tools）：

```bash
export JAVA_HOME=/path/to/jdk17
export ANDROID_HOME=/path/to/android-sdk
bash build.sh super-copy-1.0.3.apk
```

无 Gradle：单 Activity WebView + 内嵌 HTML/CSS/JS（`app/assets/index.html`），
JS 桥调用 Android ClipboardManager 复制。签名 keystore 不在本仓库中，
`build.sh` 会复用本地已有 keystore 或自动生成 debug keystore。

## 启用 GitHub Actions 自动构建（需仓库所有者操作一次）

workflow 模板放在 `workflow/super-copy-apk.yml`。在 GitHub 网页端：

1. 打开仓库 → Add file → Create new file，文件名填
   `.github/workflows/super-copy-apk.yml`；
2. 把 `workflow/super-copy-apk.yml` 的内容粘贴进去并提交。

之后 push 到 `main` 或在 Actions 页手动触发时，会自动构建 APK、上传 artifact，
并创建/更新对应版本 Release 的 APK 资产，供所有人下载。

## 与作者本地版同签名（仓库所有者配置 Secrets）

在仓库 Settings → Secrets and variables → Actions 添加以下 Secrets 后，
Actions 构建会使用与作者本地版相同的签名 keystore，两个来源的 APK
可互相覆盖安装保数据：

- `SUPER_COPY_KEYSTORE_BASE64`：签名 keystore 文件的 base64 文本
- `SUPER_COPY_KEYSTORE_PASSWORD`：keystore 密码
- `SUPER_COPY_KEY_ALIAS`：密钥别名
- `SUPER_COPY_KEY_PASSWORD`：密钥密码

未配置时 workflow 会生成临时 debug keystore 签名。keystore 本体不要提交到仓库。
