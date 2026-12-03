package vn.rikkei.helpdesk;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import vn.rikkei.helpdesk.ai.LlmProperties;
import vn.rikkei.helpdesk.ticket.TicketRepository;

@SpringBootTest
@AutoConfigureMockMvc
class AiTriageTest {

    private static final String TEST_API_KEY = "test-secret-key-123";

    private static HttpServer server;
    private static String baseUrl;
    private static final AtomicInteger callCount = new AtomicInteger();
    private static final List<CapturedRequest> capturedRequests = new CopyOnWriteArrayList<>();
    private static final Queue<MockLlmReply> plannedReplies = new ConcurrentLinkedQueue<>();

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private TicketRepository ticketRepository;

    @Autowired
    private LlmProperties llmProperties;

    record CapturedRequest(String authHeader, String contentType, String body) {
    }

    record MockLlmReply(int statusCode, String rawBody, long delayMillis) {
    }

    @BeforeAll
    static void startMockLlmServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", AiTriageTest::handleChatCompletions);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    @AfterAll
    static void stopMockLlmServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @DynamicPropertySource
    static void registerLlmProperties(DynamicPropertyRegistry registry) {
        registry.add("llm.base-url", () -> baseUrl);
        registry.add("llm.api-key", () -> TEST_API_KEY);
        registry.add("llm.model", () -> "gemini-2.5-flash");
        registry.add("llm.timeout-seconds", () -> "1");
    }

    @BeforeEach
    void resetMockState() {
        callCount.set(0);
        capturedRequests.clear();
        plannedReplies.clear();
        llmProperties.setBaseUrl(baseUrl);
    }

    private static void handleChatCompletions(HttpExchange exchange) throws IOException {
        callCount.incrementAndGet();
        String auth = exchange.getRequestHeaders().getFirst("Authorization");
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        capturedRequests.add(new CapturedRequest(auth, contentType, reqBody));

        MockLlmReply reply = plannedReplies.poll();
        if (reply == null) {
            reply = new MockLlmReply(500, "{\"error\":\"no mock\"}", 0);
        }
        if (reply.delayMillis() > 0) {
            try {
                Thread.sleep(reply.delayMillis());
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        byte[] bytes = reply.rawBody().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json; charset=UTF-8");
        try {
            exchange.sendResponseHeaders(reply.statusCode(), bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        } catch (IOException ignored) {
            // Client đã đóng kết nối do timeout
        }
    }

    private String openAiContentJson(String content) throws Exception {
        return objectMapper.writeValueAsString(Map.of(
                "choices", List.of(Map.of("message", Map.of("content", content)))));
    }

    @Test
    void validation_saiDauVaoTra400VaKhongGoiLlm() throws Exception {
        mvc.perform(post("/api/ai/triage")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subject\": \"  \", \"body\": \"Nội dung hợp lệ\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.error").value("VALIDATION_FAILED"));

        String tooLongSubject = "a".repeat(201);
        mvc.perform(post("/api/ai/triage")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("subject", tooLongSubject, "body", "Hợp lệ"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_FAILED"));

        String tooLongBody = "b".repeat(4001);
        mvc.perform(post("/api/ai/triage")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("subject", "Hợp lệ", "body", tooLongBody))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_FAILED"));

        assertEquals(0, callCount.get());
    }

    @Test
    void triage_thanhCongKiemTraPromptHeaderVaKhongLuuDb() throws Exception {
        long ticketCountBefore = ticketRepository.count();

        String modelContent = """
                {
                  "category": "BILLING",
                  "priority": "URGENT",
                  "articleIds": [3],
                  "replyDraft": "Chào anh/chị, bộ phận thanh toán sẽ kiểm tra và hoàn tiền trong 3-5 ngày."
                }
                """;
        plannedReplies.add(new MockLlmReply(200, openAiContentJson(modelContent), 0));

        String userSubject = "Bị trừ tiền 2 lần";
        String userBody = "Đơn #A12 bị trừ tiền hai lần qua thẻ.";

        mvc.perform(post("/api/ai/triage")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("subject", userSubject, "body", userBody))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.category").value("BILLING"))
                .andExpect(jsonPath("$.priority").value("URGENT"))
                .andExpect(jsonPath("$.articles", hasSize(1)))
                .andExpect(jsonPath("$.articles[0].id").value(3))
                .andExpect(jsonPath("$.articles[0].title").value("Hoàn tiền khi bị trừ tiền hai lần"))
                .andExpect(jsonPath("$.replyDraft")
                        .value("Chào anh/chị, bộ phận thanh toán sẽ kiểm tra và hoàn tiền trong 3-5 ngày."))
                .andExpect(jsonPath("$.needsReview").value(false))
                .andExpect(jsonPath("$.model").value("gemini-2.5-flash"));

        assertEquals(1, callCount.get());
        assertEquals(ticketCountBefore, ticketRepository.count());

        CapturedRequest sent = capturedRequests.get(0);
        assertEquals("Bearer " + TEST_API_KEY, sent.authHeader());
        assertTrue(sent.contentType().startsWith("application/json"));

        JsonNode reqJson = objectMapper.readTree(sent.body());
        assertEquals("gemini-2.5-flash", reqJson.get("model").asText());
        assertEquals("json_object", reqJson.path("response_format").path("type").asText());
        assertEquals(2, reqJson.get("messages").size());

        String systemMsg = reqJson.get("messages").get(0).get("content").asText();
        String userMsg = reqJson.get("messages").get(1).get("content").asText();
        assertEquals("system", reqJson.get("messages").get(0).get("role").asText());
        assertEquals("user", reqJson.get("messages").get(1).get("role").asText());

        // Danh sách bài viết nằm trong system prompt; nội dung người dùng chỉ nằm trong user message
        assertTrue(systemMsg.contains("Hoàn tiền khi bị trừ tiền hai lần"));
        assertFalse(systemMsg.contains(userSubject));
        assertFalse(systemMsg.contains(userBody));
        assertTrue(userMsg.contains(userSubject));
        assertTrue(userMsg.contains(userBody));
    }

    @Test
    void triage_locDuLieuBiaIdTrungLapVaCatReplyDraft() throws Exception {
        String longDraft = "  " + "x".repeat(1200) + "  ";
        String modelContent = objectMapper.writeValueAsString(Map.of(
                "category", "billing",
                "priority", "CRITICAL",
                "articleIds", List.of(999, 3, 3, 1, 2, 4),
                "replyDraft", longDraft));
        plannedReplies.add(new MockLlmReply(200, openAiContentJson(modelContent), 0));

        String resBody = mvc.perform(post("/api/ai/triage")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subject\": \"Hoàn tiền\", \"body\": \"Kiểm tra giúp đơn bị trừ tiền\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.category").value("BILLING"))
                .andExpect(jsonPath("$.priority").value(nullValue()))
                .andExpect(jsonPath("$.needsReview").value(true))
                .andExpect(jsonPath("$.articles", hasSize(3)))
                .andExpect(jsonPath("$.articles[0].id").value(3))
                .andExpect(jsonPath("$.articles[0].title").value("Hoàn tiền khi bị trừ tiền hai lần"))
                .andExpect(jsonPath("$.articles[1].id").value(1))
                .andExpect(jsonPath("$.articles[2].id").value(2))
                .andReturn().getResponse().getContentAsString();

        String returnedDraft = objectMapper.readTree(resBody).get("replyDraft").asText();
        assertEquals(1000, returnedDraft.length());

        // Trường hợp thiếu category & replyDraft -> category=null, needsReview=true, replyDraft=""
        plannedReplies.add(new MockLlmReply(200,
                openAiContentJson("{\"priority\": \"low\", \"articleIds\": []}"), 0));
        mvc.perform(post("/api/ai/triage")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subject\": \"Hỏi thông tin\", \"body\": \"Cho mình hỏi thêm\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.category").value(nullValue()))
                .andExpect(jsonPath("$.priority").value("LOW"))
                .andExpect(jsonPath("$.needsReview").value(true))
                .andExpect(jsonPath("$.replyDraft").value(""));
    }

    @Test
    void triage_docDuocJsonBocTrongMarkdownVaChuThua() throws Exception {
        String markdownWrapped = """
                Dưới đây là kết quả phân loại yêu cầu:
                ```json
                {
                  "category": "technical",
                  "priority": "high",
                  "articleIds": [4],
                  "replyDraft": "  Vui lòng cập nhật app ở mục {Cài đặt}.  "
                }
                ```
                Chúc một ngày tốt lành!
                """;
        plannedReplies.add(new MockLlmReply(200, openAiContentJson(markdownWrapped), 0));

        mvc.perform(post("/api/ai/triage")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subject\": \"App treo\", \"body\": \"Mở ứng dụng là bị thoát\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.category").value("TECHNICAL"))
                .andExpect(jsonPath("$.priority").value("HIGH"))
                .andExpect(jsonPath("$.articles", hasSize(1)))
                .andExpect(jsonPath("$.articles[0].id").value(4))
                .andExpect(jsonPath("$.replyDraft").value("Vui lòng cập nhật app ở mục {Cài đặt}."))
                .andExpect(jsonPath("$.needsReview").value(false));

        assertEquals(1, callCount.get());
    }

    @Test
    void triage_saiJsonThuLaiMotLanVaTra502NeuLanHaiVanHong() throws Exception {
        // Lần 1 hỏng, lần 2 hợp lệ -> thành công với 2 lần gọi
        plannedReplies.add(new MockLlmReply(200, openAiContentJson("Đây không phải JSON"), 0));
        plannedReplies.add(new MockLlmReply(200,
                openAiContentJson("{\"category\":\"ACCOUNT\",\"priority\":\"MEDIUM\",\"articleIds\":[1],\"replyDraft\":\"OK\"}"),
                0));

        mvc.perform(post("/api/ai/triage")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subject\": \"Quên mật khẩu\", \"body\": \"Không đăng nhập được\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.category").value("ACCOUNT"))
                .andExpect(jsonPath("$.priority").value("MEDIUM"));
        assertEquals(2, callCount.get());

        // Cả 2 lần đều hỏng -> 502 AI_BAD_OUTPUT, không lộ API key hay stack trace
        callCount.set(0);
        plannedReplies.add(new MockLlmReply(200, openAiContentJson("{hỏng json"), 0));
        plannedReplies.add(new MockLlmReply(200, openAiContentJson("{\"unrelated\": 123}"), 0));

        mvc.perform(post("/api/ai/triage")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subject\": \"Quên mật khẩu\", \"body\": \"Không đăng nhập được\"}"))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.status").value(502))
                .andExpect(jsonPath("$.error").value("AI_BAD_OUTPUT"))
                .andExpect(content().string(not(containsString(TEST_API_KEY))))
                .andExpect(content().string(not(containsString("Exception"))));
        assertEquals(2, callCount.get());
    }

    @Test
    void triage_llmLoiHttpTimeoutHoacMatKetNoiTra503KhongLoKhoa() throws Exception {
        // 1. LLM trả 500 -> 503 AI_UNAVAILABLE
        plannedReplies.add(new MockLlmReply(500, "{\"error\":\"internal\"}", 0));
        mvc.perform(post("/api/ai/triage")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subject\": \"Lỗi\", \"body\": \"Không vào được\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(jsonPath("$.error").value("AI_UNAVAILABLE"))
                .andExpect(content().string(not(containsString(TEST_API_KEY))))
                .andExpect(content().string(not(containsString("Exception"))));
        assertEquals(1, callCount.get());

        // 2. LLM treo quá llm.timeout-seconds (1s) -> 503 AI_UNAVAILABLE kịp thời
        callCount.set(0);
        plannedReplies.add(new MockLlmReply(200,
                openAiContentJson("{\"category\":\"ACCOUNT\",\"priority\":\"LOW\",\"articleIds\":[],\"replyDraft\":\"\"}"),
                2500));
        long startMs = System.currentTimeMillis();
        mvc.perform(post("/api/ai/triage")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subject\": \"Chậm\", \"body\": \"Kiểm tra timeout\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(jsonPath("$.error").value("AI_UNAVAILABLE"));
        long elapsedMs = System.currentTimeMillis() - startMs;
        assertTrue(elapsedMs < 2300, "Phải ngắt timeout kịp thời nhưng mất " + elapsedMs + "ms");

        // 3. Không kết nối được tới cổng đóng -> 503 AI_UNAVAILABLE
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        llmProperties.setBaseUrl("http://127.0.0.1:" + closedPort + "/v1");
        mvc.perform(post("/api/ai/triage")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subject\": \"Mất kết nối\", \"body\": \"Cổng đóng\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(jsonPath("$.error").value("AI_UNAVAILABLE"));
    }
}

