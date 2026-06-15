package com.example;

import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;

/**
 * 一个简单的 HTTP 后端，用于管理客户对投注项目的下注金额。
 * 支持会话管理（10分钟有效）、提交下注、获取指定项目的前20高下注。
 * 无持久化，纯内存运行，设计上尽量保持简单、线程安全。
 */
public class BettingStakesServer {

    private static final int PORT = 8001;
    private static final long SESSION_TTL_MS = 10 * 60 * 1000L;
    private static final int TOP_N = 20;

    private final SessionManager sessionManager = new SessionManager();
    private final BetStore betStore = new BetStore();
    private final HttpServer server;

    public BettingStakesServer() throws IOException {
        // 创建 HTTP 服务器，默认请求队列长度可稍大
        server = HttpServer.create(new InetSocketAddress(PORT), 100);
        server.createContext("/", new Dispatcher());
        // 线程池大小：CPU 核数 * 2，适合 IO 密集型
        int threads = Runtime.getRuntime().availableProcessors() * 2;
        server.setExecutor(Executors.newFixedThreadPool(threads));
    }

    public void start() {
        server.start();
        System.out.println("Server started on port " + PORT);
        // 启动后台会话清理任务（每分钟一次）
        sessionManager.startCleaner();
    }

    public void stop() {
        sessionManager.stopCleaner();
        server.stop(0);
        System.out.println("Server stopped.");
    }

    // 请求分发器
    private class Dispatcher implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            String query = exchange.getRequestURI().getQuery();

            try {
                // 1. GET /{customerId}/session
                if (method.equals("GET") && path.matches("/\\d+/session")) {
                    handleGetSession(exchange, path);
                }
                // 2. POST /{betOfferId}/stake?sessionkey=...
                else if (method.equals("POST") && path.matches("/\\d+/stake")) {
                    handlePostStake(exchange, path, query);
                }
                // 3. GET /{betOfferId}/highstakes
                else if (method.equals("GET") && path.matches("/\\d+/highstakes")) {
                    handleGetHighStakes(exchange, path);
                }
                else {
                    sendResponse(exchange, 404, "Not Found");
                }
            } catch (Exception e) {
                System.err.println("Error handling request: " + e.getMessage());
                sendResponse(exchange, 500, "Internal Server Error");
            }
        }

        private void handleGetSession(HttpExchange exchange, String path) throws IOException {
            int customerId = extractId(path, 1);
            String sessionKey = sessionManager.getOrCreateSession(customerId);
            sendResponse(exchange, 200, sessionKey);
        }

        private void handlePostStake(HttpExchange exchange, String path, String query) throws IOException {
            int betOfferId = extractId(path, 1);
            String sessionKey = extractSessionKey(query);
            if (sessionKey == null) {
                sendResponse(exchange, 400, "Missing sessionkey");
                return;
            }

            Integer customerId = sessionManager.validate(sessionKey);
            if (customerId == null) {
                sendResponse(exchange, 401, "Invalid or expired session");
                return;
            }

            String body = readRequestBody(exchange);
            int stake;
            try {
                stake = Integer.parseInt(body.trim());
                if (stake < 0) { // 简单的合理性检查
                    sendResponse(exchange, 400, "Stake must be non-negative");
                    return;
                }
            } catch (NumberFormatException e) {
                sendResponse(exchange, 400, "Stake must be an integer");
                return;
            }

            betStore.recordBet(betOfferId, customerId, stake);
            sendResponse(exchange, 200, ""); // 空响应体
        }

        private void handleGetHighStakes(HttpExchange exchange, String path) throws IOException {
            int betOfferId = extractId(path, 1);
            String result = betStore.getTopStakes(betOfferId);
            sendResponse(exchange, 200, result);
        }

        // 从路径中提取数字ID，例如 "/1234/stake" -> 1234，位置从1开始计数
        private int extractId(String path, int index) {
            String[] parts = path.split("/");
            return Integer.parseInt(parts[index]);
        }

        private String extractSessionKey(String query) {
            if (query == null) return null;
            for (String pair : query.split("&")) {
                String[] kv = pair.split("=");
                if (kv.length == 2 && "sessionkey".equals(kv[0])) {
                    return kv[1];
                }
            }
            return null;
        }

        private String readRequestBody(HttpExchange exchange) throws IOException {
            try (InputStream is = exchange.getRequestBody();
                 BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                return reader.lines().collect(Collectors.joining("\n"));
            }
        }

        private void sendResponse(HttpExchange exchange, int code, String body) throws IOException {
            byte[] data = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=UTF-8");
            exchange.sendResponseHeaders(code, data.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(data);
            }
        }
    }

    // ------------------- 会话管理 -------------------
    private static class SessionManager {
        // customerId -> SessionInfo
        private final ConcurrentHashMap<Integer, SessionInfo> sessions = new ConcurrentHashMap<>();
        // sessionKey -> customerId，用于快速验证
        private final ConcurrentHashMap<String, Integer> keyToCustomer = new ConcurrentHashMap<>();

        private ScheduledExecutorService cleaner;
        private final Random random = new Random();

        private static class SessionInfo {
            final String key;
            final long expiryMs;

            SessionInfo(String key, long expiryMs) {
                this.key = key;
                this.expiryMs = expiryMs;
            }

            boolean isExpired() {
                return System.currentTimeMillis() > expiryMs;
            }
        }

        // 获取或创建会话（线程安全）
        public synchronized String getOrCreateSession(int customerId) {
            SessionInfo info = sessions.get(customerId);
            if (info != null && !info.isExpired()) {
                return info.key;
            }
            // 旧的过期了，先移除
            if (info != null) {
                keyToCustomer.remove(info.key);
            }
            // 生成新 session key（字母+数字，长度8-12位）
            String newKey = generateSessionKey();
            long expiry = System.currentTimeMillis() + SESSION_TTL_MS;
            SessionInfo newInfo = new SessionInfo(newKey, expiry);
            sessions.put(customerId, newInfo);
            keyToCustomer.put(newKey, customerId);
            return newKey;
        }

        // 验证 session，返回 customerId；若无效返回 null
        public Integer validate(String sessionKey) {
            Integer customerId = keyToCustomer.get(sessionKey);
            if (customerId == null) return null;
            SessionInfo info = sessions.get(customerId);
            if (info != null && info.key.equals(sessionKey) && !info.isExpired()) {
                return customerId;
            }
            return null;
        }

        private String generateSessionKey() {
            // 生成纯字母数字字符串，例如 "A3fG9qL2xR"
            String base = Long.toHexString(random.nextLong()) + Long.toHexString(random.nextLong());
            // 过滤掉不是字母数字的（其实hex只有0-9a-f，再加点字母？简单处理：直接取一部分并转大写）
            String raw = base.replaceAll("[^A-Za-z0-9]", "");
            if (raw.length() < 8) raw = raw + "A1B2C3D4";
            return raw.substring(0, Math.min(12, raw.length())).toUpperCase();
        }

        // 后台清理过期会话
        public void startCleaner() {
            cleaner = Executors.newSingleThreadScheduledExecutor();
            cleaner.scheduleAtFixedRate(() -> {
                long now = System.currentTimeMillis();
                for (Map.Entry<Integer, SessionInfo> entry : sessions.entrySet()) {
                    if (entry.getValue().expiryMs < now) {
                        Integer cid = entry.getKey();
                        SessionInfo info = sessions.remove(cid);
                        if (info != null) {
                            keyToCustomer.remove(info.key);
                        }
                    }
                }
            }, 1, 1, TimeUnit.MINUTES);
        }

        public void stopCleaner() {
            if (cleaner != null) {
                cleaner.shutdown();
            }
        }
    }

    // ------------------- 下注存储 -------------------
    private static class BetStore {
        // betOfferId -> (customerId -> highestStake)
        private final ConcurrentHashMap<Integer, ConcurrentHashMap<Integer, Integer>> offers =
                new ConcurrentHashMap<>();

        // 记录客户对某个项目的下注（保留最高值）
        public void recordBet(int betOfferId, int customerId, int stake) {
            // 取或者创建该项目的客户下注Map
            ConcurrentHashMap<Integer, Integer> customerBets = offers.computeIfAbsent(betOfferId,
                    k -> new ConcurrentHashMap<>());
            // 原子更新：保留较大值
            customerBets.merge(customerId, stake, Integer::max);
        }

        // 获取某个项目的前20高下注，格式 "custId=stake,custId2=stake2,..."
        public String getTopStakes(int betOfferId) {
            ConcurrentHashMap<Integer, Integer> customerBets = offers.get(betOfferId);
            if (customerBets == null || customerBets.isEmpty()) {
                return "";
            }

            // 由于需要按下注金额倒序且每个客户只取最高（其实已经存的是最高），直接排序
            List<Map.Entry<Integer, Integer>> entries = new ArrayList<>(customerBets.entrySet());
            // 降序排列（下注高的在前）
            entries.sort((a, b) -> b.getValue().compareTo(a.getValue()));

            // 取前20，格式化为 "id=stake"
            return entries.stream()
                    .limit(TOP_N)
                    .map(e -> e.getKey() + "=" + e.getValue())
                    .collect(Collectors.joining(","));
        }
    }

    // ------------------- 程序入口 -------------------
    public static void main(String[] args) throws IOException {
        BettingStakesServer server = new BettingStakesServer();
        server.start();

        // 添加一个简单的心跳，防止进程立刻退出（实际上server.start会启动非守护线程，所以不需要额外sleep）
        // 但为了避免某些环境下的退出，可以加一个计数器等待（可选）
        // 这里保持主线程存活即可，因为HttpServer内部线程不是守护线程。
    }
}
