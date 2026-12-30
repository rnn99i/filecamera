package com.filecamera.apk;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RelativeLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.exifinterface.media.ExifInterface;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.text.Normalizer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.GregorianCalendar;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 照片后期修改水印：底图/快照存取 + 按快照重新烧录水印与二维码。
 *
 * <p>照片水印一旦烧进像素就无法擦除，想事后改字必须保留「未烧录的底图」。
 * 相机拍照时（带水印）会把原始捕获另存为 {@code wm_edit/<fileId>.base.jpg}，
 * 并把当时的配置、字段值、二维码与版式参数写成 {@code wm_edit/<fileId>.json}。
 * 修改时用与相机预览完全相同的 View 渲染路径重建水印位图，再叠加到底图上，
 * 因此重新生成的照片与相机直出的排版一致。
 */
public class PhotoWatermarkComposer {

    private static final String TAG = "PhotoWatermarkComposer";
    private static final String EDIT_DIR_NAME = "wm_edit";
    private static final String BASE_SUFFIX = ".base.jpg";
    private static final String SNAPSHOT_SUFFIX = ".json";
    /** 日期片段：2026-12-31 / 2026:12:31 / 2026/12/31 / 2026.12.31 / 2026年12月31日 */
    private static final Pattern TIME_DATE_PATTERN = Pattern.compile(
            "(\\d{4})\\s*[-/:年.]\\s*(\\d{1,2})\\s*[-/:月.]\\s*(\\d{1,2})");
    /** 无年份的月日片段：12月33日 / 12月33号 */
    private static final Pattern TIME_MONTH_DAY_PATTERN = Pattern.compile(
            "(\\d{1,2})\\s*月\\s*(\\d{1,2})\\s*[日号]");
    /** 时间片段：25:00 / 12:60:99 */
    private static final Pattern TIME_CLOCK_PATTERN = Pattern.compile(
            "(\\d{1,2}):(\\d{1,2})(?::(\\d{1,2}))?");

    // region --- 底图与快照文件存取 ---

    static File editDir(Context context) {
        return new File(context.getFilesDir(), EDIT_DIR_NAME);
    }

    static File baseFile(Context context, String fileId) {
        return new File(editDir(context), fileId + BASE_SUFFIX);
    }

    static File snapshotFile(Context context, String fileId) {
        return new File(editDir(context), fileId + SNAPSHOT_SUFFIX);
    }

    /** 删除某张照片的编辑附属文件（底图 + 快照）；返回 true 表示都已清理干净。 */
    static boolean deleteArtifacts(Context context, String fileId) {
        if (fileId == null || fileId.isEmpty()) return true;
        File dir = editDir(context);
        boolean ok = deleteIfExists(new File(dir, fileId + BASE_SUFFIX));
        ok = deleteIfExists(new File(dir, fileId + SNAPSHOT_SUFFIX)) & ok;
        ok = deleteIfExists(new File(dir, fileId + SNAPSHOT_SUFFIX + ".tmp")) & ok;
        return ok;
    }

    /** 复制文件时带上编辑附属文件，让复制出来的照片也能继续改水印（失败不影响复制）。 */
    static void copyArtifacts(Context context, String fromId, String toId) {
        try {
            if (fromId == null || toId == null || fromId.isEmpty() || toId.isEmpty() || fromId.equals(toId)) return;
            File base = baseFile(context, fromId);
            File snap = snapshotFile(context, fromId);
            if (!base.isFile() || !snap.isFile()) return;
            File dir = editDir(context);
            if (!dir.isDirectory() && !dir.mkdirs()) return;
            copyFile(base, baseFile(context, toId));
            copyFile(snap, snapshotFile(context, toId));
        } catch (Throwable e) {
            Log.w(TAG, "复制水印编辑数据失败", e);
        }
    }

    private static boolean deleteIfExists(File file) {
        return file == null || !file.exists() || file.delete();
    }

    private static void copyFile(File from, File to) throws IOException {
        File dir = to.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("无法创建目录");
        }
        File tmp = new File(to.getAbsolutePath() + ".tmp");
        try {
            try (InputStream in = new FileInputStream(from);
                 FileOutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[8192];
                int len;
                while ((len = in.read(buf)) > 0) out.write(buf, 0, len);
                out.flush();
                out.getFD().sync();
            }
            moveAtomically(tmp, to);
        } finally {
            if (tmp.isFile()) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
    }

    private static void moveAtomically(File staged, File target) throws IOException {
        try {
            Files.move(staged.toPath(), target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            Files.move(staged.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** 原子写入一张照片的快照 JSON。 */
    static void saveSnapshot(Context context, String fileId, JSONObject snapshot) throws IOException {
        File dir = editDir(context);
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("无法创建水印编辑目录");
        File target = snapshotFile(context, fileId);
        File tmp = new File(dir, fileId + SNAPSHOT_SUFFIX + ".tmp");
        try {
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(snapshot.toString().getBytes(StandardCharsets.UTF_8));
                out.flush();
                out.getFD().sync();
            }
            moveAtomically(tmp, target);
        } finally {
            if (tmp.isFile()) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
    }

    static JSONObject readSnapshot(Context context, String fileId) throws Exception {
        File file = snapshotFile(context, fileId);
        if (!file.isFile()) throw new IOException("该照片不支持修改水印");
        byte[] data = new byte[(int) file.length()];
        try (FileInputStream in = new FileInputStream(file)) {
            int off = 0;
            while (off < data.length) {
                int read = in.read(data, off, data.length - off);
                if (read <= 0) break;
                off += read;
            }
        }
        return new JSONObject(new String(data, StandardCharsets.UTF_8));
    }

    // endregion

    // region --- 对前端提供的两个操作 ---

    /**
     * 读取某张照片可编辑的水印字段与当前值。
     * 返回 {@code {editable:false, reason}} 或 {@code {editable:true, fields:[{key,label,value}]}}。
     */
    static JSONObject loadEditableFields(Context context, String fileId) throws Exception {
        JSONObject result = new JSONObject();
        result.put("editable", false);
        if (fileId == null || fileId.isEmpty()) {
            result.put("reason", "无效的文件");
            return result;
        }
        if (!snapshotFile(context, fileId).isFile() || !baseFile(context, fileId).isFile()) {
            result.put("reason", "该照片不支持修改水印（仅相机拍摄且开启水印的照片可修改）");
            return result;
        }
        JSONObject snapshot = readSnapshot(context, fileId);
        JSONObject wmJson = snapshot.optJSONObject("watermark");
        if (!snapshot.optBoolean("show_watermark", false) || wmJson == null) {
            result.put("reason", "该照片没有可修改的水印文字");
            return result;
        }
        JSONObject values = snapshot.optJSONObject("values");
        if (values == null) values = new JSONObject();

        JSONArray fields = new JSONArray();
        for (String sectionName : new String[]{"header", "body", "foot"}) {
            JSONObject section = wmJson.optJSONObject(sectionName);
            if (section == null || !section.optBoolean("display", true)) continue;

            JSONObject title = section.optJSONObject("title");
            if (title != null && title.optBoolean("display", true)) {
                String key = "_" + sectionName + "_title";
                String label = title.optString("name", "");
                if (label.isEmpty()) label = "标题";
                String value = values.has(key) ? values.optString(key, "") : title.optString("value", "");
                fields.put(buildField(key, label, value, "title"));
            }

            JSONObject content = section.optJSONObject("content");
            if (content == null) continue;
            List<String> keys = new ArrayList<>();
            Iterator<String> it = content.keys();
            while (it.hasNext()) keys.add(it.next());
            final JSONObject contentRef = content;
            Collections.sort(keys, Comparator.comparingInt(k -> contentRef.optJSONObject(k) == null
                    ? 0 : contentRef.optJSONObject(k).optInt("index", 0)));
            for (String key : keys) {
                JSONObject item = content.optJSONObject(key);
                if (item == null || !item.optBoolean("display", true)) continue;
                String label = item.optString("name", "");
                if (label.isEmpty()) label = key;
                String value = values.has(key) ? values.optString(key, "") : item.optString("value", "");
                fields.put(buildField(key, label, value, item.optString("type", "")));
            }
        }
        if (fields.length() == 0) {
            result.put("reason", "该照片没有可修改的水印文字");
            return result;
        }
        result.put("editable", true);
        result.put("fields", fields);
        return result;
    }

    private static JSONObject buildField(String key, String label, String value, String type) throws Exception {
        JSONObject field = new JSONObject();
        field.put("key", key);
        field.put("label", label);
        field.put("value", value == null ? "" : value);
        field.put("type", type == null ? "" : type);
        return field;
    }

    /**
     * 按新值重新合成照片：重建水印与二维码 → 叠加到底图 → 重写 EXIF → 原子替换主图 →
     * 重建缩略图（换新文件名绕开 WebView 缓存）→ 写回快照。
     */
    static JSONObject applyEdit(Context context, String fileId, JSONObject newValues) throws Exception {
        if (fileId == null || fileId.isEmpty()) throw new IOException("无效的文件");
        File snapFile = snapshotFile(context, fileId);
        File base = baseFile(context, fileId);
        if (!snapFile.isFile() || !base.isFile()) throw new IOException("该照片不支持修改水印");
        JSONObject snapshot = readSnapshot(context, fileId);
        JSONObject wmJson = snapshot.optJSONObject("watermark");
        if (!snapshot.optBoolean("show_watermark", false) || wmJson == null) {
            throw new IOException("该照片没有可修改的水印文字");
        }

        DatabaseHelper db = DatabaseHelper.getInstance(context);
        JSONObject row = db.db_get("SELECT id, name, real_file_name, real_icon_name FROM file WHERE id = ?",
                new JSONArray().put(fileId));
        if (row == null) throw new IOException("照片不存在（可能已被删除）");
        String realFileName = row.isNull("real_file_name") ? null : row.optString("real_file_name", null);
        String displayName = row.isNull("name") ? "" : row.optString("name", "");
        String oldIconName = row.isNull("real_icon_name") ? null : row.optString("real_icon_name", null);
        if (realFileName == null || realFileName.isEmpty()) throw new IOException("照片文件不存在");
        File dataDir = new File(context.getFilesDir(), "app_data");
        File targetFile = new File(dataDir, realFileName);
        if (!targetFile.isFile()) throw new IOException("照片文件不存在或已被移动");

        // 合并字段值：只接受快照里已有的字段键，避免脏数据写进快照
        JSONObject values = snapshot.optJSONObject("values");
        if (values == null) {
            values = new JSONObject();
            snapshot.put("values", values);
        }
        if (newValues != null) {
            Set<String> allowed = collectAllowedKeys(wmJson, values);
            Iterator<String> keys = newValues.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                if (!allowed.contains(key)) continue;
                values.put(key, newValues.isNull(key) ? "" : newValues.optString(key, ""));
            }
        }

        // 时间字段兜底校验（前端弹窗也会校验）：日期/时间数字必须真实存在，非法则拒绝重绘
        for (String timeKey : collectTimeKeys(wmJson)) {
            String errMsg = validateWatermarkTimeText(values.optString(timeKey, ""));
            if (errMsg != null) throw new IOException(errMsg);
        }

        // 1) 参数取自拍摄瞬间的快照
        int previewW = snapshot.optInt("preview_w", 0);
        int previewH = snapshot.optInt("preview_h", 0);
        float density = (float) snapshot.optDouble("density", 3.0);
        if (density <= 0f) density = 3.0f;
        int screenLonger = snapshot.optInt("screen_longer_side", 0);
        if (screenLonger <= 0) {
            android.util.DisplayMetrics metrics = context.getResources().getDisplayMetrics();
            screenLonger = Math.max(metrics.widthPixels, metrics.heightPixels);
        }
        boolean frontCamera = snapshot.optBoolean("front_camera", false);
        boolean gpsValid = snapshot.optBoolean("gps_valid", false);
        double lat = snapshot.optDouble("lat", 0);
        double lon = snapshot.optDouble("lon", 0);
        double alt = snapshot.optDouble("alt", 0);

        // 2) 在 UI 线程用相机同款 View 渲染路径重建水印位图
        WmConfig wmConfig = parseWatermark(wmJson);
        Bitmap overlay = renderOverlayOnMain(context, wmConfig, values, density, previewW, previewH, screenLonger);
        if (overlay == null) throw new IOException("水印渲染失败");

        Bitmap originalBitmap = null;
        Bitmap rotatedBitmap = null;
        Bitmap finalBitmap = null;
        try {
            // 3) 解码底图（原始捕获副本），按 EXIF 旋转 + 前置镜像，与相机处理管线一致
            BitmapFactory.Options decodeOptions = new BitmapFactory.Options();
            decodeOptions.inPreferredConfig = Bitmap.Config.ARGB_8888;
            decodeOptions.inMutable = true;
            originalBitmap = BitmapFactory.decodeFile(base.getAbsolutePath(), decodeOptions);
            if (originalBitmap == null) throw new IOException("底图无法解码");

            ExifInterface oldExif = new ExifInterface(base.getAbsolutePath());
            int orientation = oldExif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            Matrix matrix = new Matrix();
            switch (orientation) {
                case ExifInterface.ORIENTATION_ROTATE_90: matrix.postRotate(90); break;
                case ExifInterface.ORIENTATION_ROTATE_180: matrix.postRotate(180); break;
                case ExifInterface.ORIENTATION_ROTATE_270: matrix.postRotate(270); break;
            }
            if (frontCamera) matrix.postScale(-1f, 1f);
            rotatedBitmap = Bitmap.createBitmap(originalBitmap, 0, 0,
                    originalBitmap.getWidth(), originalBitmap.getHeight(), matrix, true);
            if (rotatedBitmap != originalBitmap) originalBitmap.recycle();

            // 软件数字变焦（设备不支持变焦时）：与相机拍照管线一致，底图按中心裁剪
            float softwareZoom = (float) snapshot.optDouble("software_zoom", 1.0);
            if (softwareZoom > 1.01f) {
                int bw = rotatedBitmap.getWidth();
                int bh = rotatedBitmap.getHeight();
                int cw = Math.max(1, Math.round(bw / softwareZoom));
                int ch = Math.max(1, Math.round(bh / softwareZoom));
                Bitmap cropped = Bitmap.createBitmap(rotatedBitmap,
                        (bw - cw) / 2, (bh - ch) / 2, cw, ch);
                if (cropped != rotatedBitmap) {
                    rotatedBitmap.recycle();
                    rotatedBitmap = cropped;
                }
            }

            finalBitmap = rotatedBitmap;
            if (!finalBitmap.isMutable()) {
                Bitmap mutableCopy = finalBitmap.copy(Bitmap.Config.ARGB_8888, true);
                if (mutableCopy == null) throw new IOException("无法处理图片");
                finalBitmap.recycle();
                rotatedBitmap = mutableCopy;
                finalBitmap = mutableCopy;
            }

            // 4) 叠加水印与二维码（位置/缩放公式与相机拍照管线一致）
            finalBitmap = applyOverlay(finalBitmap, overlay, wmConfig.position, wmConfig.scale,
                    density, previewW, previewH, screenLonger);
            if (snapshot.optBoolean("show_qr", false) && gpsValid) {
                JSONObject qrJson = snapshot.optJSONObject("qrcode");
                if (qrJson != null) {
                    QrConfig qr = parseQrConfig(qrJson);
                    String qrContent = generateAmapUrl(lat, lon, "拍照位置");
                    int qrSize = Math.round(128 * qr.scale * density);
                    Bitmap qrBmp = generateQrCodeBitmap(qrContent, qrSize, qrSize, qr.padding, qr.radius, density);
                    if (qrBmp != null) {
                        finalBitmap = applyOverlay(finalBitmap, qrBmp, qr.position, 1.0f,
                                density, previewW, previewH, screenLonger);
                        qrBmp.recycle();
                    }
                }
            }

            // 5) 写临时文件（JPEG 90 + fsync），EXIF 与相机管线一致，最后原子替换
            File staged = new File(targetFile.getAbsolutePath() + ".wmproc");
            try {
                try (FileOutputStream out = new FileOutputStream(staged)) {
                    if (!finalBitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)) {
                        throw new IOException("照片编码失败");
                    }
                    out.flush();
                    out.getFD().sync();
                }
                ExifInterface newExif = new ExifInterface(staged.getAbsolutePath());
                copyExifTags(oldExif, newExif);
                newExif.setAttribute(ExifInterface.TAG_ORIENTATION, String.valueOf(ExifInterface.ORIENTATION_NORMAL));
                if (newExif.getAttribute(ExifInterface.TAG_DATETIME) == null) {
                    String ts = new SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.getDefault()).format(new Date());
                    newExif.setAttribute(ExifInterface.TAG_DATETIME, ts);
                    newExif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, ts);
                    newExif.setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, ts);
                }
                if (gpsValid) {
                    android.location.Location location = new android.location.Location("");
                    location.setLatitude(lat);
                    location.setLongitude(lon);
                    location.setAltitude(alt);
                    newExif.setGpsInfo(location);
                }
                newExif.saveAttributes();
                try (FileOutputStream out = new FileOutputStream(staged, true)) {
                    out.getFD().sync();
                }
                moveAtomically(staged, targetFile);
            } finally {
                if (staged.isFile()) {
                    //noinspection ResultOfMethodCallIgnored
                    staged.delete();
                }
            }
        } finally {
            if (overlay != null && !overlay.isRecycled()) overlay.recycle();
            if (originalBitmap != null && !originalBitmap.isRecycled()) originalBitmap.recycle();
            if (rotatedBitmap != null && !rotatedBitmap.isRecycled()) rotatedBitmap.recycle();
            if (finalBitmap != null && !finalBitmap.isRecycled()) finalBitmap.recycle();
        }

        // 6) 重建缩略图：换新文件名（<id>_icon_<时间戳>.png），让列表按新 URL 重新加载、不吃旧缓存
        String newIconName = rebuildThumbnail(context, fileId, targetFile, displayName);
        File iconDir = new File(context.getFilesDir(), "icons");
        if (newIconName != null) {
            db.db_run("UPDATE file SET real_icon_name = ?, size = ? WHERE id = ?",
                    new JSONArray().put(newIconName).put(targetFile.length()).put(fileId));
            if (oldIconName != null && !oldIconName.isEmpty() && !oldIconName.equals(newIconName)) {
                deleteIfExists(new File(iconDir, oldIconName));
            }
        } else {
            db.db_run("UPDATE file SET size = ? WHERE id = ?",
                    new JSONArray().put(targetFile.length()).put(fileId));
        }

        // 7) 写回快照（下次打开编辑页看到的是修改后的值）
        try {
            saveSnapshot(context, fileId, snapshot);
        } catch (Exception e) {
            Log.w(TAG, "保存水印快照失败: " + fileId, e);
        }

        JSONObject result = new JSONObject();
        result.put("id", fileId);
        result.put("real_file_name", realFileName);
        result.put("icon_updated", newIconName != null);
        return result;
    }

    private static Set<String> collectAllowedKeys(JSONObject wmJson, JSONObject values) {
        Set<String> allowed = new HashSet<>();
        Iterator<String> valueKeys = values.keys();
        while (valueKeys.hasNext()) allowed.add(valueKeys.next());
        for (String sectionName : new String[]{"header", "body", "foot"}) {
            JSONObject section = wmJson.optJSONObject(sectionName);
            if (section == null) continue;
            if (section.optJSONObject("title") != null) allowed.add("_" + sectionName + "_title");
            JSONObject content = section.optJSONObject("content");
            if (content != null) {
                Iterator<String> it = content.keys();
                while (it.hasNext()) allowed.add(it.next());
            }
        }
        return allowed;
    }

    /** 收集水印配置里所有 type=time 的字段 key。 */
    private static Set<String> collectTimeKeys(JSONObject wmJson) {
        Set<String> keys = new HashSet<>();
        for (String sectionName : new String[]{"header", "body", "foot"}) {
            JSONObject section = wmJson.optJSONObject(sectionName);
            if (section == null) continue;
            JSONObject content = section.optJSONObject("content");
            if (content == null) continue;
            Iterator<String> it = content.keys();
            while (it.hasNext()) {
                String key = it.next();
                JSONObject item = content.optJSONObject(key);
                if (item != null && "time".equals(item.optString("type", ""))) keys.add(key);
            }
        }
        return keys;
    }

    /**
     * 校验水印时间字段文本：只要出现了「年-月-日」「X月Y日」或「时:分:秒」数字片段就必须真实存在。
     * 合法（或无法判定为日期/时间的纯文本、空字符串）返回 null，否则返回中文错误描述。
     */
    static String validateWatermarkTimeText(String text) {
        if (text == null || text.trim().isEmpty()) return null;
        // 中文输入法常把 - : 等符号输出成全角（如 2026－12－33 00：11：14），先统一转半角再校验
        text = Normalizer.normalize(text, Normalizer.Form.NFKC);
        Matcher dateMatcher = TIME_DATE_PATTERN.matcher(text);
        while (dateMatcher.find()) {
            int year = Integer.parseInt(dateMatcher.group(1));
            int month = Integer.parseInt(dateMatcher.group(2));
            int day = Integer.parseInt(dateMatcher.group(3));
            if (month < 1 || month > 12) {
                return "时间不合法：" + dateMatcher.group(0) + " 中的月份 " + month + " 不存在（应为 1-12）";
            }
            int maxDay = new GregorianCalendar(year, month - 1, 1)
                    .getActualMaximum(Calendar.DAY_OF_MONTH);
            if (day < 1 || day > maxDay) {
                return "时间不合法：" + dateMatcher.group(0) + " 中的日期 " + month + "月" + day
                        + "日 不存在（" + year + "年" + month + "月只有 " + maxDay + " 天）";
            }
        }
        // 无年份的“X月Y日”：2月按闰年上限 29 天，避免误报
        Matcher monthDayMatcher = TIME_MONTH_DAY_PATTERN.matcher(text);
        while (monthDayMatcher.find()) {
            int month = Integer.parseInt(monthDayMatcher.group(1));
            int day = Integer.parseInt(monthDayMatcher.group(2));
            if (month < 1 || month > 12) {
                return "时间不合法：" + monthDayMatcher.group(0) + " 中的月份 " + month + " 不存在（应为 1-12）";
            }
            int maxDay = new GregorianCalendar(2024, month - 1, 1)
                    .getActualMaximum(Calendar.DAY_OF_MONTH);
            if (day < 1 || day > maxDay) {
                return "时间不合法：" + monthDayMatcher.group(0) + " 中的日期 " + month + "月" + day
                        + "日 不存在（" + month + "月只有 " + maxDay + " 天）";
            }
        }
        // 先剔除已校验过的日期片段，避免 2026:12:31 被当成 26:12 误报
        String rest = TIME_DATE_PATTERN.matcher(text).replaceAll(" ");
        Matcher clockMatcher = TIME_CLOCK_PATTERN.matcher(rest);
        while (clockMatcher.find()) {
            int hour = Integer.parseInt(clockMatcher.group(1));
            int minute = Integer.parseInt(clockMatcher.group(2));
            int second = clockMatcher.group(3) != null ? Integer.parseInt(clockMatcher.group(3)) : 0;
            if (hour > 23) {
                return "时间不合法：" + clockMatcher.group(0) + " 中的小时 " + hour + " 不存在（应为 0-23）";
            }
            if (minute > 59) {
                return "时间不合法：" + clockMatcher.group(0) + " 中的分钟 " + minute + " 不存在（应为 0-59）";
            }
            if (second > 59) {
                return "时间不合法：" + clockMatcher.group(0) + " 中的秒 " + second + " 不存在（应为 0-59）";
            }
        }
        return null;
    }

    private static String rebuildThumbnail(Context context, String fileId, File targetFile, String displayName) {
        try {
            byte[] iconBytes = FileImporter.iconMake(targetFile, displayName);
            if (iconBytes == null || iconBytes.length == 0) return null;
            File iconDir = new File(context.getFilesDir(), "icons");
            if (!iconDir.isDirectory() && !iconDir.mkdirs()) return null;
            String candidate = fileId + "_icon_" + System.currentTimeMillis() + ".png";
            File tmp = new File(iconDir, candidate + ".tmp");
            File out = new File(iconDir, candidate);
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(iconBytes);
                fos.flush();
                fos.getFD().sync();
            }
            moveAtomically(tmp, out);
            return candidate;
        } catch (Throwable e) {
            Log.w(TAG, "重建缩略图失败: " + fileId, e);
            return null;
        }
    }

    private static void copyExifTags(ExifInterface oldExif, ExifInterface newExif) {
        String[] tagsToCopy = {
                ExifInterface.TAG_DATETIME,
                ExifInterface.TAG_DATETIME_ORIGINAL,
                ExifInterface.TAG_DATETIME_DIGITIZED,
                ExifInterface.TAG_OFFSET_TIME,
                ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
                ExifInterface.TAG_OFFSET_TIME_DIGITIZED,
                ExifInterface.TAG_MAKE,
                ExifInterface.TAG_MODEL,
                ExifInterface.TAG_SOFTWARE,
                ExifInterface.TAG_FOCAL_LENGTH,
                ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
                ExifInterface.TAG_F_NUMBER,
                ExifInterface.TAG_EXPOSURE_TIME,
                ExifInterface.TAG_ISO_SPEED,
                ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
                ExifInterface.TAG_FLASH,
                ExifInterface.TAG_METERING_MODE,
                ExifInterface.TAG_WHITE_BALANCE,
                ExifInterface.TAG_SCENE_CAPTURE_TYPE,
                ExifInterface.TAG_DIGITAL_ZOOM_RATIO,
        };
        for (String tag : tagsToCopy) {
            String value = oldExif.getAttribute(tag);
            if (value != null) newExif.setAttribute(tag, value);
        }
    }

    // endregion

    // region --- 合成管线（与相机公式保持一致） ---

    /** 水印位图必须由 UI 线程的 View 绘制产生，这里投递到主线程并等待结果。 */
    private static Bitmap renderOverlayOnMain(final Context context, final WmConfig config,
                                              final JSONObject values, final float density,
                                              final int previewW, final int previewH,
                                              final int screenLonger) throws Exception {
        final Context appContext = context.getApplicationContext();
        final Bitmap[] out = new Bitmap[1];
        final Throwable[] error = new Throwable[1];
        Runnable job = () -> {
            try {
                OverlayBuilder builder = new OverlayBuilder(appContext, config, values, density);
                out[0] = builder.build(previewW, previewH, screenLonger);
            } catch (Throwable t) {
                error[0] = t;
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            job.run();
        } else {
            final CountDownLatch latch = new CountDownLatch(1);
            new Handler(Looper.getMainLooper()).post(() -> {
                try {
                    job.run();
                } finally {
                    latch.countDown();
                }
            });
            if (!latch.await(15, TimeUnit.SECONDS)) throw new IOException("水印渲染超时");
        }
        if (error[0] != null) throw new IOException("水印渲染失败: " + error[0].getMessage());
        return out[0];
    }

    private static Bitmap applyOverlay(Bitmap photo, Bitmap overlay, Position position, float scale,
                                       float density, int previewW, int previewH, int screenLonger) {
        Bitmap result = photo;
        if (!result.isMutable()) {
            result = photo.copy(Bitmap.Config.ARGB_8888, true);
            if (result == null) return photo;
            if (result != photo) photo.recycle();
        }
        Canvas canvas = new Canvas(result);
        float resolutionScale = calculateOverlayScale(result.getWidth(), result.getHeight(),
                previewW, previewH, screenLonger);
        Bitmap scaledOverlay = overlay;
        if (Math.abs(resolutionScale - 1.0f) > 0.01) {
            scaledOverlay = Bitmap.createScaledBitmap(overlay,
                    Math.max(1, (int) (overlay.getWidth() * resolutionScale)),
                    Math.max(1, (int) (overlay.getHeight() * resolutionScale)), true);
        }
        float x = calculateOverlayX(result.getWidth(), scaledOverlay.getWidth(), position, resolutionScale, density);
        float y = calculateOverlayY(result.getHeight(), scaledOverlay.getHeight(), position, resolutionScale, density);
        canvas.drawBitmap(scaledOverlay, x, y, null);
        if (scaledOverlay != overlay) scaledOverlay.recycle();
        return result;
    }

    private static float calculateOverlayScale(float photoWidth, float photoHeight,
                                               int previewWidth, int previewHeight, int screenLongerSide) {
        if (previewWidth == 0 || previewHeight == 0) {
            return Math.min(photoWidth / 1080f, photoHeight / 1920f);
        }
        float photoLongerSide = Math.max(photoWidth, photoHeight);
        float screenLonger = screenLongerSide > 0 ? screenLongerSide : Math.max(previewWidth, previewHeight);
        float previewLongerSide = Math.max(Math.max(previewWidth, previewHeight), screenLonger);
        if (previewLongerSide > 0) return photoLongerSide / previewLongerSide;
        return 1.0f;
    }

    private static float calculateOverlayX(float photoWidth, float overlayWidth, Position pos, float scale, float density) {
        float margin = Math.round(10 * density);
        if (pos != null && pos.left != null) return pos.left * scale + margin;
        if (pos != null && pos.right != null) return photoWidth - overlayWidth - (pos.right * scale) - margin;
        return margin;
    }

    private static float calculateOverlayY(float photoHeight, float overlayHeight, Position pos, float scale, float density) {
        float margin = Math.round(10 * density);
        if (pos != null && pos.top != null) return pos.top * scale + margin;
        if (pos != null && pos.bottom != null) return photoHeight - overlayHeight - (pos.bottom * scale) - margin;
        return margin;
    }

    private static String generateAmapUrl(double dlat, double dlon, String dname) {
        try {
            return "https://uri.amap.com/marker?position=" + dlon + "," + dlat + "&name="
                    + URLEncoder.encode(dname, "UTF-8") + "&coordinate=wgs84&callnative=1";
        } catch (UnsupportedEncodingException e) {
            return "";
        }
    }

    private static Bitmap generateQrCodeBitmap(String content, int width, int height,
                                               float[] padding, float[] radius, float density) {
        if (content.isEmpty() || width <= 0 || height <= 0) return null;
        try {
            Map<EncodeHintType, Object> hints = new HashMap<>();
            hints.put(EncodeHintType.MARGIN, 0);
            BitMatrix bitMatrix = new QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, width, height, hints);
            Bitmap qrBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            for (int x = 0; x < width; x++) for (int y = 0; y < height; y++)
                qrBitmap.setPixel(x, y, bitMatrix.get(x, y) ? Color.BLACK : Color.TRANSPARENT);
            int pL = Math.round(padding[0] * density), pT = Math.round(padding[1] * density);
            int pR = Math.round(padding[2] * density), pB = Math.round(padding[3] * density);
            int finalW = width + pL + pR, finalH = height + pT + pB;
            Bitmap finalBitmap = Bitmap.createBitmap(finalW, finalH, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(finalBitmap);
            Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            bgPaint.setColor(Color.WHITE);
            Path path = new Path();
            float r0 = radius[0] * density, r1 = radius[1] * density, r2 = radius[2] * density, r3 = radius[3] * density;
            float[] radii = {r0, r0, r1, r1, r2, r2, r3, r3};
            path.addRoundRect(new RectF(0, 0, finalW, finalH), radii, Path.Direction.CW);
            canvas.drawPath(path, bgPaint);
            canvas.drawBitmap(qrBitmap, pL, pT, null);
            qrBitmap.recycle();
            return finalBitmap;
        } catch (WriterException e) {
            return null;
        }
    }

    // endregion

    // region --- 水印 View 渲染（复刻相机预览的排版，保证重烧样式一致） ---

    /** 在离屏容器里按相机的方式搭建水印 View 并抓成位图。 */
    private static final class OverlayBuilder {
        private final Context ctx;
        private final WmConfig config;
        private final JSONObject values;
        private final float density;

        OverlayBuilder(Context ctx, WmConfig config, JSONObject values, float density) {
            this.ctx = ctx;
            this.config = config;
            this.values = values;
            this.density = density;
        }

        Bitmap build(int previewW, int previewH, int screenLonger) {
            LinearLayout container = new LinearLayout(ctx);
            container.setOrientation(LinearLayout.VERTICAL);

            List<Section> availableSections = new ArrayList<>();
            if (config.header != null && config.header.display) availableSections.add(config.header);
            if (config.body != null && config.body.display) availableSections.add(config.body);
            if (config.foot != null && config.foot.display) availableSections.add(config.foot);

            for (int i = 0; i < availableSections.size(); i++) {
                Section section = availableSections.get(i);
                boolean isFirst = (i == 0);
                boolean isLast = (i == availableSections.size() - 1);

                int[] padding;
                if (section == config.header) {
                    padding = new int[]{wmDp(0), wmDp(0), wmDp(0), wmDp(0)};
                } else {
                    padding = new int[]{wmDp(10), wmDp(4), wmDp(10), wmDp(4)};
                }
                ClippingFrameLayout sectionLayout = createSectionLayout(section, padding);
                if (sectionLayout != null) {
                    float rTL = wmPx(config.radius[0]);
                    float rTR = wmPx(config.radius[1]);
                    float rBR = wmPx(config.radius[2]);
                    float rBL = wmPx(config.radius[3]);
                    float topLeftRadius = isFirst ? rTL : 0;
                    float topRightRadius = isFirst ? rTR : 0;
                    float bottomRightRadius = isLast ? rBR : 0;
                    float bottomLeftRadius = isLast ? rBL : 0;
                    float[] radii = new float[]{
                            topLeftRadius, topLeftRadius, topRightRadius, topRightRadius,
                            bottomRightRadius, bottomRightRadius, bottomLeftRadius, bottomLeftRadius
                    };
                    sectionLayout.setCornerRadiiPx(radii);
                    if (sectionLayout.getChildCount() > 0) {
                        View child = sectionLayout.getChildAt(0);
                        if (child.getBackground() instanceof GradientDrawable) {
                            GradientDrawable background = (GradientDrawable) child.getBackground();
                            background.setCornerRadii(radii);
                        }
                    }
                    container.addView(sectionLayout);
                }
            }

            int maxW = previewW > 0 ? previewW : (screenLonger > 0 ? screenLonger : 1080);
            int maxH = previewH > 0 ? previewH : (screenLonger > 0 ? screenLonger : 1920);
            container.measure(View.MeasureSpec.makeMeasureSpec(maxW, View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST));
            int width = container.getMeasuredWidth();
            int height = container.getMeasuredHeight();
            if (width <= 0 || height <= 0) return null;
            container.layout(0, 0, width, height);

            Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            Path clipPath = new Path();
            float rTL = wmPx(config.radius[0]);
            float rTR = wmPx(config.radius[1]);
            float rBR = wmPx(config.radius[2]);
            float rBL = wmPx(config.radius[3]);
            float[] radii = {rTL, rTL, rTR, rTR, rBR, rBR, rBL, rBL};
            clipPath.addRoundRect(new RectF(0, 0, width, height), radii, Path.Direction.CW);
            canvas.clipPath(clipPath);
            container.draw(canvas);
            return bitmap;
        }

        private ClippingFrameLayout createSectionLayout(Section section, int[] padding) {
            LinearLayout contentLayout = new LinearLayout(ctx);
            contentLayout.setOrientation(LinearLayout.VERTICAL);
            contentLayout.setPadding(padding[0], padding[1], padding[2], padding[3]);

            boolean hasContent = false;
            if (section.icon != null || section.title != null) {
                View headerView = createHeaderView(section.icon, section.title);
                if (headerView != null) {
                    contentLayout.addView(headerView);
                    hasContent = true;
                }
            }
            List<WmItem> items = new ArrayList<>(section.content.values());
            Collections.sort(items, Comparator.comparingInt(o -> o.index));
            for (WmItem item : items) {
                View itemView = createContentItemView(item);
                if (itemView != null) {
                    contentLayout.addView(itemView);
                    hasContent = true;
                }
            }
            if (!hasContent) return null;

            ClippingFrameLayout clippingContainer = new ClippingFrameLayout(ctx);
            GradientDrawable background = new GradientDrawable();
            background.setColor(Color.argb(section.background[3], section.background[0],
                    section.background[1], section.background[2]));
            contentLayout.setBackground(background);
            clippingContainer.addView(contentLayout);
            return clippingContainer;
        }

        private View createHeaderView(WmItem icon, WmItem title) {
            LinearLayout rootHeaderLayout = new LinearLayout(ctx);
            rootHeaderLayout.setOrientation(LinearLayout.HORIZONTAL);
            rootHeaderLayout.setGravity(Gravity.CENTER_VERTICAL);

            boolean hasTitle = (title != null && !title.value.isEmpty());
            boolean hasIcon = (icon != null && icon.display);
            if (hasIcon) {
                int iconWidth = icon.width;
                int iconHeight = icon.height;
                if (iconWidth == 0 && iconHeight == 0) {
                    hasIcon = false;
                } else if (iconWidth == 0 && iconHeight != 0) {
                    rootHeaderLayout.setMinimumHeight(wmDp(iconHeight));
                    hasIcon = false;
                } else if (iconWidth != 0 && iconHeight == 0) {
                    hasIcon = false;
                }
            }
            if (!hasTitle && !hasIcon) return null;

            View iconView = null;
            if (hasIcon) {
                iconView = createIconView(icon);
                if (iconView == null) hasIcon = false;
            }

            View titleContainer = null;
            if (hasTitle) {
                RelativeLayout innerTitleContainer = new RelativeLayout(ctx);
                int p = wmDp(8);
                innerTitleContainer.setPadding(p, p, p, p);
                String titleText = getValue(title.id);
                if (titleText == null) titleText = title.value;
                TextView titleView = createTextView(titleText, title.color, title.size, Typeface.BOLD);
                RelativeLayout.LayoutParams titleParams = new RelativeLayout.LayoutParams(
                        RelativeLayout.LayoutParams.WRAP_CONTENT,
                        RelativeLayout.LayoutParams.WRAP_CONTENT);
                titleParams.addRule(RelativeLayout.CENTER_IN_PARENT);
                innerTitleContainer.addView(titleView, titleParams);
                titleContainer = innerTitleContainer;
            }

            String iconPos = (hasIcon && icon.position != null) ? icon.position : "left";
            if (hasIcon && hasTitle) {
                if ("right".equals(iconPos)) {
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f);
                    rootHeaderLayout.addView(titleContainer, lp);
                    rootHeaderLayout.addView(iconView);
                } else {
                    rootHeaderLayout.addView(iconView);
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f);
                    rootHeaderLayout.addView(titleContainer, lp);
                }
            } else if (hasTitle) {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                rootHeaderLayout.addView(titleContainer, lp);
            } else if (hasIcon) {
                if ("right".equals(iconPos)) {
                    View spacer = new View(ctx);
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, 0, 1.0f);
                    rootHeaderLayout.addView(spacer, lp);
                }
                rootHeaderLayout.addView(iconView);
            }
            return rootHeaderLayout;
        }

        private View createContentItemView(WmItem item) {
            String value = getValue(item.id);
            if (value == null) value = "";
            LinearLayout itemLayout = new LinearLayout(ctx);
            itemLayout.setOrientation(LinearLayout.HORIZONTAL);
            itemLayout.setPadding(0, wmPx(1), 0, wmPx(1));
            if (item.nameDisplay && !item.name.isEmpty()) {
                itemLayout.addView(createTextView(item.name + ": ", item.color, item.size, Typeface.BOLD));
            }
            TextView valueView = createTextView(value, item.color, item.size, Typeface.NORMAL);
            itemLayout.addView(valueView);
            return itemLayout;
        }

        private ImageView createIconView(WmItem icon) {
            try {
                Bitmap bitmap = loadBitmap(icon.value);
                if (bitmap == null) return null;
                ImageView imageView = new ImageView(ctx);
                int width = wmDp(icon.width);
                int height = wmDp(icon.height);
                if (width <= 0 || height <= 0) return null;
                Bitmap scaledBitmap = Bitmap.createScaledBitmap(bitmap, width, height, true);
                imageView.setImageBitmap(scaledBitmap);
                if (bitmap != scaledBitmap) bitmap.recycle();
                return imageView;
            } catch (Exception e) {
                Log.e(TAG, "创建图标失败", e);
                return null;
            }
        }

        private TextView createTextView(String text, int color, float size, int typefaceStyle) {
            TextView textView = new TextView(ctx);
            textView.setText(text);
            textView.setTextColor(color);
            textView.setTextSize(TypedValue.COMPLEX_UNIT_PX, wmDp(size));
            textView.setTypeface(Typeface.DEFAULT, typefaceStyle);
            textView.setMaxWidth(wmPx(AppConfig.MAX_WATERMARK_LINE_WIDTH_DP * config.scale));
            textView.setFontFeatureSettings("tnum");
            return textView;
        }

        private Bitmap loadBitmap(String path) {
            if (path == null || path.isEmpty()) return null;
            try {
                if (path.startsWith("file:///android_asset/")) {
                    return BitmapFactory.decodeStream(ctx.getAssets().open(path.substring(22)));
                } else if (path.startsWith("content://")) {
                    return BitmapFactory.decodeStream(ctx.getContentResolver().openInputStream(Uri.parse(path)));
                } else if (path.startsWith("file://")) {
                    return BitmapFactory.decodeFile(Uri.parse(path).getPath());
                } else {
                    return BitmapFactory.decodeFile(path);
                }
            } catch (Exception e) {
                Log.e(TAG, "加载图片失败: " + path, e);
                return null;
            }
        }

        private String getValue(String id) {
            if (values != null && values.has(id)) return values.optString(id, "");
            return null;
        }

        private int wmDp(float dp) {
            return Math.round(dp * config.scale * density);
        }

        private int wmPx(float dp) {
            return Math.round(dp * density);
        }
    }

    private static final class ClippingFrameLayout extends FrameLayout {
        private Path clipPath;
        private float[] cornerRadii;
        private final RectF rectF = new RectF();

        ClippingFrameLayout(@NonNull Context context) {
            super(context);
            clipPath = new Path();
            setWillNotDraw(false);
        }

        void setCornerRadiiPx(float[] radii) {
            this.cornerRadii = radii;
            updateClipPath();
            invalidate();
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            rectF.set(0, 0, w, h);
            updateClipPath();
        }

        private void updateClipPath() {
            if (cornerRadii != null && rectF.width() > 0 && rectF.height() > 0) {
                clipPath.reset();
                clipPath.addRoundRect(rectF, cornerRadii, Path.Direction.CW);
            }
        }

        @Override
        protected void dispatchDraw(Canvas canvas) {
            canvas.save();
            if (cornerRadii != null && !clipPath.isEmpty()) canvas.clipPath(clipPath);
            super.dispatchDraw(canvas);
            canvas.restore();
        }
    }

    // endregion

    // region --- 配置解析（与相机 parseWatermark 一致） ---

    private static WmConfig parseWatermark(JSONObject json) {
        WmConfig config = new WmConfig();
        config.scale = (float) json.optDouble("scale", 1.0);
        parseFloatArray(json, "radius", config.radius);
        if (json.has("position")) parsePosition(json.optJSONObject("position"), config.position);
        config.header = parseSection(json, "header");
        config.body = parseSection(json, "body");
        config.foot = parseSection(json, "foot");
        return config;
    }

    private static Section parseSection(JSONObject config, String sectionName) {
        JSONObject sectionObj = config.optJSONObject(sectionName);
        if (sectionObj == null) return null;
        Section section = new Section();
        if (sectionObj.has("display") && Boolean.FALSE.equals(sectionObj.opt("display"))) {
            section.display = false;
        }
        parseIntArray(sectionObj, "background", section.background);
        if (sectionObj.has("icon")) {
            section.icon = parseItem(sectionObj.optJSONObject("icon"));
            if (section.icon != null) section.icon.id = "_" + sectionName + "_icon";
        }
        if (sectionObj.has("title")) {
            section.title = parseItem(sectionObj.optJSONObject("title"));
            if (section.title != null) section.title.id = "_" + sectionName + "_title";
        }
        JSONObject contentObj = sectionObj.optJSONObject("content");
        if (contentObj != null) {
            Iterator<String> keys = contentObj.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                WmItem item = parseItem(contentObj.optJSONObject(key));
                if (item == null) continue;
                item.id = key;
                section.content.put(key, item);
            }
        }
        return section;
    }

    private static WmItem parseItem(JSONObject obj) {
        if (obj == null) return null;
        WmItem item = new WmItem();
        if (obj.has("display") && Boolean.FALSE.equals(obj.opt("display"))) item.display = false;
        item.name = obj.optString("name", "");
        item.type = obj.optString("type", "string");
        item.value = obj.optString("value", "");
        item.position = obj.optString("position", "left");
        item.nameDisplay = obj.optBoolean("name_display", false);
        item.index = obj.optInt("index", 0);
        try {
            item.color = Color.parseColor(obj.optString("color", "#FFFFFF"));
        } catch (Exception e) {
            item.color = Color.WHITE;
        }
        item.size = (float) obj.optDouble("size", 16);
        item.width = obj.optInt("width", 24);
        item.height = obj.optInt("height", 24);
        return item;
    }

    private static QrConfig parseQrConfig(JSONObject json) {
        QrConfig config = new QrConfig();
        config.scale = (float) json.optDouble("scale", 1.0);
        if (json.has("position")) parsePosition(json.optJSONObject("position"), config.position);
        if (json.has("radius")) parseFloatArray(json, "radius", config.radius);
        if (json.has("padding")) parseFloatArray(json, "padding", config.padding);
        return config;
    }

    private static void parsePosition(JSONObject json, Position position) {
        if (json == null) return;
        if (json.has("left")) position.left = (float) json.optDouble("left", 0);
        if (json.has("top")) position.top = (float) json.optDouble("top", 0);
        if (json.has("right")) position.right = (float) json.optDouble("right", 0);
        if (json.has("bottom")) position.bottom = (float) json.optDouble("bottom", 0);
    }

    private static void parseFloatArray(JSONObject obj, String key, float[] array) {
        JSONArray jsonArray = obj.optJSONArray(key);
        if (jsonArray == null) return;
        for (int i = 0; i < Math.min(array.length, jsonArray.length()); i++) {
            array[i] = (float) jsonArray.optDouble(i, array[i]);
        }
    }

    private static void parseIntArray(JSONObject obj, String key, int[] array) {
        JSONArray jsonArray = obj.optJSONArray(key);
        if (jsonArray == null) return;
        for (int i = 0; i < Math.min(array.length, jsonArray.length()); i++) {
            array[i] = jsonArray.optInt(i, array[i]);
        }
    }

    // endregion

    // region --- 数据结构 ---

    private static class WmConfig {
        float scale = 1.0f;
        float[] radius = {8, 8, 8, 8};
        Position position = new Position();
        Section header, body, foot;
    }

    private static class QrConfig {
        float scale = 1.0f;
        Position position = new Position();
        float[] radius = {4, 4, 4, 4};
        float[] padding = {4, 4, 4, 4};
    }

    private static class Position {
        Float left, top, right, bottom;
    }

    private static class Section {
        boolean display = true;
        int[] background = {0, 0, 0, 0};
        WmItem icon, title;
        Map<String, WmItem> content = new HashMap<>();
    }

    private static class WmItem {
        String id;
        boolean display = true;
        String name = "", type = "string", value = "", position = "left";
        boolean nameDisplay = false;
        int index = 0, color = Color.WHITE, width = 24, height = 24;
        float size = 16;
    }

    // endregion
}
