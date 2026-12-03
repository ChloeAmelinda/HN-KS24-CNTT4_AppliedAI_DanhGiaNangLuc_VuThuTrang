package vn.rikkei.helpdesk.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import vn.rikkei.helpdesk.common.BusinessException;

/**
 * Client gọi API Chat Completions chuẩn OpenAI với timeout và xử lý lỗi an toàn.
 */
@Component
public class LlmClient {

    private static final Logger log = LoggerFactory.getLogger(LlmClient.class);

    private final LlmProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public LlmClient(LlmProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        int timeoutSec = Math.max(1, properties.getTimeoutSeconds());
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(timeoutSec))
                .build();
    }

    /**
     * Gửi cặp tin nhắn system/user tới {llm.base-url}/chat/completions và trả về choices[0].message.content.
     */
    public String chatCompletion(String systemPrompt, String userPrompt) {
        int timeoutSec = Math.max(1, properties.getTimeoutSeconds());
        String endpoint = normalizeBaseUrl(properties.getBaseUrl()) + "/chat/completions";
        String requestBody = serializePayload(systemPrompt, userPrompt);

        HttpRequest request;
        try {
            request = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(timeoutSec))
                    .header("Authorization", "Bearer " + safeApiKey())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(requestBody, StandardCharsets.UTF_8))
                    .build();
        } catch (IllegalArgumentException ex) {
            log.warn("Cấu hình llm.base-url không hợp lệ");
            throw unavailableException();
        }

        HttpResponse<String> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("Cuộc gọi LLM bị ngắt");
            throw unavailableException();
        } catch (IOException ex) {
            log.warn("Lỗi kết nối hoặc timeout khi gọi LLM: {}", ex.getClass().getSimpleName());
            throw unavailableException();
        }

        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            log.warn("Dịch vụ LLM trả mã HTTP {}", response.statusCode());
            throw unavailableException();
        }

        return extractContent(response.body());
    }

    private String serializePayload(String systemPrompt, String userPrompt) {
        try {
            Map<String, Object> payload = Map.of(
                    "model", properties.getModel(),
                    "messages", List.of(
                            Map.of("role", "system", "content", systemPrompt),
                            Map.of("role", "user", "content", userPrompt)),
                    "response_format", Map.of("type", "json_object"));
            return objectMapper.writeValueAsString(payload);
        } catch (Exception ex) {
            throw new BusinessException(HttpStatus.BAD_GATEWAY, "AI_BAD_OUTPUT",
                    "Không tạo được dữ liệu gửi tới mô hình AI");
        }
    }

    private String extractContent(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) {
            return "";
        }
        try {
            JsonNode root = objectMapper.readTree(responseBody);
            JsonNode choices = root.path("choices");
            if (!choices.isArray() || choices.isEmpty()) {
                return "";
            }
            JsonNode content = choices.get(0).path("message").path("content");
            return content.isTextual() ? content.asText() : "";
        } catch (Exception ex) {
            log.warn("Không đọc được cấu trúc choices từ phản hồi LLM");
            return "";
        }
    }

    private String normalizeBaseUrl(String baseUrl) {
        if (baseUrl == null) {
            return "";
        }
        return baseUrl.trim().replaceAll("/+$", "");
    }

    private String safeApiKey() {
        return properties.getApiKey() == null ? "" : properties.getApiKey().trim();
    }

    private BusinessException unavailableException() {
        return new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "AI_UNAVAILABLE",
                "Dịch vụ AI tạm thời không khả dụng");
    }
}

