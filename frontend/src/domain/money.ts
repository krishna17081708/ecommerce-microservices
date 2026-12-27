const formatters = new Map<string, Intl.NumberFormat>();

/** ₹ 1,999.00 style, Indian digit grouping for INR (₹ 1,00,000.00). Unknown currencies fall back to the code. */
export function formatMoney(amount: number, currency: string): string {
  let formatter = formatters.get(currency);
  if (!formatter) {
    try {
      formatter = new Intl.NumberFormat('en-IN', { style: 'currency', currency, minimumFractionDigits: 2 });
    } catch {
      formatter = new Intl.NumberFormat('en-IN', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
    }
    formatters.set(currency, formatter);
  }
  return formatter.format(amount);
}

/** Sum of the order slip, in paise to avoid 0.1 + 0.2 style float errors. */
export function sumLines(lines: { price: number; quantity: number }[]): number {
  const paise = lines.reduce((sum, l) => sum + Math.round(l.price * 100) * l.quantity, 0);
  return paise / 100;
}
