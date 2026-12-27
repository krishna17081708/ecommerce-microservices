// Shapes of the admin service's JSON (admin-service: OverviewService, ConsistencyService, TraceService,
// DemoLoadService). Times are ISO-8601 instants from the server clock; money is a JSON number.

/** A part of a page that one service supplies: either its data, or why it is missing (service down, timeout). */
export interface Section<T> {
  data: T | null;
  error: string | null;
}

export interface ServiceHealth {
  name: string;
  up: boolean;
  status: string;
  latencyMs: number;
  detail: string | null;
}

export interface AdminOrderItem {
  productId: string;
  productName: string;
  unitPrice: number;
  quantity: number;
}

export interface AdminOrder {
  orderId: string;
  customerId: string;
  status: 'PENDING' | 'CONFIRMED' | 'CANCELLED';
  cancelReason: string | null;
  totalAmount: number;
  currency: string;
  correlationId: string | null;
  createdAt: string;
  updatedAt: string;
  items: AdminOrderItem[];
}

export interface OrderSummary {
  total: number;
  byStatus: Record<string, number>;
  cancelledByReason: Record<string, number>;
  pending: number;
  oldestPendingCreatedAt: string | null;
  timeoutSeconds: number;
  now: string;
}

export interface StuckOrder {
  orderId: string;
  customerId: string;
  createdAt: string;
  ageSeconds: number;
  correlationId: string | null;
}

export interface StockRow {
  productId: string;
  name: string;
  stockReceived: number;
  available: number;
  reserved: number;
  committed: number;
  reconciles: boolean;
}

export interface DeadLetter {
  topic: string;
  partition: number;
  offset: number;
  originalTopic: string | null;
  consumerGroup: string | null;
  key: string | null;
  eventId: string | null;
  eventType: string | null;
  exceptionClass: string | null;
  exceptionMessage: string | null;
  receivedAt: string;
  payload: string | null;
}

export interface Overview {
  generatedAt: string;
  services: ServiceHealth[];
  orders: Section<{ summary: OrderSummary; stuck: StuckOrder[]; stuckAfterSeconds: number }>;
  recentOrders: Section<AdminOrder[]>;
  stock: Section<StockRow[]>;
  reservations: Section<Record<string, number>>;
  payments: Section<Record<string, number>>;
  deadLetters: Section<{ total: number; latest: DeadLetter[] }>;
  eventLog: Section<{ records: number; distinctEvents: number; lastReceivedAt: string | null }>;
}

export type RuleStatus = 'OK' | 'VIOLATED' | 'UNKNOWN';

export interface ConsistencyRule {
  id: number;
  title: string;
  status: RuleStatus;
  checked: number;
  violationCount: number;
  violations: string[];
  note: string | null;
}

export interface ConsistencyReport {
  checkedAt: string;
  consistent: boolean;
  settledOrders: number;
  inFlightOrders: number;
  kafkaRecords: number;
  distinctEvents: number;
  duplicatesSkipped: number;
  settleGraceSeconds: number;
  rules: ConsistencyRule[];
  warnings: string[];
}

export type Handling = 'HANDLED' | 'NOT_YET' | 'UNKNOWN';

export interface HandledBy {
  service: string;
  status: Handling;
  processedAt: string | null;
  duplicatesSkipped: number;
  error: string | null;
}

export interface TraceEvent {
  eventId: string | null;
  eventType: string | null;
  topic: string;
  producer: string | null;
  occurredAt: string | null;
  receivedAt: string;
  correlationId: string | null;
  copiesInKafka: number;
  payload: unknown;
  handledBy: HandledBy[];
}

export interface Trace {
  orderId: string;
  order: Section<AdminOrder>;
  events: TraceEvent[];
  deadLetters: DeadLetter[];
  generatedAt: string;
}

export interface DemoBatch {
  batchId: string;
  requested: number;
  placed: string[];
  failed: { n: number; customerId: string; reason: string }[];
  startedAt: string;
  tookMs: number;
}
