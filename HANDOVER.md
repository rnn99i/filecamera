# 巡查相机 · 交接文档（新会话从这里开始）

> 最后更新：2026-12-31 凌晨（本地工作区 `filecamera-v20261202-01`）
> 当前状态：**Camera2 迁移 + 边录边烧已完成**；录像直接输出标准 `.mp4`（带水印 + 音频），
> 分片封装保证录制中被杀也能恢复。旧的 `.wmp4` 只保留只读播放兼容。
> 2026-12-30 已加入：相机拍照缩略图 + 全屏查看器、延迟拍摄（3/5/10 秒）、快门延迟优化、
> 文件列表网格缩略图视图（相册风格）、长按滑动多选、分享取消后底栏丢失 bug 修复（详见第 14 节）。
> 2026-12-30 晚已加入：**release 正式签名交付、后期修改水印、运行流程文档 RUN_FLOW.md**（详见第 15 节）。
> 2026-12-31 已加入并真机实测（小米 11 Ultra M2102K1C）：**相机变焦滑轨/档位恢复 + 长焦镜头检测、设置页时间格式可配置（watermark.time_format）、改水印日期/时间合法性校验（含全角输入归一化）**（详见第 16 节）。
> 下一步：真机回归竖拍/横拍/前后摄/录像（含水印时间格式）、以及第 13~16 节的收尾项。

---

## 1. 项目与环境

| 项 | 值 |
|---|---|
| 仓库根目录 | `D:\gitee\filecamera` |
| 工程目录 | `D:\gitee\filecamera\source\filecamera` |
| 包名 | `com.filecamera.apk` |
| 构建 | AGP 9.2.1 / Gradle 9.4.1 / JDK 21 / minSdk 29 / targetSdk 34 |
| SDK | `%LOCALAPPDATA%\Android\Sdk` |
| JDK | `C:\Program Files\Android\Android Studio\jbr` |
| 真机 | serial `QV710FXJ5F`（Sony XQ-AT72，Android 12，arm64） |
| 模拟器 | `emulator-5554`（MuMu，x86_64 + houdini，**GL/编码器不可靠，只能验 UI 逻辑**） |
| 应用形态 | WebView 壳 + 原生相机/播放器/导入 |

### 构建与安装

```powershell
$env:JAVA_HOME="C:\Program Files\Android\Android Studio\jbr"
$env:ANDROID_HOME="$env:LOCALAPPDATA\Android\Sdk"
cd D:\gitee\filecamera\source\filecamera
.\gradlew.bat :app:assembleDebug --console=plain

# 真机
adb -s QV710FXJ5F install -r app\build\outputs\apk\debug\app-debug.apk
adb -s QV710FXJ5F shell am force-stop com.filecamera.apk
adb -s QV710FXJ5F shell am start -n com.filecamera.apk/.MainActivity
adb -s QV710FXJ5F logcat -c ; adb -s QV710FXJ5F logcat -d -v time -s FileImporter CameraActivity VideoPlayerActivity
```

> 注意：手机息屏时 `screencap` 是全黑，操作前先解锁。adb 会偶发 `device unauthorized`，重新 `adb devices` 即可恢复。

---

## 2. 当前架构总览

```
WebView(assets/index.html + js)  ── bridge ──┐
                                             ├─ BackServer       （列表/目录/文件等通用能力）
                                             ├─ FilePickerBridge （相机、播放器、导入、选文件）
                                             └─ Android          （杂项：wakelock 等）

原生：
  MainActivity       WebView 宿主；启动自愈；原生文件/文件夹导入（系统选择器 + 进度遮罩）
  CameraActivity     相机（Camera2）：预览 / 拍照 / 录像 / 水印 / 会话
  Camera2Controller  Camera2 设备/会话/拍照/对焦/变焦/闪光/录像生命周期
  Camera2GlRenderer  相机帧 + 水印 → OpenGL 合成到编码器 Surface
  Camera2MuxerSink   视频/音频样本 → 分片 MP4（Media3 FragmentedMp4Muxer）
  VideoPlayerActivity 播放器：自定义控制条、音量；旧 .wmp4 仍可叠印
  FileImporter       【唯一入库实现】照片 / 录像 / 启动恢复
  WatermarkBitmapRenderer 把水印画到 Bitmap（拍照缩略图 + 录像边录边烧）
  WatermarkFileCodec 旧 .wmp4 尾部水印数据只读兼容（不再写入）
  CameraSessionStore 拍照会话临时目录
  DatabaseHelper     SQLite（v8）
  IdGenerator        get_id_by_time() → "<毫秒时间戳>-<同毫秒序号>"
```

### 数据库（v8，4 张表）

| 表 | 用途 |
|---|---|
| `dir` | 目录（id/name/parent_dir_id/type/createtime/filesortmode/dirsortmode/seqnumber） |
| `file` | 文件记录（id/name/parent_dir_id/real_file_name/real_icon_name/createtime/seqnumber/size/extension） |
| `pending_file` | **待执行任务表**：`op = import/copy/delete`；copy 覆盖时用 `old_file_id` 记录待删旧行；启动时按 op 修复中断的操作，正常收尾立刻删行 |
| `android_metadata` | SQLite 内置 |

**重要：`file_watermark` 表已在 v4 删除**，视频水印数据只存在 `.wmp4` 文件尾部，数据库不保存任何水印信息（这是用户明确要求）。

v5 只补索引（`idx_dir_parent_dir_id` / `idx_file_parent_dir_id` / `idx_file_seqnumber`），不改表结构；
v7 给 `pending_file` 加 `op`（旧行默认 `import`），并删掉未发布的过渡表 `pending_file_op`；
v8 再加 `old_file_id`（copy 覆盖时记录旧目标行，崩溃恢复先补删旧目标再提交新行）。
`get_index_by_id` 的封面查询用 `CROSS JOIN ... INDEXED BY idx_file_parent_dir_id` 固定计划，索引必须先存在。

---

## 3. 磁盘布局

```
files/
  app_data/<id>.<ext>              正式目录；文件先搬入再由 promote 提交，崩溃时可能有待恢复文件
  icons/<id>_icon.png              缩略图（图片是缩放图；视频是"带水印的首帧"）
  copy_tmp/<id>.<ext>              复制大文件的临时文件（写完 rename 到 app_data/icons，启动清理无任务引用文件）
  photo_tmp/session_<id>/          拍照会话临时目录（CameraSessionStore，GC 跳过 pending 引用目录）
  video_pending/<id>/              录像待入库目录（★ 关键）
      <id>.mp4.part                录像数据（Camera2 + GL 边录边烧，分片 MP4）
```

> 已删除：`burn_tmp/`、`video_tmp/`、`meta.jsonl`。新录像不需要水印旁文件。

---

## 4. 旧 `.wmp4` 格式（仅历史文件只读兼容）

> 新录像已改为标准 `.mp4`：水印在录制时由 GL 烧进画面，不再写尾部数据。
> 下面仅用于读懂/播放历史 `.wmp4`；`WatermarkFileCodec` 只保留读取与哈希校验。

```
[ 标准 MP4（ftyp/moov/mdat） ][ 水印JSON ][ 4字节长度 ][ 魔术字 "WMP4" ]
```

- 写入：`WatermarkFileCodec.writeTrailer(file, json)`
- 读取：`readTrailer(file)` —— **在文件末尾 8KB 内倒序搜索 `WMP4`**，命中后取其前 4 字节为长度、再回溯读取 JSON（不假设紧贴 EOF）
- 哈希：`contentHash(file)` 只对"水印区之前"的字节算 SHA-256，写在 JSON 的 `content_hash` 里；播放前重算比对，不一致就不叠印
- 后缀常量：`WatermarkFileCodec.EXTENSION = "wmp4"`
- 定位：本 App 的专用格式，**分享/导出就是原文件直出，不做任何转换**；要通用视频先"烧录"再导出 `.mp4`

### 水印 JSON 结构

```json
{
  "ver": 1,
  "base_time_ms": 1792393000000,
  "scale": 0.75,
  "radius": [8,8,8,8],
  "position": {"left":10,"bottom":10},
  "header": {"...":"完整（来自相机配置）"},
  "body":   {"...":"完整"},
  "foot":   {"...":"完整"},
  "icon_ref": "file:///android_asset/icon.png",
  "pos": "left_bottom",
  "segments": [
    {"from_ms":0,   "values":{...全量...}, "pos":"left_bottom"},
    {"from_ms":1003,"values":{...全量...}, "pos":"left_bottom"}
  ],
  "keyframes": [0,1003,2056,...],
  "timeline": "keyframe",
  "content_hash": "sha256(水印区之前的字节)"
}
```

- **只在关键帧上存完整快照，帧间不存任何数据**（用户明确要求，像字幕一样"就近取上一个关键帧"）
- `pos` 四值：`left_top / left_bottom / right_top / right_bottom`；位置变化也回填
- 时间字段不进 segments：播放时用 `base_time_ms + 播放位置` 实时算
- 图标只存引用（`icon_ref`），图标本体不进数据库/不重复存

---

## 5. 关键流程

### 5.1 拍照
`CameraActivity.takePhoto()` → `FileImporter.beginPhoto()` 先注册主图/可选原图 → 拍照快照（水印位图 + GPS + 配置）→ JPEG 落盘 → 同目录临时文件处理并 `fsync`、原子替换 → `finishPhoto()` 沿用 pending 入库 → 会话记录 → 退出时通过 `RESULT_OK` 把新增记录回传前端

### 5.2 录像（Camera2 + 边录边烧）
```
startRecording()
  ├ beginVideo(): 建 files/video_pending/<id>/，pending 行，目标 .mp4
  ├ Camera2 会话输出：预览 Surface + GL 相机 SurfaceTexture
  ├ Camera2GlRenderer：相机帧 + 当前水印位图 → MediaCodec 输入 Surface（H.264）
  ├ AudioRecord → MediaCodec AAC（按第一帧视频建立相机时钟基准，避免音画/时长错位）
  └ Camera2MuxerSink：FragmentedMp4Muxer，1 秒一个分片，写 <id>.mp4.part

stop → signalEndOfInputStream / 音频 EOS
  → muxer.close() → finishVideo():
      ① 探测可播 ② move 到 app_data/<id>.mp4（已在正式目录则跳过）
      ③ 首帧缩略图（画面已带水印）④ promote() ⑤ 删除 video_pending/<id>/
```
旋转：始终按传感器方向编码横屏，`Mp4OrientationData(jpegRotation)` 写 tkhd；
竖拍/横拍/倒置都由播放器按元数据转正，水印位图在编码前按同一角度预旋转。

### 5.3 启动自愈（MainActivity.onCreate，主线程，静默）
```
① scanPendingVideoDirs()  先扫录像（必须在照片修复之前）
     a. id 已在 file 表 → 删残留 pending + 目录
     b. 同时检查 app_data 最终文件和 .part；任一处可播 → finishVideo() 幂等补提交
     c. 两处都没有可播内容 → 清理无效任务；恢复异常则保留任务和文件下次重试
② repairPendingTasks()   统一处理 pending_file 里剩下的任务，按 op 分派：
     import：照片等遗留 pending 行（跳过 .part/录像行）：
       a. 目录没了       → 丢弃
       b. 主文件在       → 继续；不在 → 用 tmp_photo_path 补；完全没内容才清理空任务
       c. 相机 JPEG 必须能完整解码；不能解码或搬移失败 → 保留任务，不能提交坏图
          （普通导入仍允许缩略图失败后回退默认图标，不阻塞大文件导入）
       d. 缩略图不可用   → 用 app_data 里的主图重建，更新 size 后 promote
     copy：主文件完整（或 tmp 完整可搬）→ 补提交；否则删孤儿文件/坏记录
     delete：file 行还在就删行，再补删物理文件；删不掉保留任务下次重试
③ cleanImportTempDir()    清 import_tmp 里的孤儿文件；pending 仍引用的临时文件跳过
④ cleanCopyTempDir()      清 copy_tmp 里的复制临时文件；pending 仍引用的临时文件跳过
```

### 5.4 文件 / 文件夹导入（原生统一入口）
```
JS: await callAndroidMethod(FilePicker, 'importPath', {dirId, mode:'file'|'dir'})
 → MainActivity.beginImport() → 系统选择器（OpenMultipleDocuments / OpenDocumentTree）
 → 文件夹：MainActivity.importTree(DocumentFile root)
     ① scanTree()：一次 DFS 读完整棵树（每个目录只 listFiles 一次），只放内存，不碰库
     ② buildDirTree()：后序标出"子树里真的有文件"的目录（空目录/空子树不建记录），
        再自顶向下、按父 id 一次性 INSERT（单个事务，几千个目录也只有一次 fsync），
        同时产出「文件 → 已建好的 parentDirId」清单
     ③ 逐文件 importFromContentUri(uri, 清单里的 parentDirId, name)
        → 导入阶段不再为每个文件沿父链做 SAF 查询（旧实现每张图都要 getParentFile 好几层）
 → 文件：逐个 importFromContentUri，目录用当前打开的 dirId
 → 进度只显示原生遮罩（250ms 节流；H5 不再叠 loading）：
     prepare 准备导入…            （不确定进度条 + "正在读取选中的文件…"）
     scan    正在扫描文件夹        （不确定进度条 + "已发现 N 个文件"）
     import  正在导入 n/N          大数字 + 确定进度条 + 当前文件名（不显示百分比）
     done    导入完成             进度条满，"正在刷新列表…"，遮罩继续留着
 → 回调 {records(最多 200 条), count, total, failed[, storageFull]} 或 {canceled:true}
 → JS updateTable(open_dir.id) → 完成后调 window.Android.endImportOverlay() 收起遮罩
   （**没有超时兜底**：遮罩完全由调用方负责收起，导入/导出视频再久也不会被定时器打断）
```

遮罩实现：`res/layout/dialog_import_progress.xml`，**视觉直接对齐 H5 的 `#loadingoverlay`**：
60% 黑底 + `#1a252f` 卡片（8dp 圆角、20dp 内边距）+ 白色 `loading2_icon` 太阳花图标
（2s 匀速旋转，与 H5 的 `animation: spin 2s linear infinite` 一致）+ 白色 16sp 文案，
只多了一条 4dp 细进度条。`MainActivity.showProgress / updateProgress / finishProgress / hideProgress`
是唯一的渲染入口，`addContentView` 挂到最上层并 `clickable` 挡触摸。

**这层遮罩现在是全局通用的**（2026-11-05 起）：导入、导出、删除、移动、复制、路线更新
都用它，H5 的 `#loadingoverlay` 仅作历史保留，不再驱动这些操作：

| 操作 | 谁刷进度 | 入口 |
|---|---|---|
| 导入文件/文件夹 | Java | `MainActivity.reportImportProgress()` |
| 导出 | Java | `BackServer.export_items()` 按"实际写出的文件数"逐文件推进（文件夹 zip 内部也算） |
| 删除 | Java | `BackServer.delete_items()` 统计/删除两阶段；删除阶段按"文件数 + 目录数"逐项推进 |
| 移动 / 复制 | Java | `move_items` / `copy_items` 整批循环（见下） |

**计数基准（踩过的坑）**：删除 = 文件数 + 目录数；导出 = 实际写出的文件数（文件夹按 zip 内文件计）；
移动/复制 = 文件/目录节点数（移动合并时也逐项推进）。凡是"按选中项计数"的操作，只选一个文件夹时
会瞬间 1/1，遮罩随后就退回不确定进度（转圈）——看起来就是"没有进度"。
冲突协议里的进度记账：原生返回 `itemUnits` / `itemDone`，JS 跳过该项时补上
`itemUnits - itemDone`，否则收尾时进度条会差一截；成功项由原生在完成后推进，别在判断结果前 tick。

移动/复制协议：整批只调一次原生；进度按「文件/目录节点数」计（移动合并、复制文件夹内部都逐项推进）。
遇到同名冲突时 Java 先收遮罩、返回 `needConfirm + remaining + done + total`，JS 弹 H5 确认框；
确认后带 `forceFirst=true` 重调，拒绝则跳过该项继续。**遮罩会挡触摸，所以任何确认/提示框
弹出前必须先收起遮罩**。

关键约束（**改动前务必看**）：
- **单文件不做整文件 byte[]**：`importFromContentUri` 用 64KB 缓冲流式写 `import_tmp/`，
  缩略图用 `iconMake(File)` 走 `BitmapFactory.decodeFile` 两遍解码（先 `inJustDecodeBounds`）。
  16G 图片批量导入时，旧实现「整文件 byte[] + ByteArrayOutputStream 翻倍扩容」是首要 OOM 源。
- **单个文件失败必须吞掉**：导入循环 `catch (Throwable)`——`OutOfMemoryError` 是 `Error`，
  `catch (Exception)` 接不住，会直接 FATAL 闪退。缩略图内部同样 `catch (Throwable)`。
- **回传记录有上限**：`MAX_RESULT_RECORDS = 200`。前端刷新列表靠 `updateTable`；
  把几万条记录逐层拼巨型 JSON（主线程 `toString` + `evaluateJavascript`）只会在结束时卡死/OOM。
- **存储余量保护**：`FileImporter.MIN_FREE_BYTES = 64MB`，每个文件前查 `getUsableSpace()`，
  低于余量就停下并回 `storageFull:true`。导入是复制进 `files/app_data`，16G 素材会实打实占内部存储。
- **不要恢复 H5 的导入 loading**：两层遮罩会叠在一起（原生在上、H5 在下），
  导入进度只保留原生这一层；H5 侧只留 `endImportOverlay()` 和失败数提示。
- **复制/导出大文件必须流式**：`copyPhysicalFile` 和 `writeDirectoryToZip` 都是 64KB 缓冲，
  内存占用与文件大小无关；**不要再退回 `readFileToBytes`**，几 GB 录像在 512MB heap 上必 OOM。
  复制先写 `files/copy_tmp/` 再 rename，启动只清理没有 pending 引用的临时文件（修复失败时不能删掉恢复依据）。
- **删除顺序**：`delete_items` 先在事务里删 DB 行（异常直接抛、ROLLBACK），**COMMIT 之后**才删物理文件；
  物理文件删不掉只记日志。不要反过来先删文件——回滚时文件已经没了，DB 行会指向不存在的文件。
  覆盖同名文件的 `deleteFilesNow` 也是先删行、再删物理文件。

### 5.5 播放器（VideoPlayerActivity）
- 自定义控制层（不用 Media3 默认控制条）：顶部返回+文件名、中央播放键、底部音量行 + 进度行
- **水印层紧贴视频画面矩形**：按画面宽高算 letterbox，水印只在画面内定位，密度基准 = 画面宽度/360
- 水印与控制层**解耦**：控制条显隐不改变水印位置
- 播放键：**播放中隐藏、暂停/结束显示**（只由播放状态决定）
- 控制条：无操作 **5 秒**自动隐藏；任何操作重置计时；暂停不自动隐藏
- 播放结束：进度条顶到最右、时间显示总时长（容器时长可能略长于实际内容）
- 新 `.mp4` 水印已烧进画面，播放器不叠印；旧 `.wmp4` 仍按尾部数据叠印（只读兼容）
- 烧录按钮/遮罩已移除

---

## 6. 已验证过的事实（真机 Sony XQ-AT72 / Android 12）

- 拍照导入：`file`/`app_data`/`icons` 三者 1:1:1 增长，`pending_file` 收尾为 0
- 拍照：真机竖拍照片方向正确，水印/二维码正常合成，EXIF/GPS 正常
- 录像：横拍 5 秒 → 标准 `.mp4`（1920×1080 + AAC），播放器显示时长 00:04/00:05，带水印、可播
- 录像（强制竖拍元数据）：1920×1080 编码 + tkhd 90°，播放器转正后水印文字正立
- 录制中被 `am force-stop` 强杀：`video_pending/<id>/<id>.mp4.part` 保留，
  重开 App 自动恢复为 app_data 里的 `.mp4`，缩略图生成成功、可播（约丢最后不到 1 秒）
- 启动顺序修正后：录像不会再被照片修复器当成图片搬走
- 音频：MP4 内 AAC 样本正常，首个音频样本与首个视频样本相差约 16ms

---

## 7. 已知问题 / 遗留

| # | 问题 | 状态 |
|---|---|---|
| 1 | 录制中退出/被硬杀 → 视频丢失 | **已解决**：1 秒分片 + 启动扫描恢复 |
| 2 | 烧录（Media3 Transformer）在模拟器报 `GlUtil.bindTexture` | **已移除烧录功能**，不再依赖 |
| 3 | 录像比例固定 16:9，不跟随设置里的 4:3 | 待做 |
| 4 | 手机无 `sqlite3` CLI，需把 db 拉回电脑查（见第 10 节坑） | 已知 |
| 5 | 相机 Activity 仍锁竖屏：手机横持时预览/UI 是竖屏画面（录像本身会按 tkhd 转正） | 待确认是否要支持横屏 UI |
| 6 | 水印位图每秒整帧重绘 + 上传（1080p） | 可用，后续可优化为只画水印块 |
| 7 | 前置录像未做镜像（预览镜像，成片不镜像） | 按常见相机行为，待确认 |

---

## 8. 用户偏好（务必遵守）

1. **稳定优先**（工具软件），先小步可回滚，再谈优化；
2. 图片/视频处理尽量**同步**（同步处理不容易出 bug）；
3. 提示不要盖住底部操作区；修复过程要**静默**（不弹 toast）；
4. 中文注释、提交信息用中文；每个里程碑**提交到本地 git**（不 push，除非用户要求）；
5. 新录像直接输出标准 `.mp4`（水印已烧进画面），分享/导出不做转换；旧 `.wmp4` 只读兼容；
6. 水印在录制时合成，数据库不保存任何水印信息；
7. 录像按第一帧视频建立相机时钟基准，音画用同一时钟；
8. 先讨论方案再写代码（"先不写代码"是常态要求）。

---

## 9. CameraX → Camera2 迁移（已完成，2026-10-19 @ b4aad81）

> 本节保留为迁移记录；实际实现比原计划更彻底：录像直接边录边烧、输出标准 `.mp4`。
> 新实现见第 13 节。

### 9.1 为什么必须整体迁移

一台设备同一时刻只能被一套相机栈占用。Camera2 的一个 `CaptureSession` 可以同时输出"预览 Surface + 编码器 Surface"，但**无法与 CameraX 的 Preview/VideoCapture 共存**。所以：预览 + 拍照 + 录像必须全部走 Camera2。

根因需求：CameraX 的 `Recorder` 独占输出文件生命周期（取消录制时会删掉临时文件，我们拿不到任何画面），只有自己拿 Surface 才能实现 **fMP4 分片录制 → 录制中被杀也可播**。

### 9.2 API 对照

| CameraX | Camera2 |
|---|---|
| `ProcessCameraProvider.bindToLifecycle` | `CameraManager.openCamera` + `createCaptureSession` |
| `Preview` + `previewView.surfaceProvider` | `SurfaceView`/`SurfaceTexture` 的 `Surface` 作为会话输出 |
| `ImageCapture.takePicture` | `ImageReader`(JPEG) + `TEMPLATE_STILL_CAPTURE` + `JPEG_ORIENTATION` |
| `cameraControl.setZoomRatio` | `CONTROL_ZOOM_RATIO`（API30+，低版本退 `SCALER_CROP_REGION`） |
| `imageCapture.flashMode` / `enableTorch` | `CONTROL_AE_MODE` + `FLASH_MODE` / `FLASH_MODE_TORCH` |
| `FocusMeteringAction` | `CONTROL_AF_REGIONS` + `CONTROL_AF_MODE` |
| `Recorder` + `VideoCapture` | `MediaCodec.createInputSurface()` + 自选 muxer |
| `QualitySelector` | 自己按 `StreamConfigurationMap` 选尺寸 + 码率 |

### 9.3 分片封装 API（已验证）

```java
// androidx.media3:muxer（已在依赖里，Media3 1.4.1）
new FragmentedMp4Muxer.Builder(fileOutputStream)
        .setFragmentDurationMs(1000)   // 1 秒一个分片
        .build();
// 接口：addTrack(Format) → TrackToken
//       writeSampleData(token, ByteBuffer, MediaCodec.BufferInfo)
//       addMetadataEntry(Metadata.Entry)   // 可考虑把水印JSON作为 metadata（可选）
//       close()
```

### 9.4 实施阶段（建议按此顺序，每阶段一次提交）

**阶段 1：预览 + 拍照（录像按钮临时禁用）**
- 新增 `Camera2Controller`：开/关相机、会话（预览 + ImageReader）、方向、前后切换、变焦、闪光、点击对焦；
- `CameraActivity` 改为通过它驱动；
- 验收：拍照全流程与现在一致（水印合成/入库/缩略图/旋转/前后切换/变焦/闪光/点击对焦）。

**阶段 2：录像（MediaCodec + FragmentedMp4Muxer）**
- 会话输出 = 预览 Surface + `MediaCodec(H.264).createInputSurface()`；音频 `AudioRecord` → `MediaCodec(AAC)`；
- 两个 track 都写 `FragmentedMp4Muxer`（`setFragmentDurationMs(1000)`），落到
  `files/video_pending/<id>/<id>.wmp4.part`，`meta.jsonl` 继续每秒 append；
- 停止：EOS 排空 → `muxer.close()` → 走现有 `finishVideo`（写 `.wmp4` 尾部 → 搬 app_data → 缩略图 → promote → 删目录）；
- 验收：录 3~5 秒 → **强杀进程** → 重开 App → 自动恢复入库，视频可播、带水印、时长少 ≤1 秒算成功（`incomplete` 标记可留）。

**阶段 3：清理**
- 移除 camera-core / camera-camera2 / camera-lifecycle / camera-view 依赖与相关代码。

### 9.5 风险清单

1. 尺寸协商：按 `StreamConfigurationMap` 选，禁止写死；预览与编码尺寸不同时注意形变；
2. 旋转：`onConfigurationChanged` 要重建会话，`JPEG_ORIENTATION` / `MediaFormat.KEY_ROTATION` 要配对；
3. 变焦：`CONTROL_ZOOM_RATIO` 需 API 30+，低版本退化 `SCALER_CROP_REGION`；
4. 闪光：前置无闪光灯；录像补光用 `FLASH_MODE_TORCH`；
5. 生命周期：`onPause` 关设备、`onResume` 重开，避免"相机被占用"；
6. 音画同步：以视频首帧 PTS 为基准对齐音频；结束时 EOS 排空，防止最后分片损坏；
7. 首帧延迟/黑屏：`SurfaceView` 需自行处理 `AspectRatio` 与尺寸变化；
8. 真机逐项回归：录像、水印、缩放、旋转、前后切换、闪光。

---

## 10. 踩过的坑（务必记住）

### 10.1 编码/平台类
- **`MediaExtractor.readSampleData` 缓冲区必须 ≥ 样本大小**：真机 1080p 关键帧远超 64KB，固定小缓冲会抛 `IllegalArgumentException`，导致水印数据整段写不进去（模拟器 720p 不会暴露）。现在按 `getSampleSize()` 扩容（2MB 起，上限 32MB），并有关键帧读不到时"退化为 1 秒采样"的兜底。
- 模拟器（MuMu + houdini）**GL 不可靠**：CameraX 预览偶发灰屏、JPEG 编码偶发 SIGSEGV、Media3 Transformer 烧录必报 `GlUtil.bindTexture`。**任何与编码/GL 相关的结论只能在真机上下**。
- MP4 容器时长可能**略长于**实际内容，`STATE_ENDED` 时进度条会停在 80% 左右 → 已在 `onPlaybackStateChanged(STATE_ENDED)` 里把进度顶到最右。

### 10.2 工具类（血的教训）
- **绝不要用 `Get-Content`/`Set-Content -Encoding UTF8` 改源码**：会把中文注释写成乱码。统一用
  `[System.IO.File]::ReadAllText($p,[Text.Encoding]::UTF8)` + `WriteAllText($p,$t,(New-Object Text.UTF8Encoding($false)))`。
- 用 PowerShell 的"哈希表 + 嵌套数组"批量替换字符串，数组会被**展开成字符**，结果是逐字符替换、把源码写坏。复杂替换请用 `edit` 工具，或老老实实一次一处。
- 行内替换注意 `String.Replace(a,b,c)` 不存在（只有两参版）。
- `adb shell` 里拼 SQL 极易因引号失败：把 SQL 写成文件推给设备执行更稳：
  ```powershell
  "select ...;" | & $adb shell "run-as com.filecamera.apk sh -c 'cat > files/q.sql'"
  & $adb shell "run-as com.filecamera.apk sh -c 'sqlite3 databases/backserver.db < files/q.sql'"
  & $adb shell "run-as com.filecamera.apk sh -c 'rm -f files/q.sql'"
  ```
- 真机**没有 `sqlite3` CLI**（`run-as: exec failed for sqlite3`）。查库方式：`adb -s <serial> exec-out "run-as com.filecamera.apk cat databases/backserver.db" > x.db`（注意 PowerShell 重定向会破坏二进制，必要时用 `base64` 转一道再解码）。
- `adb exec-out screencap -p` 直接把二进制塞进 PowerShell 管道会得到坏图；改成设备上 `screencap -p /sdcard/x.png` 再 `adb pull`。
- 手机息屏时 `screencap` 全黑，先解锁。

### 10.3 行为类
- CameraX 取消录制会**删掉自己的临时 MP4**：`video_pending/<id>/` 里只会留下我们写的 `meta.jsonl`。
- 修复程序（`repairPendingTasks`）对"视频不可播"的行会 `discard`（删 pending + 文件），这是设计行为，不是 bug。
- `pending_file` 现在是**待执行任务表**（`op = import/copy/delete`）：导入/复制都是"先写任务 → 搬文件 → 一个事务里 `INSERT file ... ; DELETE pending`"；删除是"同事务写 delete 任务 + 删 file 行 → 提交 → 删物理文件 → 销任务"。启动时按 op 幂等重放。

### 10.4 Camera2 / GL 录像踩坑
- **相机 PTS 与 `System.nanoTime` 可能不在同一时钟域**：相机时间戳更接近 BOOTTIME（含深度睡眠），
  `System.nanoTime()` 是 MONOTONIC。直接相减会得到几百/几千秒的偏移，表现为视频时长 77:49、
  音轨首样本时长远大于正常值。现在先等第一帧视频，记录 `videoBasePtsUs` 和
  `cameraClockOffsetUs`，音频再用同一个相机时钟打时间戳。
- **`MediaMetadataRetriever` 读 fMP4**：`mvhd duration` 可能为 0，不能只看 duration 判断可播；
  改成 `MediaExtractor` 选视频轨 + 读一个样本。
- **启动修复顺序**：必须先 `scanPendingVideoDirs()` 再 `repairPendingTasks()`，
  否则照片修复器会把 `video_pending/<id>/<id>.mp4.part` 当图片搬进 app_data。
- **旋转**：不要用 GL 猜相机方向；始终横屏编码 + `Mp4OrientationData(jpegRotation)`，
  水印位图按同一角度预旋转。这样竖拍/横拍/倒置都走同一条路。
- **GL 合成**：相机 SurfaceTexture → OES 纹理 → 编码器输入 Surface；
  水印用与编码画面同尺寸的透明位图，每秒重绘一次。EGL 要带 `EGL_RECORDABLE_ANDROID`，
  每帧 `eglPresentationTimeANDROID` 必须设置，否则编码器 PTS 不对。

### 10.5 批量导入（16G 图片压测）踩坑
- **闪退主因是内存，不是"文件太多"**：旧 `importFromContentUri` 先 `copyFileFromUri` 拿整份
  `byte[]`，再 `iconMake(readAll(targetFile), ...)` 又读一整份；`ByteArrayOutputStream` 还会
  翻倍扩容。一张 100MB 的图，峰值就是 3~4 份文件体量，`largeHeap` 也顶不住。
  现在全程流式（64KB 缓冲 + `decodeFile` 两遍解码），内存占用与文件大小无关。
- **`OutOfMemoryError` 不是 `Exception`**：`catch (Exception)` 接不住，导入线程直接 FATAL。
  所以导入循环/缩略图都改成 `catch (Throwable)`，单张失败只跳过这一张。
- **结束时也会 OOM**：把 N 万条记录 `records` 从 Java → `JSONObject.toString()`（主线程）
  → `evaluateJavascript` 字符串，再到 WebView 解析，是 4 份全量副本。现在只回传 200 条，
  列表刷新交给 `updateTable`。
- **进度只在原生遮罩上显示**（`res/layout/dialog_import_progress.xml`，样式对齐 H5 的 `#loadingoverlay`）。
  遮罩会停在「导入完成，正在刷新列表…」，等前端 `updateTable` 完成调 `endImportOverlay()` 再收；
  **没有超时兜底**（按用户要求去掉），前端不回调就一直挡着。**不要再给 H5 加 loading**，两层会叠在一起。
- **多 worker 并行**：拷贝吃 IO、缩略图吃 CPU，SQLite 写由连接池串行化。真正要互斥的是
  「查重命名 + 写 pending」（`FileImporter.NAME_LOCK`），且 `dedupeName` 要同时查 `pending_file`
  里 `op <> 'delete'` 的行（import/copy 都算占用）。
  id 走 `IdGenerator.get_id_by_time()`，它本身 `synchronized`，并且防了时钟回拨。
- **目录一次性预建**：扫描阶段 `buildDirTree()` 后序遍历、一个事务写完所有 dir 行，
  导入阶段直接用清单里的 `parentDirId`，不再逐文件走 SAF 父链。代价：中断会留下空壳目录（允许存在）。
- **16G 是复制进内部存储**：`files/app_data`，不是移动、不是引用原目录。压测前先确认
  内部存储余量；导入中每张图前查 `getUsableSpace()`，低于 64MB 就停并回 `storageFull:true`。
- **还有一处已知上限**：`updateTable` 会把当前目录的所有行一次性建成 DOM。单个目录上万项时
  WebView 渲染会很重（这是列表渲染的问题，与导入无关），要做虚拟滚动再动它。

---

## 11. Git 状态

```
分支：master（推送到 Gitee：https://gitee.com/zjywchenhui/filecamera.git）
最新发布：v20261202-01（拍摄中断恢复增强，视频长水印自动换行）
```

发布流程（沿用之前的做法）：
1. `.\gradlew.bat :app:assembleRelease` → `app-release-unsigned.apk`；
2. 用 `~/.android/debug.keystore`（alias `androiddebugkey`，密码 `android`）签名成
   `FileCamera-v<版本>.apk`——**必须和线上包同一张证书**，否则覆盖安装会签名冲突；
3. 改 `README.md` / `README.en.md` 的版本行与源码包链接，补一条"版本说明"；
4. `git commit` + `git tag v<版本>` + `git push origin master --tags`；
5. APK 只能手工上传到 Gitee Release（git 推不了附件），上传后 README 里的下载链接才有效。

---

## 12. 新会话开局面向的三件事

1. **读这份文档** + `git log --oneline -10` 对齐状态；
2. **确认构建可过**：`.\gradlew.bat :app:assembleDebug`；
3. **真机回归**竖拍/横拍/前后摄/闪光/变焦，再按第 13 节收尾。

---

## 13. 2026-10-19 Camera2 + 边录边烧 变更记录（★当前实现）

### 13.1 新录像链路
```
CameraActivity.startRecording()
  → FileImporter.beginVideo(dir, "<id>.mp4")
  → Camera2Controller.startVideoRecording(file, jpegRotation, liveWatermark)
      ├ Camera2 预览 Surface + GL 相机 SurfaceTexture
      ├ Camera2GlRenderer：相机帧 + 水印 → MediaCodec(H.264) 输入 Surface
      ├ AudioRecord → MediaCodec(AAC)
      └ Camera2MuxerSink：FragmentedMp4Muxer(1s) → video_pending/<id>/<id>.mp4.part
  → stop：EOS → muxer.close() → finishVideo() → app_data/<id>.mp4
```

### 13.2 关键类
| 类 | 职责 |
|---|---|
| `Camera2Controller` | 开/关相机、会话、拍照 ImageReader、对焦/变焦/闪光、录像生命周期、音频 |
| `Camera2GlRenderer` | EGL/GL：OES 相机纹理 + 水印位图 → 编码器 Surface；每帧 PTS |
| `Camera2MuxerSink` | 等视频/音频格式齐 → addTrack → 分片写入；支持音频轨降级 |
| `WatermarkBitmapRenderer` | 按画面尺寸画水印；边录边烧每秒重绘 |
| `FileImporter` | 两阶段入库；照片 `beginPhoto/finishPhoto`；录像 `beginVideo/finishVideo/abortVideo`；启动扫描恢复 |

### 13.3 输出格式
- 新录像：标准 `.mp4`，视频 H.264（1920×1080，约 10Mbps）+ 音频 AAC（44.1kHz 单声道 96kbps）；
- 横屏编码 + `tkhd` 旋转元数据（`Mp4OrientationData`），竖拍/横拍都能转正；
- 水印已烧进像素，不写 `.wmp4` 尾部、不写 `meta.jsonl`；
- 旧 `.wmp4` 仍可播放/叠印（只读兼容），但不再产生新文件。

### 13.4 已知行为
- 相机 Activity 仍锁竖屏；手机横持时预览是竖屏画面（录像会按旋转元数据转正）；
- 前置录像不做镜像（预览镜像）；
- 水印每秒整帧重绘一次，1080p 下偶发掉一帧，可后续优化为只画水印块；
- 音频拒绝授权时录像继续但无声（`audio_permission_asked` 只问一次）。

### 13.5 下一步
1. 真机回归：竖拍/横拍、前后摄、闪光、变焦、对焦、连续拍照、录像中退出/强杀；
2. 需要的话再做“横屏 UI”或“边录边烧开关”；
3. 观察长录像（>10 分钟）的音画同步、文件大小、分片恢复；
4. 如要清理：`WatermarkFileCodec` 的旧格式只读兼容可在确认没有历史文件后移除。

---

## 14. 2026-12-30 相机体验与文件列表增强（本地开发版）

> 本节对应工作区 `filecamera-v20261202-01` 的本地修改（源码下载包，无 `.git`，未提交/未发布）。
> 同步构建产物另存于根目录：`FileCamera-debug-20261230.apk`（与 `filecamera-debug.apk` 同内容，16,782,132 字节）。
> 修改前的原文档备份：`HANDOVER.original.md` / `README.original.md` / `README.en.original.md`。

### 14.1 相机拍照缩略图 + 全屏查看器

- **顶栏**（`res/layout/camera_top_bar.xml`）：镜头切换 `switchCameraButton` 移到顶栏左上；新增 `timerButton`（内含 `timerBadge` 秒数角标，见 14.2）。
- **底部布局**（`res/layout/activity_camera.xml` 与 `res/layout-land/activity_camera.xml`）：左下角新增 `thumbnailButton`（内含 `thumbnailImage` 圆形缩略图，默认占位图标 `ic_thumbnail_placeholder`，背景 `bg_cam_thumb`）；新增倒计时浮层 `countdownOverlay` / `countdownText`。
- **新建 drawable**：`ic_thumbnail_placeholder`、`bg_cam_thumb`、`ic_timer`、`bg_cam_timer_badge`、`ic_chevron_left`、`ic_chevron_right`。
- **CameraActivity**：
  - `onSessionPhotoSaved(JSONObject record)`：照片入库回调后把 `files/app_data/<real_file_name>` 记入 `sessionPhotoFiles`，并 `updateThumbnailAsync(photoFile)` 在 `thumbnailExecutor` 后台解码；
  - `decodeSampledBitmap(file, reqMinShortSide, config)`：两级采样解码（`inJustDecodeBounds` + `inSampleSize` 按 2 的幂次缩小），缩略图 160px / 查看器 1200px，避免整图进内存；UI 线程换图时回收旧位图；
  - 点击缩略图 → `openPhotoViewer()`（无照片时顶部提示“还没有拍摄照片”）；
  - `buildPhotoViewerDialog()`：黑色全屏 `Dialog`，含顶部计数 `n / total`、右上关闭按钮、左右翻页箭头（首尾置灰）、点图关闭；只读查看本次会话已拍照片，不修改/不删除；
  - `showPhotoViewerIndex(int index)`：后台采样解码，`photoViewerRequestSeq` 防止快速翻页时旧结果覆盖新图；
  - `dismissPhotoViewer()` / `releasePhotoViewerBitmap()`：关闭时清空 ImageView 并回收位图。

### 14.2 延迟拍摄（关闭 / 3s / 5s / 10s）

- 状态：`captureTimerSeconds`，`loadCaptureTimer()` 读取 / `persistCaptureTimer()` 写入 `SharedPreferences("camera")`（只接受 3/5/10，否则回 0）。
- `cycleCaptureTimer()`：点顶栏 `timerButton` 循环 关闭 → 3s → 5s → 10s → 关闭（录像模式不可用），`showTopToast` 提示“延迟拍摄：N 秒 / 已关闭”。
- `updateTimerUi()`：拍照模式显示按钮；开启时图标变琥珀色 `cam_accent`，`timerBadge` 显示 `Ns`；录像模式隐藏。
- `startCountdownCapture()`：点快门若启用延迟 → `isCountdownRunning=true`，显示 `countdownOverlay`，`countdownTickRunnable` 每秒刷新大数字并震动，归零后调用 `performPhotoCapture()`。
- `cancelCountdown()`：再次按快门、点浮层、切换镜头/模式、退出或 `onPause` 时取消倒计时并隐藏浮层。

### 14.3 快门延迟优化

- `Camera2Controller`：新增 `shutterRequestMs` 记录快门时刻；`takePhoto` 用 `cameraHandler.postAtFrontOfQueue(() -> captureStill(...))` 把拍照插到相机线程队列最前，不排在积压的预览回调后面；
- 三处延迟日志（`Log.d`）：`拍照请求已提交 +Xms` / `曝光开始 +Xms` / `JPEG 落盘完成 +Xms`，用于分段量耗时；
- `CameraActivity.performPhotoCapture()` 重排：**先** `camera2Controller.takePhoto()` **再** 做 `FileImporter.beginPhoto()` 登记与水印/GPS 快照（`CapturedState`），减少按下快门到真正曝光之间的同步开销；
- `pendingCaptureDiscarded` / `pendingCaptureDiscardReason`：拍照请求已提交但会话被关闭导致“没拍成”时明确标记并恢复界面，避免卡在 `isCaptureProcessing`；
- 水印合成仍走 `processImageOverlays(imagePath, applyOverlays, state)` / `addOverlayToBitmap(...)`（可写位图原地绘制，减少整图拷贝），旋转/EXIF/GPS 逻辑不变。

### 14.4 Bug 修复：分享取消后文件仍选中但底部操作栏消失

**现象**：全选 → 点分享 → 系统分享面板点取消返回 → 文件行仍勾选（`selectmap` 还在），但底部 `#hidecontrondiv`（删除/重命名/分享/移动/复制/导出）已收起。

**根因**：`menu.js` 的 `#hidecontrondiv` 分支一进入就 `close_opening_menu(hide_menu_set)` 收起底栏；而 `FilePickerBridge.shareFile → shareSingle/shareMultiple → Intent.createChooser → startActivity` 之后**立即** `call_js_callback`（不等分享面板关闭），JS 侧 `await nativeShareFile(...)` 立刻 resolve。用户取消分享回来时勾选仍在，但底栏已被收起且再没有代码把它展开。

**修复**（`assets/js/menu.js`）：新增全局 `syncSelectionUi()` 作为选中态的唯一同步入口：
- `selectmap.size > 0` 且 `#comfirediv` 未展开 → `#hidecontrondiv` 加 `expanded` + `hide_menu_set.add`；重命名按钮仅 `selectmap.size === 1` 时显示；
- 否则收起底栏并 `hide_menu_set.delete`；`#allcheck` 按「已选数 >= 行数」同步勾选。

调用点：
- checkbox 点击分支：`select_click(event.target); syncSelectionUi()`；allcheck 分支：`select_all_click(); syncSelectionUi()`；
- `#hidecontrondiv` 内：删除 `await deleteByPaths(...)` 后、重命名 `await rename(...)` 后、分享 `try{ await nativeShareFile(...) } ... finally{ syncSelectionUi() }`（空数组 alert 后也 sync 再 return）、导出 `finally` 中 `endwakelock(); syncSelectionUi()`；
- `setcomfiremode` 进入移动/复制确认时先 `close_opening_menu(hide_menu_set)` 再展开 `#comfirediv`；`cancework()` 末尾 `syncSelectionUi()`；
- `file_server.js` 的 `updateTable` 刷新列表末尾调用 `syncSelectionUi()`（列表变化后重新对齐）。

### 14.5 文件列表：网格缩略图视图（相册风格）

- **不改 DOM 结构**，只加一个 class：`#indextable` 切换 `grid-view`，样式全部在 `index.html` 的 CSS 中：
  - `#table1tbody` 变 `display:grid; grid-template-columns:repeat(3,minmax(0,1fr)); gap:3px`；
  - `.tabletr` 方形卡片（`aspect-ratio:1/1; overflow:hidden; border-radius:4px`）；
  - 图片/视频缩略图 `object-fit:cover` 铺满；目录与非媒体文件图标 `object-fit:contain` 居中约 55%；
  - `.name_div` 底部渐变遮罩（`linear-gradient(to top, rgba(0,0,0,0.62), transparent)`）+ 白色小字单行省略；
  - `.row-check` 绝对定位右上角 22px。
- **媒体判定**：`file_server.js` 建行时给 `.td1` 写 `data-media="1"`（`isImageFile(name) || isVideoFile(name)`），CSS 据此区分照片和普通文件；
- **切换按钮**：`index.html` 的 `#th2` 新增 `#viewtogglebutton`（内联 SVG `#view_grid_icon` 四宫格 / `#view_list_icon` 列表，按当前模式互斥显示）；`menu.js` 全局委托新增 `event.target.closest('#viewtogglebutton')` 分支 → `toggleViewMode()`；
- **状态与持久化**（`file_server.js`）：`grid_view_mode`、`applyViewMode()`、`initViewMode()`、`toggleViewMode()`；localStorage 键 `grid_view = {grid: true/false}`，页面 `get_config()` 中 `await load_server_config()` 后 `initViewMode()` 恢复；切换时震动反馈并回到列表顶部。
- 选择、长按、点击预览、打开文件夹等原有交互在网格下不变（事件仍挂在同一套 `.tabletr` 上）。

### 14.6 滑动多选（长按拖选，相册交互）

`file_server.js` 末尾新增独立拖选模块（IIFE `setupDragSelect()`，不影响原有 click 委托）：

- **常量**：`DRAG_LONGPRESS_MS = 420`、`DRAG_MOVE_TOLERANCE = 10`、`DRAG_SCROLL_ZONE = 72`、`DRAG_SCROLL_STEP = 14`；
- **状态**：`drag_select { pending, timer, active, startX, startY, lastX, lastY, startRow, selectValue, autoScrollTimer, suppressClickUntil }`；
- **手势流程**：
  1. `touchstart`（单指、落在 `.tabletr` 上）：记录起点并启动 420ms 定时器；期间位移 > 10px 取消定时器（视为滚动）；
  2. 定时到 → `dragSelectBegin(row)`：`haptic(24)`；长按未选中行 → 方向 `selectValue=true` 并立即选中该行；长按已选中行 → 方向 `selectValue=false`（取消方向），起始行保持不动；
  3. `touchmove`（`{passive:false}`，拖选时 preventDefault 阻止滚动）：`dragSelectApplyAtPoint(x,y)` 用 `document.elementFromPoint` 命中 `.tabletr`，按方向设置该行 checked（起始行反选方向时跳过），并调 `select_click` + `syncSelectionUi`；
  4. **边缘自动滚动**：指针进入列表上下 72px 区域启动 16ms 定时器，每步滚动 14px，离开后停止（`dragSelectUpdateAutoScroll` / `dragSelectAutoScrollTick`）；
  5. `touchend/touchcancel`：置 `suppressClickUntil = Date.now() + 450`，450ms 内 document capture 阶段拦截 `#table1tbody` 区域 click，防止拖选松手误触“点击预览”。
- 列表视图和网格视图通用（两套视图共用同一批 `.tabletr` DOM）。

### 14.7 本轮模拟器实测（emulator-5554，1080×2400）

| 场景 | 操作 | 结果 |
|---|---|---|
| Bug 修复 | 全选 3 项 → 分享 → 系统面板 "Sharing 3 images" → 返回取消 | 3 项仍勾选，底部（删除/分享/移动/复制/导出）仍在 ✓ |
| 网格视图 | 点顶栏 `#viewtogglebutton` | 3 列方形缩略图 + 右上角勾选 + 底部渐变文件名，表头图标换成“列表” ✓ |
| 网格持久化 | `am force-stop` 重启 App | 仍保持网格视图（localStorage）✓ |
| 网格下取消全选 | 取消全选 | 勾选清空、底栏自动收起 ✓ |
| 网格下点击预览 | 点第 2 张缩略图 | 打开预览 2/3 ✓ |
| 列表下点击预览 | 点第 1 行 | 打开预览 1/3 ✓ |
| 滑动多选（选中方向） | 网格中长按第 1 张拖到第 2 张 | 仅第 1、2 张选中，第 3 张未选，底栏展开 ✓ |
| 滑动多选（取消方向） | 先取消全选 → 长按第 1 张拖到第 2 张 | 仅第 1 张选中（起始行保持，第 2 张被取消），底栏含重命名（仅 1 项）✓ |
| 拖选后误触 | 拖选松手 | 未触发点击预览 ✓ |
| JS 报错 | logcat | 无 Uncaught / CONSOLE 错误 ✓ |

构建：`:app:assembleDebug` → `BUILD SUCCESSFUL in 18s`；APK 16,782,132 字节。

### 14.8 本机（当前工作区）构建环境

| 项 | 值 |
|---|---|
| 工作区 | `c:\Users\rannn\Downloads\filecamera-v20261202-01`（源码包，无 `.git`） |
| 工程目录 | `source\filecamera` |
| JDK | `I:\programs\Android\jbr`（JDK 21） |
| Android SDK | `I:\stuSDK\AndroidSDK`（`local.properties` 已写 `sdk.dir`） |
| Gradle | `C:\AndroidSdk\gradle-9.4.1\bin\gradle.bat`（wrapper 官方源超时，改用本地安装） |
| 模拟器 | `emulator-5554`（1080×2400，adb 位于 `I:\stuSDK\AndroidSDK\platform-tools\adb.exe`） |

```powershell
$env:JAVA_HOME="I:\programs\Android\jbr"; $env:ANDROID_HOME="I:\stuSDK\AndroidSDK"
cd c:\Users\rannn\Downloads\filecamera-v20261202-01\source\filecamera
C:\AndroidSdk\gradle-9.4.1\bin\gradle.bat :app:assembleDebug --console=plain
# 产物：app\build\outputs\apk\debug\app-debug.apk
```

模拟器测试要点：`input motionevent DOWN/MOVE/UP` 可模拟长按拖动（长按 420ms 后再发 MOVE）；`adb exec-out` 被拒时改用 `adb shell screencap -p /sdcard/x.png` + `adb pull`。

---

## 15. 2026-12-30 晚 正式签名版 + 后期修改水印 + 运行流程文档

> 本节对应工作区 `filecamera-v20261202-01` 的阶段四需求。

### 15.1 正式版签名（交付物）

| 文件 | 说明 |
|---|---|
| `signing/filecamera-release.jks` | release 签名密钥库（PKCS12，2048 位 RSA，有效期 36500 天） |
| `signing/签名密码说明.txt` | 密码/别名/配置方法/跨机器迁移步骤（**所有信息以此文件为准**） |
| `source/filecamera/keystore.properties` | 已配置：`storeFile=../../signing/filecamera-release.jks`、keyAlias=filecamera，storePassword/keyPassword 见 `signing/签名密码说明.txt`（**签名密钥与密码不入库、不公开**） |
| `source/filecamera/app/build.gradle` | 自动读取 `keystore.properties`，`signingConfigs.release` 已挂到 release buildType |
| 根目录 `FileCamera-release-20261230.apk` | **含后期修改水印的最终正式版**（13,941,572 字节，2026-12-30 23:37，与同名旧版同密钥可直接覆盖升级） |
| 根目录 `FileCamera-debug-20261230.apk` / `filecamera-debug.apk` | 阶段三 debug 备份（16,782,132 字节，与 release 签名不同不能覆盖安装） |

- 证书指纹：SHA-256 `CD:45:6C:BF:...:65:75:FA`、SHA-1 `43:8B:01:E5:...:43:13`（完整值见签名密码说明）。
- 编译命令：`:app:assembleRelease`（自动签名，产物 `app/build/outputs/apk/release/app-release.apk`）。
- 在其它机器编译：拷走 `signing/filecamera-release.jks`，在新工程根目录建 `keystore.properties`（改 storeFile 路径，其余照抄），或按说明文件第五节手动 apksigner。
- 签名验证：`apksigner verify --print-certs app-release.apk` → `CN=FileCamera`，与交付 keystore 一致。

### 15.2 后期修改水印（新功能）

**方案**：拍照时留存「原始捕获底图 + 水印快照」，之后在查看器里改文字 → 用相机同款 View 排版重烧水印 → 原子替换主图 → 换新文件名重建缩略图。

- **拍照留存**（`CameraActivity`）：`processCapturedImage` 在叠加水印之前调 `prepareWatermarkEditData(photoFile, photoTicket, state)`：
  - `files/wm_edit/<fileId>.base.jpg`：原始捕获 JPEG 副本（无水印，后续所有重烧都基于它）；
  - `files/wm_edit/<fileId>.json`：水印快照（`ver/base_time_ms/watermark/qrcode/show_watermark/show_qr/gps_valid/lat/lon/alt/front_camera/preview_w/preview_h/density/screen_longer_side/values`，`values` 来自 `snapshotAllWatermarkValues()` 含 `time` 与 `_header_title`）。
  - 仅 `showWatermark && watermarkConfig != null` 时生成；异常时 `deleteArtifacts` 并只记日志，不影响拍照。
- **重烧引擎**（新文件 `PhotoWatermarkComposer.java`）：
  - `loadEditableFields(context, fileId)` → `{editable, fields:[{key,label,value}], reason}`；
  - `applyEdit(context, fileId, newValues)`：校验快照/底图/DB 行 → 合并 values（只收快照已有键）→ `renderOverlayOnMain` 主线程用相机同款布局 View 渲染水印位图（复刻 `calculateOverlayScale/X/Y`，margin=round(10*density)）→ 解码底图按 EXIF 旋转+前置镜像 → 按相机公式叠水印 → `show_qr && gps_valid` 时重画二维码（高德 URL）→ 写 `.wmproc`（JPEG90 + fsync）→ 复制 20 个 EXIF TAG + orientation NORMAL + GPS → `moveAtomically` 原子替换 `files/app_data/<real_file_name>` → 重建缩略图（新文件名 `<fileId>_icon_<时间戳>.png` 绕开 WebView 缓存，UPDATE `real_icon_name`,`size`，删旧图标）→ 写回快照；
  - `deleteArtifacts(context, fileId)` / `copyArtifacts(context, fromId, toId)`：附属文件清理与复制。
- **桥接口**（`FilePickerBridge`）：`watermarkEditLoad(task_id, {id})`、`watermarkEditApply(task_id, {id, values})`；JS 封装在 `native.js` 的 `nativeWatermarkEditLoad/nativeWatermarkEditApply`。
- **H5 查看器**（`index.html` + `view.js`）：底部操作栏新增第 2 个按钮 `#pic_wmeditbutton`（`watermark_file_icon.svg`，`onclick='pic_edit_watermark()'`）+ 弹窗 `#wmedit_div`（标题栏/字段区 `#wmedit_fields_div`/取消|确定按钮，复用 `win_modal` + `win_set('wmedit')` 机制）；`pic_edit_watermark()` 动态建表单（空值 placeholder“留空则不显示该字段”）；`wmedit_apply()` 防重入、无变化直接关、进度遮罩用 `native_progress_show/hide`；成功后 `refresh_current_picture()`（`fetchblob` 加 `?t=` 换新 blob 刷新大图）+ `updateTable(open_dir.id)` 刷新列表 + `alert_fix('水印已修改')`。
  - 顺带样式：`#picturecontrondiv span` padding 收紧为 `5px 12px`（5 按钮不溢出）。
- **清理/复制联动**：
  - `BackServer.deleteFileBatch` 的 ok 链、`dropRecordsWithMissingFile` 均调 `deleteArtifacts`；`copyFile` 调 `copyArtifacts`；
  - `FileImporter` 的 `abortPhoto / repairDelete / repairCopy(oldId) / discardCopy / discard` 均接 `deleteArtifacts`。
- **不支持的情况**（返回 `editable:false` 并 `alert_fix(info.reason)`）：导入的旧照片、未开启水印拍的照片、快照/底图已被清理的照片。只有文本字段可改（标题 + body/foot 各文本字段），坐标/时间等展示值随快照原样保留（时间本身是快照里的 `values.time` 文本，也可改）。

### 15.3 运行流程文档

根目录新增 `RUN_FLOW.md`：从 `AndroidManifest`（LAUNCHER→MainActivity）开始，按调用顺序说明 `MainActivity.onCreate` 14 步、H5 初始化、JS↔Java 桥机制、打开相机、拍照管线（含 `prepareWatermarkEditData`）、退出交付、后期修改水印全链路、删除清理、类职责表与启动时序简图。

### 15.4 本轮模拟器实测（emulator-5554，1080×2400，debug 包）

| 场景 | 结果 |
|---|---|
| 拍照生成 `wm_edit/*.base.jpg` + `*.json`（快照结构完整） | ✓ |
| 查看器 5 按钮布局（删除/编辑水印/地址/分享/导出） | ✓ |
| 点编辑水印 → 弹窗加载 6 字段（标题/路线名称/桩号/坐标/时间/责任单位）当前值 | ✓ |
| 路线名称改 `TestRoad` → 确定 → 进度遮罩 → 提示“水印已修改” | ✓ |
| 查看器大图即时刷新（新图水印文字已变，版式/QR/EXIF 与相机一致） | ✓ |
| 文件级：主图 140139 字节重烧；缩略图换新名 `1798644778309-0_icon_1798644940508.png` 旧图标已删；快照 values 更新；base.jpg 未动 | ✓ |
| 再次打开弹窗显示新值 `TestRoad` | ✓ |
| 返回列表缩略图同步更新；logcat 无异常 | ✓ |
| 列表多选删除 → `wm_edit`/`icons`/`app_data` 三目录清空（deleteArtifacts 生效） | ✓ |

构建：`:app:assembleRelease` → `BUILD SUCCESSFUL in 44s`；APK 13,941,572 字节；`apksigner verify --print-certs` 证书 `CN=FileCamera`（与交付 jks 一致）。

> 测试注意：截图 1080×2400 但预览工具显示为 900×2000，实际点击坐标 = 显示坐标 × 1.2（本次实测踩坑记录）。`_test_shots/` 是临时截图目录，交付前已清理。

---

## 16. 2026-12-31 变焦/闪光灯真机核验 + 时间格式配置 + 改水印日期校验

> 本节对应工作区 `filecamera-v20261202-01` 的阶段五需求。新增真机：**小米 11 Ultra（M2102K1C / star，Android 14 / SDK 34，HyperOS V816，adb serial `51a4537a`）**，屏幕物理 1440×3200（截图 900×2000，物理坐标 = 截图坐标 × 1.6）。注意本机同时连着模拟器 `emulator-5554`，所有 adb 命令必须带 `-s 51a4537a`。

### 16.1 相机变焦恢复 + 长焦镜头检测 + 闪光灯结论

- **变焦 UI**（`CameraActivity` + `Camera2Controller`）：右下角变焦按钮（显示当前倍率如 `1x`，点按展开/收起滑轨面板）；滑轨含档位 1x/2x/3x/5x/10x（点按直达）+ 拖动连续变焦；按镜头 `ZOOM_RATIO_RANGE` 上限生成档位。真机走原生 `CONTROL_ZOOM_RATIO`，模拟器等无变焦设备退化为软件数字变焦（缩放 TextureView/裁剪），保证按钮始终可用。
- **长焦镜头检测**：启动时扫描 `CameraManager.getCameraIdList()`，按 `LENS_FOCAL_LENGTH / SENSOR_INFO_PHYSICAL_SIZE` 等效焦距比主摄 > 1.5x 且无 `LOGICAL_MULTI_CAMERA` 的独立物理镜头认作长焦；变焦超过阈值（约 6x）自动切换长焦，低于阈值切回主摄。
  - **小米 11 Ultra 结论**（`dumpsys media.camera` 全量核对）：10 个 HAL device 中 public 仅 3 个：`0` 主摄 GN2（focal 7.59mm f/1.95，等效≈23mm，zoomRatioRange [1,10]，无 LOGICAL_MULTI_CAMERA）、`1` 前摄、`7` 超广角（focal 2.4mm，等效≈13mm）；5x 潜望（legacy/3，focal 22mm f/4.1 带 OIS，等效≈119mm）被 MIUI 隐藏不向第三方开放。因此日志“未发现可用的独立长焦镜头”是该机正常结果，变焦上限 10x 走主摄数字变焦。
- **闪光灯不显示的原因（模拟器）**：模拟器 `CameraCharacteristics` 无 `FLASH_INFO_AVAILABLE` → `CameraActivity` 按 `flashButton.setVisibility(hasFlash && !isVideoMode ? VISIBLE : GONE)` 隐藏；代码未删。真机按钮可见、可点亮（琥珀色）、5x+闪光灯拍照正常。
- **真机实测**（debug 包）：1x 按钮可见 → 展开滑轨（1x/2x/3x/5x/10x）→ 点 5x 生效（按钮/滑块/预览同步放大）→ 闪光灯点按变琥珀色并照亮 → 5x+闪光灯拍照成功（照片 5x 裁剪正确 + 水印完整）→ 滑轨拖动 5x→1.5x 连续变焦生效。

### 16.2 时间格式可配置（watermark.time_format）

- 配置键 `watermark.time_format`，默认 `yyyy-MM-dd E HH:mm:ss`（`assets/config/default_config.json` 的 watermark 对象下同步新增）。
- `CameraActivity`：新增 `DEFAULT_TIME_FORMAT` 常量；`parseWatermark` 读 `time_format` 经 `sanitizeTimeFormat()`（trim / 空 / 长度>64 / `new SimpleDateFormat` 抛异常 → 回退默认值）；`getCurrentTimeText()` 按配置格式化（预览与拍照快照共用）；`buildVideoWatermarkJson` 透传 `time_format`。
- `WatermarkBitmapRenderer`（录像逐帧烧录）：`Ctx.timeFormat`，`buildRow` 的 time 分支按配置格式（`Locale.CHINA`）格式化，异常回退 `yyyy-MM-dd EEE HH:mm:ss`。
- 设置页：`setting.js` 新增 `createTimeFormatControl()`，在「水印设置」卡片「位置」之后插入「时间格式（年y 月M 日d 时H 分m 秒s 星期E）」：预设下拉（`yyyy-MM-dd E HH:mm:ss` / `yyyy:MM:dd E HH:mm:ss` / `yyyy/MM/dd E HH:mm:ss` / `yyyy.MM.dd E HH:mm:ss` / `yyyy年MM月dd日 E HH:mm:ss` / `yyyy-MM-dd HH:mm:ss` + `自定义…`）与自定义文本框双向联动，直接 `updateConfig('watermark.time_format', v)`；`index.html` 加 `.watermark-config .time-format-control` 样式。
- 注意：EXIF 时间固定 `yyyy:MM:dd HH:mm:ss`（标准），不随该配置变化。

### 16.3 修改水印日期/时间合法性校验（JS + 原生双层）

- 触发：改水印弹窗（`#wmedit_div`）点「确定」时，只校验 `type === 'time'` 的字段；留空（=隐藏该字段）不拦截；无法识别的纯文本不拦截。
- 规则（`view.js` 的 `validate_watermark_time_text()` 与 `PhotoWatermarkComposer.validateWatermarkTimeText()` 同逻辑，返回中文错误串）：
  - 日期 `YYYY-M-D`（分隔符 `-` `/` `:` `.` 或 年月日）：月 1-12、日 1~当月实际天数（公历闰年规则，2 月 28/29）；
  - 无年份 `X月Y日`（如 `12月33日`）：2 月按闰年上限 29 天避免误报；
  - 时间 `H:M(:S)`：时 ≤23、分 ≤59、秒 ≤59；**校验时间前先用日期正则把日期片段替换为空格**，避免 `2026:12:31` 被误配成 `26:12`；
  - **全角归一化（真机实测发现并修复）**：中文输入法（讯飞/Gboard 中文）常把 `-` `:` 输出成全角 `－`(U+FF0D) `：`(U+FF1A)，校验前先 `rawText.normalize('NFKC')`（JS）/ `Normalizer.normalize(text, Normalizer.Form.NFKC)`（Java）统一转半角再匹配，否则全角形式的非法日期/时间会被漏放。
- 双层：JS 层 `wmedit_apply` 循环校验，失败 `alert_fix(提示)` 直接 return 不提交；原生层 `PhotoWatermarkComposer.applyEdit` 合并 values 后对 `collectTimeKeys(wmJson)` 逐个校验，失败抛 `IOException(提示)` → JS 显示「修改水印失败：…」兜底。
- 配套：`PhotoWatermarkComposer.buildField(key,label,value,type)` 输出 `type` 字段；`view.js pic_edit_watermark` 写入 `input.dataset.type` 供校验识别时间字段。

### 16.4 本轮真机实测（小米 11 Ultra，debug 包）

| 场景 | 结果 |
|---|---|
| 设置页出现「时间格式」控件（预设下拉 + 自定义框，初值 `yyyy-MM-dd E HH:mm:ss`） | ✓ |
| 下拉选 `yyyy:MM:dd E HH:mm:ss` → 输入框联动同步 → 保存设置「配置保存成功」 | ✓ |
| 相机预览水印时间变 `2026:12:31 周四 00:18:11` | ✓ |
| 拍照快照同样按新格式烧录：`时间: 2026:12:31 周四 00:23:21` | ✓ |
| 改水印弹窗时间改 `2026－12－34 00：11：14`（讯飞全角输入）→ 拦截：`时间不合法：2026-12-34 中的日期 12月34日 不存在（2026年12月只有 31 天）`（修复全角漏放后） | ✓ |
| 时间改 `2026－12－31 25：11：14` → 拦截：`时间不合法：25:11:14 中的小时 25 不存在（应为 0-23）` | ✓ |
| 合法值（全角/半角均可）→「水印已修改」，照片重烧正确 | ✓ |
| 恢复默认时间格式 `yyyy-MM-dd E HH:mm:ss` → 预览恢复 `2026-12-31 周四 00:24:25` | ✓ |

### 16.5 构建产物（2026-12-31）

- 根目录 `FileCamera-release-20261231.apk`（13,954,952 字节，`CN=FileCamera`，SHA-256 `cd456cbf…6575fa`，与交付 jks 同密钥，可覆盖升级）
- 根目录 `FileCamera-debug-20261231.apk` / `filecamera-debug.apk`（18,232,304 字节，含本节全部改动）
- 旧的 `FileCamera-release-20261230.apk` / `FileCamera-debug-20261230.apk` 已被新日期版本替代移除。
- **小米 USB 安装踩坑**：MIUI「USB安装提示」倒计时弹窗会自动拒绝导致 `INSTALL_FAILED_USER_RESTRICTED`；需 `adb install` 期间自动点击弹窗「继续安装」（约 1.4s 后点 (410,2984)，可连点两次）。
- **真机 logcat 中文乱码**：PowerShell 管道按 GBK 解码 UTF-8；改为设备端 `logcat … > /sdcard/x.txt`，再 `adb pull` + `Get-Content -Encoding UTF8` 读取。

