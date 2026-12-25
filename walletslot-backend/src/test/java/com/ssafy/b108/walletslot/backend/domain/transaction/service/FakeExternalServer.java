package com.ssafy.b108.walletslot.backend.domain.transaction.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 금융망, GPT, FCM, 구글 토큰 발급을 흉내 내는 서버. 루프백의 임의 포트에만 뜬다.
 * 응답마다 정해 둔 시간만큼 기다렸다가 답한다.
 */
class FakeExternalServer {

    static final String HISTORY = "/ssafy/api/v1/edu/demandDeposit/inquireTransactionHistoryList";
    static final String BALANCE = "/ssafy/api/v1/edu/demandDeposit/inquireDemandDepositAccountBalance";
    static final String HOLDER = "/ssafy/api/v1/edu/demandDeposit/inquireDemandDepositAccountHolderName";
    static final String GPT = "/openai/chat/completions";
    static final String FCM = "/fcm";
    static final String TOKEN = "/token";

    /** 가짜 금융망이 모든 계좌에 돌려주는 예금주 이름 */
    static final String HOLDER_NAME = "holder";

    record BankTransaction(long transactionUniqueNo, String transactionDate, String transactionTime,
                           String transactionTypeName, String transactionAccountNo, long transactionBalance,
                           long transactionAfterBalance, String transactionSummary) {
    }

    record Push(String token, String title, String body) {
    }

    record Request(String path, JsonNode body) {
    }

    private record Reply(int status, String body) {
    }

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpServer server;

    /** 테스트 하나의 설정과 기록. 새 테스트는 새 상태를 쓰므로 앞 테스트에서 늦게 끝난 요청이 섞이지 않는다. */
    private static final class State {
        final Map<String, List<BankTransaction>> transactions = new ConcurrentHashMap<>();
        final Map<String, Long> balances = new ConcurrentHashMap<>();
        final Map<String, String> recommendations = new ConcurrentHashMap<>();
        final Map<String, Duration> delays = new ConcurrentHashMap<>();
        final Map<String, Duration> accountDelays = new ConcurrentHashMap<>();
        final Set<String> failingAccounts = ConcurrentHashMap.newKeySet();
        final Set<String> failingPaths = ConcurrentHashMap.newKeySet();
        final List<Request> requests = new CopyOnWriteArrayList<>();
        final AtomicInteger historyInFlight = new AtomicInteger();
        final AtomicInteger maxHistoryInFlight = new AtomicInteger();
        final int epoch;
        volatile long tokenLifetimeSeconds = 3600;

        State(int epoch) {
            this.epoch = epoch;
        }
    }

    private volatile State state = new State(1);

    FakeExternalServer() {
        // JDK 내장 서버는 기본값이 Nagle 사용이라 작은 응답에 수십 ms가 더 붙는다
        System.setProperty("sun.net.httpserver.nodelay", "true");
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::handle);
        server.start();
    }

    /** 테스트마다 달라지는 주소. 앞 테스트의 주소로 뒤늦게 온 요청은 404로 버린다. */
    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/" + state.epoch;
    }

    /** 테스트가 끝날 때, 다음 컨텍스트가 {@link #url()}을 읽기 전에 부른다. */
    void reset() {
        state = new State(state.epoch + 1);
    }

    void clearRequests() {
        state.requests.clear();
        state.maxHistoryInFlight.set(0);
    }

    void setTransactions(String accountNo, List<BankTransaction> list) {
        state.transactions.put(accountNo, new ArrayList<>(list));
    }

    void setBalance(String accountNo, long balance) {
        state.balances.put(accountNo, balance);
    }

    /** 이 가맹점을 물어보면 이 슬롯 이름을 추천한다. */
    void recommend(String merchantName, String slotName) {
        state.recommendations.put(merchantName, slotName);
    }

    void delay(String path, Duration delay) {
        state.delays.put(path, delay);
    }

    void delayHistoryOf(String accountNo, Duration delay) {
        state.accountDelays.put(accountNo, delay);
    }

    void failHistoryOf(String accountNo) {
        state.failingAccounts.add(accountNo);
    }

    void recoverHistoryOf(String accountNo) {
        state.failingAccounts.remove(accountNo);
    }

    void tokenLifetime(Duration lifetime) {
        state.tokenLifetimeSeconds = lifetime.toSeconds();
    }

    void failPath(String path) {
        state.failingPaths.add(path);
    }

    int countRequests(String path) {
        return (int) state.requests.stream().filter(request -> request.path().equals(path)).count();
    }

    int maxHistoryInFlight() {
        return state.maxHistoryInFlight.get();
    }

    List<String> historyStartDates(String accountNo) {
        return state.requests.stream()
                .filter(request -> request.path().equals(HISTORY))
                .filter(request -> request.body().get("accountNo").asText().equals(accountNo))
                .map(request -> request.body().get("startDate").asText())
                .toList();
    }

    List<Push> pushes() {
        return state.requests.stream()
                .filter(request -> request.path().equals(FCM))
                .map(request -> request.body().get("message"))
                .map(message -> new Push(
                        message.get("token").asText(),
                        message.get("notification").get("title").asText(),
                        message.get("notification").get("body").asText()))
                .toList();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            State state = this.state;
            String prefix = "/" + state.epoch + "/";
            String fullPath = exchange.getRequestURI().getPath();
            if (!fullPath.startsWith(prefix)) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            String path = fullPath.substring(prefix.length() - 1);
            byte[] raw = exchange.getRequestBody().readAllBytes();
            // 토큰 발급 요청만 JSON이 아니라 폼 형식이다
            JsonNode body = path.equals(TOKEN) ? objectMapper.createObjectNode() : objectMapper.readTree(raw);
            state.requests.add(new Request(path, body));

            boolean history = path.equals(HISTORY);
            if (history) {
                state.maxHistoryInFlight.accumulateAndGet(state.historyInFlight.incrementAndGet(), Math::max);
            }
            Reply reply;
            try {
                sleep(state.delays.getOrDefault(path, Duration.ZERO));
                if (history) {
                    sleep(state.accountDelays.getOrDefault(body.get("accountNo").asText(), Duration.ZERO));
                }
                reply = reply(state, path, body);
            } finally {
                if (history) {
                    state.historyInFlight.decrementAndGet();
                }
            }

            byte[] response = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(reply.status(), response.length);
            exchange.getResponseBody().write(response);
        }
    }

    private Reply reply(State state, String path, JsonNode body) throws IOException {
        if (state.failingPaths.contains(path)) {
            // 구글 클라이언트는 500이면 간격을 두고 재시도하므로 토큰 발급은 400으로 실패시킨다
            return new Reply(path.equals(TOKEN) ? 400 : 500, "{}");
        }
        switch (path) {
            case HISTORY -> {
                String accountNo = body.get("accountNo").asText();
                if (state.failingAccounts.contains(accountNo)) {
                    return new Reply(500, "{}");
                }
                List<BankTransaction> list = state.transactions.getOrDefault(accountNo, List.of());
                return ok(Map.of("Header", Map.of("responseCode", "H0000"),
                        "REC", Map.of("totalCount", String.valueOf(list.size()), "list", list)));
            }
            case BALANCE -> {
                String accountNo = body.get("accountNo").asText();
                return ok(Map.of("REC", Map.of("accountBalance", state.balances.getOrDefault(accountNo, 0L))));
            }
            case HOLDER -> {
                return ok(Map.of("REC", Map.of("userName", HOLDER_NAME)));
            }
            case GPT -> {
                String prompt = body.get("messages").get(1).get("content").asText();
                if (prompt.contains("\"recommendedSlots\"")) {
                    // 계좌에 둘 슬롯 목록을 추천하는 요청. 우리 DB에 없는 이름도 섞어 답한다
                    return gptAnswer(Map.of("recommendedSlots", List.of(
                            Map.of("name", "식비", "initialBudget", 300_000),
                            Map.of("name", "없는슬롯", "initialBudget", 1_000))));
                }
                String slotName = state.recommendations.entrySet().stream()
                        .filter(entry -> prompt.contains("\"merchantName\" : " + entry.getKey() + ","))
                        .map(Map.Entry::getValue)
                        .findFirst()
                        .orElse(null);
                if (slotName == null) {
                    return new Reply(500, "{}");
                }
                return gptAnswer(Map.of("recommendedSlot", Map.of("name", slotName)));
            }
            case FCM -> {
                return ok(Map.of("name", "fake-message"));
            }
            case TOKEN -> {
                return ok(Map.of("access_token", "fake-token", "token_type", "Bearer",
                        "expires_in", state.tokenLifetimeSeconds));
            }
            default -> {
                return new Reply(404, "{}");
            }
        }
    }

    private Reply gptAnswer(Map<String, ?> answer) throws IOException {
        String content = objectMapper.writeValueAsString(answer);
        return ok(Map.of("choices", List.of(Map.of("message", Map.of("content", content)))));
    }

    private Reply ok(Map<String, ?> body) throws IOException {
        return new Reply(200, objectMapper.writeValueAsString(body));
    }

    private static void sleep(Duration delay) {
        if (delay.isZero()) {
            return;
        }
        try {
            Thread.sleep(delay);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
