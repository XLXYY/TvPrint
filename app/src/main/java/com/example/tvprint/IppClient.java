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
import java.util.Locale;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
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

        byte[] bytes() { return b.toByteArray(); }
    }

    private static byte[] request(int op, String ip, String path, String jobName, String docFormat) {
        Buf b = new Buf();
        b.u8(0x01);
        b.u8(0x01);
        b.u16(op);
        b.u32(1);
        b.u8(0x01);
        b.attr(0x47, "attributes-charset", "utf-8");
        b.attr(0x48, "attributes-natural-language", "en");
        b.attr(0x45, "printer-uri", "ipp://" + ip + ":" + PORT + path);
        b.attr(0x42, "requesting-user-name", "tvprint");

        if (jobName != null) {
            if (jobName.length() > 100) jobName = jobName.substring(0, 100);
            b.attr(0x42, "job-name", jobName);
        }
        if (docFormat != null) {
            b.attr(0x49, "document-format", docFormat);
        }

        b.u8(0x03);
        return b.bytes();
    }

    private static byte[] post(String ip, String path, byte[] header, File file) throws IOException {
        String current = "http://" + ip + ":" + PORT + path;

        for (int attempt = 0; attempt < 6; attempt++) {
            URL url = new URL(current);
            HttpURLConnection c = (HttpURLConnection) url.openConnection();

            if (c instanceof HttpsURLConnection) {
                HttpsURLConnection h = (HttpsURLConnection) c;
                h.setSSLSocketFactory(TLS_FACTORY);
                h.setHostnameVerifier(new HostnameVerifier() {
                    @Override
                    public boolean verify(String hostname, SSLSession session) {
                        return true;
                    }
                });
            }

            c.setConnectTimeout(8000);
            c.setReadTimeout(120000);
            c.setInstanceFollowRedirects(false);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setUseCaches(false);
            c.setRequestProperty("Content-Type", "application/ipp");
            c.setRequestProperty("Accept", "application/ipp");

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
            }

            int code = c.getResponseCode();

            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null || loc.isEmpty()) {
                    throw new IOException("HTTP " + code + " 没有 Location 头");
                }

                URL base = new URL(current);
                URL next = new URL(base, loc);

                // 打印机常把主机名写成 xxxx.local，Android 盒子不一定能解析，统一换回原 IP
                if (!next.getHost().equalsIgnoreCase(ip)) {
                    int port = next.getPort();
                    next = new URL(next.getProtocol(), ip, port, next.getFile());
                }

                current = next.toString();
                continue;
            }

            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            byte[] resp = readAll(in);
            c.disconnect();

            if (code != 200) {
                throw new IOException("HTTP " + code
                        + (resp.length >= 2 ? " / IPP " + statusHex(resp) : ""));
            }
            return resp;
        }

        throw new IOException("重定向次数过多: " + current);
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
        if (r.length < 2) return -1;
        return ((r[0] & 0xFF) << 8) | (r[1] & 0xFF);
    }

    private static String statusHex(byte[] r) {
        int s = statusOf(r);
        return s < 0 ? "0x????" : String.format(Locale.US, "0x%04X", s);
    }

    public static Probe probe(String ip) throws IOException {
        IOException last = null;

        for (String path : PATHS) {
            try {
                byte[] req = request(0x000B, ip, path, null, null);
                byte[] resp = post(ip, path, req, null);
                int st = statusOf(resp);

                if (st < 0 || st >= 0x0100) {
                    last = new IOException("IPP " + statusHex(resp) + " @ " + path);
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
                last = e;
            }
        }
        throw last != null ? last : new IOException("未找到 IPP 端点");
    }

    public static PrintResult printPdf(String ip, String path, String jobName, File pdf) throws IOException {
        if (path == null || path.isEmpty()) {
            path = probe(ip).path;
        }

        byte[] req = request(0x0002, ip, path, jobName, "application/pdf");
        byte[] resp = post(ip, path, req, pdf);

        PrintResult r = new PrintResult();
        r.status = statusOf(resp);
        r.ok = r.status >= 0 && r.status < 0x0100;
        r.message = r.ok ? "成功 " + statusHex(resp)
                : statusHex(resp) + " " + label(r.status);
        return r;
    }

    private static String label(int s) {
        switch (s) {
            case 0x0000: return "成功";
            case 0x0001: return "成功（部分属性被忽略）";
            case 0x0002: return "成功（属性已调整）";
            case 0x0400: return "客户端请求错误";
            case 0x0401: return "禁止访问";
            case 0x0403: return "需要认证";
            case 0x0404: return "未授权";
            case 0x0405: return "当前不可用";
            case 0x0406: return "超时";
            case 0x0407: return "找不到资源";
            case 0x0409: return "请求实体过大";
            case 0x040B: return "不支持该文档格式";
            case 0x040C: return "不支持该属性";
            case 0x040E: return "不支持该字符集";
            case 0x0412: return "文档格式错误";
            case 0x0500: return "打印机内部错误";
            case 0x0501: return "不支持该操作";
            case 0x0503: return "服务不可用";
            case 0x0507: return "打印机忙";
            default: return "错误";
        }
    }
}
