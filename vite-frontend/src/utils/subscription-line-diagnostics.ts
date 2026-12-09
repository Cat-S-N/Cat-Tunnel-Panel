export const subscriptionLineKey = (line: { nodeId: number | string; landingId?: number | string | null }) =>
  `${line.nodeId}|${line.landingId == null || Number(line.landingId) === 0 ? 0 : line.landingId}`;

/** Merge backend diagnostics with legacy active lines, showing each line once. */
export const mergeSubscriptionLineDiagnostics = (lines: any[], diagnostics: any[] | null) => {
  const rows = (diagnostics || []).map((diagnostic) => ({ ...diagnostic, diagnosticAvailable: true }));
  const byKey = new Map(rows.map((row) => [subscriptionLineKey(row), row]));
  for (const line of lines || []) {
    const key = subscriptionLineKey(line);
    if (!byKey.has(key)) {
      const row = { ...line, includedByAggregate: null, excludeReason: null, diagnosticAvailable: false };
      rows.push(row);
      byKey.set(key, row);
    }
  }
  return rows;
};
