package au.home.hdhr;

import java.util.ArrayList;
import java.util.List;

/**
 * Teletext subtitles read out of the broadcast's stream.
 *
 * The channels this was written for (Australian DVB-T) carry their subtitles as teletext, not as DVB
 * picture subtitles, and Android's player does not read teletext. Feed it the stream's 188-byte packets;
 * it finds the teletext track by what the track's parcels contain, follows the page that is marked as a
 * subtitle page, and hands over each new subtitle as runs of text with their row, column and colour. A
 * subtitle with no runs means "clear the screen".
 *
 * Standards followed: ISO/IEC 13818-1 (PES packets), EN 300 472 (teletext carried in DVB) and ETS 300 706
 * (teletext itself: page headers, the 8/4 error-correcting code, spacing attributes, the Latin character
 * set and its national variants). Not handled: the enhancement packets that add accented letters and
 * other character sets; English subtitles do not need them.
 */
class Teletext {
    static class Run {
        int row, col, colour;                       // row 1 to 23, column 0 to 39, colour 0 black .. 7 white
        String text;
    }

    interface Listener {
        void subtitle(long pts, List<Run> runs);    // pts in 90000ths of a second, -1 if there was none
    }

    private final Listener listener;
    private int textPid = -1, magazine, page = -1;  // the track and the subtitle page, once found
    private final byte[] pes = new byte[8192];
    private int pesLen, pesNeed, pesCc = -1;
    private boolean pesOn;
    private long pesPts = -1, pagePts = -1;
    private final int[][] cell = new int[25][40];
    private boolean receiving;
    private int option;
    private String lastSent = null;

    Teletext(Listener listener) {
        this.listener = listener;
        clearCells();
    }

    private void clearCells() {
        for (int[] row : cell)
            java.util.Arrays.fill(row, ' ');
    }

    // ---- teletext's own codes ----

    /** Teletext sends each byte lowest bit first; DVB stores them the other way round. */
    private static int reverse(int v) {
        v = ((v & 0xF0) >> 4) | ((v & 0x0F) << 4);
        v = ((v & 0xCC) >> 2) | ((v & 0x33) << 2);
        v = ((v & 0xAA) >> 1) | ((v & 0x55) << 1);
        return v;
    }

    private static int bit(int v, int n) {
        return (v >> n) & 1;
    }

    /** The 8/4 code: four data bits protected by four check bits. One wrong bit is put right; two are refused (-1). */
    private static int unham(int v) {
        int a = bit(v, 0) ^ bit(v, 1) ^ bit(v, 5) ^ bit(v, 7);
        int b = bit(v, 1) ^ bit(v, 2) ^ bit(v, 3) ^ bit(v, 7);
        int c = bit(v, 1) ^ bit(v, 3) ^ bit(v, 4) ^ bit(v, 5);
        int d = bit(v, 0) ^ bit(v, 1) ^ bit(v, 2) ^ bit(v, 3) ^ bit(v, 4) ^ bit(v, 5) ^ bit(v, 6) ^ bit(v, 7);
        if (!(a == 1 && b == 1 && c == 1)) {
            if (d == 1)
                return -1;                          // two bits wrong
            if (a == 0 && b == 0 && c == 0)
                v ^= 1 << 1;
            else if (a == 1 && b == 0 && c == 0)
                v ^= 1 << 3;
            else if (a == 0 && b == 1 && c == 0)
                v ^= 1 << 5;
            else if (a == 0 && b == 0 && c == 1)
                v ^= 1 << 7;
            // otherwise one of the check bits was wrong: the data is good
        }
        return bit(v, 1) | (bit(v, 3) << 1) | (bit(v, 5) << 2) | (bit(v, 7) << 3);
    }

    private static boolean oddParity(int v) {
        v ^= v >> 4;
        v ^= v >> 2;
        v ^= v >> 1;
        return (v & 1) == 1;
    }

    /** The Latin set is ASCII except at thirteen places, which depend on the language the page declares. */
    private static final int[] OPTION_PLACE = { 0x23, 0x24, 0x40, 0x5B, 0x5C, 0x5D, 0x5E, 0x5F, 0x60, 0x7B, 0x7C, 0x7D, 0x7E };
    private static final int[][] OPTION_CHAR = {
            /* English    */ { 0x00A3, 0x0024, 0x0040, 0x2190, 0x00BD, 0x2192, 0x2191, 0x0023, 0x2015, 0x00BC, 0x2016, 0x00BE, 0x00F7 },
            /* German     */ { 0x0023, 0x0024, 0x00A7, 0x00C4, 0x00D6, 0x00DC, 0x005E, 0x005F, 0x00B0, 0x00E4, 0x00F6, 0x00FC, 0x00DF },
            /* Swedish    */ { 0x0023, 0x00A4, 0x00C9, 0x00C4, 0x00D6, 0x00C5, 0x00DC, 0x005F, 0x00E9, 0x00E4, 0x00F6, 0x00E5, 0x00FC },
            /* Italian    */ { 0x00A3, 0x0024, 0x00E9, 0x00B0, 0x00E7, 0x2192, 0x2191, 0x0023, 0x00F9, 0x00E0, 0x00F2, 0x00E8, 0x00EC },
            /* French     */ { 0x00E9, 0x00EF, 0x00E0, 0x00EB, 0x00EA, 0x00F9, 0x00EE, 0x0023, 0x00E8, 0x00E2, 0x00F4, 0x00FB, 0x00E7 },
            /* Portuguese, Spanish */ { 0x00E7, 0x0024, 0x00A1, 0x00E1, 0x00E9, 0x00ED, 0x00F3, 0x00FA, 0x00BF, 0x00FC, 0x00F1, 0x00E8, 0x00E0 },
            /* Czech, Slovak */ { 0x0023, 0x016F, 0x010D, 0x0165, 0x017E, 0x00FD, 0x00ED, 0x0159, 0x00E9, 0x00E1, 0x011B, 0x00FA, 0x0161 } };

    private char toChar(int c) {
        if (c == 0x7F)
            return 0x25A0;
        for (int i = 0; i < 13; i++)
            if (OPTION_PLACE[i] == c)
                return (char) OPTION_CHAR[option < 7 ? option : 0][i];
        return (char) c;
    }

    // ---- a finished page: what is inside its boxes becomes runs of text ----

    private void closeRun(List<Run> runs, Run run, StringBuilder text) {
        int n = text.length();
        while (n > 0 && text.charAt(n - 1) == ' ')
            n--;
        if (n > 0) {
            Run r = new Run();
            r.row = run.row;
            r.col = run.col;
            r.colour = run.colour;
            r.text = text.substring(0, n);
            runs.add(r);
        }
        text.setLength(0);
    }

    private void finishPage() {
        List<Run> runs = new ArrayList<>();
        StringBuilder sig = new StringBuilder();
        for (int row = 1; row <= 23; row++) {
            Run run = new Run();
            StringBuilder text = new StringBuilder();
            boolean boxed = false, mosaic = false;
            int colour = 7;
            for (int col = 0; col < 40; col++) {
                int c = cell[row][col];
                if (c < 0x20) {                     // a spacing attribute: shows as a space, changes what follows
                    if (boxed && text.length() > 0)
                        text.append(' ');
                    if (c <= 0x07) {
                        if (c != colour)
                            closeRun(runs, run, text);
                        colour = c;
                        mosaic = false;
                    } else if (c >= 0x10 && c <= 0x17) {
                        closeRun(runs, run, text);
                        colour = c - 0x10;
                        mosaic = true;
                    } else if (c == 0x0B)
                        boxed = true;
                    else if (c == 0x0A) {
                        closeRun(runs, run, text);
                        boxed = false;
                    }
                    continue;
                }
                if (!boxed)
                    continue;
                if (mosaic && (c & 0x20) != 0)      // block graphics, not letters
                    c = ' ';
                if (text.length() == 0) {
                    if (c == ' ')
                        continue;
                    run.row = row;
                    run.col = col;
                    run.colour = colour;
                }
                text.append(toChar(c));
            }
            closeRun(runs, run, text);
        }
        for (Run r : runs)
            sig.append(r.row).append(',').append(r.col).append(',').append(r.colour).append(':').append(r.text).append('\n');
        String s = sig.toString();
        if (s.equals(lastSent) || (lastSent == null && runs.isEmpty()))
            return;                                 // the same subtitle sent again, or nothing to clear
        lastSent = s;
        listener.subtitle(pagePts, runs);
    }

    // ---- one teletext line: 2 address bytes and 40 bytes of data, as stored in the stream ----

    private void line(byte[] d, int at) {
        int a0 = unham(reverse(d[at] & 0xFF)), a1 = unham(reverse(d[at + 1] & 0xFF));
        if (a0 < 0 || a1 < 0)
            return;
        int address = (a1 << 4) | a0, mag = address & 7, y = address >> 3;
        if (mag == 0)
            mag = 8;
        int[] b = new int[40];
        for (int i = 0; i < 40; i++)
            b[i] = reverse(d[at + 2 + i] & 0xFF);
        if (y == 0) {                               // a page header
            int units = unham(b[0]), tens = unham(b[1]), c4 = unham(b[3]), c6 = unham(b[5]), c11 = unham(b[7]);
            int serial = c11 < 0 ? 1 : (c11 & 1);
            if (receiving && (serial == 1 || mag == magazine)) {
                receiving = false;
                finishPage();
            }
            if (units < 0 || tens < 0)
                return;
            int pg = (tens << 4) | units;
            // the subtitle page is the one whose headers are marked "subtitle": followed from the first seen
            if (page < 0 && c6 >= 0 && (c6 & 8) != 0 && pg != 0xFF) {
                magazine = mag;
                page = pg;
            }
            if (mag != magazine || pg != page)
                return;
            receiving = true;
            pagePts = pesPts;
            if (c4 < 0 || (c4 & 8) != 0)            // "erase page": always set on a new subtitle
                clearCells();
            if (c11 >= 0)                           // the language bits are sent most significant first
                option = (bit(c11, 1) << 2) | (bit(c11, 2) << 1) | bit(c11, 3);
            return;
        }
        if (!receiving || mag != magazine || y > 23)
            return;
        for (int i = 0; i < 40; i++)
            if (oddParity(b[i]))                    // a damaged character keeps what was there
                cell[y][i] = b[i] & 0x7F;
    }

    /** one PES parcel of the teletext track; returns false if it is not teletext at all */
    private boolean parcel(byte[] p, int n) {
        if (n < 10 || p[0] != 0 || p[1] != 0 || p[2] != 1 || (p[3] & 0xFF) != 0xBD)
            return false;
        int at = 9 + (p[8] & 0xFF);
        if ((p[7] & 0x80) != 0 && (p[8] & 0xFF) >= 5 && n >= 14)
            pesPts = ((long) ((p[9] >> 1) & 7) << 30) | ((long) (p[10] & 0xFF) << 22) | ((long) ((p[11] & 0xFF) >> 1) << 15) | ((long) (p[12] & 0xFF) << 7) | ((p[13] & 0xFF) >> 1);
        else
            pesPts = -1;
        if (at >= n || (p[at] & 0xFF) < 0x10 || (p[at] & 0xFF) > 0x1F)   // data identifier: EBU teletext
            return false;
        at++;
        while (at + 2 <= n) {
            int id = p[at] & 0xFF, len = p[at + 1] & 0xFF;
            if (at + 2 + len > n)
                break;
            if ((id == 0x02 || id == 0x03) && len == 0x2C && (p[at + 3] & 0xFF) == 0xE4)
                line(p, at + 4);                    // past the line number and the framing code
            at += 2 + len;
        }
        return true;
    }

    /** One 188-byte packet of the stream, starting at b[at]. Until the teletext track is known, the start
     *  of every parcel of private data is looked at: teletext is the one whose contents begin with a
     *  teletext data identifier (0x10 to 0x1F). From then on only that track is read. */
    void feed(byte[] b, int at) {
        if (b[at] != 0x47 || (b[at + 1] & 0x80) != 0 || (b[at + 3] & 0x10) == 0)
            return;
        int pid = ((b[at + 1] & 0x1F) << 8) | (b[at + 2] & 0xFF);
        boolean start = (b[at + 1] & 0x40) != 0;
        if (textPid >= 0 ? pid != textPid : !start)
            return;
        int off = 4;
        if ((b[at + 3] & 0x20) != 0)
            off += 1 + (b[at + 4] & 0xFF);
        if (off >= 188)
            return;
        if (textPid < 0) {
            int h = at + off;
            if (off + 9 >= 188 || b[h] != 0 || b[h + 1] != 0 || b[h + 2] != 1 || (b[h + 3] & 0xFF) != 0xBD)
                return;
            int first = off + 9 + (b[h + 8] & 0xFF);
            if (first >= 188 || (b[at + first] & 0xFF) < 0x10 || (b[at + first] & 0xFF) > 0x1F)
                return;
            textPid = pid;
            pesCc = -1;
            pesOn = false;
        }
        int cc = b[at + 3] & 15;
        if (pesCc >= 0 && cc != ((pesCc + 1) & 15)) {
            if (cc == pesCc)
                return;
            pesOn = false;                          // packets were lost: drop the half-built parcel
        }
        pesCc = cc;
        if (start) {
            if (pesOn && pesLen > 0 && pesNeed == 0)
                parcel(pes, pesLen);                // one whose length was not given ends when the next begins
            pesOn = true;
            pesLen = 0;
            pesNeed = 0;
        }
        if (!pesOn)
            return;
        int n = 188 - off;
        if (pesLen + n > pes.length) {
            pesOn = false;
            return;
        }
        System.arraycopy(b, at + off, pes, pesLen, n);
        pesLen += n;
        if (pesNeed == 0 && pesLen >= 6) {
            int len = ((pes[4] & 0xFF) << 8) | (pes[5] & 0xFF);
            if (len != 0)
                pesNeed = 6 + len;
        }
        if (pesNeed != 0 && pesLen >= pesNeed) {
            parcel(pes, pesNeed);
            pesOn = false;
        }
    }
}
