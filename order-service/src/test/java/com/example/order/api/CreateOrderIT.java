package com.example.order.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.order.TestcontainersConfiguration;
import com.jayway.jsonpath.JsonPath;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

// Relay off: these tests check rows before anything publishes them.
@SpringBootTest(properties = "outbox.relay.enabled=false")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class CreateOrderIT {

    private static final String PRODUCT_ID = "11111111-1111-1111-1111-111111111111";

    @Autowired
    MockMvc mockMvc;

    @Autowired
    JdbcTemplate jdbc;

    @BeforeEach
    void cleanTables() {
        jdbc.execute("TRUNCATE orders, outbox");
    }

    @Test
    void postCreatesOneOrderAndOneUnpublishedOutboxRow() throws Exception {
        String orderId = createOrder(PRODUCT_ID, 2);

        assertThat(count("orders")).isEqualTo(1);
        assertThat(count("outbox")).isEqualTo(1);

        Map<String, Object> outbox = jdbc.queryForMap("""
                SELECT aggregate_type, aggregate_id, event_type, topic, published_at, attempts,
                       jsonb_typeof(payload) AS payload_type,
                       payload ->> 'orderId'  AS payload_order_id,
                       payload ->> 'quantity' AS payload_quantity
                FROM outbox""");
        assertThat(outbox)
                .containsEntry("aggregate_type", "Order")
                .containsEntry("aggregate_id", orderId)
                .containsEntry("event_type", "OrderCreated")
                .containsEntry("topic", "order-events")
                .containsEntry("published_at", null)
                .containsEntry("attempts", 0)
                // Stored as a JSON object, not as a quoted JSON string.
                .containsEntry("payload_type", "object")
                .containsEntry("payload_order_id", orderId)
                .containsEntry("payload_quantity", "2");
    }

    @Test
    void getReturnsTheSavedOrder() throws Exception {
        String orderId = createOrder(PRODUCT_ID, 3);

        mockMvc.perform(get("/orders/{id}", orderId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(orderId))
                .andExpect(jsonPath("$.productId").value(PRODUCT_ID))
                .andExpect(jsonPath("$.quantity").value(3))
                .andExpect(jsonPath("$.status").value("CREATED"));
    }

    @Test
    void getUnknownOrderReturns404() throws Exception {
        mockMvc.perform(get("/orders/{id}", UUID.randomUUID()))
                .andExpect(status().isNotFound());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"quantity\":2}",
            "{\"productId\":null,\"quantity\":2}",
            "{\"productId\":\"" + PRODUCT_ID + "\"}",
            "{\"productId\":\"" + PRODUCT_ID + "\",\"quantity\":0}",
            "{\"productId\":\"" + PRODUCT_ID + "\",\"quantity\":-1}",
            "{\"productId\":\"not-a-uuid\",\"quantity\":1}",
            "not json"
    })
    void invalidRequestReturns400AndWritesNothing(String body) throws Exception {
        mockMvc.perform(post("/orders").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest());

        assertThat(count("orders")).isZero();
        assertThat(count("outbox")).isZero();
    }

    private String createOrder(String productId, int quantity) throws Exception {
        String response = mockMvc.perform(post("/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"productId\":\"%s\",\"quantity\":%d}".formatted(productId, quantity)))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", org.hamcrest.Matchers.startsWith("/orders/")))
                .andExpect(jsonPath("$.status").value("CREATED"))
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(response, "$.id");
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }
}
