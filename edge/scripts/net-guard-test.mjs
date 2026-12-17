// 出站抓取 DNS 防护单测：不依赖外网，只验证「解析到内网」会被拦、
// 固定 lookup 只交出已校验地址、映射 IPv6 被识别为内网。
import { checkFetchTarget } from "../src/net.ts";
import { resolvePublicAddresses, pinnedLookup, safeFetch } from "./safe-fetch.mjs";

let failed = 0;
function check(name, ok, detail = "") {
  if (!ok) failed++;
  console.log(`${ok ? "  ok  " : "  FAIL"} ${name}${!ok && detail ? "  -> " + detail : ""}`);
}

delete process.env.EDGE_ALLOW_PRIVATE_FETCH;

for (const [u, block] of [
  ["http://[::ffff:127.0.0.1]/", true],
  ["http://[::ffff:a9fe:a9fe]/", true],
  ["http://[::ffff:c0a8:0101]/", true],
  ["http://[::ffff:8.8.8.8]/", false],
]) {
  const msg = checkFetchTarget(u);
  check(`映射 IPv6 ${block ? "拦截" : "放行"} ${u}`, (msg !== null) === block, String(msg));
}

let blocked = false;
try {
  await resolvePublicAddresses("localhost");
} catch (e) {
  blocked = String(e.message).startsWith("blocked:");
}
check("localhost 解析到环回被拦截", blocked);

blocked = false;
try {
  await safeFetch("http://localhost:1/");
} catch (e) {
  blocked = String(e.message).startsWith("blocked:");
}
check("safeFetch(localhost) 在连接前被拦截", blocked);

// 模拟解析器被投毒：一次解析同时拿到公网 + 内网地址，必须整体拒绝
blocked = false;
try {
  await resolvePublicAddresses("rebind.example", false, async () => [
    { address: "93.184.216.34", family: 4 },
    { address: "169.254.169.254", family: 4 },
  ]);
} catch (e) {
  blocked = String(e.message).startsWith("blocked:");
}
check("A/AAAA 任一为内网即拒绝", blocked);

// 固定 lookup：只从已校验列表返回，不会再次查询系统 DNS
const pinned = [{ address: "93.184.216.34", family: 4 }];
const lookup = pinnedLookup(pinned);
const got = await new Promise((resolve, reject) =>
  lookup("rebind.example", { family: 0 }, (err, addr, fam) => (err ? reject(err) : resolve([addr, fam]))),
);
check("pinnedLookup 只返回已校验地址", got[0] === "93.184.216.34" && got[1] === 4, JSON.stringify(got));

const all = await new Promise((resolve, reject) =>
  lookup("rebind.example", { all: true }, (err, addrs) => (err ? reject(err) : resolve(addrs))),
);
check(
  "pinnedLookup(all) 不含内网地址",
  Array.isArray(all) && all.length === 1 && all[0].address === "93.184.216.34",
  JSON.stringify(all),
);

console.log(`\n${failed ? "FAILED: " + failed : "全部通过"}`);
if (failed) process.exit(1);
