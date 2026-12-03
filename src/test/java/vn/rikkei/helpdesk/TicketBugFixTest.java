package vn.rikkei.helpdesk;

import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class TicketBugFixTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void b1_danhSachTicketPhaiSapXepMoiNhatLenDau() throws Exception {
        // data.sql có 4 ticket với created_at lần lượt: id=4 (-2h), id=2 (-6h), id=1 (-30h), id=3 (-80h)
        mvc.perform(get("/api/tickets"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content", hasSize(4)))
                .andExpect(jsonPath("$.content[0].id").value(4))
                .andExpect(jsonPath("$.content[1].id").value(2))
                .andExpect(jsonPath("$.content[2].id").value(1))
                .andExpect(jsonPath("$.content[3].id").value(3));

        // Tạo thêm ticket mới, ticket vừa tạo phải đứng đầu danh sách
        String payload = """
                {
                  "customerEmail": "new.user@example.com",
                  "subject": "Yêu cầu mới nhất",
                  "body": "Kiểm tra thứ tự mới nhất lên đầu",
                  "priority": "HIGH"
                }
                """;
        MvcResult created = mvc.perform(post("/api/tickets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isCreated())
                .andReturn();

        long newId = objectMapper.readTree(created.getResponse().getContentAsString()).get("id").asLong();

        mvc.perform(get("/api/tickets"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].id").value(newId));
    }

    @Test
    void b2_khongDuocDongTrucTiepTicketDangOpenSangClosed() throws Exception {
        // Ticket id=1 đang ở trạng thái OPEN trong data.sql
        mvc.perform(patch("/api/tickets/1/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"CLOSED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.error").value("INVALID_TRANSITION"));
    }

    @Test
    void b3_chuyenSangResolvedPhaiGanResolvedAt() throws Exception {
        // Ticket id=2 đang ở trạng thái IN_PROGRESS và resolvedAt=null trong data.sql
        mvc.perform(patch("/api/tickets/2/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"RESOLVED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RESOLVED"))
                .andExpect(jsonPath("$.resolvedAt").isNotEmpty());
    }

    @Test
    void luongChuyenTrangThaiDayDuVaLocKhongBiHong() throws Exception {
        // 1. Tạo mới -> OPEN
        String createPayload = """
                {
                  "customerEmail": "Flow@Example.COM",
                  "subject": "Lỗi thanh toán",
                  "body": "Không nhận được hoá đơn"
                }
                """;
        MvcResult createRes = mvc.perform(post("/api/tickets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createPayload))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.customerEmail").value("flow@example.com"))
                .andExpect(jsonPath("$.priority").value("MEDIUM"))
                .andExpect(jsonPath("$.status").value("OPEN"))
                .andExpect(jsonPath("$.resolvedAt").value(nullValue()))
                .andReturn();
        long id = objectMapper.readTree(createRes.getResponse().getContentAsString()).get("id").asLong();

        // 2. OPEN -> IN_PROGRESS
        mvc.perform(patch("/api/tickets/" + id + "/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"IN_PROGRESS\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("IN_PROGRESS"))
                .andExpect(jsonPath("$.resolvedAt").value(nullValue()));

        // 3. IN_PROGRESS -> RESOLVED (phải có resolvedAt)
        mvc.perform(patch("/api/tickets/" + id + "/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"RESOLVED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RESOLVED"))
                .andExpect(jsonPath("$.resolvedAt").isNotEmpty());

        // 4. RESOLVED -> IN_PROGRESS (mở lại phải xoá resolvedAt)
        mvc.perform(patch("/api/tickets/" + id + "/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"IN_PROGRESS\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("IN_PROGRESS"))
                .andExpect(jsonPath("$.resolvedAt").value(nullValue()));

        // 5. IN_PROGRESS -> RESOLVED -> CLOSED (giữ nguyên resolvedAt đã có khi RESOLVED)
        MvcResult secondResolvedRes = mvc.perform(patch("/api/tickets/" + id + "/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"RESOLVED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resolvedAt").isNotEmpty())
                .andReturn();
        String secondResolvedAt = objectMapper.readTree(secondResolvedRes.getResponse().getContentAsString())
                .get("resolvedAt").asText();

        mvc.perform(patch("/api/tickets/" + id + "/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"CLOSED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"))
                .andExpect(jsonPath("$.resolvedAt").value(secondResolvedAt));

        // 6. CLOSED không được chuyển sang trạng thái khác
        mvc.perform(patch("/api/tickets/" + id + "/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"IN_PROGRESS\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("INVALID_TRANSITION"));

        // 7. Kiểm tra lọc theo status và articles vẫn hoạt động bình thường
        MvcResult openList = mvc.perform(get("/api/tickets").param("status", "OPEN"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements", greaterThanOrEqualTo(1)))
                .andReturn();
        JsonNode content = objectMapper.readTree(openList.getResponse().getContentAsString()).get("content");
        for (JsonNode item : content) {
            if (!"OPEN".equals(item.get("status").asText())) {
                throw new AssertionError("Expected OPEN status, got " + item.get("status").asText());
            }
        }

        mvc.perform(get("/api/articles").param("category", "ACCOUNT"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)));
    }
}
