package com.robotnode.core.http;

import com.robotnode.core.Logs;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.nio.charset.Charset;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Small HTTP/1.1 server: keep-alive, bounded thread pool, request limits, and long-running
 * responses (MJPEG, server-sent events) with a watchdog that drops clients whose writes stall.
 */
public final class HttpServer {
    private static final String TAG = "http";
    private static final Charset LATIN1 = Charset.forName("ISO-8859-1");
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int MAX_HEADER = 16 * 1024;
    private static final int MAX_BODY = 64 * 1024;
    private static final int FIRST_REQUEST_TIMEOUT_MS = 15000;
    private static final int IDLE_TIMEOUT_MS = 5000;
    private static final long STALL_MS = 10000;

    public interface Handler {
        void handle(Request req, Response res) throws IOException;
    }

    public static final class Request {
        public final String method;
        public final String path;
        public final Map<String, String> query;
        public final Map<String, String> headers;
        public final byte[] body;
        public final String remote;
        private Map<String, String> form;

        Request(String method, String path, Map<String, String> query, Map<String, String> headers, byte[] body, String remote) {
            this.method = method;
            this.path = path;
            this.query = query;
            this.headers = headers;
            this.body = body;
            this.remote = remote;
        }

        public String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }

        public String bodyText() {
            return new String(body, UTF8);
        }

        /** Query parameter, else form field (application/x-www-form-urlencoded body). */
        public String param(String name) {
            String v = query.get(name);
            if (v != null) {
                return v;
            }
            if (form == null) {
                String ct = header("content-type");
                form = ct != null && ct.toLowerCase(Locale.ROOT).startsWith("application/x-www-form-urlencoded")
                        ? parseQuery(bodyText()) : Collections.<String, String>emptyMap();
            }
            return form.get(name);
        }
    }

    public final class Response {
        private final Socket socket;
        private final OutputStream out;
        boolean committed;
        boolean streamed;
        boolean keepAlive;

        Response(Socket socket, OutputStream out) {
            this.socket = socket;
            this.out = out;
        }

        public void send(int code, String type, byte[] body, String... extraHeaders) throws IOException {
            if (committed) {
                return;
            }
            committed = true;
            StringBuilder h = new StringBuilder(256);
            h.append("HTTP/1.1 ").append(code).append(' ').append(reason(code)).append("\r\n");
            h.append("Content-Type: ").append(type).append("\r\n");
            h.append("Content-Length: ").append(body.length).append("\r\n");
            h.append("Cache-Control: no-store\r\n");
            h.append("X-Content-Type-Options: nosniff\r\n");
            for (int i = 0; i + 1 < extraHeaders.length; i += 2) {
                h.append(extraHeaders[i]).append(": ").append(extraHeaders[i + 1]).append("\r\n");
            }
            h.append("Connection: ").append(keepAlive ? "keep-alive" : "close").append("\r\n\r\n");
            out.write(h.toString().getBytes(LATIN1));
            out.write(body);
            out.flush();
        }

        public void text(int code, String text) throws IOException {
            send(code, "text/plain; charset=utf-8", text.getBytes(UTF8));
        }

        public void json(int code, String json) throws IOException {
            send(code, "application/json; charset=utf-8", json.getBytes(UTF8));
        }

        /** Starts an open-ended response (the connection closes when the handler returns). */
        public OutputStream stream(String type) throws IOException {
            committed = true;
            streamed = true;
            keepAlive = false;
            String h = "HTTP/1.1 200 OK\r\nContent-Type: " + type + "\r\nCache-Control: no-store\r\n"
                    + "X-Accel-Buffering: no\r\nConnection: close\r\n\r\n";
            Watched w = new Watched(socket, out);
            w.write(h.getBytes(LATIN1));
            w.flush();
            return w;
        }
    }

    /** Output stream that the watchdog can close if a single write blocks too long. */
    private final class Watched extends OutputStream {
        final Socket socket;
        final OutputStream out;
        volatile long writingSince;

        Watched(Socket socket, OutputStream out) {
            this.socket = socket;
            this.out = out;
            streams.add(this);
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            writingSince = System.currentTimeMillis();
            try {
                out.write(b, off, len);
            } finally {
                writingSince = 0;
            }
        }

        @Override
        public void flush() throws IOException {
            writingSince = System.currentTimeMillis();
            try {
                out.flush();
            } finally {
                writingSince = 0;
            }
        }

        @Override
        public void close() {
            streams.remove(this);
        }
    }

    private final int port;
    private final Handler handler;
    private final int threads;
    private final Set<Watched> streams = Collections.newSetFromMap(new ConcurrentHashMap<Watched, Boolean>());
    private final Set<Socket> open = Collections.newSetFromMap(new ConcurrentHashMap<Socket, Boolean>());
    private volatile ServerSocket server;
    private volatile ThreadPoolExecutor pool;
    private volatile boolean running;

    public HttpServer(int port, Handler handler, int threads) {
        this.port = port;
        this.handler = handler;
        this.threads = threads;
    }

    public synchronized void start() throws IOException {
        ServerSocket ss = new ServerSocket();
        try {
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(port), 32);
        } catch (IOException e) {
            ss.close();
            throw e;
        }
        server = ss;
        final AtomicInteger n = new AtomicInteger();
        ThreadPoolExecutor p = new ThreadPoolExecutor(threads, threads, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(32), new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "http-" + n.incrementAndGet());
                t.setDaemon(true);
                return t;
            }
        });
        p.allowCoreThreadTimeOut(true);
        pool = p;
        running = true;
        Thread acceptor = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "http-accept");
        acceptor.setDaemon(true);
        acceptor.start();
        Thread watchdog = new Thread(new Runnable() {
            @Override
            public void run() {
                while (running) {
                    long now = System.currentTimeMillis();
                    for (Watched w : streams) {
                        long since = w.writingSince;
                        if (since > 0 && now - since > STALL_MS) {
                            closeQuietly(w.socket);
                            streams.remove(w);
                        }
                    }
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        }, "http-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
    }

    public int port() {
        ServerSocket s = server;
        return s != null ? s.getLocalPort() : port;
    }

    public void stop() {
        running = false;
        closeQuietly(server);
        for (Socket s : open) {
            closeQuietly(s);
        }
        ThreadPoolExecutor p = pool;
        if (p != null) {
            p.shutdownNow();
        }
    }

    private void acceptLoop() {
        while (running) {
            final Socket s;
            try {
                s = server.accept();
            } catch (IOException e) {
                if (running && Logs.ready("http-accept", 10000)) {
                    Logs.w(TAG, "accept: " + e.getMessage());
                }
                if (!running) {
                    return;
                }
                continue;
            }
            try {
                pool.execute(new Runnable() {
                    @Override
                    public void run() {
                        serve(s);
                    }
                });
            } catch (RejectedExecutionException e) {
                closeQuietly(s);
            }
        }
    }

    private void serve(Socket s) {
        open.add(s);
        try {
            s.setTcpNoDelay(true);
            s.setSoTimeout(FIRST_REQUEST_TIMEOUT_MS);
            InputStream in = new BufferedInputStream(s.getInputStream(), 8192);
            OutputStream out = s.getOutputStream();
            String remote = s.getInetAddress() == null ? "?" : s.getInetAddress().getHostAddress();
            for (int count = 0; running && count < 200; count++) {
                Request req;
                try {
                    req = readRequest(in, remote);
                } catch (SocketTimeoutException e) {
                    return;
                }
                if (req == null) {
                    return;
                }
                Response res = new Response(s, out);
                String conn = req.header("connection");
                res.keepAlive = conn == null ? !"HTTP/1.0".equals(req.headers.get(":version")) : !conn.equalsIgnoreCase("close");
                if (req.body == null) {
                    res.keepAlive = false;
                    res.json(413, "{\"ok\":false,\"message\":\"request too large\"}");
                    return;
                }
                try {
                    handler.handle(req, res);
                } catch (IOException e) {
                    return;
                } catch (RuntimeException e) {
                    Logs.e(TAG, "handler failed for " + req.path, e);
                    if (!res.committed) {
                        res.json(500, "{\"ok\":false,\"message\":\"internal error\"}");
                    }
                }
                if (!res.committed) {
                    res.json(500, "{\"ok\":false,\"message\":\"no response\"}");
                }
                if (res.streamed || !res.keepAlive) {
                    return;
                }
                s.setSoTimeout(IDLE_TIMEOUT_MS);
            }
        } catch (IOException e) {
            // client went away
        } finally {
            open.remove(s);
            closeQuietly(s);
        }
    }

    /** Null at end of stream. A request whose body is too large comes back with body == null. */
    private static Request readRequest(InputStream in, String remote) throws IOException {
        String line = readLine(in);
        if (line == null) {
            return null;
        }
        while (line.isEmpty()) {   // tolerate stray CRLFs between requests
            line = readLine(in);
            if (line == null) {
                return null;
            }
        }
        String[] parts = line.split(" ");
        if (parts.length < 2) {
            throw new IOException("bad request line");
        }
        Map<String, String> headers = new LinkedHashMap<String, String>();
        headers.put(":version", parts.length > 2 ? parts[2] : "HTTP/1.0");
        int size = line.length();
        String h;
        while ((h = readLine(in)) != null && !h.isEmpty()) {
            size += h.length();
            if (size > MAX_HEADER) {
                throw new IOException("headers too large");
            }
            int c = h.indexOf(':');
            if (c > 0) {
                headers.put(h.substring(0, c).trim().toLowerCase(Locale.ROOT), h.substring(c + 1).trim());
            }
        }
        String target = parts[1];
        int q = target.indexOf('?');
        String path = q >= 0 ? target.substring(0, q) : target;
        Map<String, String> query = q >= 0 ? parseQuery(target.substring(q + 1)) : new LinkedHashMap<String, String>();
        byte[] body = new byte[0];
        String cl = headers.get("content-length");
        if (cl != null) {
            long len;
            try {
                len = Long.parseLong(cl.trim());
            } catch (NumberFormatException e) {
                throw new IOException("bad content-length");
            }
            if (len > MAX_BODY || len < 0) {
                skip(in, len);
                body = null;
            } else {
                body = new byte[(int) len];
                int off = 0;
                while (off < len) {
                    int r = in.read(body, off, (int) len - off);
                    if (r < 0) {
                        throw new IOException("truncated body");
                    }
                    off += r;
                }
            }
        } else if (headers.containsKey("transfer-encoding")) {
            throw new IOException("chunked requests not supported");
        }
        return new Request(parts[0].toUpperCase(Locale.ROOT), urlDecode(path), query, headers, body, remote);
    }

    private static void skip(InputStream in, long len) throws IOException {
        long left = Math.min(len, 1 << 20);
        while (left > 0) {
            long n = in.skip(left);
            if (n <= 0) {
                return;
            }
            left -= n;
        }
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder(64);
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') {
                int n = sb.length();
                if (n > 0 && sb.charAt(n - 1) == '\r') {
                    sb.setLength(n - 1);
                }
                return sb.toString();
            }
            sb.append((char) c);
            if (sb.length() > MAX_HEADER) {
                throw new IOException("line too long");
            }
        }
        return sb.length() > 0 ? sb.toString() : null;
    }

    public static Map<String, String> parseQuery(String q) {
        Map<String, String> m = new LinkedHashMap<String, String>();
        if (q == null || q.isEmpty()) {
            return m;
        }
        for (String pair : q.split("&")) {
            int e = pair.indexOf('=');
            String k = urlDecode(e >= 0 ? pair.substring(0, e) : pair);
            String v = e >= 0 ? urlDecode(pair.substring(e + 1)) : "";
            if (!m.containsKey(k)) {
                m.put(k, v);
            }
        }
        return m;
    }

    static String urlDecode(String s) {
        try {
            return URLDecoder.decode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    static String reason(int code) {
        switch (code) {
            case 200:
                return "OK";
            case 204:
                return "No Content";
            case 400:
                return "Bad Request";
            case 401:
                return "Unauthorized";
            case 403:
                return "Forbidden";
            case 404:
                return "Not Found";
            case 405:
                return "Method Not Allowed";
            case 409:
                return "Conflict";
            case 413:
                return "Payload Too Large";
            case 503:
                return "Service Unavailable";
            default:
                return code < 400 ? "OK" : "Error";
        }
    }

    static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (IOException ignored) {
                // already closed
            }
        }
    }
}
