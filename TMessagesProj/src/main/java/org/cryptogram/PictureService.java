package org.cryptogram;

import android.app.Service;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Process;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;

public final class PictureService extends Service {

    static final int OPEN = IBinder.FIRST_CALL_TRANSACTION, MAX_BYTES = 8 * 1024 * 1024, MAX_SIDE = 2048;
    private static final long MAX_POINTS = 60_000_000;

    public static boolean isHere() {
        final int uid = Process.myUid() % 100_000;
        return uid >= 90_000 && uid <= 99_999;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return new Binder() {
            @Override
            protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws android.os.RemoteException {
                if (code != OPEN) {
                    return super.onTransact(code, data, reply, flags);
                }
                final int side = data.readInt();
                final ParcelFileDescriptor in = ParcelFileDescriptor.CREATOR.createFromParcel(data);
                final ParcelFileDescriptor out = ParcelFileDescriptor.CREATOR.createFromParcel(data);
                new Thread(() -> open(side, in, out)).start();
                return true;
            }
        };
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        Process.killProcess(Process.myPid());
    }

    private static void open(int side, ParcelFileDescriptor in, ParcelFileDescriptor out) {
        try (DataOutputStream answer = new DataOutputStream(new ParcelFileDescriptor.AutoCloseOutputStream(out));
             InputStream input = new ParcelFileDescriptor.AutoCloseInputStream(in)) {
            if (!isHere()) {
                return;
            }
            final Bitmap picture = decode(read(input), Math.max(1, Math.min(side, MAX_SIDE)));
            if (picture == null) {
                return;
            }
            final ByteBuffer points = ByteBuffer.allocate(picture.getWidth() * picture.getHeight() * 4);
            picture.copyPixelsToBuffer(points);
            answer.writeInt(picture.getWidth());
            answer.writeInt(picture.getHeight());
            answer.write(points.array());
        } catch (Throwable ignore) {
        }
    }

    private static byte[] read(InputStream in) throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final byte[] part = new byte[16 * 1024];
        for (int n; (n = in.read(part)) >= 0; ) {
            out.write(part, 0, n);
            if (out.size() > MAX_BYTES) {
                throw new IOException("too big");
            }
        }
        return out.toByteArray();
    }

    static int sample(int width, int height, int side) {
        int sample = 1;
        while (Math.max(width, height) / (sample * 2) >= side) {
            sample *= 2;
        }
        return sample;
    }

    private static Bitmap decode(byte[] data, int side) {
        final BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, options);
        final int width = options.outWidth, height = options.outHeight;
        if (width <= 0 || height <= 0 || (long) width * height > MAX_POINTS) {
            return null;
        }
        options.inJustDecodeBounds = false;
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        options.inSampleSize = sample(width, height, side);
        Bitmap picture = BitmapFactory.decodeByteArray(data, 0, data.length, options);
        if (picture == null) {
            return null;
        }
        final float scale = Math.min(1f, side / (float) Math.max(picture.getWidth(), picture.getHeight()));
        if (scale < 1f) {
            picture = Bitmap.createScaledBitmap(picture, Math.max(1, (int) (picture.getWidth() * scale)), Math.max(1, (int) (picture.getHeight() * scale)), true);
        }
        return picture.getConfig() == Bitmap.Config.ARGB_8888 ? picture : picture.copy(Bitmap.Config.ARGB_8888, false);
    }
}
