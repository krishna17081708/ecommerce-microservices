package dev.concord.notification.notification;

/** What the customer is told. One of each, at most, per order (unique key on order id + type). */
public enum NotificationType {
    ORDER_CONFIRMED,
    ORDER_CANCELLED
}
