package com.unsilence.app.data.network.transport;

import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import java.io.IOException;
import java.net.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.Collections;
import java.nio.ByteBuffer;
import javax.net.SocketFactory;
import okhttp3.Dns;

public final class ArtiSocketFactory extends SocketFactory {
    private static final InetAddress LOOP = InetAddress.getLoopbackAddress();
    private static final AtomicLong addresses = new AtomicLong();
    public static final Dns DNS = host -> {
        // Each candidate is distinct. Exact-host pooling still works, while HTTP/2
        // cannot coalesce two different names on a shared placeholder address.
        byte[] address = ByteBuffer.allocate(16).putLong(0x20010db800000000L)
                .putLong(addresses.incrementAndGet()).array();
        return Collections.singletonList(InetAddress.getByAddress(host, address));
    };
    private final long generation;
    private final boolean wallet;
    private final boolean publicOnly;
    private final java.util.function.Consumer<Socket> onClose;
    private final long epoch;
    public ArtiSocketFactory(long generation, long epoch, boolean wallet, boolean publicOnly, java.util.function.Consumer<Socket> onClose) {
        this.onClose = onClose;
        this.generation = generation;
        this.wallet = wallet;
        this.publicOnly = publicOnly;
        this.epoch = epoch;
    }
    public static final class RouteException extends RouteUnavailableException {
        // Return codes from the native stream open call.
        public static final int TIMEOUT = 2, RESOLUTION = 3, REFUSED = 4, CIRCUIT = 5;
        public final int reason;
        public RouteException(int reason) { super("Tor stream failed (" + reason + ")"); this.reason=reason; }
    }

    @Override public Socket createSocket() {
        return new Socket(Proxy.NO_PROXY) {
            @Override public void close() throws IOException {
                try { super.close(); } finally { onClose.accept(this); }
            }
            @Override public void connect(SocketAddress target, int timeout) throws IOException {
                if (!(target instanceof InetSocketAddress) || isConnected()) throw new SocketException("Invalid stream target");
                InetSocketAddress destination = (InetSocketAddress) target;
                String host = destination.getHostString();
                if (publicOnly && !TorTargetPolicy.allows(host)) throw new RouteUnavailableException("Blocked Tor destination");
                int budget = timeout > 0 ? timeout : 30000;
                long end = SystemClock.elapsedRealtime() + budget;
                try {
                    bind(new InetSocketAddress(LOOP,0));
                    try (ServerSocket listener = new ServerSocket(0,4,LOOP)) {
                        super.connect(new InetSocketAddress(LOOP,listener.getLocalPort()), budget);
                        while (true) {
                            listener.setSoTimeout(remaining(end));
                            try (Socket peer = listener.accept()) {
                                if (peer.getPort()!=getLocalPort() || !peer.getInetAddress().equals(LOOP)) continue;
                                listener.close();
                                try (ParcelFileDescriptor fd = ParcelFileDescriptor.fromSocket(peer)) {
                                    int outcome = ArtiNative.open(generation,epoch,wallet,host,destination.getPort(),fd.getFd(),remaining(end));
                                    if (outcome != 0) throw new RouteException(outcome);
                                }
                                return;
                            }
                        }
                    }
                } catch (SocketTimeoutException e) {
                    close();
                    throw new RouteUnavailableException("Local Tor connection deadline expired");
                } catch (IOException | RuntimeException e) {
                    close();
                    throw e;
                }
            }
        };
    }

    private static int remaining(long end) throws RouteUnavailableException {
        long left = end - SystemClock.elapsedRealtime();
        if (left <= 0) throw new RouteUnavailableException("Local Tor connection deadline expired");
        return (int) left;
    }
    private Socket unsupported() throws IOException { throw new SocketException("OkHttp must supply the destination at connect"); }
    @Override public Socket createSocket(String h,int p) throws IOException { return unsupported(); }
    @Override public Socket createSocket(String h,int p,InetAddress local,int lp) throws IOException { return unsupported(); }
    @Override public Socket createSocket(InetAddress h,int p) throws IOException { return unsupported(); }
    @Override public Socket createSocket(InetAddress h,int p,InetAddress local,int lp) throws IOException { return unsupported(); }
}
