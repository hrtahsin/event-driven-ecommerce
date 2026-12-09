package com.eventdriven.platform.order.orders;

import com.eventdriven.platform.common.events.TopicNames;
import com.eventdriven.platform.order.catalog.CatalogClient;
import com.eventdriven.platform.order.catalog.ProductSnapshot;
import com.eventdriven.platform.order.domain.OrderEntity;
import com.eventdriven.platform.order.outbox.OutboxEventEntity;
import com.eventdriven.platform.order.outbox.OutboxEventRepository;
import com.eventdriven.platform.order.outbox.OutboxEventStatus;
import com.eventdriven.platform.order.outbox.OrderOutboxService;
import com.eventdriven.platform.order.orders.dto.CreateOrderRequest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.crypto.SecretKey;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Testcontainers
@SpringBootTest(properties = "app.outbox.publisher.enabled=false")
@AutoConfigureMockMvc
class OrderServiceIntegrationTest {

    private static final String JWT_SECRET = "change-me-phase-2-shared-jwt-secret-1234567890";
    private static final String JWT_ISSUER = "identity-service";

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("order_db")
            .withUsername("platform")
            .withPassword("platform");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private CatalogClient catalogClient;

    @Autowired
    private OutboxEventRepository outboxEventRepository;

    @Autowired
    private JdbcClient jdbcClient;

    @SpyBean
    private OrderOutboxService orderOutboxService;

    @Test
    void shouldCreateReadAndListCustomerOrder() throws Exception {
        UUID customerId = UUID.randomUUID();
        UUID productId = UUID.randomUUID();
        String token = customerToken(customerId);
        when(catalogClient.getProduct(productId)).thenReturn(new ProductSnapshot(
                productId,
                "CAM-1001",
                "Camera Kit",
                new BigDecimal("799.99"),
                "USD",
                true
        ));

        String responseBody = mockMvc.perform(post("/orders")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new CreateOrderPayload(
                                List.of(new CreateOrderItemPayload(
                                        productId,
                                        2
                                ))
                        ))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.customerId").value(customerId.toString()))
                .andExpect(jsonPath("$.status").value("CREATED"))
                .andExpect(jsonPath("$.currency").value("USD"))
                .andExpect(jsonPath("$.totalAmount").value(1599.98))
                .andExpect(jsonPath("$.items[0].sku").value("CAM-1001"))
                .andExpect(jsonPath("$.items[0].lineTotal").value(1599.98))
                .andReturn()
                .getResponse()
                .getContentAsString();

        JsonNode order = objectMapper.readTree(responseBody);
        String orderId = order.get("id").asText();
        List<OutboxEventEntity> outboxEvents = outboxEventRepository.findByAggregateIdAndEventType(
                orderId,
                TopicNames.ORDER_CREATED
        );
        assertEquals(1, outboxEvents.size());
        assertEquals(OutboxEventStatus.PENDING, outboxEvents.getFirst().getStatus());
        assertEquals(orderId, outboxEvents.getFirst().getPayload().at("/payload/orderId").asText());

        mockMvc.perform(get("/orders/{orderId}", orderId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(orderId))
                .andExpect(jsonPath("$.totalAmount").value(1599.98));

        mockMvc.perform(get("/orders/mine")
                        .header("Authorization", "Bearer " + token)
                        .param("page", "0")
                        .param("size", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.items[0].id").value(orderId));
    }

    @Test
    void shouldRejectInactiveCatalogProduct() throws Exception {
        UUID productId = UUID.randomUUID();
        when(catalogClient.getProduct(productId)).thenReturn(new ProductSnapshot(
                productId,
                "ARCHIVED-1",
                "Archived Product",
                new BigDecimal("10.00"),
                "USD",
                false
        ));

        mockMvc.perform(post("/orders")
                        .header("Authorization", "Bearer " + customerToken(UUID.randomUUID()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new CreateOrderPayload(
                                List.of(new CreateOrderItemPayload(productId, 1))
                        ))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Product is not active: " + productId));
    }

    @Test
    void shouldRejectInvalidOrderPayload() throws Exception {
        mockMvc.perform(post("/orders")
                        .header("Authorization", "Bearer " + customerToken(UUID.randomUUID()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Validation failed"))
                .andExpect(jsonPath("$.details").isArray());
    }

    @Test
    void shouldReturnNotFoundForUnknownOrder() throws Exception {
        mockMvc.perform(get("/orders/{orderId}", UUID.randomUUID())
                        .header("Authorization", "Bearer " + customerToken(UUID.randomUUID())))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("Order not found"));
    }

    @Test
    void shouldRejectOrderEndpointsWithoutToken() throws Exception {
        mockMvc.perform(get("/orders/mine"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void replaysOriginalCheckoutForEquivalentBasketWithoutLookingUpCatalogAgain() throws Exception {
        UUID customerId = UUID.randomUUID();
        UUID camera = UUID.randomUUID();
        UUID lens = UUID.randomUUID();
        when(catalogClient.getProduct(camera)).thenReturn(product(camera));
        when(catalogClient.getProduct(lens)).thenReturn(product(lens));

        MvcResult first = checkout(customerId, "basket-a", "checkout-first",
                new CreateOrderItemPayload(camera, 1), new CreateOrderItemPayload(lens, 2),
                new CreateOrderItemPayload(camera, 2))
                .andExpect(status().isCreated())
                .andExpect(header().string("X-Correlation-Id", "checkout-first"))
                .andReturn();
        String orderId = orderId(first);
        assertEquals("/orders/" + orderId, first.getResponse().getHeader("Location"));

        jdbcClient.sql("UPDATE orders SET updated_at = updated_at + INTERVAL '1 minute' WHERE id = :orderId")
                .param("orderId", UUID.fromString(orderId)).update();

        checkout(customerId, "basket-a", "checkout-retry",
                new CreateOrderItemPayload(lens, 2), new CreateOrderItemPayload(camera, 3))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", "/orders/" + orderId))
                .andExpect(header().string("X-Correlation-Id", "checkout-retry"))
                .andExpect(content().json(first.getResponse().getContentAsString(), true));

        verify(catalogClient).getProduct(camera);
        verify(catalogClient).getProduct(lens);
        assertCheckoutWrites(customerId, 1);
        OutboxEventEntity event = outboxEventRepository.findByAggregateIdAndEventType(orderId, TopicNames.ORDER_CREATED)
                .getFirst();
        assertEquals("checkout-first", event.getPayload().get("correlationId").asText());
    }

    @Test
    void rejectsKeyReuseForDifferentBasket() throws Exception {
        UUID customerId = UUID.randomUUID();
        UUID productId = UUID.randomUUID();
        when(catalogClient.getProduct(productId)).thenReturn(product(productId));

        checkout(customerId, "shared-key", "checkout-first", new CreateOrderItemPayload(productId, 1))
                .andExpect(status().isCreated());
        checkout(customerId, "shared-key", "checkout-conflict", new CreateOrderItemPayload(productId, 2))
                .andExpect(status().isConflict())
                .andExpect(header().string("X-Correlation-Id", "checkout-conflict"))
                .andExpect(jsonPath("$.correlationId").value("checkout-conflict"));

        verify(catalogClient).getProduct(productId);
        assertCheckoutWrites(customerId, 1);
    }

    @Test
    void scopesKeysToTheAuthenticatedCustomer() throws Exception {
        UUID firstCustomer = UUID.randomUUID();
        UUID secondCustomer = UUID.randomUUID();
        UUID productId = UUID.randomUUID();
        when(catalogClient.getProduct(productId)).thenReturn(product(productId));

        MvcResult first = checkout(firstCustomer, "customer-key", "checkout-a", new CreateOrderItemPayload(productId, 1))
                .andExpect(status().isCreated())
                .andReturn();
        MvcResult second = checkout(secondCustomer, "customer-key", "checkout-b", new CreateOrderItemPayload(productId, 2))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.customerId").value(secondCustomer.toString()))
                .andReturn();

        assertNotEquals(orderId(first), orderId(second));
        assertCheckoutWrites(firstCustomer, 1);
        assertCheckoutWrites(secondCustomer, 1);
    }

    @Test
    void commitsOneOrderAndEventForConcurrentRetries() throws Exception {
        UUID customerId = UUID.randomUUID();
        UUID productId = UUID.randomUUID();
        CyclicBarrier bothRequestsAreResolvingCatalog = new CyclicBarrier(2);
        when(catalogClient.getProduct(productId)).thenAnswer(invocation -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            bothRequestsAreResolvingCatalog.await(10, TimeUnit.SECONDS);
            return product(productId);
        });

        CreateOrderItemPayload item = new CreateOrderItemPayload(productId, 2);
        try (var requests = Executors.newFixedThreadPool(2)) {
            var first = requests.submit(() -> checkout(customerId, "racing-key", "race-a", item)
                    .andExpect(status().isCreated()).andReturn());
            var second = requests.submit(() -> checkout(customerId, "racing-key", "race-b", item)
                    .andExpect(status().isCreated()).andReturn());

            assertEquals(orderId(first.get(20, TimeUnit.SECONDS)), orderId(second.get(20, TimeUnit.SECONDS)));
        }

        assertCheckoutWrites(customerId, 1);
    }

    @Test
    void rollsBackOrderAndReceiptWhenOutboxPersistenceFails() throws Exception {
        UUID customerId = UUID.randomUUID();
        UUID productId = UUID.randomUUID();
        when(catalogClient.getProduct(productId)).thenReturn(product(productId));
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw new IllegalStateException("Simulated outbox failure");
        }).doCallRealMethod().when(orderOutboxService).saveOrderCreated(any(OrderEntity.class), eq("checkout-recovery"));

        CreateOrderItemPayload item = new CreateOrderItemPayload(productId, 1);
        checkout(customerId, "retry-after-rollback", "checkout-recovery", item)
                .andExpect(status().isInternalServerError());
        assertCheckoutWrites(customerId, 0);

        checkout(customerId, "retry-after-rollback", "checkout-recovery", item)
                .andExpect(status().isCreated());
        assertCheckoutWrites(customerId, 1);
    }

    @Test
    void rejectsInvalidBasketsBeforeCallingCatalog() throws Exception {
        UUID customerId = UUID.randomUUID();
        UUID productId = UUID.randomUUID();
        String token = customerToken(customerId);
        CreateOrderPayload oversized = new CreateOrderPayload(Collections.nCopies(
                CreateOrderRequest.MAX_LINES + 1, new CreateOrderItemPayload(productId, 1)));
        CreateOrderPayload aggregateOverflow = new CreateOrderPayload(List.of(
                new CreateOrderItemPayload(productId, 1000), new CreateOrderItemPayload(productId, 1)));
        List<String> invalidBodies = List.of(
                "{\"items\":[null]}",
                "{\"items\":[{\"productId\":\"%s\",\"quantity\":1.5}]}".formatted(productId),
                "{\"items\":[{\"productId\":\"%s\",\"quantity\":1001}]}".formatted(productId),
                objectMapper.writeValueAsString(oversized),
                objectMapper.writeValueAsString(aggregateOverflow));

        for (String body : invalidBodies) {
            mockMvc.perform(post("/orders").header("Authorization", "Bearer " + token)
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest());
        }
        checkout(customerId, "invalid key", "checkout-invalid", new CreateOrderItemPayload(productId, 1))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(catalogClient);
        assertCheckoutWrites(customerId, 0);
    }

    @Test
    void rejectsAValidUnitPriceWhenCheckoutTotalExceedsDatabasePrecision() throws Exception {
        UUID customerId = UUID.randomUUID();
        UUID productId = UUID.randomUUID();
        when(catalogClient.getProduct(productId)).thenReturn(new ProductSnapshot(
                productId, "CAT-001", "Catalog item", new BigDecimal("99999999999999999.99"), "USD", true));

        checkout(customerId, "large-total", "checkout-invalid", new CreateOrderItemPayload(productId, 2))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Order total exceeds the supported amount"));
        assertCheckoutWrites(customerId, 0);
    }

    private ResultActions checkout(UUID customerId, String key, String correlationId, CreateOrderItemPayload... items)
            throws Exception {
        return mockMvc.perform(post("/orders")
                .header("Authorization", "Bearer " + customerToken(customerId))
                .header("Idempotency-Key", key)
                .header("X-Correlation-Id", correlationId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new CreateOrderPayload(List.of(items)))));
    }

    private String orderId(MvcResult response) throws Exception {
        return objectMapper.readTree(response.getResponse().getContentAsString()).get("id").asText();
    }

    private void assertCheckoutWrites(UUID customerId, long expectedCount) {
        long orders = jdbcClient.sql("SELECT count(*) FROM orders WHERE customer_id = :customerId")
                .param("customerId", customerId).query(Long.class).single();
        long receipts = jdbcClient.sql("SELECT count(*) FROM checkout_receipts WHERE customer_id = :customerId")
                .param("customerId", customerId).query(Long.class).single();
        long events = jdbcClient.sql("""
                        SELECT count(*) FROM outbox_events
                        WHERE event_type = :eventType AND payload #>> '{payload,customerId}' = :customerId
                        """)
                .param("eventType", TopicNames.ORDER_CREATED)
                .param("customerId", customerId.toString()).query(Long.class).single();
        assertEquals(expectedCount, orders, "orders");
        assertEquals(expectedCount, receipts, "checkout receipts");
        assertEquals(expectedCount, events, "outbox events");
    }

    private ProductSnapshot product(UUID productId) {
        return new ProductSnapshot(productId, "CAT-001", "Catalog item", new BigDecimal("12.00"), "USD", true);
    }

    private String customerToken(UUID userId) {
        Instant now = Instant.now();
        SecretKey signingKey = Keys.hmacShaKeyFor(JWT_SECRET.getBytes(StandardCharsets.UTF_8));
        return Jwts.builder()
                .subject("customer@example.com")
                .issuer(JWT_ISSUER)
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(3600)))
                .claim("uid", userId.toString())
                .claim("roles", List.of("CUSTOMER"))
                .signWith(signingKey, Jwts.SIG.HS256)
                .compact();
    }

    private record CreateOrderPayload(
            List<CreateOrderItemPayload> items
    ) {
    }

    private record CreateOrderItemPayload(
            UUID productId,
            Integer quantity
    ) {
    }
}
