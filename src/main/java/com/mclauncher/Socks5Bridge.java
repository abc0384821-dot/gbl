package com.mclauncher;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 1.7 下载中心：本机 SOCKS5 转 HTTP 代理的小隧道。
 *
 * <p>为什么需要它：JDK 的 {@code java.net.http.HttpClient}（Modrinth / CurseForge / GitHub 元数据与
 * RaceFetch 竞速下载都走它）只认 HTTP 代理，对 {@code Proxy.Type.SOCKS} 会静默退回直连；而
 * {@code HttpURLConnection} 虽然原生支持 SOCKS，但两条路径不能一套配置。这里在本机回环起一个极小的
 * HTTP 代理（{@code CONNECT host:port} → SOCKS5 握手 → 原样转发字节），{@code ProxyRoute} 统一把
 * SOCKS5 手动配置翻译成 {@code 127.0.0.1:<临时端口>} 的 HTTP 代理：HttpClient 与 HttpURLConnection
 * 两条路径都能真正走 SOCKS5，无需第三方库，也不改动系统代理设置。
 *
 * <p>只监听 {@code 127.0.0.1} 的临时端口，线程全部 daemon，随进程退出；不落盘、不记录任何流量内容。
 */
public final class Socks5Bridge {

    private static final Object LOCK = new Object();
    private static ServerSocket server;
    private static int localPort = -1;
    private static String upstreamHost = "";
    private static int upstreamPort = -1;

    private Socks5Bridge() {
    }

    /**
     * 确保本机桥正在监听并指向 {@code host:port}（上游 SOCKS5）。上游变化时自动换绑新端口。
     *
     * @return 本机 HTTP 代理端口（{@code 127.0.0.1:<port>}）
     */
    public static int ensure(String host, int port) throws IOException {
        synchronized (LOCK) {
            if (server != null && !server.isClosed()
                    && host.equalsIgnoreCase(upstreamHost) && port == upstreamPort) {
                return localPort;
            }
            stopLocked();
            ServerSocket ss = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
            server = ss;
            localPort = ss.getLocalPort();
            upstreamHost = host;
            upstreamPort = port;
            Thread t = new Thread(() -> acceptLoop(ss), "gbl-socks-bridge");
            t.setDaemon(true);
            t.start();
            return localPort;
        }
    }

    /** 拆掉本机桥（代理配置切换到自动 / 直连时调用；下次 ensure 会重新建）。 */
    public static void reset() {
        synchronized (LOCK) {
            stopLocked();
        }
    }

    private static void stopLocked() {
        ServerSocket s = server;
        server = null;
        localPort = -1;
        upstreamHost = "";
        upstreamPort = -1;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
                // 关不掉也不影响：只是本机端口，进程退出自然释放
            }
        }
    }

    private static void acceptLoop(ServerSocket ss) {
        while (!ss.isClosed()) {
            Socket client;
            try {
                client = ss.accept();
            } catch (IOException ex) {
                if (ss.isClosed()) {
                    return;
                }
                continue;
            }
            Thread t = new Thread(() -> handle(client), "gbl-socks-bridge-conn");
            t.setDaemon(true);
            t.start();
        }
    }

    private static void handle(Socket client) {
        try (Socket c = client) {
            c.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(c.getInputStream(), 16 * 1024);
            OutputStream out = c.getOutputStream();
            String first = readLine(in);
            if (first == null || first.isEmpty()) {
                return;
            }
            String[] parts = first.split(" ");
            if (parts.length < 2) {
                writeError(out, 400, "Bad Request");
                return;
            }
            String method = parts[0].toUpperCase(Locale.ROOT);
            String target = parts[1];
            if ("CONNECT".equals(method)) {
                String[] hp = splitHostPort(target);
                if (hp == null) {
                    writeError(out, 400, "Bad Request");
                    return;
                }
                // 把剩余请求头读干净（CONNECT 通常只有 Host / Proxy-Connection）
                String line;
                while ((line = readLine(in)) != null && !line.isEmpty()) {
                    // 丢弃
                }
                Socket remote;
                try {
                    remote = openSocks(hp[0], Integer.parseInt(hp[1]));
                } catch (IOException | RuntimeException ex) {
                    writeError(out, 502, "Bad Gateway");
                    return;
                }
                out.write("HTTP/1.1 200 Connection Established\r\nProxy-Agent: GBL\r\n\r\n"
                        .getBytes(StandardCharsets.US_ASCII));
                out.flush();
                try (Socket r = remote) {
                    r.setTcpNoDelay(true);
                    Thread up = new Thread(() -> pumpQuietly(c, r, in), "gbl-socks-up");
                    up.setDaemon(true);
                    up.start();
                    pumpQuietly(r, c, r.getInputStream());
                }
                return;
            }
            // 明文 HTTP 代理请求（http:// 开头）：改写为相对路径后经 SOCKS5 转发
            URI uri;
            try {
                uri = URI.create(target);
            } catch (IllegalArgumentException ex) {
                writeError(out, 400, "Bad Request");
                return;
            }
            String host = uri.getHost();
            if (host == null) {
                writeError(out, 400, "Bad Request");
                return;
            }
            int port = uri.getPort() > 0 ? uri.getPort() : 80;
            StringBuilder head = new StringBuilder();
            String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
            if (uri.getRawQuery() != null) {
                path += "?" + uri.getRawQuery();
            }
            head.append(method).append(' ').append(path).append(' ')
                    .append(parts.length >= 3 ? parts[2] : "HTTP/1.1").append("\r\n");
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                String lower = line.toLowerCase(Locale.ROOT);
                if (lower.startsWith("proxy-connection:") || lower.startsWith("proxy-authorization:")) {
                    continue;
                }
                head.append(line).append("\r\n");
            }
            head.append("\r\n");
            Socket remote;
            try {
                remote = openSocks(host, port);
            } catch (IOException | RuntimeException ex) {
                writeError(out, 502, "Bad Gateway");
                return;
            }
            try (Socket r = remote) {
                r.setTcpNoDelay(true);
                r.getOutputStream().write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
                r.getOutputStream().flush();
                pumpQuietly(r, c, r.getInputStream());
            }
        } catch (IOException | RuntimeException ignored) {
            // 单个连接失败不影响本机桥继续服务
        }
    }

    /** 双向拷贝：从 remote 读到 client（或反向）。任何一端断开即结束。 */
    private static void pumpQuietly(Socket src, Socket dst, InputStream alreadyOpened) {
        try {
            InputStream in = alreadyOpened != null ? alreadyOpened : src.getInputStream();
            OutputStream out = dst.getOutputStream();
            byte[] buf = new byte[32 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (IOException | RuntimeException ignored) {
            // 对端关闭 / 超时：结束这一路
        } finally {
            try {
                dst.shutdownOutput();
            } catch (IOException | RuntimeException ignored) {
                // 已关
            }
        }
    }

    /** 对上游 SOCKS5 建一条到 {@code host:port} 的 CONNECT 隧道（无认证）。 */
    private static Socket openSocks(String host, int port) throws IOException {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(upstreamHost, upstreamPort), 8000);
            s.setSoTimeout(8000);
            OutputStream out = s.getOutputStream();
            InputStream in = s.getInputStream();
            out.write(new byte[]{5, 1, 0});
            out.flush();
            byte[] greet = readFully(in, 2);
            if (greet[0] != 5 || greet[1] != 0) {
                throw new IOException("SOCKS5 代理不接受免认证连接");
            }
            byte[] hb = host.getBytes(StandardCharsets.UTF_8);
            if (hb.length > 255) {
                throw new IOException("目标主机名过长");
            }
            byte[] req = new byte[7 + hb.length];
            req[0] = 5;
            req[1] = 1;   // CONNECT
            req[2] = 0;
            req[3] = 3;   // 域名
            req[4] = (byte) hb.length;
            System.arraycopy(hb, 0, req, 5, hb.length);
            req[5 + hb.length] = (byte) ((port >> 8) & 0xff);
            req[6 + hb.length] = (byte) (port & 0xff);
            out.write(req);
            out.flush();
            byte[] rep = readFully(in, 4);
            if (rep[0] != 5 || rep[1] != 0) {
                throw new IOException("SOCKS5 代理拒绝连接（code=" + (rep[1] & 0xff) + "）");
            }
            int addrLen;
            switch (rep[3]) {
                case 1 -> addrLen = 4;
                case 3 -> addrLen = 1 + (readFully(in, 1)[0] & 0xff);
                case 4 -> addrLen = 16;
                default -> throw new IOException("SOCKS5 回应格式不认识");
            }
            readFully(in, addrLen + 2);
            s.setSoTimeout(0);
            return s;
        } catch (IOException | RuntimeException ex) {
            try {
                s.close();
            } catch (IOException ignored) {
                // 关不掉也无妨
            }
            throw ex;
        }
    }

    private static byte[] readFully(InputStream in, int n) throws IOException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) {
                throw new IOException("SOCKS5 代理提前断开连接");
            }
            off += r;
        }
        return buf;
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int b;
        while ((b = in.read()) >= 0) {
            if (b == '\n') {
                int len = sb.length();
                if (len > 0 && sb.charAt(len - 1) == '\r') {
                    sb.setLength(len - 1);
                }
                return sb.toString();
            }
            sb.append((char) b);
            if (sb.length() > 16 * 1024) {
                throw new IOException("请求头过长");
            }
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private static void writeError(OutputStream out, int code, String reason) {
        try {
            out.write(("HTTP/1.1 " + code + " " + reason + "\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();
        } catch (IOException ignored) {
            // 对端已断开
        }
    }

    private static String[] splitHostPort(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        int idx;
        if (s.startsWith("[")) {
            int end = s.indexOf(']');
            if (end < 0 || end + 1 >= s.length() || s.charAt(end + 1) != ':') {
                return null;
            }
            return new String[]{s.substring(1, end), s.substring(end + 2)};
        }
        idx = s.lastIndexOf(':');
        if (idx <= 0 || idx == s.length() - 1) {
            return null;
        }
        return new String[]{s.substring(0, idx), s.substring(idx + 1)};
    }
}
