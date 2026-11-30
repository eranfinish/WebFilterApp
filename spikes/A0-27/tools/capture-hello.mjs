// Captures real Chromium ClientHello records for the forwarder's unit tests (spike A0.27).
// Listens on 127.0.0.1:<port>, reads each connection until one full TLS record has arrived, saves it as hex, and closes
// the connection (the browser then retries, which gives more samples). No TLS is completed and nothing is answered.
// Usage: node capture-hello.mjs <outDir> [port=8443] [count=6]
import net from "node:net";
import fs from "node:fs";
import path from "node:path";

const outDir = process.argv[2];
const port = Number(process.argv[3] ?? 8443);
const want = Number(process.argv[4] ?? 6);
if (!outDir) { console.error("usage: node capture-hello.mjs <outDir> [port] [count]"); process.exit(2); }
fs.mkdirSync(outDir, { recursive: true });

let saved = 0;
const server = net.createServer((sock) => {
  let buf = Buffer.alloc(0);
  sock.on("data", (d) => {
    buf = Buffer.concat([buf, d]);
    if (buf.length < 5) return;
    const need = 5 + buf.readUInt16BE(3);
    if (buf.length < need) return;
    const rec = buf.subarray(0, need);
    saved++;
    const file = path.join(outDir, `hello-${saved}.hex`);
    fs.writeFileSync(file, rec.toString("hex") + "\n");
    console.log(`saved ${file} bytes=${rec.length} type=0x${rec[0].toString(16)} hs=0x${rec[5].toString(16)}`);
    sock.destroy();
    if (saved >= want) { server.close(); process.exit(0); }
  });
  sock.on("error", () => {});
});
server.listen(port, "127.0.0.1", () => console.log(`listening 127.0.0.1:${port}, want ${want}`));
setTimeout(() => { console.log(`timeout, saved ${saved}`); process.exit(saved > 0 ? 0 : 1); }, 60000);
