/** Validate address forms consumed by the node install script/backend. */
export function isValidInstallAddress(value: string): boolean {
  const input = value.trim();
  if (!input || /[\s/?#]|:\/\//.test(input)) return false;

  let host = input;
  let port: number | null = null;
  const bracketed = input.match(/^\[([0-9a-fA-F:.]+)\](?::(\d+))?$/);
  if (bracketed) {
    host = bracketed[1];
    port = bracketed[2] ? Number(bracketed[2]) : null;
    if (!validIpv6(host)) return false;
    return port === null || (port >= 1 && port <= 65535);
  }

  const ipv4Port = input.match(/^(\d{1,3}(?:\.\d{1,3}){3}):(\d+)$/);
  if (ipv4Port) {
    return validIpv4(ipv4Port[1]) && validPort(ipv4Port[2]);
  }

  // Legacy installer accepts bare IPv6, with or without a port. Since bare
  // IPv6 and IPv6:port are ambiguous, treat the final numeric group as port
  // only when the preceding part is itself a complete IPv6 literal.
  if (input.includes(':')) {
    const hostPort = input.match(/^([^:]+):(\d+)$/);
    if (hostPort) {
      const validHost = hostPort[1] === 'localhost'
        || /^\d+(?:\.\d+){3}$/.test(hostPort[1]) && validIpv4(hostPort[1])
        || /^(?=.{1,253}$)(?:[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?\.)*[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?$/.test(hostPort[1]);
      return validHost && validPort(hostPort[2]);
    }
    if (validIpv6(input)) return true;
    const separator = input.lastIndexOf(':');
    const possibleHost = input.slice(0, separator);
    const possiblePort = input.slice(separator + 1);
    return /^\d+$/.test(possiblePort) && validPort(possiblePort) && validIpv6(possibleHost);
  }

  if (input === 'localhost') return true;
  if (/^\d+(?:\.\d+){3}$/.test(input)) return validIpv4(input);
  const domain = /^(?=.{1,253}$)(?:[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?\.)*[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?$/;
  const domainPort = input.match(/^(.*):(\d+)$/);
  if (domainPort) return domain.test(domainPort[1]) && validPort(domainPort[2]);
  return domain.test(input);
}

function validPort(value: string): boolean {
  const port = Number(value);
  return port >= 1 && port <= 65535;
}

function validIpv4(value: string): boolean {
  const parts = value.split('.');
  return parts.length === 4 && parts.every(part => /^\d{1,3}$/.test(part) && Number(part) <= 255);
}

function validIpv6(value: string): boolean {
  if (!/^[0-9a-fA-F:]+$/.test(value) || value.includes(':::')) return false;
  const halves = value.split('::');
  if (halves.length > 2) return false;
  const groups = value.split(':').filter(Boolean);
  if (groups.some(group => !/^[0-9a-fA-F]{1,4}$/.test(group))) return false;
  return halves.length === 2 ? groups.length < 8 : groups.length === 8;
}

export type InstallAddressDecision = "copy" | "confirm" | "retry";

/** Decide whether an existing command can be copied, an address needs confirmation, or reading must be retried. */
export function resolveInstallAddressDecision(
  command: { code: number; msg?: string },
  config: { code: number; msg?: string; data?: unknown } | null,
): InstallAddressDecision {
  if (command.code !== 0 && command.msg !== "NODE_INSTALL_ADDRESS_MISSING" && command.msg !== "NODE_INSTALL_ADDRESS_INVALID") return "retry";
  if (!config || config.code !== 0) {
    // The config endpoint intentionally masks unauthorized keys as "配置不存在".
    // Preserve the established command-copy path for those roles, while network
    // and service failures must be retried and must never prompt a global rewrite.
    return command.code === 0 && config?.msg === "配置不存在" ? "copy" : "retry";
  }
  const value = typeof config.data === "string"
    ? config.data
    : config.data && typeof config.data === "object" && "value" in config.data && typeof config.data.value === "string"
      ? config.data.value
      : "";
  return isValidInstallAddress(value) ? "copy" : "confirm";
}
