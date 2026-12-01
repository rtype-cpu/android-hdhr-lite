package au.home.hdhr;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The broadcast's own programme guide (DVB event information), read out of a frequency's whole stream.
 *
 * Every DVB frequency carries, for each of its services, what is on now and what follows (repeated every
 * couple of seconds) and a schedule for the hours ahead (which comes round more slowly: about a quarter
 * of a minute for the next half day). Feed it the stream's 188-byte packets; ask afterwards for a
 * service's programmes by its programme number.
 *
 * Standards followed: ISO/IEC 13818-1 (sections and their checksum) and EN 300 468 (the event tables,
 * dates, and how text is encoded).
 */
class Eit {
    private final byte[] buf = new byte[4300];
    private int len, need, cc = -1;
    private boolean on;
    /** service number -> event number -> programme */
    private final Map<Integer, Map<Integer, Data.Prog>> services = new HashMap<>();
    int sections;

    // ---- the checksum every section ends with ----
    private static final int[] CRC = new int[256];
    static {
        for (int i = 0; i < 256; i++) {
            int v = i << 24;
            for (int k = 0; k < 8; k++)
                v = (v & 0x80000000) != 0 ? (v << 1) ^ 0x04C11DB7 : v << 1;
            CRC[i] = v;
        }
    }

    private static boolean sound(byte[] p, int n) {
        int c = 0xFFFFFFFF;
        for (int i = 0; i < n; i++)
            c = (c << 8) ^ CRC[((c >>> 24) ^ (p[i] & 0xFF)) & 255];
        return c == 0;
    }

    // ---- text ----

    /** ISO 6937 as DVB uses it, 0xA0 to 0xFF. 0 = nothing there. 0xC1 to 0xCF are accents that come before
     *  their letter; they are given here as Unicode's combining marks and put after it. */
    private static final int[] ISO6937 = {
            0x00A0, 0x00A1, 0x00A2, 0x00A3, 0x20AC, 0x00A5, 0, 0x00A7, 0x00A4, 0x2018, 0x201C, 0x00AB, 0x2190, 0x2191, 0x2192, 0x2193,
            0x00B0, 0x00B1, 0x00B2, 0x00B3, 0x00D7, 0x00B5, 0x00B6, 0x00B7, 0x00F7, 0x2019, 0x201D, 0x00BB, 0x00BC, 0x00BD, 0x00BE, 0x00BF,
            0, 0x0300, 0x0301, 0x0302, 0x0303, 0x0304, 0x0306, 0x0307, 0x0308, 0, 0x030A, 0x0327, 0, 0x030B, 0x0328, 0x030C,
            0x2015, 0x00B9, 0x00AE, 0x00A9, 0x2122, 0x266A, 0x00AC, 0x00A6, 0, 0, 0, 0, 0x215B, 0x215C, 0x215D, 0x215E,
            0x2126, 0x00C6, 0x0110, 0x00AA, 0x0126, 0, 0x0132, 0x013F, 0x0141, 0x00D8, 0x0152, 0x00BA, 0x00DE, 0x0166, 0x014A, 0x0149,
            0x0138, 0x00E6, 0x0111, 0x00F0, 0x0127, 0x0131, 0x0133, 0x0140, 0x0142, 0x00F8, 0x0153, 0x00DF, 0x00FE, 0x0167, 0x014B, 0x00AD };

    /** DVB text: the first byte may say which character table follows; without it, ISO 6937. */
    static String text(byte[] in, int from, int n) {
        // kind: 0 = ISO 6937, 1 = one byte is one Unicode point (ISO 8859-1, and near enough -9 and -15),
        // 2 = some other 8859 table (letters above 0x9F are not known: '?'), 3 = two-byte Unicode, 4 = UTF-8
        int kind = 0, i = from, end = from + n;
        StringBuilder out = new StringBuilder();
        int accent = 0;
        if (n > 0 && (in[from] & 0xFF) < 0x20) {
            int sel = in[from] & 0xFF;
            i = from + 1;
            if (sel == 0x10 && n >= 3) {
                int t = in[from + 2] & 0xFF;
                kind = (t == 1 || t == 9 || t == 15) ? 1 : 2;
                i = from + 3;
            } else if (sel == 0x11)
                kind = 3;
            else if (sel == 0x15)
                kind = 4;
            else if (sel == 0x05 || sel == 0x0B)
                kind = 1;
            else if (sel >= 0x01 && sel <= 0x0B)
                kind = 2;
            else if (sel == 0x1F)
                return "";                          // a private compression: not readable here
        }
        if (kind == 4) {
            String s = new String(in, i, Math.max(0, end - i), java.nio.charset.StandardCharsets.UTF_8);
            for (int k = 0; k < s.length(); k++) {
                char c = s.charAt(k);
                if (c == 0x8A || c < 0x20)
                    out.append(' ');
                else if (c < 0x80 || c > 0x9F)
                    out.append(c);
            }
            return out.toString().trim();
        }
        for (; i < end; i++) {
            int c = in[i] & 0xFF;
            if (kind == 3) {
                if (i + 1 >= end)
                    break;
                c = (c << 8) | (in[++i] & 0xFF);
                if (c == 0xE08A)
                    c = ' ';
                else if (c >= 0xE080 && c <= 0xE09F)
                    continue;
                out.append((char) c);
                continue;
            }
            if (c < 0x20)
                c = ' ';
            else if (c >= 0x80 && c <= 0x9F) {      // control codes: 0x8A is a line break, the rest are emphasis marks
                if (c != 0x8A)
                    continue;
                c = ' ';
            } else if (c >= 0xA0) {
                if (kind == 2)
                    c = '?';
                else if (kind == 0) {
                    int u = ISO6937[c - 0xA0];
                    if (c >= 0xC1 && c <= 0xCF) {
                        accent = u;
                        continue;
                    }
                    if (u == 0)
                        continue;
                    c = u;
                }
            }
            out.append((char) c);
            if (accent != 0) {
                out.append((char) accent);
                accent = 0;
            }
        }
        return out.toString().trim();
    }

    // ---- dates ----

    private static int bcd(int v) {
        return (v >> 4) * 10 + (v & 15);
    }

    /** five bytes: a day number (Modified Julian Date) and the time of day as six decimal digits, UTC */
    private static long time(byte[] p, int at) {
        int mjd = ((p[at] & 0xFF) << 8) | (p[at + 1] & 0xFF);
        if (mjd == 0xFFFF && (p[at + 2] & 0xFF) == 0xFF)
            return 0;                               // "not given"
        return ((long) mjd - 40587) * 86400 + bcd(p[at + 2] & 0xFF) * 3600 + bcd(p[at + 3] & 0xFF) * 60 + bcd(p[at + 4] & 0xFF);
    }

    // ---- the tables ----

    /** one section of event information: programmes of one service (now and next, or part of the schedule) */
    private void section(byte[] s, int n) {
        int table = s[0] & 0xFF;
        // present/following for this frequency (0x4E) or its schedule (0x50 to 0x5F), and in force now
        if (!(table == 0x4E || (table >= 0x50 && table <= 0x5F)) || n < 18 || (s[5] & 1) == 0 || !sound(s, n))
            return;
        sections++;
        int service = ((s[3] & 0xFF) << 8) | (s[4] & 0xFF), p = 14, end = n - 4;
        Map<Integer, Data.Prog> events = services.get(service);
        if (events == null) {
            events = new HashMap<>();
            services.put(service, events);
        }
        while (p + 12 <= end) {
            int dlen = ((s[p + 10] & 15) << 8) | (s[p + 11] & 0xFF);
            if (p + 12 + dlen > end)
                break;
            int id = ((s[p] & 0xFF) << 8) | (s[p + 1] & 0xFF);
            Data.Prog ev = new Data.Prog();
            ev.start = time(s, p + 2);
            ev.end = ev.start + bcd(s[p + 7] & 0xFF) * 3600 + bcd(s[p + 8] & 0xFF) * 60 + bcd(s[p + 9] & 0xFF);
            int d = p + 12, dend = d + dlen;
            while (d + 2 <= dend && d + 2 + (s[d + 1] & 0xFF) <= dend) {
                int tag = s[d] & 0xFF, l = s[d + 1] & 0xFF, b = d + 2;
                if (tag == 0x4D && l >= 5) {        // short event: language, name, text
                    int name = s[b + 3] & 0xFF;
                    if (4 + name < l && ev.title.isEmpty()) {
                        int tl = s[b + 4 + name] & 0xFF;
                        ev.title = text(s, b + 4, name);
                        if (5 + name + tl <= l)
                            ev.text = text(s, b + 5 + name, tl);
                    }
                } else if (tag == 0x4E && l >= 6) { // extended event: items (passed over), then more text
                    int items = s[b + 4] & 0xFF;
                    if (5 + items < l) {
                        int tl = s[b + 5 + items] & 0xFF;
                        if (6 + items + tl <= l && tl > 0)
                            ev.text = (ev.text.isEmpty() ? "" : ev.text + " ") + text(s, b + 6 + items, tl);
                    }
                }
                d += 2 + l;
            }
            p += 12 + dlen;
            if (ev.start != 0 && !ev.title.isEmpty())
                events.put(id, ev);
        }
    }

    private void bytes(byte[] d, int at, int n) {
        while (n > 0) {
            int take = n;
            if (!on) {
                if ((d[at] & 0xFF) == 0xFF)
                    return;                         // filler: no more sections in this packet
                on = true;
                len = 0;
                need = 0;
            }
            if (need != 0)
                take = Math.min(take, need - len);
            else
                take = Math.min(take, 3 - len);
            System.arraycopy(d, at, buf, len, take);
            len += take;
            at += take;
            n -= take;
            if (need == 0 && len >= 3) {
                need = 3 + (((buf[1] & 15) << 8) | (buf[2] & 0xFF));
                if (need > 4096 + 3) {
                    on = false;
                    return;
                }
            }
            if (need != 0 && len >= need) {
                section(buf, need);
                on = false;
            }
        }
    }

    /** one 188-byte packet of the stream, starting at b[at]; only the event-information track (0x12) is read */
    void feed(byte[] b, int at) {
        if (b[at] != 0x47 || (b[at + 1] & 0x80) != 0 || (b[at + 3] & 0x10) == 0)
            return;
        if ((((b[at + 1] & 0x1F) << 8) | (b[at + 2] & 0xFF)) != 0x12)
            return;
        int off = 4;
        if ((b[at + 3] & 0x20) != 0)
            off += 1 + (b[at + 4] & 0xFF);
        if (off >= 188)
            return;
        int c = b[at + 3] & 15;
        if (cc >= 0 && c != ((cc + 1) & 15)) {
            if (c == cc)
                return;
            on = false;                             // packets were lost: the half-read section is dropped
        }
        cc = c;
        if ((b[at + 1] & 0x40) != 0) {
            int ptr = b[at + off] & 0xFF;
            if (off + 1 + ptr > 188) {
                on = false;
                return;
            }
            if (on)
                bytes(b, at + off + 1, ptr);        // the end of the section already being read
            on = false;
            bytes(b, at + off + 1 + ptr, 188 - off - 1 - ptr);
        } else if (on)
            bytes(b, at + off, 188 - off);
    }

    /** the programmes read for a service that are not over yet, in order of time */
    List<Data.Prog> programmes(int service) {
        List<Data.Prog> out = new ArrayList<>();
        Map<Integer, Data.Prog> events = services.get(service);
        long now = System.currentTimeMillis() / 1000;
        if (events != null)
            for (Data.Prog p : events.values())
                if (p.end > now)
                    out.add(p);
        Collections.sort(out, (a, b) -> Long.compare(a.start, b.start));
        // the same programme can arrive both as "now" and in the schedule under another number: one is kept
        for (int i = out.size() - 1; i > 0; i--)
            if (out.get(i).start == out.get(i - 1).start)
                out.remove(i);
        return out;
    }
}
