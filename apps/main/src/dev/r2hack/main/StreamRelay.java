package dev.r2hack.main;

import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.Charset;
import java.util.Locale;

/**
 * Hands a network stream to the board's media player as a plain HTTP/1.0 stream on 127.0.0.1.
 * The player can't read chunked streams with no length (how Music Assistant sends audio), so this
 * fetches the stream itself (HttpURLConnection undoes the chunking) and passes the bytes on unchanged.
 * Only the one stream currently set is served, and only to this device.
 */
final class StreamRelay {
    static final int PORT = 7712;
    private static final String TAG = "R2Relay";
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int HEAD = 256 << 10; // the stream's start, kept for the player's re-probes
    private static final int RING = 4 << 20;   // the newest 4 MB (about 100 s of MP3), for readers a little behind
    private static final long LIVE_LENGTH = 2_000_000_000L; // stand-in length for a live stream (about 14 h of MP3)

    private String upstream;   // guarded by this
    private int generation;    // guarded by this
    private Upstream current;  // guarded by this; connects on the player's first request

    /**
     * Serves this stream from now on (replacing any earlier one); returns the address for the player.
     * The same stream set again (Play after Stop) is served from what was kept, if its start is still
     * there: a Music Assistant stream address only works once.
     */
    synchronized String relay(String url) {
        if (url.equals(upstream) && current != null && current.replayable()) return address();
        upstream = url;
        if (current != null) current.close();
        current = null;
        generation++;
        return address();
    }

    /** Playback stopped: lets go of the source, unless it can still be played again from its start. */
    synchronized void stop() {
        if (current != null && !current.replayable()) {
            current.close();
            current = null;
        }
    }

    private String address() {
        return "http://127.0.0.1:" + PORT + "/stream/" + generation;
    }

    /**
     * One connection to the stream's source, shared by the player's requests. The player probes the stream
     * and then opens it again, but a Music Assistant stream address only works once, so the start of the
     * stream is kept and a new request is served from it before reading on. One reader at a time reads
     * from the network (the fill lock); the others are served from what is kept meanwhile.
     */
    private static final class Upstream {
        final String url;
        private final Object fill = new Object(); // held while connecting or reading from the source
        private volatile HttpURLConnection conn;
        private InputStream in;                    // guarded by fill
        private final byte[] chunk = new byte[16384]; // guarded by fill
        volatile String type = "audio/mpeg";
        volatile long length = -1;
        // guarded by this:
        private final byte[] kept = new byte[HEAD]; // the stream's first bytes, for the player's probes
        private int keptLen;
        private final byte[] ring = new byte[RING]; // the most recent bytes, so two readers a little apart both work
        private long readTotal;                     // bytes read from the source so far
        private boolean opened, closed, failed, ended;
        private String openError;

        Upstream(String url) {
            this.url = url;
        }

        /** Connects, once (the first request does it); throws if the source can't be reached. */
        void open() throws Exception {
            if (isOpen()) return; // checked first: another reader may be waiting on the source with the fill lock
            synchronized (fill) {
                if (isOpen()) return;
                String err = null;
                try {
                    HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                    conn = c;
                    c.setConnectTimeout(10_000);
                    c.setReadTimeout(30_000);
                    int code = c.getResponseCode();
                    if (code != 200) {
                        err = "stream answered " + code;
                    } else {
                        in = c.getInputStream();
                        if (c.getContentType() != null) type = c.getContentType();
                        length = c.getContentLength();
                    }
                } catch (Exception e) {
                    err = "stream unreachable: " + e.getMessage();
                }
                boolean wasClosed;
                synchronized (this) {
                    opened = true;
                    openError = err;
                    if (err != null) failed = ended = true;
                    wasClosed = closed;
                }
                if (err != null || wasClosed) {
                    close();
                    throw new Exception(err != null ? err : "stream replaced");
                }
            }
        }

        /** Whether the source is connected; throws if connecting failed or the stream was replaced. */
        private synchronized boolean isOpen() throws Exception {
            if (closed) throw new Exception("stream replaced");
            if (openError != null) throw new Exception(openError);
            return opened;
        }

        /** Whether a new reader can still be served from byte 0 (nothing between the kept start and the ring is lost). */
        synchronized boolean replayable() {
            return !failed && !closed && readTotal - keptLen <= RING;
        }

        /**
         * Waits until the byte at pos can be served, reading on from the source if pos is the next byte or a
         * little ahead (a short seek). False if it never can be: the stream is over, pos is too far ahead, or
         * it is no longer kept.
         */
        boolean ready(long pos) {
            while (true) {
                long seen;
                synchronized (this) {
                    if (pos < keptLen) return true;
                    if (pos < readTotal) return readTotal - pos <= RING;
                    if (ended || pos - readTotal > RING) return false;
                    seen = readTotal;
                }
                fillOnce(seen);
            }
        }

        /** Copies bytes from position pos into buf; returns how many, or -1 at the end (or if pos was dropped). */
        int read(long pos, byte[] buf) {
            if (!ready(pos)) return -1;
            synchronized (this) {
                if (pos < keptLen) {
                    int n = (int) Math.min(buf.length, keptLen - pos);
                    System.arraycopy(kept, (int) pos, buf, 0, n);
                    return n;
                }
                if (pos >= readTotal || readTotal - pos > RING) return -1; // overtaken by another reader meanwhile
                int n = (int) Math.min(buf.length, readTotal - pos);
                int at = (int) (pos % RING), first = Math.min(n, RING - at);
                System.arraycopy(ring, at, buf, 0, first);
                if (n > first) System.arraycopy(ring, 0, buf, first, n - first);
                return n;
            }
        }

        /** Reads the next piece from the source, unless another reader already did since readTotal was seen. */
        private void fillOnce(long seen) {
            synchronized (fill) {
                synchronized (this) {
                    if (ended || readTotal != seen) return;
                }
                int n;
                try {
                    n = in.read(chunk); // the slow part: no lock on the kept data, so other readers carry on
                } catch (Exception e) {
                    synchronized (this) {
                        if (!closed) Log.w(TAG, "source failed after " + readTotal + " bytes: " + e);
                        failed = ended = true;
                    }
                    return;
                }
                synchronized (this) {
                    if (n <= 0) {
                        ended = true;
                        Log.i(TAG, "source ended after " + readTotal + " bytes");
                        return;
                    }
                    if (keptLen < HEAD) {
                        int k = Math.min(n, HEAD - keptLen);
                        System.arraycopy(chunk, 0, kept, keptLen, k);
                        keptLen += k;
                    }
                    int at = (int) (readTotal % RING), first = Math.min(n, RING - at);
                    System.arraycopy(chunk, 0, ring, at, first);
                    if (n > first) System.arraycopy(chunk, first, ring, 0, n - first);
                    readTotal += n;
                }
            }
        }

        void close() {
            synchronized (this) {
                closed = ended = true;
            }
            HttpURLConnection c = conn;
            if (c != null) c.disconnect(); // also ends a read in progress
        }
    }

    void start() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "stream-relay");
        t.setDaemon(true);
        t.start();
    }

    private void acceptLoop() {
        while (true) {
            try {
                ServerSocket server = new ServerSocket(PORT, 4, InetAddress.getByName("127.0.0.1"));
                server.setReuseAddress(true);
                while (true) {
                    final Socket s = server.accept();
                    Thread c = new Thread(new Runnable() {
                        @Override
                        public void run() {
                            serve(s);
                        }
                    }, "stream-relay-conn");
                    c.setDaemon(true);
                    c.start();
                }
            } catch (Exception e) {
                Log.w(TAG, "relay server failed, retrying", e);
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException ignored) {
                }
            }
        }
    }

    private void serve(Socket s) {
        try {
            s.setSoTimeout(15_000);
            long[] range = {-1};
            String path = requestPath(s.getInputStream(), range);
            OutputStream out = s.getOutputStream();
            Upstream src = null;
            synchronized (this) {
                // Checked and picked together, so a request for an old stream never sets up the new one.
                if (upstream != null && path.equals("/stream/" + generation)) {
                    if (current == null) current = new Upstream(upstream);
                    src = current;
                }
            }
            if (src == null) {
                out.write("HTTP/1.0 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(UTF8));
                return;
            }
            try {
                src.open(); // the network part, outside the relay's lock
            } catch (Exception e) {
                Log.w(TAG, String.valueOf(e.getMessage()));
                out.write("HTTP/1.0 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n".getBytes(UTF8));
                return;
            }
            long pos = Math.max(0, range[0]);
            if (!src.ready(pos)) {
                // The stream is over, or that byte is too far ahead or gone: say so, or the player asks again and again.
                Log.i(TAG, "can't serve from byte " + pos);
                out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(UTF8));
                return;
            }
            Log.i(TAG, "player request" + (range[0] >= 0 ? " from byte " + range[0] : "") + ": " + src.type
                    + (src.length > 0 ? ", " + src.length + " bytes" : ", live stream"));
            if (pos > 0) {
                // The player skips the MP3 tag and asks for the rest. A live stream has no length, so give it a
                // very large one: the player only needs the range answered.
                long total = src.length > 0 ? src.length : LIVE_LENGTH;
                out.write(("HTTP/1.1 206 Partial Content\r\nContent-Type: " + src.type + "\r\nContent-Range: bytes " + pos
                        + "-" + (total - 1) + "/" + total + "\r\nContent-Length: " + (total - pos)
                        + "\r\nConnection: close\r\n\r\n").getBytes(UTF8));
            } else {
                out.write(("HTTP/1.0 200 OK\r\nContent-Type: " + src.type + "\r\nAccept-Ranges: bytes\r\n"
                        + (src.length > 0 ? "Content-Length: " + src.length + "\r\n" : "") + "\r\n").getBytes(UTF8));
            }
            byte[] buf = new byte[16384];
            int n;
            while ((n = src.read(pos, buf)) > 0) {
                out.write(buf, 0, n);
                pos += n;
            }
        } catch (Exception ignored) {
            // the player stopped reading, or the stream ended
        } finally {
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
    }

    /** Reads the request head; returns the path, and the start of a "Range: bytes=N-" request in range[0]. */
    private static String requestPath(InputStream in, long[] range) throws Exception {
        String[] parts = readLine(in).split(" ");
        String h;
        while (!(h = readLine(in)).isEmpty()) {
            String l = h.toLowerCase(Locale.US);
            if (l.startsWith("range:") && l.contains("bytes=")) {
                String v = l.substring(l.indexOf("bytes=") + 6).trim();
                int dash = v.indexOf('-');
                try {
                    range[0] = Long.parseLong(dash < 0 ? v : v.substring(0, dash).trim());
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return parts.length > 1 ? parts[1] : "";
    }

    private static String readLine(InputStream in) throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1 && c != '\n') {
            if (c != '\r') b.write(c);
            if (b.size() > 8192) throw new Exception("header line too long");
        }
        return new String(b.toByteArray(), UTF8);
    }
}
