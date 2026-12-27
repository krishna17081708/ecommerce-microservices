// Shapes of the JSON the gateway returns. They mirror the Java records in the services
// (ProductResponse, OrderResponse, BalanceResponse, NotificationResponse, TokenResponse).
// Money arrives as a JSON number (Java BigDecimal); we only format it, never do arithmetic
// that the backend would disagree with, except summing the order slip for display.

export type OrderStatus = 'PENDING' | 'CONFIRMED' | 'CANCELLED';
export type CancelReason = 'OUT_OF_STOCK' | 'PAYMENT_FAILED' | 'TIMEOUT' | 'CANCELLED_BY_CUSTOMER';

export interface Product {
  id: string;
  name: string;
  price: number;
  currency: string;
  available: number;
}

export interface OrderLine {
  productId: string;
  productName: string;
  unitPrice: number;
  quantity: number;
}

export interface Order {
  orderId: string;
  status: OrderStatus;
  totalAmount: number;
  currency: string;
  cancelReason: CancelReason | null;
  createdAt: string; // ISO-8601 instant, server clock
  items: OrderLine[];
}

export interface Wallet {
  customerId: string;
  balance: number;
  currency: string;
}

export interface Notification {
  id: number;
  orderId: string;
  type: 'ORDER_CONFIRMED' | 'ORDER_CANCELLED';
  message: string;
  createdAt: string;
}

export interface TokenResponse {
  accessToken: string;
  tokenType: 'Bearer';
  expiresIn: number; // seconds
}

export interface NewOrderItem {
  productId: string;
  quantity: number;
}

/** What the API returns together with the body: the header that traces this request in the logs. */
export interface WithTrace<T> {
  data: T;
  correlationId: string | null;
}
