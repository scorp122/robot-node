package com.robotnode.core.link;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;

/**
 * MAVLink over the network: TCP client (e.g. ArduPilot SITL on port 5760, or a serial-to-TCP bridge)
 * and UDP (e.g. a Wi-Fi telemetry bridge, or SITL/mavproxy "--out udp:PHONE:14550").
 */
public final class NetLinks {
    private NetLinks() {
    }

    public static ByteLink.Factory tcp(final String host, final int port) {
        return new ByteLink.Factory() {
            @Override
            public ByteLink open() throws IOException {
                final Socket s = new Socket();
                try {
                    s.connect(new InetSocketAddress(host, port), 3000);
                    s.setTcpNoDelay(true);
                    s.setSoTimeout(1000);
                } catch (IOException e) {
                    s.close();
                    throw e;
                }
                final InputStream in = s.getInputStream();
                final OutputStream out = s.getOutputStream();
                return new ByteLink() {
                    @Override
                    public int read(byte[] buf) throws IOException {
                        try {
                            return in.read(buf);
                        } catch (SocketTimeoutException e) {
                            return 0;
                        }
                    }

                    @Override
                    public void write(byte[] data) throws IOException {
                        out.write(data);
                        out.flush();
                    }

                    @Override
                    public String describe() {
                        return "TCP " + host + ":" + port;
                    }

                    @Override
                    public void close() throws IOException {
                        s.close();
                    }
                };
            }

            @Override
            public String describe() {
                return "TCP " + host + ":" + port;
            }
        };
    }

    /**
     * UDP: listens on localPort and answers whoever sent the last packet. If remoteHost is given,
     * packets also go there before anything has been received (for bridges that wait for us first).
     */
    public static ByteLink.Factory udp(final int localPort, final String remoteHost, final int remotePort) {
        final String desc = "UDP :" + localPort + (remoteHost == null || remoteHost.isEmpty() ? "" : " -> " + remoteHost + ":" + remotePort);
        return new ByteLink.Factory() {
            @Override
            public ByteLink open() throws IOException {
                final DatagramSocket s = new DatagramSocket(null);
                try {
                    s.setReuseAddress(true);
                    s.bind(new InetSocketAddress(localPort));
                    s.setSoTimeout(1000);
                } catch (IOException e) {
                    s.close();
                    throw e;
                }
                final SocketAddress fixed = remoteHost == null || remoteHost.isEmpty() ? null : new InetSocketAddress(remoteHost, remotePort);
                return new ByteLink() {
                    private volatile SocketAddress peer = fixed;
                    private final DatagramPacket in = new DatagramPacket(new byte[2048], 2048);

                    @Override
                    public int read(byte[] buf) throws IOException {
                        try {
                            in.setData(buf);
                            s.receive(in);
                            peer = in.getSocketAddress();
                            return in.getLength();
                        } catch (SocketTimeoutException e) {
                            return 0;
                        }
                    }

                    @Override
                    public void write(byte[] data) throws IOException {
                        SocketAddress p = peer;
                        if (p != null) {
                            s.send(new DatagramPacket(data, data.length, p));
                        }
                    }

                    @Override
                    public String describe() {
                        return desc;
                    }

                    @Override
                    public void close() {
                        s.close();
                    }
                };
            }

            @Override
            public String describe() {
                return desc;
            }
        };
    }
}
