package app.roomlink.receiver;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

final class Lan {
    private static final int DISCOVERY_PORT = 47822;
    static final int STREAM_PORT = 47821;
    private static final String DISCOVERED = "ROOMLINK/2 ";

    static Map<String, String> discover() throws IOException {
        Map<String, String> pcs = new LinkedHashMap<>();
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setBroadcast(true);
            byte[] query = "ROOMLINK/2?".getBytes(StandardCharsets.US_ASCII);
            sendProbe(socket, query, InetAddress.getByName("255.255.255.255"));
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                for (InterfaceAddress entry : interfaces.nextElement().getInterfaceAddresses()) {
                    if (entry.getBroadcast() instanceof Inet4Address)
                        sendProbe(socket, query, entry.getBroadcast());
                }
            }

            byte[] reply = new byte[256];
            long deadline = System.nanoTime() + 1400_000_000L;
            while (pcs.size() < 4) {
                long remaining = (deadline - System.nanoTime()) / 1_000_000L;
                if (remaining <= 0) break;
                socket.setSoTimeout((int) remaining);
                DatagramPacket packet = new DatagramPacket(reply, reply.length);
                try { socket.receive(packet); }
                catch (SocketTimeoutException finished) { break; }
                String offer = new String(reply, 0, packet.getLength(), StandardCharsets.UTF_8);
                if (!offer.startsWith(DISCOVERED)) continue;
                String[] fields = offer.substring(DISCOVERED.length()).split(" ", 2);
                if (fields.length != 2 || fields[1].length() > 40) continue;
                try {
                    String address = parseAddress(fields[0]).getHostAddress();
                    String name = fields[1].replaceAll("[\\p{Cntrl}\\p{Cf}]", "").trim();
                    pcs.put(address, name.isEmpty() ? address : name);
                } catch (IOException ignored) { }
            }
        }
        return pcs;
    }

    private static void sendProbe(DatagramSocket socket, byte[] query, InetAddress target) {
        try { socket.send(new DatagramPacket(query, query.length, target, DISCOVERY_PORT)); }
        catch (IOException ignored) { }
    }

    static InetAddress parseAddress(String value) throws IOException {
        String[] parts = value.trim().split("\\.", -1);
        if (parts.length != 4) throw new IOException("Enter the IPv4 address shown on the PC.");
        byte[] octets = new byte[4];
        for (int i = 0; i < octets.length; i++) {
            if (!parts[i].matches("[0-9]{1,3}") || Integer.parseInt(parts[i]) > 255)
                throw new IOException("Enter the IPv4 address shown on the PC.");
            octets[i] = (byte) Integer.parseInt(parts[i]);
        }
        if ((octets[0] & 255) == 0 || (octets[0] & 255) >= 224)
            throw new IOException("Enter the PC’s local address.");
        return InetAddress.getByAddress(octets);
    }

    static SSLSocket encrypted(Socket socket, InetAddress host) throws Exception {
        SSLContext tls = SSLContext.getInstance("TLSv1.2");
        // The certificate is verified by comparing the transcript code before sharing the screen.
        tls.init(null, new TrustManager[] { new X509TrustManager() {
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            @Override public void checkClientTrusted(X509Certificate[] c, String a) throws CertificateException {
                throw new CertificateException("Server-side certificate only.");
            }
            @Override public void checkServerTrusted(X509Certificate[] c, String a) throws CertificateException {
                if (c == null || c.length == 0) throw new CertificateException("Missing PC certificate.");
                c[0].checkValidity();
            }
        } }, null);
        SSLSocket link = (SSLSocket) tls.getSocketFactory().createSocket(socket, host.getHostAddress(), STREAM_PORT, true);
        link.setEnabledProtocols(new String[] { "TLSv1.2" });
        return link;
    }

    static String confirm(SSLSocket link, DataInputStream in, DataOutputStream out, int mask) throws Exception {
        byte[] tv = new byte[16];
        new SecureRandom().nextBytes(tv);
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        byte[] fingerprint = sha.digest(link.getSession().getPeerCertificates()[0].getEncoded());
        out.write(new byte[] { 'R', 'L', 'K', '2', (byte) mask });
        out.write(sha.digest(tv));
        out.flush();
        byte[] pc = new byte[16];
        in.readFully(pc);
        out.write(tv);
        out.flush();
        return code(fingerprint, tv, pc);
    }

    static String code(byte[] fingerprint, byte[] tv, byte[] pc) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        sha.update(fingerprint);
        sha.update(tv);
        byte[] hash = sha.digest(pc);
        long number = 0;
        for (int i = 0; i < 4; i++) number = (number << 8) | (hash[i] & 255);
        return String.format(Locale.ROOT, "%06d", number % 1_000_000);
    }

    static String readFailure(DataInputStream in) throws IOException {
        int count = in.readUnsignedShort();
        if (count > 960) throw new IOException("The PC sent an invalid status message.");
        byte[] bytes = new byte[count];
        in.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    static void acknowledgeLinkCheck(java.io.DataInputStream in, DataOutputStream out) throws IOException {
        byte[] block = new byte[8192];
        for (int i = 0; i < 12; i++) in.readFully(block);
        out.writeByte('B');
        out.flush();
    }

    static void report(DataOutputStream out, String detail) throws IOException {
        if (detail == null) out.writeByte(0);
        else {
            byte[] bytes = detail.substring(0, Math.min(detail.length(), 240)).getBytes(StandardCharsets.UTF_8);
            out.writeByte(1);
            out.writeShort(bytes.length);
            out.write(bytes);
        }
        out.flush();
    }
}
