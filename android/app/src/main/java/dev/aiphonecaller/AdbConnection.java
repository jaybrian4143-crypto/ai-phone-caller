package dev.aiphonecaller;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;

import javax.net.ssl.SSLSocket;

/**
 * A connection to the debugging service (adbd) of this phone, and of no other: it only goes to 127.0.0.1. It does what the
 * program adb does on a computer. {@link Debugging} is the only one to use it, for two fixed purposes.
 */
final class AdbConnection implements AutoCloseable {
    /** The key is not one that the user has allowed. */
    static final class NotAllowed extends IOException {
        NotAllowed() {
            super("not allowed");
        }
    }

    private static final int CNXN = 0x4e584e43;
    private static final int AUTH = 0x48545541;
    private static final int STLS = 0x534c5453;
    private static final int OPEN = 0x4e45504f;
    private static final int OKAY = 0x59414b4f;
    private static final int WRTE = 0x45545257;
    private static final int CLSE = 0x45534c43;
    private static final int VERSION = 0x01000001;
    private static final int TLS_VERSION = 0x01000000;
    private static final int TOKEN = 1;
    private static final int SIGNATURE = 2;
    private static final int PUBLIC_KEY = 3;
    private static final int TOKEN_BYTES = 20;
    private static final int LONGEST = 256 * 1024;
    /** What is asked for here has short answers. */
    private static final int LONGEST_ANSWER = 64 * 1024;
    private static final int OURS = 1;
    private static final int CONNECT_MS = 500;
    private static final int ANSWER_MS = 5_000;

    private record Message(int command, int first, int second, byte[] data) {}

    private Socket socket;
    private DataInputStream input;
    private OutputStream output;

    private AdbConnection(int port) throws IOException {
        socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), port), CONNECT_MS);
            socket.setTcpNoDelay(true);
            use(socket);
        } catch (IOException error) {
            close();
            throw error;
        }
    }

    /** @param askUserMs how long the user may take to allow the key in the dialog of Android, or 0 when they must not be asked now
     *  @throws java.net.ConnectException when nobody listens there */
    static AdbConnection open(int port, AdbKey key, int askUserMs) throws IOException, GeneralSecurityException {
        return open(port, connection -> connection.signIn(key, askUserMs));
    }

    /** For wireless debugging. Its port is found in the network, where any app can announce one, so nothing is signed there that could be
     *  passed on to the real adbd: with TLS the proof is good for this one connection only. */
    static AdbConnection openSecured(int port, AdbKey key) throws IOException, GeneralSecurityException {
        return open(port, connection -> connection.signInSecured(port, key));
    }

    private interface SignIn {
        void with(AdbConnection connection) throws IOException, GeneralSecurityException;
    }

    private static AdbConnection open(int port, SignIn signIn) throws IOException, GeneralSecurityException {
        AdbConnection connection = new AdbConnection(port);
        try {
            connection.write(CNXN, VERSION, LONGEST, "host::\0".getBytes(StandardCharsets.UTF_8));
            signIn.with(connection);
            return connection;
        } catch (IOException | GeneralSecurityException | RuntimeException error) {
            connection.close();
            throw error;
        }
    }

    private void signInSecured(int port, AdbKey key) throws IOException, GeneralSecurityException {
        if (read().command != STLS) throw new IOException("not wireless debugging");
        write(STLS, TLS_VERSION, 0, new byte[0]);
        SSLSocket secured = (SSLSocket) key.tls().getSocketFactory().createSocket(socket, "127.0.0.1", port, true);
        secured.setSoTimeout(ANSWER_MS);
        use(secured);
        Message answer;
        try {
            secured.startHandshake();
            answer = read(); // with TLS 1.3 only this shows whether the key was accepted
        } catch (javax.net.ssl.SSLException | EOFException refused) {
            throw new NotAllowed();
        }
        if (answer.command != CNXN) throw new IOException("unexpected answer");
    }

    /** While somebody else listens on this port adbd cannot, so there is nobody that a signature could be passed on to. */
    private void signIn(AdbKey key, int askUserMs) throws IOException, GeneralSecurityException {
        Message answer = read();
        if (answer.command != AUTH || answer.first != TOKEN || answer.data.length != TOKEN_BYTES) throw new IOException("not adbd");
        write(AUTH, SIGNATURE, 0, key.sign(answer.data));
        answer = read();
        if (answer.command == AUTH) {
            if (askUserMs <= 0) throw new NotAllowed();
            write(AUTH, PUBLIC_KEY, 0, key.publicKey());
            socket.setSoTimeout(askUserMs);
            try {
                answer = read();
            } catch (java.net.SocketTimeoutException | EOFException nobody) {
                throw new NotAllowed();
            }
            socket.setSoTimeout(ANSWER_MS);
        }
        if (answer.command != CNXN) throw new IOException("unexpected answer");
    }

    /** Asks for a service of adbd and returns what it says until it is done. */
    String run(String service) throws IOException {
        write(OPEN, OURS, 0, (service + "\0").getBytes(StandardCharsets.UTF_8));
        StringBuilder said = new StringBuilder();
        while (true) {
            Message next = read();
            switch (next.command) {
                case OKAY -> { }
                case WRTE -> {
                    if (said.length() + next.data.length > LONGEST_ANSWER) throw new IOException("too much");
                    said.append(new String(next.data, StandardCharsets.UTF_8));
                    write(OKAY, OURS, next.first, new byte[0]);
                }
                case CLSE -> {
                    return said.toString();
                }
                default -> throw new IOException("unexpected answer");
            }
        }
    }

    private void use(Socket now) throws IOException {
        socket = now;
        socket.setSoTimeout(ANSWER_MS);
        input = new DataInputStream(now.getInputStream());
        output = now.getOutputStream();
    }

    private void write(int command, int first, int second, byte[] data) throws IOException {
        int sum = 0;
        for (byte one : data) sum += one & 0xff;
        output.write(ByteBuffer.allocate(24 + data.length).order(ByteOrder.LITTLE_ENDIAN).putInt(command).putInt(first).putInt(second)
                .putInt(data.length).putInt(sum).putInt(~command).put(data).array());
        output.flush();
    }

    private Message read() throws IOException {
        byte[] head = new byte[24];
        input.readFully(head);
        ByteBuffer about = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
        int command = about.getInt();
        int first = about.getInt();
        int second = about.getInt();
        int length = about.getInt();
        about.getInt(); // the sum, which adbd leaves out
        if (about.getInt() != ~command || length < 0 || length > LONGEST) throw new IOException("not adbd");
        byte[] data = new byte[length];
        input.readFully(data);
        return new Message(command, first, second, data);
    }

    @Override
    public void close() {
        try {
            socket.close();
        } catch (IOException ignored) {
            // It is gone either way.
        }
    }
}
