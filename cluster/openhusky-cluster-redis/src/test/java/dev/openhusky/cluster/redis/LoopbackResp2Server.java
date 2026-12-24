package dev.openhusky.cluster.redis;

import dev.openhusky.ai.util.HuskyExecutors;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiFunction;

/**
 * Pure-Java loopback RESP2 test stub for running real Jedis 5.2 TCP tests completely offline
 * (RFC-031 §6). Not a substitute for real Redis 7 Lua verification.
 */
final class LoopbackResp2Server implements AutoCloseable {

    record EvalRequest(String shaOrScript, List<String> keys, List<String> args) {}

    private final ServerSocket serverSocket;
    private final ExecutorService executor;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Map<String, String> strings = new ConcurrentHashMap<>();
    private final Map<String, String> loadedScripts = new ConcurrentHashMap<>();
    private final Map<String, CopyOnWriteArrayList<ClientSession>> subscribers = new ConcurrentHashMap<>();
    private final Set<ClientSession> sessions = ConcurrentHashMap.newKeySet();

    final AtomicInteger evalShaCount = new AtomicInteger();
    final AtomicInteger scriptLoadCount = new AtomicInteger();
    final AtomicInteger publishCount = new AtomicInteger();
    final AtomicInteger subscribeCount = new AtomicInteger();
    final AtomicInteger unsubscribeCount = new AtomicInteger();

    volatile boolean suppressSubscribeAck;
    volatile boolean dropOnNextEvalSha;
    volatile boolean returnNoScriptOnce;
    volatile BiFunction<EvalRequest, ClientSession, Object> evalHandler;

    LoopbackResp2Server() throws IOException {
        this.serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        this.executor = HuskyExecutors.newVirtualOrCachedExecutor("openhusky-resp2-stub-");
        this.executor.execute(this::acceptLoop);
    }

    int port() {
        return serverSocket.getLocalPort();
    }

    String uri() {
        return "redis://127.0.0.1:" + port();
    }

    void putString(String key, String value) {
        strings.put(key, value);
    }

    void pushMessage(String channel, String payload) {
        CopyOnWriteArrayList<ClientSession> list = subscribers.get(channel);
        if (list == null) {
            return;
        }
        for (ClientSession session : list) {
            session.sendArray(List.of("message", channel, payload));
        }
    }

    void dropAllSubscribers() {
        for (ClientSession session : sessions) {
            if (!session.subscribedChannels.isEmpty()) {
                session.close();
            }
        }
    }

    private void acceptLoop() {
        while (!closed.get()) {
            try {
                Socket socket = serverSocket.accept();
                socket.setTcpNoDelay(true);
                ClientSession session = new ClientSession(socket);
                sessions.add(session);
                executor.execute(session::run);
            } catch (IOException ex) {
                if (closed.get()) {
                    return;
                }
            }
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            serverSocket.close();
        } catch (IOException ignored) {
            // Best-effort
        }
        for (ClientSession s : sessions) {
            s.close();
        }
        sessions.clear();
        subscribers.clear();
        HuskyExecutors.close(executor);
    }

    final class ClientSession {
        private final Socket socket;
        private final InputStream in;
        private final OutputStream out;
        private final ReentrantLock writeLock = new ReentrantLock();
        private final Set<String> subscribedChannels = ConcurrentHashMap.newKeySet();

        ClientSession(Socket socket) throws IOException {
            this.socket = socket;
            this.in = new BufferedInputStream(socket.getInputStream());
            this.out = new BufferedOutputStream(socket.getOutputStream());
        }

        void run() {
            try {
                while (!closed.get() && !socket.isClosed()) {
                    List<String> cmd = readCommand(in);
                    if (cmd == null || cmd.isEmpty()) {
                        return;
                    }
                    handle(cmd);
                }
            } catch (IOException ignored) {
                // Client disconnected
            } finally {
                close();
            }
        }

        private void handle(List<String> cmd) throws IOException {
            String op = cmd.get(0).toUpperCase(Locale.ROOT);
            switch (op) {
                case "PING" -> sendSimpleString(cmd.size() > 1 ? cmd.get(1) : "PONG");
                case "HELLO", "CLIENT", "SELECT", "AUTH" -> {
                    if ("HELLO".equals(op)) {
                        sendError("ERR unknown command 'HELLO'");
                    } else {
                        sendSimpleString("OK");
                    }
                }
                case "QUIT" -> {
                    sendSimpleString("OK");
                    close();
                }
                case "GET" -> {
                    String val = cmd.size() > 1 ? strings.get(cmd.get(1)) : null;
                    sendBulkString(val);
                }
                case "SET" -> {
                    if (cmd.size() >= 3) {
                        strings.put(cmd.get(1), cmd.get(2));
                    }
                    sendSimpleString("OK");
                }
                case "DEL" -> {
                    long removed = 0;
                    for (int i = 1; i < cmd.size(); i++) {
                        if (strings.remove(cmd.get(i)) != null) {
                            removed++;
                        }
                    }
                    sendInteger(removed);
                }
                case "TIME" -> {
                    long nowMs = System.currentTimeMillis();
                    sendArray(List.of(Long.toString(nowMs / 1000L), Long.toString((nowMs % 1000L) * 1000L)));
                }
                case "PUBLISH" -> {
                    publishCount.incrementAndGet();
                    if (cmd.size() >= 3) {
                        String ch = cmd.get(1);
                        String msg = cmd.get(2);
                        pushMessage(ch, msg);
                        CopyOnWriteArrayList<ClientSession> list = subscribers.get(ch);
                        sendInteger(list != null ? list.size() : 0);
                    } else {
                        sendInteger(0);
                    }
                }
                case "SUBSCRIBE" -> {
                    subscribeCount.incrementAndGet();
                    for (int i = 1; i < cmd.size(); i++) {
                        String ch = cmd.get(i);
                        if (subscribedChannels.add(ch)) {
                            subscribers.computeIfAbsent(ch, k -> new CopyOnWriteArrayList<>()).add(this);
                        }
                        if (!suppressSubscribeAck) {
                            sendSubscribeAck("subscribe", ch, subscribedChannels.size());
                        }
                    }
                }
                case "UNSUBSCRIBE" -> {
                    unsubscribeCount.incrementAndGet();
                    if (cmd.size() == 1) {
                        for (String ch : new ArrayList<>(subscribedChannels)) {
                            removeSub(ch);
                            sendSubscribeAck("unsubscribe", ch, subscribedChannels.size());
                        }
                    } else {
                        for (int i = 1; i < cmd.size(); i++) {
                            String ch = cmd.get(i);
                            removeSub(ch);
                            sendSubscribeAck("unsubscribe", ch, subscribedChannels.size());
                        }
                    }
                }
                case "SCRIPT" -> {
                    if (cmd.size() >= 3 && "LOAD".equalsIgnoreCase(cmd.get(1))) {
                        scriptLoadCount.incrementAndGet();
                        String sha = RedisConnectionProvider.sha1Hex(cmd.get(2));
                        loadedScripts.put(sha, cmd.get(2));
                        sendBulkString(sha);
                    } else {
                        sendSimpleString("OK");
                    }
                }
                case "EVALSHA" -> {
                    evalShaCount.incrementAndGet();
                    if (dropOnNextEvalSha) {
                        dropOnNextEvalSha = false;
                        // Simulate server executed then connection dropped before reply!
                        close();
                        return;
                    }
                    if (returnNoScriptOnce) {
                        returnNoScriptOnce = false;
                        sendError("NOSCRIPT No matching script. Please use EVAL.");
                        return;
                    }
                    String sha = cmd.size() > 1 ? cmd.get(1) : "";
                    int numKeys = cmd.size() > 2 ? Integer.parseInt(cmd.get(2)) : 0;
                    List<String> keys = new ArrayList<>();
                    List<String> args = new ArrayList<>();
                    for (int i = 0; i < numKeys && 3 + i < cmd.size(); i++) {
                        keys.add(cmd.get(3 + i));
                    }
                    for (int i = 3 + numKeys; i < cmd.size(); i++) {
                        args.add(cmd.get(i));
                    }
                    BiFunction<EvalRequest, ClientSession, Object> handler = evalHandler;
                    if (handler == null) {
                        sendArray(List.of("OK"));
                    } else {
                        Object res = handler.apply(new EvalRequest(sha, keys, args), this);
                        sendAny(res);
                    }
                }
                case "ZRANGEBYSCORE" -> sendArray(List.of());
                default -> sendError("ERR unsupported command in stub: " + op);
            }
        }

        private void removeSub(String ch) {
            subscribedChannels.remove(ch);
            CopyOnWriteArrayList<ClientSession> list = subscribers.get(ch);
            if (list != null) {
                list.remove(this);
            }
        }

        void sendSimpleString(String s) {
            writeBytes(("+" + s + "\r\n").getBytes(StandardCharsets.UTF_8));
        }

        void sendError(String msg) {
            writeBytes(("-" + msg + "\r\n").getBytes(StandardCharsets.UTF_8));
        }

        void sendInteger(long v) {
            writeBytes((":" + v + "\r\n").getBytes(StandardCharsets.UTF_8));
        }

        void sendBulkString(String s) {
            if (s == null) {
                writeBytes("$-1\r\n".getBytes(StandardCharsets.UTF_8));
                return;
            }
            byte[] b = s.getBytes(StandardCharsets.UTF_8);
            writeBytes(("$" + b.length + "\r\n").getBytes(StandardCharsets.UTF_8));
            writeBytes(b);
            writeBytes("\r\n".getBytes(StandardCharsets.UTF_8));
        }

        void sendSubscribeAck(String kind, String channel, int count) {
            writeLock.lock();
            try {
                writeRaw(("*3\r\n").getBytes(StandardCharsets.UTF_8));
                writeRawBulk(kind);
                writeRawBulk(channel);
                writeRaw((":" + count + "\r\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
            } catch (IOException ignored) {
                // Disconnected
            } finally {
                writeLock.unlock();
            }
        }

        void sendArray(List<?> items) {
            writeLock.lock();
            try {
                writeAnyLocked(items);
                out.flush();
            } catch (IOException ignored) {
                // Disconnected
            } finally {
                writeLock.unlock();
            }
        }

        void sendAny(Object value) {
            writeLock.lock();
            try {
                writeAnyLocked(value);
                out.flush();
            } catch (IOException ignored) {
                // Disconnected
            } finally {
                writeLock.unlock();
            }
        }

        private void writeAnyLocked(Object v) throws IOException {
            if (v == null) {
                writeRaw("$-1\r\n".getBytes(StandardCharsets.UTF_8));
            } else if (v instanceof Long l) {
                writeRaw((":" + l + "\r\n").getBytes(StandardCharsets.UTF_8));
            } else if (v instanceof Integer i) {
                writeRaw((":" + i + "\r\n").getBytes(StandardCharsets.UTF_8));
            } else if (v instanceof List<?> list) {
                writeRaw(("*" + list.size() + "\r\n").getBytes(StandardCharsets.UTF_8));
                for (Object item : list) {
                    writeAnyLocked(item);
                }
            } else {
                writeRawBulk(v.toString());
            }
        }

        private void writeRawBulk(String s) throws IOException {
            byte[] b = s.getBytes(StandardCharsets.UTF_8);
            writeRaw(("$" + b.length + "\r\n").getBytes(StandardCharsets.UTF_8));
            writeRaw(b);
            writeRaw("\r\n".getBytes(StandardCharsets.UTF_8));
        }

        private void writeRaw(byte[] bytes) throws IOException {
            out.write(bytes);
        }

        private void writeBytes(byte[] bytes) {
            writeLock.lock();
            try {
                out.write(bytes);
                out.flush();
            } catch (IOException ignored) {
                // Disconnected
            } finally {
                writeLock.unlock();
            }
        }

        void close() {
            sessions.remove(this);
            for (String ch : new ArrayList<>(subscribedChannels)) {
                removeSub(ch);
            }
            try {
                socket.close();
            } catch (IOException ignored) {
                // Best-effort
            }
        }
    }

    private static List<String> readCommand(InputStream in) throws IOException {
        int first = in.read();
        if (first < 0) {
            return null;
        }
        if (first != '*') {
            String line = readLine(in);
            return List.of(((char) first) + line);
        }
        int count = Integer.parseInt(readLine(in));
        List<String> args = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int marker = in.read();
            if (marker != '$') {
                throw new IOException("Expected bulk string marker '$', got: " + marker);
            }
            int len = Integer.parseInt(readLine(in));
            byte[] buf = in.readNBytes(len);
            if (buf.length < len) {
                throw new EOFException("Unexpected EOF reading bulk string");
            }
            in.read(); // \r
            in.read(); // \n
            args.add(new String(buf, StandardCharsets.UTF_8));
        }
        return args;
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int prev = -1;
        while (true) {
            int c = in.read();
            if (c < 0) {
                throw new EOFException();
            }
            if (c == '\n' && prev == '\r') {
                sb.setLength(sb.length() - 1);
                return sb.toString();
            }
            sb.append((char) c);
            prev = c;
        }
    }
}
