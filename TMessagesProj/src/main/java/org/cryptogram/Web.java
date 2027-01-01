package org.cryptogram;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.IDN;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPInputStream;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

final class Web {

    static SSLSocketFactory factory;
    static boolean local;
    private static volatile boolean older;
    private static final int TIMEOUT = 10_000, STEP = 400, MAX_HEAD = 64 * 1024, MAX_JUMPS = 5, MAX_FILE = 8000;

    private Web() {}

    static byte[] load(String address, String accept, boolean picture, int max, int time) throws IOException {
        final long end = System.nanoTime() + time * 1_000_000L;
        final ArrayList<Socket> sockets = new ArrayList<>();
        final Timer timer = closeLater(sockets, time);
        try {
            String next = address;
            for (int jump = 0; jump <= MAX_JUMPS; jump++) {
                next = picture ? Pictures.address(next) : next;
                final URL url = new URL(next == null ? "" : next);
                if (!"https".equalsIgnoreCase(url.getProtocol())) {
                    throw new IOException("https?");
                }
                final String host = IDN.toASCII(url.getHost());
                if (!host.matches("[A-Za-z0-9._-]{1,253}") || url.getFile().length() > MAX_FILE) {
                    throw new IOException("address");
                }
                final int port = url.getPort() == -1 ? 443 : url.getPort();
                try (Socket socket = connect(host, port, true, sockets, end)) {
                    socket.getOutputStream().write(("GET " + path(url.getFile()) + " HTTP/1.1\r\nHost: " + host + (port == 443 ? "" : ":" + port)
                            + "\r\nUser-Agent: Mozilla/5.0\r\nAccept: " + accept + "\r\nAccept-Encoding: " + (picture ? "identity" : "gzip") + "\r\nConnection: close\r\n"
                            + (Rss.isOn(next, "youtube.com") ? "Cookie: SOCS=CAI\r\n" : "") + "\r\n").getBytes(StandardCharsets.US_ASCII));
                    final InputStream in = new BufferedInputStream(socket.getInputStream(), 16 * 1024);
                    final HashMap<String, String> head = new HashMap<>();
                    int code = head(in, head);
                    for (int i = 0; i < 5 && code >= 100 && code < 200; i++) {
                        code = head(in, head);
                    }
                    final String location = head.get("location");
                    if (location != null && (code == 301 || code == 302 || code == 303 || code == 307 || code == 308)) {
                        next = new URL(url, location).toString().replaceFirst("(?i)^http://", "https://");
                        continue;
                    }
                    if (code != 200) {
                        throw new IOException("HTTP " + code);
                    }
                    return read(body(in, head), max, end);
                }
            }
            throw new IOException("redirects");
        } catch (RuntimeException e) {
            throw new IOException(e);
        } catch (IOException e) {
            throw System.nanoTime() < end ? e : new SocketTimeoutException();
        } finally {
            timer.cancel();
            close(sockets);
        }
    }

    static String path(String file) {
        final StringBuilder path = new StringBuilder(file.startsWith("/") ? "" : "/");
        for (byte b : file.getBytes(StandardCharsets.UTF_8)) {
            if (b <= 32 || b == 127 || "\"<>\\^`{|}".indexOf(b) >= 0) {
                path.append(String.format(Locale.US, "%%%02X", b & 255));
            } else {
                path.append((char) b);
            }
        }
        return path.toString();
    }

    private static int head(InputStream in, HashMap<String, String> values) throws IOException {
        final StringBuilder head = new StringBuilder();
        for (int line = 0; ; ) {
            final int b = in.read();
            if (b < 0) {
                throw new EOFException();
            }
            if (head.length() >= MAX_HEAD) {
                throw new IOException("head");
            }
            head.append((char) b);
            if (b == '\n') {
                if (line == 0) {
                    break;
                }
                line = 0;
            } else if (b != '\r') {
                line++;
            }
        }
        final String[] lines = head.toString().split("\r?\n");
        if (lines.length == 0 || !lines[0].matches("HTTP/1\\.[01] \\d{3}(?: .*)?")) {
            throw new IOException("head");
        }
        values.clear();
        for (int i = 1; i < lines.length; i++) {
            final int colon = lines[i].indexOf(':');
            if (colon > 0) {
                values.put(lines[i].substring(0, colon).trim().toLowerCase(Locale.US), lines[i].substring(colon + 1).trim());
            }
        }
        return Integer.parseInt(lines[0].substring(9, 12));
    }

    private static InputStream body(InputStream in, HashMap<String, String> head) throws IOException {
        final String transfer = head.get("transfer-encoding"), length = head.get("content-length"), coding = head.get("content-encoding");
        if (transfer != null && !transfer.equalsIgnoreCase("chunked") || transfer == null && length != null && !length.matches("\\d{1,15}")) {
            throw new IOException("body");
        }
        final InputStream body = transfer == null && length == null ? in : new Body(in, transfer != null ? -1 : Long.parseLong(length));
        if (coding == null || coding.isEmpty() || coding.equalsIgnoreCase("identity")) {
            return body;
        }
        if (!coding.equalsIgnoreCase("gzip") && !coding.equalsIgnoreCase("x-gzip")) {
            throw new IOException("coding");
        }
        return new GZIPInputStream(body, 16 * 1024);
    }

    private static final class Body extends InputStream {
        private final InputStream in;
        private final boolean chunks;
        private long left;
        private boolean first = true, over;

        Body(InputStream in, long length) {
            this.in = in;
            chunks = length < 0;
            left = Math.max(0, length);
        }

        @Override
        public int read() throws IOException {
            final byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 255;
        }

        @Override
        public int read(byte[] data, int from, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            if (left == 0 && chunks && !over) {
                if (!first && !line().isEmpty()) {
                    throw new IOException("chunk");
                }
                first = false;
                final String size = line().split(";", 2)[0].trim();
                if (!size.matches("[0-9A-Fa-f]{1,8}")) {
                    throw new IOException("chunk");
                }
                left = Long.parseLong(size, 16);
                over = left == 0;
            }
            if (left == 0) {
                return -1;
            }
            final int n = in.read(data, from, (int) Math.min(left, length));
            if (n < 0) {
                throw new EOFException();
            }
            left -= n;
            return n;
        }

        private String line() throws IOException {
            final StringBuilder line = new StringBuilder();
            for (int b; (b = in.read()) != '\n'; ) {
                if (b < 0 || line.length() > 1000) {
                    throw new IOException("chunk");
                }
                if (b != '\r') {
                    line.append((char) b);
                }
            }
            return line.toString();
        }
    }

    private static byte[] read(InputStream in, int max, long end) throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final byte[] part = new byte[16 * 1024];
        for (int n; (n = in.read(part)) >= 0; ) {
            out.write(part, 0, n);
            if (out.size() > max) {
                throw new IOException("too big");
            }
            if (System.nanoTime() > end) {
                throw new SocketTimeoutException();
            }
        }
        return out.toByteArray();
    }

    static Timer closeLater(ArrayList<Socket> sockets, int time) {
        final Timer timer = new Timer(true);
        timer.schedule(new TimerTask() {
            @Override
            public void run() {
                close(sockets);
            }
        }, time);
        return timer;
    }

    static void close(ArrayList<Socket> sockets) {
        synchronized (sockets) {
            for (Socket socket : sockets) {
                try {
                    socket.close();
                } catch (Exception e) {
                }
            }
        }
    }

    private static void add(ArrayList<Socket> sockets, Socket socket) {
        synchronized (sockets) {
            sockets.add(socket);
        }
    }

    static ArrayList<InetAddress> mixed(InetAddress[] all, boolean olderFirst) {
        final ArrayList<InetAddress> newer = new ArrayList<>(), old = new ArrayList<>(), mixed = new ArrayList<>();
        for (InetAddress address : all) {
            (address instanceof Inet4Address ? old : newer).add(address);
        }
        final ArrayList<InetAddress> first = olderFirst ? old : newer, second = olderFirst ? newer : old;
        for (int i = 0; i < Math.max(first.size(), second.size()); i++) {
            if (i < first.size()) {
                mixed.add(first.get(i));
            }
            if (i < second.size()) {
                mixed.add(second.get(i));
            }
        }
        return mixed;
    }

    static Socket connect(String host, int port, boolean stranger, ArrayList<Socket> sockets, long end) throws IOException {
        final List<Proxy> proxies = local ? null : ProxySelector.getDefault().select(URI.create("https://" + host + (port == 443 ? "" : ":" + port) + "/"));
        final Proxy proxy = proxies == null || proxies.isEmpty() ? Proxy.NO_PROXY : proxies.get(0);
        if (proxy.type() != Proxy.Type.DIRECT) {
            final InetSocketAddress by = (InetSocketAddress) proxy.address();
            final boolean http = proxy.type() == Proxy.Type.HTTP;
            final Socket plain = http ? new Socket() : new Socket(proxy);
            add(sockets, plain);
            plain.setSoTimeout(TIMEOUT);
            plain.connect(http ? new InetSocketAddress(by.getHostString(), by.getPort()) : InetSocketAddress.createUnresolved(host, port), TIMEOUT);
            if (http) {
                plain.getOutputStream().write(("CONNECT " + host + ":" + port + " HTTP/1.1\r\nHost: " + host + ":" + port + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                if (head(plain.getInputStream(), new HashMap<>()) != 200) {
                    throw new ConnectException("proxy");
                }
            }
            return secure(plain, host, port, sockets);
        }
        final ArrayList<InetAddress> all = mixed(InetAddress.getAllByName(host), older);
        if (stranger && !local) {
            all.removeIf(address -> !Pictures.isPublic(address));
        }
        if (all.isEmpty()) {
            throw new ConnectException("not public");
        }
        return race(all, host, port, sockets, end);
    }

    private static Socket race(List<InetAddress> all, String host, int port, ArrayList<Socket> sockets, long end) throws IOException {
        final LinkedBlockingQueue<Object> answers = new LinkedBlockingQueue<>();
        final AtomicBoolean over = new AtomicBoolean();
        final ArrayList<ArrayList<Socket>> runs = new ArrayList<>();
        IOException problem = null;
        try {
            for (int failed = 0; failed < all.size(); ) {
                final long left = (end - System.nanoTime()) / 1_000_000L;
                if (left <= 0) {
                    break;
                }
                if (runs.size() < all.size()) {
                    final ArrayList<Socket> own = new ArrayList<>();
                    final InetAddress address = all.get(runs.size());
                    runs.add(own);
                    final Thread thread = new Thread(() -> run(address, host, port, sockets, own, over, answers));
                    thread.setDaemon(true);
                    thread.start();
                }
                final Object answer = answers.poll(runs.size() < all.size() ? Math.min(left, STEP) : left, TimeUnit.MILLISECONDS);
                if (answer instanceof Socket) {
                    final Socket ready = (Socket) answer;
                    older = ready.getInetAddress() instanceof Inet4Address;
                    runs.removeIf(own -> own.contains(ready));
                    return ready;
                } else if (answer != null) {
                    problem = (IOException) answer;
                    failed++;
                }
            }
        } catch (InterruptedException e) {
            throw new IOException(e);
        } finally {
            over.set(true);
            for (ArrayList<Socket> own : runs) {
                close(own);
            }
        }
        throw problem != null && System.nanoTime() < end ? problem : new SocketTimeoutException();
    }

    private static void run(InetAddress address, String host, int port, ArrayList<Socket> sockets, ArrayList<Socket> own, AtomicBoolean over, LinkedBlockingQueue<Object> answers) {
        final Socket plain = new Socket();
        try {
            add(sockets, plain);
            add(own, plain);
            if (over.get()) {
                throw new SocketTimeoutException();
            }
            plain.setSoTimeout(TIMEOUT);
            plain.connect(new InetSocketAddress(address, port), TIMEOUT);
            final Socket ready = secure(plain, host, port, sockets);
            add(own, ready);
            if (over.compareAndSet(false, true)) {
                answers.add(ready);
            } else {
                ready.close();
            }
        } catch (Exception e) {
            try {
                plain.close();
            } catch (IOException ignored) {
            }
            answers.add(e instanceof IOException ? e : new IOException(e));
        }
    }

    private static Socket secure(Socket plain, String host, int port, ArrayList<Socket> sockets) throws IOException {
        SSLSocketFactory own = factory;
        if (own == null) {
            try {
                final SSLContext context = SSLContext.getInstance("TLS");
                context.init(null, null, null);
                own = context.getSocketFactory();
            } catch (java.security.GeneralSecurityException e) {
                throw new IOException(e);
            }
        }
        final SSLSocket socket = (SSLSocket) own.createSocket(plain, host, port, true);
        add(sockets, socket);
        socket.setSoTimeout(TIMEOUT);
        socket.startHandshake();
        if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, socket.getSession())) {
            socket.close();
            throw new SSLPeerUnverifiedException(host);
        }
        return socket;
    }
}
