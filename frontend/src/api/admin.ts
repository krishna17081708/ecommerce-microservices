import { request } from './client';
import type { ConsistencyReport, DemoBatch, Overview, Trace } from './adminTypes';

// The admin routes (M9). The gateway lets only tokens with role ADMIN through (403 for customers)
// and forwards /api/admin/** to the admin service.

export const getOverview = (token: string, signal?: AbortSignal) =>
  request<Overview>('/api/admin/overview', { token, signal });

export const getConsistency = (token: string, signal?: AbortSignal) =>
  request<ConsistencyReport>('/api/admin/consistency', { token, signal });

export const getTrace = (token: string, orderId: string, signal?: AbortSignal) =>
  request<Trace>(`/api/admin/orders/${encodeURIComponent(orderId)}/trace`, { token, signal });

export const placeDemoOrders = (token: string, count: number) =>
  request<DemoBatch>('/api/admin/demo/orders', { method: 'POST', token, body: { count } });
