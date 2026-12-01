package au.home.hdhr;

import android.util.Log;

import org.json.JSONArray;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.zip.CRC32;

/**
 * Finds the HDHomeRun tuners on the home network.
 *
 * First the HDHomeRun's own way: a small question sent to everyone on the network (UDP port 65001), which
 * every HDHomeRun answers. It is asked three times a third of a second apart: a single one can go
 * unanswered while the HDHomeRun looks up who is asking. If nobody answers, Silicondust's discovery
 * service is asked which HDHomeRuns it has seen from this home's internet address.
 */
class Find {
    /** the question: "any tuner, any identity", in the HDHomeRun's packet form (type, length, fields, checksum) */
    private static byte[] question() {
        byte[] p = { 0, 2, 0, 12, 1, 4, 0, 0, 0, 1, 2, 4, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0, 0, 0, 0 };
        CRC32 crc = new CRC32();
        crc.update(p, 0, 16);
        long c = crc.getValue();
        p[16] = (byte) c;
        p[17] = (byte) (c >> 8);
        p[18] = (byte) (c >> 16);
        p[19] = (byte) (c >> 24);
        return p;
    }

    /** the addresses of the tuners that answered, in the order they answered; empty if none. Not for the main thread. */
    static List<String> tuners() {
        List<String> found = new ArrayList<>();
        try (DatagramSocket s = new DatagramSocket()) {
            s.setBroadcast(true);
            s.setSoTimeout(300);
            byte[] q = question();
            List<InetAddress> to = new ArrayList<>();
            to.add(InetAddress.getByName("255.255.255.255"));
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces()))
                if (ni.isUp() && !ni.isLoopback())
                    for (InterfaceAddress ia : ni.getInterfaceAddresses())
                        if (ia.getBroadcast() != null)
                            to.add(ia.getBroadcast());
            byte[] in = new byte[1500];
            for (int round = 0; round < 3 && found.isEmpty(); round++) {
                for (InetAddress a : to)
                    try {
                        s.send(new DatagramPacket(q, q.length, a, 65001));
                    } catch (Exception ignored) {
                        // one way of reaching the network refused: the others are still tried
                    }
                long until = System.currentTimeMillis() + 350;
                while (System.currentTimeMillis() < until) {
                    DatagramPacket r = new DatagramPacket(in, in.length);
                    try {
                        s.receive(r);
                    } catch (SocketTimeoutException e) {
                        continue;
                    }
                    // an answer is type 3; only tuners were asked, so whoever answers is one
                    if (r.getLength() >= 4 && in[0] == 0 && in[1] == 3) {
                        String ip = r.getAddress().getHostAddress();
                        if (!found.contains(ip))
                            found.add(ip);
                    }
                }
            }
        } catch (Exception e) {
            Log.i(PlayerActivity.TAG, "find: asking the network failed: " + e);
        }
        if (found.isEmpty())
            try {
                JSONArray a = new JSONArray(new String(Data.fetch("https://ipv4-api.hdhomerun.com/discover", 5000), "UTF-8"));
                for (int i = 0; i < a.length(); i++) {
                    String ip = a.getJSONObject(i).optString("LocalIP");
                    // a recorder (DVR) answers here too: only tuners have a channel list
                    if (!ip.isEmpty() && a.getJSONObject(i).has("LineupURL") && !found.contains(ip))
                        found.add(ip);
                }
            } catch (Exception e) {
                Log.i(PlayerActivity.TAG, "find: the discovery service gave nothing: " + e);
            }
        Log.i(PlayerActivity.TAG, "find: " + (found.isEmpty() ? "no HDHomeRun found" : "HDHomeRun at " + found));
        return found;
    }
}
