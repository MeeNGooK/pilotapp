package com.meengook.videoduplicates;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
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
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.meengook.videoduplicates.ScanService.Group;
import com.meengook.videoduplicates.ScanService.Video;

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
    private boolean pendingDeep;
    private boolean lastDeep;
    private Button resumeButton;
    private TextView progressDetails;
    private android.widget.ProgressBar progressBar;
    private ScanService.State displayed;
    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            showScanState();
            main.postDelayed(this, 350);
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root = new LinearLayout(this);
        root.setPadding(20, 24, 20, 12);
        root.setOrientation(LinearLayout.VERTICAL);
        TextView title = text("동영상 중복 정리", 23);
        root.addView(title);
        status = text("동영상 접근 권한을 허용한 후 검사하세요.", 14);
        root.addView(status);
        progressDetails = text("", 13);
        root.addView(progressDetails);
        progressBar = new android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        root.addView(progressBar);
        progressBar.setVisibility(View.GONE);
        resumeButton = button("저장된 검사 이어하기", v -> startScan(ScanService.savedMode(this)));
        root.addView(resumeButton);
        resumeButton.setVisibility(View.GONE);
        scanButton = button("빠른 검사 · 파일이 완전히 같은 경우", v -> startScan(false));
        root.addView(scanButton);
        deepButton = button("정밀 검사 · 영상 내용도 비교", v -> startScan(true));
        root.addView(deepButton);
        cancelButton = button("일시정지", v -> ScanService.pause());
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
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets bars = insets.getInsets(android.view.WindowInsets.Type.systemBars());
            view.setPadding(20 + bars.left, 24 + bars.top, 20 + bars.right, 12 + bars.bottom);
            return insets;
        });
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
        if (requestCode == 103) launchScan(pendingDeep);
        if (requestCode == PERMISSION_REQUEST) {
            status.setText(canRead() ? "검사할 준비가 되었습니다. 일부만 허용했다면 그 영상만 검사합니다."
                : "동영상 권한이 필요합니다. 설정에서 허용하거나 검사 버튼을 눌러 다시 요청하세요.");
        }
    }

    @Override protected void onStart() {
        super.onStart();
        main.post(refresh);
    }

    @Override protected void onStop() {
        main.removeCallbacks(refresh);
        super.onStop();
    }

    private void startScan(boolean deep) {
        if (ScanService.state != null && ScanService.state.running) return;
        if (!canRead()) { requestVideoAccess(); return; }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                && !getPreferences(MODE_PRIVATE).getBoolean("notificationAsked", false)) {
            pendingDeep = deep;
            getPreferences(MODE_PRIVATE).edit().putBoolean("notificationAsked", true).apply();
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 103);
            return;
        }
        launchScan(deep);
    }

    private void launchScan(boolean deep) {
        Intent intent = new Intent(this, ScanService.class).putExtra("deep", deep);
        try {
            startForegroundService(intent);
            status.setText("검사 시작 중…");
        } catch (RuntimeException error) {
            status.setText("검사를 시작할 수 없습니다. 앱을 열고 다시 시도하세요.");
        }
    }

    private void showScanState() {
        ScanService.State current = ScanService.state;
        if (current == null) {
            String saved = ScanService.savedProgress(this);
            if (!saved.isEmpty()) {
                progressDetails.setText("마지막 저장 지점\n" + saved);
                resumeButton.setVisibility(View.VISIBLE);
            }
            return;
        }
        if (current == displayed) return;
        displayed = current;
        boolean busy = current.running;
        lastDeep = current.deep;
        scanButton.setEnabled(!busy);
        deepButton.setEnabled(!busy);
        cancelButton.setVisibility(busy ? View.VISIBLE : View.GONE);
        resumeButton.setVisibility(current.resumable ? View.VISIBLE : View.GONE);
        progressDetails.setText(current.detail + (current.file.isEmpty() ? "" : "\n" + current.file));
        progressBar.setVisibility(busy ? View.VISIBLE : View.GONE);
        progressBar.setIndeterminate(current.total == 0);
        if (current.total > 0) {
            progressBar.setMax(current.total);
            progressBar.setProgress(current.done);
        }
        if (current.groups != null && canRead()) {
            groups.clear();
            groups.addAll(current.groups);
            selected.clear();
            for (Group group : groups) for (Video video : group.videos)
                if (group.exact && video != group.keep) selected.add(video.uri);
            render();
        } else {
            groups.clear();
            selected.clear();
            results.removeAllViews();
            trashButton.setEnabled(false);
            status.setText(current.label);
        }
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
            for (Video video : group.videos) {
                LinearLayout row = new LinearLayout(this);
                row.setGravity(Gravity.CENTER_VERTICAL);
                ImageView image = new ImageView(this);
                image.setImageResource(android.R.drawable.ic_media_play);
                worker.execute(() -> {
                    try {
                        Bitmap thumbnail = getContentResolver().loadThumbnail(video.uri, new Size(92, 92), null);
                        main.post(() -> { if (image.isAttachedToWindow()) image.setImageBitmap(thumbnail); });
                    } catch (Exception ignored) { }
                });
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
                        else if (group.exact) selected.add(member.uri);
                    }
                    render();
                });
                details.addView(radio);
                CheckBox check = new CheckBox(this);
                check.setText("휴지통으로 이동");
                check.setChecked(selected.contains(video.uri));
                check.setEnabled(video != group.keep);
                check.setOnCheckedChangeListener((button, checked) -> {
                    if (checked) selected.add(video.uri); else selected.remove(video.uri);
                    updateSummary();
                });
                details.addView(check);
            }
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
            if (v != group.keep && !selected.contains(v.uri)) continue;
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
