package com.meengook.videoduplicates;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.ContentUris;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.database.Cursor;
import android.util.Size;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.InputStream;
import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final int PERMISSION_REQUEST = 101;
    private static final int TRASH_REQUEST = 102;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final List<Group> groups = new ArrayList<>();
    private final Set<Uri> selected = new HashSet<>();
    private TextView status;
    private LinearLayout results;
    private Button scanButton;
    private Button deepButton;
    private Button cancelButton;
    private Button trashButton;
    private boolean busy;
    private boolean lastDeep;
    private volatile boolean cancelRequested;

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

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root = new LinearLayout(this);
        root.setPadding(20, 24, 20, 12);
        root.setOrientation(LinearLayout.VERTICAL);
        TextView title = text("동영상 중복 정리", 23);
        root.addView(title);
        status = text("동영상 접근 권한을 허용한 후 검사하세요.", 14);
        root.addView(status);
        scanButton = button("빠른 검사 · 파일이 완전히 같은 경우", v -> startScan(false));
        root.addView(scanButton);
        deepButton = button("정밀 검사 · 영상 내용도 비교", v -> startScan(true));
        root.addView(deepButton);
        cancelButton = button("검사 중지", v -> { cancelRequested = true; status.setText("현재 파일 처리 후 중지합니다…"); });
        cancelButton.setVisibility(View.GONE);
        root.addView(cancelButton);
        trashButton = button("선택한 파일 휴지통으로 이동", v -> confirmTrash());
        trashButton.setEnabled(false);
        root.addView(trashButton);
        ScrollView scroll = new ScrollView(this);
        results = new LinearLayout(this);
        results.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(results);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);
        requestVideoAccess();
    }

    private TextView text(String value, int size) {
        TextView view = new TextView(this);
        view.setText(value); view.setTextSize(size);
        view.setPadding(5, 8, 5, 8);
        return view;
    }

    private Button button(String label, View.OnClickListener onClick) {
        Button button = new Button(this);
        button.setText(label);
        button.setOnClickListener(onClick);
        return button;
    }

    private boolean canRead() {
        if (Build.VERSION.SDK_INT >= 34) {
            return checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED;
        }
        if (Build.VERSION.SDK_INT >= 33)
            return checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED;
        return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestVideoAccess() {
        if (canRead()) return;
        if (Build.VERSION.SDK_INT >= 34)
            requestPermissions(new String[]{Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED}, PERMISSION_REQUEST);
        else if (Build.VERSION.SDK_INT >= 33)
            requestPermissions(new String[]{Manifest.permission.READ_MEDIA_VIDEO}, PERMISSION_REQUEST);
        else requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, PERMISSION_REQUEST);
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(requestCode, permissions, grants);
        if (requestCode == PERMISSION_REQUEST) {
            status.setText(canRead() ? "검사할 준비가 되었습니다. 일부만 허용했다면 그 영상만 검사합니다."
                : "동영상 권한이 필요합니다. 설정에서 허용하거나 검사 버튼을 눌러 다시 요청하세요.");
        }
    }

    private void update(String message) { main.post(() -> status.setText(message)); }

    private void startScan(boolean deep) {
        if (busy) return;
        if (!canRead()) { requestVideoAccess(); return; }
        lastDeep = deep;
        cancelRequested = false;
        busy = true; scanButton.setEnabled(false); deepButton.setEnabled(false);
        cancelButton.setVisibility(View.VISIBLE); trashButton.setEnabled(false);
        selected.clear(); groups.clear(); results.removeAllViews();
        worker.execute(() -> {
            try {
                List<Video> videos = queryVideos();
                checkCancel();
                update(videos.size() + "개 영상 · 용량별 후보 확인");
                Map<Long, List<Video>> bySize = new HashMap<>();
                for (Video video : videos) bySize.computeIfAbsent(video.bytes, k -> new ArrayList<>()).add(video);
                Map<Video, String> heads = new HashMap<>();
                int bucket = 0;
                for (List<Video> sameSize : bySize.values()) {
                    checkCancel();
                    if (sameSize.size() < 2) continue;
                    boolean canSkip = true;
                    Map<String, Integer> counts = new HashMap<>();
                    for (Video v : sameSize) {
                        String head = partialHash(v);
                        if (head == null) canSkip = false;
                        heads.put(v, head);
                        if (head != null) counts.merge(head, 1, Integer::sum);
                    }
                    for (Video v : sameSize) {
                        checkCancel();
                        if (!canSkip || counts.get(heads.get(v)) > 1) v.hash = sha256(v.uri);
                    }
                    if (++bucket % 5 == 0) update("완전 동일 검사 · 같은 용량 그룹 " + bucket + "개 확인");
                }
                Map<String, Group> exact = new HashMap<>();
                List<Group> candidates = new ArrayList<>();
                for (Video video : videos) {
                    Group group = video.hash == null ? null : exact.get(video.hash);
                    if (group == null) {
                        group = new Group(video);
                        candidates.add(group);
                        if (video.hash != null) exact.put(video.hash, group);
                    } else group.videos.add(video);
                }
                candidates.sort(Comparator.comparingLong(g -> g.keep.durationMs));
                if (deep) update("유사 영상 검사 · 후보 " + candidates.size() + "개");
                // Check each candidate against one representative of each existing group.
                // Never infer A~C merely because A~B and B~C.
                List<Group> merged = new ArrayList<>();
                for (int i = 0; i < candidates.size(); i++) {
                    checkCancel();
                    Group incoming = candidates.get(i);
                    Group match = null;
                    for (int j = merged.size() - 1; deep && j >= 0; j--) {
                        Group existing = merged.get(j);
                        if (incoming.keep.durationMs - existing.keep.durationMs > 1500) break;
                        if (similar(existing.keep, incoming.keep)) { match = existing; break; }
                    }
                    if (match == null) merged.add(incoming);
                    else {
                        match.videos.addAll(incoming.videos);
                        match.exact = false;
                    }
                    if (deep && i % 8 == 0) update("유사 영상 검사 · " + (i + 1) + "/" + candidates.size());
                }
                for (Group group : merged) {
                    checkCancel();
                    if (group.videos.size() < 2) continue;
                    for (Video v : group.videos) inspect(v);
                    group.keep = group.videos.stream().max(Comparator
                        .comparingLong((Video v) -> (long) v.width * v.height)
                        .thenComparingLong(v -> v.bytes)).orElse(group.keep);
                    groups.add(group);
                }
                groups.sort((a, b) -> Integer.compare(b.videos.size(), a.videos.size()));
                main.post(() -> {
                    for (Group group : groups) for (Video v : group.videos)
                        if (v != group.keep) selected.add(v.uri);
                    busy = false; scanButton.setEnabled(true);
                    deepButton.setEnabled(true); cancelButton.setVisibility(View.GONE);
                    render();
                });
            } catch (InterruptedException e) {
                main.post(() -> {
                    busy = false; scanButton.setEnabled(true); deepButton.setEnabled(true);
                    cancelButton.setVisibility(View.GONE);
                    status.setText("검사를 중지했습니다. 결과는 저장하지 않았습니다.");
                });
            } catch (Exception e) {
                main.post(() -> {
                    busy = false; scanButton.setEnabled(true); deepButton.setEnabled(true);
                    cancelButton.setVisibility(View.GONE);
                    status.setText("검사 실패: " + e.getClass().getSimpleName() + ": " + e.getMessage());
                });
            }
        });
    }

    private void checkCancel() throws InterruptedException {
        if (cancelRequested || Thread.currentThread().isInterrupted()) throw new InterruptedException();
    }

    // Exact duplicates always share both sampled regions. A unique sample in a
    // same-size bucket therefore does not need a full-file read.
    private String partialHash(Video video) {
        try (ParcelFileDescriptor fd = getContentResolver().openFileDescriptor(video.uri, "r")) {
            if (fd == null) return null;
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (FileInputStream stream = new FileInputStream(fd.getFileDescriptor())) {
                FileChannel channel = stream.getChannel();
                if (channel.size() != video.bytes) return null;
                byte[] bytes = new byte[64 * 1024];
                for (long offset : new long[]{0, Math.max(0, video.bytes - bytes.length)}) {
                    channel.position(offset);
                    ByteBuffer buffer = ByteBuffer.wrap(bytes);
                    while (buffer.hasRemaining() && channel.read(buffer) > 0) { }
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
            MediaStore.Video.Media.DATE_MODIFIED, MediaStore.Video.Media.RELATIVE_PATH};
        try (Cursor cursor = getContentResolver().query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                columns, null, null, null)) {
            if (cursor == null) throw new IllegalStateException("갤러리를 읽을 수 없습니다");
            while (cursor.moveToNext()) {
                long size = cursor.getLong(2);
                if (size <= 0) continue;
                videos.add(new Video(ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    cursor.getLong(0)), cursor.getString(1), cursor.getString(7), size, cursor.getLong(3),
                    cursor.getInt(4), cursor.getInt(5), cursor.getLong(6)));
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
        // Decode in order of cost: first frame, middle, then near the end.
        // Stop as soon as an informative frame differs.
        for (int i = 0; i < 3; i++) {
            byte[] x = frameAt(a, i), y = frameAt(b, i);
            if (x == null || y == null || variance(x) < 50 || variance(y) < 50) continue;
            if (distance(x, y) > 11) return false;
            matched++;
        }
        // Uniform/black frames do not count as evidence of duplication.
        return matched >= 2;
    }

    private byte[] frameAt(Video video, int index) {
        if (video.frames == null) {
            video.frames = new byte[3][];
            video.frameAttempted = new boolean[3];
        }
        if (video.frameAttempted[index]) return video.frames[index];
        video.frameAttempted[index] = true;
        if (cancelRequested) return null;
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(this, video.uri);
            long us = index == 0 ? 0 : video.durationMs * (index == 1 ? 5L : 9L) * 100;
            Bitmap bitmap = retriever.getScaledFrameAtTime(us,
                index == 0 ? MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                    : MediaMetadataRetriever.OPTION_CLOSEST, 9, 8);
            if (bitmap == null) return null;
            Bitmap normalized = Bitmap.createScaledBitmap(bitmap, 9, 8, true);
            byte[] luma = new byte[64];
            for (int y = 0; y < 8; y++) for (int x = 0; x < 8; x++) {
                int pixel = normalized.getPixel(x, y);
                luma[y * 8 + x] = (byte) (((pixel >> 16 & 255) * 299
                    + (pixel >> 8 & 255) * 587 + (pixel & 255) * 114) / 1000);
            }
            if (normalized != bitmap) normalized.recycle();
            bitmap.recycle();
            video.frames[index] = luma;
        } catch (Exception ignored) { /* A damaged video should never be auto-matched. */ }
        finally { try { retriever.release(); } catch (Exception ignored) { } }
        return video.frames[index];
    }

    private void inspect(Video video) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(this, video.uri);
            String fps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE);
            video.fps = fps == null || fps.isEmpty() ? "?" : fps;
            String audio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO);
            video.audio = "yes".equalsIgnoreCase(audio) ? "있음" : "없음/미확인";
        } catch (Exception ignored) { /* Unreadable metadata stays unknown. */ }
        finally { try { retriever.release(); } catch (Exception ignored) { } }
    }

    private int variance(byte[] a) {
        long total = 0, square = 0;
        for (byte b : a) { int n = b & 255; total += n; square += n * n; }
        return (int) (square / 64 - total * total / (64 * 64));
    }

    private int distance(byte[] a, byte[] b) {
        int ma = 0, mb = 0, distance = 0;
        for (int i = 0; i < 64; i++) { ma += a[i] & 255; mb += b[i] & 255; }
        for (int i = 0; i < 64; i++)
            if (((a[i] & 255) * 64 >= ma) != ((b[i] & 255) * 64 >= mb)) distance++;
        return distance;
    }

    private void render() {
        results.removeAllViews();
        long bytes = 0; int count = 0;
        for (Group group : groups) for (Video video : group.videos)
            if (selected.contains(video.uri) && video != group.keep) { bytes += video.bytes; count++; }
        status.setText(groups.size() + "개 중복 그룹 · " + count + "개 선택 · 예상 " + formatBytes(bytes)
            + " 확보\n'유사 영상'은 미리보기로 확인하세요. 실제 확보 용량은 휴지통 정책에 따라 다릅니다.");
        trashButton.setEnabled(count > 0);
        if (groups.isEmpty()) results.addView(text("검사 범위에서 중복 후보를 찾지 못했습니다.", 16));
        int number = 1;
        for (Group group : groups) {
            results.addView(text("그룹 " + number++ + " · "
                + (group.exact ? "완전 동일" : "유사 영상 · 확인 필요"), 19));
            RadioGroup choice = new RadioGroup(this);
            for (Video video : group.videos) {
                LinearLayout row = new LinearLayout(this);
                row.setGravity(Gravity.CENTER_VERTICAL);
                ImageView image = new ImageView(this);
                try { image.setImageBitmap(getContentResolver().loadThumbnail(video.uri, new Size(92, 92), null)); }
                catch (Exception ignored) { image.setImageResource(android.R.drawable.ic_media_play); }
                row.addView(image, new LinearLayout.LayoutParams(100, 100));
                LinearLayout details = new LinearLayout(this);
                details.setOrientation(LinearLayout.VERTICAL);
                details.addView(text(video.name + "\n" + (video.folder == null ? "" : video.folder + "\n")
                    + formatBytes(video.bytes) + " · "
                    + video.width + "×" + video.height + " · " + video.durationMs / 1000
                    + "초 · " + video.fps + " fps · 오디오 " + video.audio, 13));
                details.addView(button("재생", v -> preview(video)));
                row.addView(details, new LinearLayout.LayoutParams(0, -2, 1));
                results.addView(row);
                RadioButton radio = new RadioButton(this);
                radio.setText("보존"); radio.setChecked(video == group.keep);
                radio.setOnClickListener(v -> {
                    group.keep = video;
                    for (Video member : group.videos) {
                        if (member == video) selected.remove(member.uri);
                        else selected.add(member.uri);
                    }
                    render();
                });
                choice.addView(radio);
                CheckBox check = new CheckBox(this);
                check.setText("휴지통으로 이동");
                check.setChecked(selected.contains(video.uri));
                check.setEnabled(video != group.keep);
                check.setOnCheckedChangeListener((button, checked) -> {
                    if (checked) selected.add(video.uri); else selected.remove(video.uri);
                    updateSummary();
                });
                results.addView(check);
            }
            // The keep controls are displayed together after the file rows.
            results.addView(choice);
            View line = new View(this); line.setBackgroundColor(0xffcccccc);
            LinearLayout.LayoutParams sep = new LinearLayout.LayoutParams(-1, 1);
            sep.setMargins(0, 18, 0, 18);
            results.addView(line, sep);
        }
    }

    private void updateSummary() {
        int count = 0; long bytes = 0;
        for (Group group : groups) for (Video v : group.videos)
            if (v != group.keep && selected.contains(v.uri)) { count++; bytes += v.bytes; }
        status.setText(groups.size() + "개 중복 그룹 · " + count + "개 선택 · 예상 "
            + formatBytes(bytes) + " 확보\n유사 영상은 미리보기로 확인하세요.");
        trashButton.setEnabled(count > 0);
    }

    private String formatBytes(long bytes) {
        if (bytes < 1024 * 1024) return (bytes / 1024) + "KB";
        return String.format(Locale.KOREA, "%.1fGB", bytes / 1073741824.0);
    }

    private void preview(Video video) {
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(video.uri, "video/*");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try { startActivity(intent); }
        catch (Exception e) { status.setText("이 영상을 재생할 앱을 찾지 못했습니다."); }
    }

    private void confirmTrash() {
        List<Uri> uris = new ArrayList<>();
        int similarCount = 0;
        for (Group group : groups) for (Video v : group.videos)
            if (v != group.keep && selected.contains(v.uri)) {
                uris.add(v.uri);
                if (!group.exact) similarCount++;
            }
        if (uris.isEmpty()) return;
        for (Group group : groups) for (Video v : group.videos) {
            if (v == group.keep || !selected.contains(v.uri)) continue;
            String[] columns = {MediaStore.Video.Media.SIZE, MediaStore.Video.Media.DATE_MODIFIED};
            try (Cursor cursor = getContentResolver().query(v.uri, columns, null, null, null)) {
                if (cursor == null || !cursor.moveToFirst() || cursor.getLong(0) != v.bytes
                    || cursor.getLong(1) != v.modifiedSeconds) {
                    status.setText("파일이 검사 이후 변경되었습니다. 다시 검사해 주세요: " + v.name);
                    return;
                }
            } catch (Exception e) {
                status.setText("파일을 다시 확인할 수 없습니다: " + v.name);
                return;
            }
        }
        int uncertain = similarCount;
        new AlertDialog.Builder(this).setTitle("휴지통으로 이동")
            .setMessage(uris.size() + "개 동영상을 이동합니다. 이 중 " + uncertain
                + "개는 영상 유사도로 판정했습니다. 미리보기를 확인하셨습니까?"
                + " 각 그룹에 최소 한 개의 보존 파일이 남습니다.")
            .setNegativeButton("취소", null)
            .setPositiveButton("시스템 확인으로 계속", (dialog, which) -> {
                try {
                    PendingIntent request = MediaStore.createTrashRequest(getContentResolver(), uris, true);
                    startIntentSenderForResult(request.getIntentSender(), TRASH_REQUEST,
                        null, 0, 0, 0);
                } catch (Exception e) { status.setText("휴지통 요청 실패: " + e.getMessage()); }
            }).show();
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == TRASH_REQUEST) {
            if (resultCode == RESULT_OK) startScan(lastDeep);
            else status.setText("휴지통 이동이 취소되었습니다. 선택 항목을 다시 확인하세요.");
        }
    }

    @Override protected void onDestroy() {
        worker.shutdownNow();
        super.onDestroy();
    }
}
