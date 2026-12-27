import { request } from './client';
import type { NewOrderItem, Notification, Order, Product, TokenResponse, Wallet } from './types';

// One function per gateway route (docs/design.md §13). Paths start with /api: the gateway strips
// that prefix and forwards to the right service.

export const signUp = (email: string, password: string) =>
  request<{ userId: string; email: string }>('/api/auth/signup', { method: 'POST', body: { email, password } });

export const logIn = (email: string, password: string) =>
  request<TokenResponse>('/api/auth/login', { method: 'POST', body: { email, password } });

export const listProducts = (signal?: AbortSignal) => request<Product[]>('/api/products', { signal });

export const placeOrder = (token: string, items: NewOrderItem[]) =>
  request<Order>('/api/orders', { method: 'POST', token, body: { items } });

export const getOrder = (token: string, orderId: string, signal?: AbortSignal) =>
  request<Order>(`/api/orders/${encodeURIComponent(orderId)}`, { token, signal });

export const listMyOrders = (token: string, limit = 20, signal?: AbortSignal) =>
  request<Order[]>(`/api/orders?limit=${limit}`, { token, signal });

export const getWallet = (token: string, signal?: AbortSignal) => request<Wallet>('/api/wallet', { token, signal });

export const listMyNotifications = (token: string, limit = 50, signal?: AbortSignal) =>
  request<Notification[]>(`/api/notifications?limit=${limit}`, { token, signal });
