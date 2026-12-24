import { test } from "node:test";
import assert from "node:assert/strict";
import { createDecipheriv, createHash } from "node:crypto";
import { PIECE, sealFile, sealedSize } from "../src/lib/fileSeal.ts";

const key = new Uint8Array([...Array(32).keys()]) as Uint8Array<ArrayBuffer>;

test("the published test vector (docs/PROTOCOL.md)", async () => {
  const sealed = Buffer.from(await (await sealFile(new Blob([Buffer.alloc(PIECE + 1, 0x61)]), key)).arrayBuffer());
  assert.equal(sealed.length, 262177);
  assert.equal(createHash("sha256").update(sealed).digest("hex"), "39a44f11220ed89eba7fa6b72e53636befb87c4f0f8c4bde3e56b8739971976a");
});

test("files of every awkward size are the size they should be, and open piece by piece", async () => {
  for (const size of [0, 1, PIECE - 1, PIECE, PIECE * 2, PIECE * 33 + 7]) {
    const plain = Buffer.alloc(size, 7);
    const seen: number[] = [];
    const sealed = Buffer.from(await (await sealFile(new Blob([plain]), key, (n) => seen.push(n))).arrayBuffer());
    assert.equal(sealed.length, sealedSize(size));
    assert.equal(seen.at(-1), size);
    const out: Buffer[] = [];
    for (let at = 0, n = 0; at < sealed.length; at += PIECE + 16, n++) {
      const piece = sealed.subarray(at, at + PIECE + 16);
      const iv = Buffer.alloc(12);
      iv.writeBigUInt64BE(BigInt(n), 3);
      iv[11] = at + PIECE + 16 >= sealed.length ? 1 : 0;
      const d = createDecipheriv("aes-256-gcm", key, iv);
      d.setAuthTag(piece.subarray(piece.length - 16));
      out.push(d.update(piece.subarray(0, piece.length - 16)), d.final());
    }
    assert.ok(Buffer.concat(out).equals(plain));
  }
});
