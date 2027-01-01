package com.example.tvprint;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

public class IppClient {

    public static final int PORT = 631;
    private static final String[] PATHS = {"/ipp/print", "/ipp/printer", "/ipp"};

    private static final SSLSocketFactory TLS_FACTORY = buildTlsFactory();

    public static class Probe {
        public String path;
        public boolean supportsPdf;
        public String formats;
    }

    public static class PrintResult {
        public boolean ok;
        public int status;
        public String message;
    }

    private static class Resp {
        int code;
        byte[] body;
        String location;
    }

    private static SSLSocketFactory buildTlsFactory() {
        try {
            TrustManager[] tm = new TrustManager[]{
                    new X509TrustManager() {
                        @Override
                        public void checkClientTrusted(X509Certificate[] chain, String authType) {
                        }

                        @Override
                        public void checkServerTrusted(X509Certificate[] chain, String authType) {
                        }

                        @Override
                        public X509Certificate[] getAcceptedIssuers() {
                            return new X509Certificate[0];
                        }
                    }
            };
            SSLContext sc = SSLContext.getInstance("TLS");
            sc.init(null, tm, new java.security.SecureRandom());
            return sc.getSocketFactory();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static class Buf {
        final ByteArrayOutputStream b = new ByteArrayOutputStream();

        void u8(int v) { b.write(v & 0xFF); }

        void u16(int v) {
            b.write((v >> 8) & 0xFF);
            b.write(v & 0xFF);
        }

        void u32(int v) {
            b.write((v >> 24) & 0xFF);
            b.write((v >> 16) & 0xFF);
            b.write((v >> 8) & 0xFF);
            b.write(v & 0xFF);
        }

        void raw(byte[] x) { b.write(x, 0, x.length); }

        void attr(int tag, String name, String value) {
            byte[] n = name.getBytes(StandardCharsets.UTF_8);
            byte[] v = value.getBytes(StandardCharsets.UTF_8);
            u8(tag);
            u16(n.length);
            raw(n);
            u16(v.length);
            raw(v);
        }

        void attrInt(int tag, String name, int value) {
            byte[] n = name.getBytes(StandardCharsets.UTF_8);
            u8(tag);
            u16(n.length);
            raw(n);
            u16(4);
            u32(value);
        }

        byte[] bytes() { return b.toByteArray(); }
    }

    private static byte[] request(int op, String printerUri, String jobName, String docFormat) {
        Buf b = new Buf();
        b.u8(0x01);
        b.u8(0x01);
        b.u16(op);
        b.u32(1);
        b.u8(0x01);
        b.attr(0x47, "attributes-charset", "utf-8");
        b.attr(0x48, "attributes-natural-language", "en");
        b.attr(0x45, "printer-uri", printerUri);
        b.attr(0x42, "requesting-user-name", "tvprint");

        if (jobName != null) {
            if (jobName.length() > 100) jobName = jobName.substring(0, 100);
            b.attr(0x42, "job-name", jobName);
        }
        if (docFormat != null) {
            b.attr(0x49, "document-format", docFormat);
        }

        if (op == 0x0002) {
            b.u8(0x02);
            b.attrInt(0x23, "print-quality", 4); // 4=普通，3=草稿
            b.attr(0x44, "media", "iso_a4_210x297mm");
        }

        b.u8(0x03);
        return b.bytes();
    }

    private static Resp postOnce(String urlStr, int op, String jobName,
                                 String docFormat, File file) throws IOException {
        URL url = new URL(urlStr);
        boolean tls = "https".equalsIgnoreCase(url.getProtocol());
        int port = url.getPort() == -1 ? (tls ? 443 : 80) : url.getPort();
        String printerUri = (tls ? "ipps" : "ipp") + "://"
                + url.getHost() + ":" + port + url.getFile();

        byte[] header = request(op, printerUri, jobName, docFormat);

        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        if (c instanceof HttpsURLConnection) {
            HttpsURLConnection h = (HttpsURLConnection) c;
            h.setSSLSocketFactory(TLS_FACTORY);
            h.setHostnameVerifier((hostname, session) -> true);
        }

        c.setConnectTimeout(8000);
        c.setReadTimeout(120000);
        c.setInstanceFollowRedirects(false);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setUseCaches(false);
        c.setRequestProperty("Content-Type", "application/ipp");
        c.setRequestProperty("Accept", "application/ipp");
        c.setRequestProperty("Connection", "close");

        long total = (long) header.length + (file == null ? 0L : file.length());
        if (total > Integer.MAX_VALUE) throw new IOException("文件过大");

        c.setFixedLengthStreamingMode((int) total);
        c.connect();

        try (OutputStream out = c.getOutputStream()) {
            out.write(header);
            if (file != null) {
                try (InputStream in = new FileInputStream(file)) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                    }
                }
            }
            out.flush();
        }

        // Print-Job：发完后立即关闭连接，不等待打印机响应，
        // 否则 HP 打印机会一直等连接结束才开始处理。
        if (op == 0x0002) {
            try {
                Thread.sleep(200);
            } catch (InterruptedException ignored) {
            }
            c.disconnect();

            Resp r = new Resp();
            r.code = 200;
            // 构造 IPP 成功响应：版本 1.1 + 状态码 0x0000
            r.body = new byte[]{0x01, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01};
            return r;
        }

        Resp r = new Resp();
        r.code = c.getResponseCode();

        if (r.code == 301 || r.code == 302 || r.code == 303
                || r.code == 307 || r.code == 308) {
            r.location = c.getHeaderField("Location");
            c.disconnect();
            return r;
        }

        InputStream in = r.code >= 400 ? c.getErrorStream() : c.getInputStream();
        r.body = readAll(in);
        c.disconnect();
        return r;
    }

    private static byte[] send(String ip, String path, int op,
                               String jobName, String docFormat, File file) throws IOException {
        ArrayDeque<String> queue = new ArrayDeque<>();
        queue.add("https://" + ip + ":" + PORT + path);
        queue.add("http://" + ip + ":" + PORT + path);
        queue.add("https://" + ip + path);
        queue.add("http://" + ip + path);

        Set<String> tried = new HashSet<>();
        StringBuilder log = new StringBuilder();

        while (!queue.isEmpty() && tried.size() < 16) {
            String cur = queue.pollFirst();
            if (!tried.add(cur)) continue;

            try {
                Resp r = postOnce(cur, op, jobName, docFormat, file);
                if (r.code == 200) {
                    return r.body;
                }

                if (r.location != null && !r.location.isEmpty()) {
                    URL base = new URL(cur);
                    URL next = new URL(base, r.location);

                    if (!next.getHost().equalsIgnoreCase(ip)) {
                        next = new URL(next.getProtocol(), ip, next.getPort(), next.getFile());
                    }

                    if (next.getPort() == -1) {
                        URL same631 = new URL(next.getProtocol(), ip, PORT, next.getFile());
                        queue.addFirst(same631.toString());
                    }
                    queue.addFirst(next.toString());

                    log.append("  ").append(cur).append(" -> HTTP ").append(r.code)
                            .append(" Location ").append(r.location).append("\n");
                    continue;
                }

                String extra = "";
                if (r.body != null && r.body.length >= 8
                        && (r.body[0] == 1 || r.body[0] == 2)) {
                    extra = " / IPP " + statusHex(r.body);
                }
                log.append("  ").append(cur).append(" -> HTTP ").append(r.code)
                        .append(extra).append("\n");
            } catch (IOException e) {
                log.append("  ").append(cur).append(" -> ").append(e.getMessage()).append("\n");
            }
        }

        throw new IOException(log.length() == 0 ? "无法连接打印机" : log.toString().trim());
    }

    private static byte[] readAll(InputStream in) throws IOException {
        if (in == null) return new byte[0];
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        try (InputStream s = in) {
            int n;
            while ((n = s.read(buf)) > 0) {
                if (total < 512 * 1024) {
                    out.write(buf, 0, Math.min(n, 512 * 1024 - total));
                }
                total += n;
            }
        }
        return out.toByteArray();
    }

    private static int statusOf(byte[] r) {
        if (r.length < 4) return -1;
        return ((r[2] & 0xFF) << 8) | (r[3] & 0xFF);
    }

    private static String statusHex(byte[] r) {
        int s = statusOf(r);
        return s < 0 ? "0x????" : String.format(Locale.US, "0x%04X", s);
    }

    public static Probe probe(String ip) throws IOException {
        StringBuilder errors = new StringBuilder();

        for (String path : PATHS) {
            try {
                byte[] resp = send(ip, path, 0x000B, null, null, null);
                int st = statusOf(resp);

                if (st < 0 || st >= 0x0100) {
                    errors.append(path).append(": IPP ").append(statusHex(resp)).append("\n");
                    continue;
                }

                Probe p = new Probe();
                p.path = path;
                String text = new String(resp, StandardCharsets.ISO_8859_1);
                p.supportsPdf = text.contains("application/pdf");

                StringBuilder sb = new StringBuilder();
                String[] candidates = {
                        "application/pdf",
                        "image/urf",
                        "image/pwg-raster",
                        "application/octet-stream",
                        "image/jpeg"
                };
                for (String f : candidates) {
                    if (text.contains(f)) {
                        if (sb.length() > 0) sb.append(", ");
                        sb.append(f);
                    }
                }
                p.formats = sb.toString();
                return p;
            } catch (IOException e) {
                errors.append(path).append(":\n").append(e.getMessage()).append("\n");
            }
        }

        throw new IOException(errors.length() == 0
                ? "未找到 IPP 端点"
                : errors.toString().trim());
    }

    public static PrintResult printJob(String ip, String path, String jobName,
                                       File file, String docFormat) throws IOException {
        if (path == null || path.isEmpty()) {
            path = probe(ip).path;
        }

        byte[] resp = send(ip, path, 0x0002, jobName, docFormat, file);

        PrintResult r = new PrintResult();
        r.status = statusOf(resp);
        r.ok = r.status >= 0 && r.status < 0x0100;
        r.message = r.ok ? "成功 " + statusHex(resp)
                : statusHex(resp) + " " + label(r.status);
        return r;
    }

    public static PrintResult printPdf(String ip, String path, String jobName, File pdf) throws IOException {
        return printJob(ip, path, jobName, pdf, "application/pdf");
    }

    private static String label(int s) {
        switch (s) {
            case 0x0000: return "成功";
            case 0x0001: return "成功（部分属性被忽略）";
            case 0x0002: return "成功（属性已调整）";
            case 0x0400: return "客户端请求错误";
            case 0x0401: return "禁止访问";
            case 0x0402: return "需要认证";
            case 0x0403: return "未授权";
            case 0x0404: return "当前不可用";
            case 0x0405: return "超时";
            case 0x0406: return "找不到资源";
            case 0x0408: return "请求实体过大";
            case 0x040A: return "不支持该文档格式";
            case 0x040B: return "不支持该属性";
            case 0x040C: return "不支持该 URI 方案";
            case 0x040D: return "不支持该字符集";
            case 0x040E: return "属性冲突";
            case 0x0411: return "文档格式错误";
            case 0x0412: return "无法访问文档";
            case 0x0500: return "打印机内部错误";
            case 0x0501: return "不支持该操作";
            case 0x0503: return "服务不可用";
            case 0x0507: return "打印机忙";
            default: return "错误";
        }
    }
}
