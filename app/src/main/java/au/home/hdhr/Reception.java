package au.home.hdhr;

import android.net.Uri;

import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * How well the channel is really being received, counted from the stream itself as the player reads it.
 *
 * The HDHomeRun's signal figures can all read 100% while pieces of the broadcast are being lost. What
 * shows the loss is the stream: it comes in packets of 188 bytes, every packet of a track carries a
 * counter that goes up by one, and a packet the tuner could not make out comes marked as damaged. A step
 * in a track's count, or a damaged packet, is one loss. They are counted a second at a time, and
 * lastMinute() says how many there were in the last sixty seconds.
 */
class Reception {
    private final byte[] last = new byte[8192];     // each track's last counter + 1, 0 before its first packet
    private final int[] perSecond = new int[60];
    private long second;
    private final byte[] carry = new byte[188];     // a packet split between two reads
    private int carried;
    private long total;
    Teletext teletext;                              // reads the subtitles out of the same packets, if set
    volatile long pictureTime = -1;                 // the newest picture's time stamp read so far, in 90000ths

    synchronized void reset() {
        java.util.Arrays.fill(last, (byte) 0);
        java.util.Arrays.fill(perSecond, 0);
        carried = 0;
        total = 0;
        pictureTime = -1;
        second = System.currentTimeMillis() / 1000;
    }

    synchronized int lastMinute() {
        moveTo(System.currentTimeMillis() / 1000);
        int n = 0;
        for (int v : perSecond)
            n += v;
        return n;
    }

    synchronized long total() {
        return total;
    }

    private void moveTo(long now) {
        if (now == second)
            return;
        if (now - second >= 60 || now < second)
            java.util.Arrays.fill(perSecond, 0);
        else
            for (long s = second + 1; s <= now; s++)
                perSecond[(int) (s % 60)] = 0;
        second = now;
    }

    private void packet(byte[] b, int at) {
        if (b[at] != 0x47)
            return;                                 // out of step: not counted (the player finds its own step)
        if (teletext != null)
            teletext.feed(b, at);
        // the time of the newest picture read: subtitles are shown against it
        if ((b[at + 1] & 0xC0) == 0x40 && (b[at + 3] & 0x10) != 0) {
            int h = at + 4 + ((b[at + 3] & 0x20) != 0 ? 1 + (b[at + 4] & 0xFF) : 0);
            if (h + 14 <= at + 188 && b[h] == 0 && b[h + 1] == 0 && b[h + 2] == 1 && (b[h + 3] & 0xF0) == 0xE0 && (b[h + 7] & 0x80) != 0)
                pictureTime = ((long) ((b[h + 9] >> 1) & 7) << 30) | ((long) (b[h + 10] & 0xFF) << 22) | ((long) ((b[h + 11] & 0xFF) >> 1) << 15)
                        | ((long) (b[h + 12] & 0xFF) << 7) | ((b[h + 13] & 0xFF) >> 1);
        }
        int pid = ((b[at + 1] & 0x1F) << 8) | (b[at + 2] & 0xFF);
        boolean lost = false;
        if ((b[at + 1] & 0x80) != 0)
            lost = true;                            // marked as damaged by the tuner
        else if (pid != 0x1FFF && (b[at + 3] & 0x10) != 0) {
            int cc = b[at + 3] & 15, was = last[pid] - 1;
            boolean announced = (b[at + 3] & 0x20) != 0 && (b[at + 4] & 0xFF) > 0 && (b[at + 5] & 0x80) != 0;
            if (was >= 0 && cc != ((was + 1) & 15) && cc != was && !announced)
                lost = true;
            last[pid] = (byte) (cc + 1);
        }
        if (lost) {
            total++;
            perSecond[(int) (second % 60)]++;
        }
    }

    synchronized void feed(byte[] b, int off, int len) {
        moveTo(System.currentTimeMillis() / 1000);
        int at = off, end = off + len;
        if (carried > 0) {
            int need = Math.min(188 - carried, len);
            System.arraycopy(b, at, carry, carried, need);
            carried += need;
            at += need;
            if (carried < 188)
                return;
            packet(carry, 0);
            carried = 0;
        }
        for (; at + 188 <= end; at += 188)
            packet(b, at);
        if (at < end) {
            carried = end - at;
            System.arraycopy(b, at, carry, 0, carried);
        }
    }

    /** a data source that passes everything through and lets Reception look at it on the way */
    DataSource.Factory watching(final DataSource.Factory inner) {
        return () -> {
            final DataSource source = inner.createDataSource();
            return new DataSource() {
                @Override
                public void addTransferListener(TransferListener l) {
                    source.addTransferListener(l);
                }

                @Override
                public long open(DataSpec spec) throws IOException {
                    reset();
                    return source.open(spec);
                }

                @Override
                public int read(byte[] buffer, int offset, int length) throws IOException {
                    int n = source.read(buffer, offset, length);
                    if (n > 0)
                        feed(buffer, offset, n);
                    return n;
                }

                @Override
                public Uri getUri() {
                    return source.getUri();
                }

                @Override
                public Map<String, List<String>> getResponseHeaders() {
                    return source.getResponseHeaders();
                }

                @Override
                public void close() throws IOException {
                    source.close();
                }
            };
        };
    }
}
