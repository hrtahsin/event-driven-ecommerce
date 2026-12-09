package com.eventdriven.platform.order.orders;

import com.eventdriven.platform.order.catalog.CatalogClient;
import com.eventdriven.platform.order.catalog.ProductSnapshot;
import com.eventdriven.platform.order.config.JwtAuthenticatedUser;
import com.eventdriven.platform.order.domain.OrderEntity;
import com.eventdriven.platform.order.domain.OrderItemEntity;
import com.eventdriven.platform.order.domain.OrderRepository;
import com.eventdriven.platform.order.domain.OrderStatus;
import com.eventdriven.platform.order.orders.dto.CreateOrderItemRequest;
import com.eventdriven.platform.order.orders.dto.CreateOrderRequest;
import com.eventdriven.platform.order.orders.dto.OrderItemResponse;
import com.eventdriven.platform.order.orders.dto.OrderResponse;
import com.eventdriven.platform.order.orders.dto.PagedOrdersResponse;
import com.eventdriven.platform.order.outbox.OrderOutboxService;
import com.eventdriven.platform.order.support.IdempotencyConflictException;
import com.eventdriven.platform.order.support.InvalidOrderException;
import com.eventdriven.platform.order.support.ResourceNotFoundException;
import com.eventdriven.platform.order.support.UpstreamServiceException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

@Service
public class OrderService {

    private static final BigDecimal MAX_ORDER_AMOUNT = new BigDecimal("99999999999999999.99");

    private final OrderRepository orderRepository;
    private final CatalogClient catalogClient;
    private final OrderOutboxService orderOutboxService;
    private final CheckoutReceiptRepository checkoutReceipts;
    private final TransactionTemplate checkoutTransaction;

    public OrderService(OrderRepository orderRepository,
                        CatalogClient catalogClient,
                        OrderOutboxService orderOutboxService,
                        CheckoutReceiptRepository checkoutReceipts,
                        PlatformTransactionManager transactionManager) {
        this.orderRepository = orderRepository;
        this.catalogClient = catalogClient;
        this.orderOutboxService = orderOutboxService;
        this.checkoutReceipts = checkoutReceipts;
        this.checkoutTransaction = new TransactionTemplate(transactionManager);
        this.checkoutTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public OrderResponse createOrder(UUID customerId, CreateOrderRequest request,
                                     String idempotencyKey, String correlationId) {
        Map<UUID, Integer> quantities = validatedQuantities(request);
        String fingerprint = idempotencyKey == null ? null : fingerprint(quantities);
        if (idempotencyKey != null) {
            Optional<OrderResponse> replay = findReplay(customerId, idempotencyKey, fingerprint);
            if (replay.isPresent()) {
                return replay.get();
            }
        }

        OrderEntity order = prepareOrder(customerId, request);
        return checkoutTransaction.execute(transaction -> {
            OrderEntity savedOrder = orderRepository.save(order);
            OrderResponse response = toResponse(savedOrder);
            if (idempotencyKey != null) {
                orderRepository.flush();
                if (!checkoutReceipts.saveIfAbsent(idempotencyKey, fingerprint, response)) {
                    // The winning receipt committed while this transaction was inserting its candidate.
                    transaction.setRollbackOnly();
                    return findReplay(customerId, idempotencyKey, fingerprint)
                            .orElseThrow(() -> new IllegalStateException("Checkout receipt was not found after a conflict"));
                }
            }
            orderOutboxService.saveOrderCreated(savedOrder, correlationId);
            return response;
        });
    }

    private OrderEntity prepareOrder(UUID customerId, CreateOrderRequest request) {
        Map<UUID, ProductSnapshot> snapshots = new HashMap<>();
        List<ResolvedOrderItem> resolvedItems = request.items().stream()
                .map(item -> toOrderItem(item, snapshots.computeIfAbsent(item.productId(), catalogClient::getProduct)))
                .toList();
        String currency = resolveOrderCurrency(resolvedItems);

        OrderEntity order = new OrderEntity();
        order.setCustomerId(customerId);
        order.setCurrency(currency);
        order.setStatus(OrderStatus.CREATED);

        resolvedItems.stream()
                .map(ResolvedOrderItem::item)
                .forEach(order::addItem);
        order.recalculateTotal();

        if (order.getTotalAmount().compareTo(MAX_ORDER_AMOUNT) > 0) {
            throw new InvalidOrderException("Order total exceeds the supported amount");
        }
        return order;
    }

    private Map<UUID, Integer> validatedQuantities(CreateOrderRequest request) {
        Map<UUID, Integer> quantities = new TreeMap<>();
        for (CreateOrderItemRequest item : request.items()) {
            int total = quantities.merge(item.productId(), item.quantity(), Integer::sum);
            if (total > CreateOrderItemRequest.MAX_QUANTITY) {
                throw new InvalidOrderException("Order quantity exceeds " + CreateOrderItemRequest.MAX_QUANTITY
                        + " for product " + item.productId());
            }
        }
        return quantities;
    }

    private String fingerprint(Map<UUID, Integer> quantities) {
        StringBuilder canonicalBasket = new StringBuilder();
        quantities.forEach((productId, quantity) -> canonicalBasket.append(productId).append('=').append(quantity).append('\n'));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonicalBasket.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private Optional<OrderResponse> findReplay(UUID customerId, String idempotencyKey, String fingerprint) {
        return checkoutReceipts.find(customerId, idempotencyKey).map(receipt -> {
            if (!receipt.fingerprint().equals(fingerprint)) {
                throw new IdempotencyConflictException();
            }
            return receipt.response();
        });
    }

    @Transactional(readOnly = true)
    public OrderResponse getOrder(JwtAuthenticatedUser user, UUID orderId) {
        OrderEntity order = orderRepository.findWithItemsById(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("Order not found"));
        assertCanRead(user, order);
        return toResponse(order);
    }

    @Transactional(readOnly = true)
    public PagedOrdersResponse listCustomerOrders(UUID customerId, Pageable pageable) {
        Page<OrderEntity> page = orderRepository.findByCustomerIdOrderByCreatedAtDesc(customerId, pageable);
        return new PagedOrdersResponse(
                page.getContent().stream().map(this::toResponse).toList(),
                page.getNumber(),
                page.getSize(),
                page.getTotalElements(),
                page.getTotalPages()
        );
    }

    private ResolvedOrderItem toOrderItem(CreateOrderItemRequest request, ProductSnapshot product) {
        if (!product.active()) {
            throw new InvalidOrderException("Product is not active: " + product.id());
        }
        if (product.price().compareTo(MAX_ORDER_AMOUNT) > 0) {
            throw new UpstreamServiceException("Catalog returned a price outside the supported range");
        }

        BigDecimal unitPrice = money(product.price());
        BigDecimal lineTotal = unitPrice.multiply(BigDecimal.valueOf(request.quantity()));

        OrderItemEntity item = new OrderItemEntity();
        item.setProductId(product.id());
        item.setSku(normalizeSku(product.sku()));
        item.setProductName(normalizeProductName(product.name()));
        item.setQuantity(request.quantity());
        item.setUnitPrice(unitPrice);
        item.setLineTotal(money(lineTotal));
        return new ResolvedOrderItem(item, normalizeCurrency(product.currency()));
    }

    private OrderResponse toResponse(OrderEntity order) {
        return new OrderResponse(
                order.getId(),
                order.getCustomerId(),
                order.getStatus(),
                order.getTotalAmount(),
                order.getCurrency(),
                order.getItems().stream().map(this::toItemResponse).toList(),
                order.getCreatedAt(),
                order.getUpdatedAt()
        );
    }

    private OrderItemResponse toItemResponse(OrderItemEntity item) {
        return new OrderItemResponse(
                item.getId(),
                item.getProductId(),
                item.getSku(),
                item.getProductName(),
                item.getQuantity(),
                item.getUnitPrice(),
                item.getLineTotal()
        );
    }

    private BigDecimal money(BigDecimal amount) {
        return amount.setScale(2, RoundingMode.HALF_UP);
    }

    private String normalizeCurrency(String currency) {
        return currency.trim().toUpperCase(Locale.ROOT);
    }

    private String normalizeSku(String sku) {
        return sku.trim().toUpperCase(Locale.ROOT);
    }

    private String normalizeProductName(String productName) {
        return productName.trim();
    }

    private void assertCanRead(JwtAuthenticatedUser user, OrderEntity order) {
        if (user.hasRole("ADMIN") || order.getCustomerId().equals(user.userId())) {
            return;
        }
        throw new AccessDeniedException("Order does not belong to the authenticated user");
    }

    private String resolveOrderCurrency(List<ResolvedOrderItem> items) {
        String currency = items.getFirst().currency();
        boolean mixedCurrency = items.stream()
                .map(ResolvedOrderItem::currency)
                .anyMatch(itemCurrency -> !itemCurrency.equals(currency));
        if (mixedCurrency) {
            throw new InvalidOrderException("Order items must use the same currency");
        }
        return currency;
    }

    private record ResolvedOrderItem(OrderItemEntity item, String currency) {
    }
}
