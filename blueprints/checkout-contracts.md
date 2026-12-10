# Checkout API and event contracts

## Order API

Use the Gateway with an access token issued by Identity.

| Endpoint | Access and result |
| --- | --- |
| `POST /orders` | Authenticated user. Creates an order owned by that user and returns `201 Created`, a `Location` of `/orders/{orderId}`, and the order snapshot in state `CREATED`. |
| `GET /orders/{orderId}` | Order owner or admin. Returns the current state and the stored item and price snapshots. |
| `GET /orders/mine` | Authenticated user. Returns a paginated list scoped to that user. |

```http
POST /orders
Authorization: Bearer <access-token>
Content-Type: application/json
Idempotency-Key: checkout-32f11ac5
X-Correlation-Id: request-7502

{
  "items": [
    {"productId": "480c3d1b-b1c2-459f-a673-25a437d7b763", "quantity": 2}
  ]
}
```

- A basket contains 1–50 non-null lines. Each line contains a product UUID and a whole quantity of 1–1,000. Repeated lines for the same product may total up to 1,000 units for that product.
- Order takes the customer ID from the token and fetches each distinct product from Catalog. It snapshots the SKU, product name, price, and currency. An order uses one currency. Prices have two decimal places, the line total is the snapshotted unit price multiplied by quantity, and the order total must fit `NUMERIC(19,2)`.
- The client can supply `Idempotency-Key` with up to 128 letters, digits, dots, underscores, colons, or hyphens. A key is scoped to the authenticated customer and a successful checkout. Send the same key when retrying the same checkout and use a fresh key for a separate purchase. A request without the header creates a new order on each successful submission.
- Basket equivalence is based on the total quantity per product. Line reordering and splitting or combining identical product lines preserve the request fingerprint. A replay returns the original `201`, `Location`, and creation snapshot even if Catalog prices or the order state have since changed. A conflicting basket returns `409`.
- Order echoes a valid `X-Correlation-Id` in its response and generates one when the header is missing or invalid. The header uses the same character and length rules as the idempotency key. Each retry has its own request correlation ID. The outbox event retains the ID of the checkout that committed, and API errors include the current request ID in `correlationId`.

| Status | Meaning |
| --- | --- |
| `400` | Invalid header or basket, inactive product, mixed currencies, or an order total outside the supported range. |
| `401` / `403` | Authentication is required, or the authenticated user lacks access to the requested order. |
| `404` | The requested order or a product referenced in checkout was not found. |
| `409` | The customer already used that idempotency key for a different basket. |
| `502` | Catalog failed to respond, returned an upstream error other than `404`, or supplied an invalid product. The connect timeout defaults to 1,000 ms and the read timeout to 2,000 ms per lookup. Override them with `CATALOG_SERVICE_CONNECT_TIMEOUT_MS` and `CATALOG_SERVICE_READ_TIMEOUT_MS`. |

### Persistence and retries

`V3__checkout_receipts.sql` adds a receipt table with a primary key on `(customer_id, idempotency_key)` and a foreign key to the order. It applies to existing databases without rewriting order or outbox rows. Order reads a saved receipt before calling Catalog and resolves products outside the write transaction. In the transaction, it inserts the order, claims the receipt with `ON CONFLICT DO NOTHING`, and writes the event for the winning order. A concurrent request reads the committed receipt and rolls back its candidate order. If the winner's transaction fails, the order, receipt, and event roll back together and the key can be attempted again. [PostgreSQL Read Committed isolation](https://www.postgresql.org/docs/16/transaction-iso.html#XACT-READ-COMMITTED)

## `order.created` on Kafka

Order writes `order.created` to its outbox in the creation transaction. The relay uses the order ID as the Kafka key and preserves the event ID on retries. Payload fields are the order ID, customer ID, creation time, currency, total amount, and item snapshots. Each item contains its product ID, SKU, product name, quantity, unit price, and line total.

```json
{
  "eventId": "e75ed869-38d6-45e6-b7c6-470f0d5cb65c",
  "eventType": "order.created",
  "occurredAt": "2026-05-18T10:00:00Z",
  "producer": "order-service",
  "correlationId": "request-7502",
  "aggregateId": "609c069d-bb28-4aa6-a6f3-7eaaf348a6f9",
  "schemaVersion": 1,
  "payload": {
    "orderId": "609c069d-bb28-4aa6-a6f3-7eaaf348a6f9",
    "customerId": "9c271e8f-3ba0-4a2e-adf0-e5e53aa3cfb4",
    "totalAmount": 24.00,
    "currency": "USD",
    "items": [
      {
        "productId": "480c3d1b-b1c2-459f-a673-25a437d7b763",
        "sku": "CAT-001",
        "productName": "Catalog item",
        "quantity": 2,
        "unitPrice": 12.00,
        "lineTotal": 24.00
      }
    ],
    "createdAt": "2026-05-18T10:00:00Z"
  }
}
```

Previously stored and published messages use the same version 1 payload. On read, a missing `schemaVersion` becomes `1` and an absent correlation ID falls back to `aggregateId`. Inventory accepts both forms and rejects an unsupported schema version before attempting a reservation.

## Downstream decisions for the next phases

| Event | Agreed payload and behavior |
| --- | --- |
| `inventory.reserved` | Order and reservation IDs, reserved lines, and the original total and currency. Inventory will publish it after locking all affected stock rows and reserving the entire basket. |
| `inventory.rejected` | Order ID, `OUT_OF_STOCK`, and unavailable product IDs and quantities. Insufficient stock, including a missing stock row, will reject the entire basket. |
| `payment.succeeded` or `payment.failed` | Order, reservation, and payment IDs, amount, and currency. Success includes the simulated payment reference. A business decline uses `PAYMENT_DECLINED`. |
| `order.confirmed` or `order.cancelled` | Order and customer IDs, outcome references, and the time of finalization. Cancellation includes its reason. Inventory will consume or release the hold and Notification will record the terminal outcome. |

Inventory owns the stock balances. Reserving moves units from available to reserved. Confirmation consumes the hold. Payment decline releases it back to available. Technical failures use retries and recovery so a transient dependency failure does not become a stock rejection or payment decline.
