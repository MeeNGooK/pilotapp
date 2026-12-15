package com.meengook.videoduplicates;

import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;

public class ScanService extends Service {
    static final class State {
        final boolean running, resumable, deep;
        final String label, detail, file;
        final int done, total;
        final List<Group> groups;

        State(boolean running, boolean resumable, boolean deep, String label, String detail,
              String file, int done, int total, List<Group> groups) {
            this.running = running;
            this.resumable = resumable;
            this.deep = deep;
            this.label = label;
            this.detail = detail;
            this.file = file;
            this.done = done;
            this.total = total;
            this.groups = groups;
        }
    }

    static volatile State state;
    private static volatile ScanService active;
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static final int SIDE = 16;
    private static final String CHANNEL = "scan";
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean cancelRequested;
    private volatile boolean timedOut;
    private boolean deep;
    private SQLiteDatabase cache;
    private int phase = 1;
    private int done, total, libraryCount, decoded, reused, unreadable;
    private long compared, lastUpdate;
    private String file = "";
    private String frameStep = "";
    private String stage = "미디어 목록 읽기";

    static void pause() {
        ScanService service = active;
        if (service != null) service.cancelRequested = true;
    }

    private static SharedPreferences checkpoint(Context context) {
        return context.getSharedPreferences("scan_checkpoint", MODE_PRIVATE);
    }

    static boolean savedMode(Context context) { return checkpoint(context).getBoolean("deep", false); }

    static String savedProgress(Context context) {
        SharedPreferences prefs = checkpoint(context);
        return prefs.getBoolean("pending", false) ? prefs.getString("detail", "") : "";
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (active == this) return START_NOT_STICKY;
        deep = intent != null && intent.getBooleanExtra("deep", false);
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "동영상 검사", NotificationManager.IMPORTANCE_LOW));
        try {
            Notification initial = notification("미디어 목록 읽기", 0, 0);
            int type = Build.VERSION.SDK_INT >= 35 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
                : ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
            startForeground(1, initial, type);
        } catch (RuntimeException error) {
            state = new State(false, true, deep, "백그라운드 검사를 시작할 수 없습니다.",
                savedProgress(this), "", 0, 0, null);
            stopSelf();
            return START_NOT_STICKY;
        }
        active = this;
        publish();
        WORKER.execute(this::runScan);
        return START_NOT_STICKY;
    }

    @Override public void onTimeout(int startId, int fgsType) {
        timedOut = true;
        cancelRequested = true;
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override public void onDestroy() {
        if (active == this) cancelRequested = true;
        super.onDestroy();
    }

    private Notification notification(String detail, int done, int total) {
        PendingIntent open = PendingIntent.getActivity(this, 0,
            new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setContentTitle(deep ? "동영상 정밀 검사" : "동영상 빠른 검사")
            .setContentText(detail)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(total, done, total == 0)
            .build();
    }

    private String stageProgress() {
        return phase + "/" + (deep ? 5 : 4) + "  " + stage
            + (total == 0 ? "" : "  " + done + "/" + total) + frameStep;
    }

    private String detail() {
        return stageProgress() + "\n영상 " + libraryCount + "개 · 비교 " + compared + "쌍 · 프레임 추출 "
            + decoded + "회\n저장값 재사용 " + reused + "회 · 읽기 실패 " + unreadable + "건";
    }

    private void publish() {
        if (active != this || timedOut) return;
        lastUpdate = SystemClock.elapsedRealtime();
        String detail = detail();
        state = new State(true, false, deep, cancelRequested ? "일시정지 중…" : "검사 중",
            detail, file, done, total, null);
        checkpoint(this).edit().putBoolean("pending", true).putBoolean("deep", deep)
            .putString("detail", detail).apply();
        getSystemService(NotificationManager.class).notify(1, notification(stageProgress(), done, total));
    }

    private void publishIfDue() {
        if (SystemClock.elapsedRealtime() - lastUpdate >= 350) publish();
    }

    private void stage(int number, String label, int items) throws InterruptedException {
        checkCancel();
        phase = number;
        stage = label;
        done = 0;
        total = items;
        file = "";
        frameStep = "";
        publish();
    }

    private void finish(String label, boolean resumable, List<Group> groups) {
        main.post(() -> {
            if (active != this) return;
            String detail = detail();
            checkpoint(this).edit().putBoolean("pending", resumable).putBoolean("deep", deep)
                .putString("detail", detail).apply();
            state = new State(false, resumable, deep, label, detail, "", done, total, groups);
            active = null;
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        });
    }

    private byte[] readCache(Video video, String kind) {
        if (video.cacheKey == null) return null;
        try (Cursor cursor = cache.rawQuery("SELECT value FROM fingerprints WHERE file = ? AND kind = ?",
                new String[]{video.cacheKey, kind})) {
            return cursor.moveToFirst() ? cursor.getBlob(0) : null;
        }
    }

    private void writeCache(Video video, String kind, byte[] value) {
        if (video.cacheKey == null) return;
        ContentValues row = new ContentValues();
        row.put("file", video.cacheKey);
        row.put("kind", kind);
        row.put("value", value);
        cache.insertWithOnConflict("fingerprints", null, row, SQLiteDatabase.CONFLICT_REPLACE);
    }

    private String hash(Video video, boolean full) throws InterruptedException {
        String kind = full ? "full" : "sample";
        byte[] saved = readCache(video, kind);
        if (saved != null) {
            reused++;
            return new String(saved, java.nio.charset.StandardCharsets.US_ASCII);
        }
        String value = full ? sha256(video.uri) : partialHash(video);
        checkCancel();
        if (value != null) writeCache(video, kind, value.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        else if (full) unreadable++;
        return value;
    }

    private void runScan() {
        PowerManager power = getSystemService(PowerManager.class);
        PowerManager.WakeLock cpu = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VideoDuplicates:scan");
        try (SQLiteDatabase database = openOrCreateDatabase("fingerprints_v1.db", MODE_PRIVATE, null)) {
            cpu.acquire();
            cache = database;
            cache.execSQL("CREATE TABLE IF NOT EXISTS fingerprints (file TEXT, kind TEXT, value BLOB, PRIMARY KEY(file, kind))");
            stage(1, "미디어 목록 읽기", 0);
            List<Video> videos = queryVideos();
            libraryCount = videos.size();
            Map<Long, List<Video>> sizes = new HashMap<>();
            for (Video v : videos) sizes.computeIfAbsent(v.bytes, key -> new ArrayList<>()).add(v);

            int sampleCount = 0;
            for (List<Video> bucket : sizes.values()) if (bucket.size() > 1) sampleCount += bucket.size();
            stage(2, "앞뒤 바이트 비교", sampleCount);
            List<Video> fullCandidates = new ArrayList<>();
            for (List<Video> bucket : sizes.values()) {
                if (bucket.size() < 2) continue;
                Map<String, List<Video>> samples = new HashMap<>();
                boolean needsFallback = false;
                for (Video v : bucket) {
                    checkCancel();
                    file = v.name == null ? "" : v.name;
                    publishIfDue();
                    String key = hash(v, false);
                    if (key == null) needsFallback = true;
                    else samples.computeIfAbsent(key, ignored -> new ArrayList<>()).add(v);
                    done++;
                }
                if (needsFallback) fullCandidates.addAll(bucket);
                else for (List<Video> sameSample : samples.values())
                    if (sameSample.size() > 1) fullCandidates.addAll(sameSample);
            }

            stage(3, "전체 SHA-256 확인", fullCandidates.size());
            for (Video v : fullCandidates) {
                checkCancel();
                file = v.name == null ? "" : v.name;
                publishIfDue();
                v.hash = hash(v, true);
                done++;
            }
            Map<String, Group> exact = new HashMap<>();
            List<Group> candidates = new ArrayList<>();
            for (Video v : videos) {
                Group group = v.hash == null ? null : exact.get(v.hash);
                if (group != null) group.videos.add(v);
                else {
                    group = new Group(v);
                    candidates.add(group);
                    if (v.hash != null) exact.put(v.hash, group);
                }
            }

            List<Group> merged = deep ? compareVideos(candidates) : candidates;
            List<Group> found = new ArrayList<>();
            for (Group group : merged) if (group.videos.size() > 1) found.add(group);
            stage(deep ? 5 : 4, "결과 정보 읽기", found.size());
            for (Group group : found) {
                for (Video v : group.videos) {
                    checkCancel();
                    file = v.name == null ? "" : v.name;
                    publishIfDue();
                    inspect(v);
                }
                if (group.exact) group.keep = Collections.max(group.videos,
                    Comparator.comparingLong((Video v) -> (long) v.width * v.height)
                        .thenComparingLong(v -> v.bytes));
                done++;
            }
            found.sort(Comparator.comparingInt((Group group) -> group.videos.size()).reversed());
            checkCancel();
            finish("검사 완료", false, found);
        } catch (InterruptedException ignored) {
            finish("검사가 일시정지됐습니다. 저장된 검사에서 이어갈 수 있습니다.", true, null);
        } catch (Exception error) {
            finish("검사가 중단됐습니다. 동영상 접근 권한을 확인하고 다시 시도하세요.", true, null);
            android.util.Log.w("VideoDuplicateScan", "Scan interrupted by error", error);
        } finally {
            if (cpu.isHeld()) cpu.release();
        }
    }

    private List<Group> compareVideos(List<Group> candidates) throws InterruptedException {
        candidates.sort(Comparator.comparingLong(g -> g.keep.durationMs));
        stage(4, "길이와 프레임 비교", candidates.size());
        List<Group> merged = new ArrayList<>();
        for (Group incoming : candidates) {
            checkCancel();
            Video video = incoming.keep;
            file = video.name == null ? "" : video.name;
            Group match = null;
            for (int j = merged.size() - 1; j >= 0; j--) {
                checkCancel();
                Group existing = merged.get(j);
                if (video.durationMs - existing.keep.durationMs > 1500) break;
                if (!compatibleShape(existing.keep, video)) continue;
                compared++;
                if (similar(existing.keep, video)) { match = existing; break; }
            }
            if (match == null) merged.add(incoming);
            else {
                match.videos.addAll(incoming.videos);
                match.exact = false;
            }
            done++;
            publishIfDue();
        }
        return merged;
    }

    private boolean compatibleShape(Video a, Video b) {
        if (a.width <= 0 || a.height <= 0 || b.width <= 0 || b.height <= 0) return true;
        double first = (double) Math.max(a.width, a.height) / Math.min(a.width, a.height);
        double second = (double) Math.max(b.width, b.height) / Math.min(b.width, b.height);
        return Math.abs(first - second) / Math.max(first, second) <= 0.12;
    }

    static class Video {
        Uri uri;
        String name;
        String folder;
        long bytes;
        long durationMs;
        long modifiedSeconds;
        int width;
        int height;
        String fps = "?";
        String audio = "?";
        String hash;
        byte[][] frames;
        boolean[] frameAttempted;
        String cacheKey;
        Video(Uri uri, String name, String folder, long bytes, long durationMs, int width, int height, long modifiedSeconds) {
            this.uri = uri; this.name = name; this.folder = folder; this.bytes = bytes;
            this.durationMs = durationMs; this.width = width; this.height = height;
            this.modifiedSeconds = modifiedSeconds;
        }
    }

    static class Group {
        final List<Video> videos = new ArrayList<>();
        Video keep;
        boolean exact;
        Group(Video video) { videos.add(video); keep = video; exact = true; }
    }

    private void checkCancel() throws InterruptedException {
        if (cancelRequested || Thread.currentThread().isInterrupted()) throw new InterruptedException();
    }

    // Exact duplicates always share both sampled regions. A unique sample in a
    // same-size bucket therefore does not need a full-file read.
    private String partialHash(Video video) {
        try {
            ParcelFileDescriptor fd = getContentResolver().openFileDescriptor(video.uri, "r");
            if (fd == null) return null;
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (ParcelFileDescriptor.AutoCloseInputStream stream = new ParcelFileDescriptor.AutoCloseInputStream(fd)) {
                FileChannel channel = stream.getChannel();
                if (channel.size() != video.bytes) return null;
                byte[] bytes = new byte[64 * 1024];
                for (long offset : new long[]{0, Math.max(0, video.bytes - bytes.length)}) {
                    channel.position(offset);
                    ByteBuffer buffer = ByteBuffer.wrap(bytes);
                    while (buffer.hasRemaining() && channel.read(buffer) > 0) { }
                    if (buffer.position() != Math.min(video.bytes, bytes.length)) return null;
                    md.update(bytes, 0, buffer.position());
                }
                return hex(md.digest());
            }
        } catch (Exception e) { return null; }
    }

    private List<Video> queryVideos() {
        List<Video> videos = new ArrayList<>();
        String[] columns = {MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.SIZE, MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.WIDTH, MediaStore.Video.Media.HEIGHT,
            MediaStore.Video.Media.DATE_MODIFIED, MediaStore.Video.Media.RELATIVE_PATH,
            MediaStore.MediaColumns.GENERATION_MODIFIED, MediaStore.MediaColumns.VOLUME_NAME};
        try (Cursor cursor = getContentResolver().query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                columns, null, null, null)) {
            if (cursor == null) throw new IllegalStateException("갤러리를 읽을 수 없습니다");
            Map<String, String> versions = new HashMap<>();
            while (cursor.moveToNext()) {
                long size = cursor.getLong(2);
                if (size <= 0) continue;
                Video video = new Video(ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    cursor.getLong(0)), cursor.getString(1), cursor.getString(7), size, cursor.getLong(3),
                    cursor.getInt(4), cursor.getInt(5), cursor.getLong(6));
                String volume = cursor.getString(9);
                if (volume != null) {
                    String version = versions.computeIfAbsent(volume, v -> MediaStore.getVersion(this, v));
                    if (version != null) video.cacheKey = volume + ":" + version + ":" + video.uri
                        + ":" + cursor.getLong(8) + ":" + size + ":" + video.modifiedSeconds + ":" + video.durationMs;
                }
                videos.add(video);
            }
        }
        return videos;
    }

    private String sha256(Uri uri) {
        try (InputStream input = getContentResolver().openInputStream(uri)) {
            if (input == null) return null;
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[128 * 1024];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (cancelRequested) return null;
                md.update(buffer, 0, count);
            }
            return hex(md.digest());
        } catch (Exception e) { return null; }
    }

    private String hex(byte[] digest) {
        StringBuilder hex = new StringBuilder();
        for (byte b : digest) hex.append(String.format(Locale.US, "%02x", b & 255));
        return hex.toString();
    }

    private boolean similar(Video a, Video b) {
        if (a.durationMs < 3000 || b.durationMs < 3000) return false;
        int matched = 0;
        boolean middleMatched = false;
        // Decode in order of cost: first frame, middle, then near the end.
        // Stop as soon as an informative frame differs.
        for (int i = 0; i < 3; i++) {
            byte[] x = frameAt(a, i), y = frameAt(b, i);
            if (x == null || y == null || variance(x) < 50 || variance(y) < 50) continue;
            if (distance(x, y) > x.length / 8 || meanError(x, y) > 18) return false;
            if (i == 1) middleMatched = true;
            matched++;
        }
        // Uniform/black frames do not count as evidence of duplication.
        return middleMatched && matched >= 2;
    }

    private int meanError(byte[] a, byte[] b) {
        int sum = 0;
        for (int i = 0; i < a.length; i++) sum += Math.abs((a[i] & 255) - (b[i] & 255));
        return sum / a.length;
    }

    private byte[] frameAt(Video video, int index) {
        if (cancelRequested) return null;
        if (video.frames == null) {
            video.frames = new byte[3][];
            video.frameAttempted = new boolean[3];
        }
        if (video.frameAttempted[index]) return video.frames[index];
        video.frameAttempted[index] = true;
        if (cancelRequested) return null;
        byte[] saved = readCache(video, "frame" + index);
        if (saved != null) {
            reused++;
            return video.frames[index] = saved;
        }
        decoded++;
        file = video.name == null ? "" : video.name;
        frameStep = index == 0 ? " · 시작 장면" : index == 1 ? " · 중간 장면" : " · 끝쪽 장면";
        publishIfDue();
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(this, video.uri);
            long us = index == 0 ? 0 : video.durationMs * (index == 1 ? 5L : 9L) * 100;
            Bitmap bitmap = retriever.getScaledFrameAtTime(us,
                index == 0 ? MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                    : MediaMetadataRetriever.OPTION_CLOSEST, SIDE, SIDE);
            if (bitmap == null) { unreadable++; return null; }
            Bitmap normalized = Bitmap.createScaledBitmap(bitmap, SIDE, SIDE, true);
            byte[] luma = new byte[SIDE * SIDE];
            for (int y = 0; y < SIDE; y++) for (int x = 0; x < SIDE; x++) {
                int pixel = normalized.getPixel(x, y);
                luma[y * SIDE + x] = (byte) (((pixel >> 16 & 255) * 299
                    + (pixel >> 8 & 255) * 587 + (pixel & 255) * 114) / 1000);
            }
            if (normalized != bitmap) normalized.recycle();
            bitmap.recycle();
            video.frames[index] = luma;
            if (!cancelRequested) writeCache(video, "frame" + index, luma);
        } catch (Exception ignored) { unreadable++; }
        finally { try { retriever.release(); } catch (Exception ignored) { } }
        return video.frames[index];
    }

    private void inspect(Video video) {
        byte[] saved = readCache(video, "details");
        if (saved != null) {
            String[] fields = new String(saved, java.nio.charset.StandardCharsets.UTF_8).split("\n", 2);
            video.fps = fields[0];
            video.audio = fields[1];
            reused++;
            return;
        }
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(this, video.uri);
            String fps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE);
            video.fps = fps == null || fps.isEmpty() ? "?" : fps;
            String audio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO);
            video.audio = "yes".equalsIgnoreCase(audio) ? "있음" : "없음/미확인";
            writeCache(video, "details", (video.fps + "\n" + video.audio)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception ignored) { /* Unreadable metadata stays unknown. */ }
        finally { try { retriever.release(); } catch (Exception ignored) { } }
    }

    private int variance(byte[] a) {
        long total = 0, square = 0;
        for (byte b : a) { int n = b & 255; total += n; square += n * n; }
        return (int) (square / a.length - total * total / ((long) a.length * a.length));
    }

    private int distance(byte[] a, byte[] b) {
        int ma = 0, mb = 0, distance = 0;
        for (int i = 0; i < a.length; i++) { ma += a[i] & 255; mb += b[i] & 255; }
        for (int i = 0; i < a.length; i++)
            if (((a[i] & 255) * a.length >= ma) != ((b[i] & 255) * a.length >= mb)) distance++;
        return distance;
    }

}
