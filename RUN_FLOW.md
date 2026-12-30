# 巡查相机（FileCamera）运行流程文档

> 本文档从应用启动入口开始，按调用顺序说明每个阶段「调用了什么方法、做了什么、为什么这么做」。
> 适合想了解整个 App 如何跑起来的开发者阅读。涉及的所有类都在
> `source/filecamera/app/src/main/java/com/filecamera/apk/` 下，H5 页面在
> `source/filecamera/app/src/main/assets/` 下。

---

## 0. 总览：两套体系 + 一座桥

Android 应用没有传统意义上的 `main()` 函数，**入口是 `AndroidManifest.xml` 里标注了
`android.intent.action.MAIN` + `android.intent.category.LAUNCHER` 的 Activity**。

本应用由两套体系组成：

| 体系 | 内容 | 入口 |
|---|---|---|
| 原生 Java 层 | 文件管理、SQLite 数据库、相机（Camera2）、水印合成、导入导出 | `MainActivity`、`CameraActivity` |
| H5 页面层 | 全部 UI（文件列表、图片查看器、设置页、弹窗） | `assets/index.html` + `assets/js/*.js` |

两层通过 WebView 的 `@JavascriptInterface` 互相调用，核心机制见第 3 节。

```
┌─────────────────────────── Android 系统启动 ───────────────────────────┐
│  AndroidManifest.xml                                                    │
│     └─ MainActivity（LAUNCHER）                                         │
│          └─ onCreate()                                                  │
│               └─ webView.loadUrl("https://appassets.../assets/index.html")│
│                    └─ index.html + js/*.js 初始化                        │
│                         └─ get_config() → updateTable("root") 首屏列表    │
└──────────────────────────────────────────────────────────────────────────┘
```

---

## 1. Android 启动入口：`AndroidManifest.xml` → `MainActivity`

`AndroidManifest.xml` 中声明了两个 Activity：

- `.MainActivity`：LAUNCHER 入口，里面只放了一个全屏 WebView（`R.layout.activity_main`）。
- `.CameraActivity`：自定义相机页（`exported=false`，由代码内部启动）。

### 1.1 `MainActivity.onCreate()` 调用顺序（`MainActivity.java` 第 754 行起）

| 顺序 | 调用 | 作用 |
|---|---|---|
| 1 | `setContentView(R.layout.activity_main)` | 加载只含 WebView 的布局 |
| 2 | `cleanupPendingMediaStoreRecords()` | 后台线程清理上次崩溃残留的 MediaStore `IS_PENDING` 幽灵记录 |
| 3 | `checkAndRequestPermissions()` | 弹出系统权限框：`CAMERA` + 精确定位 + 大致定位（`requestPermissionsLauncher`） |
| 4 | `clearCacheOnStartup()` | 后台线程清空 `file_camera/cache` 缓存目录 |
| 5 | `initLocationServices()` | 初始化 `LocationManager` 和 `locationListener`（**只创建对象，不请求更新**）。监听器收到定位后更新 `lat/lon/alt` 并通知 `backServer.updateGpsLocation()` |
| 6 | `initWebView()` | 找到 `R.id.webview`；开启 JS、DOM Storage、`textZoom=100`（防系统大字体打乱 H5）；固定 UA；接受 Cookie；**创建 `Android_js_bridge` 与 `FilePickerBridge` 两个桥对象** |
| 7 | `initDatabaseAndBackend()` | ① `DatabaseHelper.getInstance()`（SQLite 单例）② `new RoadDatabaseHelper()` ③ `new BackServer(webView, this)` ④ `new RoadApiHelper(this, webView)` ⑤ 把 4 个桥注册进 WebView：`addJavascriptInterface(jsBridge, "Android")`、`(filePickerBridge, "FilePicker")`、`(backServer, "backServer")`、`(roadApiHelper, "roadApi")` ⑥ `initializeDatabaseData()`：后台线程查 `dir` 表有没有 `root`，没有就 `createRootDirectory()` 插入「根目录」和「默认文件夹」 |
| 8 | `AppConfig.ensureDefaults(this)` | 首次启动把默认配置（水印配置、服务器地址/密钥、高德密钥）写入 SharedPreferences |
| 9 | `setupWebViewClients()` | ① 构建 `WebViewAssetLoader`：域名 `appassets.androidplatform.net`，把 `/assets/` `/icons/` `/app_data/` `/watermark_icon/` 映射到本地目录 ② `shouldInterceptRequest` 交给 AssetLoader（H5 就能用 https URL 读本地私有文件） ③ `shouldOverrideUrlLoading`：站内 URL 留在 WebView，外链交给系统浏览器 ④ `onPageFinished` 里尝试调用 JS 的 `onAndroidReady()`（H5 未定义则跳过） ⑤ `WebChromeClient` 处理全屏视频和 H5 的 `<input type=file>` |
| 10 | `restoreInstanceState(savedInstanceState)` | 仅配置变化重建时恢复状态 |
| 11 | `new FileImporter(this).scanPendingVideoDirs()` | 启动恢复：把录像中断留下的 `.part` 收尾入库 |
| 12 | `repairPendingTasks()` | 启动修复：重做上次没完成的导入/复制/删除任务（主线程同步，无提示） |
| 13 | `cleanImportTempDir()` / `cleanCopyTempDir()` | 清掉无主的导入/复制临时文件（**必须在修复之后**） |
| 14 | `webView.loadUrl(indexurl)` | 加载 H5 首屏：`https://appassets.androidplatform.net/assets/index.html` |

### 1.2 `MainActivity` 生命周期其他关键点

- `onResume()` → `startLocationUpdates()`：读 lastKnownLocation，再向 GPS / NETWORK 提供者注册更新（各 1 秒）。
  收到定位后若 `backServer != null` 会同步给 `BackServer` 的 GPS 缓存（拍照/编辑水印用）。
- `onKeyDown(KEYCODE_BACK)` → `webView.evaluateJavascript("window.phoneback()")`：
  返回键全部交给 H5 的 `window.phoneback()` 处理（关弹窗 → 回上级目录 → `window.Android.exitapp()`）。
- `onPause()`：停定位更新、flush Cookie。
- `onDestroy()`：销毁 WebView、移除定位监听（`DatabaseHelper` 是进程级单例不 close）。

---

## 2. H5 页面加载与初始化：`index.html`

### 2.1 `<script>` 加载顺序（`index.html` 第 2360 行起，全部同步脚本）

```
js/native.js        → nativeOpenFilePicker / nativeShareFile / nativeWatermarkEditLoad / nativeWatermarkEditApply …（桥的薄封装）
js/setting.js       → 设置页逻辑
js/key_manage.js    → 密钥管理页
js/road_data.js     → 路线数据
js/coordtransform.js→ 坐标转换（GCJ02/WGS84）
js/file_server.js   → 文件列表、updateTable 等
js/menu.js          → 左上角菜单（含“相机”按钮事件）
js/view.js          → 图片查看器、后期修改水印（pic_edit_watermark / wmedit_apply / refresh_current_picture）
js/android_part.js  → callAndroidMethod / handlePromiseCallback（桥的核心实现）、fix_picture 等
js/jszip.js         → zip 导出
js/exif.js          → 前端 EXIF 工具
```

顺序有意义：`native.js` 定义的函数要用到 `android_part.js` 里的
`callAndroidMethod`，但只在“被调用时”才解析，所以定义顺序不敏感；而
`view.js` 顶层有 `document.getElementById('wmedit_div').addEventListener(...)`，
因此它必须放在 `<body>` 元素之后（这些 script 正好都在 body 末尾）。

### 2.2 内联脚本的全局状态（`index.html` 第 2371 行起）

定义全局变量：`open_dir`（当前打开的目录，初始 `{id:'root'}`）、
`当前文件夹路径_arr`、`selectmap`（多选集合）、`addressurl` 等。

### 2.3 首屏初始化 `get_config()`（`index.html` 第 2402 行）

```
get_config()
 ├─ await load_server_config()       // 读取服务器地址/密钥配置（秘钥管理页保存的值，否则默认）
 ├─ initViewMode()                    // 初始化视图模式
 ├─ 读 localStorage('cover_display' / 'auto_get_road_data') 恢复复选框状态
 ├─ 若开启自动获取路线且配置齐全且距上次满 1 小时 → getRoadData(server_config.url, true)
 └─ await updateTable("root")        // ★ 渲染首屏文件列表
```

`updateTable(id)`（`file_server.js` 第 932 行）→ `get_index_by_id(id)` →
`callAndroidMethod(window.backServer, 'get_index_by_id', {...})` →
`BackServer.get_index_by_id()` 查 SQLite → `call_js_callback` 回调 → 生成表格行
（缩略图 URL 为 `https://appassets.androidplatform.net/icons/<real_icon_name>`，
 由 `setupWebViewClients` 里的 `InternalStoragePathHandler` 映射到 `files/icons/`）。

`window.phoneback`（`index.html` 第 2441 行）按顺序判断：密钥页 → 路线页 → 菜单 →
设置页 → 视频查看器 → 图片查看器 → 子目录返回 → `window.Android.exitapp()` 退出。

---

## 3. JS ↔ Java 桥接机制（核心）

### 3.1 JS 调 Java（Promise 化）

`android_part.js`：

```js
function callAndroidMethod(apiInterface, methodName, data) {
    return new Promise((resolve, reject) => {
        const taskId = get_id_by_time();                     // 毫秒时间戳 id
        promiseManager.set(taskId, { resolve, reject });     // 记入挂起表
        apiInterface[methodName](taskId, JSON.stringify(data)); // 直接调 Java 桥对象
    });
}
```

四个桥对象（主界面注册，见 1.1 第 7 步）：

| JS 对象 | Java 类 | 职责 |
|---|---|---|
| `window.Android` | `Android_js_bridge` | 退出应用、取剪贴板等杂项 |
| `window.FilePicker` | `FilePickerBridge` | 相机/文件选择、分享、配置读写、后期改水印、设置包导入导出 |
| `window.backServer` | `BackServer` | 文件/目录 CRUD、复制移动删除、导出、表查询、进度遮罩 |
| `window.roadApi` | `RoadApiHelper` | 路线数据接口 |

Java 侧每个 `@JavascriptInterface` 方法形如
`public void xxx(String task_id, String json_data)`，**方法体内起新线程** `new Thread(...)`
做 IO，完成后调 `call_js_callback(task_id, success, data, errorMessage)`。

### 3.2 Java 调回 JS

每个桥类都有一份 `call_js_callback`：

```java
// 统一在主线程把 JSON 拼成 window.handlePromiseCallback({...}) 后 evaluateJavascript
new Handler(Looper.getMainLooper()).post(() -> {
    JSONObject params = new JSONObject();
    params.put("id", task_id);
    params.put("success", success);
    if (data != null) params.put("data", data);
    if (error_message != null) params.put("errorMessage", error_message);
    webView.evaluateJavascript("window.handlePromiseCallback(" + params + ");", null);
});
```

`android_part.js` 中 `window.handlePromiseCallback` 按 `id` 从 `promiseManager` 取回
`resolve/reject`：`success=true` → `resolve(data)`；`success=false` 且带 `data` → `reject(data)`；
否则 `reject(errorMessage)`。

---

## 4. 打开自定义相机

### 4.1 H5 → `CameraActivity`

`menu.js` 左上角菜单点「相机」：

```js
let new_records = await nativeOpenFilePicker(true, 'customcamera', '*/*', open_dir.id);
// → callAndroidMethod(window.FilePicker, 'open', { type:'customcamera', dirId: open_dir.id, ... })
```

`FilePickerBridge.open()` → 按 `type` 分支 `startCustomCamera()`：

```java
Intent intent = new Intent(activity, CameraActivity.class);
intent.putExtra(CameraActivity.EXTRA_TARGET_DIR_ID, pendingTargetDirId);
customCameraLauncher.launch(intent);
```

### 4.2 `CameraActivity.onCreate()` 顺序（`CameraActivity.java` 第 352 行起）

| 顺序 | 调用 | 作用 |
|---|---|---|
| 1 | `setContentView(R.layout.activity_camera)` + `FLAG_KEEP_SCREEN_ON` | 相机页布局 + 常亮 |
| 2 | 读 `EXTRA_TARGET_DIR_ID` → `targetDirId`；`new FileImporter(this)` | 照片要入库的目标目录 |
| 3 | 注册 `OnBackPressedCallback` → `requestExit()` | 返回键 = 交付已拍照片并退出 |
| 4 | `WatermarkConfigManager.getInstance(this).getConfig()` | 读水印完整配置 JSON |
| 5 | `loadFlashMode()` / `loadCaptureTimer()` | 恢复上次闪光灯模式（关/开/自动）和延迟拍摄秒数（0/3/5/10） |
| 6 | `initViews()` | 绑定预览、快门、闪光、比例、倒计时、缩略图等控件与点击事件 |
| 7 | `new Camera2Controller(this, previewView, cameraListener)` | 创建 Camera2 控制器（TextureView 预览） |
| 8 | `initGestureDetectors()` / `initLocationServices()` / `initOrientationListener()` | 手势、定位、屏幕方向监听 |
| 9 | `new MediaActionSound().load(SHUTTER_CLICK)` | 预加载快门音（避免首次拍照延迟） |
| 10 | `parseConfig(configJson)` | 解析水印/相机/二维码/保存原图等配置 |
| 11 | `CameraSessionStore.beginSession(this)` | 开启拍照会话（本次拍摄记录收集到会话目录，退出时统一交付） |
| 12 | `loadInitialCaches()` + 天气/地址项检查 | 路线/地址/天气缓存 |
| 13 | `setupWatermarkPreview()`（当 `showWatermark=true`） | 用 View 搭建水印预览层（与最终合成同一套排版） |
| 14 | `requestPermissionsIfNeeded()` | 缺权限时申请（相机/位置/录音） |

### 4.3 预览启动

- `onResume()`：重读配置（`parseCamera` / `parseWatermark`）→ 定位无效时重置
  GPS 依赖数据 → 若权限齐全 `startCameraIfReady()`：
  ```java
  private void startCameraIfReady() {
      if (!allPermissionsGranted() || !isActivityResumed || previewView == null) return;
      startCamera();   // → camera2Controller.start()
  }
  ```
  随后 `startLocationUpdates()` 和 `uiUpdateHandler.post(uiUpdateRunnable)`（时间/坐标 UI 刷新循环）。
- `onPause()`：`camera2Controller.stop()`（或录像先收尾再停）；停定位、停 UI 循环。

---

## 5. 拍照全流程（含后期改水印的底图留存）

### 5.1 按下快门

```
用户点快门 → takePhoto()                                     （CameraActivity 第 1125 行）
 ├─ 录像模式 → startRecording()/stopRecording()
 ├─ 倒计时中 → cancelCountdown()
 ├─ isCaptureProcessing → 忽略（防连点踩踏）
 ├─ captureTimerSeconds > 0 → startCountdownCapture()（3/5/10 秒倒计时，归零后进同一下一步）
 └─ performPhotoCapture()                                    （第 1157 行）
```

`performPhotoCapture()` 的顺序经过精心安排（先提交曝光、再干主线程的活）：

| 顺序 | 调用 | 说明 |
|---|---|---|
| 1 | `createImageFile()` | 生成新照片临时文件（`<id>.jpg`） |
| 2 | **`camera2Controller.takePhoto(photoFile)`** | 先提交拍照请求，曝光/JPEG 写盘在相机线程异步进行（降低快门延迟） |
| 3 | `fileImporter.beginPhoto(photoFile, targetDirId, name)` | 等待回图间隙登记 pending 行（SQLite IO 放在提交之后）；若 `save_original` 开启再登记原图 `*_原图.jpg` |
| 4 | `captureStateSnapshot()` | **快门瞬间**抓拍当前水印位图、GPS、配置等到 `CapturedState`（所见即所得） |

### 5.2 相机回图

`Camera2Controller` 完成 JPEG 写盘后回调 `cameraListener` → `CameraActivity` 主线程
收到照片 → 调 `processCapturedImage(photoFile, state, ticket, originalTicket)`（第 1759 行，
**同步处理**：拍一张→存一张→恢复快门，时序最简单）：

```
processCapturedImage
 ├─ 1. prepareWatermarkEditData(photoFile, photoTicket, state)   ★ 后期改水印的数据准备
 │      ├─ 仅当 showWatermark && watermarkConfig != null
 │      ├─ mkdirs files/wm_edit/
 │      ├─ copyOriginalImage → files/wm_edit/<fileId>.base.jpg   （原始捕获 JPEG 副本，叠加水印之前）
 │      └─ buildPhotoWatermarkSnapshot → saveSnapshot → files/wm_edit/<fileId>.json
 │         （watermark/qrcode 完整配置 + show_watermark/show_qr/gps_valid/lat/lon/alt/
 │           front_camera/preview_w/preview_h/density/screen_longer_side + values 全部字段）
 ├─ 2. 原图备份（若 save_original）：copyOriginalImage → processImageOverlays(original, false)
 ├─ 3. processImageOverlays(photoFile, true, state)              // 旋转 → 叠加水印/QR → JPEG90+EXIF 写盘
 ├─ 4. syncAlbum 时 copyToDcim()
 ├─ 5. fileImporter.finishPhoto(photoTicket)                     // 正式入库（file 表 + 缩略图 icons/）
 ├─ 6. CameraSessionStore.addRecord(this, record)                // 记入本次会话
 ├─ 7. onSessionPhotoSaved(record)                               // 后台解码更新左下角缩略图
 └─ 8. onCaptureSaved(syncAlbum)                                 // 恢复快门、顶部提示“照片已保存”
```

`captureStateSnapshot` 里 `snapshotWatermarkValues()` 会存一份当时各字段的显示值，
`prepareWatermarkEditData` 又用 `snapshotAllWatermarkValues()` 复制 `watermmarkDataStore`
全部键（含 `time`、`_header_title`），保证快照 JSON 的 `values` 与照片上烧录的文字一致。

### 5.3 退出相机并交付

```
返回键 / 右上角退出 → requestExit()
 ├─ 录像中 / 正在存图 → pendingFinishAfterCapture = true，完成后再 finishWithSession()
 └─ finishWithSession()                                        （第 2108 行）
      ├─ 无记录 → setResult(RESULT_CANCELED); finish()
      └─ 有记录 → setResult(RESULT_OK, CameraSessionStore.buildResultIntent(this))
                  CameraSessionStore.closeSession(); finish()
```

回到 `MainActivity` 的 `customCameraLauncher` 回调 →
`FilePickerBridge.handleActivityResult(result, "custom_camera")`（第 626 行）：

```
handleActivityResult
 ├─ resultCode != OK → call_js_callback(taskId, true, null, "用户取消操作")
 └─ handleCustomCameraResult(data) → CameraSessionStore.parseRecords(data) → records 数组
      → call_js_callback(taskId, true, records, null)
```

H5 侧 `nativeOpenFilePicker` 的 Promise resolve 拿到 `new_records` →
`await updateTable(open_dir.id)` 刷新列表显示新照片。

---

## 6. 查看器与列表操作

- 列表行点击 → `view.js` 的查看器函数 → `picturediv.classList.add('expanded')`；
  大图 URL 用 `https://appassets.androidplatform.net/app_data/<real_file_name>`
  （由 AssetLoader 映射到 `files/app_data/`），文件名/按钮数据存在
  `#picturenamespan.dataset`（`id`、`real_file_name` 等）。
- 底部 5 个按钮：删除 / **编辑水印**（第 4 节新增）/ 地址 / 分享 / 导出。
- 列表多选删除：`delete_items` → `BackServer.delete_items` → `deleteFileBatch*`；
  单张删除：`delete_file_by_id`。两者都会调用
  `PhotoWatermarkComposer.deleteArtifacts(context, fileId)` 清理 `wm_edit` 附属文件。
- 复制/移动：`copyFile` → `PhotoWatermarkComposer.copyArtifacts(fromId, toId)` 带上底图与快照。
- 导入失败/丢弃路径：`FileImporter` 的 `abortPhoto/repairDelete/repairCopy/discardCopy/discard`
  都会 `deleteArtifacts` 防止孤儿文件。

---

## 7. 后期修改水印流程（新增功能）

### 7.1 打开编辑弹窗

```
用户点查看器“编辑水印”按钮（onclick='pic_edit_watermark()'）
 → view.js pic_edit_watermark()                                （view.js 第 991 行）
     ├─ haptic()
     ├─ 取 #picturenamespan.dataset.id → 调 nativeWatermarkEditLoad(id)
     │     → callAndroidMethod(window.FilePicker, 'watermarkEditLoad', { id })
     │     → FilePickerBridge.watermarkEditLoad(task_id, json) [new Thread]
     │     → PhotoWatermarkComposer.loadEditableFields(activity, fileId)
     │         ├─ 读 files/wm_edit/<id>.json（不存在 → editable=false, reason="该照片不支持修改水印"）
     │         └─ 收集可编辑字段：header title + body.content 各项 + foot.content 各项
     │            （每个字段 {key, label, value, type}，label 取配置里的 name；type 原样带出 content 项的 type，如 "time"，供改水印时间校验识别）
     │     → call_js_callback(task_id, true, { editable, fields }, null)
     ├─ editable=false → alert_fix(info.reason)
     └─ editable=true  → 动态生成 .wmedit_field 表单（input 带 dataset.key/type/original/value）
                         → #wmedit_div display:flex + win_modal + win_set.add('wmedit')
```

### 7.2 保存并重烧照片

```
用户改文字 → 点“确定”（委托监听 #wmedit_confirm_button）→ wmedit_apply()   （第 1047 行）
 ├─ wmedit_applying 防重入；收集 inputs → values{key:value}，与原值比较无变化则直接关闭
 ├─ 时间字段校验（dataset.type === 'time'）：validate_watermark_time_text() 校验
 │     日期/时间是否真实存在（先 normalize('NFKC') 把全角 －： 转半角；日期替换为空格后再测时:分:秒，
 │     避免 2026:12:31 被误当 26:12）→ 不合法 alert_fix(提示) 直接 return 不提交
 ├─ 禁用两按钮 → native_progress_show('正在修改水印…', '正在重新合成照片')
 ├─ await nativeWatermarkEditApply(id, values)
 │     → callAndroidMethod(window.FilePicker, 'watermarkEditApply', { id, values })
 │     → FilePickerBridge.watermarkEditApply(task_id, json) [new Thread]
 │     → PhotoWatermarkComposer.applyEdit(activity, fileId, values)     （第 275 行）
 │         ├─ 1) 校验：快照 + 底图存在；show_watermark；DB 行存在（取 real_file_name/name/oldIconName）
 │         │     合并 values（只接受快照里已有的键）→ collectTimeKeys(wmJson) 逐个
 │         │     调 validateWatermarkTimeText()（Java 端 NFKC 归一化同逻辑），失败抛 IOException 兜底
 │         ├─ 2) renderOverlayOnMain(...)：post 主线程用相机同款 View 排版重建水印位图
 │         │     （复刻 CameraActivity 的 calculateOverlayScale/X/Y、margin=round(10*density)）
 │         ├─ 3) 解码 base.jpg → 按 EXIF 旋转 + 前置镜像（与相机管线一致）
 │         ├─ 4) applyOverlay 按相机公式叠水印；show_qr && gpsValid 时重生成二维码叠上
 │         ├─ 5) 写临时文件 <real_file_name>.wmproc（JPEG 90 + fsync）→ 复制 20 个 EXIF TAG +
 │         │     orientation NORMAL + GPS → moveAtomically 原子替换 files/app_data/<real_file_name>
 │         ├─ 6) rebuildThumbnail：新文件名 <fileId>_icon_<时间戳>.png（绕开 WebView 缓存），
 │         │     UPDATE file SET real_icon_name=?, size=?，删除旧图标
 │         └─ 7) saveSnapshot 写回新 values（下次编辑看到新值）
 │         → call_js_callback(task_id, true, { id, real_file_name, icon_updated }, null)
 ├─ 成功后：wmedit_close() → native_progress_hide()
 ├─ await refresh_current_picture()      （第 1092 行）
 │     ├─ fetchblob(".../app_data/<real_file_name>?t="+Date.now())  // 加时间戳绕开缓存
 │     ├─ 新 blob URL → img.onload 时换 src → revoke 旧 blob
 │     └─ addressurl = 新地址 → reset_image(false)
 ├─ try { await updateTable(open_dir.id) }   // 刷新列表缩略图（新 real_icon_name）
 └─ await alert_fix('水印已修改')
```

失败时：`native_progress_hide()` + `alert_fix('修改水印失败：' + message)`，
按钮恢复可用（`finally`）。

### 7.3 数据落盘位置一览

| 文件 | 说明 |
|---|---|
| `files/app_data/<real_file_name>` | 带水印主图（烧录结果，重烧后原子替换） |
| `files/icons/` | 缩略图（编辑后换新文件名 `<id>_icon_<ts>.png`，旧文件删除） |
| `files/wm_edit/<fileId>.base.jpg` | 拍照瞬间留存的原始捕获底图（无水印） |
| `files/wm_edit/<fileId>.json` | 水印快照（完整配置 + GPS + 屏幕参数 + values） |

删除照片（`deleteFileBatch`、`dropRecordsWithMissingFile`、导入/修复各路径）都会
`deleteArtifacts` 清掉这两个附属文件；复制文件时 `copyArtifacts` 一并带上。

---

## 8. 一览：关键类职责

| 类 | 职责 |
|---|---|
| `MainActivity` | WebView 宿主、权限、定位、桥注册、启动修复 |
| `Android_js_bridge` | `window.Android` 杂项桥 |
| `FilePickerBridge` | `window.FilePicker`：相机/选文件/分享/配置/改水印/设置包 |
| `BackServer` | `window.backServer`：文件目录 CRUD、批量操作、导出、进度遮罩 |
| `RoadApiHelper` + `GaodeApi` | 路线/天气外部接口 |
| `CameraActivity` | 相机页：预览、拍照/录像、水印预览、照片入库交付 |
| `Camera2Controller` | Camera2 封装：会话、预览、闪光测光、拍照 |
| `CameraSessionStore` | 拍照会话记录的中转保存与交付 |
| `FileImporter` | 照片/文件入库、pending 任务、启动修复、缩略图生成 |
| `WatermarkConfigManager` | 水印配置读写（SharedPreferences） |
| `PhotoWatermarkComposer` | **后期修改水印**：快照读写、字段加载、重烧合成、缩略图重建、附属清理 |
| `DatabaseHelper` / `RoadDatabaseHelper` | SQLite 访问 |
| `WatermarkBitmapRenderer` | 渲染辅助（水印工具） |

---

## 9. 启动到首屏的时序简图

```
Android 系统
  │ 启动 LAUNCHER Activity
  ▼
MainActivity.onCreate()
  ├─ setContentView ─ 权限请求 ─ 清缓存 ─ 定位初始化
  ├─ initWebView ─ 创建 jsBridge / filePickerBridge
  ├─ initDatabaseAndBackend ─ 注册 4 个 JS 桥 ─ 建根目录(若无)
  ├─ AppConfig.ensureDefaults
  ├─ setupWebViewClients ─ AssetLoader(/assets /icons /app_data /watermark_icon)
  ├─ scanPendingVideoDirs ─ repairPendingTasks ─ 清临时目录
  └─ webView.loadUrl(https://appassets.androidplatform.net/assets/index.html)
        │
        ▼
   index.html ─ 加载 js/*.js ─ get_config()
                                  ├─ load_server_config()
                                  ├─ initViewMode()
                                  └─ updateTable("root")
                                        → callAndroidMethod(backServer,'get_index_by_id')
                                        → SQLite 查询 → call_js_callback
                                        → window.handlePromiseCallback → 渲染列表
MainActivity.onResume() ─ startLocationUpdates()（持续更新 GPS）
```
