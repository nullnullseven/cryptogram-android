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

import java.io.FileDescriptor;
import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URL;
import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

final class Pictures {

    interface Answer {
        void run(Bitmap picture);
    }

    static final int MAX_EACH = 20;
    private static final int MAX_CACHE = 48 * 1024 * 1024, MAX_ADDRESS = 2000;
    private static final int MAX_QUIET = 2 * 1024 * 1024, MAX_TIME = 25_000, OPEN_TIME = 10_000;
    private static final int PART = 4096;

    private final ExecutorService threads = Executors.newFixedThreadPool(2);
    private final LruCache<String, Bitmap> cache = new LruCache<String, Bitmap>(MAX_CACHE) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return value.getByteCount();
        }
    };
    private final LruCache<String, Bitmap> bigs = new LruCache<>(2);
    private volatile Connection connection;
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
            final int from = b[0] == 0x20 && b[1] == 2 ? 2 : b[0] == 0 && b[1] == 0x64 && (b[2] & 0xff) == 0xff && (b[3] & 0xff) == 0x9b ? 12 : -1;
            try {
                return (b[0] & 0xfe) != 0xfc && (from >= 0 ? isPublic(InetAddress.getByAddress(java.util.Arrays.copyOfRange(b, from, from + 4))) : b[0] != 0);
            } catch (java.net.UnknownHostException e) {
                return false;
            }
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

    static byte[] load(String address, int max) throws IOException {
        final byte[] data = Web.load(address, "image/webp,image/jpeg,image/png,image/gif", true, max, MAX_TIME);
        if (!isPicture(data)) {
            throw new IOException("not a picture");
        }
        return data;
    }

    Bitmap ready(String address) {
        return cache.get(address);
    }

    Bitmap readyBig(String address) {
        return bigs.get(address);
    }

    void forgetBig() {
        bigs.evictAll();
    }

    void load(String address, int side, boolean chosen, BooleanSupplier wanted, Answer answer) {
        load(cache, address, side, chosen, wanted, answer);
    }

    void loadBig(String address, BooleanSupplier wanted, Answer answer) {
        load(bigs, address, PictureService.MAX_SIDE, true, wanted, answer);
    }

    private void load(LruCache<String, Bitmap> to, String address, int side, boolean chosen, BooleanSupplier wanted, Answer answer) {
        if (closed) {
            return;
        }
        threads.execute(() -> {
            Bitmap picture = to.get(address);
            try {
                if (picture == null && !closed && wanted.getAsBoolean()) {
                    picture = open(load(address, chosen ? PictureService.MAX_BYTES : MAX_QUIET), Math.min(side, PictureService.MAX_SIDE));
                }
            } catch (Throwable e) {
                FileLog.e(e.toString());
            }
            final Bitmap result = picture;
            AndroidUtilities.runOnUIThread(() -> {
                if (!closed) {
                    if (result != null) {
                        to.put(address, result);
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
        bigs.evictAll();
        final Connection last = connection;
        if (last != null) {
            last.stop();
        }
    }

    private synchronized Bitmap open(byte[] data, int side) throws Exception {
        final Connection connection = new Connection();
        this.connection = connection;
        try {
            if (closed) {
                throw new IOException("closed");
            }
            return open(connection.get(), data, side);
        } finally {
            connection.stop();
        }
    }

    private static Bitmap open(IBinder binder, byte[] data, int side) throws Exception {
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

        private final CountDownLatch waiting = new CountDownLatch(1);
        private volatile IBinder binder;
        private boolean bound, stopped;

        IBinder get() throws Exception {
            synchronized (this) {
                if (stopped) {
                    throw new IOException("closed");
                }
                bound = true;
                final Context context = ApplicationLoader.applicationContext;
                if (!context.bindService(new Intent(context, PictureService.class), this, Context.BIND_AUTO_CREATE)) {
                    throw new IOException("no service");
                }
            }
            if (!waiting.await(OPEN_TIME, TimeUnit.MILLISECONDS) || binder == null) {
                throw new IOException("no service");
            }
            return binder;
        }

        synchronized void stop() {
            stopped = true;
            if (bound) {
                bound = false;
                try {
                    ApplicationLoader.applicationContext.unbindService(this);
                } catch (Exception e) {
                    FileLog.e(e);
                }
            }
            waiting.countDown();
        }

        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            binder = service;
            waiting.countDown();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            stop();
        }
    }
}
