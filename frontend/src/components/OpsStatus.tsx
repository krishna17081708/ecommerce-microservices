import type { AdminOrder } from '../api/adminTypes';
import { adminReason } from '../domain/ops';

/** The order status as on the shop's ledger, with the reason in the operator's words. */
export function OpsStatus({ status, reason }: { status: AdminOrder['status']; reason: string | null }) {
  const r = adminReason(reason);
  return (
    <span className={`status status--${status.toLowerCase()} status--small`}>
      {status.charAt(0) + status.slice(1).toLowerCase()}
      {r && <span className="status__reason">, {r}</span>}
    </span>
  );
}
