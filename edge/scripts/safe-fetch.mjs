// CI / Node 侧的出站抓取防护。
//
// 为什么不能只用 net.ts 的 fetchGuarded：
//   - runner 有真实 DNS，`http://内部域名/...` 可以解析到 127.0.0.1 或
//     169.254.169.254，单看字面量拦不住；
//   - 先查 DNS 再交给系统 fetch 会二次解析，上游 DNS 可在两次查询之间
//     改答案（DNS rebinding）。
// 这里解析**全部** A/AAAA，任何一个落在内网/元数据段都拒绝；连接时用
// 自定义 lookup 只返回已校验的地址，并关闭 agent 复用连接。跳转逐跳重做
// 同一套校验（checkFetchTarget + DNS）。
import http from "node:http";
import https from "node:https";
import net from "node:net";
import dns from "node:dns/promises";
import { checkFetchTarget, isPrivateHost } from "../src/net.ts";

const BLOCKED = "目标地址是本机或内网地址，边缘模式不允许访问";
const MAX_BODY_BYTES = 32 * 1024 * 1024;

export function privateTargetsAllowed() {
  return process.env.EDGE_ALLOW_PRIVATE_FETCH === "1";
}

/** 解析主机名的全部地址；任意一个非公网即抛 blocked。返回 null 表示放行系统解析（仅自测允许）。 */
export async function resolvePublicAddresses(hostname, allowPrivate = privateTargetsAllowed(), lookupFn = dns.lookup) {
  const h = String(hostname || "").replace(/^\[/, "").replace(/\]$/, "").toLowerCase();
  if (allowPrivate) return null;
  const fam = net.isIP(h);
  if (fam) {
    if (isPrivateHost(h)) throw new Error(`blocked: ${BLOCKED}`);
    return [{ address: h, family: fam }];
  }
  let addrs;
  try {
    addrs = await lookupFn(h, { all: true, verbatim: true });
  } catch {
    throw new Error("blocked: 域名解析失败");
  }
  if (!addrs.length) throw new Error("blocked: 域名没有解析结果");
  for (const a of addrs) {
    if (isPrivateHost(a.address)) throw new Error(`blocked: ${BLOCKED}`);
  }
  return addrs;
}

/** 只返回调用前已校验过的地址，杜绝第二次解析（DNS rebinding）。 */
export function pinnedLookup(pinned) {
  let idx = 0;
  return function lookup(hostname, options, cb) {
    if (typeof options === "function") {
      cb = options;
      options = {};
    }
    const family = options && typeof options === "object" && options.family ? Number(options.family) : 0;
    const list = family ? pinned.filter((a) => a.family === family) : pinned;
    if (!list.length) return cb(new Error("no pinned address"));
    if (options && typeof options === "object" && options.all) {
      return cb(null, list.map((a) => ({ address: a.address, family: a.family })));
    }
    const pick = list[idx++ % list.length];
    return cb(null, pick.address, pick.family);
  };
}

function httpFetchOnce(u, { headers, timeoutMs, pinned }) {
  return new Promise((resolve, reject) => {
    const mod = u.protocol === "https:" ? https : http;
    const host = u.hostname.replace(/^\[/, "").replace(/\]$/, "");
    const opts = {
      protocol: u.protocol,
      hostname: host,
      port: u.port || (u.protocol === "https:" ? 443 : 80),
      path: `${u.pathname}${u.search}`,
      method: "GET",
      headers: { Host: u.host, ...headers },
      agent: false,
      timeout: timeoutMs,
    };
    if (pinned) opts.lookup = pinnedLookup(pinned);
    if (u.protocol === "https:") opts.servername = host;
    const req = mod.request(opts, (res) => {
      const status = res.statusCode || 0;
      const chunks = [];
      let total = 0;
      res.on("data", (c) => {
        total += c.length;
        if (total > MAX_BODY_BYTES) {
          req.destroy(new Error("响应体超过大小上限"));
          return;
        }
        chunks.push(c);
      });
      res.on("end", () => {
        const buf = Buffer.concat(chunks);
        resolve({
          ok: status >= 200 && status < 300,
          status,
          headers: { get: (name) => res.headers[String(name).toLowerCase()] ?? null },
          arrayBuffer: async () => buf.buffer.slice(buf.byteOffset, buf.byteOffset + buf.byteLength),
        });
      });
      res.on("error", reject);
    });
    req.on("timeout", () => req.destroy(new Error("请求超时")));
    req.on("error", reject);
    req.end();
  });
}

/**
 * 抓取不可信地址：逐跳校验字面量 + 解析全部 A/AAAA 并固定结果。
 * 被拦时抛 Error，message 以 "blocked:" 开头。
 */
export async function safeFetch(raw, { headers = {}, timeoutMs = 30_000, maxHops = 4, signal } = {}) {
  let target = String(raw);
  for (let hop = 0; hop <= maxHops; hop++) {
    if (signal?.aborted) throw new Error("aborted");
    const bad = checkFetchTarget(target);
    if (bad) throw new Error(`blocked: ${bad}`);
    const u = new URL(target);
    const pinned = await resolvePublicAddresses(u.hostname);
    const res = await httpFetchOnce(u, { headers, timeoutMs, pinned });
    if (res.status >= 300 && res.status < 400) {
      const loc = res.headers.get("location");
      if (!loc) throw new Error("blocked: 跳转没有 Location");
      target = new URL(loc, target).toString();
      continue;
    }
    return res;
  }
  throw new Error("blocked: 跳转次数过多");
}
