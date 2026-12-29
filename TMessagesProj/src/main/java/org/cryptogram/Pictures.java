package org.cryptogram;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Bitmap;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import android.util.LruCache;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;

import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URL;
import java.nio.ByteBuffer;
import java.util.Timer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

final class Pictures {

    interface Answer {
        void run(Bitmap picture);
    }

    static final int MAX_EACH = 4;
    private static final int MAX_CACHE = 48 * 1024 * 1024, MAX_JUMPS = 3, MAX_ADDRESS = 2000;
    private static final int TIMEOUT = 10_000, MAX_TIME = 25_000, OPEN_TIME = 10_000;
    private static final int PART = 4096;

    private final ExecutorService threads = Executors.newFixedThreadPool(2);
    private final LruCache<String, Bitmap> cache = new LruCache<String, Bitmap>(MAX_CACHE) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return value.getByteCount();
        }
    };
    private final Connection connection = new Connection();
    private volatile boolean closed;

    static String address(String typed) {
        if (typed == null || typed.length() > MAX_ADDRESS) {
            return null;
        }
        String text = typed.trim();
        if (text.regionMatches(true, 0, "http://", 0, 7)) {
            text = "https://" + text.substring(7);
        }
        try {
            final URL url = new URL(text);
            final String host = url.getHost();
            final boolean good = "https".equalsIgnoreCase(url.getProtocol()) && url.getUserInfo() == null && (url.getPort() == -1 || url.getPort() == 443)
                    && host.matches("[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)*\\.[A-Za-z][A-Za-z0-9-]*") && !text.matches("(?s).*[\\s\\p{Cntrl}\\\\].*");
            return good ? new URL("https", host, url.getFile()).toString() : null;
        } catch (Exception e) {
            return null;
        }
    }

    static boolean isPublic(InetAddress address) {
        final byte[] b = address.getAddress();
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress() || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return false;
        }
        if (address instanceof Inet6Address) {
            return (b[0] & 0xfe) != 0xfc;
        }
        final int first = b[0] & 0xff, second = b[1] & 0xff;
        return first != 0 && first < 240 && !(first == 100 && second >= 64 && second < 128);
    }

    static boolean isPicture(byte[] b) {
        return b.length > 16 && ((b[0] & 0xff) == 0xff && (b[1] & 0xff) == 0xd8 && (b[2] & 0xff) == 0xff
                || (b[0] & 0xff) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G'
                || b[0] == 'G' && b[1] == 'I' && b[2] == 'F' && b[3] == '8'
                || b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F' && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P');
    }

    static byte[] load(String address) throws IOException {
        final long end = SystemClock.elapsedRealtime() + MAX_TIME;
        String next = address(address);
        for (int jump = 0; jump <= MAX_JUMPS; jump++) {
            if (next == null) {
                throw new IOException("address");
            }
            final URL url = new URL(next);
            for (InetAddress one : InetAddress.getAllByName(url.getHost())) {
                if (!isPublic(one)) {
                    throw new IOException("not public");
                }
            }
            final HttpURLConnection connection = (HttpURLConnection) url.openConnection();
            final Timer timer = Rss.limit(connection, Math.max(1, end - SystemClock.elapsedRealtime()));
            try {
                connection.setInstanceFollowRedirects(false);
                connection.setConnectTimeout(TIMEOUT);
                connection.setReadTimeout(TIMEOUT);
                connection.setUseCaches(false);
                connection.setRequestProperty("User-Agent", "Mozilla/5.0");
                connection.setRequestProperty("Accept", "image/webp,image/jpeg,image/png,image/gif");
                final int code = connection.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    final String location = connection.getHeaderField("Location");
                    next = location == null ? null : address(new URL(url, location).toString());
                    continue;
                }
                if (code != HttpURLConnection.HTTP_OK) {
                    throw new IOException("HTTP " + code);
                }
                try (InputStream in = connection.getInputStream()) {
                    final byte[] data = read(in, end);
                    if (!isPicture(data)) {
                        throw new IOException("not a picture");
                    }
                    return data;
                }
            } finally {
                timer.cancel();
                connection.disconnect();
            }
        }
        throw new IOException("redirects");
    }

    private static byte[] read(InputStream in, long end) throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final byte[] part = new byte[16 * 1024];
        for (int n; (n = in.read(part)) >= 0; ) {
            out.write(part, 0, n);
            if (out.size() > PictureService.MAX_BYTES || SystemClock.elapsedRealtime() > end) {
                throw new IOException("too big");
            }
        }
        return out.toByteArray();
    }

    Bitmap ready(String address) {
        return cache.get(address);
    }

    void load(String address, int side, Answer answer) {
        if (closed) {
            return;
        }
        threads.execute(() -> {
            Bitmap picture = cache.get(address);
            try {
                if (picture == null && !closed) {
                    picture = open(load(address), Math.min(side, PictureService.MAX_SIDE));
                }
            } catch (Throwable e) {
                FileLog.e(e.toString());
            }
            final Bitmap result = picture;
            AndroidUtilities.runOnUIThread(() -> {
                if (!closed) {
                    if (result != null) {
                        cache.put(address, result);
                    }
                    answer.run(result);
                }
            });
        });
    }

    void close() {
        closed = true;
        threads.shutdownNow();
        cache.evictAll();
        connection.stop();
    }

    private synchronized Bitmap open(byte[] data, int side) throws Exception {
        final IBinder binder;
        try {
            binder = connection.get();
        } catch (Throwable e) {
            connection.stop();
            throw e;
        }
        if (closed) {
            connection.stop();
            throw new IOException("closed");
        }
        final ParcelFileDescriptor[] to = ParcelFileDescriptor.createPipe(), from = ParcelFileDescriptor.createPipe();
        try {
            final Parcel parcel = Parcel.obtain();
            try {
                parcel.writeInt(side);
                to[0].writeToParcel(parcel, 0);
                from[1].writeToParcel(parcel, 0);
                binder.transact(PictureService.OPEN, parcel, null, IBinder.FLAG_ONEWAY);
            } finally {
                parcel.recycle();
                to[0].close();
                from[1].close();
            }
            final long end = SystemClock.elapsedRealtime() + OPEN_TIME;
            for (int at = 0; at < data.length; ) {
                await(to[1].getFileDescriptor(), OsConstants.POLLOUT, end);
                at += Os.write(to[1].getFileDescriptor(), data, at, Math.min(PART, data.length - at));
            }
            to[1].close();
            final ByteBuffer size = ByteBuffer.wrap(read(from[0].getFileDescriptor(), 8, end));
            final int width = size.getInt(), height = size.getInt();
            if (width <= 0 || height <= 0 || width > side || height > side) {
                throw new IOException("size");
            }
            final byte[] points = read(from[0].getFileDescriptor(), width * height * 4, end);
            final Bitmap picture = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            picture.copyPixelsFromBuffer(ByteBuffer.wrap(points));
            return picture;
        } catch (Throwable e) {
            connection.stop();
            throw e;
        } finally {
            to[1].close();
            from[0].close();
        }
    }

    private static byte[] read(FileDescriptor in, int length, long end) throws Exception {
        final byte[] data = new byte[length];
        for (int at = 0; at < length; ) {
            await(in, OsConstants.POLLIN, end);
            final int n = Os.read(in, data, at, length - at);
            if (n <= 0) {
                throw new IOException("closed");
            }
            at += n;
        }
        return data;
    }

    private static void await(FileDescriptor file, int event, long end) throws Exception {
        final StructPollfd poll = new StructPollfd();
        poll.fd = file;
        poll.events = (short) event;
        final long left = end - SystemClock.elapsedRealtime();
        if (left <= 0 || Os.poll(new StructPollfd[]{poll}, (int) left) <= 0) {
            throw new IOException("too long");
        }
    }

    private static final class Connection implements ServiceConnection {

        private IBinder binder;
        private boolean bound;
        private CountDownLatch waiting = new CountDownLatch(1);

        IBinder get() throws Exception {
            final CountDownLatch latch;
            synchronized (this) {
                if (binder != null && binder.isBinderAlive()) {
                    return binder;
                }
                if (bound && binder != null) {
                    stop();
                }
                latch = waiting;
                if (!bound) {
                    final Context context = ApplicationLoader.applicationContext;
                    bound = true;
                    if (!context.bindService(new Intent(context, PictureService.class), this, Context.BIND_AUTO_CREATE)) {
                        stop();
                        throw new IOException("no service");
                    }
                }
            }
            if (!latch.await(OPEN_TIME, TimeUnit.MILLISECONDS)) {
                stop();
                throw new IOException("no service");
            }
            synchronized (this) {
                if (binder == null) {
                    throw new IOException("no service");
                }
                return binder;
            }
        }

        synchronized void stop() {
            if (bound) {
                bound = false;
                try {
                    ApplicationLoader.applicationContext.unbindService(this);
                } catch (Exception e) {
                    FileLog.e(e);
                }
            }
            binder = null;
            waiting = new CountDownLatch(1);
        }

        @Override
        public synchronized void onServiceConnected(ComponentName name, IBinder service) {
            if (bound) {
                binder = service;
                waiting.countDown();
            }
        }

        @Override
        public synchronized void onServiceDisconnected(ComponentName name) {
            stop();
        }
    }
}
