package com.example.tvprint;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    private SharedPreferences prefs;
    private Handler ui;
    private ExecutorService bg;
    private TextView status;
    private LinearLayout listBox;
    private Button ipButton;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("tvprint", MODE_PRIVATE);
        ui = new Handler(Looper.getMainLooper());
        bg = Executors.newSingleThreadExecutor();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        root.setPadding(pad, pad, pad, pad);

        ipButton = makeButton("");
        ipButton.setOnClickListener(v -> promptIp());
        root.addView(ipButton);

        Button test = makeButton("测试连接（查看打印机支持的格式）");
        test.setOnClickListener(v -> testConnection());
        root.addView(test);

        Button refresh = makeButton("刷新文档列表");
        refresh.setOnClickListener(v -> refreshFiles());
        root.addView(refresh);

        status = new TextView(this);
        status.setTextSize(18f);
        status.setPadding(0, dp(8), 0, dp(8));
        root.addView(status);

        ScrollView scroll = new ScrollView(this);
        listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(listBox);
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        updateIpButton();

        if (getIp().isEmpty()) {
            promptIp();
        }

        if (Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, 1);
        } else {
            refreshFiles();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 1) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                refreshFiles();
            } else {
                status.setText("未授予存储权限，无法扫描 PDF");
            }
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private Button makeButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(18f);
        b.setFocusable(true);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(4), 0, dp(4));
        b.setLayoutParams(lp);
        return b;
    }

    private String getIp() {
        return prefs.getString("ip", "").trim();
    }

    private void updateIpButton() {
        String ip = getIp();
        ipButton.setText("打印机 IP：" + (ip.isEmpty() ? "未设置（点击设置）" : ip));
    }

    private void promptIp() {
        EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_TEXT);
        et.setHint("例如 192.168.1.50");
        et.setText(getIp());

        LinearLayout box = new LinearLayout(this);
        box.setPadding(dp(24), dp(8), dp(24), 0);
        box.addView(et, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        new AlertDialog.Builder(this)
                .setTitle("设置打印机 IP（建议先在路由器里固定）")
                .setView(box)
                .setPositiveButton("保存", (d, w) -> {
                    prefs.edit()
                            .putString("ip", et.getText().toString().trim())
                            .remove("path")
                            .apply();
                    updateIpButton();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void setStatus(final String s) {
        ui.post(() -> status.setText(s));
    }

    private void testConnection() {
        final String ip = getIp();
        if (ip.isEmpty()) {
            promptIp();
            return;
        }
        setStatus("正在连接 " + ip + " ...");

        bg.execute(() -> {
            try {
                IppClient.Probe p = IppClient.probe(ip);
                prefs.edit().putString("path", p.path).apply();
                setStatus("连接成功：" + p.path
                        + "\n支持 PDF：" + (p.supportsPdf ? "是" : "否")
                        + (p.formats.isEmpty() ? "" : "\n支持格式：" + p.formats));
            } catch (Exception e) {
                setStatus("连接失败：" + e.getMessage());
            }
        });
    }

    private void refreshFiles() {
        setStatus("正在扫描 PDF ...");

        bg.execute(() -> {
            List<File> found = new ArrayList<>();
            Set<String> seenDirs = new HashSet<>();
            Set<String> seenFiles = new HashSet<>();
            List<File> roots = new ArrayList<>();

            roots.add(Environment.getExternalStorageDirectory());
            File storage = new File("/storage");
            File[] mounts = storage.listFiles();
            if (mounts != null) {
                for (File m : mounts) {
                    String n = m.getName();
                    if (!n.equals("emulated") && !n.equals("self")) {
                        roots.add(m);
                    }
                }
            }
            roots.add(new File("/mnt/media_rw"));
            roots.add(new File("/mnt/usb"));
            roots.add(new File("/mnt/usbhost"));

            for (File root : roots) {
                if (root != null && root.isDirectory() && root.canRead()) {
                    scan(root, 0, found, seenDirs, seenFiles);
                }
            }

            Collections.sort(found, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            ui.post(() -> showFiles(found));
        });
    }

    private void scan(File dir, int depth, List<File> out,
                      Set<String> seenDirs, Set<String> seenFiles) {
        if (depth > 7 || out.size() >= 400) return;

        try {
            String cp = dir.getCanonicalPath();
            if (!seenDirs.add(cp)) return;

            File[] arr = dir.listFiles();
            if (arr == null) return;

            for (File f : arr) {
                if (out.size() >= 400) return;
                String name = f.getName();
                if (name.startsWith(".")) continue;

                if (f.isDirectory()) {
                    if (name.equals("Android")
                            || name.equals("lost+found")
                            || name.equals("proc")
                            || name.equals("sys")) {
                        continue;
                    }
                    scan(f, depth + 1, out, seenDirs, seenFiles);
                } else if (name.toLowerCase(Locale.ROOT).endsWith(".pdf")) {
                    if (f.length() > 0 && seenFiles.add(f.getCanonicalPath())) {
                        out.add(f);
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void showFiles(List<File> files) {
        listBox.removeAllViews();

        if (files.isEmpty()) {
            TextView tv = new TextView(this);
            tv.setText("没有找到 PDF。请把 PDF 放到盒子的 Download 目录或 U 盘后点“刷新文档列表”。");
            tv.setTextSize(18f);
            tv.setPadding(dp(8), dp(8), dp(8), dp(8));
            listBox.addView(tv);
        } else {
            for (final File f : files) {
                Button b = makeButton(f.getName() + "\n"
                        + f.getAbsolutePath()
                        + "  (" + Math.max(1, f.length() / 1024) + " KB)");
                b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                b.setTextSize(16f);
                b.setOnClickListener(v -> confirmPrint(f));
                listBox.addView(b);
            }
        }

        setStatus("找到 " + files.size() + " 个 PDF，点击文件名即可打印");
    }

    private void confirmPrint(final File f) {
        new AlertDialog.Builder(this)
                .setTitle("打印文档")
                .setMessage(f.getName() + "\n" + f.getAbsolutePath())
                .setPositiveButton("打印", (d, w) -> printFile(f))
                .setNegativeButton("取消", null)
                .show();
    }

    private void printFile(final File file) {
        final String ip = getIp();
        if (ip.isEmpty()) {
            promptIp();
            return;
        }

        setStatus("正在提交打印：" + file.getName() + " ...");

        bg.execute(() -> {
            try {
                String path = prefs.getString("path", "");
                IppClient.PrintResult r = IppClient.printPdf(ip, path, file.getName(), file);

                if (!r.ok && path != null && !path.isEmpty()) {
                    IppClient.Probe p = IppClient.probe(ip);
                    prefs.edit().putString("path", p.path).apply();
                    if (!p.path.equals(path)) {
                        r = IppClient.printPdf(ip, p.path, file.getName(), file);
                    }
                }

                if (r.ok) {
                    setStatus("已提交打印：" + file.getName() + "（" + r.message + "）");
                } else {
                    setStatus("打印失败：" + file.getName() + " → " + r.message);
                }
            } catch (Exception e) {
                setStatus("打印出错：" + e.getMessage());
            }
        });
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        bg.shutdownNow();
    }
}
